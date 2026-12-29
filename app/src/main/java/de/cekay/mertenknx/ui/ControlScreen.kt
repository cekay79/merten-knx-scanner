package de.cekay.mertenknx.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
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
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import de.cekay.mertenknx.control.*
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.learning.Assignment
import de.cekay.mertenknx.learning.FunctionType
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun ControlScreen(
    modifier: Modifier,
    devices: List<DiscoveredKnxDevice>,
    state: ControlState,
    actions: ControlActions,
    onLearn: () -> Unit
) {
    val gateway = state.gateway?.controlKey()
    var room by rememberSaveable(gateway) { mutableStateOf<String?>(null) }
    var reviewing by remember(gateway, state.sync.running) { mutableStateOf<Assignment?>(null) }
    val rooms = state.items.map { it.assignment.room }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
    val selected = room?.takeIf { it in rooms }
    // Never combine different addresses into a toggle, even when their labels match.
    val groups = state.items.filter { selected == null || it.assignment.room == selected }
        .sortedWith(compareBy({ it.assignment.room }, { it.assignment.name }, { it.assignment.type.ordinal }))
        .groupBy { it.assignment.room to it.assignment.name }.values.toList()
    val list = rememberLazyListState()
    LaunchedEffect(gateway, selected) { list.scrollToItem(0) }

    Column(modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        // Keep delivery errors in view even if the corresponding card has been scrolled off screen.
        val feedback = if (state.sync.running) "Synchronisiere … ${state.sync.sent}/${state.sync.addresses.size}"
            else state.busyAddress?.let { "Sende an $it … Warte auf Bestätigung." }
            ?: state.message?.takeIf { it.isNotBlank() }
            ?: state.status.takeIf { state.active }
        if (!feedback.isNullOrBlank()) {
            Surface(
                modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.secondaryContainer
            ) {
                Text(feedback, Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    minLines = 2, style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (rooms.size > 1) {
            LazyRow(
                modifier = Modifier.widthIn(max = 680.dp).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item { FilterChip(selected == null, { room = null }, { Text("Alle Räume") }) }
                items(rooms) { label ->
                    FilterChip(selected == label, { room = label }, { Text(label) })
                }
            }
        }
        LazyColumn(
            modifier = Modifier.widthIn(max = 680.dp).fillMaxWidth().weight(1f),
            state = list,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item("connection") { ConnectionBar(state, devices, actions) }
            if (!state.loading && groups.isEmpty()) {
                item("empty") {
                    Text("Noch keine Zuordnungen", style = MaterialTheme.typography.titleMedium)
                    Text("Ordne unter „Lernen“ zuerst eine Gruppenadresse zu. Verwende für Fahrt, Stopp und Position denselben Raum und Namen.")
                    Button(onClick = onLearn, modifier = Modifier.padding(top = 12.dp)) { Text("Adresse zuordnen") }
                }
            }
            items(groups, key = { it.first().assignment.address }) { group ->
                key(gateway) {
                    ControlCard(group, state, actions, onReview = { reviewing = it })
                }
            }
            if (groups.isNotEmpty()) {
                item("learn") {
                    TextButton(onClick = onLearn, modifier = Modifier.fillMaxWidth()) {
                        Text("Zuordnungen unter „Lernen“ bearbeiten")
                    }
                }
            }
        }
    }

    val pending = reviewing
    if (pending != null && !state.blocked && !state.loading && !state.sync.running) {
        val item = state.items.singleOrNull { it.assignment == pending }
        if (item != null) {
            ApprovalDialog(item, state.gateway?.ipAddress.orEmpty(), onDismiss = { reviewing = null }) { kind ->
                reviewing = null
                actions.approve(item, kind)
            }
        }
    }
}

@Composable
private fun ConnectionBar(state: ControlState, devices: List<DiscoveredKnxDevice>, actions: ControlActions) {
    var menu by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f)) {
                if (!state.active && !state.blocked && devices.isNotEmpty()) {
                    OutlinedButton(onClick = { menu = true }, contentPadding = PaddingValues(10.dp)) {
                        Text(state.gateway?.ipAddress ?: "Gateway wählen")
                        Text(" ▾")
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        devices.forEach { device ->
                            DropdownMenuItem(
                                text = { Text("${device.ipAddress} · ${device.friendlyName}") },
                                onClick = { menu = false; actions.select(device) }
                            )
                        }
                    }
                } else {
                    Text(state.gateway?.ipAddress ?: "Kein Gateway",
                        style = MaterialTheme.typography.titleMedium)
                }
            }
            if (state.active) {
                OutlinedButton(
                    onClick = actions::disconnect, enabled = state.busyAddress == null,
                    modifier = Modifier.testTag("control.disconnect")
                ) { Text("Trennen") }
            } else {
                Button(
                    onClick = actions::connect,
                    enabled = state.gateway != null && !state.blocked && !state.loading,
                    modifier = Modifier.testTag("control.connect")
                ) { Text("Verbinden") }
            }
        }
        if (state.loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        if (state.active) {
            val label = if (state.connected) "Verbunden" else "Warte auf Verbindung …"
            Text(label, style = MaterialTheme.typography.titleSmall,
                color = if (state.connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary)
        } else if (state.status.isNotBlank() && state.status != state.message) {
            Text(state.status, style = MaterialTheme.typography.bodyMedium)
        }
        SmallPrint(when {
            state.blocked -> "Beende zuerst die laufende Sitzung unter „Lernen“ oder „Live-Bus“."
            state.gateway == null -> "Wähle die KNX-Schnittstelle deiner Wohnung unter „Anlagen“."
            !state.active -> "Verbinden öffnet einen Tunnel für bis zu 30 Minuten. Gib jede Schreibadresse einzeln frei."
            else -> "Buswerte zeigen das letzte Telegramm. Der Gerätezustand kann abweichen."
        })
    }
}

@Composable
private fun ControlCard(
    group: List<ControlItem>,
    state: ControlState,
    actions: ControlActions,
    onReview: (Assignment) -> Unit
) {
    val header = group.first().assignment
    val editable = !state.loading && !state.blocked && state.busyAddress == null && !state.sync.running
    val enabled = state.active && state.connected && editable
    val stop = group.singleOrNull { it.usableKind() == ControlKind.STOP }
    val movement = group.firstOrNull { it.usableKind() == ControlKind.MOVE || it.usableKind() == ControlKind.POSITION }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(header.room, color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.labelLarge)
            Text(header.name, style = MaterialTheme.typography.titleLarge)
            group.forEachIndexed { index, item ->
                key(item.assignment) {
                    if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                    val assignment = item.assignment
                    val role = state.bindings.singleOrNull { it.address == assignment.address }?.slot
                    val kind = item.usableKind().takeUnless { role == RoomSlot.FEEDBACK }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(if (role == RoomSlot.FEEDBACK) role.label else assignment.type.label,
                                style = MaterialTheme.typography.titleSmall)
                            SmallPrint(assignment.address)
                        }
                        if (role != RoomSlot.FEEDBACK && (item.approved != null || item.options.isNotEmpty())) {
                            TextButton(
                                onClick = { onReview(assignment) },
                                enabled = editable,
                                modifier = Modifier.testTag("control.approve.${assignment.address}")
                            ) { Text(if (item.approved == null) "Freigeben" else "Freigabe ändern") }
                        }
                    }
                    val observed = item.value
                    if (observed != null && assignment.type == FunctionType.TEMPERATURE && item.current != null) {
                        TemperatureReading("Bus · $observed", item.temperatureReceivedAtMs,
                            style = MaterialTheme.typography.titleLarge)
                    } else if (observed != null) {
                        val whenSeen = item.seen?.let { " · $it" }.orEmpty()
                        Text("Bus · $observed$whenSeen", style = MaterialTheme.typography.bodyMedium)
                    } else {
                        SmallPrint("Kein Buswert beobachtet")
                    }
                    item.hint?.let { SmallPrint(it) }

                    if ((kind == ControlKind.MOVE || kind == ControlKind.POSITION) && stop == null) {
                        Text("Für Stopp brauchst du genau eine separate, freigegebene Adresse mit gleichem Raum und Namen. Halte den Wandtaster bereit.",
                            color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
                    }
                    val inlineStop = stop?.takeIf { kind == ControlKind.MOVE || kind == ControlKind.POSITION }
                    when (kind) {
                        ControlKind.SWITCH -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Direct("Ein", "on", item, 1, enabled, actions)
                            Direct("Aus", "off", item, 0, enabled, actions)
                        }
                        ControlKind.DIM_REL -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Direct("− 12,5 %", "down", item, -1, enabled, actions)
                            Direct("Stopp", "stop", item, 0, enabled, actions)
                            Direct("+ 12,5 %", "up", item, 1, enabled, actions)
                        }
                        ControlKind.MOVE -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Direct("↑ Auf", "up", item, 0, enabled, actions)
                            if (inlineStop != null) StopButton(inlineStop, movement == item, enabled, actions)
                            Direct("↓ Ab", "down", item, 1, enabled, actions)
                        }
                        ControlKind.STOP -> {
                            if (movement == null || stop == null) {
                                Row { Direct("Stopp / Schritt", "stop", item, 0, enabled, actions) }
                            }
                            SmallPrint("Stopp kann im Stillstand einen kurzen Schritt auslösen.")
                        }
                        ControlKind.POSITION, ControlKind.LEVEL, ControlKind.SETPOINT, ControlKind.OFFSET ->
                            TargetEditor(item, requireNotNull(kind), enabled, state.connected && !state.sync.running,
                                actions, inlineStop, movement == item)
                        null -> Unit
                    }
                }
            }
        }
    }
}

