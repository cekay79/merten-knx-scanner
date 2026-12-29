package de.cekay.mertenknx.knx

import android.os.SystemClock
import de.cekay.mertenknx.control.ControlCodec
import de.cekay.mertenknx.control.ControlCommand
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class KnxControlResult(val message: String) {
    READ_ACKNOWLEDGED("Leseanfrage vom Gateway angenommen. Antwort offen."),
    CONFIRMED("Busübertragung bestätigt. Gerätezustand offen."),
    REJECTED("Befehl abgelehnt. Ziel und Verbindung prüfen."),
    UNKNOWN("Übertragung unklar. Zustand vor erneutem Senden prüfen."),
    NOT_CONNECTED("Nicht gesendet. Steuerverbindung prüfen."),
    BUSY("Nicht gesendet. Ein Befehl läuft bereits.")
}

/**
 * One control tunnel, one outstanding read or write. There is no outgoing command
 * queue or retransmission. Link ownership ends irrevocably on close.
 */
internal class KnxControlLink(private val now: () -> Long = { SystemClock.elapsedRealtime() }) {
    private class Pending(val write: ControlCommand?, val cemi: ByteArray, val sequence: Int) {
        val result = CompletableDeferred<KnxControlResult>()
        var sentAt: Long? = null
        var acknowledged = false
        var confirmation: Boolean? = null
    }

    private var channel = -1
    private var source = ""
    private var transmit: ((ByteArray) -> Unit)? = null
    private var nextSequence = 0
    private var pending: Pending? = null
    // L_Data.con has no client sequence number. Do not assign a late confirmation
    // to a second identical write, even if a different UI action encodes to it.
    private val unconfirmed = mutableSetOf<List<Byte>>()

    @Volatile
    var isClosed: Boolean = false
        private set

    @Synchronized
    fun attach(channel: Int, assignedAddress: String, transmit: (ByteArray) -> Unit): Boolean {
        if (isClosed || this.transmit != null || channel !in 0..255) return false
        require(assignedAddress.isNotBlank() && assignedAddress != "0.0.0") { "Ungültige Tunneladresse." }
        this.channel = channel
        source = assignedAddress
        this.transmit = transmit
        return true
    }

    suspend fun send(command: ControlCommand): KnxControlResult = exchange(command) {
        if (ControlCodec.isValid(command)) ControlCodec.encode(command) else null
    }

    /** Only the tunnel ACK is awaited. A GroupResponse arrives independently as a bus event. */
    suspend fun read(address: String): KnxControlResult = exchange(null) { ControlCodec.encodeRead(address) }

    private suspend fun exchange(write: ControlCommand?, encode: () -> ByteArray?): KnxControlResult {
        currentCoroutineContext().ensureActive()
        val requestedAt = now()
        val request = synchronized(this) {
            if (isClosed || transmit == null) return KnxControlResult.NOT_CONNECTED
            if (pending != null) return KnxControlResult.BUSY
            val cemi = encode() ?: return KnxControlResult.REJECTED
            if (write != null && cemi.toList() in unconfirmed) {
                close()
                return KnxControlResult.NOT_CONNECTED
            }
            Pending(write, cemi, nextSequence).also { pending = it }
        }
        try {
            // Reserve before dispatch so that simultaneous taps cannot form a backlog.
            withContext<Unit>(Dispatchers.IO) {
                val caller = currentCoroutineContext()
                synchronized(this@KnxControlLink) {
                    if (pending !== request) return@synchronized
                    caller.ensureActive()
                    val time = now()
                    if (time - requestedAt !in 0L..250L) {
                        finish(KnxControlResult.NOT_CONNECTED)
                        return@synchronized
                    }
                    val size = 10 + request.cemi.size
                    val packet = byteArrayOf(
                        6, 0x10, 4, 0x20, (size ushr 8).toByte(), size.toByte(),
                        4, channel.toByte(), request.sequence.toByte(), 0
                    ) + request.cemi
                    val sendPacket = requireNotNull(transmit)
                    request.sentAt = time
                    sendPacket(packet)
                }
                val sentAt = request.sentAt
                if (sentAt != null) {
                    withTimeoutOrNull(RESPONSE_MS - (now() - sentAt)) { request.result.await() }
                }
            }
            synchronized(this) {
                if (pending === request) expire(request)
            }
            return request.result.await()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            close()
            return KnxControlResult.UNKNOWN
        } finally {
            synchronized(this) {
                if (pending === request) {
                    if (request.sentAt != null) close() else finish(KnxControlResult.NOT_CONNECTED)
                }
            }
        }
    }

