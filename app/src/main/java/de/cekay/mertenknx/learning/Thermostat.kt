package de.cekay.mertenknx.learning

import de.cekay.mertenknx.control.HomeRoom
import de.cekay.mertenknx.control.RoomBinding
import de.cekay.mertenknx.control.RoomSlot
import de.cekay.mertenknx.knx.KnxProtocolParser
import kotlin.math.abs
import kotlin.math.roundToInt

/** Stored only with a reviewed offset assignment. Temperatures are in tenths of °C. */
data class ThermostatProfile(val source: String, val target: String, val base: Int) {
    internal fun validFor(offset: String): Boolean {
        val parts = source.split('.')
        return parts.size == 3 && parts.all { it.toIntOrNull()?.toString() == it } &&
            parts[0].toInt() in 0..15 && parts[1].toInt() in 0..15 && parts[2].toInt() in 1..255 &&
            validGroup(target) && validGroup(offset) && offset != target && base in 160..280 && base % 5 == 0
    }
}

internal fun GroupStats.halfDegrees(range: IntRange): Int? {
    if (mixedEncoding || inlineValue || payload.size != 2 || writes == 0) return null
    val scaled = KnxProtocolParser.decodeKnxFloat16(payload[0].toByte(), payload[1].toByte()) * 10
    val tenths = scaled.roundToInt()
    return tenths.takeIf { it in range && it % 5 == 0 && abs(scaled - it) < 0.00001 }
}

/** A learned base must still agree with the pair. A mode change can alter that base. */
internal fun ThermostatProfile.coherent(offset: GroupStats?, targetStats: GroupStats?, allowConfirmation: Boolean = false): Boolean {
    if (offset == null || targetStats == null || !validFor(offset.address) ||
        targetStats.address != target || offset.lastSource != source || targetStats.lastSource != source) return false
    val shift = offset.halfDegrees(-30..30) ?: return false
    val verified = targetStats.confirmedShift?.takeIf { allowConfirmation && it in -30..30 && it % 5 == 0 }
    return targetStats.halfDegrees(160..280) == base + (verified ?: shift)
}

internal fun LearningState.checkedBase(item: Assignment): Int? {
    val profile = item.profile ?: return null
    if (item.type != FunctionType.OFFSET) return null
    val slot = bindings.singleOrNull { it.address == item.address && it.slot == RoomSlot.OFFSET } ?: return null
    if (!slot.room.climate || item.room != slot.room.label ||
        bindings.singleOrNull { it.room == slot.room && it.slot == RoomSlot.TARGET }?.address != profile.target ||
        assignments.singleOrNull { it.address == profile.target }?.let {
            it.type == FunctionType.SETPOINT && it.room == item.room
        } != true || assignments.count { it.profile?.target == profile.target } != 1) return null
    return profile.base.takeIf {
        profile.coherent(groups.singleOrNull { it.address == item.address },
            groups.singleOrNull { it.address == profile.target }, allowConfirmation = true)
    }
}

// Read-only sessions may discover a regulator without implicitly adding the whole live bus to inventory.
private fun LearningState.evidence() = (regulatorGroups + groups).distinctBy { it.address }

fun LearningState.actualOptions(candidate: ThermostatCandidate): List<GroupStats> = evidence().filter { group ->
    group.address !in listOf(candidate.target, candidate.offset, candidate.heat) &&
        group.lastSource == candidate.source && !group.mixedEncoding && !group.inlineValue &&
        group.payload.size == 2 && KnxProtocolParser.decodeKnxFloat16(
            group.payload[0].toByte(), group.payload[1].toByte()
        ) in 0.0..45.0 &&
        assignments.none { it.address == group.address && it.type != FunctionType.TEMPERATURE }
}

/** Validate and commit an entire room at once. No new or inherited write grants. */
internal fun LearningState.adopted(
    candidate: ThermostatCandidate, room: HomeRoom, actual: String?
): LearningState {
    fun reject(message: String) = copy(error = message)
    if (active || loading || gateway == null || candidate !in thermostats || !room.climate) {
        return reject("Bitte die Sitzung beenden und den aktuellen Regler erneut auswählen.")
    }
    val observed = evidence().associateBy { it.address }
    val profile = ThermostatProfile(candidate.source, candidate.target, candidate.base)
    if (!profile.coherent(observed[candidate.offset], observed[candidate.target]) || candidate.samples < 3) {
        return reject("Sollwert und Verschiebung passen nicht mehr zusammen. Bitte erneut lernen.")
    }
    if (actual != null && actualOptions(candidate).none { it.address == actual }) {
        return reject("Der Istwert passt nicht zum erkannten Regler.")
    }
    val roles = linkedMapOf(RoomSlot.TARGET to candidate.target, RoomSlot.OFFSET to candidate.offset)
    candidate.heat?.let { address ->
        val stats = observed[address]
        if (stats == null || stats.lastSource != candidate.source || stats.inlineValue ||
            stats.payload.size != 1 || stats.mixedEncoding || stats.writes == 0) {
            return reject("Stellwert nicht eindeutig. Bitte erneut lernen.")
        }
        roles[RoomSlot.HEAT] = address
    }
    if (actual != null) roles[RoomSlot.ACTUAL] = actual
    val addresses = roles.values.toSet()
    if (roles.size != addresses.size || addresses.any { !validGroup(it) || it !in observed } ||
        groups.any { it.address in addresses && (it.mixedEncoding || it.inlineValue ||
            it.payload.size != observed[it.address]?.payload?.size || it.lastSource != candidate.source) }) {
        return reject("Widersprüchliche Beobachtungen. Bitte die Zuordnung prüfen.")
    }
    val additions = mutableListOf<Assignment>()
    val layout = mutableListOf<RoomBinding>()
    for ((slot, address) in roles) {
        val binding = RoomBinding(room, slot, address)
        if (bindings.any { (it.address == address || it.room == room && it.slot == slot) && it != binding }) {
            return reject("${slot.label} oder $address ist bereits belegt. Zuordnung zuerst lösen.")
        }
        val old = assignments.firstOrNull { it.address == address }
        val config = if (slot == RoomSlot.OFFSET) profile else null
        if (old != null && (old.room != room.label || old.type != slot.type || old.profile != config)) {
            return reject("$address ist bereits anders zugeordnet. Bitte zuerst die Zuordnung prüfen.")
        }
        additions += old ?: Assignment(address, room.label, slot.label, slot.type, config)
        layout += binding
    }
    val merged = (addresses.map { observed.getValue(it).copy(confirmedShift = null) } + groups.filterNot { it.address in addresses })
    if (merged.size > LearningEngine.MAX_GROUPS) {
        return reject("Beobachtungsspeicher voll. Bitte im passiven Modus erneut lernen.")
    }
    return copy(groups = merged, assignments = additions + assignments.filterNot { it.address in addresses },
        bindings = layout + bindings.filterNot { it.address in addresses }, permissions = permissions - addresses,
        thermostats = thermostats - candidate, error = null)
}
