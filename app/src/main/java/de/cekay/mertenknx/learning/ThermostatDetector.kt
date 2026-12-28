package de.cekay.mertenknx.learning

import de.cekay.mertenknx.knx.KnxBusTelegram
import de.cekay.mertenknx.knx.KnxProtocolParser
import kotlin.math.abs
import kotlin.math.roundToInt

/** Evidence for display and manual assignment only. Base is in tenths of a degree Celsius. */
data class ThermostatCandidate(
    val source: String,
    val target: String,
    val offset: String,
    val heat: String?,
    val base: Int,
    val samples: Int
)

/**
 * Within one gateway/session, look for a changing pair of DPT 9 values with
 * target - offset = constant. No assumptions about group numbering or order.
 */
internal class ThermostatDetector {
    private enum class Role { TARGET, OFFSET, BYTE }
    private data class Owner(val source: String, val role: Role)
    private data class Reading(val address: String, val role: Role, val value: Int)
    private data class Pairing(val target: String, val offset: String, val base: Int)
    private data class Point(val time: Long, val value: Int, var heat: Reading?)

    private val sources = sortedMapOf<String, Tracker>()
    // Null permanently quarantines a mixed, invalid or shared address for this session.
    private val owners = mutableMapOf<String, Owner?>()
    var candidates: List<ThermostatCandidate> = emptyList()
        private set

    fun reset() {
        sources.clear()
        owners.clear()
        candidates = emptyList()
    }

    fun accept(tg: KnxBusTelegram, now: Long) {
        val address = tg.destinationAddress
        if (!tg.isGroupAddress || tg.apciType != "GroupWrite" || !validGroup(address)) return
        val source = tg.sourceAddress
        val fields = source.split('.')
        if (fields.size != 3 || fields.any { it.toIntOrNull()?.toString() != it } ||
            fields[0].toInt() !in 0..15 || fields[1].toInt() !in 0..15 || fields[2].toInt() !in 1..255) return

        val reading = reading(tg)
        val owner = reading?.let { Owner(source, it.role) }
        if (address !in owners) {
            // Do not evict contradictory evidence to admit traffic from more groups.
            if (owners.size >= LearningEngine.MAX_GROUPS) return
            owners[address] = owner
        } else if (owners[address] != owner) {
            if (owners[address] == null) return
            owners[address] = null
            refresh()
            return
        }
        if (reading == null) return
        if (sources.getOrPut(source) { Tracker() }.add(reading, now)) refresh()
    }

    private fun refresh() {
        candidates = sources.mapNotNull { (source, tracker) ->
            val pair = tracker.pair ?: return@mapNotNull null
            val points = tracker.points
            if (tracker.ambiguous || owners[pair.target] == null || owners[pair.offset] == null ||
                points.map { it.value }.distinct().size < 3) return@mapNotNull null
            // A status byte is not necessarily a heater. Require the same accompanying
            // address on every change and increasing demand with increasing setpoints.
            val bytes = points.mapNotNull { it.heat }
            val heat = bytes.firstOrNull()?.address?.takeIf { address ->
                owners[address] != null && bytes.size == points.size && bytes.all { it.address == address } &&
                    bytes.map { it.value }.distinct().size >= 3 &&
                    (1 until points.size).all { i ->
                        (points[i].value - points[i - 1].value) * (bytes[i].value - bytes[i - 1].value) >= 0
                    }
            }
            ThermostatCandidate(source, pair.target, pair.offset, heat, pair.base, points.size)
        }
    }

    private fun reading(tg: KnxBusTelegram): Reading? {
        val bytes = tg.payload
        if (tg.inlineValue || bytes.size !in 1..2 || bytes.any { it !in 0..255 }) return null
        if (bytes.size == 1) return Reading(tg.destinationAddress, Role.BYTE, bytes.single())
        val raw = KnxProtocolParser.decodeKnxFloat16(bytes[0].toByte(), bytes[1].toByte()) * 10
        val value = raw.roundToInt()
        if (abs(raw - value) > 0.00001 || value % 5 != 0) return null
        val role = when (value) {
            in 160..280 -> Role.TARGET
            in -30..30 -> Role.OFFSET
            else -> return null
        }
        return Reading(tg.destinationAddress, role, value)
    }

    private class Tracker {
        var pair: Pairing? = null
        var ambiguous = false
        val points = ArrayDeque<Point>()
        private val burst = mutableMapOf<String, Reading>()
        private var started = 0L
        private var counted = false

        /** True if a complete observation or a conflict changes the evidence. */
        fun add(next: Reading, now: Long): Boolean {
            if (ambiguous) return false
            val prior = burst[next.address]
            if (burst.isEmpty() || now - started !in 0L..250L || (prior != null && prior != next)) {
                burst.clear()
                started = now
                counted = false
            }
            if (burst.put(next.address, next) != null) return false
            val targets = burst.values.filter { it.role == Role.TARGET }
            val offsets = burst.values.filter { it.role == Role.OFFSET }
            if (targets.isEmpty() || offsets.isEmpty()) return false
            if (targets.size != 1 || offsets.size != 1) {
                ambiguous = true
                return true
            }
            val target = targets.single()
            val offset = offsets.single()
            val key = Pairing(target.address, offset.address, target.value - offset.value)
            if (key.base !in 160..280 || (pair != null && pair != key)) {
                ambiguous = true
                return true
            }
            pair = key
            val heat = burst.values.singleOrNull { it.role == Role.BYTE }
            if (counted) {
                // Heat can also arrive last, or a second byte can make it ambiguous.
                points.last().heat = heat
            } else {
                val previous = points.lastOrNull()
                if (previous != null && now - previous.time !in 0L..90_000L) points.clear()
                if (points.lastOrNull()?.value == target.value) return false
                if (points.size == 32) points.removeFirst()
                points.addLast(Point(now, target.value, heat))
                counted = true
            }
            return true
        }
    }
}
