package de.cekay.mertenknx.control

import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.KnxProtocolParser
import de.cekay.mertenknx.learning.Assignment
import de.cekay.mertenknx.learning.FunctionType
import de.cekay.mertenknx.learning.GroupStats
import de.cekay.mertenknx.learning.LearningState
import de.cekay.mertenknx.learning.checkedBase
import de.cekay.mertenknx.learning.halfDegrees
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

val ControlKind.label: String get() = when (this) {
    ControlKind.SWITCH -> "Licht ein/aus · DPT 1.001"
    ControlKind.DIM_REL -> "Dimmschritt · DPT 3.007"
    ControlKind.LEVEL -> "Helligkeit · DPT 5.001"
    ControlKind.MOVE -> "Rollladen auf/ab · DPT 1.008"
    ControlKind.STOP -> "Stopp/Schritt · DPT 1.007"
    ControlKind.POSITION -> "Position · DPT 5.001"
    ControlKind.OFFSET -> "Sollwertverschiebung · DPT 9.002"
    ControlKind.SETPOINT -> "Absoluter Sollwert · DPT 9.001"
}

data class Permission(val gatewayKey: String, val kind: ControlKind)

data class ControlItem(
    val assignment: Assignment,
    val options: List<ControlKind>,
    val approved: ControlKind?,
    val value: String?,
    val seen: String?,
    val hint: String?,
    val current: Int?,
    val gatewayKey: String,
    val base: Int? = null,
    val temperatureReceivedAtMs: Long? = null,
    val binary: Boolean = false,
    val conflictingSwitch: Int? = null,
    val lightSource: String? = null
)

data class ControlState(
    val gateway: DiscoveredKnxDevice? = null,
    val active: Boolean = false,
    val connected: Boolean = false,
    val blocked: Boolean = false,
    val loading: Boolean = false,
    val status: String = "",
    val busyAddress: String? = null,
    val message: String? = null,
    val items: List<ControlItem> = emptyList(),
    val bindings: List<RoomBinding> = emptyList(),
    // Session only. A null value means delivery was uncertain. Never mix with observed bus data.
    val lastCommands: Map<String, Int?> = emptyMap(),
    val sync: StatusSync = StatusSync()
)

interface ControlActions {
    fun select(device: DiscoveredKnxDevice)
    fun connect()
    fun disconnect()
    fun approve(item: ControlItem, kind: ControlKind?)
    fun send(item: ControlItem, value: Int)
}

internal interface DashboardActions : ControlActions {
    fun refresh() {}
    fun bind(room: HomeRoom, slot: RoomSlot, item: ControlItem?, gatewayKey: String): Boolean
    fun sendBound(room: HomeRoom, slot: RoomSlot, item: ControlItem, value: Int)
}

internal fun ControlState.linked(room: HomeRoom, slot: RoomSlot): ControlItem? {
    if (!room.supports(slot)) return null
    val binding = bindings.singleOrNull { it.room == room && it.slot == slot } ?: return null
    return items.singleOrNull {
        it.assignment.address == binding.address && it.assignment.type == slot.type &&
            it.gatewayKey == gateway?.controlKey()
    }
}

internal fun ControlState.displayed(item: ControlItem): Int? =
    lastCommands.getOrDefault(item.assignment.address, item.current)

internal fun DiscoveredKnxDevice.controlKey() =
    listOf(id, serialNumberHex.lowercase(), macAddress.lowercase()).joinToString("|")

/**
 * A group write does not prove that the destination is a command address.
 * Require both a compatible history and the user's explicit per-address approval.
 */
internal object ControlPolicy {
    // A one-bit response is enough to display a state. A write grant still requires write history.
    private fun GroupStats.isBinary(): Boolean = !mixedEncoding && inlineValue &&
        maxInline in 0..1 && payload.size == 1 && payload.first() in 0..1

    private fun temperature(stats: GroupStats): Double? {
        val bytes = stats.payload
        if (stats.inlineValue || bytes.size != 2 || stats.mixedEncoding) return null
        return KnxProtocolParser.decodeKnxFloat16(bytes[0].toByte(), bytes[1].toByte())
            .takeIf { it in -60.0..120.0 }
    }

    fun compatible(item: Assignment, stats: GroupStats?): ControlKind? {
        if (stats == null || stats.address != item.address || stats.mixedEncoding || stats.writes == 0) return null
        val binary = stats.isBinary()
        val percent = !stats.inlineValue && stats.payload.size == 1
        return when (item.type) {
            FunctionType.LIGHT -> if (binary) ControlKind.SWITCH else null
            FunctionType.SHUTTER -> if (binary) ControlKind.MOVE else null
            FunctionType.STOP -> if (binary) ControlKind.STOP else null
            FunctionType.POSITION -> if (percent) ControlKind.POSITION else null
            FunctionType.DIMMING -> when {
                percent -> ControlKind.LEVEL
                stats.inlineValue && stats.maxInline in 2..15 -> ControlKind.DIM_REL
                else -> null
            }
            FunctionType.SETPOINT -> temperature(stats)?.takeIf { it in 5.0..40.0 }?.let { ControlKind.SETPOINT }
            FunctionType.OFFSET -> if (item.profile?.validFor(item.address) == true &&
                stats.lastSource == item.profile.source && stats.halfDegrees(-30..30) != null
            ) ControlKind.OFFSET else null
            FunctionType.TEMPERATURE, FunctionType.HEAT, FunctionType.OTHER -> null
        }
    }

