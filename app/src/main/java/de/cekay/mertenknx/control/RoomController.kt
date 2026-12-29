package de.cekay.mertenknx.control

import android.os.SystemClock
import de.cekay.mertenknx.knx.BusMonitorEvent
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.KnxBusTelegram
import de.cekay.mertenknx.knx.KnxControlLink
import de.cekay.mertenknx.knx.KnxControlResult
import de.cekay.mertenknx.learning.BusController
import de.cekay.mertenknx.learning.FunctionType
import de.cekay.mertenknx.learning.LearningState
import de.cekay.mertenknx.learning.halfDegrees
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Only the resumed control tab can hold a write-capable tunnel. The learning service
 * never receives a link or any command. All state changes are on the main dispatcher.
 */
internal class RoomController(
    private val bus: BusController,
    private val scope: CoroutineScope,
    private val open: (DiscoveredKnxDevice, KnxControlLink) -> Flow<BusMonitorEvent>
) : DashboardActions {
    private data class Connection(
        val device: DiscoveredKnxDevice? = null,
        val status: String = "",
        val connected: Boolean = false,
        val busy: String? = null,
        val feedback: String? = null,
        val commands: Map<String, Int?> = emptyMap(),
        val sync: StatusSync = StatusSync()
    )

    private var visible = false
    private var link: KnxControlLink? = null
    private var receiver: Job? = null
    private var synchronizer: Job? = null
    private var round: ReadRound? = null
    // Comparison only, never queued or replayed. Keep the last switch across read
    // rounds, including a GroupWrite echo that replaces the command marker.
    private val lightWrites = mutableMapOf<String, Int>()
    private var expiresAt = 0L
    private val connection = MutableStateFlow(Connection())
    private var current: Connection
        get() = connection.value
        set(value) { connection.value = value }

    // combine may queue a previous bus snapshot behind a newer connection
    // notification. Sample both current values together on the main dispatcher
    // so a completed send and the regulator reading always describe the same state.
    val state = combine(bus.state, connection) { _, _ ->
        val data = bus.state.value
        val session = current
        ControlState(
            gateway = data.gateway,
            active = session.device != null,
            connected = session.connected && sameGateway(data, session.device),
            blocked = data.active,
            loading = data.loading,
            status = if (data.active) "Eine Lesesitzung ist aktiv." else session.status,
            busyAddress = session.busy,
            message = listOfNotNull(data.storageError, session.feedback ?: data.error)
                .joinToString("\n").ifBlank { null },
            items = ControlPolicy.items(data),
            bindings = data.bindings,
            lastCommands = if (sameGateway(data, session.device)) session.commands else emptyMap(),
            sync = if (sameGateway(data, session.device)) session.sync else StatusSync()
        )
    }.stateIn(scope, SharingStarted.WhileSubscribed(), ControlState(loading = true))

    init {
        scope.launch {
            bus.state.collect { snapshot ->
                if (link != null && !sameGateway(snapshot, current.device)) {
                    close("Schnittstelle oder Sitzung geändert. Bitte neu verbinden.")
                }
            }
        }
    }

    private fun sameGateway(state: LearningState, device: DiscoveredKnxDevice?): Boolean {
        val gateway = state.gateway ?: return false
        return device != null && !state.active && !state.loading && gateway.ipAddress == device.ipAddress &&
            gateway.port == device.port && gateway.controlKey() == device.controlKey()
    }

    fun setVisible(resumed: Boolean) {
        visible = resumed
        if (!visible && link != null) close("Steuerung beim Verlassen getrennt.")
    }

    override fun select(device: DiscoveredKnxDevice) {
        if (link == null && !bus.state.value.active) {
            current = Connection()
            bus.select(device)
        }
    }

    override fun connect() {
        val device = bus.state.value.gateway ?: return
        if (!visible || link != null || !sameGateway(bus.state.value, device)) return
        val owner = KnxControlLink()
        link = owner
        expiresAt = SystemClock.elapsedRealtime() + 30 * 60_000L
        current = Connection(device, "Prüfe KNX-Schnittstelle …")
        receiver = scope.launch {
            val timeout = launch {
                delay(30 * 60_000L)
                if (link === owner) close("Steuerung nach 30 Minuten getrennt.")
            }
            try {
                open(device, owner).collect { event ->
                    if (link !== owner || !sameGateway(bus.state.value, device)) return@collect
                    when (event) {
                        is BusMonitorEvent.StatusChanged -> {
                            val start = event.isConnected && !current.connected
                            if (!event.isConnected) stopSync()
                            current = current.copy(status = event.statusText, connected = event.isConnected,
                                sync = if (event.isConnected) current.sync else StatusSync())
                            if (start) refresh()
                        }
                        is BusMonitorEvent.TelegramReceived -> receive(event.telegram)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (link === owner) current = current.copy(status = "Verbindung fehlgeschlagen.", connected = false)
            } finally {
                timeout.cancel()
                if (link === owner) {
                    val reason = if (current.connected) "Verbindung getrennt. Bitte neu verbinden." else current.status
                    close(reason)
                }
            }
        }
    }

    private fun receive(telegram: KnxBusTelegram) {
        val address = telegram.destinationAddress
        val scan = round
        if (telegram.apciType == "GroupResponse" && scan?.target(address)?.accepts(telegram) == false) {
            lightWrites.remove(address)
            val revoked = bus.session.rejectResponse(address)
            current = current.copy(
                commands = current.commands - address,
                sync = current.sync.copy(fresh = current.sync.fresh - address, answered = current.sync.answered - address),
                feedback = if (revoked) "$address · Antwort passt nicht zur Zuordnung. Schreibfreigabe widerrufen."
                    else current.feedback
            )
            if (revoked) bus.flush()
            return
        }
        val before = bus.state.value
        val target = scan?.target(address)
        val switch = target?.type == FunctionType.LIGHT && target.accepts(telegram) &&
            before.bindings.none { it.slot == RoomSlot.FEEDBACK && it.address == address }
        bus.session.observeMapped(telegram, if (switch) lightWrites[address] else null)
        val after = bus.state.value
        if (before.groups === after.groups) return
        if (telegram.apciType == "GroupWrite") {
            if (switch) lightWrites[address] = telegram.payload.single() else lightWrites.remove(address)
        }
        current = current.copy(
            commands = current.commands - address,
            sync = scan?.received(current.sync, telegram, SystemClock.elapsedRealtime()) ?: current.sync
        )
        if (before.permissions !== after.permissions) bus.flush()
    }

    private fun stopSync() {
        round = null
        synchronizer?.cancel()
        synchronizer = null
    }

    /** Only the explicitly opened control tunnel can originate reads. No write can queue behind a read. */
    override fun refresh() {
        val owner = link ?: return
        if (!visible || !current.connected || current.busy != null || current.sync.running ||
            !sameGateway(bus.state.value, current.device)) return
        val snapshot = bus.state.value
        val scan = ReadRound(snapshot.readTargets())
        round = scan
        current = current.copy(sync = scan.initial)
        if (!scan.initial.running) return
        synchronizer = scope.launch {
            for ((index, address) in scan.initial.addresses.withIndex()) {
                if (index > 0) delay(ReadRound.SPACING_MS)
                if (link !== owner || round !== scan) return@launch
                val data = bus.state.value
                if (!visible || !current.connected || owner.isClosed || SystemClock.elapsedRealtime() >= expiresAt ||
                    !sameGateway(data, current.device) || snapshot.assignments !== data.assignments ||
                    snapshot.bindings !== data.bindings) {
                    close("Statusabfrage beendet. Bitte neu verbinden.")
                    return@launch
                }
                // A fast device may answer before the tunnel ACK. Register before dispatch.
                scan.requested(address, SystemClock.elapsedRealtime())
                val result = owner.read(address)
                if (link !== owner || round !== scan) return@launch
                if (result != KnxControlResult.READ_ACKNOWLEDGED) {
                    close("Gateway hat die Leseanfrage für $address nicht bestätigt. Bitte neu verbinden.")
                    return@launch
                }
                current = current.copy(sync = current.sync.copy(sent = index + 1))
            }
            // Overlapping reply windows: silent sensors add just one final wait to the batch.
            withTimeoutOrNull(ReadRound.RESPONSE_MS) {
                connection.first { it.sync.answered.size == scan.initial.addresses.size }
            }
            if (link === owner && round === scan) {
                current = current.copy(sync = current.sync.copy(running = false))
                bus.flush()
            }
        }
    }

    private fun close(reason: String) {
        val old = link
        link = null
        lightWrites.clear()
        stopSync()
        old?.close()
        receiver?.cancel()
        receiver = null
        val notice = if (current.busy != null) "Übertragung unklar. Zustand vor erneutem Senden prüfen."
            else current.feedback
        current = Connection(status = reason, feedback = notice)
        bus.flush()
    }

    override fun disconnect() = close("Steuerung getrennt.")

    override fun approve(item: ControlItem, kind: ControlKind?) {
        if (!visible || current.busy != null || current.sync.running) return
        val message = when {
            !bus.session.approve(item, kind) -> "Zuordnung hat sich geändert. Bitte erneut prüfen."
            kind == null -> "Freigabe für ${item.assignment.address} widerrufen."
            else -> "${item.assignment.address} freigegeben. Es wurde kein Befehl gesendet."
        }
        bus.flush()
        lightWrites.remove(item.assignment.address)
        current = current.copy(feedback = message, commands = current.commands - item.assignment.address)
    }

    override fun bind(room: HomeRoom, slot: RoomSlot, item: ControlItem?, gatewayKey: String): Boolean {
        if (!visible || current.busy != null || current.sync.running ||
            !bus.session.bind(room, slot, item, gatewayKey)) return false
        if (current.connected) {
            // A rebind changes which group supplies feedback. Rebuild the listener, without
            // sending anything or treating an old command value as new feedback.
            val next = ReadRound(bus.state.value.readTargets())
            round = next
            val addresses = next.initial.addresses
            val previous = current.sync
            val keep = previous.addresses.intersect(addresses.toSet())
            lightWrites.keys.retainAll(keep)
            current = current.copy(sync = StatusSync(addresses, sent = keep.size,
                answered = previous.answered.intersect(keep), fresh = previous.fresh.intersect(keep)),
                commands = current.commands.filterKeys { it in keep })
        }
        bus.flush()
        return true
    }

    override fun sendBound(room: HomeRoom, slot: RoomSlot, item: ControlItem, value: Int) {
        val data = bus.state.value
        if (slot == RoomSlot.ACTUAL || slot == RoomSlot.HEAT || slot == RoomSlot.FEEDBACK || !room.supports(slot) ||
            item.assignment.type != slot.type ||
            data.bindings.singleOrNull { it.room == room && it.slot == slot }?.address != item.assignment.address
        ) return
        send(item, value)
    }

    override fun send(item: ControlItem, value: Int) {
        val owner = link ?: return
        if (!visible || !current.connected || current.busy != null || current.sync.running) return
        if (owner.isClosed || SystemClock.elapsedRealtime() >= expiresAt ||
            !sameGateway(bus.state.value, current.device)) {
            close("Verbindung abgelaufen. Bitte erneut verbinden.")
            return
        }
        // Re-evaluate the exact room, mapping, payload and permission at the moment of the tap.
        val command = ControlPolicy.command(bus.state.value, item, value)
        if (command == null) {
            current = current.copy(feedback = "Nicht gesendet. Zuordnung, Wert und Freigabe prüfen.")
            return
        }
        val before = bus.state.value
        val observed = before.groups.firstOrNull { it.address == command.address }
        val status = before.bindings.feedbackFor(command.address)
        // Do this before dispatch. A true feedback indication can race ahead of the write ACK.
        current = current.copy(busy = command.address, feedback = null,
            sync = current.sync.copy(fresh = current.sync.fresh - (status ?: command.address)))
        scope.launch {
            val result = try {
                owner.send(command)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                owner.close()
                KnxControlResult.UNKNOWN
            }
            if (link !== owner) return@launch
            val message = if (command.kind == ControlKind.OFFSET && result == KnxControlResult.CONFIRMED)
                awaitTarget(owner, item, command.value, before) else result.message
            if (link === owner) {
                // Some tunnels never echo our own writes as bus observations. Preserve only a
                // separately labelled command baseline. A real indication always takes priority.
                var commands = current.commands
                val latest = bus.state.value.groups.firstOrNull { it.address == command.address }
                if (status == null && command.kind == ControlKind.SWITCH && observed != null &&
                    latest != null && latest.writes == observed.writes) {
                    if (result == KnxControlResult.CONFIRMED) {
                        lightWrites[command.address] = command.value
                        // Never create a conflict from a pre-tap reading. A new
                        // explicit switch can also supersede an earlier conflict.
                        if (latest.count > observed.count || latest.conflictingSwitch != null)
                            bus.session.compareLightReply(latest, command.value)
                    } else if (result == KnxControlResult.UNKNOWN) lightWrites.remove(command.address)
                }
                if (status == null && command.kind in listOf(ControlKind.SWITCH, ControlKind.SETPOINT) &&
                    observed === latest) {
                    commands = when (result) {
                        KnxControlResult.CONFIRMED -> commands + (command.address to command.value)
                        KnxControlResult.UNKNOWN -> commands + (command.address to null)
                        else -> commands
                    }
                }
                current = current.copy(busy = null, commands = commands,
                    feedback = "${command.address} · $message")
                if (owner.isClosed) close("Steuerung getrennt. Bitte erneut verbinden.")
            }
        }
    }

    // A tunnel confirmation proves delivery only. The regulator can emit the
    // target even before the tunnel ACK. Match a new report against the pre-tap state.
    private suspend fun awaitTarget(
        owner: KnxControlLink, item: ControlItem, value: Int, before: LearningState
    ): String {
        val profile = requireNotNull(item.assignment.profile)
        // An update to the offset can invalidate derived metadata on a target.
        // Only a higher telegram count establishes that a fresh reading arrived.
        val previous = before.groups.single { it.address == profile.target }.count
        val state = withTimeoutOrNull(3_000L) {
            bus.state.first { snapshot ->
                link !== owner || !sameGateway(snapshot, current.device) || snapshot.groups.any {
                    it.address == profile.target && it.count > previous && it.lastSource == profile.source &&
                        it.halfDegrees(160..280) != null
                }
            }
        }
        if (link !== owner || state == null || !sameGateway(state, current.device)) {
            return "Keine Sollwertmeldung nach 3 s. Am Wandregler prüfen. Keine Wiederholung."
        }
        val report = state.groups.single { it.address == profile.target }
        val actual = requireNotNull(report.halfDegrees(160..280))
        val label = String.format(Locale.GERMANY, "%.1f °C", actual / 10.0)
        if (actual != profile.base + value) return "Abweichender Sollwert gemeldet · $label. Betriebsart prüfen."
        bus.session.confirmShift(item, value, report, before.groups.singleOrNull { it.address == item.assignment.address })
        bus.flush()
        return "Sollwert $label vom Regler gemeldet."
    }
}
