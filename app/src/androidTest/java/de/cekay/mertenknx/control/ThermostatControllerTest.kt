package de.cekay.mertenknx.control

import android.app.Application
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.cekay.mertenknx.knx.*
import de.cekay.mertenknx.learning.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real controller, tunnel framing and bus decoding with a synthetic peer, no socket. */
@RunWith(AndroidJUnit4::class)
class ThermostatControllerTest {
    private val source = "1.2.25"
    private val target = "2/4/42"
    private val offset = "2/4/43"
    private val room = HomeRoom.BATH

    private fun report(tail: String): BusMonitorEvent {
        val raw = "29 00 BC E0 12 19 14 $tail".split(" ").map { it.toInt(16).toByte() }.toByteArray()
        val frame = requireNotNull(KnxProtocolParser.parseCemiTelegram(raw, 0, raw.size, "offline"))
        return BusMonitorEvent.TelegramReceived(frame)
    }

    private fun inventory() = Inventory(
        groups = listOf(
            GroupStats(target, 3, 3, 2, source, "12:00", listOf(0x0C, 0x1A), false),
            GroupStats(offset, 3, 3, 2, source, "12:00", listOf(0x87, 0x9C), false)
        ),
        assignments = listOf(
            Assignment(target, room.label, "Solltemperatur", FunctionType.SETPOINT),
            Assignment(offset, room.label, "Verschiebung", FunctionType.OFFSET,
                ThermostatProfile(source, target, 220))
        ),
        bindings = listOf(RoomBinding(room, RoomSlot.TARGET, target), RoomBinding(room, RoomSlot.OFFSET, offset))
    )

