package de.cekay.mertenknx.learning

import de.cekay.mertenknx.control.*
import de.cekay.mertenknx.knx.*
import org.junit.Assert.*
import org.junit.Test

class ThermostatIntegrationTest {
    private val source = "2.1.34"
    private val room = HomeRoom.BATH
    private val heat = "6/1/27"
    private val target = "6/1/22"
    private val offset = "6/1/23"
    private val sensor = "6/1/21"
    private val gateway = DiscoveredKnxDevice(
        id = "fixture", ipAddress = "192.168.10.2", friendlyName = "Test",
        individualAddress = "1.1.0", topologyRole = "", knxMedium = "",
        serialNumberHex = "", knxManufacturerCode = null, macAddress = "", multicastAddress = "",
        projectInstallationId = 0, programmingModeActive = false, vendorName = "", detectedModelHint = "",
        matchTier = MertenMatchTier.STANDARD_KNX_GATEWAY
    )
    private fun session(saved: Inventory = Inventory()) = LearningSession().apply {
        select(gateway)
        loaded(saved)
    }
    private fun frame(address: String, vararg bytes: Int) = KnxBusTelegram(
        "frame", "00:00", source, address, true, "GroupWrite", "", "", "test", bytes.toList()
    )
    private fun LearningSession.snapshot() = state.value.let {
        Inventory(it.groups, it.assignments, it.permissions, it.bindings)
    }
    private fun LearningSession.item(address: String) =
        ControlPolicy.items(state.value).single { it.assignment.address == address }

    // Synthetic bus, six regulator changes with independent fixed KNX encodings.
    private fun learn(mode: SessionMode = SessionMode.LIVE) = session().apply {
        begin(mode, 600_000, 0)
        connection("Test", true)
        val shift = listOf(0x876A, 0x879C, 0x87CE, 0)
        val set = listOf(0x0C01, 0x0C1A, 0x0C33, 0x0C4C)
        val output = listOf(66, 97, 128, 163)
        accept(frame(sensor, 7, 0xB2), 100)
        listOf(0, 1, 2, 3, 2, 1).forEachIndexed { index, i ->
            val start = 1_000L + index * 700L
            accept(frame(offset, shift[i] shr 8, shift[i] and 255), start)
            accept(frame(heat, output[i]), start + 20)
            accept(frame(target, set[i] shr 8, set[i] and 255), start + 60)
        }
    }

    private fun accepted() = learn().apply {
        end("Test")
        assertTrue(adoptThermostat(state.value.thermostats.single(), room, sensor))
    }

    @Test
    fun portableBackupKeepsTheRegulatorPairWithoutApprovalsOrRequiredObservations() {
        val scan = accepted()
        assertTrue(scan.approve(scan.item(offset), ControlKind.OFFSET))
        val text = InventoryBackup.encode(scan.state.value)
        val restored = InventoryBackup.read(text.byteInputStream(), gateway).inventory
        assertEquals(scan.snapshot().copy(permissions = emptyMap()), restored)
        assertNull(session(restored).item(offset).approved)
        val broken = org.json.JSONObject(text)
        val bindings = broken.getJSONObject("inventory").getJSONArray("bindings")
        bindings.remove((0 until bindings.length()).single { bindings.getJSONObject(it).getString("slot") == "TARGET" })
        assertThrows(Exception::class.java) {
            InventoryBackup.read(broken.toString().byteInputStream(), gateway)
        }
        scan.clearObservations()
        val cleared = InventoryBackup.encode(scan.state.value)
        assertEquals(scan.snapshot(), InventoryBackup.read(cleared.byteInputStream(), gateway).inventory)
    }

