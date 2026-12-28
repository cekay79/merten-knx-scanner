package de.cekay.mertenknx.learning

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.cekay.mertenknx.control.HomeRoom
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.MertenMatchTier
import de.cekay.mertenknx.ui.LearningScreen
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ThermostatSetupTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun stopThenChooseRoomAndOptInToSensorBeforeSaving() {
        val gateway = DiscoveredKnxDevice(
            id = "test", ipAddress = "192.168.10.2", friendlyName = "Test",
            individualAddress = "1.1.0", topologyRole = "", knxMedium = "",
            serialNumberHex = "", knxManufacturerCode = null, macAddress = "", multicastAddress = "",
            projectInstallationId = 0, programmingModeActive = false, vendorName = "", detectedModelHint = "",
            matchTier = MertenMatchTier.STANDARD_KNX_GATEWAY
        )
        val detected = ThermostatCandidate("1.2.3", "2/5/11", "2/5/13", "2/5/15", 210, 4)
        val sensor = GroupStats("2/5/40", 4, 4, 1, detected.source, "10:00:00", listOf(7, 208), false)
        var state by mutableStateOf(LearningState(
            gateway = gateway, active = true, connected = true, mode = SessionMode.PASSIVE,
            remainingSeconds = 600, thermostats = listOf(detected),
            groups = listOf(sensor, sensor.copy(address = "2/5/41", lastSource = "1.2.4"))
        ))
        val saved = mutableListOf<Pair<HomeRoom, String?>>()
        val actions = object : LearningActions {
            override fun stop() { state = state.copy(active = false, connected = false) }
            override fun adoptThermostat(candidate: ThermostatCandidate, room: HomeRoom, actual: String?): Boolean {
                assertFalse(state.active)
                assertEquals(detected, candidate)
                saved += room to actual
                return true
            }
            override fun select(device: DiscoveredKnxDevice) = error("Unexpected selection")
            override fun start(mode: SessionMode) = error("Unexpected start")
            override fun capture(room: String, name: String, type: FunctionType) = error("Unexpected capture")
            override fun finishCapture() = error("Unexpected finish")
            override fun clearCapture() = error("Unexpected clear")
            override fun save(item: Assignment) = error("Unexpected single assignment")
            override fun remove(address: String) = error("Unexpected removal")
            override fun clearObservations() = error("Unexpected deletion")
        }
        ui.setContent { MaterialTheme { LearningScreen(Modifier, listOf(gateway), state, actions) } }
        val list = ui.onNodeWithTag("learning.list")
        val review = ui.onNodeWithTag("thermostat.review.1.2.3")
        list.performScrollToIndex(1)
        ui.onNodeWithText("Basis 21,0 °C", substring = true).assertExists()
        review.assertDoesNotExist()
        list.performScrollToIndex(0)
        ui.onNodeWithText("Sitzung beenden").performScrollTo().performClick()
        list.performScrollToIndex(1)
        review.performScrollTo().performClick()
        val confirm = ui.onNodeWithTag("thermostat.apply")
        confirm.assertIsNotEnabled()
        val actual = ui.onNodeWithTag("thermostat.actual.2/5/40")
        actual.assertIsOff()
        ui.onNodeWithTag("thermostat.actual.2/5/41").assertDoesNotExist()
        ui.onNodeWithText("Raum auswählen").performScrollTo().performClick()
        ui.onNodeWithText("Flur 1").assertDoesNotExist()
        ui.onNodeWithText("Küche").performClick()
        confirm.assertIsEnabled()
        actual.performScrollTo().performClick().assertIsOn()
        ui.runOnIdle { assertTrue(saved.isEmpty()) }
        confirm.performClick()
        confirm.assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf(HomeRoom.KITCHEN to sensor.address), saved) }
    }
}
