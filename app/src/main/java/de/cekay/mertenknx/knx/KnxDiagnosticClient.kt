package de.cekay.mertenknx.knx

import android.content.Context
import android.net.wifi.WifiManager
import de.cekay.mertenknx.logging.LogLevel
import de.cekay.mertenknx.logging.RemoteDebugLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed interface BusMonitorEvent {
    data class StatusChanged(val statusText: String, val isConnected: Boolean) : BusMonitorEvent
    data class TelegramReceived(val telegram: KnxBusTelegram) : BusMonitorEvent
}

object KnxDiagnosticClient {

    /**
     * Opens a temporary KNXnet/IP tunnel and requests disconnection after a successful handshake.
     */
    suspend fun testTunnelConnection(
        context: Context,
        device: DiscoveredKnxDevice
    ): TunnelTestResult = withContext(Dispatchers.IO) {
        val nowLabel = SimpleDateFormat("HH:mm:ss", Locale.GERMANY).format(Date())
        val lan = NetworkEnvironmentInspector.inspectActiveLan(context)
        val localIpBytes = NetworkEnvironmentInspector.ipv4ToBytes(lan.snapshot.localIpv4)
            ?: byteArrayOf(0, 0, 0, 0)

        val sock = DatagramSocket(null)
        val startedAt = System.currentTimeMillis()
        try {
            val bindAddr = requireNotNull(lan.localAddress) { "Kein lokales Netz verfügbar" }
            sock.soTimeout = 1600
            lan.network?.bindSocket(sock)
            sock.bind(InetSocketAddress(bindAddr, 0))
            val targetAddr = InetAddress.getByName(device.ipAddress)
            val connectReq = KnxProtocolParser.buildTunnelConnectRequest(localIpBytes, sock.localPort)
            sock.send(DatagramPacket(connectReq, connectReq.size, targetAddr, device.port))

            // Also send NAT-mode fallback connect request if no response after the first timeout
            val buf = ByteArray(512)
            var parsedResp: ParsedConnectResponse? = null
            var latencyMs = 0L

            try {
                val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                latencyMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                parsedResp = KnxProtocolParser.parseConnectResponse(pkt.data, pkt.length)
            } catch (_: SocketTimeoutException) {
                val natReq = KnxProtocolParser.buildTunnelConnectRequest(byteArrayOf(0, 0, 0, 0), 0)
                sock.soTimeout = 1100
                sock.send(DatagramPacket(natReq, natReq.size, targetAddr, device.port))
                val pkt2 = DatagramPacket(buf, buf.size)
                sock.receive(pkt2)
                latencyMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                parsedResp = KnxProtocolParser.parseConnectResponse(pkt2.data, pkt2.length)
            }

            if (parsedResp == null) {
                val msg = if (device.supportsKnxSecure) {
                    "Keine unverschlüsselte Antwort — KNX IP Secure aktiv (Keyring erforderlich)"
                } else {
                    "Unerwartete Antwort vom KNX-Gateway"
                }
                return@withContext TunnelTestResult(
                    timestampLabel = nowLabel,
                    success = false,
                    latencyMs = latencyMs,
                    assignedAddress = null,
                    channelId = null,
                    statusCode = -1,
                    summary = msg
                )
            }

            // Immediately close tunnel channel cleanly so we never occupy a slot!
            if (parsedResp.statusCode == 0x00) {
                val disc = KnxProtocolParser.buildDisconnectRequest(
                    channelId = parsedResp.channelId,
                    localIpv4 = localIpBytes,
                    localPort = sock.localPort
                )
                runCatching {
                    sock.send(DatagramPacket(disc, disc.size, targetAddr, device.port))
                }
            }

            val ok = parsedResp.statusCode == 0x00
            val summary = if (ok) {
                "Tunnel-Handshake OK (${latencyMs} ms) • Kanal #${parsedResp.channelId}" +
                    (parsedResp.assignedIndividualAddress?.let { " • Tunnel-IA $it" } ?: "")
            } else {
                parsedResp.statusMessage
            }

            RemoteDebugLogger.log(
                if (ok) LogLevel.INFO else LogLevel.WARN,
                "TunnelTest",
                "${device.friendlyName} (${device.ipAddress}): $summary"
            )

            TunnelTestResult(
                timestampLabel = nowLabel,
                success = ok,
                latencyMs = latencyMs,
                assignedAddress = parsedResp.assignedIndividualAddress,
                channelId = if (ok) parsedResp.channelId else null,
                statusCode = parsedResp.statusCode,
                summary = summary
            )
        } catch (_: SocketTimeoutException) {
            val elapsed = System.currentTimeMillis() - startedAt
            val msg = when {
                !NetworkEnvironmentInspector.isInSubnet(lan.snapshot.localIpv4, lan.snapshot.cidrPrefix, device.ipAddress) ->
                    "Timeout. Die Gateway-IP liegt außerhalb des lokalen Netzes. Hin- und Rückweg prüfen."
                device.supportsKnxSecure -> "Timeout. Erreichbarkeit und KNX-IP-Secure-Einstellungen prüfen."
                !device.supportsTunnelling && device.supportsRouting -> "Gerät arbeitet als reiner KNX IP-Router ohne unverschlüsseltes Tunneling."
                else -> "Timeout nach ${elapsed} ms auf UDP ${device.port}."
            }
            RemoteDebugLogger.log(LogLevel.WARN, "TunnelTest", "${device.ipAddress}: $msg")
            TunnelTestResult(
                timestampLabel = nowLabel,
                success = false,
                latencyMs = elapsed,
                assignedAddress = null,
                channelId = null,
                statusCode = -2,
                summary = msg
            )
        } catch (t: Throwable) {
            TunnelTestResult(
                timestampLabel = nowLabel,
                success = false,
                latencyMs = System.currentTimeMillis() - startedAt,
                assignedAddress = null,
                channelId = null,
                statusCode = -3,
                summary = "Netzwerkfehler: ${t.message ?: t.javaClass.simpleName}"
            )
        } finally {
            runCatching { sock.close() }
        }
    }

