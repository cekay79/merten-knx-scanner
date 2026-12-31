package de.cekay.mertenknx.control

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import de.cekay.mertenknx.MertenKnxLightColors
import de.cekay.mertenknx.ui.ExpertPage
import de.cekay.mertenknx.ui.KnxNavigation
import de.cekay.mertenknx.ui.KnxScannerUiState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.MertenMatchTier
import de.cekay.mertenknx.learning.Assignment
import de.cekay.mertenknx.ui.RoomDashboard
import de.cekay.mertenknx.ui.TemperatureReading
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RoomDashboardTest {
    @get:Rule val ui = createComposeRule()

    private val gateway = DiscoveredKnxDevice(
        id = "kitchen", ipAddress = "192.168.10.2", friendlyName = "Test",
        individualAddress = "1.1.0", topologyRole = "", knxMedium = "",
        serialNumberHex = "", knxManufacturerCode = null, macAddress = "", multicastAddress = "",
        projectInstallationId = 0, programmingModeActive = false, vendorName = "", detectedModelHint = "",
        matchTier = MertenMatchTier.STANDARD_KNX_GATEWAY
    )
    private val room = HomeRoom.KITCHEN
    private fun item(slot: RoomSlot, address: String, kind: ControlKind?, current: Int) = ControlItem(
        Assignment(address, "Kochbereich", slot.label, slot.type), listOfNotNull(kind),
        null, null, null, null, current, gateway.controlKey())
    private val lamp = item(RoomSlot.LIGHT, "1/1/1", ControlKind.SWITCH, 0).copy(binary = true)
    private val sensor = item(RoomSlot.ACTUAL, "1/1/2", null, 208)
    private val temp = item(RoomSlot.TARGET, "1/1/3", ControlKind.SETPOINT, 210)
    private var state by mutableStateOf(ControlState(gateway = gateway, items = listOf(lamp, sensor, temp)))
    private val sends = mutableListOf<Pair<String, Int>>()
    private var connections = 0
    private var refreshes = 0

    private val fake = object : DashboardActions {
        override fun select(device: DiscoveredKnxDevice) { error("Unexpected selection") }
        override fun connect() {
            connections++
            state = state.copy(active = true, connected = true)
        }
        override fun refresh() { refreshes++ }
        override fun disconnect() { state = state.copy(active = false, connected = false) }
        override fun approve(item: ControlItem, kind: ControlKind?) {
            state = state.copy(items = state.items.map { if (it == item) item.copy(approved = kind) else it })
        }
        override fun bind(room: HomeRoom, slot: RoomSlot, item: ControlItem?, gatewayKey: String): Boolean {
            assertEquals(gateway.controlKey(), gatewayKey)
            val others = state.bindings.filterNot { it.room == room && it.slot == slot }
            state = state.copy(bindings = if (item == null) others
                else others + RoomBinding(room, slot, item.assignment.address))
            return true
        }
        override fun send(item: ControlItem, value: Int) { error("Room controls must check their bindings") }
        override fun sendBound(room: HomeRoom, slot: RoomSlot, item: ControlItem, value: Int) {
            assertEquals(item, state.linked(room, slot))
            sends += item.assignment.address to value
        }
    }

    private fun show() = ui.setContent {
        MaterialTheme(colorScheme = MertenKnxLightColors) { RoomDashboard(Modifier, listOf(gateway), state, fake) { error("Unexpected learning") } }
    }
    private fun node(tag: String) = ui.onNodeWithTag(tag)
    private fun tap(tag: String) = node(tag).performScrollTo().performClick()
    private fun pullRooms() = node("home.rooms").performTouchInput {
        swipeDown(startY = height * 0.06f, endY = height * 0.94f, durationMillis = 450)
    }

    @Test
    fun pullConnectsOnceThenRefreshesTheExistingConnectionWithoutWriting() {
        fake.bind(room, RoomSlot.LIGHT, lamp, gateway.controlKey())
        fake.approve(lamp, ControlKind.SWITCH)
        show()
        node("home.rooms").performTouchInput {
            swipeDown(startY = height * 0.25f, endY = height * 0.32f, durationMillis = 250)
        }
        ui.runOnIdle { assertEquals(0, connections) }
        pullRooms()
        ui.runOnIdle {
            assertEquals(1, connections)
            // The real controller starts its own initial status read on connection.
            assertEquals(0, refreshes)
            assertTrue(sends.isEmpty())
        }
        pullRooms()
        ui.runOnIdle {
            assertEquals(1, connections)
            assertEquals(1, refreshes)
            assertTrue(sends.isEmpty())
            assertEquals(ControlKind.SWITCH, state.linked(room, RoomSlot.LIGHT)?.approved)
        }
    }

    @Test
    fun pullDoesNothingWithoutAGatewayOrDuringOtherOperations() {
        val idle = state
        val online = idle.copy(active = true, connected = true)
        show()
        for (unavailable in listOf(
            idle.copy(gateway = null), idle.copy(loading = true), idle.copy(blocked = true),
            idle.copy(active = true), online.copy(busyAddress = lamp.assignment.address),
            online.copy(sync = StatusSync(addresses = listOf(lamp.assignment.address), running = true))
        )) {
            ui.runOnIdle { state = unavailable }
            pullRooms()
            ui.runOnIdle {
                assertEquals(unavailable, state)
                assertEquals(0, connections)
                assertEquals(0, refreshes)
                assertTrue(sends.isEmpty())
            }
        }
    }

    @Test
    fun selectExistingLightApproveAndUnlinkWithoutErasingSourceOrGrant() {
        show()
        HomeRoom.entries.forEach {
            node("home.setup.$it").assertExists()
            node("home.light.$it").assertExists()
            if (it.climate && it != HomeRoom.KITCHEN) node("home.target.$it").assertExists()
            else node("home.target.$it").assertDoesNotExist()
        }
        tap("home.light.KITCHEN")
        node("binding.pick.1/1/2").assertDoesNotExist()
        node("binding.pick.1/1/1").performClick()
        ui.runOnIdle {
            assertNull(state.linked(room, RoomSlot.LIGHT)?.approved)
            assertEquals(1, state.bindings.size)
            assertTrue(sends.isEmpty())
        }
        tap("binding.review.LIGHT")
        node("control.confirm.1/1/1").performClick()
        node("binding.done").performClick()
        node("home.light.KITCHEN").assertIsNotEnabled()
        node("home.connect").performClick()
        ui.runOnIdle { assertTrue(sends.isEmpty()) }
        tap("home.light.KITCHEN")
        tap("home.setup.KITCHEN")
        tap("binding.clear.LIGHT")
        node("binding.done").performClick()
        tap("home.setup.HALL_1")
        node("binding.slot.LIGHT").assertExists()
        node("binding.slot.ACTUAL").assertDoesNotExist()
        node("binding.slot.TARGET").assertDoesNotExist()
        node("binding.done").performClick()
        ui.runOnIdle {
            assertEquals(listOf("1/1/1" to 1), sends)
            assertTrue(state.bindings.isEmpty())
            assertEquals(ControlKind.SWITCH, state.items.first().approved)
        }
    }

    @Test
    fun expertToolsAreAvailableOnlyThroughTheMenuOnTheOverview() {
        show()
        val tools = listOf("home.details", "home.climate", "expert.LEARN", "expert.LIVE", "expert.OTA", "expert.DEVICES")
        tools.forEach { node(it).assertDoesNotExist() }
        node("home.menu").performClick()
        tools.forEach { node(it).assertExists() }
        node("home.details").performClick()
        node("dashboard.back").performClick()
        tools.forEach { node(it).assertDoesNotExist() }
        ui.runOnIdle { assertTrue(sends.isEmpty()) }
    }

    @Test
    fun diagnosisShowsDisplacedKitchenPairAndFollowsChangesWithoutBusActions() {
        val shift = item(RoomSlot.OFFSET, "1/1/4", ControlKind.OFFSET, -10)
            .copy(base = 220, approved = ControlKind.OFFSET)
        val livingShift = item(RoomSlot.OFFSET, "1/2/4", ControlKind.OFFSET, 0)
        val kitchen = listOf(RoomBinding(room, RoomSlot.TARGET, "1/1/3"),
            RoomBinding(room, RoomSlot.OFFSET, "1/1/4"), RoomBinding(room, RoomSlot.ACTUAL, "1/1/2"))
        state = state.copy(active = true, connected = true,
            items = listOf(temp.copy(options = emptyList()), shift, livingShift, sensor),
            bindings = kitchen + RoomBinding(HomeRoom.LIVING, RoomSlot.OFFSET, "1/2/4"))
        val before = state
        show()
        node("home.target.LIVING").assertExists()
        node("home.plus.KITCHEN").assertDoesNotExist()
        node("home.menu").performClick()
        ui.onNodeWithContentDescription("Zuordnung prüfen").assertExists()
        node("home.climate").performClick()
        node("climate.conflict").assertExists()
        node("climate.controller").assertTextEquals("Regler · Wohnzimmer")
        ui.onNodeWithText("Verschiebung im Wohnzimmer hat Vorrang", substring = true).assertExists()
        ui.onNodeWithText("fehlt der Sollwert", substring = true).assertExists()
        node("climate.selected.TARGET").assertTextEquals("Nicht zugeordnet")
        node("climate.selected.OFFSET").assertTextEquals("Wohnzimmer · 1/2/4")
        node("climate.ignored.TARGET").assertTextEquals("Nicht verwendet · Küche · 1/1/3")
        node("climate.ignored.OFFSET").assertTextEquals("Nicht verwendet · Küche · 1/1/4")
        node("climate.selected.ACTUAL").performScrollTo().assertTextEquals("Küche · 1/1/2")
        ui.runOnIdle {
            assertEquals(before, state)
            state = before.copy(bindings = kitchen)
        }
        node("climate.conflict").assertDoesNotExist()
        node("climate.controller").performScrollTo().assertTextEquals("Regler · Küche")
        node("climate.selected.TARGET").assertTextEquals("Küche · 1/1/3")
        node("climate.selected.OFFSET").assertTextEquals("Küche · 1/1/4")
        node("climate.close").performClick()
        node("climate.controller").assertDoesNotExist()
        node("home.plus.KITCHEN").assertIsEnabled()
        ui.runOnIdle {
            assertEquals(before.copy(bindings = kitchen), state)
            assertEquals(0, refreshes)
            assertTrue(sends.isEmpty())
        }
    }

    @Test
    fun diagnosisDistinguishesUnresolvedAndAbsoluteSetpointsWhileOffline() {
        val living = item(RoomSlot.TARGET, "1/2/3", ControlKind.SETPOINT, 220)
        state = state.copy(loading = true, items = listOf(living.copy(gatewayKey = "other")),
            bindings = listOf(RoomBinding(HomeRoom.LIVING, RoomSlot.TARGET, "1/2/3")))
        show()
        node("home.menu").performClick()
        node("home.climate").performClick()
        node("climate.controller").assertDoesNotExist()
        ui.onNodeWithText("Zuordnungen werden geladen …").assertExists()
        ui.runOnIdle { state = state.copy(loading = false) }
        node("climate.controller").assertTextEquals("Regler · Wohnzimmer")
        node("climate.selected.TARGET").assertTextContains("Funktion nicht eindeutig gefunden", substring = true)
        ui.runOnIdle { state = state.copy(items = listOf(living)) }
        node("climate.selected.TARGET").assertTextEquals("Wohnzimmer · 1/2/3")
        ui.onNodeWithText("Ein absoluter Sollwert", substring = true).assertExists()
        node("climate.conflict").assertDoesNotExist()
        ui.runOnIdle { state = state.copy(bindings = emptyList()) }
        node("climate.controller").assertTextEquals("Kein Regler zugeordnet")
        node("climate.close").performClick()
        ui.runOnIdle {
            assertFalse(state.active)
            assertNull(state.items.single().approved)
            assertEquals(0, refreshes)
            assertTrue(sends.isEmpty())
        }
    }

    @Test
    fun startsAtHomeEvenDuringRecordingAndReturnsFromEveryExpertTool() {
        val host = SnackbarHostState()
        ui.setContent {
            MaterialTheme(colorScheme = MertenKnxLightColors) {
                KnxNavigation(KnxScannerUiState(isBusMonitorRunning = true), host) { page, padding, go ->
                    if (page == null) {
                        RoomDashboard(Modifier.padding(padding), listOf(gateway), state.copy(blocked = true),
                            fake, onExpert = go, onLearn = { go(ExpertPage.LEARN) })
                    } else {
                        Text("Ansicht $page", Modifier.padding(padding))
                    }
                }
            }
        }
        for (page in ExpertPage.entries) {
            ui.onNodeWithText("Zuhause").assertIsDisplayed()
            node("expert.back").assertDoesNotExist()
            node("home.menu").performClick()
            node("expert.$page").performScrollTo().performClick()
            ui.onNodeWithText("Ansicht $page").assertExists()
            node("expert.back").performClick()
        }
        ui.onNodeWithText("Zur Sitzung").performClick()
        ui.onNodeWithText("Ansicht LEARN").assertExists()
        ui.runOnIdle { assertTrue(sends.isEmpty()) }
    }

    @Test
    fun compactAndExpandedWidthsKeepTheSameReadingOrder() {
        var width by mutableStateOf(360f)
        ui.setContent {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val density = Density(constraints.maxWidth / width, 1f)
                CompositionLocalProvider(LocalDensity provides density) {
                    MaterialTheme(colorScheme = MertenKnxLightColors) {
                        RoomDashboard(Modifier, listOf(gateway), state, fake) { error("Unexpected learning") }
                    }
                }
            }
        }
        fun bounds(room: HomeRoom) = node("home.group.$room").fetchSemanticsNode().boundsInRoot
        assertTrue(bounds(HomeRoom.BEDROOM).top >= bounds(HomeRoom.LIVING).bottom)
        assertTrue(bounds(HomeRoom.HALL_1).top >= bounds(HomeRoom.BEDROOM).bottom)
        ui.runOnIdle { width = 830f }
        dashboardRooms.chunked(2).forEach { pair ->
            val left = bounds(pair.first())
            val right = bounds(pair.last())
            assertTrue(right.left >= left.right)
            assertEquals(left.top, right.top, 1f)
        }
        assertTrue(bounds(HomeRoom.HALL_1).top >= bounds(HomeRoom.LIVING).bottom)
        assertTrue(bounds(HomeRoom.BATH).top >= bounds(HomeRoom.GUEST_WC).bottom)
        ui.runOnIdle { assertTrue(sends.isEmpty()) }
    }

    @Test
    fun combinedRoomsUseOneThermostatAndFourIndependentLightsIncludingBothHalls() {
        val lights = listOf(
            HomeRoom.LIVING to item(RoomSlot.LIGHT, "1/2/1", ControlKind.SWITCH, 1),
            HomeRoom.KITCHEN to lamp,
            HomeRoom.HALL_1 to item(RoomSlot.LIGHT, "1/3/1", ControlKind.SWITCH, 0),
            HomeRoom.HALL_2 to item(RoomSlot.LIGHT, "1/3/2", ControlKind.SWITCH, 1)
        )
        val livingSensor = item(RoomSlot.ACTUAL, "1/2/2", null, 219)
        val livingTarget = item(RoomSlot.TARGET, "1/2/3", ControlKind.SETPOINT, 220)
        state = state.copy(items = lights.map { it.second.copy(binary = true, approved = ControlKind.SWITCH) } +
            listOf(sensor, livingSensor, temp.copy(approved = ControlKind.SETPOINT),
                livingTarget.copy(approved = ControlKind.SETPOINT)))
        lights.forEach { (owner, control) -> fake.bind(owner, RoomSlot.LIGHT, control, gateway.controlKey()) }
        fake.bind(HomeRoom.KITCHEN, RoomSlot.ACTUAL, sensor, gateway.controlKey())
        fake.bind(HomeRoom.KITCHEN, RoomSlot.TARGET, temp, gateway.controlKey())
        fake.bind(HomeRoom.LIVING, RoomSlot.ACTUAL, livingSensor, gateway.controlKey())
        fake.bind(HomeRoom.LIVING, RoomSlot.TARGET, livingTarget, gateway.controlKey())
        fake.connect()
        show()

        ui.onAllNodesWithText("Wohnzimmer & Küche", useUnmergedTree = true).assertCountEquals(1)
        ui.onNodeWithTag("home.actual.LIVING", useUnmergedTree = true).assertTextEquals("21,9°C")
        ui.onNodeWithTag("home.actual.KITCHEN", useUnmergedTree = true).assertDoesNotExist()
        node("home.value.LIVING").assertTextEquals("22,0°")
        node("home.value.KITCHEN").assertDoesNotExist()
        node("home.plus.KITCHEN").assertDoesNotExist()
        lights.forEach { (owner, _) -> tap("home.light.$owner") }
        val expected = listOf("1/2/1" to 0, "1/1/1" to 1, "1/3/1" to 1, "1/3/2" to 0)
        tap("home.plus.LIVING")
        ui.runOnIdle { assertEquals(expected, sends) }
        tap("home.send.LIVING")
        ui.runOnIdle {
            assertEquals(expected + ("1/2/3" to 225), sends)
            assertEquals(8, state.bindings.size)
        }
    }

    @Test
    fun statusProgressPreventsWritesAndDistinguishesRepliesFromBusUpdates() {
        val addresses = listOf("1/1/1", "1/1/2", "1/1/3")
        val reading = StatusSync(addresses = addresses, sent = 1, running = true)
        fake.bind(room, RoomSlot.LIGHT, lamp, gateway.controlKey())
        fake.approve(lamp, ControlKind.SWITCH)
        fake.connect()
        state = state.copy(sync = reading)
        show()
        node("home.sync").assertTextContains("Synchronisiere … 1/3")
        node("home.light.KITCHEN").assertIsNotEnabled()
        node("home.setup.KITCHEN").assertIsNotEnabled()
        node("home.refresh").assertIsNotEnabled()
        node("home.disconnect").assertIsEnabled()
        ui.runOnIdle {
            state = state.copy(sync = reading.copy(running = false, sent = 3,
                answered = setOf("1/1/1"), fresh = setOf("1/1/1", "1/1/2")))
        }
        node("home.sync").assertTextContains("1 Antwort · 1 vom Bus · 1 offen").performClick()
        node("home.sync.list").performScrollToIndex(1)
        ui.onNodeWithText("1/1/1 · Antwort erhalten").assertExists()
        node("home.sync.list").performScrollToIndex(2)
        ui.onNodeWithText("1/1/2 · Buswert ohne Leseantwort").assertExists()
        node("home.sync.list").performScrollToIndex(3)
        ui.onNodeWithText("1/1/3 · Keine Rückmeldung").assertExists()
        node("home.sync.close").performClick()
        node("home.refresh").performClick()
        ui.runOnIdle {
            assertEquals(1, refreshes)
            assertTrue(sends.isEmpty())
        }
    }

    @Test
    fun conflictingLightReplyExplainsBothValuesAndRequiresExplicitChoice() {
        val address = lamp.assignment.address
        val conflict = lamp.copy(approved = ControlKind.SWITCH, conflictingSwitch = 1,
            lightSource = "1.1.3", value = "Aus")
        state = state.copy(active = true, connected = true, items = listOf(conflict),
            bindings = listOf(RoomBinding(room, RoomSlot.LIGHT, address)),
            sync = StatusSync(addresses = listOf(address), sent = 1,
                answered = setOf(address), fresh = setOf(address)))
        fun assertConflictInDialog() {
            for (part in listOf("Schaltbefehl Ein", "Leseantwort Aus", "1.1.3")) {
                ui.onNode(isDialog()).assert(hasAnyDescendant(hasText(part, substring = true)))
            }
        }

        show()
        node("home.light.KITCHEN").assertTextContains("Ein?")
        ui.onNodeWithText("1 Licht an", substring = true).assertDoesNotExist()
        node("home.sync").performClick()
        node("home.sync.list").performScrollToIndex(1)
        assertConflictInDialog()
        node("home.sync.close").performClick()

        tap("home.light.KITCHEN")
        assertConflictInDialog()
        ui.runOnIdle { assertTrue(sends.isEmpty()) }
        ui.onNodeWithText("Aus").performClick()
        ui.runOnIdle { assertEquals(listOf(address to 0), sends) }
    }

    @Test
    fun separateLightFeedbackControlsDisplayButOnlyCommandAddressGetsWrites() {
        val address = "1/1/8"
        val report = item(RoomSlot.FEEDBACK, address, null, 1).copy(binary = true, seen = "12:04")
        val read = StatusSync(addresses = listOf(address), sent = 1)
        state = state.copy(items = listOf(lamp, report, sensor))
        fake.bind(room, RoomSlot.LIGHT, lamp, gateway.controlKey())
        fake.approve(lamp, ControlKind.SWITCH)
        show()
        tap("home.setup.KITCHEN")
        tap("binding.slot.FEEDBACK")
        node("binding.pick.1/1/1").assertDoesNotExist()
        node("binding.pick.1/1/2").assertDoesNotExist()
        node("binding.pick.$address").performClick()
        node("binding.review.FEEDBACK").assertDoesNotExist()
        node("binding.done").performClick()
        ui.runOnIdle {
            fake.connect()
            state = state.copy(sync = read)
        }
        node("home.light.KITCHEN").assertTextContains("Ein?")
        tap("home.light.KITCHEN")
        ui.onNodeWithText("Zuletzt Ein · 12:04", substring = true).assertExists()
        ui.onNodeWithText("Abbrechen").performClick()
        ui.runOnIdle {
            assertTrue(sends.isEmpty())
            state = state.copy(sync = read.copy(answered = setOf(address), fresh = setOf(address)))
        }
        ui.onNodeWithText("1 Licht an").assertExists()
        tap("home.light.KITCHEN")
        ui.runOnIdle { assertEquals(listOf("1/1/1" to 0), sends) }
    }

    @Test
    fun sensorIsReadOnlyAndTargetNeedsExplicitSubmit() {
        fake.bind(room, RoomSlot.ACTUAL, sensor, gateway.controlKey())
        fake.bind(room, RoomSlot.TARGET, temp, gateway.controlKey())
        fake.approve(temp, ControlKind.SETPOINT)
        fake.connect()
        show()
        // The clickable room merges its descendants for TalkBack. Inspect the value itself.
        ui.onNodeWithTag("home.actual.KITCHEN", useUnmergedTree = true).assertTextEquals("20,8°C")
        tap("home.plus.KITCHEN")
        node("home.value.KITCHEN").assertTextEquals("21,5°")
        tap("home.cancel.KITCHEN")
        node("home.value.KITCHEN").assertTextEquals("21,0°")
        tap("home.minus.KITCHEN")
        ui.runOnIdle { assertTrue(sends.isEmpty()) }
        tap("home.send.KITCHEN")
        node("home.send.KITCHEN").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(listOf("1/1/3" to 205), sends)
            state = state.copy(busyAddress = "1/1/3")
        }
        node("home.minus.KITCHEN").assertIsNotEnabled()
        ui.runOnIdle { state = state.copy(busyAddress = null) }
        tap("home.plus.KITCHEN")
        node("home.disconnect").performClick()
        node("home.connect").performClick()
        node("home.send.KITCHEN").assertDoesNotExist()
        node("home.menu").performClick()
        node("home.details").performClick()
        node("dashboard.back").performClick()
        ui.onNodeWithTag("home.actual.KITCHEN", useUnmergedTree = true).assertTextEquals("20,8°C")
        ui.runOnIdle { assertEquals(1, sends.size) }
    }

    @Test
    fun sameTemperatureReceivesANewStampAndMissingValueClearsIt() {
        val first = LocalDate.now().minusDays(1).atTime(10, 41)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val old = sensor.copy(temperatureReceivedAtMs = first)
        state = state.copy(items = listOf(old))
        fake.bind(room, RoomSlot.ACTUAL, old, gateway.controlKey())
        show()
        ui.onNodeWithText("10:41)", substring = true, useUnmergedTree = true).assertExists()
        ui.runOnIdle { state = state.copy(items = listOf(old.copy(temperatureReceivedAtMs = first + 900_000L))) }
        ui.onNodeWithText("10:41)", substring = true, useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithText("10:56)", substring = true, useUnmergedTree = true).assertExists()
        ui.onNodeWithTag("home.actual.KITCHEN", useUnmergedTree = true).assertTextEquals("20,8°C")
        ui.runOnIdle { state = state.copy(items = listOf(sensor.copy(current = null))) }
        ui.onNodeWithText("(Stand ", substring = true, useUnmergedTree = true).assertDoesNotExist()
        ui.runOnIdle { assertTrue(sends.isEmpty()) }
    }

    @Test
    fun stampAgesWithoutBusTraffic() {
        val clock = ui.mainClock
        clock.autoAdvance = false
        val start = clock.currentTime
        val received = LocalDate.now().atTime(10, 41).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val stale = hasStateDescription("Seit über 30 Minuten kein neuer Istwert")
        ui.setContent {
            MaterialTheme {
                TemperatureReading("20,8°C", received, MaterialTheme.typography.bodySmall,
                    now = { received + 1_799_000L + (clock.currentTime - start) })
            }
        }
        clock.advanceTimeBy(100L)
        ui.onNodeWithText("(Stand 10:41)").assertExists()
        ui.onNode(stale).assertDoesNotExist()
        clock.advanceTimeBy(2_000L)
        ui.onNode(stale).assertExists()
        clock.autoAdvance = true
    }

    @Test
    fun offsetNeedsApprovalAndSendsOnlyKelvinWhileTargetRemainsFeedback() {
        val feedback = temp.copy(options = emptyList())
        val offset = item(RoomSlot.OFFSET, "1/1/4", ControlKind.OFFSET, -10).copy(base = 220)
        val heat = item(RoomSlot.HEAT, "1/1/5", null, 38)
        state = state.copy(items = listOf(sensor, feedback, offset, heat))
        fake.bind(room, RoomSlot.ACTUAL, sensor, gateway.controlKey())
        fake.bind(room, RoomSlot.TARGET, feedback, gateway.controlKey())
        fake.bind(room, RoomSlot.OFFSET, offset, gateway.controlKey())
        fake.bind(room, RoomSlot.HEAT, heat, gateway.controlKey())
        show()

        ui.onNodeWithTag("home.heat.KITCHEN", useUnmergedTree = true).assertTextEquals("Stellwert 38 %")
        tap("home.setup.KITCHEN")
        node("binding.slot.TARGET").assertIsNotEnabled()
        node("binding.slot.OFFSET").assertIsNotEnabled()
        node("binding.review.TARGET").assertDoesNotExist()
        node("binding.review.HEAT").assertDoesNotExist()
        node("binding.done").performClick()
        node("home.plus.KITCHEN").assertDoesNotExist()
        tap("home.target.KITCHEN")
        node("control.confirm.1/1/4").performClick()
        node("home.minus.KITCHEN").assertIsNotEnabled()
        node("home.connect").performClick()
        tap("home.minus.KITCHEN")
        node("home.value.KITCHEN").assertTextEquals("20,5°")
        node("home.send.KITCHEN").assertTextEquals("20,5°C · -1,5 K senden")
        ui.runOnIdle { assertTrue(sends.isEmpty()) }
        tap("home.send.KITCHEN")
        node("home.value.KITCHEN").assertTextEquals("21,0°")
        ui.runOnIdle { assertEquals(listOf("1/1/4" to -15), sends) }

        repeat(4) { tap("home.minus.KITCHEN") }
        node("home.value.KITCHEN").assertTextEquals("19,0°")
        node("home.minus.KITCHEN").assertIsNotEnabled()
        ui.runOnIdle {
            // Mismatched pair cancels any draft, even if an old absolute grant exists.
            state = state.copy(items = state.items.map {
                if (it == feedback) temp.copy(approved = ControlKind.SETPOINT, current = 220) else it
            })
        }
        node("home.send.KITCHEN").assertDoesNotExist()
        node("home.plus.KITCHEN").assertDoesNotExist()
        ui.runOnIdle {
            state = state.copy(items = state.items.map {
                if (it.assignment == offset.assignment) it.copy(base = null, options = emptyList()) else it
            })
        }
        tap("home.target.KITCHEN")
        node("control.revoke.1/1/4").performScrollTo().performClick()
        ui.runOnIdle {
            assertNull(state.linked(room, RoomSlot.OFFSET)?.approved)
            assertEquals(listOf("1/1/4" to -15), sends)
        }
    }
}
