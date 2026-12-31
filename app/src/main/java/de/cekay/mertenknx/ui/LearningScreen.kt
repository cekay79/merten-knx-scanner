package de.cekay.mertenknx.ui

import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import de.cekay.mertenknx.control.HomeRoom
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.learning.*
import java.util.Locale

@Composable
fun LearningScreen(
    modifier: Modifier,
    devices: List<DiscoveredKnxDevice>,
    state: LearningState,
    actions: LearningActions,
    onBackup: (() -> Unit)? = null
) {
    val gatewayId = state.gateway?.id
    val context = LocalContext.current
    val list = rememberLazyListState()
    var query by rememberSaveable(gatewayId) { mutableStateOf("") }
    var mappedOnly by rememberSaveable(gatewayId) { mutableStateOf(false) }
    // Only the address and editor source are needed to reopen the form after rotation.
    var editingAddress by rememberSaveable(gatewayId) { mutableStateOf<String?>(null) }
    var useDraft by rememberSaveable(gatewayId) { mutableStateOf(false) }
    fun edit(address: String, fromDraft: Boolean = false) {
        useDraft = fromDraft
        editingAddress = address
    }
    var removing by remember(gatewayId) { mutableStateOf<Assignment?>(null) }
    var clearing by remember(gatewayId) { mutableStateOf(false) }
    var settingUp by remember(gatewayId, state.active) { mutableStateOf<ThermostatCandidate?>(null) }
    val observed = remember(state.groups) { state.groups.associateBy { it.address } }
    val assigned = remember(state.assignments) { state.assignments.associateBy { it.address } }
    val pairedTargets = remember(state.assignments) { state.assignments.mapNotNull { it.profile?.target }.toSet() }
    // A named address survives clearing the statistics. Keep it editable even without fresh traffic.
    val addresses = remember(observed, assigned, query, mappedOnly) {
        val term = query.trim()
        // Traffic updates move observed addresses to the top of the engine list. Keep tap targets stable.
        (assigned.keys + observed.keys.sorted()).filter { address ->
            val item = assigned[address]
            (!mappedOnly || item != null) && (address.contains(term) || item != null &&
                listOf(item.room, item.name, item.type.label).any { it.contains(term, ignoreCase = true) })
        }
    }
    val draft = state.draft
    val capturing = state.captureSeconds > 0
    val review = draft != null && !capturing
    val canCapture = !state.loading && state.active && state.connected && state.remainingSeconds > 30 && !capturing
    LaunchedEffect(gatewayId, capturing, review) {
        if (capturing || review) list.scrollToItem(0)
    }

    LazyColumn(
        modifier = modifier.fillMaxSize().imePadding().testTag("learning.list"),
        state = list,
        contentPadding = PaddingValues(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item("session") {
            LearningPanel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Lernen", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    Text("Nur lesen · lokal", color = MaterialTheme.colorScheme.primary)
                }
                if (!state.active && devices.isNotEmpty()) {
                    OptionPicker(
                        label = state.gateway?.description() ?: "KNX-Schnittstelle wählen",
                        options = devices, describe = { it.description() }, select = actions::select
                    )
                } else {
                    Text(state.gateway?.description() ?: "Suche zuerst unter „Anlagen“ eine KNX-Schnittstelle.")
                }
                if (state.status.isNotBlank()) Hint(state.status)
                state.storageError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

                when {
                    state.loading && !state.active -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    state.active -> {
                        SessionClock(state)
                        if (capturing) {
                            Text(
                                "Jetzt den Taster betätigen · noch ${state.captureSeconds} s",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                            draft?.let { Text(it.description()) }
                            Text("Betätige nur diesen Taster, möglichst zweimal.")
                            Hint("Passende Adressen bisher · ${state.candidates.size}")
                            LinearProgressIndicator(
                                progress = { (30 - state.captureSeconds).coerceIn(0, 30) / 30f },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(onClick = actions::finishCapture, modifier = Modifier.fillMaxWidth()) {
                                Text("Jetzt auswerten")
                            }
                        } else if (!review) {
                            Hint(when {
                                state.loading -> "Lade lokale Daten …"
                                !state.connected -> "Bitte warten, bis die Verbindung steht."
                                !canCapture -> "Für weitere 30 Sekunden bitte eine neue Sitzung starten."
                                state.mode == SessionMode.LIVE -> "Die Reglererkennung läuft automatisch. Für einzelne Taster den 30-Sekunden-Test starten."
                                else -> "Raum und Funktion eintragen, dann 30 Sekunden lang einen Taster testen."
                            })
                            Button(
                                onClick = { edit("") },
                                enabled = canCapture, modifier = Modifier.fillMaxWidth()
                            ) { Text("Taster vorbereiten") }
                        }
                        OutlinedButton(onClick = actions::stop, modifier = Modifier.fillMaxWidth()) {
                            Text("Sitzung beenden")
                        }
                    }
                    state.gateway != null -> {
                        Hint("„24 h mithören“ startet passives Lernen. Du kannst jederzeit beenden. Geführte Tastertests dauern je 30 Sekunden.")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { actions.start(SessionMode.PASSIVE) },
                                modifier = Modifier.weight(1f)
                            ) { Text("24 h mithören") }
                            FilledTonalButton(
                                onClick = { actions.start(SessionMode.GUIDED) },
                                modifier = Modifier.weight(1f)
                            ) { Text("Geführt lernen") }
                        }
                        Hint("Im Hintergrund läuft ein Dienst mit Benachrichtigung. Bleib im Heimnetz und lade das Handy bei längeren Sitzungen. Android kann die Aufnahme unterbrechen.")
                        TextButton(onClick = {
                            runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                                .onFailure {
                                    Toast.makeText(context, "Öffne die Akku-Einstellungen von Android.",
                                        Toast.LENGTH_SHORT).show()
                                }
                        }) { Text("Akku-Einstellungen öffnen") }
                    }
                    else -> Unit
                }
                if (state.gateway != null && !state.loading && !capturing && !review) {
                    if (state.thermostats.isEmpty()) {
                        Text("Raumregler erkennen", style = MaterialTheme.typography.titleSmall)
                        Hint((if (state.active) "" else "„24 h mithören“ starten. ") +
                            "Am Wandregler mindestens drei verschiedene Sollwerte einstellen. Jeweils kurz warten, dann auf den Ausgangswert zurückstellen. Die App erkennt passende Telegramme automatisch.")
                    } else {
                        Hint(if (state.active) "Regler erkannt · Ausgangswert wiederherstellen und Sitzung beenden. Dann den Raum auswählen."
                            else "Erkannte Regler vor dem Start der nächsten Sitzung zuordnen.")
                    }
                }
            }
        }

        items(state.thermostats, key = { "regulator/${it.source}/${it.target}/${it.offset}" }) { candidate ->
            LearningPanel {
                Text("Regler · ${candidate.source}", style = MaterialTheme.typography.titleMedium)
                ThermostatDetails(candidate)
                if (!state.active) {
                    FilledTonalButton(
                        onClick = { settingUp = candidate },
                        enabled = !state.loading && state.gateway != null,
                        modifier = Modifier.fillMaxWidth().testTag("thermostat.review.${candidate.source}")
                    ) { Text("Raum zuordnen") }
                }
            }
        }

        if (draft != null && review) {
            item("review") {
                LearningPanel {
                    Text(draft.description(), style = MaterialTheme.typography.titleMedium)
                    if (state.candidates.isEmpty()) {
                        Text("Keine passenden Telegramme. Prüfe die Verbindung und versuche es erneut.")
                    } else {
                        Text("Mögliche Gruppenadressen · ${state.candidates.size}")
                        Hint("Auch Rückmeldungen und andere Taster können hier auftauchen. Prüfe die Adresse vor dem Zuordnen.")
                    }
                    if (canCapture) {
                        Button(onClick = { edit("", fromDraft = true) }, modifier = Modifier.fillMaxWidth()) {
                            Text("Erneut vorbereiten")
                        }
                    }
                    TextButton(onClick = actions::clearCapture) { Text("Auswertung schließen") }
                }
            }
            itemsIndexed(state.candidates, key = { _, c -> "candidate/${c.stats.address}" }) { index, candidate ->
                val address = candidate.stats.address
                val proposal = draft.copy(address = address)
                val existing = assigned[address]
                LearningPanel {
                    Text("Vorschlag ${index + 1} · ${candidate.reason}",
                        color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.labelLarge)
                    AddressSummary(address, candidate.stats, existing, compact = true)
                    if (existing?.type == FunctionType.OFFSET || address in pairedTargets) {
                        Hint("Regler bereits zugeordnet. Zum Ändern zuerst die Sollwertverschiebung entfernen.")
                    } else if (existing == proposal) {
                        Text("Zugeordnet", color = MaterialTheme.colorScheme.primary)
                    } else {
                        FilledTonalButton(onClick = { edit(address, fromDraft = true) }) {
                            Text(if (existing == null) "Zuordnen" else "Zuordnung prüfen")
                        }
                    }
                }
            }
        }

        item("inventory") {
            LearningPanel {
                Text("Gruppenadressen", style = MaterialTheme.typography.titleMedium)
                Hint("${observed.size} beobachtet · ${assigned.size} zugeordnet · nur für diese Schnittstelle")
                if (onBackup != null) {
                    OutlinedButton(onClick = onBackup, enabled = state.gateway != null && !state.loading && !state.active,
                        modifier = Modifier.fillMaxWidth()) { Text("Sichern und wiederherstellen") }
                }
                if (state.loading) {
                    Hint("Lade lokale Daten …")
                } else if (assigned.isEmpty() && observed.isEmpty()) {
                    Text("Noch keine Adressen. Die App erkennt Gruppen, sobald ein Gerät einen Wert an sie sendet.")
                } else {
                    OutlinedTextField(
                        value = query, onValueChange = { query = it }, singleLine = true,
                        label = { Text("Adresse, Raum, Name oder Funktion") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    FilterChip(
                        selected = mappedOnly, onClick = { mappedOnly = !mappedOnly },
                        label = { Text("Nur zugeordnete Adressen") }
                    )
                    if (addresses.isEmpty()) Hint("Keine Treffer für diesen Filter.")
                    if (!state.active && observed.isNotEmpty()) {
                        TextButton(onClick = { clearing = true }) { Text("Beobachtungen löschen") }
                    }
                }
            }
        }
        items(addresses, key = { "address/$it" }) { address ->
            val stats = observed[address]
            val item = assigned[address]
            LearningPanel {
                AddressSummary(address, stats, item)
                if (address in pairedTargets) {
                    Hint("Zum Ändern zuerst die zugehörige Sollwertverschiebung entfernen.")
                } else Row(verticalAlignment = Alignment.CenterVertically) {
                    if (item?.type == FunctionType.OFFSET) {
                        Text("Zum Ändern den Regler erneut anlernen.", Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall)
                    } else {
                        FilledTonalButton(onClick = { edit(address) }) {
                            Text(if (item == null) "Zuordnen" else "Bearbeiten")
                        }
                    }
                    if (item != null) {
                        TextButton(onClick = { removing = item }) { Text("Entfernen") }
                    }
                }
            }
        }
    }

    settingUp?.takeIf { !state.active && !state.loading && it in state.thermostats }?.let { candidate ->
        ThermostatSetup(state, candidate, onDismiss = { settingUp = null }) { room, actual ->
            val saved = actions.adoptThermostat(candidate, room, actual)
            if (saved) {
                settingUp = null
                Toast.makeText(context, "${room.label} · Regler unter „Bedienen“ zugeordnet.", Toast.LENGTH_SHORT).show()
            }
            saved
        }
    }

    editingAddress?.takeUnless { assigned[it]?.type == FunctionType.OFFSET || it in pairedTargets }?.let { address ->
        val capture = address.isBlank()
        val initial = when {
            useDraft && draft != null -> draft.copy(address = address)
            capture -> Assignment("", "", "", FunctionType.LIGHT)
            else -> assigned[address] ?: Assignment(
                address, "", "", observed[address]?.suggestions?.firstOrNull { it != FunctionType.OFFSET } ?: FunctionType.OTHER
            )
        }
        AssignmentEditor(
            initial, assigned[address], enabled = !state.loading && (!capture || canCapture),
            onDismiss = { editingAddress = null },
            onSubmit = { item ->
                editingAddress = null
                if (capture) actions.capture(item.room, item.name, item.type) else actions.save(item)
            }
        )
    }
    removing?.takeUnless { it.address in pairedTargets }?.let { item ->
        ConfirmRemoval(
            "Zuordnung entfernen?", "${item.address} · ${item.description()}" +
                if (item.type == FunctionType.OFFSET) "\nDie Freigabe erlischt. Zum Einrichten der Verschiebung den Regler erneut anlernen." else "",
            onDismiss = { removing = null }, onConfirm = { actions.remove(item.address) }
        )
    }
    if (clearing) {
        ConfirmRemoval(
            "Beobachtungen löschen?",
            "Alle Beobachtungen und die letzte Auswertung dieser Schnittstelle werden gelöscht. Deine Zuordnungen bleiben erhalten. Die Freigaben zur Bedienung werden zurückgesetzt.",
            onDismiss = { clearing = false }, onConfirm = actions::clearObservations
        )
    }
}

@Composable
private fun ThermostatDetails(candidate: ThermostatCandidate) {
    val base = String.format(Locale.GERMANY, "%.1f °C", candidate.base / 10.0)
    Text("Basis $base · ${candidate.samples} passende Werte", color = MaterialTheme.colorScheme.primary)
    Hint("Solltemperatur ${candidate.target} · Verschiebung ${candidate.offset}" +
        (candidate.heat?.let { "\nVermuteter Heizstellwert $it · nur Anzeige" } ?: ""))
}

@Composable
private fun ThermostatSetup(
    state: LearningState,
    candidate: ThermostatCandidate,
    onDismiss: () -> Unit,
    onSave: (HomeRoom, String?) -> Boolean
) {
    val sensors = state.actualOptions(candidate)
    var room by remember(candidate) { mutableStateOf<HomeRoom?>(null) }
    var actual by remember(candidate) { mutableStateOf<String?>(null) }
    var rejected by remember(candidate) { mutableStateOf(false) }
    val available = actual == null || sensors.any { it.address == actual }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Regler ${candidate.source}") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ThermostatDetails(candidate)
                OptionPicker(room?.label ?: "Raum auswählen", HomeRoom.entries.filter { it.climate }, { it.label }) {
                    room = it
                    rejected = false
                }
                Text("Isttemperatur · optional", style = MaterialTheme.typography.titleSmall)
                if (sensors.isEmpty()) {
                    Hint("Kein Messwert erkannt. Du kannst ihn später unter „Bedienen“ verknüpfen.")
                } else {
                    Hint("Gleicher Absender. Wähle nur einen Messwert, den du am Regler geprüft hast.")
                    sensors.forEach { sensor ->
                        val selected = actual == sensor.address
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .testTag("thermostat.actual.${sensor.address}")
                            .toggleable(value = selected, role = Role.Checkbox) {
                                actual = if (it) sensor.address else null
                                rejected = false
                            }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(selected, onCheckedChange = null)
                            Spacer(Modifier.width(10.dp))
                            Text("${sensor.address} · ${sensor.valueLabel}")
                        }
                    }
                }
                Hint("Die Regleradressen bleiben nach der Zuordnung gesperrt. Prüfe vor der Freigabe, ob die Verschiebung als Befehl geeignet ist.")
                if (candidate.offset in state.permissions || candidate.target in state.permissions) {
                    Text("Bestehende Freigaben für diesen Regler werden zurückgesetzt.",
                        color = MaterialTheme.colorScheme.tertiary)
                }
                if (rejected || !available) {
                    Text(state.error ?: "Auswahl nicht mehr verfügbar. Bitte erneut prüfen.",
                        color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(enabled = room != null && available, modifier = Modifier.testTag("thermostat.apply"),
                onClick = { room?.let { rejected = !onSave(it, actual) } }) { Text("Zuordnen") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } }
    )
}