    @Test
    fun reviewAndExplicitApprovalWorkInAllReadModes() {
        for (mode in SessionMode.entries) {
            val scan = learn(mode)
            val candidate = scan.state.value.thermostats.single()
            assertEquals(ThermostatCandidate(source, target, offset, heat, 220, 6), candidate)
            assertFalse(scan.adoptThermostat(candidate, room, sensor))
            assertTrue(scan.snapshot().assignments.isEmpty())
            scan.end("Test")
            assertEquals(sensor, scan.state.value.actualOptions(candidate).single().address)
            if (mode == SessionMode.LIVE) assertEquals(Inventory(), scan.snapshot())
            assertFalse(scan.adoptThermostat(candidate.copy(base = 240), room, null))
            assertFalse(scan.adoptThermostat(candidate, HomeRoom.HALL_1, null))
            assertFalse(scan.adoptThermostat(candidate, room, target))
            assertTrue(scan.adoptThermostat(candidate, room, sensor))
            assertTrue(scan.state.value.thermostats.isEmpty())
            assertEquals(4, scan.snapshot().bindings.size)
            assertEquals(197, scan.item(sensor).current)
            assertEquals(210, scan.item(target).current)
            assertEquals(38, scan.item(heat).current)
            assertEquals(-10, scan.item(offset).current)
            assertEquals(220, scan.item(offset).base)
            assertTrue(scan.item(target).options.isEmpty())
            assertTrue(scan.item(heat).options.isEmpty())
            assertFalse(scan.approve(scan.item(target), ControlKind.SETPOINT))
            assertFalse(scan.approve(scan.item(heat), ControlKind.LEVEL))
            assertNull(ControlPolicy.command(scan.state.value, scan.item(offset), -20))
            assertTrue(scan.approve(scan.item(offset), ControlKind.OFFSET))
            val restored = session(Inventory.decode(scan.snapshot().encode()))
            assertEquals(scan.snapshot(), restored.snapshot())
            val item = restored.item(offset)
            assertEquals(ControlCommand(offset, ControlKind.OFFSET, -20),
                ControlPolicy.command(restored.state.value, item, -20))
            for (bad in listOf(-35, -10, -1, 1, 31, 200)) {
                assertNull(ControlPolicy.command(restored.state.value, item, bad))
            }
        }
    }

    @Test
    fun identicalReadingsRefreshOnlyTheAssignedSensorAcrossSessions() {
        val saved = accepted().snapshot()
        val previous = saved.copy(groups = saved.groups.map { it.copy(lastSeenMs = 1L) })
        val reading = frame(sensor, 7, 0xB2)
        for (mode in SessionMode.entries) {
            val scan = session(previous)
            scan.begin(mode, 600_000L, 0L)
            scan.connection("Test", true)
            scan.accept(frame(target, 0x0C, 0x1A), 100L)
            scan.accept(reading.copy(apciType = "GroupRead"), 200L)
            assertEquals(1L, scan.item(sensor).temperatureReceivedAtMs)
            assertNull(scan.item(target).temperatureReceivedAtMs)
            scan.accept(reading.copy(apciType = "GroupResponse"), 300L)
            val group = scan.snapshot().groups.single { it.address == sensor }
            assertEquals(197, scan.item(sensor).current)
            assertEquals(0, group.changes)
            assertTrue(group.lastSeenMs > 1L)
            assertEquals(group.lastSeenMs, scan.item(sensor).temperatureReceivedAtMs)
            val restored = session(Inventory.decode(scan.snapshot().encode()))
            assertEquals(group.lastSeenMs, restored.item(sensor).temperatureReceivedAtMs)
        }

        val control = session(previous)
        control.observeMapped(reading)
        assertTrue(requireNotNull(control.item(sensor).temperatureReceivedAtMs) > 1L)
        control.observeMapped(frame(sensor, 0x7F, 0xFF))
        assertNull(control.item(sensor).temperatureReceivedAtMs)
        assertNull(control.item(sensor).seen)
        control.clearObservations()
        assertNull(control.item(sensor).temperatureReceivedAtMs)
    }

    @Test
    fun pairedTargetOnlyDisplaysAndCannotBeReboundOrApproved() {
        val scan = accepted()
        val key = gateway.controlKey()
        assertFalse(scan.bind(room, RoomSlot.OFFSET, null, key))
        assertFalse(scan.bind(room, RoomSlot.TARGET, null, key))
        scan.save(scan.item(target).assignment.copy(type = FunctionType.DIMMING))
        scan.remove(target)
        assertEquals(FunctionType.SETPOINT, scan.item(target).assignment.type)
        val forged = scan.snapshot().copy(permissions = mapOf(target to Permission(key, ControlKind.SETPOINT)))
        assertTrue(Inventory.decode(forged.encode()).permissions.isEmpty())
        assertNull(session(forged).item(target).approved)
        scan.remove(offset)
        assertTrue(scan.bind(room, RoomSlot.TARGET, null, key))
        assertNull(scan.item(target).approved)
    }

