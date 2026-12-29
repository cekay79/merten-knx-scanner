package de.cekay.mertenknx.control

import android.app.Application
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.cekay.mertenknx.knx.*
import de.cekay.mertenknx.learning.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/** Exercises the production controller and tunnel encoder. No socket or hardware is opened. */
@RunWith(AndroidJUnit4::class)
class RoomControllerTest {
    @Test
    fun approvedCommandIsNeverReplayedAfterPauseOrRevoke() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val gateway = DiscoveredKnxDevice(
            id = "control-test-${SystemClock.elapsedRealtime()}", ipAddress = "192.168.10.2",
            friendlyName = "Fixture", individualAddress = "1.1.0", topologyRole = "", knxMedium = "",
            serialNumberHex = "0001:02030405", knxManufacturerCode = null, macAddress = "01:02:03:04:05:06",
            multicastAddress = "", projectInstallationId = 0, programmingModeActive = false,
            vendorName = "", detectedModelHint = "", matchTier = MertenMatchTier.STANDARD_KNX_GATEWAY
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val frames = CopyOnWriteArrayList<ByteArray>()
        try {
            withTimeout(15_000) {
                withContext(Dispatchers.Main.immediate) {
                    val bus = BusController(app)
                    bus.select(gateway)
                    bus.state.first { !it.loading }
                    val address = "1/2/3"
                    bus.session.loaded(Inventory(
                        listOf(GroupStats(address, 1, 1, 0, "1.1.2", "12:00", listOf(0), true)),
                        listOf(Assignment(address, "Küche", "Lampe", FunctionType.LIGHT))
                    ))
                    val controller = RoomController(bus, scope) { _, link ->
                        flow {
                            check(link.attach(5, "1.1.1") { bytes ->
                                frames += bytes
                                link.onAck(KnxProtocolParser.buildTunnellingAck(5, bytes[8].toInt() and 255))
                                link.onConfirmation(bytes.copyOfRange(10, bytes.size).apply {
                                    this[0] = 0x2E
                                    this[4] = 0x11
                                    this[5] = 1
                                })
                            })
                            emit(BusMonitorEvent.StatusChanged("Test", true))
                            awaitCancellation()
                        }
                    }
                    scope.launch { controller.state.collect() }
                    controller.setVisible(true)
                    controller.connect()
                    val initial = controller.state.first { it.connected && !it.sync.running && it.sync.sent == 1 }
                    assertTrue(initial.sync.answered.isEmpty())
                    assertEquals("06 10 04 20 00 15 04 05 00 00 11 00 BC E0 00 00 0A 03 01 00 00",
                        KnxProtocolParser.toHexString(frames.single()))
                    frames.clear()
                    val locked = initial.items.single()
                    val kitchen = HomeRoom.KITCHEN
                    val light = RoomSlot.LIGHT
                    assertTrue(controller.bind(kitchen, light, locked, gateway.controlKey()))
                    controller.sendBound(kitchen, light, locked, 1)
                    controller.approve(locked, ControlKind.SWITCH)
                    val unlocked = controller.state.first { it.items.single().approved != null }.items.single()
                    assertTrue(frames.isEmpty())
                    controller.sendBound(HomeRoom.LIVING, light, unlocked, 1)
                    controller.sendBound(kitchen, RoomSlot.ACTUAL, unlocked, 1)
                    assertTrue(controller.bind(kitchen, light, null, gateway.controlKey()))
                    controller.sendBound(kitchen, light, unlocked, 0)
                    assertTrue(controller.bind(kitchen, light, unlocked, gateway.controlKey()))
                    assertTrue(frames.isEmpty())
                    controller.sendBound(kitchen, light, unlocked, 1)
                    controller.sendBound(kitchen, light, unlocked, 0)
                    controller.state.first { it.message?.contains("bestätigt") == true }
                    assertEquals(1, frames.size)
                    assertEquals("06 10 04 20 00 15 04 05 01 00 11 00 BC E0 00 00 0A 03 01 00 81",
                        KnxProtocolParser.toHexString(frames.single()))
                    // Do not display a physical state that the actuator never reported.
                    assertEquals(0, controller.state.value.items.single().current)
                    assertEquals(1, controller.state.value.lastCommands[address])
                    controller.setVisible(false)
                    controller.state.first { !it.active }
                    assertTrue(controller.state.value.lastCommands.isEmpty())
                    controller.sendBound(kitchen, light, unlocked, 1)
                    controller.setVisible(true)
                    controller.connect()
                    controller.state.first { it.connected && !it.sync.running && it.sync.sent == 1 }
                    assertEquals("06 10 04 20 00 15 04 05 00 00 11 00 BC E0 00 00 0A 03 01 00 00",
                        KnxProtocolParser.toHexString(frames.last()))
                    controller.approve(unlocked, null)
                    controller.send(unlocked, 0)
                    controller.state.first { it.items.single().approved == null }
                    controller.disconnect()
                    assertEquals(2, frames.size)
                    assertEquals(1, frames.count { it.last().toInt() and 0xC0 == 0x80 })
                }
            }
        } finally {
            scope.cancel()
        }
    }
}
