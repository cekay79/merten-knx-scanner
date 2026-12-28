package de.cekay.mertenknx.learning

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnitRunner
import de.cekay.mertenknx.MertenKnxApp
import de.cekay.mertenknx.knx.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

class OfflineRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application =
        super.newApplication(cl, OfflineApp::class.java.name, context)
}

// Only replace the transport. Controller, foreground service, notification and learning are real.
class OfflineApp : MertenKnxApp() {
    val subscriptions = AtomicInteger()

    override fun observeBus(device: DiscoveredKnxDevice): Flow<BusMonitorEvent> = flow {
        subscriptions.incrementAndGet()
        emit(BusMonitorEvent.StatusChanged("Offline fixture", true))
        var sequence = 0
        while (true) {
            delay(300)
            sequence++
            emit(BusMonitorEvent.TelegramReceived(KnxBusTelegram(
                sequence.toString(), "12:00:00", "1.1.1", "1/2/3", true, "GroupWrite",
                "", "", "fixture", payload = listOf(sequence % 2), inlineValue = true
            )))
        }
    }
}

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 33)
class BackgroundCaptureTest {
    @Test
    fun acceptsTelegramsAfterHomeDuringSleepAndAfterWakeUntilNotificationStop() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OfflineApp
        val automation = instrumentation.uiAutomation
        val power = requireNotNull(app.getSystemService(PowerManager::class.java))
        val notifications = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val bus = app.bus
        val gateway = DiscoveredKnxDevice(
            id = "offline-${SystemClock.elapsedRealtime()}", ipAddress = "192.168.10.2",
            friendlyName = "Fixture", individualAddress = "1.1.0", topologyRole = "", knxMedium = "",
            serialNumberHex = "", knxManufacturerCode = null, macAddress = "", multicastAddress = "",
            projectInstallationId = 0, programmingModeActive = false, vendorName = "", detectedModelHint = "",
            matchTier = MertenMatchTier.STANDARD_KNX_GATEWAY,
            serviceFamilies = listOf(KnxServiceFamilyInfo(4, "Tunnelling", 1))
        )
        fun shell(command: String) {
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
        }
        fun await(label: String, condition: () -> Boolean) {
            val until = SystemClock.elapsedRealtime() + 15_000
            while (!condition()) {
                if (SystemClock.elapsedRealtime() > until) fail("Timeout at $label · ${bus.state.value.status}")
                SystemClock.sleep(100)
            }
        }
        fun notification() = notifications.activeNotifications.firstOrNull {
            it.notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0
        }?.notification
        fun count() = bus.state.value.groups.singleOrNull()?.count ?: 0
        fun verifyReception(stage: String) {
            val baseline = count()
            await(stage) { count() >= baseline + 5 }
            assertTrue(stage, bus.state.value.active && bus.state.value.connected)
            assertEquals(stage, 1, app.subscriptions.get())
            assertNotNull(stage, notification())
        }

        automation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        // The debug manifest provides a blank activity. MainActivity would initiate discovery.
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            try {
                scenario.onActivity { bus.select(gateway) }
                await("load inventory") { !bus.state.value.loading }
                scenario.onActivity { bus.start(SessionMode.PASSIVE) }
                await("startForeground") { notification() != null && count() > 0 }
                scenario.onActivity { bus.capture("Zimmer", "Licht", FunctionType.LIGHT) }
                shell("input keyevent KEYCODE_HOME")
                await("HOME") { scenario.state == Lifecycle.State.CREATED }
                verifyReception("background")
                shell("input keyevent KEYCODE_SLEEP")
                await("screen off") { !power.isInteractive }
                verifyReception("screen off")
                assertFalse(power.isInteractive)
                shell("input keyevent KEYCODE_WAKEUP")
                await("wake") { power.isInteractive }
                shell("wm dismiss-keyguard")
                verifyReception("awake")
                instrumentation.runOnMainSync { bus.finishCapture() }
                assertEquals("1/2/3", bus.state.value.candidates.single().stats.address)
                val stop = requireNotNull(notification()?.actions?.singleOrNull()?.actionIntent)
                stop.send()
                await("notification stop") { !bus.state.value.active && notification() == null }
                val stopped = count()
                SystemClock.sleep(700)
                assertEquals(stopped, count())
                assertEquals(stopped, bus.busLog().counts.telegrams)
            } finally {
                if (!power.isInteractive) shell("input keyevent KEYCODE_WAKEUP")
                instrumentation.runOnMainSync { bus.stop() }
            }
        }
    }
}
