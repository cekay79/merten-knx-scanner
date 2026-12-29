package de.cekay.mertenknx.control

import de.cekay.mertenknx.control.HomeRoom.*
import de.cekay.mertenknx.control.RoomSlot.*
import org.junit.Assert.assertEquals
import org.junit.Test

class DashboardLayoutTest {
    private fun layout(vararg roles: Pair<HomeRoom, RoomSlot>) = ControlState(
        bindings = roles.mapIndexed { i, (room, slot) -> RoomBinding(room, slot, "1/1/${i + 1}") }
    )

    @Test fun sixGroupsKeepEightIndependentLightsInDisplayOrder() {
        assertEquals(listOf(LIVING, BEDROOM, HALL_1, GUEST_WC, BATH, OFFICE), dashboardRooms)
        assertEquals(listOf(LIVING, KITCHEN, BEDROOM, HALL_1, HALL_2, GUEST_WC, BATH, OFFICE),
            dashboardRooms.flatMap { it.lightRooms() })
    }

    @Test fun defaultsLeaveExistingRoomIdentitiesIntact() {
        val empty = layout()
        for (room in HomeRoom.entries) for (slot in RoomSlot.entries) {
            assertEquals(room, empty.climateRoom(room, slot))
        }
        val kitchen = layout(KITCHEN to TARGET, KITCHEN to OFFSET)
        for (slot in listOf(ACTUAL, TARGET, OFFSET, HEAT)) {
            assertEquals(KITCHEN, kitchen.climateRoom(LIVING, slot))
        }
        assertEquals(LIVING, kitchen.climateRoom(LIVING, LIGHT))
        assertEquals(LIVING, kitchen.climateRoom(LIVING, FEEDBACK))
        assertEquals(BEDROOM, kitchen.climateRoom(BEDROOM, TARGET))
    }

    @Test fun sensorAndHeatCanComeFromTheOtherRoom() {
        val state = layout(KITCHEN to ACTUAL, LIVING to TARGET, KITCHEN to HEAT)
        assertEquals(KITCHEN, state.climateRoom(LIVING, ACTUAL))
        assertEquals(KITCHEN, state.climateRoom(LIVING, HEAT))
        assertEquals(LIVING, state.climateRoom(LIVING, TARGET))
        assertEquals(LIVING, state.climateRoom(LIVING, OFFSET))
    }

    @Test fun conflictingSensorsPreferLivingButHeatFollowsTheController() {
        val state = layout(KITCHEN to ACTUAL, KITCHEN to HEAT, KITCHEN to TARGET,
            LIVING to ACTUAL, LIVING to HEAT)
        assertEquals(LIVING, state.climateRoom(LIVING, ACTUAL))
        assertEquals(KITCHEN, state.climateRoom(LIVING, HEAT))
        assertEquals(KITCHEN, state.climateRoom(LIVING, TARGET))
        assertEquals(KITCHEN, state.climateRoom(LIVING, OFFSET))
    }

    @Test fun evenPartialLivingBindingsPreventFallbackToAnotherController() {
        for (role in listOf(TARGET, OFFSET)) {
            val state = layout(KITCHEN to TARGET, KITCHEN to OFFSET, LIVING to role)
            assertEquals(LIVING, state.climateRoom(LIVING, TARGET))
            assertEquals(LIVING, state.climateRoom(LIVING, OFFSET))
        }
    }
}
