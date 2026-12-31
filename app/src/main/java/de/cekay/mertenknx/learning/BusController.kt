package de.cekay.mertenknx.learning

import android.app.Application
import android.content.Intent
import android.os.SystemClock
import androidx.core.content.ContextCompat
import de.cekay.mertenknx.control.HomeRoom
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.KnxInventoryRepository
import de.cekay.mertenknx.knx.NetworkEnvironmentInspector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

/** Application-scoped state, shared by the live view, learning and the foreground service. */
class BusController(private val app: Application) : LearningActions {
    internal val session = LearningSession()
    val state = session.state
    val telegrams = session.telegrams
    internal val logCounts = session.logCounts
    internal fun busLog() = session.busLogSnapshot()
    internal fun mark(increase: Boolean) = session.mark(increase, SystemClock.elapsedRealtime())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val disk = Mutex()
    private var generation = 0L
    private var fileFailed = false
    private var previous: Inventory? = null
    internal var token: String? = null
        private set

    override fun select(device: DiscoveredKnxDevice) {
        val old = state.value
        if (old.active || session.restoring) return
        if (old.gateway?.id == device.id) {
            session.select(device)
            return
        }
        flush()
        val version = ++generation
        session.select(device)
        previous = null
        fileFailed = false
        scope.launch {
            try {
                val inventory = disk.withLock {
                    withContext(Dispatchers.IO) { InventoryFile(app.noBackupFilesDir, device.id).read() }
                }
                if (version == generation) {
                    previous = inventory
                    session.loaded(inventory)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (version == generation) {
                    fileFailed = true
                    session.loaded(Inventory())
                    session.storageError("Lokale Lerndaten nicht lesbar. Änderungen bleiben nur im Speicher.")
                }
            }
        }
    }

    internal fun flush() {
        val current = state.value
        val gateway = current.gateway ?: return
        if (current.loading || fileFailed) return
        if (previous?.groups === current.groups && previous?.assignments === current.assignments &&
            previous?.permissions === current.permissions && previous?.bindings === current.bindings) return
        val next = Inventory(current.groups, current.assignments, current.permissions, current.bindings)
        previous = next
        val version = generation
        scope.launch {
            try {
                disk.withLock {
                    withContext(Dispatchers.IO) { InventoryFile(app.noBackupFilesDir, gateway.id).write(next) }
                }
                if (version == generation && previous === next) session.storageError(null)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (version == generation) {
                    if (previous === next) previous = null
                    session.storageError("Änderungen nicht gespeichert. Nach einem Neustart können alte Freigaben wieder gelten.")
                }
            }
        }
    }

    internal suspend fun restoreInventory(preview: RestorePreview, replace: Boolean) {
        disk.withLock {
            // Once confirmed, complete the write and the in-memory swap together even if
            // the activity is destroyed. A queued flush must not overwrite the restoration.
            withContext(NonCancellable) {
                val gateway = requireNotNull(preview.before.gateway)
                session.restoreInventory(preview, replace) { next ->
                    withContext(Dispatchers.IO) { InventoryFile(app.noBackupFilesDir, gateway.id).write(next) }
                    previous = next
                    fileFailed = false
                }
            }
        }
    }

    override fun start(mode: SessionMode) {
        if (session.restoring) return
        val device = state.value.gateway ?: return
        if (state.value.active) return
        if (!NetworkEnvironmentInspector.isValidTargetIpv4(device.ipAddress) || device.port !in 1..65535)
            return session.error("Bitte ein Gateway mit privater IPv4-Adresse wählen.")
        if (device.serviceFamilies.none { it.familyId in 4..5 && !it.requiresSecurity })
            return session.error("Kein unterstützter Tunnel oder Routing-Dienst ohne KNX IP Secure.")
        val id = UUID.randomUUID().toString()
        val now = SystemClock.elapsedRealtime()
        val until = now + mode.durationSeconds * 1000L
        token = id
        session.begin(mode, until, now)
        try {
            val request = Intent(app, BusMonitorService::class.java)
                .putExtra("gateway", KnxInventoryRepository.deviceToJson(device).toString())
                .putExtra("mode", mode.name).putExtra("until", until).putExtra("token", id)
            ContextCompat.startForegroundService(app, request)
        } catch (_: Exception) {
            ended(id, "Monitor konnte nicht gestartet werden. App öffnen und erneut versuchen.")
            session.error(state.value.status)
        }
    }

    // Android may redeliver the explicit user request after reclaiming the process.
    // Always retain its original deadline. Never start automatically at boot.
    internal fun restore(id: String, device: DiscoveredKnxDevice, mode: SessionMode, until: Long) {
        select(device)
        token = id
        session.begin(mode, until, SystemClock.elapsedRealtime())
    }

    internal fun ended(id: String, reason: String) {
        if (token != id) return
        token = null
        session.end(reason)
        flush()
    }

    override fun stop() {
        val id = token ?: return
        ended(id, "Bus-Monitor gestoppt")
        app.stopService(Intent(app, BusMonitorService::class.java))
    }

    override fun capture(room: String, name: String, type: FunctionType) =
        session.capture(room, name, type, SystemClock.elapsedRealtime())

    override fun finishCapture() {
        session.finishCapture()
        flush()
    }

    override fun adoptThermostat(candidate: ThermostatCandidate, room: HomeRoom, actual: String?): Boolean {
        val accepted = session.adoptThermostat(candidate, room, actual)
        if (accepted) flush()
        return accepted
    }

    override fun clearCapture() = session.clearCapture()
    override fun save(item: Assignment) {
        session.save(item)
        flush()
    }
    override fun remove(address: String) {
        session.remove(address)
        flush()
    }
    override fun clearObservations() {
        session.clearObservations()
        flush()
    }
    fun clearTelegrams() = session.clearTelegrams()
}
