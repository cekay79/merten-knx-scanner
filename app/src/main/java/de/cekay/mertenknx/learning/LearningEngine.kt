package de.cekay.mertenknx.learning

import de.cekay.mertenknx.knx.KnxBusTelegram
import de.cekay.mertenknx.knx.KnxProtocolParser
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

enum class FunctionType(val label: String) {
    LIGHT("Licht schalten"),
    DIMMING("Dimmen"),
    TEMPERATURE("Temperatur"),
    SETPOINT("Solltemperatur"),
    SHUTTER("Rollladen auf/ab"),
    STOP("Stopp / Schritt"),
    POSITION("Position"),
    OTHER("Sonstiges"),
    OFFSET("Sollwertverschiebung"),
    HEAT("Heizstellwert")
}

data class LearningCandidate(val stats: GroupStats, val score: Int, val reason: String)

internal fun validGroup(address: String): Boolean {
    val parts = address.split('/')
    return parts.size == 3 && address != "0/0/0" &&
        parts.all { it.toIntOrNull()?.toString() == it } &&
        parts[0].toInt() in 0..31 && parts[1].toInt() in 0..7 && parts[2].toInt() in 0..255
}

private fun validPayload(bytes: List<Int>, inline: Boolean): Boolean =
    if (inline) bytes.size == 1 && bytes.first() in 0..63
    else bytes.size in 1..254 && bytes.all { it in 0..255 }

// Group telegrams do not carry the ETS datapoint type. These are hypotheses only.
private enum class Format(val hint: String, vararg types: FunctionType) {
    BINARY("Binär möglich · Licht, Fahrt und Stopp sehen gleich aus",
        FunctionType.LIGHT, FunctionType.SHUTTER, FunctionType.STOP),
    RELATIVE("DPT 3 möglich · Dimmen oder Jalousiesteuerung",
        FunctionType.DIMMING, FunctionType.SHUTTER),
    BYTE("1 Byte · Prozentwert nach DPT 5.001 möglich",
        FunctionType.DIMMING, FunctionType.POSITION),
    FLOAT("2 Byte · DPT 9 möglich, Einheit und Funktion offen",
        FunctionType.TEMPERATURE, FunctionType.SETPOINT),
    MIXED("Wechselnde Datenlänge · Zuordnung prüfen"),
    UNKNOWN("Datentyp offen");

    val suggestions: List<FunctionType> = types.toList().ifEmpty { listOf(FunctionType.OTHER) }
}

