package de.cekay.mertenknx

import de.cekay.mertenknx.knx.KnxProtocolParser as Parser
import de.cekay.mertenknx.knx.MonitorTunnel
import de.cekay.mertenknx.knx.MonitorTunnel.Pulse
import de.cekay.mertenknx.knx.MonitorTunnel.Receive
import de.cekay.mertenknx.knx.ParsedTunnellingEnvelope
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress

class KnxBusTransportTest {
    private fun bytes(hex: String) = hex.split(' ').map { it.toInt(16).toByte() }.toByteArray()
    private val control = InetSocketAddress(InetAddress.getByAddress(bytes("0A 00 00 01")), 3671)
    private val connected = bytes("06 10 02 06 00 14 FA 00 08 01 0A 00 00 01 0E 58 04 04 11 01")
    private val write = bytes("06 10 04 20 00 15 04 FA 00 00 29 00 BC E0 11 01 0A 0A 01 00 81")
    private val response = bytes("06 10 05 30 00 13 29 00 BC E0 11 01 0A 0A 03 00 40 80 FF")
    private fun session() = MonitorTunnel(control, requireNotNull(Parser.parseConnectResponse(connected)), 0L)

    @Test fun inlineDataAndOctetsStayDistinct() {
        val inline = requireNotNull(Parser.parseTunnellingOrRoutingTelegram(write).second)
        assertTrue(inline.inlineValue)
        assertEquals(listOf(1), inline.payload)
        assertEquals("GroupWrite", inline.apciType)
        assertEquals("29 00 BC E0 11 01 0A 0A 01 00 81", inline.rawHex)

        val routing = requireNotNull(Parser.parseTunnellingOrRoutingTelegram(response).second)
        assertFalse(routing.inlineValue)
        assertEquals(listOf(128, 255), routing.payload)
        assertEquals("GroupResponse", routing.apciType)
        assertEquals("IP-Routing", routing.viaTransport)
        assertTrue(routing.decodedValue.contains("evtl."))

        val single = bytes("06 10 05 30 00 12 29 00 BC E0 11 01 0A 0A 02 00 80 01")
        val octet = requireNotNull(Parser.parseTunnellingOrRoutingTelegram(single).second)
        assertFalse(octet.inlineValue)
        assertEquals(inline.payload, octet.payload)
    }

    @Test fun groupReadHasNoValueAndAdditionalInfoIsSkipped() {
        val read = bytes("06 10 05 30 00 15 29 04 04 02 00 01 BC E0 11 01 0A 0A 01 00 00")
        val telegram = requireNotNull(Parser.parseTunnellingOrRoutingTelegram(read).second)
        assertEquals("GroupRead", telegram.apciType)
        assertEquals("1/2/10", telegram.destinationAddress)
        assertTrue(telegram.payload.isEmpty())
        assertFalse(telegram.inlineValue)
        read[9] = 3 // Additional-info block extends into the frame control fields.
        assertNull(Parser.parseTunnellingOrRoutingTelegram(read).second)
    }

    @Test fun rejectTruncatedExtraAndNonGroupFramesWithoutReadingStaleBytes() {
        val buffer = response.copyOf(512)
        for (size in -1 until response.size) {
            assertNull(Parser.parseTunnellingOrRoutingTelegram(buffer, size).second)
        }
        assertNull(Parser.parseTunnellingOrRoutingTelegram(buffer, response.size + 1).second)
        assertNotNull(Parser.parseTunnellingOrRoutingTelegram(buffer, response.size).second)
        for ((index, value) in listOf(
            1 to 0x20, 6 to 0x2E, 6 to 0x11, 7 to 0xFF, 9 to 0x60,
            14 to 1, 14 to 4, 15 to 0x40, 16 to 0xC0, 16 to 0
        )) {
            val invalid = response.copyOf().apply { this[index] = value.toByte() }
            assertNull(Parser.parseTunnellingOrRoutingTelegram(invalid).second)
        }
        assertNull(Parser.parseCemiTelegram(response, -1, response.size, "test"))
        assertNull(Parser.parseCemiTelegram(response, 6, Int.MAX_VALUE, "test"))
    }

