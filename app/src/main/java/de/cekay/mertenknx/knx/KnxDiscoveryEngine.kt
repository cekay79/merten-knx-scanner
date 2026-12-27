package de.cekay.mertenknx.knx

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import de.cekay.mertenknx.logging.LogLevel
import de.cekay.mertenknx.logging.RemoteDebugLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class ScanProgressUpdate(
    val phaseLabel: String,
    val progressFraction: Float,
    val devices: List<DiscoveredKnxDevice>,
    val packetsSent: Int,
    val responsesReceived: Int,
    val diagnostics: DiscoveryDiagnostics,
    val lan: LocalLanSnapshot
)

object KnxDiscoveryEngine {

    private val SSDP_MULTICAST_IP = "239.255.255.250"
    private const val SSDP_PORT = 1900

    private data class CandidateAccumulator(
        val ipAddress: String,
        var port: Int = KnxProtocolParser.KNX_PORT,
        var friendlyName: String = "",
        var individualAddress: String = "0.0.0",
        var knxMedium: String = "TP1 (KNX Busleitung)",
        var serialNumberHex: String = "0000:00000000",
        var explicitMfrCode: Int? = null,
        var macAddress: String = "",
        var multicastAddress: String = KnxProtocolParser.KNX_MULTICAST_IP,
        var projectInstallationId: Int = 0,
        var programmingModeActive: Boolean = false,
        var busVoltageOk: Boolean? = null,
        var maxApduLength: Int? = null,
        var maskVersionHex: String? = null,
        val serviceFamilies: MutableMap<Int, KnxServiceFamilyInfo> = linkedMapOf(),
        val additionalTunnelAddresses: MutableSet<String> = linkedSetOf(),
        val tunnelSlots: MutableMap<String, KnxTunnelSlot> = linkedMapOf(),
        var ipConfigSummary: String? = null,
        var httpWebUiUrl: String? = null,
        var httpServerTitle: String? = null,
        var tcpKnxSupported: Boolean = false,
        val discoveryVectors: MutableSet<String> = linkedSetOf(),
        var bestResponseTimeMs: Long = Long.MAX_VALUE
    )

