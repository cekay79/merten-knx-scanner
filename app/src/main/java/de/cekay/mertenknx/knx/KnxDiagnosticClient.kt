package de.cekay.mertenknx.knx

import android.content.Context
import android.net.wifi.WifiManager
import android.os.SystemClock
import de.cekay.mertenknx.logging.LogLevel
import de.cekay.mertenknx.logging.RemoteDebugLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.IOException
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
            val targetAddr = gatewayAddress(device)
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
                if (pkt.address == targetAddr && pkt.port == device.port) {
                    parsedResp = KnxProtocolParser.parseConnectResponse(pkt.data, pkt.length)
                }
            } catch (_: SocketTimeoutException) {
                val natReq = KnxProtocolParser.buildTunnelConnectRequest(byteArrayOf(0, 0, 0, 0), 0)
                sock.soTimeout = 1100
                sock.send(DatagramPacket(natReq, natReq.size, targetAddr, device.port))
                val pkt2 = DatagramPacket(buf, buf.size)
                sock.receive(pkt2)
                latencyMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                if (pkt2.address == targetAddr && pkt2.port == device.port) {
                    parsedResp = KnxProtocolParser.parseConnectResponse(pkt2.data, pkt2.length)
                }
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

    private fun gatewayAddress(device: DiscoveredKnxDevice): InetAddress {
        require(NetworkEnvironmentInspector.isValidTargetIpv4(device.ipAddress) && device.port in 1..65535) {
            "Ungültige lokale Gateway-Adresse"
        }
        return InetAddress.getByAddress(requireNotNull(NetworkEnvironmentInspector.ipv4ToBytes(device.ipAddress)))
    }

    /**
     * One session. Only KNXnet/IP connection management and transport ACKs are sent.
     * Failure ends the flow after a disconnected event. The service owns retry and backoff.
     */
    fun observeReadOnlyBusMonitor(
        context: Context,
        device: DiscoveredKnxDevice
    ): Flow<BusMonitorEvent> = observeBus(context, device, null)

    /** Only the explicitly opened control screen owns a one-session, non-reusable link. */
    internal fun observeControlBus(
        context: Context,
        device: DiscoveredKnxDevice,
        link: KnxControlLink
    ): Flow<BusMonitorEvent> = observeBus(context, device, link).onCompletion { link.close() }

    private fun observeBus(
        context: Context,
        device: DiscoveredKnxDevice,
        link: KnxControlLink?
    ): Flow<BusMonitorEvent> = flow<BusMonitorEvent> {
        if (link?.isClosed == true) return@flow
        val lan = NetworkEnvironmentInspector.inspectActiveLan(context)
        val local = requireNotNull(lan.localAddress) { "Kein lokales Netz verfügbar" }
        val gateway = gatewayAddress(device)
        val tunnel = device.serviceFamilies.any { it.familyId == 0x04 && !it.requiresSecurity }
        val routing = link == null && device.serviceFamilies.any { it.familyId == 0x05 && !it.requiresSecurity }
        if (link != null) {
            require(tunnel) { "Die Steuerung benötigt einen unverschlüsselten KNX-Tunnel." }
            require(lan.network != null && isLocalControlTarget(lan.snapshot, device.ipAddress)) {
                "Die Steuerung benötigt ein Gateway im selben WLAN- oder LAN-Subnetz."
            }
        }
        if (!tunnel && !routing) {
            val reason = if (device.supportsTunnelling || device.supportsRouting) {
                "KNX IP Secure erforderlich. Verschlüsselte Aufzeichnung wird nicht unterstützt."
            } else "Keine unterstützte Monitor-Verbindung gemeldet."
            emit(BusMonitorEvent.StatusChanged(reason, false))
            return@flow
        }
        if (tunnel) {
            val control = InetSocketAddress(gateway, device.port)
            emit(BusMonitorEvent.StatusChanged("Verbinde mit ${device.ipAddress} …", false))
            DatagramSocket(null).use { socket ->
                socket.soTimeout = if (link == null) 500 else 100
                lan.network?.bindSocket(socket)
                socket.bind(InetSocketAddress(local, 0))
                if (link != null) {
                    socket.verifyControlGateway(control, local.address, device, link)
                    if (link.isClosed || !currentCoroutineContext().isActive) return@flow
                }
                val response = socket.openTunnel(control, local.address, link)
                if (response != null && response.statusCode == 0) {
                    monitorTunnel(socket, control, local.address, response, link)
                    return@flow
                }
                val reason = response?.statusMessage ?: "Keine Antwort auf die Tunnelanfrage."
                emit(BusMonitorEvent.StatusChanged(reason, false))
            }
        }
        if (routing) monitorRouting(context, lan, device.multicastAddress, gateway)
    }.catch { failure ->
        // Flow.catch preserves downstream failures and coroutine cancellation.
        if (failure !is IOException && failure !is SecurityException && failure !is IllegalArgumentException) {
            throw failure
        }
        val detail = failure.message ?: failure.javaClass.simpleName
        emit(BusMonitorEvent.StatusChanged("KNX-Verbindung unterbrochen · $detail", false))
    }.flowOn(Dispatchers.IO)

    private fun DatagramSocket.sendTo(endpoint: InetSocketAddress, data: ByteArray) {
        send(DatagramPacket(data, data.size, endpoint))
    }

    private fun DatagramSocket.nextPacket(buffer: ByteArray): DatagramPacket? = try {
        DatagramPacket(buffer, buffer.size).also { receive(it) }
    } catch (_: SocketTimeoutException) {
        null // Idle bus. Poll the session timer and coroutine cancellation again.
    }

    private suspend fun DatagramSocket.verifyControlGateway(
        control: InetSocketAddress,
        localIp: ByteArray,
        device: DiscoveredKnxDevice,
        link: KnxControlLink
    ) {
        sendTo(control, KnxProtocolParser.buildDescriptionRequest(localIp, localPort))
        val deadline = SystemClock.elapsedRealtime() + 2_000L
        val buffer = ByteArray(1500)
        while (currentCoroutineContext().isActive && !link.isClosed) {
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw IOException("Gateway-Identität nicht überprüfbar. Erneut scannen.")
            }
            val packet = nextPacket(buffer) ?: continue
            if (packet.socketAddress != control ||
                KnxProtocolParser.monitorService(buffer, packet.length) != KnxProtocolParser.SERVICE_DESCRIPTION_RESPONSE
            ) continue
            val frame = KnxProtocolParser.parseDiscoveryFrame(buffer, packet.length) ?: continue
            require(matchesControlGateway(
                device.macAddress, device.serialNumberHex, frame.macAddress, frame.serialNumberHex
            )) { "Gateway-Identität fehlt oder hat sich geändert. Erneut scannen." }
            require(frame.serviceFamilies.any { it.familyId == 0x04 && !it.requiresSecurity }) {
                "Gateway bestätigt keinen unverschlüsselten KNX-Tunnel."
            }
            return
        }
    }

    private suspend fun DatagramSocket.openTunnel(
        control: InetSocketAddress,
        localIp: ByteArray,
        link: KnxControlLink?
    ): ParsedConnectResponse? {
        if (link?.isClosed == true) return null
        sendTo(control, KnxProtocolParser.buildTunnelConnectRequest(localIp, localPort))
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        val buffer = ByteArray(512)
        while (currentCoroutineContext().isActive && link?.isClosed != true && SystemClock.elapsedRealtime() < deadline) {
            val packet = nextPacket(buffer) ?: continue
            if (packet.socketAddress != control) continue
            KnxProtocolParser.parseConnectResponse(buffer, packet.length)?.let { return it }
        }
        return null
    }

    private suspend fun FlowCollector<BusMonitorEvent>.monitorTunnel(
        socket: DatagramSocket,
        control: InetSocketAddress,
        localIp: ByteArray,
        response: ParsedConnectResponse,
        link: KnxControlLink?
    ) {
        val channel = response.channelId
        var remoteClosed = false
        try {
            val session = MonitorTunnel(control, response, SystemClock.elapsedRealtime())
            val heartbeat = KnxProtocolParser.buildConnectionStateRequest(channel, localIp, socket.localPort)
            val buffer = ByteArray(1500)
            val label = if (link == null) {
                "KNX-Tunnel #$channel aktiv · nur Empfang"
            } else {
                val owner = currentCoroutineContext()
                val assigned = requireNotNull(response.assignedIndividualAddress) { "Tunneladresse fehlt." }
                val attached = link.attach(channel, assigned) { data ->
                    if (!owner.isActive) throw IOException("Steuerung beendet")
                    socket.sendTo(session.dataEndpoint, data)
                }
                if (!attached) return
                "KNX-Tunnel #$channel · Steuerung aktiv"
            }
            emit(BusMonitorEvent.StatusChanged(label, true))
            while (currentCoroutineContext().isActive && link?.isClosed != true) {
                when (session.heartbeat(SystemClock.elapsedRealtime())) {
                    MonitorTunnel.Pulse.SEND -> socket.sendTo(control, heartbeat)
                    MonitorTunnel.Pulse.FAILED -> {
                        link?.close()
                        emit(BusMonitorEvent.StatusChanged("KNX-Tunnel #$channel reagiert nicht mehr.", false))
                        return
                    }
                    MonitorTunnel.Pulse.WAIT -> Unit
                }
                val packet = socket.nextPacket(buffer) ?: continue
                val sender = packet.socketAddress
                if (sender == control) {
                    if (KnxProtocolParser.isDisconnectRequest(buffer, packet.length, channel)) {
                        remoteClosed = true
                        link?.close()
                        socket.sendTo(control, KnxProtocolParser.buildDisconnectResponse(channel))
                        emit(BusMonitorEvent.StatusChanged("Gateway hat Tunnel #$channel getrennt.", false))
                        return
                    }
                    val status = KnxProtocolParser.connectionStatus(buffer, packet.length, channel)
                    if (status != null) {
                        if (link != null && status != 0) {
                            link.close()
                            emit(BusMonitorEvent.StatusChanged("Gateway meldet einen Tunnelfehler.", false))
                            return
                        }
                        session.onHeartbeat(status, SystemClock.elapsedRealtime())
                        continue
                    }
                }
                if (sender != session.dataEndpoint) continue
                if (link != null && KnxProtocolParser.monitorService(buffer, packet.length) ==
                    KnxProtocolParser.SERVICE_TUNNELLING_ACK) {
                    link.onAck(buffer, packet.length)
                    continue
                }
                val frame = KnxProtocolParser.parseTunnellingOrRoutingTelegram(buffer, packet.length).first ?: continue
                val result = session.receive(frame)
                if (result == MonitorTunnel.Receive.IGNORE) continue
                socket.sendTo(session.dataEndpoint, KnxProtocolParser.buildTunnellingAck(channel, frame.sequenceCounter))
                if (result != MonitorTunnel.Receive.NEW) continue
                // Only a new L_Data.con from the negotiated peer and channel can confirm a write.
                if (link != null && buffer[10].toInt() == 0x2E) {
                    link.onConfirmation(buffer.copyOfRange(10, packet.length))
                }
                if (frame.telegram != null) emit(BusMonitorEvent.TelegramReceived(frame.telegram))
            }
            if (link?.isClosed == true && currentCoroutineContext().isActive) {
                emit(BusMonitorEvent.StatusChanged("Steuerverbindung beendet.", false))
            }
        } finally {
            link?.close()
            if (!remoteClosed) runCatching {
                socket.sendTo(control, KnxProtocolParser.buildDisconnectRequest(channel, localIp, socket.localPort))
            }
        }
    }

    private suspend fun FlowCollector<BusMonitorEvent>.monitorRouting(
        context: Context,
        lan: ResolvedLanBinding,
        multicastIp: String,
        gateway: InetAddress
    ) {
        val group = NetworkEnvironmentInspector.ipv4ToBytes(multicastIp)?.let { InetAddress.getByAddress(it) }
            ?.takeIf { it.isMulticastAddress } ?: InetAddress.getByName(KnxProtocolParser.KNX_MULTICAST_IP)
        val networkInterface = requireNotNull(lan.networkInterface) { "Keine lokale Multicast-Schnittstelle" }
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = if (lan.snapshot.transportLabel == "WLAN") wifi?.createMulticastLock("knx-monitor") else null
        try {
            lock?.acquire()
            MulticastSocket(null).use { socket ->
                socket.reuseAddress = true
                socket.soTimeout = 500
                lan.network?.bindSocket(socket)
                socket.bind(InetSocketAddress(KnxProtocolParser.KNX_PORT))
                socket.joinGroup(InetSocketAddress(group, KnxProtocolParser.KNX_PORT), networkInterface)
                emit(BusMonitorEvent.StatusChanged("Passiver Empfang · KNX-Routing ${group.hostAddress}", true))
                var checkNetworkAt = SystemClock.elapsedRealtime() + 15_000L
                val buffer = ByteArray(1500)
                while (currentCoroutineContext().isActive) {
                    // Routing has no heartbeat. A quiet bus is normal, loss of our interface is not.
                    val now = SystemClock.elapsedRealtime()
                    if (now >= checkNetworkAt) {
                        val current = NetworkEnvironmentInspector.inspectActiveLan(context)
                        if (current.network != lan.network || current.localAddress != lan.localAddress ||
                            current.networkInterface != networkInterface) {
                            emit(BusMonitorEvent.StatusChanged("Lokale Netzwerkverbindung hat sich geändert.", false))
                            return
                        }
                        checkNetworkAt = now + 15_000L
                    }
                    val packet = socket.nextPacket(buffer) ?: continue
                    if (packet.address != gateway ||
                        KnxProtocolParser.monitorService(buffer, packet.length) != KnxProtocolParser.SERVICE_ROUTING_INDICATION
                    ) continue
                    val telegram = KnxProtocolParser.parseCemiTelegram(buffer, 6, packet.length, "IP-Routing")
                    if (telegram != null) emit(BusMonitorEvent.TelegramReceived(telegram))
                }
            }
        } finally {
            runCatching { if (lock?.isHeld == true) lock.release() }
        }
    }
}