    /**
     * Opens a strictly READ-ONLY live KNX Bus Monitor stream against [device].
     * Tries KNXnet/IP Tunneling (LINKLAYER) first; if busy or routing-only, automatically listens to
     * KNXnet/IP Routing multicast (224.0.23.12:3671 / device.multicastAddress).
     * Never writes or sends any cEMI telegrams onto the KNX bus.
     */
    fun observeReadOnlyBusMonitor(
        context: Context,
        device: DiscoveredKnxDevice
    ): Flow<BusMonitorEvent> = flow {
        val lan = NetworkEnvironmentInspector.inspectActiveLan(context)
        val localIpBytes = NetworkEnvironmentInspector.ipv4ToBytes(lan.snapshot.localIpv4)
            ?: byteArrayOf(0, 0, 0, 0)
        val targetAddr = InetAddress.getByName(device.ipAddress)

        // 1. Attempt read-only Tunneling connection first if supported
        if (device.supportsTunnelling) {
            emit(BusMonitorEvent.StatusChanged("Verbinde Read-Only Tunnel mit ${device.ipAddress}:${device.port}...", false))
            val sock = DatagramSocket(null)
            var activeChannelId: Int? = null
            try {
                val bindAddr = requireNotNull(lan.localAddress) { "Kein lokales Netz verfügbar" }
                sock.soTimeout = 1200
                lan.network?.bindSocket(sock)
                sock.bind(InetSocketAddress(bindAddr, 0))
                val req = KnxProtocolParser.buildTunnelConnectRequest(localIpBytes, sock.localPort)
                sock.send(DatagramPacket(req, req.size, targetAddr, device.port))

                val hsBuf = ByteArray(512)
                val hsPkt = DatagramPacket(hsBuf, hsBuf.size)
                val resp = try {
                    sock.receive(hsPkt)
                    KnxProtocolParser.parseConnectResponse(hsPkt.data, hsPkt.length)
                } catch (_: SocketTimeoutException) {
                    null
                }

                if (resp != null && resp.statusCode == 0x00) {
                    activeChannelId = resp.channelId
                    emit(
                        BusMonitorEvent.StatusChanged(
                            "Live-Bus-Monitor aktiv (Read-Only Tunnel #${resp.channelId}" +
                                "${resp.assignedIndividualAddress?.let { ", IA $it" }.orEmpty()}) — Betätige einen Merten-Taster!",
                            true
                        )
                    )
                    RemoteDebugLogger.log(
                        LogLevel.INFO,
                        "BusMonitor",
                        "Read-Only Tunnel #${resp.channelId} auf ${device.ipAddress} geöffnet."
                    )

                    sock.soTimeout = 1000
                    var lastHeartbeatAt = System.currentTimeMillis()
                    val rxBuf = ByteArray(1500)

                    while (currentCoroutineContext().isActive) {
                        val now = System.currentTimeMillis()
                        if (now - lastHeartbeatAt >= 25_000L) {
                            val hb = KnxProtocolParser.buildConnectionStateRequest(
                                channelId = resp.channelId,
                                localIpv4 = localIpBytes,
                                localPort = sock.localPort
                            )
                            runCatching { sock.send(DatagramPacket(hb, hb.size, targetAddr, device.port)) }
                            lastHeartbeatAt = now
                        }

                        try {
                            val pkt = DatagramPacket(rxBuf, rxBuf.size)
                            sock.receive(pkt)
                            val (env, telegram) = KnxProtocolParser.parseTunnellingOrRoutingTelegram(pkt.data, pkt.length)
                            if (env != null) {
                                // Send mandatory TUNNELLING_ACK so the gateway continues delivering frames
                                val ack = KnxProtocolParser.buildTunnellingAck(env.channelId, env.sequenceCounter)
                                runCatching { sock.send(DatagramPacket(ack, ack.size, pkt.address, pkt.port)) }
                            }
                            if (telegram != null) {
                                emit(BusMonitorEvent.TelegramReceived(telegram))
                            }
                        } catch (_: SocketTimeoutException) {
                            // Normal idle bus period
                        }
                    }
                    return@flow
                } else {
                    val reason = resp?.statusMessage ?: "Keine Tunnelantwort. Direkte Erreichbarkeit prüfen."
                    emit(BusMonitorEvent.StatusChanged(reason, false))
                    if (!device.supportsRouting) return@flow
                }
            } finally {
                if (activeChannelId != null) {
                    val disc = KnxProtocolParser.buildDisconnectRequest(
                        channelId = activeChannelId,
                        localIpv4 = localIpBytes,
                        localPort = sock.localPort
                    )
                    runCatching { sock.send(DatagramPacket(disc, disc.size, targetAddr, device.port)) }
                    RemoteDebugLogger.log(
                        LogLevel.INFO,
                        "BusMonitor",
                        "Read-Only Tunnel #$activeChannelId auf ${device.ipAddress} sauber getrennt."
                    )
                }
                runCatching { sock.close() }
            }
        }

        if (!device.supportsRouting) {
            emit(BusMonitorEvent.StatusChanged("Keine unterstützte Monitor-Verbindung gemeldet.", false))
            return@flow
        }
        // 2. Fallback / Routing Mode: Passive Multicast listener on 224.0.23.12:3671 (or custom routing multicast IP)
        val routingIp = device.multicastAddress.takeIf {
            it.startsWith("224.") || it.startsWith("239.")
        } ?: KnxProtocolParser.KNX_MULTICAST_IP

        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val mLock = wifiManager?.createMulticastLock("merten-knx-busmonitor-lock")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }

