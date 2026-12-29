package de.cekay.mertenknx

import de.cekay.mertenknx.control.ControlCommand
import de.cekay.mertenknx.control.ControlKind
import de.cekay.mertenknx.knx.KnxControlLink
import de.cekay.mertenknx.knx.KnxControlResult as Result
import de.cekay.mertenknx.knx.KnxProtocolParser
import de.cekay.mertenknx.knx.LocalLanSnapshot
import de.cekay.mertenknx.knx.isLocalControlTarget
import de.cekay.mertenknx.knx.matchesControlGateway
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/** Fake peer only. No Android execution, sockets or bus telegrams. */
class KnxControlLinkTest {
    private val clock = AtomicLong(20_000)
    private val link = KnxControlLink(clock::get)
    private val move = ControlCommand("1/1/1", ControlKind.MOVE, 1)
    private val stop = ControlCommand("1/1/2", ControlKind.STOP, 0)
    private val sent = mutableListOf<ByteArray>()

    private fun connect(onSend: (ByteArray) -> Unit = {}) {
        assertTrue(link.attach(250, "1.1.1") {
            sent.add(it)
            onSend(it)
        })
    }

    private fun ack(seq: Int, status: Int = 0) = KnxProtocolParser.buildTunnellingAck(250, seq, status)

    private fun confirmation(packet: ByteArray, rejected: Boolean = false) =
        packet.copyOfRange(10, packet.size).apply {
            this[0] = 0x2E
            this[4] = 0x11
            this[5] = 1
            if (rejected) this[2] = 0xBD.toByte()
        }

    @Test fun noSendBeforeAttachAfterCloseOrForInvalidCommand() = runBlocking {
        assertEquals(Result.NOT_CONNECTED, link.send(move))
        connect()
        assertEquals(Result.REJECTED, link.send(move.copy(address = "0/0/0")))
        assertEquals(Result.REJECTED, link.send(move.copy(value = 2)))
        link.close()
        assertFalse(link.attach(4, "1.1.1") { fail() })
        assertEquals(Result.NOT_CONNECTED, link.send(move))
        assertTrue(sent.isEmpty())
    }

    @Test fun readsAreTargetedAndHaveNoValueOrWriteBits() = runBlocking {
        assertEquals(Result.NOT_CONNECTED, link.read("0/0/1"))
        connect { link.onAck(ack(sent.lastIndex)) } // No L_Data.con or GroupResponse required here.
        for (invalid in listOf("0/0/0", "32/0/1", "1/8/1", "1/0/256", "1/0/-1",
            "1/0/01", " 1/0/1", "1/0/1\n", "1.0.1", "1/0", "1/0/1/1", "")) {
            assertEquals(invalid, Result.REJECTED, link.read(invalid))
        }
        assertTrue(sent.isEmpty())
        assertEquals(Result.READ_ACKNOWLEDGED, link.read("0/0/1"))
        assertEquals(Result.READ_ACKNOWLEDGED, link.read("31/7/255"))
        assertEquals("06 10 04 20 00 15 04 FA 00 00 11 00 BC E0 00 00 00 01 01 00 00",
            KnxProtocolParser.toHexString(sent.first()))
        assertEquals("06 10 04 20 00 15 04 FA 01 00 11 00 BC E0 00 00 FF FF 01 00 00",
            KnxProtocolParser.toHexString(sent.last()))
        link.close()
        assertEquals(Result.NOT_CONNECTED, link.read("0/0/1"))
        assertEquals(2, sent.size)
    }

    @Test fun readsAndWritesShareSequenceButNeverConfirmEachOther() = runBlocking {
        connect { packet ->
            val seq = sent.lastIndex
            assertEquals(seq, packet[8].toInt() and 0xFF)
            link.onAck(ack(seq))
            if (seq == 1) {
                link.onConfirmation(confirmation(sent.first())) // Delayed read con for the same group.
                link.onConfirmation(confirmation(packet, rejected = true))
            }
        }
        assertEquals(Result.READ_ACKNOWLEDGED, link.read(move.address))
        assertEquals(Result.REJECTED, link.send(move))
        assertEquals(Result.READ_ACKNOWLEDGED, link.read(move.address))
        assertEquals(listOf(0, 0x81, 0), sent.map { it.last().toInt() and 0xFF })
        assertFalse(link.isClosed)
    }

    @Test fun missingReadAckInvalidatesChannelEvenWithPositiveConfirmation() = runBlocking {
        connect { packet ->
            link.onConfirmation(confirmation(packet))
            link.onAck(ack(1))
            clock.addAndGet(1_001)
            link.onAck(ack(0))
        }
        assertEquals(Result.UNKNOWN, link.read(move.address))
        assertTrue(link.isClosed)
        assertEquals(Result.NOT_CONNECTED, link.send(move))
        assertEquals(1, sent.size)
    }

    @Test fun pendingReadNeverQueuesWritesAndNegativeAckEndsChannel() = runBlocking {
        val started = CompletableDeferred<Unit>()
        connect { started.complete(Unit) }
        val first = async { link.read(move.address) }
        withTimeout(2_000) { started.await() }
        assertEquals(Result.BUSY, link.send(move))
        assertEquals(Result.BUSY, link.read(stop.address))
        link.onAck(ack(0, 0x21))
        assertEquals(Result.REJECTED, first.await())
        assertTrue(link.isClosed)
        assertEquals(1, sent.size)
    }