/** Per-connection receive counter and monotonic timeout state. No device or socket needed in tests. */
internal class MonitorTunnel(
    control: InetSocketAddress,
    response: ParsedConnectResponse,
    openedAt: Long
) {
    enum class Pulse { WAIT, SEND, FAILED }
    enum class Receive { NEW, DUPLICATE, IGNORE }

    init {
        // A data port can differ, but never redirect ACKs to a different host.
        require(response.dataEndpointIp == null || response.dataEndpointIp == control.address.hostAddress) {
            "Abweichende IP-Adresse für Tunneldaten"
        }
    }

    val dataEndpoint = InetSocketAddress(control.address, response.dataEndpointPort ?: control.port)
    private val channel = response.channelId
    private var expected = 0
    private var previous: Int? = null
    private var dueAt = openedAt + 60_000L
    private var attempts = 0

    fun receive(frame: ParsedTunnellingEnvelope): Receive {
        if (frame.channelId != channel) return Receive.IGNORE
        if (frame.sequenceCounter == previous) return Receive.DUPLICATE
        if (frame.sequenceCounter != expected) return Receive.IGNORE
        previous = expected
        expected = (expected + 1) and 0xFF
        return Receive.NEW
    }

    fun heartbeat(now: Long): Pulse {
        if (now < dueAt) return Pulse.WAIT
        if (attempts == 4) return Pulse.FAILED
        attempts++
        dueAt = now + 10_000L
        return Pulse.SEND
    }

    fun onHeartbeat(status: Int, now: Long) {
        if (attempts == 0) return
        if (status == 0) {
            attempts = 0
            dueAt = now + 60_000L
        } else {
            dueAt = now
        }
    }
}
