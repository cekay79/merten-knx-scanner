package de.cekay.mertenknx.learning

import de.cekay.mertenknx.knx.KnxBusTelegram
import org.junit.Assert.*
import org.junit.Test

class ThermostatDetectorTest {
    private val source = "2.3.44"
    private val target = "6/4/98"
    private val offset = "2/7/35"
    private val heat = "13/2/5"
    private val detector = ThermostatDetector()

    private fun write(address: String, vararg bytes: Int) = KnxBusTelegram(
        "fixture", "12:00", source, address, true, "GroupWrite", "", "", "test", bytes.toList()
    )

    // Independent wire fixtures. The base is 23 °C, the first point is 21.5 °C.
    private val shifts = listOf(0x876A, 0x879C, 0x87CE, 0x0000, 0x0032)
    private val targets = listOf(0x0C33, 0x0C4C, 0x0C65, 0x0C7E, 0x0C97)
    private fun word(address: String, value: Int) = write(address, value ushr 8, value and 255)
    private fun step(i: Int, at: Long, includeHeat: Boolean = true) {
        detector.accept(word(offset, shifts[i]), at)
        if (includeHeat) detector.accept(write(heat, 42 + 32 * i), at + 16)
        detector.accept(word(target, targets[i]), at + 40)
    }

    private fun recognize() {
        for (i in 0..2) step(i, i * 500L)
        assertEquals(1, detector.candidates.size)
    }

    @Test
    fun sixBurstsIncreasingAndDecreasingRegardlessOfGroupNumber() {
        listOf(0, 1, 2, 3, 2, 1).forEachIndexed { index, point -> step(point, 500L * index) }
        assertEquals(listOf(ThermostatCandidate(source, target, offset, heat, 230, 6)), detector.candidates)
        detector.reset()
        assertTrue(detector.candidates.isEmpty())
    }

    @Test
    fun acceptsPositiveOffsetsReversedOrderAndLateHeat() {
        for (i in 2..4) {
            val t = 500L * i
            detector.accept(word(target, targets[i]), t)
            detector.accept(word(offset, shifts[i]), t + 60)
            detector.accept(write(heat, i * 33), t + 90)
        }
        assertEquals(ThermostatCandidate(source, target, offset, heat, 230, 3), detector.candidates.single())
    }

    @Test
    fun ignoresUnrelatedTrafficAndDoesNotInventMissingHeat() {
        for (i in 0..2) {
            detector.accept(word(target, targets[i]), i * 500L)
            detector.accept(write(heat, i * 7).copy(sourceAddress = "2.3.45"), 500L * i + 10)
            detector.accept(word(offset, shifts[i]), 500L * i + 25)
        }
        assertEquals(ThermostatCandidate(source, target, offset, null, 230, 3), detector.candidates.single())
    }

    @Test
    fun twoValuesRepeatedAndDuplicateFramesNeverQualify() {
        repeat(8) {
            step(it % 2, it * 500L)
            detector.accept(word(target, targets[it % 2]), it * 500L + 60)
        }
        assertTrue(detector.candidates.isEmpty())
    }

    @Test
    fun mismatchedSourcesNonWritesBadAddressesAndMalformedPayloadsNeverCount() {
        val invalid = listOf<(KnxBusTelegram) -> KnxBusTelegram>(
            { it.copy(sourceAddress = "3.2.19") },
            { it.copy(apciType = "GroupResponse") },
            { it.copy(apciType = "GroupRead", payload = emptyList()) },
            { it.copy(destinationAddress = "0/0/0") },
            { it.copy(isGroupAddress = false) },
            { it.copy(inlineValue = true) },
            { it.copy(payload = listOf(256, -1)) },
            { it.copy(payload = listOf(0x7F, 0xFF)) }
        )
        for (change in invalid) {
            detector.reset()
            for (i in 0..2) {
                detector.accept(change(word(offset, shifts[i])), 500L * i)
                detector.accept(word(target, targets[i]), 500L * i + 10)
            }
            assertTrue(detector.candidates.isEmpty())
        }
    }

    @Test
    fun delayedUnrelatedSamplesAndSeparatedSessionsDoNotAccumulate() {
        for (i in 0..2) {
            detector.accept(word(offset, shifts[i]), 1_000L * i)
            detector.accept(word(target, targets[i]), 1_000L * i + 300)
        }
        assertTrue(detector.candidates.isEmpty())
        detector.reset()
        for (i in 0..2) step(i, 100_000L * i)
        assertTrue(detector.candidates.isEmpty())
        detector.reset()
        step(0, 0)
        step(1, 1000)
        detector.reset()
        step(2, 2000)
        assertTrue(detector.candidates.isEmpty())
    }

    @Test
    fun contradictoryBaseBlocksTheSourceUntilReset() {
        recognize()
        detector.accept(word(offset, shifts[2]), 2000)
        detector.accept(word(target, targets[3]), 2050)
        for (i in 0..2) step(i, 3000L + i * 500L)
        assertTrue(detector.candidates.isEmpty())
        detector.reset()
        recognize()
    }

    @Test
    fun invalidMixedOrSharedAddressesRevokeTheCandidateForThisSession() {
        for (bad in listOf(
            write(offset, 10), word(offset, 0x7FFF), word(offset, 0x015E), // +3.5 K
            word(target, 0x0C34), // not aligned to a half degree
            word(target, targets[2]).copy(sourceAddress = "2.3.55")
        )) {
            detector.reset()
            recognize()
            detector.accept(bad, 2000)
            for (i in 0..2) step(i, 3000L + i * 500L)
            assertTrue(detector.candidates.isEmpty())
        }
    }

    @Test
    fun competingPlausibleTargetBlocksSuggestionEvenIfItArrivesLast() {
        recognize()
        detector.accept(word("8/1/10", targets[2]), 1110)
        assertTrue(detector.candidates.isEmpty())
    }

    @Test
    fun heatMustBeUnambiguousConsistentAndFollowDemand() {
        for (values in listOf(listOf(101, 101, 101), listOf(127, 99, 32), listOf(22, 33, 0))) {
            detector.reset()
            for (i in 0..2) {
                detector.accept(write(heat, values[i]), 500L * i)
                step(i, 500L * i + 10, includeHeat = false)
            }
            assertNull(detector.candidates.single().heat)
        }
        detector.reset()
        recognize()
        detector.accept(write("12/2/2", 150), 1050)
        assertNull(detector.candidates.single().heat)
        detector.reset()
        for (i in 0..2) step(i, 500L * i, includeHeat = i != 1)
        assertNull(detector.candidates.single().heat)
    }

    @Test
    fun independentRegulatorsRemainSeparateAndSnapshotsStayImmutable() {
        recognize()
        val snapshot = detector.candidates
        for (i in 0..2) {
            detector.accept(word("9/1/4", shifts[i]).copy(sourceAddress = "2.3.51"), 500L * i + 2000)
            detector.accept(word("9/1/7", targets[i]).copy(sourceAddress = "2.3.51"), 500L * i + 2010)
        }
        assertEquals(1, snapshot.size)
        assertEquals(listOf(source, "2.3.51"), detector.candidates.map { it.source })
        assertNull(detector.candidates.last().heat)
    }
}
