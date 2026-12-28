package de.cekay.mertenknx.logging

import de.cekay.mertenknx.knx.KnxProtocolParser
import org.junit.Assert.*
import org.junit.Test

class BusLogTest {
    private fun telegram(suffix: String) = run {
        val raw = "29 00 BC E0 11 01 0A 0A $suffix".split(' ').map { it.toInt(16).toByte() }.toByteArray()
        requireNotNull(KnxProtocolParser.parseCemiTelegram(raw, 0, raw.size, "Tunnel 192.168.1.23"))
    }

    @Test
    fun snapshotKeepsOriginalOrderTimesAndMarkersAfterClear() {
        var now = 1_700_000_000_123L
        val log = BusLog { now }
        log.mark(true)
        log.record(telegram("03 00 80 0C 33"))
        now -= 1_000
        log.mark(false)
        val snapshot = log.snapshot()
        log.record(telegram("01 00 00"))
        log.clear()
        assertEquals(BusLogCounts(), log.counts.value)
        assertEquals(BusLogCounts(1, 2, 0), snapshot.counts)
        val text = snapshot.text("1.5.0")
        val rows = text.lineSequence().filter { it.firstOrNull()?.isDigit() == true && '\t' in it }
            .map { it.split('\t') }.toList()
        assertEquals(listOf("1", "2", "3"), rows.map { it[0] })
        assertEquals(listOf("Marke Regler +", "GroupWrite", "Marke Regler −"), rows.map { it[2] })
        assertTrue(rows.all { it[1].contains(".123") && it.size == 9 })
        assertEquals("1.1.1", rows[1][3])
        assertEquals("1/2/10", rows[1][4])
        assertEquals("0C 33", rows[1][6])
        assertEquals("DPT 9? 21,50", rows[1][7])
        assertEquals("29 00 BC E0 11 01 0A 0A 03 00 80 0C 33", rows[1][8])
        assertEquals(text, text.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8))
    }

    @Test
    fun distinguishesReadInlineOneByteAndUnknownValuesWithoutAssigningUnits() {
        val log = BusLog()
        listOf("01 00 00", "01 00 81", "02 00 80 01", "02 00 40 FF", "03 00 80 7F FF",
            "04 00 80 AA BB CC").forEach { log.record(telegram(it)) }
        val text = log.snapshot().text("1")
        assertTrue(text.contains("GroupRead\t1.1.1\t1/2/10\t0 Byte\t-\t-\t"))
        assertTrue(text.contains("inline (6 Bit)\t01\t-\t"))
        assertTrue(text.contains("1 Byte\t01\tInt8? 1\t"))
        assertTrue(text.contains("GroupResponse\t1.1.1\t1/2/10\t1 Byte\tFF\tInt8? -1\t"))
        assertTrue(text.contains("7F FF\tDPT 9? Ungültiger Wert"))
        assertTrue(text.contains("3 Byte\tAA BB CC\t-\t"))
        assertFalse(text.contains("°C"))
    }

    @Test
    fun containsOnlyProtocolDataAndOwnTimeWithoutFreeTextOrNetworkMetadata() {
        val log = BusLog()
        val source = telegram("02 00 80 FE")
        val bytes = source.payload.toMutableList()
        log.record(source.copy(timestampLabel = "fremde Zeit", decodedValue = "Bad privat", payload = bytes))
        bytes.clear()
        val text = log.snapshot().text("1")
        assertTrue(text.contains("1 Byte\tFE\tInt8? -2"))
        for (excluded in listOf(source.id, "fremde Zeit", "Bad privat", "192.168.1.23", "Tunnel")) {
            assertFalse(text.contains(excluded))
        }
    }

    @Test
    fun boundsBothEventTypesAndReportsEvictedEntries() {
        val log = BusLog { 0L }
        val frame = telegram("01 00 81")
        log.mark(true)
        repeat(2000) { log.record(frame) }
        assertEquals(BusLogCounts(2000, 0, 1), log.counts.value)
        log.mark(false)
        assertEquals(BusLogCounts(1999, 1, 2), log.counts.value)
        val text = log.snapshot().text("1")
        assertFalse(text.contains("Marke Regler +"))
        assertTrue(text.contains("2 ältere Einträge verworfen"))
        assertTrue(text.contains("\n3\t"))
        assertTrue(text.substringAfter("\n2002\t").contains("Marke Regler −"))
        assertEquals(2000, text.lineSequence().count { it.firstOrNull()?.isDigit() == true && '\t' in it })
    }
}
