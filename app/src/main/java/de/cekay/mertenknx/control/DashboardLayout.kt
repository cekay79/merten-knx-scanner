package de.cekay.mertenknx.control

import de.cekay.mertenknx.control.HomeRoom.KITCHEN
import de.cekay.mertenknx.control.HomeRoom.LIVING

/** Group keys are presentation-only. Every saved binding still belongs to its original room. */
internal val dashboardRooms = listOf(
    LIVING, HomeRoom.BEDROOM, HomeRoom.HALL_1, HomeRoom.GUEST_WC, HomeRoom.BATH, HomeRoom.OFFICE
)

internal fun HomeRoom.lightRooms(): List<HomeRoom> = when (this) {
    LIVING -> listOf(LIVING, KITCHEN)
    HomeRoom.HALL_1 -> listOf(HomeRoom.HALL_1, HomeRoom.HALL_2)
    else -> listOf(this)
}

internal fun ControlState.climateRoom(group: HomeRoom, slot: RoomSlot): HomeRoom {
    if (group != LIVING || slot == RoomSlot.LIGHT || slot == RoomSlot.FEEDBACK) return group

    fun bound(room: HomeRoom, role: RoomSlot) = bindings.any { it.room == room && it.slot == role }
    fun hasController(room: HomeRoom) = bound(room, RoomSlot.TARGET) || bound(room, RoomSlot.OFFSET)

    // Choose by bindings, even if a controller is disconnected, incomplete or locked.
    // Never compose a command from the target of one controller and the offset of another.
    val controller = if (!hasController(LIVING) && hasController(KITCHEN)) KITCHEN else LIVING
    if (slot == RoomSlot.TARGET || slot == RoomSlot.OFFSET) return controller
    val preferred = if (slot == RoomSlot.HEAT) controller else LIVING
    val alternative = if (preferred == LIVING) KITCHEN else LIVING
    return when {
        bound(preferred, slot) -> preferred
        bound(alternative, slot) -> alternative
        else -> controller
    }
}
