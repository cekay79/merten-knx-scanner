package de.cekay.mertenknx.learning

import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.KnxBusTelegram
import de.cekay.mertenknx.knx.MertenMatchTier
import de.cekay.mertenknx.logging.BusLogCounts
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LearningSessionTest {
    private val gateway = DiscoveredKnxDevice(
        id = "first", ipAddress = "192.168.1.10", friendlyName = "Test",
        individualAddress = "1.1.10", topologyRole = "", knxMedium = "TP1",
        serialNumberHex = "", knxManufacturerCode = null, macAddress = "",
        multicastAddress = "224.0.23.12", projectInstallationId = 0, programmingModeActive = false,
        vendorName = "", detectedModelHint = "", matchTier = MertenMatchTier.STANDARD_KNX_GATEWAY
    )
    private val lamp = Assignment("1/1/1", "Küche", "Deckenlicht", FunctionType.LIGHT)
    private val event = KnxBusTelegram(
        id = "test", timestampLabel = "20:30:15.432", sourceAddress = "1.1.12",
        destinationAddress = lamp.address, isGroupAddress = true, apciType = "GroupWrite",
        decodedValue = "", rawHex = "RAW_NOT_FOR_STORAGE", viaTransport = "Test",
        payload = listOf(1), inlineValue = true
    )
    private val second = event.copy(destinationAddress = "1/1/2")

    private fun session(mode: SessionMode, inventory: Inventory = Inventory()) =
        LearningSession().apply {
            select(gateway)
            loaded(inventory)
            begin(mode, deadline = mode.durationSeconds * 1000L, now = 0L)
            connection("Verbunden", true)
        }

    private fun LearningSession.record(now: Long) = capture(lamp.room, lamp.name, lamp.type, now)

    private fun LearningSession.snapshot() = Inventory(state.value.groups, state.value.assignments)

    @Test
    fun `guided interval ends at the deadline even when the clock tick is delayed`() {
        val session = session(SessionMode.GUIDED)
        session.accept(second, 999)
        session.record(1_000)
        session.accept(event, 1_000)
        session.accept(event, 30_999)
        session.accept(second, 31_000)
        val state = session.state.value
        assertEquals(0, state.captureSeconds)
        assertEquals(lamp.address, state.candidates.single().stats.address)
        assertEquals(2, state.candidates.single().stats.count)
        assertEquals(2, state.groups.single().count)
        assertTrue(state.assignments.isEmpty())
        assertEquals(4, session.telegrams.value.size)
        assertEquals(4, session.busLogSnapshot().counts.telegrams)
    }

    @Test
    fun `passive recording spans guided windows without duplicate or stale candidates`() {
        val session = session(SessionMode.PASSIVE)
        session.accept(event, 100)
        session.record(1_000)
        session.accept(event, 2_000)
        session.record(3_000) // A second tap must not reset the running window.
        assertTrue(session.tick(30_999))
        assertEquals(1, session.state.value.captureSeconds)
        assertTrue(session.tick(31_000))
        assertEquals(1, session.state.value.candidates.single().stats.count)
        session.accept(second, 32_000)
        assertEquals(3, session.state.value.groups.sumOf { it.count })
        session.record(33_000)
        assertTrue(session.state.value.candidates.isEmpty())
        session.accept(second, 34_000)
        session.finishCapture()
        assertEquals(second.destinationAddress, session.state.value.candidates.single().stats.address)
        session.clearCapture()
        assertNull(session.state.value.draft)
        assertEquals(4, session.state.value.groups.sumOf { it.count })
    }

    @Test
    fun `disconnection ends capture and excludes events until connected again`() {
        val session = session(SessionMode.PASSIVE)
        session.record(1_000)
        session.accept(event, 2_000)
        session.connection("Offline", false)
        session.accept(event, 3_000)
        session.record(4_000)
        assertEquals(0, session.state.value.captureSeconds)
        assertNotNull(session.state.value.error)
        session.connection("Verbunden", true)
        session.accept(second, 5_000)
        assertEquals(2, session.telegrams.value.size)
        assertEquals(2, session.state.value.groups.size)
        assertEquals(lamp.address, session.state.value.candidates.single().stats.address)
        assertTrue(session.state.value.assignments.isEmpty())
    }

    @Test
    fun `time spent asleep counts and expiry excludes late arrivals`() {
        val session = session(SessionMode.GUIDED)
        assertEquals(600, session.state.value.remainingSeconds)
        session.record(570_000)
        session.accept(event, 599_999)
        session.accept(second, 600_000)
        assertFalse(session.tick(610_000))
        // The foreground service ends the monitor when tick returns false.
        session.end("Abgelaufen")
        assertFalse(session.state.value.active)
        assertEquals(0, session.state.value.remainingSeconds)
        assertEquals(0, session.state.value.captureSeconds)
        assertEquals(lamp.address, session.state.value.candidates.single().stats.address)
        assertEquals(1, session.telegrams.value.size)
        assertEquals(1, session.state.value.groups.size)
    }

    @Test
    fun `a capture cannot start with less than thirty seconds remaining`() {
        val session = session(SessionMode.GUIDED)
        session.record(570_001)
        assertNotNull(session.state.value.error)
        assertNull(session.state.value.draft)
        assertEquals(0, session.state.value.captureSeconds)
    }

    @Test
    fun `monitor stop freezes the capture and ignores late callbacks`() {
        val session = session(SessionMode.PASSIVE)
        assertEquals(86_400, session.state.value.remainingSeconds)
        session.record(1_000)
        session.accept(event, 2_000)
        session.end("Gestoppt")
        session.connection("Verspätet", true)
        session.accept(second, 3_000)
        assertFalse(session.tick(4_000))
        val state = session.state.value
        assertFalse(state.connected)
        assertEquals("Gestoppt", state.status)
        assertEquals(0, state.captureSeconds)
        assertEquals(1, state.candidates.size)
        assertEquals(1, state.groups.size)
        assertTrue(state.assignments.isEmpty())
    }

    @Test
    fun newSessionKeepsInventoryButClearsPreviousReview() {
        val session = session(SessionMode.GUIDED)
        session.record(1_000)
        session.accept(event, 1_500)
        session.end("Gestoppt")
        assertEquals(1, session.state.value.candidates.size)
        session.save(lamp)
        session.begin(SessionMode.PASSIVE, deadline = 86_402_000L, now = 2_000)
        val state = session.state.value
        assertTrue(state.candidates.isEmpty())
        assertNull(state.draft)
        assertEquals(0, state.captureSeconds)
        assertEquals(listOf(lamp), state.assignments)
        assertEquals(lamp.address, state.groups.single().address)
    }

    @Test
    fun `trace accepts marks and telegrams only while ready connected and before expiry`() {
        val session = LearningSession()
        session.select(gateway)
        session.begin(SessionMode.GUIDED, deadline = 600_000, now = 0)
        session.connection("Verbunden", true)
        session.mark(true, 100)
        session.accept(event, 200)
        session.loaded(Inventory())
        session.connection("Offline", false)
        session.mark(true, 300)
        session.accept(event, 400)
        assertEquals(BusLogCounts(), session.logCounts.value)

        session.connection("Verbunden", true)
        session.mark(false, 599_998)
        session.accept(second, 599_999)
        session.mark(true, 600_000)
        session.accept(event, 600_000)
        assertEquals(BusLogCounts(telegrams = 1, markers = 1), session.logCounts.value)
        val text = session.busLogSnapshot().text("test")
        assertTrue(text.contains("Marke Regler −"))
        assertFalse(text.contains(lamp.address))
        assertEquals(Inventory(), session.snapshot())
    }

    @Test
    fun `trace remains exportable after stop and clearing it preserves learned data`() {
        val session = session(SessionMode.PASSIVE)
        session.mark(true, 100)
        session.accept(event, 200)
        session.save(lamp)
        val learned = session.snapshot()
        session.end("Gestoppt")
        session.mark(false, 300)
        session.accept(second, 400)
        assertEquals(BusLogCounts(telegrams = 1, markers = 1), session.busLogSnapshot().counts)

        session.clearTelegrams()
        assertEquals(BusLogCounts(), session.logCounts.value)
        assertFalse(session.busLogSnapshot().text("test").contains(event.rawHex))
        assertTrue(session.telegrams.value.isEmpty())
        assertEquals(learned, session.snapshot())
    }

    @Test
    fun `active gateway is locked and a different gateway has no previous observations`() {
        val session = session(SessionMode.GUIDED)
        val other = gateway.copy(id = "second", ipAddress = "192.168.1.11")
        session.record(1_000)
        session.accept(event, 2_000)
        session.mark(true, 2_100)
        session.select(other)
        assertEquals(gateway, session.state.value.gateway)
        session.finishCapture()
        session.save(lamp)
        session.end("Gestoppt")
        session.select(gateway.copy(ipAddress = "192.168.1.20"))
        assertEquals(lamp, session.state.value.assignments.single())
        assertEquals(BusLogCounts(telegrams = 1, markers = 1), session.logCounts.value)
        session.select(other)
        val state = session.state.value
        assertTrue(state.loading)
        assertNull(state.draft)
        assertTrue(state.candidates.isEmpty())
        assertTrue(session.telegrams.value.isEmpty())
        assertEquals(BusLogCounts(), session.busLogSnapshot().counts)
        assertEquals(Inventory(), session.snapshot())
    }

    @Test
    fun `live monitor retains a bounded recent view without passive learning`() {
        val session = session(SessionMode.LIVE)
        session.accept(second, 0)
        repeat(130) { session.accept(event.copy(id = it.toString()), it.toLong()) }
        assertEquals(120, session.telegrams.value.size)
        assertEquals("129", session.telegrams.value.first().id)
        val trace = session.busLogSnapshot()
        assertEquals(131, trace.counts.telegrams)
        assertTrue(trace.text("test").contains(second.destinationAddress))
        assertEquals(Inventory(), session.snapshot())
        session.clearTelegrams()
        assertTrue(session.telegrams.value.isEmpty())
    }

    @Test
    fun `confirmed assignments survive round trips edits and clearing observations until removed`() {
        val first = session(SessionMode.PASSIVE)
        first.accept(event, 100)
        first.save(lamp.copy(address = "2/2/2"))
        assertTrue(first.state.value.assignments.isEmpty())
        first.save(lamp)
        val encoded = first.snapshot().encode()
        assertFalse(encoded.contains(event.rawHex))
        val stored = Inventory.decode(encoded)
        assertEquals(first.snapshot(), stored)
        assertEquals(lamp, stored.assignments.single())

        val reopened = session(SessionMode.LIVE, stored)
        reopened.end("Gestoppt")
        reopened.clearObservations()
        val renamed = lamp.copy(room = "Flur", name = "Licht oben")
        reopened.save(renamed)
        val updated = Inventory.decode(reopened.snapshot().encode())
        assertTrue(updated.groups.isEmpty())
        assertEquals(listOf(renamed), updated.assignments)
        reopened.remove(lamp.address)
        assertEquals(Inventory(), Inventory.decode(reopened.snapshot().encode()))
    }

    @Test
    fun `malformed observation does not erase the other summaries or assignments`() {
        val session = session(SessionMode.PASSIVE)
        session.accept(event, 10)
        session.save(lamp)
        val json = JSONObject(session.snapshot().encode())
        json.getJSONArray("groups").put(JSONObject().put("address", "bad"))
        assertEquals(session.snapshot(), Inventory.decode(json.toString()))
    }
}
