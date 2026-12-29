package de.cekay.mertenknx.logging

import android.app.Activity
import android.app.Application
import android.content.Intent
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.cekay.mertenknx.BuildConfig
import de.cekay.mertenknx.R
import de.cekay.mertenknx.knx.KnxProtocolParser
import de.cekay.mertenknx.ui.BusLogPanel
import de.cekay.mertenknx.ui.LogExportHost
import de.cekay.mertenknx.ui.LogExporter
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class LogExportTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun marksFreezeAtExportAndPickerCancellationPreservesTheTrace() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val scope = MainScope()
        val exporter = LogExporter(app, scope)
        val trace = BusLog()
        val feedback = AtomicReference("")
        val frame = "29 00 BC E0 11 01 0A 0A 03 00 80 0C 33".split(" ").map { it.toInt(16).toByte() }.toByteArray()
        val telegram = requireNotNull(KnxProtocolParser.parseCemiTelegram(frame, 0, frame.size, "offline"))
        val file = LogFiles.share(app, "knx-test.txt", "old")
        val uri = requireNotNull(file.clipData?.getItemAt(0)?.uri)
        val registry = object : ActivityResultRegistry() {
            var attempts = 0
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                         input: I, options: ActivityOptionsCompat?) {
                val request = contract.createIntent(app, input)
                assertEquals(Intent.ACTION_CREATE_DOCUMENT, request.action)
                assertEquals("text/plain", request.type)
                assertTrue(request.getStringExtra(Intent.EXTRA_TITLE).orEmpty().startsWith("knx-bus-"))
                if (++attempts == 1) dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                else dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        try {
            ui.setContent {
                val counts by trace.counts.collectAsState()
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    MaterialTheme {
                        BusLogPanel(counts, true, trace::mark, { exporter.showBus(trace.snapshot()) }, trace::clear)
                        LogExportHost(exporter) { feedback.set(it) }
                    }
                }
            }
            ui.onNodeWithText("Datei exportieren").assertIsNotEnabled()
            ui.onNodeWithText("Marke +").performClick()
            ui.runOnIdle { trace.record(telegram) }
            ui.onNodeWithText("Datei exportieren").performClick()
            ui.onNodeWithText("Teilen").assertExists()
            ui.onNodeWithText("Speichern").performClick()
            ui.runOnIdle {
                assertEquals(1, registry.attempts)
                assertEquals(BusLogCounts(1, 1), trace.counts.value)
                trace.mark(false)
            }
            ui.onNodeWithText("Speichern").performClick()
            ui.waitUntil(10_000) { feedback.get().isNotEmpty() }
            assertEquals("Protokoll gespeichert.", feedback.get())
            val document = requireNotNull(app.contentResolver.openInputStream(uri)).bufferedReader().use { it.readText() }
            val title = app.getString(R.string.app_name) + " " + BuildConfig.VERSION_NAME
            assertEquals("$title · Live-Bus", document.lineSequence().first())
            assertTrue(document.contains("Marke Regler +"))
            assertTrue(document.contains("1/2/10"))
            assertFalse(document.contains("Marke Regler −"))
            ui.onNodeWithText("Leeren").performClick()
            ui.onNodeWithText("Abbrechen").performClick()
            ui.runOnIdle { assertEquals(BusLogCounts(1, 2), trace.counts.value) }
            ui.onNodeWithText("Leeren").performClick()
            ui.onNodeWithText("Jetzt leeren").performClick()
            ui.onNodeWithText("Datei exportieren").assertIsNotEnabled()
        } finally {
            scope.cancel()
            app.contentResolver.delete(uri, null, null)
        }
    }
}
