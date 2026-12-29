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

    @Test fun diagnosisCoversAllSixteenControllerCombinationsWithoutMixingAddresses() {
        val options = listOf(emptyList(), listOf(TARGET), listOf(OFFSET), listOf(TARGET, OFFSET))
        for (living in options) for (kitchen in options) {
            val roles = kitchen.map { KITCHEN to it } + living.map { LIVING to it }
            val state = layout(*roles.toTypedArray())
            val diagnosis = state.climateDiagnosis()
            val expected = when {
                living.isNotEmpty() -> LIVING
                kitchen.isNotEmpty() -> KITCHEN
                else -> null
            }
            val chosen = living.ifEmpty { kitchen }
            val case = "living=$living kitchen=$kitchen"
            assertEquals(case, expected, diagnosis.controller)
            assertEquals(case, living.isNotEmpty() && kitchen.isNotEmpty(), diagnosis.controllerConflict)
            assertEquals(case, chosen == listOf(OFFSET), diagnosis.missingTarget)
            for (row in listOf(diagnosis.target, diagnosis.offset)) {
                assertEquals(case, state.climateRoom(LIVING, row.slot), row.room)
                val saved = state.bindings.filter { it.slot == row.slot }
                assertEquals(case, saved.filter { it.room == expected }, row.selected)
                assertEquals(case, saved.filter { it.room != expected }, row.ignored)
            }
            assertEquals(case, diagnosis, state.copy(active = true, connected = true, blocked = true).climateDiagnosis())
        }
    }

    @Test fun diagnosisSeparatesSensorAndHeatPriorityFromControllerConflicts() {
        val state = layout(KITCHEN to ACTUAL, LIVING to ACTUAL, KITCHEN to HEAT, LIVING to HEAT,
            KITCHEN to TARGET, BEDROOM to OFFSET, LIVING to LIGHT, KITCHEN to FEEDBACK)
        val diagnosis = state.climateDiagnosis()
        assertEquals(KITCHEN, diagnosis.controller)
        assertEquals(false, diagnosis.controllerConflict)
        assertEquals("1/1/2", diagnosis.actual.selected.single().address)
        assertEquals("1/1/1", diagnosis.actual.ignored.single().address)
        assertEquals("1/1/3", diagnosis.heat.selected.single().address)
        assertEquals("1/1/4", diagnosis.heat.ignored.single().address)
        assertEquals(emptyList<RoomBinding>(), diagnosis.offset.selected + diagnosis.offset.ignored)

        val sensorsOnly = layout(KITCHEN to ACTUAL, LIVING to HEAT).climateDiagnosis()
        assertEquals(null, sensorsOnly.controller)
        assertEquals(KITCHEN, sensorsOnly.actual.selected.single().room)
        assertEquals(LIVING, sensorsOnly.heat.selected.single().room)
    }

    @Test fun ambiguousBindingsStayVisibleWithoutChoosingAnArbitraryAddress() {
        val state = layout(LIVING to TARGET, LIVING to TARGET, KITCHEN to TARGET, KITCHEN to OFFSET)
        val diagnosis = state.climateDiagnosis()
        assertEquals(LIVING, diagnosis.controller)
        assertEquals(listOf("1/1/1", "1/1/2"), diagnosis.target.selected.map { it.address })
        assertEquals("1/1/3", diagnosis.target.ignored.single().address)
        assertEquals("1/1/4", diagnosis.offset.ignored.single().address)
    }
}
