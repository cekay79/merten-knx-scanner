package de.cekay.mertenknx.control

import de.cekay.mertenknx.learning.Assignment
import de.cekay.mertenknx.learning.FunctionType
import de.cekay.mertenknx.learning.validGroup

enum class HomeRoom(val label: String, val climate: Boolean) {
    KITCHEN("Küche", true),
    LIVING("Wohnzimmer", true),
    GUEST_WC("Gäste-WC", true),
    BATH("Bad", true),
    BEDROOM("Schlafzimmer", true),
    OFFICE("Arbeitszimmer", true),
    HALL_1("Flur 1", false),
    HALL_2("Flur 2", false)
}

enum class RoomSlot(val label: String, val type: FunctionType) {
    LIGHT("Licht", FunctionType.LIGHT),
    FEEDBACK("Licht-Rückmeldung", FunctionType.LIGHT),
    ACTUAL("Isttemperatur", FunctionType.TEMPERATURE),
    TARGET("Solltemperatur", FunctionType.SETPOINT),
    OFFSET("Verschiebung", FunctionType.OFFSET),
    HEAT("Heizstellwert", FunctionType.HEAT)
}

/** A display location for an existing assignment. Write access is managed separately. */
data class RoomBinding(val room: HomeRoom, val slot: RoomSlot, val address: String)

internal fun HomeRoom.supports(slot: RoomSlot): Boolean =
    climate || slot == RoomSlot.LIGHT || slot == RoomSlot.FEEDBACK

internal fun RoomBinding.matches(assignment: Assignment): Boolean =
    room.supports(slot) && slot.type == assignment.type &&
        address == assignment.address && validGroup(address)

/** Never associate an old status address with a future replacement light. */
internal fun List<RoomBinding>.withoutOrphanFeedback(): List<RoomBinding> = filter { binding ->
    binding.slot != RoomSlot.FEEDBACK || any { it.room == binding.room && it.slot == RoomSlot.LIGHT }
}