    @Test fun acknowledgeIrrelevantCemiButNeverTreatItAsAnObservation() {
        val confirmation = write.copyOf().apply { this[10] = 0x2E }
        val frame = requireNotNull(Parser.parseTunnellingOrRoutingTelegram(confirmation).first)
        assertNull(frame.telegram)
        assertEquals(Receive.NEW, session().receive(frame))
        assertArrayEquals(bytes("06 10 04 21 00 0A 04 FA 00 00"), Parser.buildTunnellingAck(frame.channelId, frame.sequenceCounter))
        confirmation[6] = 5
        assertNull(Parser.parseTunnellingOrRoutingTelegram(confirmation).first)
    }

    @Test fun distinctControlAndDataPortsAndUntrustedEndpoint() {
        val parsed = requireNotNull(Parser.parseConnectResponse(connected))
        assertEquals(3672, session().dataEndpoint.port)
        assertEquals("1.1.1", parsed.assignedIndividualAddress)
        val routeBack = parsed.copy(dataEndpointIp = null, dataEndpointPort = null)
        assertEquals(control, MonitorTunnel(control, routeBack, 0).dataEndpoint)
        val differentIp = parsed.copy(dataEndpointIp = "10.0.0.2")
        assertTrue(runCatching { MonitorTunnel(control, differentIp, 0) }.exceptionOrNull() is IllegalArgumentException)
        assertNull(Parser.parseConnectResponse(connected, 8))
        assertNull(Parser.parseConnectResponse(bytes("06 10 02 06 00 08 FA 00")))
        val refused = requireNotNull(Parser.parseConnectResponse(bytes("06 10 02 06 00 08 00 24")))
        assertEquals(0x24, refused.statusCode)
    }

    @Test fun rejectWrongChannelAndReackDuplicatesAcrossCounterWrap() {
        val session = session()
        val frame = ParsedTunnellingEnvelope(250, 0, null)
        assertEquals(Receive.IGNORE, session.receive(frame.copy(channelId = 4)))
        assertEquals(Receive.IGNORE, session.receive(frame.copy(sequenceCounter = 7)))
        for (seq in 0..255) {
            val next = frame.copy(sequenceCounter = seq)
            assertEquals(Receive.NEW, session.receive(next))
            assertEquals(Receive.DUPLICATE, session.receive(next))
        }
        assertEquals(Receive.NEW, session.receive(frame))
    }

    @Test fun idleSessionNeedsExplicitHeartbeatResponseAndRetriesThreeTimes() {
        val session = session()
        assertEquals(Pulse.WAIT, session.heartbeat(59_999))
        assertEquals(Pulse.SEND, session.heartbeat(60_000))
        val ok = bytes("06 10 02 08 00 08 FA 00")
        assertNull(Parser.connectionStatus(ok, 8, 251))
        assertNull(Parser.connectionStatus(ok, 7, 250))
        session.onHeartbeat(requireNotNull(Parser.connectionStatus(ok, 8, 250)), 61_000)
        assertEquals(Pulse.WAIT, session.heartbeat(120_999))
        for (time in 121_000L..151_000L step 10_000L) {
            assertEquals(Pulse.SEND, session.heartbeat(time))
            assertEquals(Pulse.WAIT, session.heartbeat(time + 9_999))
        }
        assertEquals(Pulse.FAILED, session.heartbeat(161_000))
    }

    @Test fun negativeHeartbeatAndGatewayDisconnect() {
        val session = session()
        repeat(4) {
            assertEquals(Pulse.SEND, session.heartbeat(60_000))
            session.onHeartbeat(0x21, 60_000)
        }
        assertEquals(Pulse.FAILED, session.heartbeat(60_000))
        val close = bytes("06 10 02 09 00 10 FA 00 08 01 0A 00 00 01 0E 57")
        assertFalse(Parser.isDisconnectRequest(close, 16, 1))
        assertTrue(Parser.isDisconnectRequest(close, 16, 250))
        assertArrayEquals(bytes("06 10 02 0A 00 08 FA 00"), Parser.buildDisconnectResponse(250))
    }
}