private fun ControlItem.usableKind() = approved?.takeIf { it in options }

// Keep a stop button beside every position or movement command, even when the card scrolls.
@Composable
private fun RowScope.StopButton(item: ControlItem, primary: Boolean, enabled: Boolean, actions: ControlActions) {
    Direct("Stopp", if (primary) "stop" else "extraStop", item, 0, enabled, actions)
}

@Composable
private fun RowScope.Direct(
    label: String, tag: String, item: ControlItem, value: Int, enabled: Boolean, actions: ControlActions
) {
    val colors = MaterialTheme.colorScheme
    Button(
        onClick = { actions.send(item, value) }, enabled = enabled,
        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("control.$tag.${item.assignment.address}"),
        contentPadding = PaddingValues(4.dp),
        colors = if (item.approved == ControlKind.STOP || tag == "stop")
            ButtonDefaults.buttonColors(colors.tertiary, colors.onTertiary)
            else ButtonDefaults.buttonColors(colors.primaryContainer, colors.onPrimaryContainer)
    ) { Text(label) }
}

internal fun kelvin(tenths: Int): String =
    String.format(Locale.GERMANY, if (tenths > 0) "+%.1f K" else "%.1f K", tenths / 10.0)

/** Absolute limits for the offset editor, expressed in tenths of a degree. */
internal fun ControlItem.offsetLimits(): IntRange? {
    val reference = base ?: return null
    val shift = current ?: return null
    if (ControlKind.OFFSET !in options || reference !in 160..280 || reference % 5 != 0 ||
        shift !in -30..30 || shift % 5 != 0 || reference + shift !in 160..280) return null
    return maxOf(160, reference - 30)..minOf(280, reference + 30)
}

