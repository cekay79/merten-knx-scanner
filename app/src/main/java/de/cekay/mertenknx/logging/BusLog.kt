package de.cekay.mertenknx.logging

import de.cekay.mertenknx.knx.KnxBusTelegram
import de.cekay.mertenknx.knx.KnxProtocolParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class BusLogCounts(val telegrams: Int = 0, val markers: Int = 0, val dropped: Int = 0)

internal sealed interface BusLogEvent {
    val time: Long
    data class Marker(override val time: Long, val increase: Boolean) : BusLogEvent
    data class Frame(
        override val time: Long,
        val source: String,
        val destination: String,
        val apci: String,
        val inline: Boolean,
        val payload: List<Int>,
        val raw: String
    ) : BusLogEvent
}

/** Separate from the app's cloud logger. Only a snapshot taken on request leaves this ring. */
internal class BusLog(private val now: () -> Long = System::currentTimeMillis) {
    private val entries = ArrayDeque<BusLogEvent>()
    private val totals = MutableStateFlow(BusLogCounts())
    val counts: StateFlow<BusLogCounts> = totals.asStateFlow()

    @Synchronized
    fun record(telegram: KnxBusTelegram) {
        // The parser supplies KNX addresses and cEMI, never the outer IP/UDP envelope.
        add(BusLogEvent.Frame(now(), telegram.sourceAddress, telegram.destinationAddress,
            telegram.apciType, telegram.inlineValue, telegram.payload.toList(), telegram.rawHex))
    }

    @Synchronized
    fun mark(increase: Boolean) = add(BusLogEvent.Marker(now(), increase))

    private fun add(event: BusLogEvent) {
        val removed = if (entries.size == CAPACITY) entries.removeFirst() else null
        entries.addLast(event)
        val old = totals.value
        val markers = old.markers + (if (event is BusLogEvent.Marker) 1 else 0) -
            (if (removed is BusLogEvent.Marker) 1 else 0)
        totals.value = BusLogCounts(entries.size - markers, markers, old.dropped + if (removed == null) 0 else 1)
    }

    @Synchronized
    fun clear() {
        entries.clear()
        totals.value = BusLogCounts()
    }

    @Synchronized
    fun snapshot() = BusLogSnapshot(entries.toList(), totals.value)

    companion object {
        const val CAPACITY = 2000
    }
}

internal class BusLogSnapshot(
    private val entries: List<BusLogEvent>,
    val counts: BusLogCounts
) {
    private val time = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSXXX", Locale.ROOT)
        .withZone(ZoneId.systemDefault())

    /** Render outside the recording lock, preserving insertion order across identical times or clock jumps. */
    fun text(version: String): String = buildString {
        appendLine("Merten KNX Scanner $version · Live-Bus")
        appendLine("${counts.telegrams} Telegramme · ${counts.markers} Marken · ${counts.dropped} ältere Einträge verworfen")
        appendLine("Marken sind manuelle Notizen zum Wandregler. Datenpunkttyp und Einheit sind unbestätigt.")
        appendLine("Nr.\tOrtszeit\tVorgang\tQuelle\tGruppenadresse\tFormat\tNutzdaten (Hex)\tMögliche Deutung\tcEMI (Hex)")
        entries.forEachIndexed { index, event ->
            append(counts.dropped + index + 1).append('\t')
            append(time.format(Instant.ofEpochMilli(event.time))).append('\t')
            when (event) {
                is BusLogEvent.Marker -> {
                    append(if (event.increase) "Marke Regler +" else "Marke Regler −")
                    appendLine("\t-\t-\t-\t-\t-\t-")
                }
                is BusLogEvent.Frame -> {
                    val bytes = event.payload
                    val encoding = when {
                        bytes.isEmpty() -> "0 Byte"
                        event.inline -> "inline (6 Bit)"
                        else -> "${bytes.size} Byte"
                    }
                    val hex = KnxProtocolParser.toHexString(ByteArray(bytes.size) { bytes[it].toByte() })
                    val hint = when {
                        event.inline -> "-"
                        bytes.size == 1 -> "Int8? ${bytes.first().toByte()}"
                        hex == "7F FF" -> "DPT 9? Ungültiger Wert"
                        bytes.size == 2 -> String.format(Locale.GERMANY, "DPT 9? %.2f",
                            KnxProtocolParser.decodeKnxFloat16(bytes[0].toByte(), bytes[1].toByte()))
                        else -> "-"
                    }
                    append(event.apci).append('\t').append(event.source).append('\t').append(event.destination)
                    append('\t').append(encoding).append('\t').append(hex.ifEmpty { "-" })
                    append('\t').append(hint).append('\t').appendLine(event.raw.ifEmpty { "-" })
                }
            }
        }
    }
}
