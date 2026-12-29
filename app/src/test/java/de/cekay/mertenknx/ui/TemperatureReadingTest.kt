package de.cekay.mertenknx.ui

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class TemperatureReadingTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private fun at(instant: String) = Instant.parse(instant).toEpochMilli()

    @Test
    fun onlyOlderThanThirtyMinutesIsStale() {
        val received = at("2026-12-29T09:41:30Z")
        val exact = temperatureStamp(received, received + 1_800_000L, zone)
        assertEquals("(Stand 10:41)", exact.text)
        assertFalse(exact.stale)
        assertEquals(1L, exact.refreshInMs)
        assertTrue(temperatureStamp(received, received + 1_800_001L, zone).stale)
        assertFalse(temperatureStamp(received + 1_800_001L, received + 1_800_001L, zone).stale)
    }

    @Test
    fun localMidnightChangesTheDateEvenWhileFresh() {
        val received = at("2026-12-28T22:58:00Z")
        val midnight = at("2026-12-28T23:00:00Z")
        val before = temperatureStamp(received, midnight - 250L, zone)
        assertEquals("(Stand 23:58)", before.text)
        assertEquals(250L, before.refreshInMs)
        val after = temperatureStamp(received, midnight, zone)
        assertEquals("(Stand 28.12. 23:58)", after.text)
        assertFalse(after.stale)
        assertEquals("(Stand 28.12.2026 23:58)",
            temperatureStamp(received, at("2026-12-31T23:00:00Z"), zone).text)
    }

    @Test
    fun repeatedAutumnHourDoesNotHideAnOldValue() {
        val stamp = temperatureStamp(at("2026-10-25T00:15:00Z"), at("2026-10-25T01:15:00Z"), zone)
        assertEquals("(Stand 02:15)", stamp.text)
        assertTrue(stamp.stale)
    }
}