@Composable
private fun LearningPanel(content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp), content = content
        )
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun Assignment.description() = "$room · $name · ${type.label}"
private fun DiscoveredKnxDevice.description() = "$ipAddress · $friendlyName"

@Composable
private fun AddressSummary(address: String, stats: GroupStats?, item: Assignment?, compact: Boolean = false) {
    Text(address, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleLarge,
        color = MaterialTheme.colorScheme.primary)
    item?.let { Text(it.description(), style = MaterialTheme.typography.titleMedium) }
    if (stats != null) {
        val value = if (item?.type == FunctionType.OFFSET) {
            stats.halfDegrees(-30..30)?.let { String.format(Locale.GERMANY, "%.1f K", it / 10.0) }
                ?: "Verschiebung prüfen"
        } else stats.valueLabel
        Text("Letzter Wert · $value")
        Hint(stats.typeHint)
        if (!compact) Hint("Telegramme ${stats.count} · Schreibtelegramme ${stats.writes} · Änderungen ${stats.changes}")
        Hint("Zuletzt ${stats.lastSeen} von ${stats.lastSource}")
    }
}

@Composable
private fun SessionClock(state: LearningState) {
    val duration = state.mode.durationSeconds
    val left = state.remainingSeconds.coerceIn(0, duration)
    fun time(s: Int) = String.format(Locale.ROOT, "%02d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
    val mode = when (state.mode) {
        SessionMode.LIVE -> "Bus-Monitor"
        SessionMode.PASSIVE -> "Passives Lernen"
        SessionMode.GUIDED -> "Geführtes Lernen"
    }
    Text("$mode · noch ${time(left)}", style = MaterialTheme.typography.titleMedium)
    LinearProgressIndicator(progress = { 1f - left.toFloat() / duration }, modifier = Modifier.fillMaxWidth())
    Hint("Verstrichen ${time(duration - left)}")
}

@Composable
private fun <T> OptionPicker(label: String, options: List<T>, describe: (T) -> String, select: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            Text(label, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(" ▾")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(describe(option)) },
                    onClick = { expanded = false; select(option) }
                )
            }
        }
    }
}