    @Test
    fun sendsOnlyApprovedOffsetAndDistinguishesRealFeedbackFromTransportConfirmation() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val gateway = DiscoveredKnxDevice(
            id = "offset-test-${SystemClock.elapsedRealtime()}", ipAddress = "192.168.10.2",
            friendlyName = "Fixture", individualAddress = "1.1.0", topologyRole = "", knxMedium = "",
            serialNumberHex = "0001:02030405", knxManufacturerCode = null, macAddress = "01:02:03:04:05:06",
            multicastAddress = "", projectInstallationId = 0, programmingModeActive = false,
            vendorName = "", detectedModelHint = "", matchTier = MertenMatchTier.STANDARD_KNX_GATEWAY
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val frames = Channel<ByteArray>(Channel.UNLIMITED)
        val reports = Channel<BusMonitorEvent>(Channel.UNLIMITED)
        try {
            withTimeout(20_000) {
                withContext(Dispatchers.Main.immediate) {
                    val bus = BusController(app)
                    bus.select(gateway)
                    bus.state.first { !it.loading }
                    bus.session.loaded(inventory())
                    val controller = RoomController(bus, scope) { _, link ->
                        flow {
                            check(link.attach(5, "1.1.1") { bytes ->
                                link.onAck(KnxProtocolParser.buildTunnellingAck(5, bytes[8].toInt() and 255))
                                link.onConfirmation(bytes.copyOfRange(10, bytes.size).apply {
                                    this[0] = 0x2E
                                    this[4] = 0x11
                                    this[5] = 1
                                })
                                check(frames.trySend(bytes).isSuccess)
                            })
                            emit(BusMonitorEvent.StatusChanged("Test", true))
                            for (event in reports) emit(event)
                        }
                    }
                    scope.launch { controller.state.collect() }
                    controller.setVisible(true)
                    controller.connect()
                    val connected = controller.state.first { it.connected && !it.sync.running && it.sync.sent == 2 }
                    assertEquals(listOf(target, offset), connected.sync.addresses)
                    assertTrue(connected.sync.answered.isEmpty())
                    assertEquals("06 10 04 20 00 15 04 05 00 00 11 00 BC E0 00 00 14 2A 01 00 00",
                        KnxProtocolParser.toHexString(frames.receive()))
                    assertEquals("06 10 04 20 00 15 04 05 01 00 11 00 BC E0 00 00 14 2B 01 00 00",
                        KnxProtocolParser.toHexString(frames.receive()))
                    val locked = requireNotNull(connected.linked(room, RoomSlot.OFFSET))
                    val absolute = requireNotNull(connected.linked(room, RoomSlot.TARGET))
                    assertTrue(absolute.options.isEmpty())
                    controller.sendBound(room, RoomSlot.OFFSET, locked, -5)
                    controller.approve(absolute, ControlKind.SETPOINT)
                    controller.approve(locked, ControlKind.OFFSET)
                    val approved = controller.state.first {
                        it.linked(room, RoomSlot.OFFSET)?.approved == ControlKind.OFFSET
                    }
                    assertNull(approved.linked(room, RoomSlot.TARGET)?.approved)
                    assertTrue(frames.tryReceive().isFailure)

                    val ready = requireNotNull(approved.linked(room, RoomSlot.OFFSET))
                    controller.sendBound(room, RoomSlot.OFFSET, ready, -5)
                    controller.sendBound(room, RoomSlot.OFFSET, ready, -15) // Duplicate tap while busy.
                    assertEquals("06 10 04 20 00 17 04 05 02 00 11 00 BC E0 00 00 14 2B 03 00 80 87 CE",
                        KnxProtocolParser.toHexString(frames.receive()))
                    val waiting = controller.state.first { it.busyAddress == offset }
                    assertEquals(210, waiting.linked(room, RoomSlot.TARGET)?.current)
                    assertTrue(waiting.lastCommands.isEmpty())
                    reports.send(report("2B 03 00 80 87 CE")) // Shift reported by the controller.
                    reports.send(report("2A 03 00 80 0C 33")) // Matching absolute target of 21.5 °C.
                    val confirmed = controller.state.first {
                        it.busyAddress == null && it.message.orEmpty().contains("Sollwert") &&
                            it.message.orEmpty().contains("gemeldet")
                    }
                    assertEquals(215, confirmed.linked(room, RoomSlot.TARGET)?.current)
                    assertTrue(confirmed.lastCommands.isEmpty())

                    // Confirm delivery again, but the thermostat never reports a new target.
                    val fresh = requireNotNull(confirmed.linked(room, RoomSlot.OFFSET))
                    controller.sendBound(room, RoomSlot.OFFSET, fresh, -10)
                    assertEquals("06 10 04 20 00 17 04 05 03 00 11 00 BC E0 00 00 14 2B 03 00 80 87 9C",
                        KnxProtocolParser.toHexString(frames.receive()))
                    val timeout = controller.state.first {
                        it.busyAddress == null && it.message.orEmpty().contains("Keine Sollwertmeldung")
                    }
                    assertEquals(215, timeout.linked(room, RoomSlot.TARGET)?.current)
                    assertEquals(-5, timeout.linked(room, RoomSlot.OFFSET)?.current)
                    assertTrue(timeout.lastCommands.isEmpty())
                    assertTrue(frames.tryReceive().isFailure)
                    // Explicit new tap. Only an absolute response follows. A later
                    // offset-only update must not turn a metadata change into a reading.
                    controller.sendBound(room, RoomSlot.OFFSET, requireNotNull(timeout.linked(room, RoomSlot.OFFSET)), -15)
                    frames.receive()
                    reports.send(report("2A 03 00 80 0C 01"))
                    val targetOnly = controller.state.first {
                        it.busyAddress == null && it.message.orEmpty().contains("20,5 °C vom Regler gemeldet")
                    }
                    assertEquals(205, targetOnly.linked(room, RoomSlot.TARGET)?.current)
                    assertEquals(-15, targetOnly.linked(room, RoomSlot.OFFSET)?.current)
                    controller.sendBound(room, RoomSlot.OFFSET, requireNotNull(targetOnly.linked(room, RoomSlot.OFFSET)), -10)
                    frames.receive()
                    reports.send(report("2B 03 00 80 87 9C"))
                    val noTarget = controller.state.first {
                        it.busyAddress == null && it.message.orEmpty().contains("Keine Sollwertmeldung")
                    }
                    assertEquals(205, noTarget.linked(room, RoomSlot.TARGET)?.current)
                    assertNull(noTarget.linked(room, RoomSlot.OFFSET)?.base)
                    // Restore a coherent pair, then return a seemingly valid response from
                    // a different controller. Never replace the good value or reuse the grant.
                    reports.send(report("2A 03 00 80 0C 1A"))
                    val restored = controller.state.first { it.linked(room, RoomSlot.OFFSET)?.base == 220 }
                    val prior = requireNotNull(restored.linked(room, RoomSlot.OFFSET))
                    assertEquals(ControlKind.OFFSET, prior.approved)
                    val wrong = report("2A 03 00 40 0C 33") as BusMonitorEvent.TelegramReceived
                    reports.send(BusMonitorEvent.TelegramReceived(wrong.telegram.copy(sourceAddress = "1.2.26")))
                    val revoked = controller.state.first { it.message.orEmpty().contains("widerrufen") }
                    assertNull(revoked.linked(room, RoomSlot.OFFSET)?.approved)
                    assertEquals(210, revoked.linked(room, RoomSlot.TARGET)?.current)
                    assertFalse(target in revoked.sync.fresh)
                    controller.sendBound(room, RoomSlot.OFFSET, prior, -5)
                    assertNull(controller.state.value.busyAddress)
                    controller.disconnect()
                    assertTrue(frames.tryReceive().isFailure)
                }
            }
        } finally {
            scope.cancel()
            frames.close()
            reports.close()
        }
    }
}
