package de.cekay.mertenknx.learning

import de.cekay.mertenknx.control.ControlItem
import de.cekay.mertenknx.control.ControlKind
import de.cekay.mertenknx.control.ControlPolicy
import de.cekay.mertenknx.control.HomeRoom
import de.cekay.mertenknx.control.Permission
import de.cekay.mertenknx.control.RoomBinding
import de.cekay.mertenknx.control.RoomSlot
import de.cekay.mertenknx.control.controlKey
import de.cekay.mertenknx.control.matches
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.KnxBusTelegram
import de.cekay.mertenknx.logging.BusLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class SessionMode(val durationSeconds: Int) {
    LIVE(86_400), PASSIVE(86_400), GUIDED(600)
}

data class Assignment(val address: String, val room: String, val name: String, val type: FunctionType)

data class LearningState(
    val gateway: DiscoveredKnxDevice? = null,
    val active: Boolean = false,
    val connected: Boolean = false,
    val status: String = "Kein Bus-Monitor aktiv",
    val mode: SessionMode = SessionMode.LIVE,
    val remainingSeconds: Int = 0,
    val groups: List<GroupStats> = emptyList(),
    val assignments: List<Assignment> = emptyList(),
    val permissions: Map<String, Permission> = emptyMap(),
    val draft: Assignment? = null,
    val captureSeconds: Int = 0,
    val candidates: List<LearningCandidate> = emptyList(),
    val error: String? = null,
    val storageError: String? = null,
    val loading: Boolean = false,
    val bindings: List<RoomBinding> = emptyList()
)

interface LearningActions {
    fun select(device: DiscoveredKnxDevice)
    fun start(mode: SessionMode)
    fun stop()
    fun capture(room: String, name: String, type: FunctionType)
    fun finishCapture()
    fun clearCapture()
    fun save(item: Assignment)
    fun remove(address: String)
    fun clearObservations()
}

// One owner on the main dispatcher. Monotonic deadlines also count time spent asleep.
internal class LearningSession {
    private val current = MutableStateFlow(LearningState())
    val state = current.asStateFlow()
    private var data: LearningState
        get() = current.value
        set(value) { current.value = value }
    private var until = 0L
    private var captureUntil = 0L
    private var window = emptyList<GroupStats>()
    private val recent = MutableStateFlow<List<KnxBusTelegram>>(emptyList())
    val telegrams = recent.asStateFlow()

    private val trace = BusLog()
    val logCounts = trace.counts

    fun busLogSnapshot() = trace.snapshot()

    fun mark(increase: Boolean, now: Long) {
        if (data.active && data.connected && !data.loading && now < until) trace.mark(increase)
    }

    fun clearTelegrams() {
        recent.value = emptyList()
        trace.clear()
    }

    fun select(device: DiscoveredKnxDevice) {
        if (data.active) return
        if (device.id == data.gateway?.id) {
            data = data.copy(gateway = device)
        } else {
            clearTelegrams()
            clearCapture()
            data = LearningState(gateway = device, loading = true)
        }
    }

    fun loaded(inventory: Inventory) {
        data = data.copy(groups = inventory.groups, assignments = inventory.assignments,
            permissions = inventory.permissions, bindings = inventory.bindings, loading = false)
    }

    fun storageError(message: String?) { data = data.copy(storageError = message) }

    fun error(message: String) { data = data.copy(error = message) }

    fun begin(mode: SessionMode, deadline: Long, now: Long) {
        check(data.gateway != null && !data.active)
        // The last result stays available after Stop, but belongs to the previous session.
        clearCapture()
        until = deadline
        data = data.copy(active = true, mode = mode, connected = false,
            status = "Verbinde mit KNX-Gateway …", remainingSeconds = left(until, now), error = null)
    }

    fun connection(message: String, connected: Boolean) {
        if (!data.active) return
        if (!connected && captureUntil != 0L) {
            finishCapture()
            error("Verbindung unterbrochen. Die Aufnahme ist unvollständig.")
        }
        data = data.copy(status = message, connected = connected)
    }

    fun capture(room: String, name: String, type: FunctionType, now: Long) {
        if (!data.connected || data.loading || captureUntil != 0L) return
        val draft = Assignment("", room.trim().take(80), name.trim().take(80), type)
        if (draft.room.isEmpty() || draft.name.isEmpty()) return error("Bitte Raum und Namen angeben.")
        if (until - now < 30_000L) return error("Weniger als 30 Sekunden übrig. Bitte neu starten.")
        captureUntil = now + 30_000L
        window = emptyList()
        data = data.copy(draft = draft, candidates = emptyList(), captureSeconds = 30, error = null)
    }

    fun finishCapture() {
        val draft = data.draft ?: return
        if (captureUntil == 0L) return
        captureUntil = 0L
        data = data.copy(captureSeconds = 0, candidates = LearningEngine.rank(window, draft.type))
        window = emptyList()
    }

