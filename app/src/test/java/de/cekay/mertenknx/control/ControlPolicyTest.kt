package de.cekay.mertenknx.control

import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.KnxBusTelegram
import de.cekay.mertenknx.knx.KnxServiceFamilyInfo
import de.cekay.mertenknx.knx.MertenMatchTier
import de.cekay.mertenknx.learning.Assignment
import de.cekay.mertenknx.learning.FunctionType
import de.cekay.mertenknx.learning.GroupStats
import de.cekay.mertenknx.learning.Inventory
import de.cekay.mertenknx.learning.LearningEngine
import de.cekay.mertenknx.learning.LearningSession
import de.cekay.mertenknx.learning.LearningState
import de.cekay.mertenknx.learning.SessionMode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlPolicyTest {
    private val gateway = DiscoveredKnxDevice(
        id = "kitchen", ipAddress = "192.168.1.10", friendlyName = "Test",
        individualAddress = "1.1.10", topologyRole = "", knxMedium = "TP1",
        serialNumberHex = "000C:12345678", knxManufacturerCode = 12,
        macAddress = "00:00:54:01:02:03", multicastAddress = "224.0.23.12",
        projectInstallationId = 0, programmingModeActive = false,
        serviceFamilies = listOf(KnxServiceFamilyInfo(4, "Tunneling", 1)),
        vendorName = "Merten", detectedModelHint = "", matchTier = MertenMatchTier.MERTEN_DIRECT
    )
    private val lamp = Assignment("1/1/1", "Küche", "Licht", FunctionType.LIGHT)
    private val binary = GroupStats(lamp.address, 1, 1, 0, "1.1.12", "12:00", listOf(1), true)
    private val temperature = binary.copy(payload = listOf(0x0C, 0x33), inlineValue = false, maxInline = 0)
    private val base = Inventory(listOf(binary), listOf(lamp))
    private val event = KnxBusTelegram(
        id = "1", timestampLabel = "12:01", sourceAddress = binary.lastSource,
        destinationAddress = lamp.address, isGroupAddress = true, apciType = "GroupWrite",
        decodedValue = "", rawHex = "", viaTransport = "Test", payload = listOf(0), inlineValue = true
    )

    private fun session(saved: Inventory = base) = LearningSession().apply {
        select(gateway)
        loaded(saved)
    }

    private fun item(state: LearningState) = ControlPolicy.items(state).single()

    private fun LearningSession.persisted() = state.value.let {
        Inventory.decode(Inventory(it.groups, it.assignments, it.permissions).encode())
    }

    private fun approved() = session().apply {
        assertTrue(approve(item(state.value), ControlKind.SWITCH))
    }

    @Test
    fun `v1_2 inventory restores observations and assignments without write permission`() {
        val old = """{"groups":[${binary.toJson()}],
            "assignments":[{"address":"1/1/1","room":"Küche","name":"Licht","type":"LIGHT"}]}"""
        val saved = Inventory.decode(old)
        assertEquals(base, saved)
        val state = session(saved).state.value
        val displayed = item(state)
        assertEquals(listOf(ControlKind.SWITCH), displayed.options)
        assertNull(displayed.approved)
        assertNull(ControlPolicy.command(state, displayed, 1))
        assertNull(ControlPolicy.command(state, displayed.copy(approved = ControlKind.SWITCH), 1))
    }

    @Test
    fun `approval is explicit scoped and reversible through JSON round trips`() {
        val current = session()
        val previous = item(current.state.value)
        assertFalse(current.approve(previous, ControlKind.MOVE))
        assertTrue(current.approve(previous, ControlKind.SWITCH))
        val restored = session(current.persisted())
        val state = restored.state.value
        val displayed = item(state)
        assertEquals(ControlKind.SWITCH, displayed.approved)
        assertNull(ControlPolicy.command(state, previous, 1))
        assertEquals(ControlCommand(lamp.address, ControlKind.SWITCH, 1), ControlPolicy.command(state, displayed, 1))
        assertNull(ControlPolicy.command(state, displayed, 2))
        assertTrue(restored.approve(displayed, null))
        assertTrue(restored.persisted().permissions.isEmpty())
        assertNull(ControlPolicy.command(restored.state.value, displayed, 1))
    }

    @Test
    fun `old buttons cannot target a renamed mapping replacement gateway or running learner`() {
        val state = approved().state.value
        val displayed = item(state)
        for (next in listOf(
            state.copy(gateway = gateway.copy(id = "other")),
            state.copy(gateway = gateway.copy(serialNumberHex = "000C:12345679")),
            state.copy(gateway = gateway.copy(macAddress = "00:00:54:01:02:04")),
            state.copy(gateway = null), state.copy(active = true), state.copy(loading = true),
            state.copy(assignments = listOf(lamp.copy(name = "Flur"))),
            state.copy(assignments = listOf(lamp.copy(type = FunctionType.STOP))),
            state.copy(assignments = emptyList())
        )) assertNull(ControlPolicy.command(next, displayed, 0))
    }

    @Test
    fun `edits removal and clearing observations revoke persistent grants`() {
        val edited = approved()
        val old = item(edited.state.value)
        edited.save(lamp.copy(room = "Flur"))
        assertTrue(edited.persisted().permissions.isEmpty())
        assertFalse(edited.approve(old, ControlKind.SWITCH))

        val removed = approved()
        removed.remove(lamp.address)
        assertTrue(removed.persisted().permissions.isEmpty())
        removed.save(lamp)
        assertNull(item(removed.state.value).approved)

        val cleared = approved()
        cleared.clearObservations()
        val stored = cleared.persisted()
        assertTrue(stored.permissions.isEmpty())
        assertEquals(lamp, stored.assignments.single())
        assertTrue(item(session(stored).state.value).options.isEmpty())
    }

    @Test
    fun `incompatible or response only observations invalidate an existing button`() {
        val state = approved().state.value
        val displayed = item(state)
        for (invalid in listOf(
            binary.copy(writes = 0), binary.copy(mixedEncoding = true),
            binary.copy(maxInline = 12), binary.copy(address = "2/1/1"), temperature
        )) {
            val changed = state.copy(groups = listOf(invalid))
            assertTrue(item(changed).options.isEmpty())
            assertNull(item(changed).approved)
            assertNull(ControlPolicy.command(changed, displayed, 1))
        }
        assertNull(ControlPolicy.command(state.copy(groups = emptyList()), displayed, 0))
    }

    @Test
    fun `mapped feedback cannot grant or retain permission after a payload change`() {
        val session = approved()
        val displayed = item(session.state.value)
        session.observeMapped(event.copy(destinationAddress = "2/2/2"))
        assertEquals(1, session.state.value.groups.single().count)
        session.observeMapped(event)
        assertEquals(ControlKind.SWITCH, item(session.state.value).approved)
        session.observeMapped(event.copy(inlineValue = false))
        session.observeMapped(event)
        assertTrue(session.persisted().permissions.isEmpty())
        assertNull(ControlPolicy.command(session.state.value, displayed, 1))
    }

    @Test
    fun `evicting a learned address requires another approval if it returns`() {
        val history = (1 until LearningEngine.MAX_GROUPS).map {
            binary.copy(address = "2/${it / 256}/${it % 256}")
        } + binary
        val session = session(approved().persisted().copy(groups = history))
        session.begin(SessionMode.PASSIVE, deadline = 100_000, now = 0)
        session.connection("Online", true)
        session.accept(event.copy(destinationAddress = "3/0/1"), 1_000)
        assertFalse(session.state.value.groups.any { it.address == lamp.address })
        session.accept(event, 2_000)
        session.end("Gestoppt")
        assertTrue(session.state.value.permissions.isEmpty())
        assertNull(item(session.state.value).approved)
    }

    @Test
    fun `missing damaged or ambiguous observations never restore a grant after a new write`() {
        val saved = approved().persisted()
        for (history in listOf(emptyList(), listOf(binary.copy(writes = 0)),
            listOf(binary.copy(count = 0)), listOf(binary, binary), listOf(temperature))) {
            val restored = session(Inventory.decode(saved.copy(groups = history).encode()))
            assertTrue(restored.state.value.permissions.isEmpty())
            restored.observeMapped(event)
            assertNull(item(restored.state.value).approved)
        }
        val duplicate = saved.copy(assignments = listOf(lamp, lamp.copy(name = "Flur")))
        assertTrue(Inventory.decode(duplicate.encode()).permissions.isEmpty())
    }

    @Test
    fun `unknown command kinds and missing gateway keys do not grant permission`() {
        val persisted = approved().persisted()
        for (field in listOf("controlKind", "controlGateway")) {
            val root = JSONObject(persisted.encode())
            root.getJSONArray("assignments").getJSONObject(0)
                .put(field, if (field == "controlKind") "UNKNOWN" else "")
            assertEquals(base, Inventory.decode(root.toString()))
        }
    }

    @Test
    fun `temperature remains display only and absolute setpoint needs its own approval`() {
        val measured = session(Inventory(listOf(temperature), listOf(lamp.copy(type = FunctionType.TEMPERATURE))))
        val readOnly = item(measured.state.value)
        assertEquals(215, readOnly.current)
        assertTrue(readOnly.options.isEmpty())
        assertFalse(measured.approve(readOnly, ControlKind.SETPOINT))
        assertNull(ControlPolicy.command(measured.state.value, readOnly, 215))

        val target = lamp.copy(type = FunctionType.SETPOINT)
        val setpoint = session(Inventory(listOf(temperature), listOf(target)))
        assertTrue(setpoint.approve(item(setpoint.state.value), ControlKind.SETPOINT))
        val state = setpoint.state.value
        val button = item(state)
        assertEquals(ControlCommand(target.address, ControlKind.SETPOINT, 215), ControlPolicy.command(state, button, 215))
        for (invalid in listOf(159, 211, 285)) assertNull(ControlPolicy.command(state, button, invalid))
        assertNull(ControlPolicy.compatible(target, binary))
        assertNull(ControlPolicy.compatible(target, temperature.copy(payload = listOf(0x7F, 0xFF))))
    }

    @Test
    fun `relative and absolute dimming grants are not interchangeable`() {
        val dimmer = lamp.copy(type = FunctionType.DIMMING)
        val relative = binary.copy(payload = listOf(0), maxInline = 12)
        val absolute = binary.copy(payload = listOf(128), inlineValue = false, maxInline = 0)
        assertNull(ControlPolicy.compatible(dimmer, binary))
        assertEquals(ControlKind.LEVEL, ControlPolicy.compatible(dimmer, absolute))
        assertEquals(ControlKind.DIM_REL, ControlPolicy.compatible(dimmer, relative))
        val session = session(Inventory(listOf(relative), listOf(dimmer)))
        assertTrue(session.approve(item(session.state.value), ControlKind.DIM_REL))
        val state = session.state.value
        val displayed = item(state)
        assertEquals(ControlCommand(dimmer.address, ControlKind.DIM_REL, -1), ControlPolicy.command(state, displayed, -1))
        val different = state.copy(groups = listOf(absolute))
        assertEquals(50, item(different).current)
        assertNull(item(different).approved)
        assertNull(ControlPolicy.command(different, displayed, 1))
    }
}
