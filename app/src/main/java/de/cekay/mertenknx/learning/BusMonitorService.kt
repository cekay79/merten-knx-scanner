package de.cekay.mertenknx.learning

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import de.cekay.mertenknx.MainActivity
import de.cekay.mertenknx.MertenKnxApp
import de.cekay.mertenknx.R
import de.cekay.mertenknx.knx.BusMonitorEvent
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.KnxInventoryRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject

/** A single read-only connection. No tracking after a user stop or device reboot. */
class BusMonitorService : Service() {
    private val bus get() = (application as MertenKnxApp).bus
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var running: Job? = null
    private var owner: String? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val token = intent?.getStringExtra("token")
        if (intent == null || token == null) return reject(startId)
        if (intent.action == STOP) {
            if (token == owner) {
                bus.ended(token, "Sitzung über Benachrichtigung beendet")
                stopSelf()
            } else if (owner == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (owner == token) return START_REDELIVER_INTENT
        val until = intent.getLongExtra("until", 0L)
        val now = SystemClock.elapsedRealtime()
        val mode = SessionMode.entries.find { it.name == intent.getStringExtra("mode") } ?: return reject(startId)
        if (until - now !in 1L..mode.durationSeconds * 1000L) {
            bus.ended(token, "Sitzung abgelaufen")
            return reject(startId)
        }
        if (bus.token != token) {
            if (bus.session.restoring || bus.token != null || flags and START_FLAG_REDELIVERY == 0) return reject(startId)
            val device = runCatching {
                KnxInventoryRepository.jsonToDevice(JSONObject(requireNotNull(intent.getStringExtra("gateway"))))
            }.getOrNull() ?: return reject(startId)
            bus.restore(token, device, mode, until)
        }

        running?.cancel()
        releaseLocks()
        owner = token
        try {
            requireNotNull(getSystemService(NotificationManager::class.java)).createNotificationChannel(
                NotificationChannel(CHANNEL, "KNX-Busverbindung", NotificationManager.IMPORTANCE_LOW)
            )
            val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
            ServiceCompat.startForeground(this, ID, notification(token), type)
            acquireLocks(until - now)
        } catch (_: RuntimeException) {
            bus.ended(token, "Android hat die Hintergrundaufnahme abgelehnt.")
            stopSelf()
            return START_NOT_STICKY
        }
        running = scope.launch {
            try {
                val state = bus.state.first { !it.loading }
                if (bus.token != token) return@launch
                val device = requireNotNull(state.gateway)
                val receiver = launch {
                    try {
                        receive(device, token)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        bus.ended(token, "Busverbindung verloren. Bitte erneut starten.")
                    }
                }
                var lastSave = now
                var lastNotification = ""
                while (isActive && bus.token == token) {
                    val time = SystemClock.elapsedRealtime()
                    if (!bus.session.tick(time)) break
                    val current = bus.state.value
                    val key = "${current.connected}/${current.remainingSeconds / 60}/${current.captureSeconds > 0}"
                    if (lastNotification != key) {
                        runCatching { requireNotNull(getSystemService(NotificationManager::class.java)).notify(ID, notification(token)) }
                        lastNotification = key
                    }
                    if (time - lastSave >= 10_000L) {
                        bus.flush()
                        lastSave = time
                    }
                    delay(1_000L)
                }
                receiver.cancel()
                if (bus.token == token) bus.ended(token, "Aufnahmezeit abgelaufen")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                bus.ended(token, "Busverbindung beendet. Bitte erneut starten.")
            } finally {
                if (owner == token) stopSelfResult(startId)
            }
        }
        return START_REDELIVER_INTENT
    }

    private fun reject(startId: Int): Int {
        if (owner == null) stopSelfResult(startId)
        return START_NOT_STICKY
    }

    private suspend fun receive(device: DiscoveredKnxDevice, token: String) {
        var backoff = 2L
        while (currentCoroutineContext().isActive && bus.token == token) {
            (application as MertenKnxApp).observeBus(device).collect { event ->
                if (bus.token != token) return@collect
                when (event) {
                    is BusMonitorEvent.StatusChanged -> {
                        if (event.isConnected) backoff = 2L
                        bus.session.connection(event.statusText, event.isConnected)
                    }
                    is BusMonitorEvent.TelegramReceived -> {
                        val before = bus.state.value.permissions
                        bus.session.accept(event.telegram, SystemClock.elapsedRealtime())
                        if (before !== bus.state.value.permissions) bus.flush()
                    }
                }
            }
            if (bus.token != token) break
            bus.session.connection("${bus.state.value.status} Neuer Versuch in $backoff s.", false)
            delay(backoff * 1_000L)
            backoff = (backoff * 2).coerceAtMost(60L)
        }
    }

    private fun notification(token: String): Notification {
        val state = bus.state.value
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            pendingFlags)
        val stop = PendingIntent.getService(this, 1, Intent(this, BusMonitorService::class.java)
            .setAction(STOP).putExtra("token", token), pendingFlags)
        val title = when {
            state.captureSeconds > 0 -> "KNX · Taster jetzt betätigen"
            state.mode == SessionMode.PASSIVE -> "KNX · Passives Lernen"
            state.mode == SessionMode.GUIDED -> "KNX · Geführtes Lernen"
            else -> "KNX · Live-Bus"
        }
        val connection = if (state.connected) "Verbunden" else "Warte auf Verbindung"
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle(title)
            .setContentText("$connection · noch ${(state.remainingSeconds + 59) / 60} Min.")
            .setSmallIcon(R.drawable.ic_bus)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .addAction(R.drawable.ic_bus, "Beenden", stop)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks(timeout: Long) {
        // A sleeping CPU cannot acknowledge KNX/IP telegrams within the tunnel deadline.
        wake = requireNotNull(getSystemService(PowerManager::class.java))
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MertenKNX:BusMonitor")
        wake?.acquire(timeout)
        // From API 34 HIGH_PERF maps to a screen-on-only lock. Do not rely on it.
        if (Build.VERSION.SDK_INT < 34) {
            val manager = applicationContext.getSystemService(WifiManager::class.java)
            if (manager?.isWifiEnabled == true) {
                wifi = manager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MertenKNX:WiFi")
                wifi?.acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching { wifi?.takeIf { it.isHeld }?.release() }
        runCatching { wake?.takeIf { it.isHeld }?.release() }
        wifi = null
        wake = null
    }

    override fun onDestroy() {
        val token = owner
        owner = null
        scope.cancel()
        releaseLocks()
        token?.let { bus.ended(it, "Bus-Monitor beendet") }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val ID = 3671
        private const val CHANNEL = "knx_bus"
        private const val STOP = "de.cekay.mertenknx.STOP"
    }
}
