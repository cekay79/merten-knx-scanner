package de.cekay.mertenknx.control

import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.KnxBusTelegram
import de.cekay.mertenknx.knx.MertenMatchTier
import de.cekay.mertenknx.learning.*
import org.junit.Assert.*
import org.junit.Test

class StatusSyncTest {
    private val gateway = DiscoveredKnxDevice(
        id = "kitchen", ipAddress = "192.168.1.10", friendlyName = "Test",
        individualAddress = "1.1.10", topologyRole = "", knxMedium = "TP1",
        serialNumberHex = "", knxManufacturerCode = 12, macAddress = "", multicastAddress = "",
        projectInstallationId = 0, programmingModeActive = false, vendorName = "Merten",
        detectedModelHint = "", matchTier = MertenMatchTier.MERTEN_DIRECT
    )
    private val room = HomeRoom.KITCHEN
    private val light = Assignment("1/1/1", room.label, "Licht", FunctionType.LIGHT)
    private val report = light.copy(address = "1/1/2", name = "Status")
    private val sensor = light.copy(address = "1/1/3", type = FunctionType.TEMPERATURE)
    private val binding = RoomBinding(room, RoomSlot.LIGHT, light.address)
    private val feedback = RoomBinding(room, RoomSlot.FEEDBACK, report.address)
    private val binary = GroupStats(report.address, 1, 0, 0, "1.1.12", "12:00", listOf(0), true)
    private val sample = LearningState(gateway = gateway, bindings = listOf(binding, feedback),
        assignments = listOf(light, sensor, report), groups = listOf(binary))
    private val response = KnxBusTelegram("1", "12:02", "1.1.12", report.address, true,
        "GroupResponse", "", "", "Test", payload = listOf(1), inlineValue = true)

    @Test fun onlySavedStatusAddressesAndNeverTheSeparateCommandAreRead() {
        val ignored = listOf(
            light.copy(address = "0/0/0"), light.copy(address = "32/1/1"),
            light.copy(address = "2/2/2", type = FunctionType.STOP),
            light.copy(address = "2/2/3", type = FunctionType.SHUTTER),
            light.copy(address = "2/2/4", type = FunctionType.DIMMING),
            light.copy(address = "2/2/5", type = FunctionType.OTHER)
        )
        val passive = binary.copy(address = "1/1/5")
        val data = sample.copy(assignments = sample.assignments + ignored, groups = sample.groups + passive)
        assertEquals(listOf(report.address, sensor.address), data.readTargets().map { it.address })
        assertTrue(data.copy(active = true).readTargets().isEmpty())
        assertTrue(data.copy(loading = true).readTargets().isEmpty())
        assertTrue(data.copy(gateway = null).readTargets().isEmpty())
        val duplicate = data.copy(assignments = data.assignments + sensor)
        assertEquals(listOf(report.address), duplicate.readTargets().map { it.address })
        val single = sample.copy(bindings = listOf(binding), assignments = listOf(light))
        assertEquals(light.address, single.readTargets().single().address)
        assertFalse(ReadRound(emptyList()).initial.running)
    }

    @Test fun onlyTimelyMatchingResponsesCountAndSpontaneousUpdatesRemainVisible() {
        val scan = ReadRound(sample.readTargets())
        val start = scan.initial
        assertTrue(scan.received(start, response, 99).answered.isEmpty())
        scan.requested(report.address, 100)
        for (invalid in listOf(
            response.copy(apciType = "GroupRead"), response.copy(isGroupAddress = false),
            response.copy(destinationAddress = light.address), response.copy(inlineValue = false),
            response.copy(payload = listOf(2)), response.copy(payload = emptyList())
        )) assertEquals(start, scan.received(start, invalid, 150))
        for (other in listOf(
            scan.received(start, response.copy(apciType = "GroupWrite"), 160),
            scan.received(start, response, 101 + ReadRound.RESPONSE_MS),
            scan.received(start.copy(running = false), response, 200)
        )) {
            assertTrue(other.answered.isEmpty())
            assertEquals(setOf(report.address), other.fresh)
        }
        val answer = scan.received(start, response, 170)
        assertEquals(setOf(report.address), answer.answered)
        assertEquals(answer, scan.received(answer, response, 175))
    }

    @Test fun temperatureRequiresPlausibleTwoByteValueAndPairedControllerMustMatch() {
        val value = response.copy(destinationAddress = sensor.address, inlineValue = false,
            payload = listOf(0x07, 0xD0))
        val temp = ReadTarget(sensor.address, sensor.type)
        assertTrue(temp.accepts(value))
        assertFalse(temp.accepts(value.copy(payload = listOf(0x7F, 0xFF))))
        assertFalse(temp.accepts(value.copy(payload = listOf(0x07))))
        assertFalse(temp.accepts(value.copy(inlineValue = true)))
        val target = ReadTarget(sensor.address, FunctionType.SETPOINT, value.sourceAddress)
        assertTrue(target.accepts(value))
        assertFalse(target.accepts(value.copy(sourceAddress = "1.1.99")))
        assertFalse(target.accepts(value.copy(payload = listOf(0x07, 0xD1))))
        val shift = target.copy(type = FunctionType.OFFSET)
        assertTrue(shift.accepts(value.copy(payload = listOf(0x87, 0xCE))))
        assertFalse(shift.accepts(value))
    }

