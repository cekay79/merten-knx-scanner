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

/** Real controller, codecs and state flows. The fake peer has no socket or access to a bus. */
@RunWith(AndroidJUnit4::class)
class StatusControllerTest {
    private val room = HomeRoom.LIVING
    private val light = "1/2/1"
    private val feedback = "1/2/2"
    private val actual = "1/2/3"

    private fun inventory(key: String) = Inventory(
        groups = listOf(
            GroupStats(light, 1, 1, 0, "1.1.2", "12:00", listOf(1), true),
            GroupStats(feedback, 1, 0, 0, "1.1.3", "12:00", listOf(1), true),
            GroupStats(actual, 1, 1, 0, "1.1.3", "12:00", listOf(7, 208), false, lastSeenMs = 1L)
        ),
        assignments = listOf(
            Assignment(light, room.label, "Licht", FunctionType.LIGHT),
            Assignment(feedback, room.label, "Rückmeldung", FunctionType.LIGHT),
            Assignment(actual, room.label, "Temperatur", FunctionType.TEMPERATURE)
        ),
        permissions = mapOf(light to Permission(key, ControlKind.SWITCH)),
        bindings = listOf(
            RoomBinding(room, RoomSlot.LIGHT, light),
            RoomBinding(room, RoomSlot.FEEDBACK, feedback),
            RoomBinding(room, RoomSlot.ACTUAL, actual)
        )
    )

    private fun report(tail: String): BusMonitorEvent {
        val raw = "29 00 BC E0 11 03 0A $tail".split(" ").map { it.toInt(16).toByte() }.toByteArray()
        return BusMonitorEvent.TelegramReceived(
            requireNotNull(KnxProtocolParser.parseCemiTelegram(raw, 0, raw.size, "offline"))
        )
    }

    private val gateway = DiscoveredKnxDevice(
        id = "status-test-${SystemClock.elapsedRealtime()}", ipAddress = "192.168.10.2",
        friendlyName = "Fixture", individualAddress = "1.1.0", topologyRole = "", knxMedium = "",
        serialNumberHex = "0001:02030405", knxManufacturerCode = null, macAddress = "01:02:03:04:05:06",
        multicastAddress = "", projectInstallationId = 0, programmingModeActive = false,
        vendorName = "", detectedModelHint = "", matchTier = MertenMatchTier.STANDARD_KNX_GATEWAY
    )

    private fun confirmWrite(link: KnxControlLink, bytes: ByteArray) {
        if ((bytes.last().toInt() and 0x80) != 0) {
            link.onConfirmation(bytes.copyOfRange(10, bytes.size).apply {
                this[0] = 0x2E
                this[4] = 0x11
                this[5] = 1
            })
        }
    }