/** Summaries contain the latest value and counts, never a telegram history. */
data class GroupStats(
    val address: String,
    val count: Int,
    val writes: Int,
    val changes: Int,
    val lastSource: String,
    val lastSeen: String,
    val payload: List<Int>,
    val inlineValue: Boolean,
    val lastSeenMs: Long = System.currentTimeMillis(),
    val maxInline: Int = if (inlineValue) payload.first() else 0,
    val mixedEncoding: Boolean = false,
    // Optional command corroborated by a new absolute report from the learned controller.
    // The raw bytes, count and time remain solely those of the actual telegram.
    val confirmedShift: Int? = null,
    // Diagnostic only. The payload, source, timestamp and counters still describe
    // the actual reply. Never restore this as a command or a write observation.
    val conflictingSwitch: Int? = null
) {
    // Limit temperature suggestions to a plausible building range. Other 2-byte
    // values, including the DPT 9 invalid value 0x7FFF, remain available as raw data.
    private val possibleTemperature: Double? = if (payload.size == 2 && !mixedEncoding) {
        KnxProtocolParser.decodeKnxFloat16(payload[0].toByte(), payload[1].toByte())
            .takeIf { it in -60.0..120.0 }
    } else null

    private val format = when {
        mixedEncoding -> Format.MIXED
        inlineValue && maxInline <= 1 -> Format.BINARY
        inlineValue && maxInline <= 15 -> Format.RELATIVE
        !inlineValue && payload.size == 1 -> Format.BYTE
        possibleTemperature != null -> Format.FLOAT
        else -> Format.UNKNOWN
    }

    val suggestions: List<FunctionType> get() = format.suggestions
    val typeHint: String get() = format.hint
    val valueLabel: String get() = when (format) {
        Format.BINARY -> payload.first().toString()
        Format.RELATIVE -> "${payload.first()} (inline)"
        Format.BYTE -> "${payload.first()} · ${(payload.first() * 100.0 / 255).roundToInt()} %?"
        Format.FLOAT -> String.format(Locale.GERMANY, "%.2f °C?", possibleTemperature)
        else -> payload.joinToString(" ", limit = 8, truncated = "…") {
            it.toString(16).padStart(2, '0').uppercase(Locale.ROOT)
        }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("address", address)
        .put("count", count)
        .put("writes", writes)
        .put("changes", changes)
        .put("lastSource", lastSource)
        .put("lastSeen", lastSeen)
        .put("lastSeenMs", lastSeenMs)
        .put("payload", JSONArray(payload))
        .put("inlineValue", inlineValue)
        .put("maxInline", maxInline)
        .put("mixedEncoding", mixedEncoding)
        .apply { confirmedShift?.let { put("confirmedShift", it) } }
        .apply { conflictingSwitch?.let { put("conflictingSwitch", it) } }

    companion object {
        fun fromJson(json: JSONObject): GroupStats? = runCatching {
            val raw = json.getJSONArray("payload")
            require(raw.length() in 1..254)
            val bytes = List(raw.length()) { raw.getInt(it) }
            val inline = json.getBoolean("inlineValue")
            require(validPayload(bytes, inline))
            GroupStats(
                address = json.getString("address"),
                count = json.getInt("count"),
                writes = json.getInt("writes"),
                changes = json.getInt("changes"),
                lastSource = json.getString("lastSource").take(16),
                lastSeen = json.getString("lastSeen").take(32),
                payload = bytes,
                inlineValue = inline,
                lastSeenMs = json.getLong("lastSeenMs"),
                maxInline = json.optInt("maxInline", if (inline) bytes.first() else 0),
                mixedEncoding = json.optBoolean("mixedEncoding", false),
                confirmedShift = json.optInt("confirmedShift", Int.MIN_VALUE).takeIf { it in -30..30 && it % 5 == 0 },
                conflictingSwitch = json.optInt("conflictingSwitch", -1).takeIf {
                    inline && bytes.single() in 0..1 && it in 0..1 && it != bytes.single()
                }
            ).also {
                require(validGroup(it.address) && it.count > 0 && it.writes in 0..it.count)
                require(it.changes in 0 until it.count && it.lastSeenMs >= 0)
                require(it.maxInline in 0..63 && (!inline || it.maxInline >= bytes.first()))
            }
        }.getOrNull()
    }
}

/** Maintain separate lists for passive observation and each new guided time window. */
object LearningEngine {
    const val MAX_GROUPS = 512
    const val MAX_CANDIDATES = 12

    fun observe(stats: List<GroupStats>, telegram: KnxBusTelegram): List<GroupStats> =
        observe(stats, telegram, null)

    internal fun observe(stats: List<GroupStats>, telegram: KnxBusTelegram, lightWrite: Int?): List<GroupStats> {
        val write = telegram.apciType == "GroupWrite"
        val address = telegram.destinationAddress
        if (!telegram.isGroupAddress || (!write && telegram.apciType != "GroupResponse") ||
            !validGroup(address) || !validPayload(telegram.payload, telegram.inlineValue)
        ) return stats

        val previous = stats.firstOrNull { it.address == address }
        val changed = previous != null &&
            (previous.payload != telegram.payload || previous.inlineValue != telegram.inlineValue)
        val mixed = previous != null && (previous.mixedEncoding ||
            previous.inlineValue != telegram.inlineValue || previous.payload.size != telegram.payload.size)
        val current = GroupStats(
            address = address,
            count = (previous?.count ?: 0) + 1,
            writes = (previous?.writes ?: 0) + if (write) 1 else 0,
            changes = (previous?.changes ?: 0) + if (changed) 1 else 0,
            lastSource = telegram.sourceAddress,
            lastSeen = telegram.timestampLabel,
            payload = telegram.payload.toList(),
            inlineValue = telegram.inlineValue,
            maxInline = maxOf(previous?.maxInline ?: 0, if (telegram.inlineValue) telegram.payload.first() else 0),
            mixedEncoding = mixed,
            confirmedShift = previous?.confirmedShift?.takeIf { !changed && previous.lastSource == telegram.sourceAddress },
            // Repeating the same contradictory reply (even after reconnect) is
            // not independent evidence. A new write or a matching reply clears it.
            conflictingSwitch = (lightWrite ?: previous?.conflictingSwitch)?.takeIf {
                !write && !mixed && telegram.inlineValue && telegram.payload.single() in 0..1 &&
                    it in 0..1 && it != telegram.payload.single()
            }
        )
        return buildList(minOf(stats.size + 1, MAX_GROUPS)) {
            add(current)
            for (item in stats) {
                if (size == MAX_GROUPS) break
                if (item.address != address) add(item)
            }
        }
    }

    // Give any write priority over response-only traffic. A single change
    // outweighs the entire bonus for receiving repeated identical writes.
    private fun score(group: GroupStats): Int =
        (if (group.writes > 0) 40 else 1) +
            12 * group.changes.coerceAtMost(3) + 3 * (group.writes - 1).coerceIn(0, 3)

    /** Relative order, not a probability. Equal scores retain the most recent address first. */
    fun rank(stats: List<GroupStats>, type: FunctionType): List<LearningCandidate> =
        stats.asSequence()
            .filter { type == FunctionType.OTHER || type in it.suggestions }
            .sortedByDescending { score(it) }
            .take(MAX_CANDIDATES)
            .map { group ->
                val evidence = if (group.writes == 0) "Nur Antworten" else "${group.writes}× geschrieben"
                LearningCandidate(group, score(group), "$evidence · ${group.changes}× Wertwechsel")
            }
            .toList()
}