    @Test fun conflictingSwitchIsDiagnosticOnlyAndSurvivesARepeatedReplyAfterRestore() {
        for (sent in 0..1) {
            val reply = response.copy(destinationAddress = light.address, payload = listOf(1 - sent))
            val old = binary.copy(address = light.address, writes = 1)
            val seen = LearningEngine.observe(listOf(old), reply, lightWrite = sent)
            assertEquals(1, seen.single().writes)
            assertEquals(2, seen.single().count)
            assertEquals(reply.payload, seen.single().payload)
            assertEquals(sent, seen.single().conflictingSwitch)
            val saved = Inventory.decode(Inventory(groups = seen, assignments = listOf(light),
                bindings = listOf(binding)).encode())
            assertTrue(saved.permissions.isEmpty())
            val repeated = LearningEngine.observe(saved.groups, reply)
            val data = sample.copy(groups = repeated, assignments = saved.assignments, bindings = saved.bindings)
            val state = ControlState(gateway = gateway, connected = true, bindings = data.bindings,
                items = ControlPolicy.items(data), sync = StatusSync(addresses = listOf(light.address),
                    fresh = setOf(light.address), answered = setOf(light.address)))
            val item = state.items.single()
            assertEquals(1 - sent, item.current)
            assertEquals(reply.sourceAddress, item.lightSource)
            assertNull(item.approved)
            assertNull(ControlPolicy.command(data, item, sent))
            val reading = state.lightReading(room)
            assertTrue(reading.conflict)
            assertTrue(reading.stale)
            assertFalse(reading.commanded)
            assertEquals(sent, reading.value)
            assertNull(reading.seen) // The response timestamp belongs to the opposite value.
            val match = reply.copy(payload = listOf(sent))
            assertNull(LearningEngine.observe(repeated, match).single().conflictingSwitch)
            assertNull(LearningEngine.observe(repeated, reply.copy(apciType = "GroupWrite")).single().conflictingSwitch)
            assertNull(LearningEngine.observe(repeated, reply, lightWrite = 1 - sent).single().conflictingSwitch)
        }
    }

    @Test fun replyRacingConfirmationDoesNotCreateAnotherObservationOrOverrideSeparateFeedback() {
        val session = LearningSession().apply {
            select(gateway)
            loaded(Inventory(groups = listOf(binary.copy(address = light.address, writes = 1), binary),
                assignments = listOf(light, report), bindings = listOf(binding)))
        }
        session.observeMapped(response.copy(destinationAddress = light.address))
        val raw = session.state.value.groups.first()
        session.compareLightReply(raw, 0)
        assertEquals(raw.copy(conflictingSwitch = 0), session.state.value.groups.first())
        val data = session.state.value
        val command = ControlPolicy.items(data).single { it.assignment == light }
        assertEquals(0, command.conflictingSwitch)
        val bound = data.copy(bindings = sample.bindings)
        val control = ControlState(gateway = gateway, connected = true, bindings = bound.bindings,
            items = ControlPolicy.items(bound), sync = StatusSync(addresses = listOf(report.address),
                fresh = setOf(report.address)))
        assertNull(control.linked(room, RoomSlot.LIGHT)?.conflictingSwitch)
        assertFalse(control.lightReading(room).conflict)
        assertFalse(control.lightReading(room).stale)
        assertTrue(control.lightReading(room).separate)
        assertEquals(0, control.lightReading(room).value)
        session.observeMapped(response.copy(destinationAddress = light.address, apciType = "GroupWrite"))
        session.compareLightReply(raw, 0)
        assertNull(session.state.value.groups.first().conflictingSwitch)
    }

    @Test fun noFeedbackNeverFallsBackToCommandOrAnInventedOffValue() {
        val state = ControlState(gateway = gateway, connected = true, bindings = sample.bindings,
            items = ControlPolicy.items(sample), lastCommands = mapOf(light.address to 1),
            sync = StatusSync(addresses = listOf(report.address), sent = 1))
        val old = state.lightReading(room)
        assertEquals(0, old.value)
        assertFalse(old.commanded)
        assertTrue(old.separate)
        assertTrue(old.stale)
        assertNotNull(old.seen)
        val missing = state.copy(items = state.items.filterNot { it.assignment == report })
        assertNull(missing.lightReading(room).value)
        val fresh = state.copy(sync = state.sync.copy(fresh = setOf(report.address)))
        assertFalse(fresh.lightReading(room).stale)
        assertEquals(0, fresh.lightReading(room).value)
        assertTrue(fresh.copy(connected = false).lightReading(room).stale)
    }
}
