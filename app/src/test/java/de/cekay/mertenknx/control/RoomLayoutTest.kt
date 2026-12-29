package de.cekay.mertenknx.control

import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.KnxBusTelegram
import de.cekay.mertenknx.knx.MertenMatchTier
import de.cekay.mertenknx.learning.Assignment
import de.cekay.mertenknx.learning.FunctionType
import de.cekay.mertenknx.learning.GroupStats
import de.cekay.mertenknx.learning.Inventory
import de.cekay.mertenknx.learning.LearningSession
import de.cekay.mertenknx.learning.SessionMode
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomLayoutTest {
    private val gateway = DiscoveredKnxDevice(
        id = "kitchen", ipAddress = "192.168.1.10", friendlyName = "Test",
        individualAddress = "1.1.10", topologyRole = "", knxMedium = "TP1",
        serialNumberHex = "000C:12345678", knxManufacturerCode = 12,
        macAddress = "00:00:54:01:02:03", multicastAddress = "224.0.23.12",
        projectInstallationId = 0, programmingModeActive = false, serviceFamilies = emptyList(),
        vendorName = "Merten", detectedModelHint = "", matchTier = MertenMatchTier.MERTEN_DIRECT
    )
    private val key = gateway.controlKey()
    private val light = Assignment("1/1/1", "Küche", "Decke", FunctionType.LIGHT)
    private val second = light.copy(address = "1/1/2", name = "Tisch")
    private val actual = light.copy(address = "1/1/3", name = "Ist", type = FunctionType.TEMPERATURE)
    private val target = light.copy(address = "1/1/4", name = "Soll", type = FunctionType.SETPOINT)
    private val inventory = Inventory(
        groups = listOf(GroupStats(light.address, 1, 1, 0, "1.1.12", "12:00", listOf(1), true)),
        assignments = listOf(light, second, actual, target)
    )
    private val kitchen = HomeRoom.KITCHEN
    private val slot = RoomSlot.LIGHT
    private val binding = RoomBinding(kitchen, slot, light.address)
    private val feedback = RoomBinding(kitchen, RoomSlot.FEEDBACK, second.address)
    private val status = inventory.groups.single().copy(address = second.address, payload = listOf(0))
    private val paired = inventory.copy(groups = inventory.groups + status, bindings = listOf(binding, feedback))
    private val report = KnxBusTelegram("1", "12:02", "1.1.12", second.address, true,
        "GroupResponse", "", "", "Test", payload = listOf(1), inlineValue = true)

    private fun session(saved: Inventory = inventory) = LearningSession().apply {
        select(gateway)
        loaded(saved)
    }

    private fun LearningSession.item(assignment: Assignment) =
        ControlPolicy.items(state.value).single { it.assignment == assignment }

    private fun LearningSession.restart() = state.value.let {
        session(Inventory.decode(Inventory(it.groups, it.assignments, it.permissions, it.bindings).encode()))
    }

    @Test
    fun `locked and read only items can be linked without write grants`() = with(session()) {
        assertEquals(listOf("Küche", "Wohnzimmer", "Gäste-WC", "Bad", "Schlafzimmer",
            "Arbeitszimmer", "Flur 1", "Flur 2"), HomeRoom.entries.map { it.label })
        assertEquals(listOf(HomeRoom.HALL_1, HomeRoom.HALL_2), HomeRoom.entries.filterNot { it.climate })
        assertTrue(bind(kitchen, slot, item(light), key))
        assertTrue(bind(kitchen, RoomSlot.ACTUAL, item(actual), key))
        assertTrue(bind(kitchen, RoomSlot.TARGET, item(target), key))
        assertTrue(bind(HomeRoom.HALL_1, slot, item(second), key))
        assertEquals(4, state.value.bindings.size)
        val saved = restart()
        assertEquals(state.value.bindings, saved.state.value.bindings)
        assertTrue(saved.state.value.permissions.isEmpty())
        assertNull(ControlPolicy.command(saved.state.value, saved.item(light), 1))
    }

    @Test
    fun `replacing or unlinking a slot does not transfer or revoke approval`() = with(session()) {
        assertTrue(approve(item(light), ControlKind.SWITCH))
        val grants = state.value.permissions
        assertTrue(bind(kitchen, slot, item(light), key))
        assertFalse(bind(HomeRoom.LIVING, slot, item(light), key))
        assertFalse(bind(kitchen, slot, item(actual), key))
        assertFalse(bind(HomeRoom.HALL_1, RoomSlot.ACTUAL, item(actual), key))
        assertFalse(bind(HomeRoom.HALL_2, RoomSlot.TARGET, item(target), key))
        assertFalse(bind(kitchen, RoomSlot.TARGET, item(actual), key))
        assertFalse(bind(kitchen, RoomSlot.ACTUAL, item(target), key))
        assertEquals(listOf(binding), state.value.bindings)
        assertTrue(bind(kitchen, slot, item(second), key))
        assertEquals(listOf(binding.copy(address = second.address)), restart().state.value.bindings)
        assertEquals(grants, state.value.permissions)
        assertTrue(bind(kitchen, slot, null, key))
        assertTrue(restart().state.value.bindings.isEmpty())
        assertEquals(grants, restart().state.value.permissions)
    }

    @Test
    fun `stale gateway assignment and active or loading sessions cannot change the layout`() {
        val current = session()
        val displayed = current.item(light)
        val other = gateway.copy(id = "other")
        val duplicate = session(inventory.copy(assignments = listOf(light, light.copy(name = "Alt"))))
        assertFalse(duplicate.bind(kitchen, slot, displayed, key))
        with(current) {
            assertFalse(bind(kitchen, slot, displayed.copy(gatewayKey = other.controlKey()), key))
            assertFalse(bind(kitchen, slot, displayed.copy(assignment = light.copy(name = "Alt")), key))
            assertTrue(bind(kitchen, slot, displayed, key))
            assertFalse(bind(kitchen, slot, null, other.controlKey()))
            begin(SessionMode.PASSIVE, 60_000L, 0L)
            assertFalse(bind(kitchen, slot, null, key))
            assertFalse(bind(kitchen, slot, item(second), key))
            end("Ende")
            assertEquals(listOf(binding), state.value.bindings)
            select(other)
            assertTrue(state.value.bindings.isEmpty())
            assertFalse(bind(kitchen, slot, null, other.controlKey()))
            loaded(inventory)
            assertFalse(bind(kitchen, slot, displayed, other.controlKey()))
            assertFalse(bind(kitchen, slot, displayed, key))
        }
    }

    @Test
    fun `observation reset keeps the layout and edits or removal invalidate only affected links`() {
        val saved = with(session()) {
            assertTrue(approve(item(light), ControlKind.SWITCH))
            assertTrue(bind(kitchen, slot, item(light), key))
            assertTrue(bind(kitchen, RoomSlot.ACTUAL, item(actual), key))
            clearObservations()
            restart()
        }
        with(saved) {
            assertTrue(state.value.permissions.isEmpty())
            assertTrue(state.value.groups.isEmpty())
            save(light.copy(name = "  Decke  "))
            assertEquals(2, state.value.bindings.size)
            save(actual.copy(name = "Neuer Sensor"))
            assertEquals(listOf(binding), restart().state.value.bindings)
            remove(light.address)
            assertTrue(restart().state.value.bindings.isEmpty())
        }
    }

    @Test
    fun `legacy missing unknown mismatched or ambiguous layout entries stay unlinked`() {
        val root = JSONObject(inventory.encode())
        root.remove("bindings")
        assertEquals(inventory, Inventory.decode(root.toString()))
        root.put("bindings", JSONArray().put("bad").put(JSONObject().put("room", "UNKNOWN")))
        assertEquals(inventory, Inventory.decode(root.toString()))
        for (invalid in listOf(
            listOf(binding, binding.copy(address = second.address)),
            listOf(binding, binding.copy(room = HomeRoom.BATH)),
            listOf(binding.copy(address = "1/1/5")),
            listOf(binding.copy(address = actual.address)),
            listOf(RoomBinding(HomeRoom.HALL_2, RoomSlot.ACTUAL, actual.address))
        )) assertEquals(inventory, Inventory.decode(inventory.copy(bindings = invalid).encode()))
        val badAddress = inventory.copy(assignments = listOf(light.copy(address = "0/0/0")),
            bindings = listOf(binding.copy(address = "0/0/0")))
        assertTrue(Inventory.decode(badAddress.encode()).bindings.isEmpty())
    }

    @Test
    fun `dashboard resolves only matching items and distinguishes uncertain delivery from observation`() {
        val item = session().item(light)
        val state = ControlState(gateway = gateway, bindings = listOf(binding), items = listOf(item))
        assertEquals(item, state.linked(kitchen, slot))
        assertNull(state.copy(gateway = gateway.copy(serialNumberHex = "other")).linked(kitchen, slot))
        assertNull(state.copy(bindings = listOf(binding, binding)).linked(kitchen, slot))
        assertEquals(1, state.displayed(item))
        assertEquals(0, state.copy(lastCommands = mapOf(light.address to 0)).displayed(item))
        assertNull(state.copy(lastCommands = mapOf(light.address to null)).displayed(item))
    }

    @Test
    fun `hall feedback needs a separate binary address and accepts response only history`() {
        val hall = HomeRoom.HALL_1
        val role = RoomSlot.FEEDBACK
        with(session()) {
            assertTrue(bind(hall, slot, item(light), key))
            assertFalse(bind(hall, role, item(light), key))
            assertFalse(bind(hall, role, item(second).copy(binary = true), key))
            observeMapped(report)
            assertTrue(item(second).binary)
            assertEquals("Ein", item(second).value)
            assertFalse(bind(kitchen, role, item(second), key))
            assertTrue(bind(hall, role, item(second), key))
            assertFalse(bind(kitchen, slot, item(second), key))
            val saved = restart().state.value
            assertEquals(state.value.bindings, saved.bindings)
            val dashboard = ControlState(gateway = gateway, bindings = saved.bindings, items = ControlPolicy.items(saved))
            assertEquals(1, dashboard.linked(hall, role)?.current)
            assertTrue(saved.permissions.isEmpty())
        }
    }

    @Test
    fun `already approved address must be revoked before binding and feedback never authorizes commands`() {
        with(session(paired.copy(bindings = listOf(binding)))) {
            assertTrue(approve(item(light), ControlKind.SWITCH))
            assertTrue(approve(item(second), ControlKind.SWITCH))
            val stale = item(second)
            assertFalse(bind(kitchen, RoomSlot.FEEDBACK, stale, key))
            assertTrue(approve(stale, null))
            assertTrue(bind(kitchen, RoomSlot.FEEDBACK, item(second), key))
            assertEquals("Aus", item(second).value)
            assertTrue(item(second).options.isEmpty())
            assertFalse(approve(stale, ControlKind.SWITCH))
            assertNull(ControlPolicy.command(state.value, stale, 1))
            val contaminated = state.value.copy(permissions = state.value.permissions +
                (second.address to Permission(key, ControlKind.SWITCH)))
            assertNull(ControlPolicy.command(contaminated, stale, 1))
            val restored = Inventory.decode(paired.copy(permissions = contaminated.permissions).encode())
            assertEquals(setOf(light.address), restored.permissions.keys)
            assertEquals(light.address, ControlPolicy.command(state.value, item(light), 0)?.address)
        }
    }

    @Test
    fun `light replacement removal and relabeling detach only that lights feedback`() {
        val third = light.copy(address = "1/1/5")
        val original = paired.copy(assignments = paired.assignments + third)
        with(session(original)) {
            assertTrue(bind(kitchen, slot, item(third), key))
            assertEquals(listOf(binding.copy(address = third.address)), restart().state.value.bindings)
        }
        with(session(paired)) {
            assertTrue(bind(kitchen, slot, null, key))
            assertTrue(state.value.bindings.isEmpty())
        }
        with(session(paired)) {
            save(light.copy(name = "Neu"))
            assertTrue(state.value.bindings.isEmpty())
        }
        with(session(paired)) {
            remove(second.address)
            assertEquals(listOf(binding), state.value.bindings)
        }
        with(session(paired)) {
            remove(light.address)
            assertTrue(state.value.bindings.isEmpty())
        }
        val orphan = paired.copy(bindings = listOf(feedback),
            permissions = mapOf(second.address to Permission(key, ControlKind.SWITCH)))
        val restored = Inventory.decode(orphan.encode())
        assertTrue(restored.permissions.isEmpty())
        assertTrue(restored.bindings.isEmpty())
    }

    @Test
    fun `unreadable light observations are unknown and never selectable as feedback`() {
        for (invalid in listOf(status.copy(inlineValue = false), status.copy(maxInline = 3),
            status.copy(mixedEncoding = true))) {
            with(session(inventory.copy(groups = inventory.groups + invalid, bindings = listOf(binding)))) {
                assertFalse(item(second).binary)
                assertNull(item(second).value)
                assertNull(item(second).current)
                assertNull(item(second).seen)
                assertFalse(bind(kitchen, RoomSlot.FEEDBACK, item(second), key))
            }
        }
    }

    @Test
    fun `clearing observations keeps feedback protected and live reports refresh its value`() {
        for (mode in listOf(SessionMode.LIVE, SessionMode.GUIDED)) {
            val restored = session(paired).apply { clearObservations() }.restart()
            with(restored) {
                assertEquals(paired.bindings, state.value.bindings)
                assertNull(item(second).current)
                begin(mode, 60_000L, 0L)
                connection("Online", true)
                accept(report.copy(apciType = "GroupWrite"), 100L)
                assertEquals(1, item(second).current)
                accept(report.copy(payload = listOf(0)), 200L)
                assertEquals(0, item(second).current)
                end("Ende")
                assertTrue(item(second).options.isEmpty())
                assertFalse(approve(item(second), ControlKind.SWITCH))
            }
        }
    }
}
