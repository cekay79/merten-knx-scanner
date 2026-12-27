package de.cekay.mertenknx.control

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.MertenMatchTier
import de.cekay.mertenknx.learning.Assignment
import de.cekay.mertenknx.learning.FunctionType
import de.cekay.mertenknx.ui.ControlScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ControlScreenTest {
    @get:Rule val ui = createComposeRule()

    private val gateway = DiscoveredKnxDevice(
        id = "test", ipAddress = "192.168.10.2", friendlyName = "Test",
        individualAddress = "1.1.0", topologyRole = "", knxMedium = "",
        serialNumberHex = "", knxManufacturerCode = null, macAddress = "", multicastAddress = "",
        projectInstallationId = 0, programmingModeActive = false, vendorName = "", detectedModelHint = "",
        matchTier = MertenMatchTier.STANDARD_KNX_GATEWAY
    )

    @Test
    fun onlyExplicitTapOnConnectedApprovedLightSends() {
        val address = "1/2/3"
        val light = ControlItem(
            Assignment(address, "Küche", "Decke", FunctionType.LIGHT),
            options = listOf(ControlKind.SWITCH), approved = null, value = "Aus", seen = "14:25:00",
            hint = null, current = 0, gatewayKey = "test"
        )
        var state by mutableStateOf(ControlState(gateway = gateway, items = listOf(light)))
        val sends = mutableListOf<Pair<String, Int>>()
        // Deliberately do not enforce permissions here. A spurious callback must fail the test.
        val fake = object : ControlActions {
            override fun select(device: DiscoveredKnxDevice) = Unit
            override fun connect() { state = state.copy(active = true, connected = true, status = "Verbunden") }
            override fun disconnect() { state = state.copy(active = false, connected = false) }
            override fun approve(item: ControlItem, kind: ControlKind?) {
                state = state.copy(items = listOf(item.copy(approved = kind)))
            }
            override fun send(item: ControlItem, value: Int) {
                sends += item.assignment.address to value
                state = state.copy(busyAddress = item.assignment.address)
            }
        }
        ui.setContent {
            MaterialTheme { ControlScreen(Modifier, listOf(gateway), state, fake) {} }
        }
        fun control(action: String) = ui.onNodeWithTag("control.$action.$address")

        control("on").assertDoesNotExist()
        control("approve").performScrollTo().performClick()
        ui.onNodeWithText("Küche · Decke").assertExists()
        ui.onNodeWithText("Licht schalten · $address").assertExists()
        ui.onNodeWithText("DPT 1.001", substring = true).assertExists()
        ui.runOnIdle { assertNull(state.items.single().approved) }
        control("confirm").performClick()
        control("on").performScrollTo().assertIsNotEnabled().performTouchInput { click() }
        ui.onNodeWithTag("control.connect").performScrollTo().performClick()
        control("on").performScrollTo().assertIsEnabled()
        ui.runOnIdle { assertEquals(emptyList<Pair<String, Int>>(), sends) }

        control("on").performClick()
        control("off").performScrollTo().assertIsNotEnabled().performTouchInput { click() }
        ui.runOnIdle {
            assertEquals(listOf(address to 1), sends)
            state = state.copy(busyAddress = null)
        }
        // No optimistic state change. The fixture has not emitted a new bus value.
        ui.onNodeWithText("Bus · Aus · 14:25:00").assertExists()
        control("approve").performScrollTo().performClick()
        control("revoke").performScrollTo().performClick()
        control("on").assertDoesNotExist()
        control("off").assertDoesNotExist()
        ui.runOnIdle {
            assertNull(state.items.single().approved)
            assertEquals(listOf(address to 1), sends)
        }
    }

    @Test
    fun thermostatNeedsExplicitSubmitAndBlindStopUsesItsOwnAddress() {
        fun item(address: String, type: FunctionType, kind: ControlKind, value: Int) = ControlItem(
            Assignment(address, "Küche", if (type == FunctionType.SETPOINT) "Heizung" else "Fenster", type),
            listOf(kind), kind, null, null, null, value, "fixture"
        )
        val target = item("1/1/1", FunctionType.SETPOINT, ControlKind.SETPOINT, 210)
        val move = item("1/2/1", FunctionType.SHUTTER, ControlKind.MOVE, 0)
        val stop = item("1/2/2", FunctionType.STOP, ControlKind.STOP, 0)
        var state by mutableStateOf(ControlState(gateway = gateway, active = true, connected = true,
            items = listOf(target)))
        val sends = mutableListOf<Pair<String, Int>>()
        val fake = object : ControlActions {
            override fun select(device: DiscoveredKnxDevice) { error("Unexpected select") }
            override fun connect() { error("Unexpected connect") }
            override fun disconnect() { error("Unexpected disconnect") }
            override fun approve(item: ControlItem, kind: ControlKind?) { error("Unexpected approval") }
            override fun send(item: ControlItem, value: Int) {
                sends += item.assignment.address to value
            }
        }
        ui.setContent { MaterialTheme { ControlScreen(Modifier, listOf(gateway), state, fake) {} } }
        fun tap(tag: String) = ui.onNodeWithTag("control.$tag").performScrollTo().performClick()
        ui.onNodeWithTag("control.send.1/1/1").assertIsNotEnabled()
        tap("plus.1/1/1")
        ui.runOnIdle {
            assertEquals(0, sends.size)
            state = state.copy(items = listOf(target.copy(current = 220)))
        }
        ui.onNodeWithText("21,5 °C senden").assertExists()
        tap("send.1/1/1")
        ui.onNodeWithTag("control.send.1/1/1").assertIsNotEnabled()
        ui.runOnIdle {
            assertEquals(listOf("1/1/1" to 215), sends)
            state = state.copy(items = listOf(move, stop))
        }
        tap("down.1/2/1")
        tap("stop.1/2/2")
        tap("up.1/2/1")
        ui.runOnIdle {
            assertEquals(listOf("1/1/1" to 215, "1/2/1" to 1, "1/2/2" to 0, "1/2/1" to 0), sends)
        }
    }
}
