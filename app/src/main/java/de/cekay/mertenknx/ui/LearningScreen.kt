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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.learning.*
import java.util.Locale

@Composable
fun LearningScreen(
    modifier: Modifier,
    devices: List<DiscoveredKnxDevice>,
    state: LearningState,
    actions: LearningActions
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
    val observed = remember(state.groups) { state.groups.associateBy { it.address } }
    val assigned = remember(state.assignments) { state.assignments.associateBy { it.address } }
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
        modifier = modifier.fillMaxSize().imePadding(),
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
                                state.mode == SessionMode.LIVE -> "Im Bus-Monitor lernst du nur während des 30-Sekunden-Tests. Für passives Lernen zuerst diese Sitzung beenden."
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
                        Hint("Passiv sammelt die App aktive Gruppenadressen. Beim geführten Lernen hast du 10 Minuten für mehrere Tests von je 30 Sekunden.")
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
                    if (existing == proposal) {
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalButton(onClick = { edit(address) }) {
                        Text(if (item == null) "Zuordnen" else "Bearbeiten")
                    }
                    if (item != null) {
                        TextButton(onClick = { removing = item }) { Text("Entfernen") }
                    }
                }
            }
        }
    }

    editingAddress?.let { address ->
        val capture = address.isBlank()
        val initial = when {
            useDraft && draft != null -> draft.copy(address = address)
            capture -> Assignment("", "", "", FunctionType.LIGHT)
            else -> assigned[address] ?: Assignment(
                address, "", "", observed[address]?.suggestions?.firstOrNull() ?: FunctionType.OTHER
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
    removing?.let { item ->
        ConfirmRemoval(
            "Zuordnung entfernen?", "${item.address} · ${item.description()}",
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
        Text("Letzter Wert · ${stats.valueLabel}")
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
                OptionPicker("Funktion · ${type.label}", FunctionType.entries, { it.label }) { type = it }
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