    /** The caller already checked the negotiated UDP data endpoint. */
    @Synchronized
    fun onAck(raw: ByteArray, length: Int = raw.size) {
        val request = activeRequest() ?: return
        if (request.acknowledged || length != 10 ||
            KnxProtocolParser.monitorService(raw, length) != KnxProtocolParser.SERVICE_TUNNELLING_ACK ||
            raw[6].toInt() != 4 || (raw[7].toInt() and 0xFF) != channel ||
            (raw[8].toInt() and 0xFF) != request.sequence) return
        if (raw[9].toInt() != 0) {
            // Sequence advancement at the gateway is uncertain after a negative ACK.
            isClosed = true
            transmit = null
            finish(KnxControlResult.REJECTED)
            return
        }
        nextSequence = (nextSequence + 1) and 0xFF
        request.acknowledged = true
        if (request.write == null) finish(KnxControlResult.READ_ACKNOWLEDGED)
        else completeIfReady(request)
    }

    /** Only new inbound frames previously validated by MonitorTunnel reach here. */
    @Synchronized
    fun onConfirmation(cemi: ByteArray) {
        val request = activeRequest() ?: return
        if (request.confirmation != null) return
        // A delayed read confirmation cannot match a write, even to the same group (different APCI).
        val write = request.write ?: return
        request.confirmation = ControlCodec.confirmation(write, cemi, source) ?: return
        completeIfReady(request)
    }

    private fun activeRequest(): Pending? {
        val request = pending ?: return null
        val sent = request.sentAt ?: return null
        if (now() - sent in 0L until RESPONSE_MS) return request
        expire(request)
        return null
    }

    private fun completeIfReady(request: Pending) {
        val accepted = request.confirmation ?: return
        if (request.acknowledged) finish(if (accepted) KnxControlResult.CONFIRMED else KnxControlResult.REJECTED)
    }

    private fun expire(request: Pending) {
        if (!request.acknowledged) {
            close()
        } else {
            // A different command, notably STOP, can still be sent on the next sequence.
            unconfirmed.add(request.cemi.toList())
            finish(KnxControlResult.UNKNOWN)
        }
    }

    private fun finish(result: KnxControlResult) {
        val previous = pending ?: return
        pending = null
        previous.result.complete(result)
    }

    @Synchronized
    fun close() {
        isClosed = true
        transmit = null
        finish(if (pending?.sentAt == null) KnxControlResult.NOT_CONNECTED else KnxControlResult.UNKNOWN)
    }

    private companion object {
        const val RESPONSE_MS = 1_000L
    }
}

internal fun isLocalControlTarget(lan: LocalLanSnapshot, ip: String): Boolean {
    if (!lan.isConnectedToLan || lan.cidrPrefix !in 8..31 || ip == lan.localIpv4 ||
        !NetworkEnvironmentInspector.isValidTargetIpv4(lan.localIpv4) ||
        !NetworkEnvironmentInspector.isValidTargetIpv4(ip) ||
        !NetworkEnvironmentInspector.isInSubnet(lan.localIpv4, lan.cidrPrefix, ip)) return false
    return lan.cidrPrefix == 31 || (ip != NetworkEnvironmentInspector.computeBroadcastIpv4(lan.localIpv4, lan.cidrPrefix) &&
        ip != NetworkEnvironmentInspector.computeNetworkCidrLabel(lan.localIpv4, lan.cidrPrefix).substringBefore('/'))
}

// Identity check against a newly obtained description. It detects a changed
// gateway on the same address, but is not authentication on an unencrypted LAN.
internal fun matchesControlGateway(
    knownMac: String, knownSerial: String, reportedMac: String, reportedSerial: String
): Boolean {
    fun identifier(value: String): String? = value.replace(":", "").replace("-", "").uppercase()
        .takeIf { it.matches(Regex("[0-9A-F]{12}")) && it != "000000000000" && it != "FFFFFFFFFFFF" }
    val mac = identifier(knownMac)
    val serial = identifier(knownSerial)
    return (mac != null || serial != null) &&
        (mac == null || mac == identifier(reportedMac)) &&
        (serial == null || serial == identifier(reportedSerial))
}
