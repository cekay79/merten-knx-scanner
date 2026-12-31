package de.cekay.mertenknx.learning

import android.app.Activity
import android.app.Application
import android.content.Intent
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.cekay.mertenknx.control.*
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.MertenMatchTier
import de.cekay.mertenknx.logging.LogFiles
import de.cekay.mertenknx.ui.BackupController
import de.cekay.mertenknx.ui.BackupHost
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class BackupFlowTest {
    @get:Rule val ui = createComposeRule()

    @Test fun documentRoundTripRequiresConfirmationAndPersistsNoGrants() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val gateway = DiscoveredKnxDevice(
            id = UUID.randomUUID().toString(), ipAddress = "192.168.10.2", friendlyName = "Test",
            individualAddress = "1.1.0", topologyRole = "", knxMedium = "",
            serialNumberHex = "", knxManufacturerCode = null, macAddress = "", multicastAddress = "",
            projectInstallationId = 0, programmingModeActive = false, vendorName = "", detectedModelHint = "",
            matchTier = MertenMatchTier.STANDARD_KNX_GATEWAY
        )
        val group = GroupStats("1/2/3", 3, 2, 1, "1.1.1", "12:00", listOf(1), true)
        val light = Assignment(group.address, "Küche", "Decke", FunctionType.LIGHT)
        val saved = Inventory(listOf(group), listOf(light),
            mapOf(light.address to Permission(gateway.controlKey(), ControlKind.SWITCH)),
            listOf(RoomBinding(HomeRoom.KITCHEN, RoomSlot.LIGHT, light.address)))
        val file = InventoryFile(app.noBackupFilesDir, gateway.id)
        val uri = requireNotNull(LogFiles.share(app, "knx-test.txt", "old").clipData?.getItemAt(0)?.uri)
        val scope = MainScope()
        val bus = BusController(app)
        val controller = BackupController(app, bus, scope)
        val feedback = AtomicReference("")
        val registry = object : ActivityResultRegistry() {
            var attempts = 0
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                         input: I, options: ActivityOptionsCompat?) {
                val intent = contract.createIntent(app, input)
                assertTrue(intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
                if (++attempts <= 2) {
                    assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
                    assertEquals("application/json", intent.type)
                    assertTrue(intent.getStringExtra(Intent.EXTRA_TITLE).orEmpty().endsWith(".json"))
                } else assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
                if (attempts == 1) dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                else dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        fun tap(label: String) = ui.onNodeWithText(label).performClick()
        try {
            file.write(saved)
            ui.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    MaterialTheme {
                        BackupHost(controller, bus.state.collectAsState().value) { feedback.set(it) }
                    }
                }
            }
            ui.runOnIdle { bus.select(gateway); controller.show() }
            ui.waitUntil(20_000) { bus.state.value.permissions.isNotEmpty() }
            tap("Sicherung speichern")
            tap("Sicherung speichern")
            ui.waitUntil(20_000) { feedback.get().isNotEmpty() }
            assertEquals("Sicherung gespeichert.", feedback.getAndSet(""))
            val json = requireNotNull(app.contentResolver.openInputStream(uri)).bufferedReader().use { it.readText() }
            assertFalse(json.contains("controlGateway"))
            assertFalse(json.contains("controlKind"))
            // Put a real private inventory, including a valid grant, in the chosen document.
            LogFiles.write(app, uri, JSONObject(json).put("inventory", JSONObject(saved.encode())).toString())
            val local = light.copy(name = "Alt")
            ui.runOnIdle {
                bus.save(local)
                val item = ControlPolicy.items(bus.state.value).single()
                assertTrue(bus.session.approve(item, ControlKind.SWITCH))
                bus.flush()
            }
            repeat(2) { attempt ->
                ui.runOnIdle { controller.show() }
                tap("Sicherung öffnen")
                ui.waitUntil(20_000) { controller.preview != null }
                assertEquals(1, controller.preview?.backup?.ignoredGrantRows)
                assertEquals(saved.permissions, bus.state.value.permissions)
                ui.onNodeWithText("Ergänzen").assertIsNotEnabled()
                assertEquals(local, bus.state.value.assignments.single())
                if (attempt == 0) tap("Abbrechen")
            }
            tap("Ersetzen …")
            assertEquals(local, bus.state.value.assignments.single())
            assertEquals(saved.permissions, bus.state.value.permissions)
            tap("Jetzt ersetzen")
            ui.waitUntil(20_000) { feedback.get().isNotEmpty() }
            assertEquals(saved.copy(permissions = emptyMap()), file.read())
            assertEquals(listOf(light), bus.state.value.assignments)
            assertTrue(bus.state.value.permissions.isEmpty())
        } finally {
            scope.cancel()
            app.contentResolver.delete(uri, null, null)
            file.write(Inventory())
        }
    }
}