    @Test
    fun changingBaseInvalidatesOldDraftAndForeignSourceRevokesTheGrant() {
        val scan = accepted()
        assertTrue(scan.approve(scan.item(offset), ControlKind.OFFSET))
        val old = scan.item(offset)
        scan.observeMapped(frame(target, 0x0C, 0x33))
        assertNull(scan.item(offset).base)
        assertNull(ControlPolicy.command(scan.state.value, old, -5))
        assertTrue(Inventory.decode(scan.snapshot().encode()).permissions.isEmpty())
        scan.observeMapped(frame(offset, 0x87, 0xCE))
        assertEquals(220, scan.item(offset).base)
        assertNull(ControlPolicy.command(scan.state.value, old, -20))
        scan.observeMapped(frame(target, 0x0C, 0x33).copy(sourceAddress = "2.1.35"))
        assertTrue(scan.snapshot().permissions.isEmpty())
        scan.observeMapped(frame(target, 0x0C, 0x33))
        assertNull(scan.item(offset).approved)
    }

    @Test
    fun conflictOnEitherSideOfThePairRevokesOnlyItsGrantAndPreservesMeasurements() {
        for (address in listOf(target, offset)) {
            val scan = accepted()
            assertTrue(scan.approve(scan.item(offset), ControlKind.OFFSET))
            val old = scan.item(offset)
            val previous = scan.snapshot().groups
            assertFalse(scan.rejectResponse(sensor))
            assertTrue(scan.rejectResponse(address))
            assertEquals(previous, scan.snapshot().groups)
            assertFalse(scan.rejectResponse(address))
            assertNull(ControlPolicy.command(scan.state.value, old, -5))
            assertTrue(Inventory.decode(scan.snapshot().encode()).permissions.isEmpty())
        }
    }

    @Test
    fun verifiedTargetOnlyDoesNotReplaceRawShiftAndClearRemovesAuthorization() {
        val scan = accepted()
        assertTrue(scan.approve(scan.item(offset), ControlKind.OFFSET))
        val old = scan.item(offset)
        val prior = scan.snapshot().groups.single { it.address == offset }
        scan.observeMapped(frame(target, 0x0C, 0x33))
        val report = scan.snapshot().groups.first()
        scan.confirmShift(old, -5, report, prior)
        val restored = session(Inventory.decode(scan.snapshot().encode()))
        assertEquals(-5, restored.item(offset).current)
        assertEquals(215, restored.item(target).current)
        assertEquals(prior, restored.snapshot().groups.single { it.address == offset })
        restored.observeMapped(frame(offset, 0x87, 0x9C))
        assertNull(restored.item(offset).base)
        restored.clearObservations()
        assertTrue(restored.snapshot().permissions.isEmpty())
        assertNull(restored.item(offset).base)
    }

    @Test
    fun conflictsAndSessionChangesCannotReplaceMappings() {
        val scan = learn(SessionMode.PASSIVE)
        scan.end("Test")
        val candidate = scan.state.value.thermostats.single()
        scan.save(Assignment(heat, "Anderer Raum", "Funktion", FunctionType.OTHER))
        val before = scan.snapshot()
        assertFalse(scan.adoptThermostat(candidate, room, sensor))
        assertEquals(before, scan.snapshot())
        scan.clearTelegrams()
        assertTrue(scan.state.value.thermostats.isEmpty())
        assertFalse(scan.adoptThermostat(candidate, room, null))
        scan.select(gateway.copy(id = "different"))
        scan.loaded(Inventory())
        assertFalse(scan.adoptThermostat(candidate, room, null))
        assertEquals(Inventory(), scan.snapshot())
    }
}