@Composable
private fun TargetEditor(
    item: ControlItem, kind: ControlKind, enabled: Boolean, connected: Boolean,
    actions: ControlActions, stop: ControlItem?, primary: Boolean
) {
    // Offset drafts expire when the original pair changes. Keep absolute commands independent of feedback.
    val relative = kind == ControlKind.OFFSET
    val thermostat = kind == ControlKind.SETPOINT || relative
    val bounds = when {
        relative -> item.offsetLimits() ?: return
        thermostat -> 160..280
        else -> 0..100
    }
    val base = if (relative) (item.base ?: return) else 0
    val step = if (thermostat) 5 else 1
    fun snap(value: Int) = ((value.toFloat() / step).roundToInt() * step).coerceIn(bounds)
    fun format(value: Int) = if (thermostat) String.format(Locale.GERMANY, "%.1f °C", value / 10.0) else "$value %"
    val address = item.assignment.address
    var draft by remember(kind, connected, if (relative) item else null) { mutableStateOf<Int?>(null) }
    val target = draft ?: item.current?.let { snap(it + base) } ?: (bounds.first + bounds.last) / 2
    val label = when (kind) {
        ControlKind.SETPOINT, ControlKind.OFFSET -> "Solltemperatur"
        ControlKind.POSITION -> "Position"
        else -> "Helligkeit"
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth()) {
        OutlinedButton(
            onClick = { draft = target - step }, enabled = enabled && target > bounds.first,
            modifier = Modifier.testTag("control.minus.$address").semantics { contentDescription = "$label verringern" },
            contentPadding = PaddingValues(8.dp)
        ) { Text("−") }
        val targetText = when {
            draft != null -> "Ziel · ${format(target)}"
            relative -> format(target)
            else -> "Wert wählen"
        }
        Text(targetText, style = MaterialTheme.typography.titleMedium)
        OutlinedButton(
            onClick = { draft = target + step }, enabled = enabled && target < bounds.last,
            modifier = Modifier.testTag("control.plus.$address").semantics { contentDescription = "$label erhöhen" },
            contentPadding = PaddingValues(8.dp)
        ) { Text("+") }
    }
    Slider(
        value = target.toFloat(), onValueChange = { draft = snap(it.roundToInt()) },
        valueRange = bounds.first.toFloat()..bounds.last.toFloat(),
        steps = if (thermostat) (bounds.last - bounds.first) / step - 1 else 0,
        enabled = enabled,
        modifier = Modifier.testTag("control.slider.$address").semantics { contentDescription = "$label wählen" }
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (stop != null) StopButton(stop, primary, enabled, actions)
        Button(
            enabled = enabled && draft != null,
            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("control.send.$address"),
            onClick = {
                draft?.let { actions.send(item, it - base) }
                draft = null
            }
        ) {
            val shift = if (relative) " · ${kelvin(target - base)}" else ""
            Text(draft?.let { "${format(it)}$shift senden" } ?: "Senden")
        }
    }
}