    @Test
    fun contradictoryLightRepliesStayUncertainAcrossRefreshAndReconnectUntilBusWrite() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val kitchen = HomeRoom.KITCHEN
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val frames = Channel<ByteArray>(Channel.UNLIMITED)
        val reports = Channel<BusMonitorEvent>(Channel.UNLIMITED)
        try {
            withTimeout(20_000) {
                withContext(Dispatchers.Main.immediate) {
                    val bus = BusController(app)
                    bus.select(gateway)
                    bus.state.first { !it.loading }
                    bus.session.loaded(Inventory(
                        groups = listOf(GroupStats(light, 1, 1, 0, "1.1.2", "12:00", listOf(0), true)),
                        assignments = listOf(Assignment(light, kitchen.label, "Licht", FunctionType.LIGHT)),
                        permissions = mapOf(light to Permission(gateway.controlKey(), ControlKind.SWITCH)),
                        bindings = listOf(RoomBinding(kitchen, RoomSlot.LIGHT, light))
                    ))
                    val controller = RoomController(bus, scope) { _, link ->
                        flow {
                            check(link.attach(5, "1.1.1") { bytes ->
                                check(frames.trySend(bytes).isSuccess)
                                link.onAck(KnxProtocolParser.buildTunnellingAck(5, bytes[8].toInt() and 255))
                                confirmWrite(link, bytes)
                            })
                            emit(BusMonitorEvent.StatusChanged("Test", true))
                            for (event in reports) emit(event)
                        }
                    }
                    scope.launch { controller.state.collect() }
                    suspend fun expect(seq: String, apdu: String) {
                        assertEquals("06 10 04 20 00 15 04 05 $seq 00 11 00 BC E0 00 00 0A 01 01 00 $apdu",
                            KnxProtocolParser.toHexString(frames.receive()))
                    }
                    suspend fun replyOff(seq: String): ControlState {
                        expect(seq, "00")
                        controller.state.first { it.connected && it.sync.running && it.sync.sent == 1 }
                        reports.send(report("01 01 00 40"))
                        val state = controller.state.first { it.connected && !it.sync.running }
                        assertEquals(0, state.items.single().current) // Raw reply stays inspectable.
                        assertEquals(ControlKind.SWITCH, state.items.single().approved)
                        return state
                    }

                    controller.setVisible(true)
                    controller.connect()
                    val initial = replyOff("00")
                    assertFalse(initial.lightReading(kitchen).conflict)
                    controller.sendBound(kitchen, RoomSlot.LIGHT, initial.items.single(), 1)
                    expect("01", "81")
                    val sent = controller.state.first { it.message.orEmpty().contains("bestätigt") }
                    assertEquals(1, sent.lightReading(kitchen).value)

                    controller.refresh()
                    assertTrue(replyOff("02").lightReading(kitchen).conflict)
                    controller.refresh()
                    assertTrue(replyOff("03").lightReading(kitchen).conflict)
                    controller.disconnect()
                    controller.state.first { !it.active }
                    controller.connect()
                    assertTrue(replyOff("00").lightReading(kitchen).conflict)

                    reports.send(report("01 01 00 80")) // A real OFF write supersedes the earlier ON.
                    val updated = controller.state.first { !it.lightReading(kitchen).conflict }
                    assertEquals(0, updated.lightReading(kitchen).value)
                    assertFalse(updated.lightReading(kitchen).stale)
                    controller.disconnect()
                    assertTrue(frames.tryReceive().isFailure) // Exactly one explicit write, no replay.
                }
            }
        } finally {
            scope.cancel()
            frames.close()
            reports.close()
        }
    }

    @Test
    fun automaticAndManualSyncKeepFeedbackSeparateFromCommandsAndCancelOnDisconnect() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val frames = Channel<ByteArray>(Channel.UNLIMITED)
        val reports = Channel<BusMonitorEvent>(Channel.UNLIMITED)
        val firstRead = CompletableDeferred<Unit>()
        suspend fun expect(seq: String, tail: String) {
            assertEquals("06 10 04 20 00 15 04 05 $seq 00 11 00 BC E0 00 00 0A $tail",
                KnxProtocolParser.toHexString(frames.receive()))
        }
        try {
            withTimeout(20_000) {
                withContext(Dispatchers.Main.immediate) {
                    val bus = BusController(app)
                    bus.select(gateway)
                    bus.state.first { !it.loading }
                    bus.session.loaded(inventory(gateway.controlKey()))
                    val controller = RoomController(bus, scope) { _, link ->
                        flow {
                            check(link.attach(5, "1.1.1") { bytes ->
                                check(frames.trySend(bytes).isSuccess)
                                val seq = bytes[8].toInt() and 255
                                if (seq == 0) firstRead.complete(Unit)
                                else link.onAck(KnxProtocolParser.buildTunnellingAck(5, seq))
                                confirmWrite(link, bytes)
                            })
                            emit(BusMonitorEvent.StatusChanged("Test", true))
                            firstRead.await()
                            emit(report("02 01 00 40")) // Response OFF arrives before the tunnel ACK.
                            link.onAck(KnxProtocolParser.buildTunnellingAck(5, 0))
                            for (event in reports) emit(event)
                        }
                    }
                    scope.launch { controller.state.collect() }
                    controller.setVisible(true)
                    controller.connect()
                    expect("00", "02 01 00 00")
                    expect("01", "03 01 00 00")
                    val pending = controller.state.first { it.sync.running && it.sync.sent == 2 }
                    val command = requireNotNull(pending.linked(room, RoomSlot.LIGHT))
                    assertEquals(ControlKind.SWITCH, command.approved)
                    assertEquals(setOf(feedback), pending.sync.answered)
                    controller.sendBound(room, RoomSlot.LIGHT, command, 1)
                    controller.refresh() // Both taps must be discarded during synchronization.
                    reports.send(report("03 03 00 40 0C 1A")) // 21.0 °C, after the ACK.
                    val ready = controller.state.first { it.connected && !it.sync.running }
                    assertEquals(setOf(feedback, actual), ready.sync.answered)
                    assertEquals(ready.sync.answered, ready.sync.fresh)
                    assertEquals(210, ready.linked(room, RoomSlot.ACTUAL)?.current)
                    assertEquals(0, ready.lightReading(room).value)
                    assertFalse(ready.lightReading(room).stale)
                    assertTrue(frames.tryReceive().isFailure)

                    val status = requireNotNull(ready.linked(room, RoomSlot.FEEDBACK))
                    assertTrue(status.options.isEmpty())
                    controller.sendBound(room, RoomSlot.FEEDBACK, status, 1)
                    controller.sendBound(room, RoomSlot.LIGHT, command, 1)
                    expect("02", "01 01 00 81")
                    val confirmed = controller.state.first { it.message.orEmpty().contains("bestätigt") }
                    assertEquals(0, confirmed.lightReading(room).value)
                    assertTrue(confirmed.lightReading(room).stale)
                    assertTrue(confirmed.lastCommands.isEmpty())
                    reports.send(report("02 01 00 81"))
                    controller.state.first { it.lightReading(room).value == 1 && feedback in it.sync.fresh }

                    controller.refresh()
                    expect("03", "02 01 00 00")
                    expect("04", "03 01 00 00")
                    controller.state.first { it.sync.running && it.sync.sent == 2 }
                    reports.send(report("02 01 00 42")) // Invalid binary response must not replace ON.
                    reports.send(report("03 03 00 80 0C 33")) // Spontaneous 21.5 °C, not a read reply.
                    val expired = controller.state.first { it.connected && !it.sync.running }
                    assertTrue(expired.sync.answered.isEmpty())
                    assertEquals(setOf(actual), expired.sync.fresh)
                    assertEquals(215, expired.linked(room, RoomSlot.ACTUAL)?.current)
                    assertEquals(1, expired.lightReading(room).value)
                    assertTrue(expired.lightReading(room).stale)

                    controller.refresh()
                    expect("05", "02 01 00 00")
                    controller.disconnect()
                    val offline = controller.state.first { !it.active }
                    assertEquals(StatusSync(), offline.sync)
                    delay(ReadRound.SPACING_MS + 100)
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
