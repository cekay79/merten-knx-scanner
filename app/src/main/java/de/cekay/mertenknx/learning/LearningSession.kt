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
import de.cekay.mertenknx.control.supports
import de.cekay.mertenknx.control.withoutOrphanFeedback
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.KnxBusTelegram
import de.cekay.mertenknx.logging.BusLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class SessionMode(val durationSeconds: Int) {
    LIVE(86_400), PASSIVE(86_400), GUIDED(600)
}

data class Assignment(
    val address: String, val room: String, val name: String, val type: FunctionType,
    val profile: ThermostatProfile? = null
)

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
    val bindings: List<RoomBinding> = emptyList(),
    val thermostats: List<ThermostatCandidate> = emptyList(),
    internal val regulatorGroups: List<GroupStats> = emptyList()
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
    fun adoptThermostat(candidate: ThermostatCandidate, room: HomeRoom, actual: String?): Boolean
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

    private val detector = ThermostatDetector()
    private var observed = emptyList<GroupStats>()
    private fun resetDetector() {
        detector.reset()
        observed = emptyList()
        data = data.copy(thermostats = emptyList(), regulatorGroups = emptyList())
    }

    private val trace = BusLog()
    val logCounts = trace.counts

    fun busLogSnapshot() = trace.snapshot()

    fun mark(increase: Boolean, now: Long) {
        if (data.active && data.connected && !data.loading && now < until) trace.mark(increase)
    }

    fun clearTelegrams() {
        recent.value = emptyList()
        trace.clear()
        resetDetector()
    }

    fun select(device: DiscoveredKnxDevice) {
        if (data.active || restoring) return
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

    var restoring = false
        private set

    // The controller holds the same disk mutex used by load/flush. Block all editors and
    // controls via loading until the checked atomic write has completed.
    suspend fun restoreInventory(preview: RestorePreview, replace: Boolean, write: suspend (Inventory) -> Unit) {
        val next = preview.confirmed(data, replace)
        restoring = true
        data = data.copy(loading = true)
        try {
            write(next)
            clearCapture()
            resetDetector()
            loaded(next)
            storageError(null)
        } finally {
            restoring = false
            if (data.loading) data = data.copy(loading = false)
        }
    }

    fun storageError(message: String?) { data = data.copy(storageError = message) }

    fun error(message: String) { data = data.copy(error = message) }

    fun begin(mode: SessionMode, deadline: Long, now: Long) {
        check(data.gateway != null && !data.active)
        // The last result stays available after Stop, but belongs to the previous session.
        clearCapture()
        resetDetector()
        until = deadline
        data = data.copy(active = true, mode = mode, connected = false,
            status = "Verbinde mit KNX-Gateway …", remainingSeconds = left(until, now), error = null)
    }

    fun connection(message: String, connected: Boolean) {
        if (!data.active) return
        if (!connected && data.connected) resetDetector()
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
        detector.accept(tg, now)
        val collecting = data.mode == SessionMode.PASSIVE || captureUntil != 0L
        val lightReport = data.bindings.any {
            it.slot == RoomSlot.FEEDBACK && it.address == tg.destinationAddress
        }
        if (collecting || lightReport || data.assignments.any {
                (it.type == FunctionType.TEMPERATURE && tg.destinationAddress == it.address) ||
                    (it.profile != null && (tg.destinationAddress == it.address || tg.destinationAddress == it.profile.target))
            }) observe(tg)
        // Retain session-local evidence even in Live mode, without persisting unrelated traffic.
        if (data.mode != SessionMode.PASSIVE) observed = LearningEngine.observe(observed, tg)
        val found = detector.candidates
        if (found != data.thermostats || found.isNotEmpty() && data.regulatorGroups !== observed) {
            data = data.copy(thermostats = found, regulatorGroups = if (found.isEmpty()) emptyList() else observed)
        }
    }

    // During control only update already mapped addresses. Never infer a new permission.
    fun observeMapped(tg: KnxBusTelegram, lightWrite: Int? = null) {
        if (!data.active && !data.loading && data.assignments.any { it.address == tg.destinationAddress }) {
            observe(tg, lightWrite)
        }
    }

    // Reconcile a reply that raced the confirmation or a previous conflict.
    // Never count a telegram twice or fabricate an observation at confirmation time.
    fun compareLightReply(report: GroupStats, value: Int) {
        if (data.active || data.loading || !report.inlineValue || report.mixedEncoding ||
            report.maxInline !in 0..1 || value !in 0..1 || data.groups.none { it === report }) return
        val conflict = value.takeIf { it != report.payload.single() }
        if (conflict != report.conflictingSwitch) data = data.copy(groups = data.groups.map {
            if (it === report) it.copy(conflictingSwitch = conflict) else it
        })
    }

    // An incompatible response must not replace the last valid measurement, but neither
    // may an old approval survive conflicting evidence on a command or its paired target.
    fun rejectResponse(address: String): Boolean {
        if (data.active || data.loading) return false
        val affected = data.assignments.filter { it.address == address || it.profile?.target == address }
            .map { it.address }.toSet()
        if (affected.none { it in data.permissions }) return false
        data = data.copy(permissions = data.permissions - affected)
        return true
    }

    private fun observe(tg: KnxBusTelegram, lightWrite: Int? = null) {
        val groups = LearningEngine.observe(data.groups, tg, lightWrite)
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
        // The two parts of a change can arrive in either order. Block while incoherent,
        // but revoke permanently on loss, a foreign source or an invalid feedback format.
        for (shift in data.assignments) {
            val profile = shift.profile ?: continue
            if (shift.address !in approvals) continue
            val target = groups.singleOrNull { it.address == profile.target }
            if (target == null || target.lastSource != profile.source || target.halfDegrees(160..280) == null ||
                groups.none { it.address == shift.address }) approvals = approvals - shift.address
        }
        val target = mapping?.profile?.target
        val updated = if (target != null) groups.map {
            if (it.address == target && it.confirmedShift != null) it.copy(confirmedShift = null) else it
        } else groups
        data = data.copy(groups = updated, permissions = approvals)
    }

    // Some regulators reply with the new target only. Keep the corroborated shift
    // separate from the last observed offset. An independent offset update wins.
    fun confirmShift(item: ControlItem, value: Int, report: GroupStats, priorOffset: GroupStats?) {
        val profile = item.assignment.profile ?: return
        val address = item.assignment.address
        if (data.active || data.loading || data.gateway?.controlKey() != item.gatewayKey ||
            data.permissions[address]?.kind != ControlKind.OFFSET || item.assignment !in data.assignments ||
            report.address != profile.target || report.lastSource != profile.source ||
            report.halfDegrees(160..280) != profile.base + value || value !in -30..30 || value % 5 != 0 ||
            data.groups.singleOrNull { it.address == address } !== priorOffset ||
            data.groups.none { it === report }) return
        data = data.copy(groups = data.groups.map {
            if (it === report) it.copy(confirmedShift = value) else it
        })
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
        if (!room.supports(slot)) return false
        if (slot == RoomSlot.OFFSET || slot == RoomSlot.TARGET &&
            data.bindings.any { it.room == room && it.slot == RoomSlot.OFFSET }) return false
        val others = data.bindings.filterNot { it.room == room && it.slot == slot }
        if (item != null && others.any { it.address == item.assignment.address }) return false
        // Replacing a light also detaches its return channel, never silently reusing it.
        val remaining = if (slot == RoomSlot.LIGHT &&
            data.bindings.none { it.room == room && it.slot == slot && it.address == item?.assignment?.address }
        ) others.filterNot { it.room == room && it.slot == RoomSlot.FEEDBACK } else others
        val updated = if (item == null) remaining else {
            val address = item.assignment.address
            if (item.gatewayKey != gatewayKey) return false
            val assignment = data.assignments.singleOrNull { it.address == address } ?: return false
            val binding = RoomBinding(room, slot, address)
            if (assignment != item.assignment || !binding.matches(assignment)) return false
            if (slot == RoomSlot.FEEDBACK) {
                if (remaining.none { it.room == room && it.slot == RoomSlot.LIGHT } ||
                    address in data.permissions || ControlPolicy.current(data, item)?.binary != true
                ) return false
            }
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

    fun adoptThermostat(candidate: ThermostatCandidate, room: HomeRoom, actual: String?): Boolean {
        data = data.adopted(candidate, room, actual)
        return data.error == null
    }

    fun save(item: Assignment) {
        if (data.loading) return
        if (item.type == FunctionType.OFFSET || item.profile != null ||
            data.assignments.any { it.profile != null && (it.address == item.address || it.profile.target == item.address) }
        ) return error("Bitte zuerst die Sollwertverschiebung unter Lernen entfernen.")
        val known = data.assignments.any { it.address == item.address } ||
            data.groups.any { it.address == item.address } || data.candidates.any { it.stats.address == item.address }
        if (!known) return error("Diese Gruppenadresse ist hier nicht mehr verfügbar.")
        if (item.room.isBlank() || item.name.isBlank()) return error("Bitte Raum und Namen angeben.")
        val cleaned = item.copy(room = item.room.trim().take(80), name = item.name.trim().take(80))
        val unchanged = data.assignments.singleOrNull { it.address == item.address } == cleaned
        data = data.copy(assignments = listOf(cleaned) + data.assignments.filterNot { it.address == item.address },
            permissions = if (unchanged) data.permissions else data.permissions - item.address,
            bindings = if (unchanged) data.bindings else
                data.bindings.filterNot { it.address == item.address }.withoutOrphanFeedback(),
            error = null)
    }

    fun remove(address: String) {
        if (data.loading) return
        if (data.assignments.any { it.profile?.target == address }) {
            return error("Bitte zuerst die Sollwertverschiebung unter Lernen entfernen.")
        }
        data = data.copy(assignments = data.assignments.filterNot { it.address == address },
            bindings = data.bindings.filterNot { it.address == address }.withoutOrphanFeedback(),
            permissions = data.permissions - address, error = null)
    }

    fun clearObservations() {
        if (data.loading) return
        resetDetector()
        clearCapture()
        data = data.copy(groups = emptyList(), permissions = emptyMap())
    }

    private fun left(deadline: Long, now: Long) = ((deadline - now + 999L).coerceAtLeast(0L) / 1000).toInt()
}