    suspend fun runFullDiscovery(
        context: Context,
        manualTargetIp: String? = null,
        onProgress: (ScanProgressUpdate) -> Unit
    ): List<DiscoveredKnxDevice> = withContext(Dispatchers.IO) {
        val binding = NetworkEnvironmentInspector.inspectActiveLan(context)
        val snap = binding.snapshot
        val target = manualTargetIp?.trim()?.takeIf { it.isNotEmpty() }
        val session = KnxDiscoverySession(snap, target)
        val candidatesByIp = linkedMapOf<String, CandidateAccumulator>()
        val mdns = ConcurrentHashMap<String, String>()
        val ssdp = ConcurrentHashMap<String, String>()
        val hints = mutableListOf<String>()

        fun uniqueDevices() = candidatesByIp.values.map { buildDiscoveredDevice(it) }
            .distinctBy { it.id }

        fun snapshot(phase: String, progress: Float): List<DiscoveredKnxDevice> {
            val devices = uniqueDevices()
                .sortedWith(compareBy<DiscoveredKnxDevice> { it.matchTier.sortPriority }.thenBy { it.ipAddress })
            onProgress(ScanProgressUpdate(phase, progress, devices, session.sent, session.accepted,
                session.snapshot(hints.toList()), snap))
            return devices
        }

        if (!snap.isConnectedToLan || binding.localAddress == null) {
            val note = "Kein WLAN oder Ethernet mit IPv4. Bitte mit dem Heimnetz verbinden."
            RemoteDebugLogger.log(LogLevel.WARN, "Discovery", note)
            return@withContext snapshot(note, 1f)
        }
        if (target != null && !session.canContact(target)) {
            return@withContext snapshot("Bitte eine gültige private IPv4-Adresse des KNX-Gateways eingeben.", 1f)
        }
        RemoteDebugLogger.log(LogLevel.INFO, "Discovery",
            "KNX-Suche auf ${snap.interfaceName} (${snap.localIpv4}, ${snap.subnetCidrLabel})")
        snapshot("Bereite KNX-Suche vor …", 0.02f)

        fun mergeKnxFrame(reply: GatewayReply) {
            val (frame, resolvedIp, resolvedPort, vectorLabel, elapsedMs) = reply
            val acc = candidatesByIp.getOrPut(resolvedIp) {
                CandidateAccumulator(ipAddress = resolvedIp, port = resolvedPort)
            }
            if (frame.controlEndpointPort != null) acc.port = resolvedPort
            if (acc.friendlyName.isBlank() || !frame.friendlyName.startsWith("KNXnet/IP Gerät (")) {
                acc.friendlyName = frame.friendlyName
            }
            if (frame.individualAddress != "0.0.0" || acc.individualAddress == "0.0.0") {
                acc.individualAddress = frame.individualAddress
            }
            acc.knxMedium = frame.knxMedium
            if (frame.serialNumberHex.isNotBlank() && frame.serialNumberHex != "0000:00000000") {
                acc.serialNumberHex = frame.serialNumberHex
            }
            if (frame.explicitManufacturerCode != null) {
                acc.explicitMfrCode = frame.explicitManufacturerCode
            }
            if (frame.macAddress.isNotBlank() && frame.macAddress != "00:00:00:00:00:00") {
                acc.macAddress = frame.macAddress
            }
            if (frame.multicastAddress.isNotBlank()) {
                acc.multicastAddress = frame.multicastAddress
            }
            if (frame.projectInstallationId != 0) {
                acc.projectInstallationId = frame.projectInstallationId
            }
            acc.programmingModeActive = acc.programmingModeActive || frame.programmingModeActive
            if (frame.busVoltageOk != null) acc.busVoltageOk = frame.busVoltageOk
            if (frame.maxApduLength != null) acc.maxApduLength = frame.maxApduLength
            if (frame.maskVersionHex != null) acc.maskVersionHex = frame.maskVersionHex
            if (frame.ipConfigSummary != null) acc.ipConfigSummary = frame.ipConfigSummary

            for (fam in frame.serviceFamilies) {
                val prev = acc.serviceFamilies[fam.familyId]
                if (prev == null) {
                    acc.serviceFamilies[fam.familyId] = fam
                } else {
                    acc.serviceFamilies[fam.familyId] = fam.copy(
                        version = maxOf(prev.version, fam.version),
                        requiresSecurity = prev.requiresSecurity || fam.requiresSecurity
                    )
                }
            }
            acc.additionalTunnelAddresses.addAll(frame.additionalTunnelAddresses)
            for (slot in frame.tunnelSlots) {
                acc.tunnelSlots[slot.individualAddress] = slot
            }
            acc.discoveryVectors.add(vectorLabel)
            if (elapsedMs < acc.bestResponseTimeMs) {
                acc.bestResponseTimeMs = elapsedMs
            }
        }

        var lock: WifiManager.MulticastLock? = null
        var cleanups = emptyList<() -> Unit>()
        try {
            if (snap.transportLabel == "WLAN") {
                try {
                    val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    lock = wifi?.createMulticastLock("merten-knx-discovery-lock")
                    if (lock != null) lock.acquire() else session.issues.add("Kein WLAN-Multicast-Lock")
                } catch (e: Exception) {
                    session.issues.add("WLAN-Multicast-Lock", e)
                }
            }

            cleanups = startNsdListeners(context, mdns, session.issues)
            val group = InetAddress.getByName(KnxProtocolParser.KNX_MULTICAST_IP)
            MulticastSocket(null).use { socket ->
                bindLanSocket(socket, binding, session.issues)
                socket.broadcast = true
                val local = binding.localAddress.address
                val port = socket.localPort
                val description = KnxProtocolParser.buildDescriptionRequest(local, port)
                val extended = KnxProtocolParser.buildSearchRequestExtended(local, port, true)
                val search = KnxProtocolParser.buildSearchRequest(local, port)
                val bare = KnxProtocolParser.buildSearchRequestExtended(local, port, false)
                val auto = KnxProtocolParser.buildSearchRequest(ByteArray(4), 0)

                fun send(payload: ByteArray, ip: String, destPort: Int = KnxProtocolParser.KNX_PORT,
                         groupRequest: Boolean = false) {
                    try {
                        socket.send(DatagramPacket(payload, payload.size, InetAddress.getByName(ip), destPort))
                        session.sent(groupRequest)
                    } catch (e: Exception) {
                        val stage = when (ip) {
                            KnxProtocolParser.KNX_MULTICAST_IP -> "Multicast senden"
                            snap.broadcastIpv4 -> "Broadcast senden"
                            else -> "Direktanfrage senden"
                        }
                        session.sendFailed(stage, e)
                    }
                }

                openGroupSocket(binding, group, session.issues).use { listener ->
                    val groupSearch = KnxDiscoverySession.multicastReplyRequest(listener != null)
                    val incoming = Channel<ReceivedPacket>(capacity = 64)
                    coroutineScope {
                        val receivers = listOfNotNull(
                            launch { receivePackets(socket, false, incoming, session.issues) },
                            listener?.let { joined ->
                                launch { receivePackets(joined, true, incoming, session.issues) }
                            }
                        )
                        val ssdpJob = launch { discoverSsdpControllers(binding, ssdp, session.issues) }
                        val enriched = mutableSetOf<Pair<String, Int>>()

                        // Only this coroutine mutates the devices and publishes progress.
                        fun handle(packet: ReceivedPacket) {
                            val reply = session.accept(packet) ?: return
                            mergeKnxFrame(reply)
                            if (session.canContact(reply.ip) && reply.ip == packet.ip &&
                                enriched.add(reply.ip to reply.port)
                            ) {
                                // The advertised control port need not be the discovery port.
                                send(description, reply.ip, reply.port)
                                send(extended, reply.ip)
                            }
                        }

                        fun searchLan() {
                            val multicast = KnxProtocolParser.KNX_MULTICAST_IP
                            if (groupSearch != null) send(groupSearch, multicast, groupRequest = true)
                            send(search, multicast)
                            send(bare, multicast)
                            send(extended, multicast)
                            send(auto, multicast)
                            if (snap.broadcastIpv4 != "255.255.255.255") {
                                send(search, snap.broadcastIpv4)
                                if (groupSearch != null) send(groupSearch, snap.broadcastIpv4, groupRequest = true)
                            }
                            if (target != null) {
                                send(search, target)
                                send(extended, target)
                                send(description, target)
                                send(KnxProtocolParser.buildDescriptionRequest(ByteArray(4), 0), target)
                            }
                        }

                        try {
                            snapshot("Suche InSideControl und andere KNX/IP-Gateways …", 0.05f)
                            searchLan()
                            val neighbors = NetworkEnvironmentInspector
                                .computeSubnetHostIps(snap.localIpv4, snap.cidrPrefix)
                                .filter { it != target && session.canContact(it) }
                            val batches = neighbors.chunked(28)
                            batches.forEachIndexed { index, batch ->
                                ensureActive()
                                for (ip in batch) send(description, ip)
                                delay(18)
                                repeat(16) {
                                    val packet = incoming.tryReceive().getOrNull()
                                    if (packet != null) handle(packet)
                                }
                                snapshot("KNX-Direktanfragen im lokalen Netz (${index + 1}/${batches.size})",
                                    0.05f + 0.12f * (index + 1) / batches.size)
                            }

                            // Keep receivers open for a full response window after the repeated search.
                            val repeatAt = nowMs() + 1_000L
                            var deadline = repeatAt + KnxDiscoverySession.LISTEN_MS
                            var repeated = false
                            var nextProgress = 0L
                            while (isActive) {
                                val now = nowMs()
                                if (!repeated && now >= repeatAt) {
                                    searchLan()
                                    repeated = true
                                    deadline = nowMs() + KnxDiscoverySession.LISTEN_MS
                                }
                                val left = deadline - now
                                if (left <= 0) break
                                if (now >= nextProgress) {
                                    val seconds = (left + 999) / 1000
                                    val label = if (session.snapshot().groupRequestSent)
                                        "Warte auf KNX-Antworten, auch von alten IPs · $seconds s"
                                    else "Warte auf KNX-Antworten · $seconds s"
                                    snapshot(label, 0.18f + 0.70f * (1f - left / 11_000f).coerceIn(0f, 1f))
                                    nextProgress = now + 250L
                                }
                                val packet = withTimeoutOrNull(minOf(left, 200L)) { incoming.receive() }
                                if (packet != null) handle(packet)
                            }
                        } finally {
                            receivers.forEach { it.cancel() }
                            socket.close()
                            listener?.close()
                            ssdpJob.cancel()
                            incoming.cancel()
                        }
                    }
                }
            }

            // Controllers can advertise their own name but have no KNXnet/IP service enabled.
            // Keep those hints separate from confirmed KNX devices, even if a TCP port is open.
            val announced = (mdns.keys.toList() + ssdp.keys).filter { session.canContact(it) }.distinct().take(16)
            val endpoints = (candidatesByIp.keys + listOfNotNull(target) + announced)
                .distinct().filter { session.canContact(it) }
            if (endpoints.isNotEmpty()) {
                snapshot("Prüfe erkannte Geräte und Controller-Hinweise …", 0.92f)
                endpoints.chunked(6).forEach { batch ->
                    coroutineScope {
                        batch.map { ip ->
                            async {
                                val tcp = probeTcpPort(binding.network, ip,
                                    candidatesByIp[ip]?.port ?: KnxProtocolParser.KNX_PORT, 500)
                                Triple(ip, tcp, probeHttpSignature(binding.network, ip))
                            }
                        }.awaitAll()
                    }.forEach { (ip, tcp, web) ->
                        val acc = candidatesByIp[ip]
                        val sources = listOfNotNull(
                            if (ssdp.containsKey(ip)) "SSDP" else null,
                            if (mdns.containsKey(ip)) "mDNS" else null
                        )
                        if (acc != null) {
                            acc.tcpKnxSupported = tcp
                            acc.discoveryVectors.addAll(sources)
                            acc.httpWebUiUrl = web?.first
                            acc.httpServerTitle = web?.second
                            if (web != null) acc.discoveryVectors.add("Web-UI")
                        } else {
                            val name = listOfNotNull(mdns[ip], ssdp[ip], web?.second)
                                .firstOrNull { looksLikeMertenOrKnxHint(it) }
                            if (name != null || sources.isNotEmpty() || tcp) {
                                val via = sources + listOfNotNull(
                                    if (tcp) "TCP 3671" else null, if (web != null) "HTTP" else null)
                                hints += "$ip · ${name?.take(64) ?: "Controller"} (${via.joinToString()})"
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            session.issues.add("Netzwerkzugriff abgebrochen", e)
        } finally {
            cleanups.forEach { cleanup ->
                try { cleanup() } catch (e: Exception) { session.issues.add("mDNS beenden", e) }
            }
            try {
                lock?.takeIf { it.isHeld }?.release()
            } catch (e: Exception) {
                session.issues.add("Multicast-Lock freigeben", e)
            }
        }
        val confirmed = uniqueDevices()
        val outside = confirmed.count { !session.isLocal(it.ipAddress) }
        val result = session.resultLabel(confirmed.size, outside, hints.size)
        val metrics = session.snapshot()
        RemoteDebugLogger.log(if (metrics.issues.isEmpty()) LogLevel.INFO else LogLevel.WARN,
            "Discovery", "$result Gesendet ${session.sent}, Sendefehler ${metrics.sendFailures}, " +
                "UDP ${metrics.rawPackets}, KNX ${session.accepted}, verworfen ${metrics.rejected}, " +
                "sonstige ${metrics.unrelated}, Gruppenempfang ${metrics.groupReplies}, " +
                "Gruppenanfrage ${metrics.groupRequestSent}. ${metrics.issues.joinToString()}")
        snapshot(result, 1f)
    }

    private fun nowMs() = System.nanoTime() / 1_000_000L

    private fun bindLanSocket(socket: MulticastSocket, binding: ResolvedLanBinding, issues: DiscoveryIssues) {
        socket.soTimeout = 200
        binding.network?.bindSocket(socket)
        socket.bind(InetSocketAddress(requireNotNull(binding.localAddress), 0))
        try {
            socket.timeToLive = 1
            binding.networkInterface?.let { socket.networkInterface = it }
        } catch (e: Exception) {
            // The socket remains bound to the selected LAN for direct KNX requests.
            issues.add("Multicast-Schnittstelle", e)
        }
    }

    private fun openGroupSocket(
        binding: ResolvedLanBinding,
        group: InetAddress,
        issues: DiscoveryIssues
    ): MulticastSocket? {
        var opened: MulticastSocket? = null
        return try {
            val iface = requireNotNull(binding.networkInterface)
            val sock = MulticastSocket(null)
            opened = sock
            sock.reuseAddress = true
            sock.soTimeout = 200
            binding.network?.bindSocket(sock)
            sock.bind(InetSocketAddress(KnxProtocolParser.KNX_PORT))
            sock.joinGroup(InetSocketAddress(group, KnxProtocolParser.KNX_PORT), iface)
            sock
        } catch (e: Exception) {
            opened?.close()
            issues.add("Multicast-Empfang nicht verfügbar", e)
            null
        }
    }

    private suspend fun receivePackets(
        socket: DatagramSocket,
        group: Boolean,
        inbox: Channel<ReceivedPacket>,
        issues: DiscoveryIssues
    ) {
        val buf = ByteArray(4096)
        while (currentCoroutineContext().isActive) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (e: Exception) {
                if (currentCoroutineContext().isActive && !socket.isClosed) {
                    issues.add(if (group) "Multicast-Empfang" else "UDP-Empfang", e)
                }
                break
            }
            val ip = (packet.address as? Inet4Address)?.hostAddress ?: continue
            inbox.send(ReceivedPacket(ip, packet.port, buf.copyOf(packet.length), group))
        }
    }

    private fun buildDiscoveredDevice(acc: CandidateAccumulator): DiscoveredKnxDevice {
        val families = acc.serviceFamilies.values.sortedBy { it.familyId }
        val supportsRouting = families.any { it.familyId == 0x05 }
        val supportsSecure = families.any { it.familyId == 0x09 || it.requiresSecurity }
        val supportsObjectServer = families.any { it.familyId == 0x08 }

        val classification = KnxVendorClassifier.classify(
            friendlyName = acc.friendlyName,
            serialNumberHex = acc.serialNumberHex,
            explicitMfrCode = acc.explicitMfrCode,
            macAddress = acc.macAddress,
            supportsRouting = supportsRouting,
            supportsSecure = supportsSecure,
            supportsObjectServer = supportsObjectServer,
            httpServerTitle = acc.httpServerTitle
        )

        val topologyRole = KnxVendorClassifier.describeTopologyRole(
            individualAddress = acc.individualAddress,
            supportsRouting = supportsRouting
        )

        val stableId = if (acc.macAddress.isNotBlank() && acc.macAddress != "00:00:00:00:00:00") {
            "mac_" + acc.macAddress.lowercase(Locale.ROOT).replace(":", "_")
        } else {
            "ip_" + acc.ipAddress.replace(".", "_") + "_${acc.port}"
        }

        val resolvedMfrCode = acc.explicitMfrCode
            ?: KnxVendorClassifier.parseSerialManufacturerPrefix(acc.serialNumberHex)

        return DiscoveredKnxDevice(
            id = stableId,
            ipAddress = acc.ipAddress,
            port = acc.port,
            friendlyName = acc.friendlyName.ifBlank { classification.detectedModelHint },
            individualAddress = acc.individualAddress,
            topologyRole = topologyRole,
            knxMedium = acc.knxMedium,
            serialNumberHex = acc.serialNumberHex,
            knxManufacturerCode = resolvedMfrCode,
            macAddress = acc.macAddress.ifBlank { "unbekannt" },
            multicastAddress = acc.multicastAddress,
            projectInstallationId = acc.projectInstallationId,
            programmingModeActive = acc.programmingModeActive,
            busVoltageOk = acc.busVoltageOk,
            maxApduLength = acc.maxApduLength,
            maskVersionHex = acc.maskVersionHex,
            serviceFamilies = families,
            additionalTunnelAddresses = acc.additionalTunnelAddresses.toList(),
            tunnelSlots = acc.tunnelSlots.values.sortedBy { it.individualAddress },
            ipConfigSummary = acc.ipConfigSummary,
            httpWebUiUrl = acc.httpWebUiUrl,
            httpServerTitle = acc.httpServerTitle,
            tcpKnxSupported = acc.tcpKnxSupported,
            discoveryVectors = acc.discoveryVectors.toSet(),
            vendorName = classification.vendorName,
            detectedModelHint = classification.detectedModelHint,
            matchTier = classification.matchTier,
            matchReasons = classification.matchReasons,
            responseTimeMs = if (acc.bestResponseTimeMs == Long.MAX_VALUE) 0L else acc.bestResponseTimeMs,
            lastSeenLabel = SimpleDateFormat("HH:mm:ss", Locale.GERMANY).format(Date())
        )
    }

    private fun startNsdListeners(
        context: Context,
        sink: ConcurrentHashMap<String, String>,
        issues: DiscoveryIssues
    ): List<() -> Unit> {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return emptyList()
        val serviceTypes = listOf("_knx._tcp.", "_http._tcp.")
        val cleanups = mutableListOf<() -> Unit>()

        for (svcType in serviceTypes) {
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {}
                override fun onServiceFound(service: NsdServiceInfo) {
                    val name = service.serviceName.orEmpty()
                    if (svcType == "_knx._tcp." || looksLikeMertenOrKnxHint(name)) {
                        @Suppress("DEPRECATION")
                        runCatching {
                            nsd.resolveService(service, object : NsdManager.ResolveListener {
                                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { issues.add("mDNS ($errorCode)") }
                                override fun onServiceResolved(resolvedInfo: NsdServiceInfo) {
                                    @Suppress("DEPRECATION")
                                    val hostIp = (resolvedInfo.host as? Inet4Address)?.hostAddress ?: return
                                    sink[hostIp] = "${resolvedInfo.serviceName} ($svcType)"
                                }
                            })
                        }.onFailure { issues.add("mDNS-Auflösung") }
                    }
                }
                override fun onServiceLost(service: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { issues.add("mDNS ($errorCode)") }
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { issues.add("mDNS ($errorCode)") }
            }
            val started = runCatching {
                nsd.discoverServices(svcType, NsdManager.PROTOCOL_DNS_SD, listener)
                true
            }.onFailure { issues.add("mDNS starten") }.getOrDefault(false)
            if (started) {
                cleanups += { nsd.stopServiceDiscovery(listener) }
            }
        }
        return cleanups
    }

    private suspend fun discoverSsdpControllers(
        binding: ResolvedLanBinding,
        results: ConcurrentHashMap<String, String>,
        issues: DiscoveryIssues
    ) {
        try {
            MulticastSocket(null).use { sock ->
                bindLanSocket(sock, binding, issues)
                val query = buildString {
                    append("M-SEARCH * HTTP/1.1\r\n")
                    append("HOST: $SSDP_MULTICAST_IP:$SSDP_PORT\r\n")
                    append("MAN: \"ssdp:discover\"\r\n")
                    append("MX: 1\r\n")
                    append("ST: ssdp:all\r\n\r\n")
                }.toByteArray(StandardCharsets.UTF_8)

                val dest = InetAddress.getByName(SSDP_MULTICAST_IP)
                sock.send(DatagramPacket(query, query.size, dest, SSDP_PORT))

                val deadline = nowMs() + 1_500L
                val buf = ByteArray(1500)
                while (currentCoroutineContext().isActive && nowMs() < deadline) {
                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        sock.receive(pkt)
                        val ip = (pkt.address as? Inet4Address)?.hostAddress ?: continue
                        val text = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8)
                        val serverLine = text.lineSequence()
                            .firstOrNull { it.startsWith("SERVER:", ignoreCase = true) }
                            ?.substringAfter(":")?.trim().orEmpty()
                        if (looksLikeMertenOrKnxHint(text)) {
                            results[ip] = serverLine.ifBlank { "UPnP KNX/Merten Gerät" }
                        }
                    } catch (_: SocketTimeoutException) {
                        // One quiet polling interval does not close the MX response window.
                        continue
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            issues.add("SSDP", e)
        }
    }

    private fun probeTcpPort(network: Network?, ip: String, port: Int, timeoutMs: Int): Boolean {
        return runCatching {
            val socket = network?.socketFactory?.createSocket() ?: Socket()
            socket.use { s ->
                s.connect(InetSocketAddress(ip, port), timeoutMs)
                true
            }
        }.getOrDefault(false)
    }

    private fun probeHttpSignature(network: Network?, ip: String): Pair<String, String?>? {
        for (schemePort in listOf("http://$ip" to 80)) {
            val baseUrl = schemePort.first
            if (!probeTcpPort(network, ip, schemePort.second, 400)) continue
            val title = runCatching {
                val url = URL("$baseUrl/")
                val conn = ((network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 700
                    readTimeout = 700
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "Merten-KNX-Scanner")
                }
                try {
                    val serverHeader = conn.getHeaderField("Server").orEmpty()
                    val stream = if (conn.responseCode in 200..399) conn.inputStream else conn.errorStream
                    val bodySnippet = stream?.bufferedReader()?.use { reader ->
                        val chars = CharArray(4096)
                        val read = reader.read(chars)
                        if (read > 0) String(chars, 0, read) else ""
                    }.orEmpty()
                    val htmlTitle = Regex("""(?is)<title[^>]*>(.*?)</title>""")
                        .find(bodySnippet)
                        ?.groupValues
                        ?.getOrNull(1)
                        ?.replace(Regex("""\s+"""), " ")
                        ?.trim()
                    when {
                        !htmlTitle.isNullOrBlank() -> htmlTitle.take(80)
                        serverHeader.isNotBlank() -> serverHeader.take(80)
                        else -> null
                    }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
            return baseUrl to title
        }
        return null
    }

    private fun looksLikeMertenOrKnxHint(text: String): Boolean {
        if (text.isBlank()) return false
        if (KnxVendorClassifier.isInsideControl(text)) return true
        val l = text.lowercase(Locale.ROOT)
        return listOf(
            "merten",
            "knx",
            "wiser",
            "spacelynk",
            "homelynk",
            "spacelogic",
            "insidecontrol",
            "schneider",
            "weinzierl",
            "eib"
        ).any { it in l }
    }
}