    fun clearCapture() {
        window = emptyList()
        captureUntil = 0L
        data = data.copy(draft = null, candidates = emptyList(), captureSeconds = 0, error = null)
    }

    fun accept(tg: KnxBusTelegram, now: Long) {
        if (!data.connected || data.loading || now >= until) return
        trace.record(tg)
        recent.value = (listOf(tg) + recent.value).take(120)
        if (captureUntil != 0L && now >= captureUntil) finishCapture()
        if (captureUntil != 0L) {
            window = LearningEngine.observe(window, tg)
            // Show matches while collecting, but don't commit an address automatically.
            data = data.copy(candidates = LearningEngine.rank(window, checkNotNull(data.draft).type))
        }
        if (data.mode == SessionMode.PASSIVE || captureUntil != 0L) {
            observe(tg)
        }
    }

    // During control only update already mapped addresses. Never infer a new permission.
    fun observeMapped(tg: KnxBusTelegram) {
        if (!data.active && !data.loading && data.assignments.any { it.address == tg.destinationAddress }) {
            observe(tg)
        }
    }

    private fun observe(tg: KnxBusTelegram) {
        val groups = LearningEngine.observe(data.groups, tg)
        if (groups === data.groups) return
        val address = tg.destinationAddress
        var approvals = data.permissions
        val grant = approvals[address]
        val mapping = data.assignments.firstOrNull { it.address == address }
        if (grant != null && (mapping == null || ControlPolicy.compatible(mapping, groups.first()) != grant.kind)) {
            approvals = approvals - address
        }
        // An evicted observation must not silently unlock a future observation of the same address.
        if (data.groups.size == LearningEngine.MAX_GROUPS) {
            val oldest = data.groups.last().address
            if (oldest in approvals && groups.none { it.address == oldest }) approvals = approvals - oldest
        }
        data = data.copy(groups = groups, permissions = approvals)
    }

    fun approve(item: ControlItem, kind: ControlKind?): Boolean {
        if (data.active || data.loading) return false
        val current = ControlPolicy.current(data, item) ?: return false
        if (kind != null && (kind !in current.options || kind !in item.options)) return false
        val address = current.assignment.address
        val updated = if (kind == null) data.permissions - address
            else data.permissions + (address to Permission(current.gatewayKey, kind))
        data = data.copy(permissions = updated, error = null)
        return true
    }

    fun bind(room: HomeRoom, slot: RoomSlot, item: ControlItem?, gatewayKey: String): Boolean {
        if (data.active || data.loading || data.gateway?.controlKey() != gatewayKey) return false
        if (!room.climate && slot != RoomSlot.LIGHT) return false
        val remaining = data.bindings.filterNot { it.room == room && it.slot == slot }
        val updated = if (item == null) remaining else {
            val address = item.assignment.address
            if (item.gatewayKey != gatewayKey || remaining.any { it.address == address }) return false
            val assignment = data.assignments.singleOrNull { it.address == address } ?: return false
            val binding = RoomBinding(room, slot, address)
            if (assignment != item.assignment || !binding.matches(assignment)) return false
            remaining + binding
        }
        data = data.copy(bindings = updated, error = null)
        return true
    }

    fun tick(now: Long): Boolean {
        if (!data.active || now >= until) return false
        if (captureUntil != 0L && now >= captureUntil) finishCapture()
        data = data.copy(remainingSeconds = left(until, now), captureSeconds = left(captureUntil, now))
        return true
    }

    fun end(message: String) {
        finishCapture()
        data = data.copy(active = false, connected = false, remainingSeconds = 0, status = message)
    }

    fun save(item: Assignment) {
        if (data.loading) return
        val known = data.assignments.any { it.address == item.address } ||
            data.groups.any { it.address == item.address } || data.candidates.any { it.stats.address == item.address }
        if (!known) return error("Diese Gruppenadresse ist hier nicht mehr verfügbar.")
        if (item.room.isBlank() || item.name.isBlank()) return error("Bitte Raum und Namen angeben.")
        val cleaned = item.copy(room = item.room.trim().take(80), name = item.name.trim().take(80))
        val unchanged = data.assignments.singleOrNull { it.address == item.address } == cleaned
        data = data.copy(assignments = listOf(cleaned) + data.assignments.filterNot { it.address == item.address },
            permissions = if (unchanged) data.permissions else data.permissions - item.address,
            bindings = if (unchanged) data.bindings else data.bindings.filterNot { it.address == item.address },
            error = null)
    }

    fun remove(address: String) {
        data = data.copy(assignments = data.assignments.filterNot { it.address == address },
            bindings = data.bindings.filterNot { it.address == address },
            permissions = data.permissions - address, error = null)
    }

    fun clearObservations() {
        clearCapture()
        data = data.copy(groups = emptyList(), permissions = emptyMap())
    }

    private fun left(deadline: Long, now: Long) = ((deadline - now + 999L).coerceAtLeast(0L) / 1000).toInt()
}