    fun items(state: LearningState): List<ControlItem> {
        val key = state.gateway?.controlKey() ?: return emptyList()
        if (state.loading) return emptyList()
        val byAddress = state.groups.associateBy { it.address }
        val lightFeedback = state.bindings.filter { it.slot == RoomSlot.FEEDBACK }.map { it.address }.toSet()
        val time = SimpleDateFormat("dd.MM. HH:mm:ss", Locale.GERMANY)
        return state.assignments.map { item ->
            val stats = byAddress[item.address]
            val base = if (item.type == FunctionType.OFFSET) state.checkedBase(item) else null
            val verified = item.profile?.target?.let { byAddress[it] }?.takeIf { base != null && it.confirmedShift != null }
            val binary = item.type == FunctionType.LIGHT && stats?.isBinary() == true
            val statusOnly = item.address in lightFeedback
            val conflict = if (binary && !statusOnly && state.bindings.feedbackFor(item.address) == null)
                stats?.conflictingSwitch else null
            val feedback = item.type == FunctionType.SETPOINT && state.assignments.any { it.profile?.target == item.address }
            val kind = when {
                statusOnly || feedback || item.type == FunctionType.OFFSET && base == null -> null
                else -> compatible(item, stats)
            }
            // Even while changes are arriving out of order, allow revoking a previous offset grant.
            val approved = state.permissions[item.address]?.takeIf {
                it.gatewayKey == key && (it.kind == kind ||
                    item.type == FunctionType.OFFSET && it.kind == ControlKind.OFFSET)
            }?.kind
            val hint = when {
                statusOnly -> "Licht-Rückmeldung · nur Anzeige"
                conflict != null -> "Widersprüchliche Leseantwort auf der Schaltadresse. Licht-Rückmeldung prüfen."
                feedback -> "Sollwertmeldung · über die Verschiebung regeln"
                item.type == FunctionType.HEAT -> "Stellwert · nur Anzeige"
                item.type == FunctionType.OFFSET && base == null ->
                    "Sollwert und Verschiebung passen nicht zur Basis. Am Regler prüfen und bei Bedarf neu lernen."
                verified != null -> "Verschiebung durch Sollwertmeldung bestätigt"
                item.type == FunctionType.TEMPERATURE -> "Messwert · nur Anzeige"
                item.type == FunctionType.OTHER -> "Keine eindeutige Bedienfunktion"
                stats == null -> "Erneut mit dem Wandtaster anlernen"
                stats.mixedEncoding -> "Unterschiedliche Datenformate · Zuordnung prüfen"
                stats.writes == 0 -> "Bisher nur Antworten empfangen"
                kind == null -> "Wert passt nicht zur Funktion · Zuordnung prüfen"
                else -> null
            }
            val temp = if (item.type in listOf(FunctionType.TEMPERATURE, FunctionType.SETPOINT))
                stats?.let(::temperature) else null
            val raw = stats?.payload?.singleOrNull()
            val current = when {
                item.type == FunctionType.LIGHT -> raw?.takeIf { binary }
                item.type == FunctionType.OFFSET -> verified?.confirmedShift ?: stats?.halfDegrees(-30..30)
                item.type == FunctionType.HEAT -> raw?.takeIf { stats?.inlineValue == false && !stats.mixedEncoding }
                    ?.let { (it * 100.0 / 255).roundToInt() }
                item.type == FunctionType.TEMPERATURE || item.type == FunctionType.SETPOINT ->
                    temp?.let { (it * 10).roundToInt() }
                kind == ControlKind.LEVEL || kind == ControlKind.POSITION ->
                    raw?.let { (it * 100.0 / 255).roundToInt() }
                else -> raw
            }
            val value = when {
                item.type == FunctionType.OFFSET -> current?.let { String.format(Locale.GERMANY, "%+.1f K", it / 10.0) }
                item.type == FunctionType.HEAT -> current?.let { "$it %" }
                temp != null -> String.format(Locale.GERMANY, "%.1f °C", temp)
                item.type == FunctionType.LIGHT -> current?.let { if (it == 1) "Ein" else "Aus" }
                kind == ControlKind.MOVE -> if (raw == 1) "Ab" else "Auf"
                kind == ControlKind.STOP -> "Stopp/Schritt"
                kind == ControlKind.LEVEL || kind == ControlKind.POSITION -> "$current %"
                kind == ControlKind.DIM_REL && raw != null -> when {
                    raw and 7 == 0 -> "Dimmstopp"
                    raw and 8 != 0 -> "Heller"
                    else -> "Dunkler"
                }
                else -> stats?.valueLabel
            }
            val isActual = item.type == FunctionType.TEMPERATURE
            val seenAtMs = (verified ?: stats)?.lastSeenMs?.takeIf {
                it > 0L && (current != null || !isActual && item.type != FunctionType.LIGHT)
            }
            ControlItem(item, listOfNotNull(kind), approved, value,
                seenAtMs?.let { time.format(Date(it)) }, hint, current, key, base,
                temperatureReceivedAtMs = if (isActual) seenAtMs else null, binary = binary,
                conflictingSwitch = conflict, lightSource = if (binary) stats?.lastSource else null)
        }
    }

    fun current(state: LearningState, displayed: ControlItem): ControlItem? =
        items(state).singleOrNull { it.gatewayKey == displayed.gatewayKey && it.assignment == displayed.assignment }

    fun command(state: LearningState, displayed: ControlItem, value: Int): ControlCommand? {
        if (state.active || state.loading) return null
        val fresh = current(state, displayed) ?: return null
        val kind = fresh.approved ?: return null
        if (displayed.approved != kind || kind !in fresh.options) return null
        if (kind == ControlKind.OFFSET) {
            val base = fresh.base ?: return null
            if (displayed.base != base || displayed.current != fresh.current || value !in -30..30 ||
                base + value !in 160..280 || fresh.current == value) return null
        }
        return ControlCommand(fresh.assignment.address, kind, value).takeIf(ControlCodec::isValid)
    }
}