    @Test fun orderedAndReorderedConfirmationsAdvanceIndependentClientCounter() = runBlocking {
        connect { packet ->
            val seq = sent.lastIndex and 0xFF
            assertEquals(seq, packet[8].toInt() and 0xFF)
            if (seq % 2 == 0) link.onConfirmation(confirmation(packet))
            link.onAck(ack(seq))
            if (seq % 2 == 1) link.onConfirmation(confirmation(packet))
        }
        repeat(257) { assertEquals(Result.CONFIRMED, link.send(move)) }
        assertEquals(257, sent.size)
        assertEquals("06 10 04 20 00 15 04 FA 00 00 11 00 BC E0 00 00 09 01 01 00 81",
            KnxProtocolParser.toHexString(sent.first()))
    }

    @Test fun ackMustMatchServiceLengthChannelAndSequence() = runBlocking {
        connect {
            link.onConfirmation(confirmation(it))
            link.onAck(ack(0).apply { this[3] = 0x20 })
            link.onAck(ack(0), 9)
            link.onAck(ack(0).apply { this[6] = 5 })
            link.onAck(KnxProtocolParser.buildTunnellingAck(249, 0))
            link.onAck(ack(1))
            clock.addAndGet(1_001)
            link.onAck(ack(0)) // A late ACK cannot turn an unknown outcome into success.
        }
        assertEquals(Result.UNKNOWN, link.send(move))
        assertTrue(link.isClosed)
        assertEquals(1, sent.size)
    }

    @Test fun ackAloneIsNotSuccessAndStopRemainsAvailable() = runBlocking {
        connect { packet ->
            link.onAck(ack(sent.lastIndex))
            if (sent.size == 1) {
                link.onConfirmation(confirmation(packet).apply { this[5] = 2 })
                link.onConfirmation(confirmation(packet).apply { this[0] = 0x29 })
                link.onConfirmation(confirmation(packet).apply { this[10] = 0x80.toByte() })
                clock.addAndGet(1_001)
            } else {
                link.onConfirmation(confirmation(sent.first())) // Late confirmation of MOVE.
                link.onConfirmation(confirmation(packet, rejected = true))
            }
        }
        assertEquals(Result.UNKNOWN, link.send(move))
        assertFalse(link.isClosed)
        assertEquals(Result.REJECTED, link.send(stop))
        assertEquals(Result.NOT_CONNECTED, link.send(move))
        assertTrue(link.isClosed)
        assertEquals(2, sent.size)
    }

    @Test fun negativeTunnelAckInvalidatesChannelWithoutRetry() = runBlocking {
        connect { link.onAck(ack(0, 0x21)) }
        assertEquals(Result.REJECTED, link.send(move))
        assertEquals(Result.NOT_CONNECTED, link.send(stop))
        assertEquals(1, sent.size)
    }

    @Test fun socketFailureDoesNotReplay() = runBlocking {
        connect { throw IOException("offline") }
        assertEquals(Result.UNKNOWN, link.send(move))
        assertTrue(link.isClosed)
        assertEquals(1, sent.size)
    }

    @Test fun overlappingTapDoesNotWaitInAQueueAndCloseWakesTheSender() = runBlocking {
        val started = CompletableDeferred<Unit>()
        connect { started.complete(Unit) }
        val first = async { link.send(move) }
        withTimeout(2_000) { started.await() }
        assertEquals(Result.BUSY, link.send(stop))
        assertEquals(Result.BUSY, link.read(move.address))
        link.close()
        assertEquals(Result.UNKNOWN, first.await())
        assertEquals(1, sent.size)
    }

    @Test fun cancelAnOutstandingCommandPermanentlyDetachesLink() = runBlocking {
        val started = CompletableDeferred<Unit>()
        connect { started.complete(Unit) }
        val first = async { link.send(move) }
        withTimeout(2_000) { started.await() }
        first.cancelAndJoin()
        assertTrue(link.isClosed)
        assertEquals(Result.NOT_CONNECTED, link.send(stop))
        assertEquals(1, sent.size)
    }

    @Test fun staleDispatchCannotWrite() = runBlocking {
        val delayed = KnxControlLink { clock.getAndAdd(251) }
        assertTrue(delayed.attach(42, "1.1.1") { fail("Unexpected send") })
        assertEquals(Result.NOT_CONNECTED, delayed.send(move))
    }

    @Test fun controlRequiresLocalUnicast() {
        val lan = LocalLanSnapshot(true, "WLAN", "wlan0", "10.1.2.3", 24,
            "10.1.2.0/24", "10.1.2.255", "10.1.2.1")
        assertTrue(isLocalControlTarget(lan, "10.1.2.80"))
        for (ip in listOf("10.1.2.0", "10.1.2.255", "10.1.2.3", "10.1.1.80", "224.0.23.12", "host")) {
            assertFalse(isLocalControlTarget(lan, ip))
        }
        assertFalse(isLocalControlTarget(lan.copy(isConnectedToLan = false), "10.1.2.80"))
    }

    @Test fun liveIdentityMustMatchAllKnownHardwareIdentifiers() {
        val mac = "00:02:AA:04:05:06"
        val serial = "000C:12345678"
        assertTrue(matchesControlGateway(mac, serial, mac.lowercase(), serial))
        assertTrue(matchesControlGateway("unbekannt", serial, mac, serial))
        assertTrue(matchesControlGateway(mac, "0000:00000000", mac, serial))
        assertFalse(matchesControlGateway(mac, serial, mac, "000C:12345679"))
        assertFalse(matchesControlGateway(mac, serial, "00:02:AA:04:05:07", serial))
        assertFalse(matchesControlGateway("00:00:00:00:00:00", "0000:00000000", mac, serial))
    }
}