        var opened: MulticastSocket? = null
        val mSock = runCatching {
            MulticastSocket(null).apply {
                opened = this
                reuseAddress = true
                soTimeout = 1000
                bind(InetSocketAddress(KnxProtocolParser.KNX_PORT))
                lan.network?.bindSocket(this)
                val group = InetAddress.getByName(routingIp)
                if (lan.networkInterface != null) {
                    joinGroup(InetSocketAddress(group, KnxProtocolParser.KNX_PORT), lan.networkInterface)
                } else {
                    @Suppress("DEPRECATION")
                    joinGroup(group)
                }
            }
        }.getOrElse { err ->
            opened?.close()
            runCatching { if (mLock?.isHeld == true) mLock.release() }
            emit(
                BusMonitorEvent.StatusChanged(
                    "Bus-Monitor konnte nicht gebunden werden: ${err.message}",
                    false
                )
            )
            return@flow
        }

        try {
            emit(
                BusMonitorEvent.StatusChanged(
                    "Passiver KNX IP-Routing-Monitor aktiv ($routingIp:${KnxProtocolParser.KNX_PORT}) — lausche auf Telegramme...",
                    true
                )
            )
            val rxBuf = ByteArray(1500)
            while (currentCoroutineContext().isActive) {
                try {
                    val pkt = DatagramPacket(rxBuf, rxBuf.size)
                    mSock.receive(pkt)
                    val (_, telegram) = KnxProtocolParser.parseTunnellingOrRoutingTelegram(pkt.data, pkt.length)
                    if (telegram != null) {
                        emit(BusMonitorEvent.TelegramReceived(telegram))
                    }
                } catch (_: SocketTimeoutException) {
                }
            }
        } finally {
            runCatching { mSock.close() }
            runCatching { if (mLock?.isHeld == true) mLock.release() }
        }
    }.flowOn(Dispatchers.IO)
}
