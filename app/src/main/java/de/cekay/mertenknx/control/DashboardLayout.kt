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

/** A saved address can win the dashboard selection even if linked() cannot resolve it. */
internal data class ClimateSelection(
    val slot: RoomSlot,
    val room: HomeRoom,
    val selected: List<RoomBinding>,
    val ignored: List<RoomBinding>
)

internal data class ClimateDiagnosis(
    val target: ClimateSelection,
    val offset: ClimateSelection,
    val actual: ClimateSelection,
    val heat: ClimateSelection
) {
    // The default room for an empty dashboard is only a setup destination.
    val controller: HomeRoom? = target.room.takeIf { target.selected.isNotEmpty() || offset.selected.isNotEmpty() }
    val controllerConflict = target.ignored.isNotEmpty() || offset.ignored.isNotEmpty()
    val missingTarget = offset.selected.isNotEmpty() && target.selected.isEmpty()
}

internal fun ControlState.climateDiagnosis(): ClimateDiagnosis {
    fun selection(slot: RoomSlot): ClimateSelection {
        val owner = climateRoom(LIVING, slot)
        val (selected, ignored) = bindings
            .filter { it.slot == slot && (it.room == LIVING || it.room == KITCHEN) }
            .partition { it.room == owner }
        return ClimateSelection(slot, owner, selected, ignored)
    }
    return ClimateDiagnosis(
        selection(RoomSlot.TARGET), selection(RoomSlot.OFFSET),
        selection(RoomSlot.ACTUAL), selection(RoomSlot.HEAT)
    )
}
