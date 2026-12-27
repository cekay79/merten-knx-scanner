package de.cekay.mertenknx

import de.cekay.mertenknx.knx.KnxDiscoverySession
import de.cekay.mertenknx.knx.KnxProtocolParser
import de.cekay.mertenknx.knx.KnxVendorClassifier
import de.cekay.mertenknx.knx.LocalLanSnapshot
import de.cekay.mertenknx.knx.ReceivedPacket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketException
import de.cekay.mertenknx.knx.collectKnxReplies
import kotlinx.coroutines.runBlocking

class KnxDiscoverySessionTest {
    private val lan = LocalLanSnapshot(true, "WLAN", "wlan0", "192.168.178.42", 24,
        "192.168.178.0/24", "192.168.178.255", "192.168.178.1")
    private val legacy = "192.168.1.20"

    @Test
    fun `request uses system setup endpoint only after joining the group`() {
        assertNull(KnxDiscoverySession.multicastReplyRequest(joined = false))
        val expected = byteArrayOf(6, 16, 2, 1, 0, 14, 8, 1, 224.toByte(), 0, 23, 12, 14, 87)
        assertArrayEquals(expected, KnxDiscoverySession.multicastReplyRequest(joined = true))
        val nat = KnxProtocolParser.buildSearchRequest(ByteArray(4), 0)
        assertFalse(expected.contentEquals(nat))
    }

    @Test
    fun `late multicast reply from another IP subnet is discoverable without a direct route`() {
        val session = KnxDiscoverySession(lan, null, startedNs = 0L)
        session.sent(groupRequest = true)
        val ms = 7_200L
        assertTrue(ms < KnxDiscoverySession.LISTEN_MS)
        val reply = requireNotNull(session.accept(ReceivedPacket(
            legacy, 3671, insideControlResponse(), viaGroupSocket = true, receivedNs = ms * 1_000_000L
        )))
        assertEquals(ms, reply.elapsedMs)
        assertEquals(legacy, reply.ip)
        assertEquals(3671, reply.port)
        assertTrue(KnxVendorClassifier.isInsideControl(reply.frame.friendlyName))
        assertFalse(session.isLocal(reply.ip))
        assertFalse(session.canContact(reply.ip))
        assertTrue(session.resultLabel(1, 1, 0).contains("außerhalb"))
        assertEquals(1, session.accepted)
        assertEquals(1, session.snapshot().groupReplies)
    }

    @Test
    fun `direct contact is restricted to local peers or the single private manual address`() {
        val session = KnxDiscoverySession(lan, legacy)
        assertTrue(session.canContact(legacy))
        assertTrue(session.canContact("192.168.178.21"))
        assertFalse(session.canContact("192.168.1.21"))
        assertFalse(session.canContact(lan.localIpv4))
        assertFalse(session.canContact(lan.broadcastIpv4))
        assertFalse(KnxDiscoverySession(lan, "203.0.113.1").canContact("203.0.113.1"))
    }

    @Test
    fun `loopback unrelated traffic bad replies and good replies have distinct counters`() {
        val session = KnxDiscoverySession(lan, null)
        val good = ReceivedPacket(legacy, 3671, insideControlResponse(), false)
        assertNull(session.accept(good.copy(ip = lan.localIpv4)))
        assertNull(session.accept(good.copy(payload = byteArrayOf(6, 16, 5, 48, 0, 6))))
        assertNull(session.accept(good.copy(payload = good.payload.copyOf(20))))
        assertEquals(legacy, session.accept(good)?.ip)
        val counters = session.snapshot()
        assertEquals(3, counters.rawPackets)
        assertEquals(1, counters.unrelated)
        assertEquals(1, counters.rejected)
        assertEquals(0, counters.groupReplies)
        assertEquals(1, session.accepted)
    }

    @Test
    fun `advertised endpoint port is independent of the UDP sender port`() {
        val session = KnxDiscoverySession(lan, null)
        val bytes = insideControlResponse()
        bytes[12] = 0x10
        bytes[13] = 0x01
        val reply = session.accept(ReceivedPacket(legacy, 3671, bytes, true))
        assertEquals(4097, requireNotNull(reply).port)
    }

    @Test
    fun `send errors are grouped without fabricating a KNX gateway`() {
        val session = KnxDiscoverySession(lan, null)
        repeat(3) { session.sendFailed("Multicast", SocketException("private diagnostic detail")) }
        assertEquals(3, session.snapshot().sendFailures)
        assertEquals(listOf("Multicast (SocketException) ×3"), session.snapshot().issues)
        assertEquals(0, session.sent)
        assertTrue(session.resultLabel(0, 0, 0).startsWith("Keine KNX-Anfrage"))
        session.sent(groupRequest = false)
        assertTrue(session.resultLabel(0, 0, 1).contains("Hinweise"))
        assertTrue(session.resultLabel(0, 0, 0).contains("eingeschränkt"))
    }

    @Test
    fun `real collection loop keeps listening across quiet periods and accepts late gateway reply`() = runBlocking {
        var clock = 0L
        var retries = 0
        val session = KnxDiscoverySession(lan, null, startedNs = 0L)
        val results = mutableListOf<String>()
        val ticks = mutableListOf<Float>()
        collectKnxReplies(
            nowMs = { clock },
            repeatSearch = { retries++ },
            receive = { wait ->
                clock += wait
                if (clock == 7_200L) ReceivedPacket(
                    legacy, 3671, insideControlResponse(), true, clock * 1_000_000L
                ) else null
            },
            onPacket = { results += requireNotNull(session.accept(it)).ip },
            onProgress = { _, fraction -> ticks += fraction }
        )
        assertEquals(1, retries)
        assertEquals(11_000L, clock)
        assertEquals(listOf(legacy), results)
        assertTrue(ticks.zipWithNext().all { (a, b) -> b >= a })
    }
}
