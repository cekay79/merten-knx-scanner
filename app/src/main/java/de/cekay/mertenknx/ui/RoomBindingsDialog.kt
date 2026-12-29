package de.cekay.mertenknx.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import de.cekay.mertenknx.control.*
import java.util.Locale

@Composable
internal fun RoomBindingsDialog(
    room: HomeRoom,
    initialSlot: RoomSlot?,
    state: ControlState,
    onBind: (RoomSlot, ControlItem?) -> Boolean,
    onReview: (ControlItem) -> Unit,
    onLearn: () -> Unit,
    onDismiss: () -> Unit
) {
    val current = state.bindings.filter { it.room == room }.associateBy { it.slot }
    val paired = RoomSlot.OFFSET in current
    fun pairedRole(role: RoomSlot) = paired && (role == RoomSlot.OFFSET || role == RoomSlot.TARGET)
    val shared = room == HomeRoom.LIVING || room == HomeRoom.KITCHEN
    fun climateOwner(role: RoomSlot) = state.climateRoom(HomeRoom.LIVING, role)
    // Keep old assignments accessible in both rooms, without offering a second empty control.
    fun show(role: RoomSlot) = !shared || role in current || climateOwner(role) == room
    val slots = buildList {
        add(RoomSlot.LIGHT)
        if (RoomSlot.LIGHT in current) add(RoomSlot.FEEDBACK)
        if (room.climate) {
            if (show(RoomSlot.ACTUAL)) add(RoomSlot.ACTUAL)
            if (show(RoomSlot.TARGET)) add(RoomSlot.TARGET)
            if (paired) add(RoomSlot.OFFSET)
            if (show(RoomSlot.HEAT)) add(RoomSlot.HEAT)
        }
    }
    val gateway = state.gateway?.controlKey()
    var picker by rememberSaveable(room, initialSlot, gateway) {
        mutableStateOf(initialSlot?.takeIf { it in slots })
    }
    val slot = picker?.takeIf { it in slots && !pairedRole(it) }
    var stale by remember(room, slot, gateway) { mutableStateOf(false) }
    val enabled = !state.loading && !state.blocked && state.busyAddress == null && !state.sync.running

    fun bind(role: RoomSlot, item: ControlItem?) {
        if (!enabled || pairedRole(role)) return
        stale = !onBind(role, item)
        if (!stale) picker = null
    }

    Dialog(
        onDismissRequest = { if (slot == null) onDismiss() else picker = null },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.padding(12.dp).widthIn(max = 480.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).semantics { heading() }) {
                        Text(room.label, style = MaterialTheme.typography.titleLarge)
                        Text(slot?.label ?: "Gruppenadressen", style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.secondary)
                    }
                    TextButton(onClick = onDismiss, modifier = Modifier.testTag("binding.done")) {
                        Text("Fertig")
                    }
                }
                val notice = when {
                    state.blocked -> "Beende zuerst die laufende Lesesitzung."
                    state.sync.running -> "Die App liest gerade den Status aus."
                    state.busyAddress != null -> "Warte auf die Bestätigung des Gateways."
                    stale -> "Die Zuordnung hat sich geändert. Prüfe die Auswahl und versuche es erneut."
                    else -> null
                }
                if (notice != null) {
                    Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(10.dp))
                when {
                    state.loading -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    slot == null -> {
                        Column(
                            modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (shared) {
                                val actual = climateOwner(RoomSlot.ACTUAL).label
                                val controller = climateOwner(RoomSlot.TARGET).label
                                BindingHint("Wohnzimmer und Küche teilen sich die Temperatur. " +
                                    "Istwert über $actual · Regler über $controller. Die Lichter bleiben getrennt.")
                            }
                            for (role in slots) {
                                val address = current[role]?.address
                                BindingSlot(role, address, state.linked(room, role), enabled, pairedRole(role),
                                    choose = { picker = role }, clear = { bind(role, null) }, review = onReview)
                                if (shared && role != RoomSlot.LIGHT && role != RoomSlot.FEEDBACK &&
                                    address != null && climateOwner(role) != room) {
                                    BindingHint("Gespeichert. In der Übersicht hat die Zuordnung für ${climateOwner(role).label} Vorrang.")
                                }
                                if (role == RoomSlot.LIGHT && RoomSlot.FEEDBACK in current)
                                    BindingHint("Beim Lösen oder Wechseln der Schaltadresse wird auch die Rückmeldung vom Raum gelöst.")
                            }
                            if (RoomSlot.TARGET in slots) {
                                BindingHint(if (paired)
                                    "Sollwert und Verschiebung gehören zusammen. Zum Ändern unter „Lernen“ zuerst die Verschiebung entfernen."
                                else "Einen Regler mit Sollwertverschiebung unter „Lernen“ erkennen und zuordnen.")
                            }
                            BindingHint(if (current.isEmpty())
                                "Wähle für jede Funktion eine unter „Lernen“ gespeicherte Adresse."
                            else "Lösen entfernt nur die Verknüpfung zum Raum. Die gelernte Adresse bleibt erhalten.")
                        }
                    }
                    else -> {
                        val feedback = slot == RoomSlot.FEEDBACK
                        val options = state.items.filter { it.assignment.type == slot.type &&
                            (!feedback || it.binary && it.approved == null && it.assignment.address != current[RoomSlot.LIGHT]?.address) }
                            .sortedWith(compareBy<ControlItem> {
                                !it.assignment.room.trim().equals(room.label.trim(), ignoreCase = true)
                            }.thenBy { it.assignment.name.lowercase(Locale.GERMAN) }.thenBy { it.assignment.address })
                        LazyColumn(
                            modifier = Modifier.weight(1f, fill = false),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            item {
                                if (feedback) {
                                    BindingHint("Optional für Aktoren mit eigener Statusadresse. Speichere die zweite Ein/Aus-Adresse unter „Lernen“ als „Licht schalten“ ohne Schreibfreigabe. Die App liest dort nur den Zustand.")
                                } else if (slot == RoomSlot.LIGHT && RoomSlot.FEEDBACK in current) {
                                    BindingHint("Wenn du die Schaltadresse änderst oder löst, wird auch die Rückmeldung vom Raum gelöst.")
                                }
                                BindingHint(when {
                                    feedback && options.isEmpty() -> "Keine zweite passende Adresse ohne Schreibfreigabe vorhanden."
                                    options.isEmpty() -> "Noch keine Adresse für „${slot.type.label}“. Speichere zuerst unter „Lernen“ eine passende Zuordnung."
                                    options.all { option -> state.bindings.any { it.address == option.assignment.address } } ->
                                        "Alle passenden Adressen sind verknüpft. Löse die gewünschte Adresse zuerst im bisherigen Raum."
                                    else -> "Tippe zum Verknüpfen auf eine Adresse. Dabei wird kein Befehl gesendet."
                                })
                            }
                            current[slot]?.let { existing ->
                                item {
                                    TextButton(
                                        onClick = { bind(slot, null) }, enabled = enabled,
                                        modifier = Modifier.testTag("binding.clear.$slot")
                                    ) { Text("Verknüpfung mit ${existing.address} lösen") }
                                }
                            }
                            items(options, key = { it.assignment.address }) { item ->
                                val address = item.assignment.address
                                val used = state.bindings.firstOrNull { it.address == address }
                                val available = used == null && enabled
                                Surface(shape = MaterialTheme.shapes.medium,
                                    color = MaterialTheme.colorScheme.surfaceVariant) {
                                    Column(Modifier.fillMaxWidth().testTag("binding.pick.$address")
                                        .clickable(enabled = available, role = Role.Button, onClickLabel = "Verknüpfen") {
                                            if (available) bind(slot, item)
                                        }.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        BindingDetails(item, slot)
                                        Text(when {
                                            used == null -> "Verknüpfen"
                                            used.room == room && used.slot == slot -> "Aktuelle Auswahl"
                                            else -> "Belegt · ${used.room.label} · ${used.slot.label}"
                                        }, style = MaterialTheme.typography.labelLarge,
                                            color = if (available) MaterialTheme.colorScheme.primary
                                                else MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    if (slot != null) {
                        TextButton(onClick = { picker = null }) { Text("Zurück") }
                    }
                    TextButton(onClick = {
                        onDismiss()
                        onLearn()
                    }) { Text("Lernen öffnen") }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BindingSlot(
    slot: RoomSlot,
    address: String?,
    item: ControlItem?,
    enabled: Boolean,
    paired: Boolean,
    choose: () -> Unit,
    clear: () -> Unit,
    review: (ControlItem) -> Unit
) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().testTag("binding.slot.$slot")
                .clickable(enabled = enabled && !paired, role = Role.Button, onClick = choose).heightIn(min = 48.dp)
                .padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(slot.label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    Text(if (paired) "Regler" else if (address == null) "Wählen" else "Ändern", style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.secondary)
                }
                if (item != null) BindingDetails(item, slot)
                else if (address != null) BindingHint("$address · Zuordnung nicht mehr verfügbar")
                else if (slot == RoomSlot.FEEDBACK) BindingHint("Optional · nur bei separater Statusadresse")
            }
            if (address != null) {
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    if (slot != RoomSlot.ACTUAL && slot != RoomSlot.HEAT && slot != RoomSlot.FEEDBACK && item != null &&
                        (item.approved != null || (item.options.isNotEmpty() && !(paired && slot == RoomSlot.TARGET)))) {
                        val label = if (item.approved == null) "Freigeben" else "Freigabe ändern"
                        TextButton(onClick = { review(item) }, enabled = enabled,
                            modifier = Modifier.testTag("binding.review.$slot")
                                .semantics { contentDescription = "${slot.label} · $label" }) {
                            Text(label)
                        }
                    }
                    if (!paired) TextButton(onClick = clear, enabled = enabled, modifier = Modifier.testTag("binding.clear.$slot")
                        .semantics { contentDescription = "Verknüpfung für ${slot.label} lösen" }) {
                        Text("Lösen")
                    }
                }
            }
        }
    }
}

@Composable
private fun BindingDetails(item: ControlItem, slot: RoomSlot) {
    val a = item.assignment
    Text("${a.room} · ${a.name} · ${a.address}", style = MaterialTheme.typography.bodyMedium)
    item.value?.let { value ->
        if (slot == RoomSlot.ACTUAL && item.current != null) {
            TemperatureReading("Bus · $value", item.temperatureReceivedAtMs,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            BindingHint(listOfNotNull("Bus · $value", item.seen).joinToString(" · "))
        }
    }
    BindingHint(when {
        slot == RoomSlot.FEEDBACK -> "Rückmeldung · nur Anzeige"
        slot == RoomSlot.ACTUAL -> "Messwert · nur Anzeige"
        slot == RoomSlot.HEAT -> "Stellwert · nur Anzeige"
        slot == RoomSlot.OFFSET && item.base == null -> item.hint ?: "Sollwert und Verschiebung prüfen"
        item.approved != null -> "Schreiben freigegeben"
        else -> item.hint ?: "Schreiben gesperrt"
    })
}

@Composable
private fun BindingHint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
