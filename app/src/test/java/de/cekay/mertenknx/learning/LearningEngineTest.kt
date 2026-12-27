package de.cekay.mertenknx.learning

import de.cekay.mertenknx.knx.KnxBusTelegram
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LearningEngineTest {
    private fun telegram(
        address: String = "1/1/1",
        bytes: List<Int> = listOf(1),
        inline: Boolean = true,
        operation: String = "GroupWrite"
    ) = KnxBusTelegram(
        id = "test", timestampLabel = "12:00:00.001", sourceAddress = "1.1.12",
        destinationAddress = address, isGroupAddress = true, apciType = operation,
        decodedValue = "", rawHex = "", viaTransport = "Test",
        payload = bytes, inlineValue = inline
    )

    private fun observe(vararg events: KnxBusTelegram) =
        events.fold(emptyList<GroupStats>(), LearningEngine::observe)

    @Test
    fun `ignores reads individual destinations broadcasts and invalid values`() {
        val existing = observe(telegram())
        for (invalid in listOf(
            telegram(operation = "GroupRead"), telegram(operation = "APCI 0x123"),
            telegram().copy(isGroupAddress = false), telegram("0/0/0"), telegram("32/0/0"),
            telegram("0/8/0"), telegram("0/0/256"), telegram("bad"),
            telegram(bytes = emptyList()), telegram(bytes = listOf(64)),
            telegram(bytes = listOf(1, 2)), telegram(bytes = listOf(-1), inline = false)
        )) assertSame(existing, LearningEngine.observe(existing, invalid))
    }

    @Test
    fun `groups writes and responses by destination preserving latest source`() {
        val events = observe(
            telegram(), telegram("1/1/2"), telegram(),
            telegram(bytes = listOf(0), operation = "GroupResponse").copy(sourceAddress = "1.1.18")
        )
        assertEquals(2, events.size)
        val recent = events.first()
        assertEquals("1/1/1", recent.address)
        assertEquals(3, recent.count)
        assertEquals(2, recent.writes)
        assertEquals(1, recent.changes)
        assertEquals("1.1.18", recent.lastSource)
        assertEquals(listOf(0), recent.payload)
        assertEquals(listOf(FunctionType.LIGHT, FunctionType.SHUTTER, FunctionType.STOP), recent.suggestions)
    }

    @Test
    fun `distinguishes a one byte percentage candidate from binary and relative controls`() {
        val absolute = observe(telegram(inline = false)).single()
        assertEquals(listOf(FunctionType.DIMMING, FunctionType.POSITION), absolute.suggestions)
        assertTrue(absolute.valueLabel.endsWith("%?"))
        val relative = observe(telegram(bytes = listOf(9)), telegram(bytes = listOf(0))).single()
        assertTrue(FunctionType.DIMMING in relative.suggestions)
        assertFalse(FunctionType.LIGHT in relative.suggestions)
        val mixed = observe(telegram(), telegram(inline = false)).single()
        assertEquals(listOf(FunctionType.OTHER), mixed.suggestions)
        assertTrue(LearningEngine.rank(listOf(mixed), FunctionType.LIGHT).isEmpty())
    }

    @Test
    fun `temperature remains ambiguous and invalid values retain raw representation`() {
        val plausible = observe(telegram(bytes = listOf(0x0C, 0x33), inline = false)).single()
        assertEquals("21,50 °C?", plausible.valueLabel)
        assertEquals(listOf(FunctionType.TEMPERATURE, FunctionType.SETPOINT), plausible.suggestions)
        val invalid = observe(telegram(bytes = listOf(0x7F, 0xFF), inline = false)).single()
        assertEquals("7F FF", invalid.valueLabel)
        assertEquals(listOf(FunctionType.OTHER), invalid.suggestions)
    }

    @Test
    fun `guided ranking favors changing writes over constant traffic and responses`() {
        var window = observe(telegram(), telegram(bytes = listOf(0)), telegram("1/1/2"))
        repeat(30) {
            window = LearningEngine.observe(window, telegram("1/1/3"))
            window = LearningEngine.observe(window, telegram("1/1/4", listOf(it % 2), operation = "GroupResponse"))
            window = LearningEngine.observe(window, telegram("1/1/5", listOf(it), inline = false))
        }
        val candidates = LearningEngine.rank(window, FunctionType.LIGHT)
        assertEquals(listOf("1/1/1", "1/1/3", "1/1/2", "1/1/4"), candidates.map { it.stats.address })
        assertEquals("1/1/5", LearningEngine.rank(window, FunctionType.POSITION).single().stats.address)
        assertEquals(5, LearningEngine.rank(window, FunctionType.OTHER).size)
        assertTrue(LearningEngine.rank(emptyList(), FunctionType.LIGHT).isEmpty())
    }

    @Test
    fun `retains most recently active groups and limits guided result size`() {
        var stats = emptyList<GroupStats>()
        for (i in 0..LearningEngine.MAX_GROUPS) {
            stats = LearningEngine.observe(stats, telegram("1/${i / 256}/${i % 256}"))
        }
        assertEquals(LearningEngine.MAX_GROUPS, stats.size)
        assertFalse(stats.any { it.address == "1/0/0" })
        assertEquals(LearningEngine.MAX_CANDIDATES, LearningEngine.rank(stats, FunctionType.LIGHT).size)
    }

    @Test
    fun `restoring a summary preserves observed range and ignores damaged entries`() {
        val sample = observe(telegram(bytes = listOf(8)), telegram()).single()
        val restored = GroupStats.fromJson(JSONObject(sample.toJson().toString()))
        assertEquals(sample, restored)
        assertNull(GroupStats.fromJson(sample.toJson().put("changes", sample.count)))
        assertNull(GroupStats.fromJson(sample.toJson().put("address", "0/0/0")))
        assertNull(GroupStats.fromJson(JSONObject()))
    }
}
