package de.cekay.mertenknx.knx

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/** Immutable per-scan counters. These count KNX sockets only, excluding our own echoes. */
data class DiscoveryDiagnostics(
    val rawPackets: Int = 0,
    val rejected: Int = 0,
    val unrelated: Int = 0,
    val groupReplies: Int = 0,
    val groupRequestSent: Boolean = false,
    val sendFailures: Int = 0,
    val issues: List<String> = emptyList(),
    val controllerHints: List<String> = emptyList()
)

internal class DiscoveryIssues {
    private val counts = linkedMapOf<String, Int>()

    @Synchronized
    fun add(stage: String, error: Exception? = null) {
        val key = if (error == null) stage else "$stage (${error.javaClass.simpleName})"
        counts[key] = (counts[key] ?: 0) + 1
    }

    @Synchronized
    fun summary(): List<String> = counts.map { (key, count) ->
        if (count > 1) "$key ×$count" else key
    }
}

internal data class ReceivedPacket(
    val ip: String,
    val port: Int,
    val payload: ByteArray,
    val viaGroupSocket: Boolean,
    val receivedNs: Long = System.nanoTime()
)

internal data class GatewayReply(
    val frame: ParsedKnxDiscoveryFrame,
    val ip: String,
    val port: Int,
    val vector: String,
    val elapsedMs: Long
)

internal class KnxDiscoverySession(
    val lan: LocalLanSnapshot,
    val manualIp: String?,
    private val startedNs: Long = System.nanoTime()
) {
    companion object {
        const val LISTEN_MS = 10_000L

        // ISO 22510 §5.2.4.2: advertise the system setup group as the *reply* endpoint.
        // 0.0.0.0:0 means route back to the sender, so it cannot substitute for this HPAI.
        fun multicastReplyRequest(joined: Boolean): ByteArray? {
            if (!joined) return null
            return KnxProtocolParser.buildSearchRequest(
                requireNotNull(NetworkEnvironmentInspector.ipv4ToBytes(KnxProtocolParser.KNX_MULTICAST_IP)),
                KnxProtocolParser.KNX_PORT
            )
        }
    }

    val issues = DiscoveryIssues()
    var sent = 0
        private set
    var accepted = 0
        private set
    private var raw = 0
    private var rejected = 0
    private var unrelated = 0
    private var viaGroup = 0
    private var groupSent = false
    private var failures = 0

    fun sent(groupRequest: Boolean) {
        sent++
        if (groupRequest) groupSent = true
    }

    fun sendFailed(stage: String, error: Exception) {
        failures++
        issues.add(stage, error)
    }

    fun snapshot(hints: List<String> = emptyList()) = DiscoveryDiagnostics(
        raw, rejected, unrelated, viaGroup, groupSent, failures, issues.summary(), hints
    )

    fun isLocal(address: String) =
        NetworkEnvironmentInspector.isInSubnet(lan.localIpv4, lan.cidrPrefix, address)

    // Off-subnet multicast replies are useful even when there is no return route.
    // Never initiate follow-ups to an arbitrary endpoint advertised in a datagram.
    fun canContact(address: String): Boolean =
        address != lan.localIpv4 && address != lan.broadcastIpv4 &&
            NetworkEnvironmentInspector.isValidTargetIpv4(address) &&
            (address == manualIp || isLocal(address))

    fun accept(packet: ReceivedPacket): GatewayReply? {
        if (packet.ip == lan.localIpv4) return null
        raw++
        val bytes = packet.payload
        val service = if (bytes.size >= 4) {
            ((bytes[2].toInt() and 255) shl 8) or (bytes[3].toInt() and 255)
        } else null
        // Traffic on the shared port can include routing indications or other clients' searches.
        if (bytes.size >= 6 && bytes[0].toInt() == 6 && bytes[1].toInt() == 0x10 &&
            service != KnxProtocolParser.SERVICE_SEARCH_RESPONSE &&
            service != KnxProtocolParser.SERVICE_SEARCH_RESPONSE_EXTENDED &&
            service != KnxProtocolParser.SERVICE_DESCRIPTION_RESPONSE
        ) {
            unrelated++
            return null
        }
        val frame = try {
            KnxProtocolParser.parseDiscoveryFrame(bytes)
        } catch (e: Exception) {
            issues.add("KNX-Parser", e)
            null
        }
        if (frame == null) {
            rejected++
            return null
        }
        val ip = frame.controlEndpointIp ?: packet.ip
        val port = frame.controlEndpointPort ?: packet.port
        val endpoint = NetworkEnvironmentInspector.ipv4ToInt(ip)
        if (endpoint == null || (endpoint ushr 24) !in 1..223 || (endpoint ushr 24) == 127 ||
            ip == lan.localIpv4 || ip == lan.broadcastIpv4 || port !in 1..65535
        ) {
            rejected++
            return null
        }
        accepted++
        if (packet.viaGroupSocket) viaGroup++
        val vector = when {
            packet.viaGroupSocket -> "KNX Gruppenempfang"
            service == KnxProtocolParser.SERVICE_DESCRIPTION_RESPONSE -> "KNX Beschreibung"
            service == KnxProtocolParser.SERVICE_SEARCH_RESPONSE_EXTENDED -> "KNX Suche v2"
            else -> "KNX Suche v1"
        }
        return GatewayReply(frame, ip, port, vector,
            TimeUnit.NANOSECONDS.toMillis(packet.receivedNs - startedNs).coerceAtLeast(1L))
    }

    fun resultLabel(found: Int, outside: Int, hints: Int): String = when {
        found > 0 && outside > 0 -> "$found KNX-Geräte erkannt, davon $outside außerhalb des Subnetzes."
        found > 0 -> "$found KNX-Gerät(e) per KNXnet/IP bestätigt."
        sent == 0 -> "Keine KNX-Anfrage gesendet. Netzwerk und Berechtigungen prüfen."
        hints > 0 -> "Controller-Hinweise vorhanden, bisher keine bestätigte KNX-Antwort."
        rejected > 0 -> "UDP-Daten empfangen, aber keine gültige KNX-Antwort erkannt."
        !groupSent -> "Keine KNX-Antwort. Suche nach alten IPs über Multicast eingeschränkt."
        else -> "Keine KNX-Antwort auf ${lan.interfaceName} (${lan.subnetCidrLabel})."
    }
}

/** Measured against a monotonic clock. A quiet polling interval never ends discovery. */
internal suspend fun collectKnxReplies(
    nowMs: () -> Long,
    repeatSearch: () -> Unit,
    receive: suspend (Long) -> ReceivedPacket?,
    onPacket: (ReceivedPacket) -> Unit,
    onProgress: (remainingMs: Long, fraction: Float) -> Unit
) {
    val retryDelay = 1_000L
    val repeatAt = nowMs() + retryDelay
    val total = retryDelay + KnxDiscoverySession.LISTEN_MS
    var deadline = repeatAt + KnxDiscoverySession.LISTEN_MS
    var repeated = false
    var nextProgress = Long.MIN_VALUE
    while (currentCoroutineContext().isActive) {
        val now = nowMs()
        if (!repeated && now >= repeatAt) {
            repeatSearch()
            repeated = true
            deadline = nowMs() + KnxDiscoverySession.LISTEN_MS
            continue
        }
        val left = deadline - now
        if (left <= 0) break
        if (now >= nextProgress) {
            onProgress(left, (1f - left.toFloat() / total).coerceIn(0f, 1f))
            nextProgress = now + 250L
        }
        receive(minOf(left, 200L))?.let(onPacket)
    }
}