@Composable
private fun AssignmentEditor(
    initial: Assignment, existing: Assignment?, enabled: Boolean,
    onDismiss: () -> Unit, onSubmit: (Assignment) -> Unit
) {
    var room by rememberSaveable { mutableStateOf(initial.room) }
    var name by rememberSaveable { mutableStateOf(initial.name) }
    var type by rememberSaveable { mutableStateOf(initial.type) }
    val capture = initial.address.isBlank()
    val item = Assignment(initial.address, room.trim(), name.trim(), type)
    val replace = existing != null && existing != item
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (capture) "Taster vorbereiten" else "Adresse ${initial.address}") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(room, { room = it.take(80) }, label = { Text("Raum") },
                    placeholder = { Text("Wohnzimmer") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(name, { name = it.take(80) }, label = { Text("Name") },
                    placeholder = { Text("Deckenlicht") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OptionPicker("Funktion · ${type.label}", FunctionType.entries.filterNot { it == FunctionType.OFFSET },
                    { it.label }) { type = it }
                when {
                    !enabled -> Text("Bitte starte eine neue Sitzung.", color = MaterialTheme.colorScheme.error)
                    capture -> Text("Nach dem Start hast du 30 Sekunden. Betätige nur diesen Taster.")
                    replace -> Text("Ersetzt „${existing?.description()}“ und hebt die Freigabe zur Bedienung auf.", color = MaterialTheme.colorScheme.tertiary)
                    else -> Hint("Die Zuordnung wird nur auf diesem Gerät gespeichert.")
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSubmit(item) },
                enabled = enabled && item.room.isNotBlank() && item.name.isNotBlank() && item != existing
            ) { Text(if (capture) "30 s starten" else if (replace) "Ersetzen" else "Speichern") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } }
    )
}

@Composable
private fun ConfirmRemoval(title: String, message: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) }, text = { Text(message) },
        confirmButton = {
            TextButton(onClick = { onDismiss(); onConfirm() }) {
                Text("Löschen", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } }
    )
}
