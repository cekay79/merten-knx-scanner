package de.cekay.mertenknx.control

import de.cekay.mertenknx.knx.KnxBusTelegram
import de.cekay.mertenknx.knx.KnxProtocolParser
import de.cekay.mertenknx.learning.FunctionType
import de.cekay.mertenknx.learning.LearningEngine
import de.cekay.mertenknx.learning.LearningState
import de.cekay.mertenknx.learning.validGroup

/** Session only. A bus update can be fresh without being a response to a read. */
data class StatusSync(
    val addresses: List<String> = emptyList(),
    val running: Boolean = false,
    val sent: Int = 0,
    val answered: Set<String> = emptySet(),
    val fresh: Set<String> = emptySet()
)

internal data class LightReading(
    val value: Int? = null,
    val commanded: Boolean = false,
    val stale: Boolean = false,
    val seen: String? = null,
    val separate: Boolean = false,
    val conflict: Boolean = false
)

internal fun List<RoomBinding>.feedbackFor(command: String): String? {
    val light = singleOrNull { it.slot == RoomSlot.LIGHT && it.address == command } ?: return null
    return singleOrNull { it.room == light.room && it.slot == RoomSlot.FEEDBACK }?.address
}

/** A status binding is authoritative even when the status is missing or invalid. */
internal fun ControlState.lightReading(room: HomeRoom): LightReading {
    val light = linked(room, RoomSlot.LIGHT) ?: return LightReading()
    val separate = bindings.any { it.room == room && it.slot == RoomSlot.FEEDBACK }
    val item = if (separate) linked(room, RoomSlot.FEEDBACK) ?: return LightReading(separate = true) else light
    val address = item.assignment.address
    val commanded = !separate && address in lastCommands
    // Keep an inconsistent reply inspectable, but never offer an automatic
    // toggle or count it as a known state. A newer command has its own marker.
    if (!separate && !commanded && item.conflictingSwitch != null) {
        return LightReading(value = item.conflictingSwitch, stale = true, conflict = true)
    }
    val value = when {
        commanded -> lastCommands[address]
        item.binary || ControlKind.SWITCH in item.options -> item.current
        else -> null
    }?.takeIf { it in 0..1 }
    val stale = value != null && !commanded && (!connected ||
        (sync.addresses.isNotEmpty() && address !in sync.fresh))
    return LightReading(value, commanded, stale, if (commanded) null else item.seen, separate)
}

internal data class ReadTarget(val address: String, val type: FunctionType, val source: String? = null) {
    /** Reject unsuitable responses before they can replace a previously valid observation. */
    fun accepts(tg: KnxBusTelegram): Boolean {
        if (tg.destinationAddress != address || !tg.isGroupAddress ||
            tg.apciType != "GroupResponse" && tg.apciType != "GroupWrite" ||
            source != null && source != tg.sourceAddress || tg.payload.any { it !in 0..255 }) return false
        return when (type) {
            FunctionType.LIGHT -> tg.inlineValue && tg.payload.size == 1 && tg.payload.first() in 0..1
            FunctionType.HEAT, FunctionType.POSITION, FunctionType.DIMMING ->
                !tg.inlineValue && tg.payload.size == 1
            FunctionType.TEMPERATURE, FunctionType.SETPOINT, FunctionType.OFFSET -> {
                if (tg.inlineValue || tg.payload.size != 2) return false
                val value = KnxProtocolParser.decodeKnxFloat16(tg.payload[0].toByte(), tg.payload[1].toByte())
                when (type) {
                    FunctionType.TEMPERATURE -> value in -60.0..120.0
                    FunctionType.OFFSET -> value in -3.0..3.0 && value * 2 % 1.0 == 0.0
                    else -> if (source == null) value in 5.0..40.0 else
                        value in 16.0..28.0 && value * 2 % 1.0 == 0.0
                }
            }
            else -> false
        }
    }
}

/** Only explicitly saved status-capable groups, never the passive discovery list. */
internal fun LearningState.readTargets(): List<ReadTarget> {
    if (loading || active || gateway == null) return emptyList()
    val mapped = assignments.groupBy { it.address }
    val observations = groups.associateBy { it.address }
    val paired = assignments.mapNotNull { it.profile }.associateBy { it.target }
    val bound = bindings.map { it.address }.toSet()
    return (bound + mapped.keys).asSequence().mapNotNull { address ->
        val item = mapped[address]?.singleOrNull() ?: return@mapNotNull null
        if (!validGroup(address) || bindings.feedbackFor(address) != null) return@mapNotNull null
        val stats = observations[address]
        if (stats?.mixedEncoding == true) return@mapNotNull null
        when (item.type) {
            FunctionType.LIGHT -> if (stats != null && (!stats.inlineValue || stats.maxInline > 1)) return@mapNotNull null
            FunctionType.TEMPERATURE, FunctionType.SETPOINT, FunctionType.HEAT, FunctionType.POSITION -> Unit
            FunctionType.OFFSET -> if (item.profile?.validFor(address) != true) return@mapNotNull null
            FunctionType.DIMMING -> if (stats == null || stats.inlineValue || stats.payload.size != 1) return@mapNotNull null
            FunctionType.OTHER, FunctionType.SHUTTER, FunctionType.STOP -> return@mapNotNull null
        }
        ReadTarget(address, item.type, item.profile?.source ?: paired[address]?.source)
    }.take(LearningEngine.MAX_GROUPS).toList()
}

/** KNX responses have no request ID. Correlate by address, payload and a bounded monotonic window. */
internal class ReadRound(targets: List<ReadTarget>) {
    private val byAddress = targets.associateBy { it.address }
    private val started = mutableMapOf<String, Long>()
    val initial = StatusSync(byAddress.keys.toList(), running = byAddress.isNotEmpty())

    fun requested(address: String, now: Long) {
        started[address] = now
    }

    fun target(address: String) = byAddress[address]

    fun received(sync: StatusSync, tg: KnxBusTelegram, now: Long): StatusSync {
        val address = tg.destinationAddress
        if (byAddress[address]?.accepts(tg) != true) return sync
        val since = started[address]
        val response = sync.running && tg.apciType == "GroupResponse" && since != null &&
            now - since in 0L..RESPONSE_MS
        return sync.copy(fresh = sync.fresh + address,
            answered = if (response) sync.answered + address else sync.answered)
    }

    companion object {
        const val SPACING_MS = 200L
        const val RESPONSE_MS = 1_500L
    }
}
