package de.cekay.mertenknx.knx

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import de.cekay.mertenknx.logging.LogLevel
import de.cekay.mertenknx.logging.RemoteDebugLogger
import kotlinx.coroutines.CoroutineScope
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
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class ScanProgressUpdate(
    val phaseLabel: String,
    val progressFraction: Float,
    val devices: List<DiscoveredKnxDevice>,
    val packetsSent: Int,
    val responsesReceived: Int
)

object KnxDiscoveryEngine {

    private val SSDP_MULTICAST_IP = "239.255.255.250"
    private const val SSDP_PORT = 1900

    private data class CandidateAccumulator(
        var ipAddress: String,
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
        val serviceFamilies: MutableMap<Int, KnxServiceFamilyInfo> = ConcurrentHashMap(),
        val additionalTunnelAddresses: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet()),
        val tunnelSlots: MutableMap<String, KnxTunnelSlot> = ConcurrentHashMap(),
        var ipConfigSummary: String? = null,
        var httpWebUiUrl: String? = null,
        var httpServerTitle: String? = null,
        var tcpKnxSupported: Boolean = false,
        val discoveryVectors: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet()),
        var bestResponseTimeMs: Long = 9999L
    )

    suspend fun runFullDiscovery(
        context: Context,
        manualTargetIp: String? = null,
        onProgress: (ScanProgressUpdate) -> Unit
    ): List<DiscoveredKnxDevice> = withContext(Dispatchers.IO) {
        val scanStartedAt = System.currentTimeMillis()
        val lanBinding = NetworkEnvironmentInspector.inspectActiveLan(context)
        val snap = lanBinding.snapshot

        val cleanManualIp = manualTargetIp?.trim()?.takeIf {
            NetworkEnvironmentInspector.ipv4ToBytes(it) != null
        }

        if (!snap.isConnectedToLan && cleanManualIp == null) {
            RemoteDebugLogger.log(
                LogLevel.WARN,
                "Discovery",
                "Scan abgebrochen: Kein aktives WLAN/Ethernet erkannt."
            )
            onProgress(
                ScanProgressUpdate(
                    phaseLabel = "Kein aktives WLAN oder Ethernet gefunden. Bitte mit dem Heimnetz verbinden.",
                    progressFraction = 1f,
                    devices = emptyList(),
                    packetsSent = 0,
                    responsesReceived = 0
                )
            )
            return@withContext emptyList()
        }

        RemoteDebugLogger.log(
            LogLevel.INFO,
            "Discovery",
            "Starte 5-Stufen Merten KNX Auto-Discovery auf ${snap.interfaceName} (${snap.localIpv4}, Subnetz ${snap.subnetCidrLabel})"
        )

        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicastLock = wifiManager?.createMulticastLock("merten-knx-discovery-lock")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }

        val candidatesByIp = ConcurrentHashMap<String, CandidateAccumulator>()
        val mdnsHintsByIp = ConcurrentHashMap<String, String>()
        var packetsSent = 0
        var responsesReceived = 0

        fun emitSnapshot(phase: String, progress: Float) {
            val built = candidatesByIp.values.map { buildDiscoveredDevice(it) }
                .sortedWith(
                    compareBy<DiscoveredKnxDevice> { it.matchTier.sortPriority }
                        .thenBy { it.ipAddress }
                )
            onProgress(
                ScanProgressUpdate(
                    phaseLabel = phase,
                    progressFraction = progress.coerceIn(0f, 1f),
                    devices = built,
                    packetsSent = packetsSent,
                    responsesReceived = responsesReceived
                )
            )
        }

        fun mergeKnxFrame(
            senderIp: String,
            senderPort: Int,
            frame: ParsedKnxDiscoveryFrame,
            vectorLabel: String,
            elapsedMs: Long
        ) {
            val resolvedIp = frame.controlEndpointIp?.takeIf { it != "0.0.0.0" } ?: senderIp
            val resolvedPort = frame.controlEndpointPort?.takeIf { it > 0 } ?: senderPort
            val acc = candidatesByIp.getOrPut(resolvedIp) {
                CandidateAccumulator(ipAddress = resolvedIp, port = resolvedPort)
            }
            synchronized(acc) {
                acc.ipAddress = resolvedIp
                acc.port = resolvedPort
                if (frame.friendlyName.isNotBlank()) acc.friendlyName = frame.friendlyName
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
                if (elapsedMs in 0 until acc.bestResponseTimeMs) {
                    acc.bestResponseTimeMs = elapsedMs
                }
            }
            responsesReceived++
        }

        val unicastSocket = DatagramSocket(null).apply {
            reuseAddress = true
            soTimeout = 200
            broadcast = true
            val bindAddr = lanBinding.localAddress ?: InetAddress.getByName("0.0.0.0")
            bind(InetSocketAddress(bindAddr, 0))
            lanBinding.network?.let { net -> runCatching { net.bindSocket(this) } }
        }

        // Optional multicast listener on UDP 3671 to capture NAT-mode gateways replying to 224.0.23.12:3671
        val multicastSocket: MulticastSocket? = runCatching {
            MulticastSocket(null).apply {
                reuseAddress = true
                soTimeout = 200
                bind(InetSocketAddress(KnxProtocolParser.KNX_PORT))
                lanBinding.network?.let { net -> runCatching { net.bindSocket(this) } }
                val group = InetAddress.getByName(KnxProtocolParser.KNX_MULTICAST_IP)
                if (lanBinding.networkInterface != null) {
                    joinGroup(InetSocketAddress(group, KnxProtocolParser.KNX_PORT), lanBinding.networkInterface)
                } else {
                    @Suppress("DEPRECATION")
                    joinGroup(group)
                }
            }
        }.getOrNull()

        val nsdCleanups = startNsdListeners(context, mdnsHintsByIp)

        try {
            coroutineScope {
                var keepReceiving = true

                // Receiver 1: Unicast UDP socket listener
                val unicastReceiverJob = launch {
                    val buf = ByteArray(1500)
                    while (isActive && keepReceiving) {
                        try {
                            val pkt = DatagramPacket(buf, buf.size)
                            unicastSocket.receive(pkt)
                            val senderIp = (pkt.address as? Inet4Address)?.hostAddress
                                ?: pkt.address?.hostAddress ?: continue
                            val parsed = KnxProtocolParser.parseDiscoveryFrame(pkt.data, pkt.length)
                            if (parsed != null) {
                                val vector = when (parsed.serviceType) {
                                    KnxProtocolParser.SERVICE_SEARCH_RESPONSE -> "KNX Multicast v1"
                                    KnxProtocolParser.SERVICE_SEARCH_RESPONSE_EXTENDED -> "KNX Extended v2"
                                    KnxProtocolParser.SERVICE_DESCRIPTION_RESPONSE -> "KNX Unicast Direkt"
                                    else -> "KNXnet/IP"
                                }
                                val rtt = (System.currentTimeMillis() - scanStartedAt).coerceAtLeast(1L)
                                mergeKnxFrame(senderIp, pkt.port, parsed, vector, rtt)
                                emitSnapshot("Antwort von $senderIp (${parsed.friendlyName})...", 0.45f)
                            }
                        } catch (_: SocketTimeoutException) {
                            // Normal polling window
                        } catch (_: Throwable) {
                            if (!keepReceiving) break
                        }
                    }
                }

                // Receiver 2: Multicast 224.0.23.12:3671 listener (catches NAT-mode responses)
                val multicastReceiverJob = launch {
                    val mSock = multicastSocket ?: return@launch
                    val buf = ByteArray(1500)
                    while (isActive && keepReceiving) {
                        try {
                            val pkt = DatagramPacket(buf, buf.size)
                            mSock.receive(pkt)
                            val senderIp = (pkt.address as? Inet4Address)?.hostAddress
                                ?: pkt.address?.hostAddress ?: continue
                            if (senderIp == snap.localIpv4) continue
                            val parsed = KnxProtocolParser.parseDiscoveryFrame(pkt.data, pkt.length)
                            if (parsed != null) {
                                val rtt = (System.currentTimeMillis() - scanStartedAt).coerceAtLeast(1L)
                                mergeKnxFrame(senderIp, pkt.port, parsed, "KNX Multicast NAT", rtt)
                            }
                        } catch (_: SocketTimeoutException) {
                        } catch (_: Throwable) {
                            if (!keepReceiving) break
                        }
                    }
                }

                val localIpBytes = NetworkEnvironmentInspector.ipv4ToBytes(snap.localIpv4)
                    ?: byteArrayOf(0, 0, 0, 0)
                val zeroIpBytes = byteArrayOf(0, 0, 0, 0)
                val localPort = unicastSocket.localPort

                val searchV1 = KnxProtocolParser.buildSearchRequest(localIpBytes, localPort)
                val searchV1Nat = KnxProtocolParser.buildSearchRequest(zeroIpBytes, 0)
                val searchV2Bare = KnxProtocolParser.buildSearchRequestExtended(localIpBytes, localPort, false)
                val searchV2Dibs = KnxProtocolParser.buildSearchRequestExtended(localIpBytes, localPort, true)
                val descReq = KnxProtocolParser.buildDescriptionRequest(localIpBytes, localPort)
                val descReqNat = KnxProtocolParser.buildDescriptionRequest(zeroIpBytes, 0)

                fun sendUdpSafe(payload: ByteArray, targetIp: String, port: Int = KnxProtocolParser.KNX_PORT) {
                    runCatching {
                        val addr = InetAddress.getByName(targetIp)
                        unicastSocket.send(DatagramPacket(payload, payload.size, addr, port))
                        packetsSent++
                    }
                }

                // STAGE 1: KNXnet/IP Multicast (224.0.23.12:3671) & Directed Broadcast
                emitSnapshot("Stufe 1/4: KNXnet/IP Multicast (224.0.23.12:3671) & Core v2 Extended Search...", 0.15f)
                val multicastTargets = buildList {
                    add(KnxProtocolParser.KNX_MULTICAST_IP)
                    if (snap.isConnectedToLan && snap.broadcastIpv4 != "255.255.255.255") {
                        add(snap.broadcastIpv4)
                    }
                    if (cleanManualIp != null) {
                        add(cleanManualIp)
                    }
                }

                repeat(2) {
                    for (target in multicastTargets) {
                        sendUdpSafe(searchV1, target)
                        sendUdpSafe(searchV2Bare, target)
                        sendUdpSafe(searchV2Dibs, target)
                        if (multicastSocket != null) {
                            sendUdpSafe(searchV1Nat, target)
                        }
                    }
                    if (cleanManualIp != null) {
                        sendUdpSafe(descReq, cleanManualIp)
                        sendUdpSafe(descReqNat, cleanManualIp)
                    }
                    delay(140)
                }

                // STAGE 2: SSDP / UPnP Probe in parallel with Unicast KNX Subnet Sweep
                val ssdpJob = async {
                    discoverSsdpControllers(lanBinding.network)
                }

                // STAGE 3: Fast Unicast Subnet Sweep (UDP 3671 DESCRIPTION_REQUEST) — immune to Wi-Fi multicast drops!
                val hostIps = buildList {
                    if (cleanManualIp != null) add(cleanManualIp)
                    if (snap.isConnectedToLan) {
                        addAll(NetworkEnvironmentInspector.computeSubnetHostIps(snap.localIpv4, snap.cidrPrefix))
                    }
                }.distinct()

                if (hostIps.isNotEmpty()) {
                    val chunks = hostIps.chunked(28)
                    chunks.forEachIndexed { idx, batch ->
                        val frac = 0.25f + (0.45f * (idx + 1) / chunks.size.toFloat())
                        emitSnapshot(
                            "Stufe 2/4: Unicast-Direktscan im Subnetz (${minOf((idx + 1) * 28, hostIps.size)}/${hostIps.size} IPs auf UDP 3671)...",
                            frac
                        )
                        for (ip in batch) {
                            sendUdpSafe(descReq, ip)
                        }
                        delay(18)
                    }
                }

                // Wait window for incoming UDP replies + send targeted enrichment requests to discovered hosts
                emitSnapshot("Stufe 3/4: Detail-Abfrage (Tunnel-Slots, Busspannung & Zusatzadressen)...", 0.78f)
                delay(320)
                for (foundIp in candidatesByIp.keys.toList()) {
                    sendUdpSafe(descReq, foundIp)
                    sendUdpSafe(searchV2Dibs, foundIp)
                }
                delay(350)

                val ssdpHits = runCatching { ssdpJob.await() }.getOrDefault(emptyMap())

                // Merge any SSDP or mDNS Merten/Wiser/spaceLYnk controllers
                val extraControllerIps = (ssdpHits.keys + mdnsHintsByIp.keys + listOfNotNull(cleanManualIp)).distinct()
                for (ip in extraControllerIps) {
                    val hintText = listOfNotNull(ssdpHits[ip], mdnsHintsByIp[ip]).joinToString(" • ")
                    if (candidatesByIp.containsKey(ip)) {
                        candidatesByIp[ip]?.let { acc ->
                            if (ssdpHits.containsKey(ip)) acc.discoveryVectors.add("SSDP/UPnP")
                            if (mdnsHintsByIp.containsKey(ip)) acc.discoveryVectors.add("mDNS")
                            if (acc.httpServerTitle.isNullOrBlank() && hintText.isNotBlank()) {
                                acc.httpServerTitle = hintText.take(100)
                            }
                        }
                    } else if (looksLikeMertenOrKnxHint(hintText) || ip == cleanManualIp) {
                        // Probe TCP 3671 + HTTP before adding non-UDP controller (e.g. Wiser / spaceLYnk / TCP-only Secure)
                        val tcp3671 = probeTcpPort(lanBinding.network, ip, KnxProtocolParser.KNX_PORT, 550)
                        val httpProbe = probeHttpSignature(lanBinding.network, ip)
                        if (tcp3671 || (httpProbe != null && looksLikeMertenOrKnxHint("${httpProbe.second} $hintText"))) {
                            val acc = CandidateAccumulator(
                                ipAddress = ip,
                                port = KnxProtocolParser.KNX_PORT,
                                friendlyName = httpProbe?.second?.takeIf { it.isNotBlank() }
                                    ?: hintText.ifBlank { "KNX IP Controller ($ip)" },
                                tcpKnxSupported = tcp3671,
                                httpWebUiUrl = httpProbe?.first,
                                httpServerTitle = httpProbe?.second ?: hintText.takeIf { it.isNotBlank() }
                            )
                            if (tcp3671) acc.discoveryVectors.add("TCP 3671")
                            if (ssdpHits.containsKey(ip)) acc.discoveryVectors.add("SSDP/UPnP")
                            if (mdnsHintsByIp.containsKey(ip)) acc.discoveryVectors.add("mDNS")
                            if (httpProbe != null) acc.discoveryVectors.add("HTTP Web-UI")
                            candidatesByIp[ip] = acc
                        }
                    }
                }

                // STAGE 4: Enrich all discovered KNX gateways with TCP 3671 & Web-UI check (Wiser / spaceLYnk / Router Web)
                val finalCandidates = candidatesByIp.values.toList()
                if (finalCandidates.isNotEmpty()) {
                    emitSnapshot("Stufe 4/4: Prüfe KNX-TCP/Secure & Web-Oberflächen (${finalCandidates.size} Geräte)...", 0.90f)
                    finalCandidates.map { acc ->
                        async {
                            val tcpOpen = probeTcpPort(lanBinding.network, acc.ipAddress, acc.port, 500)
                            val httpInfo = probeHttpSignature(lanBinding.network, acc.ipAddress)
                            synchronized(acc) {
                                acc.tcpKnxSupported = acc.tcpKnxSupported || tcpOpen
                                if (httpInfo != null) {
                                    acc.httpWebUiUrl = httpInfo.first
                                    if (!httpInfo.second.isNullOrBlank()) {
                                        acc.httpServerTitle = httpInfo.second
                                    }
                                    acc.discoveryVectors.add("Web-UI")
                                }
                                mdnsHintsByIp[acc.ipAddress]?.let {
                                    acc.discoveryVectors.add("mDNS")
                                }
                            }
                        }
                    }.awaitAll()
                }

                keepReceiving = false
                runCatching { unicastSocket.close() }
                runCatching { multicastSocket?.close() }
                unicastReceiverJob.cancel()
                multicastReceiverJob.cancel()
            }
        } finally {
            nsdCleanups.forEach { cleanup -> runCatching { cleanup() } }
            runCatching { unicastSocket.close() }
            runCatching { multicastSocket?.close() }
            runCatching {
                if (multicastLock?.isHeld == true) multicastLock.release()
            }
        }

        val finalDevices = candidatesByIp.values
            .map { buildDiscoveredDevice(it) }
            .sortedWith(
                compareBy<DiscoveredKnxDevice> { it.matchTier.sortPriority }
                    .thenBy { it.ipAddress }
            )

        val totalMs = System.currentTimeMillis() - scanStartedAt
        val mertenCount = finalDevices.count { it.matchTier != MertenMatchTier.STANDARD_KNX_GATEWAY }
        RemoteDebugLogger.log(
            LogLevel.INFO,
            "Discovery",
            "Scan abgeschlossen in ${totalMs}ms: ${finalDevices.size} KNX-Gerät(e) gefunden ($mertenCount Merten/OEM), $packetsSent Pakete gesendet, $responsesReceived Antworten."
        )

        val summaryLabel = when {
            finalDevices.isEmpty() -> "Scan abgeschlossen (${totalMs} ms) — Keine KNXnet/IP Schnittstelle im Subnetz ${snap.subnetCidrLabel} gefunden."
            mertenCount > 0 -> "Merten KNX Anlage erkannt: $mertenCount Merten/OEM-Gateway(s) (${finalDevices.size} KNX-Geräte gesamt)"
            else -> "${finalDevices.size} KNXnet/IP Schnittstelle(n) im Netzwerk erkannt"
        }

        onProgress(
            ScanProgressUpdate(
                phaseLabel = summaryLabel,
                progressFraction = 1f,
                devices = finalDevices,
                packetsSent = packetsSent,
                responsesReceived = responsesReceived
            )
        )

        finalDevices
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
            responseTimeMs = if (acc.bestResponseTimeMs == 9999L) 0L else acc.bestResponseTimeMs,
            lastSeenLabel = SimpleDateFormat("HH:mm:ss", Locale.GERMANY).format(Date())
        )
    }

    private fun startNsdListeners(
        context: Context,
        sink: ConcurrentHashMap<String, String>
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
                                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                                override fun onServiceResolved(resolvedInfo: NsdServiceInfo) {
                                    @Suppress("DEPRECATION")
                                    val hostIp = (resolvedInfo.host as? Inet4Address)?.hostAddress ?: return
                                    sink[hostIp] = "${resolvedInfo.serviceName} ($svcType)"
                                }
                            })
                        }
                    }
                }
                override fun onServiceLost(service: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
            val started = runCatching {
                nsd.discoverServices(svcType, NsdManager.PROTOCOL_DNS_SD, listener)
                true
            }.getOrDefault(false)
            if (started) {
                cleanups += { nsd.stopServiceDiscovery(listener) }
            }
        }
        return cleanups
    }

    private fun discoverSsdpControllers(network: Network?): Map<String, String> {
        val results = mutableMapOf<String, String>()
        val sock = runCatching {
            DatagramSocket().apply {
                soTimeout = 350
                network?.let { runCatching { it.bindSocket(this) } }
            }
        }.getOrNull() ?: return results

        try {
            val query = buildString {
                append("M-SEARCH * HTTP/1.1\r\n")
                append("HOST: $SSDP_MULTICAST_IP:$SSDP_PORT\r\n")
                append("MAN: \"ssdp:discover\"\r\n")
                append("MX: 1\r\n")
                append("ST: ssdp:all\r\n\r\n")
            }.toByteArray(StandardCharsets.UTF_8)

            val dest = InetAddress.getByName(SSDP_MULTICAST_IP)
            runCatching { sock.send(DatagramPacket(query, query.size, dest, SSDP_PORT)) }

            val deadline = System.currentTimeMillis() + 750L
            val buf = ByteArray(1500)
            while (System.currentTimeMillis() < deadline) {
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
                    break
                } catch (_: Throwable) {
                    break
                }
            }
        } finally {
            runCatching { sock.close() }
        }
        return results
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
                    instanceFollowRedirects = true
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