@Composable
internal fun ApprovalDialog(item: ControlItem, ip: String, onDismiss: () -> Unit, onApprove: (ControlKind?) -> Unit) {
    val assignment = item.assignment
    var selected by remember(assignment, item.options, item.approved) {
        mutableStateOf(item.usableKind() ?: item.options.singleOrNull())
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (item.approved == null) "Schreiben freigeben?" else "Schreibfreigabe") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${assignment.room} · ${assignment.name}", style = MaterialTheme.typography.titleMedium)
                Text("${assignment.type.label} · ${assignment.address}")
                SmallPrint("KNX-Schnittstelle · $ip")
                item.options.forEach { kind ->
                    Row(
                        Modifier.fillMaxWidth().selectable(selected == kind, role = Role.RadioButton, onClick = { selected = kind })
                            .heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected == kind, onClick = null)
                        Spacer(Modifier.width(8.dp))
                        Text(kind.label)
                    }
                }
                item.approved?.takeIf { it !in item.options }?.let { Text("Bisher · ${it.label}") }
                if (selected == ControlKind.MOVE || selected == ControlKind.POSITION) {
                    Text("Stopp braucht eine eigene freigegebene Adresse. Halte den Wandtaster zum Anhalten bereit.",
                        color = MaterialTheme.colorScheme.tertiary)
                }
                if (selected == ControlKind.SETPOINT) {
                    Text("Nur für absolute Solltemperaturen. Prüfe am Wandregler, ob die Adresse dem gewählten Sollwert folgt. Istwerte und relative Verschiebungen sind ungeeignet.")
                }
                if (selected == ControlKind.OFFSET) {
                    val reference = item.base?.let { String.format(Locale.GERMANY, "%.1f °C", it / 10.0) }
                    Text("Der Regler hat eine Verschiebung in Kelvin gesendet. Prüfe, ob er auf dieser Adresse auch Befehle annimmt.")
                    if (reference != null) {
                        Text("Erkannte Basis $reference · Bereich ±3 K in Schritten von 0,5 K. Prüfe Betriebsart und Basis am Wandregler vor dem Senden.")
                    }
                }
                if (selected == ControlKind.STOP) {
                    Text("Im Stillstand kann der Befehl einen kurzen Schritt auslösen.")
                }
                Text("Prüfe, ob Gruppenadresse und Datenpunkttyp zum Befehl passen. Eine Freigabe allein sendet nichts. Danach steuern die Tasten die Anlage direkt.")
                if (item.approved != null) {
                    OutlinedButton(onClick = { onApprove(null) },
                        modifier = Modifier.fillMaxWidth().testTag("control.revoke.${assignment.address}")) {
                        Text("Freigabe widerrufen")
                    }
                }
            }
        },
        confirmButton = {
            if (selected != item.approved) {
                Button(
                    onClick = { selected?.let(onApprove) }, enabled = selected != null,
                    modifier = Modifier.testTag("control.confirm.${assignment.address}")
                ) { Text("Freigeben") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Schließen") } }
    )
}

@Composable
private fun SmallPrint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
