package de.cekay.mertenknx.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.cekay.mertenknx.control.*
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.learning.Assignment
import java.util.Locale
import kotlin.math.roundToInt

private data class Setup(val room: HomeRoom, val slot: RoomSlot?)
private data class Draft(val room: HomeRoom, val target: Target, val value: Int) {
    val toSend = if (target.slot == RoomSlot.OFFSET) target.command?.base?.let { value - it } else value
}

/** The displayed absolute temperature and the approved command can use different addresses. */
private data class Target(
    val slot: RoomSlot,
    val command: ControlItem?,
    val current: Int?,
    val limits: IntRange,
    val approved: Boolean
)

private fun ControlState.target(room: HomeRoom): Target? {
    val absolute = linked(room, RoomSlot.TARGET)
    if (bindings.any { it.room == room && it.slot == RoomSlot.OFFSET }) {
        // A missing or inconsistent pair must never fall back to writing the feedback address.
        val shift = linked(room, RoomSlot.OFFSET)
        val limits = shift?.offsetLimits()
        val base = shift?.base
        val observed = shift?.current
        val ready = shift?.approved == ControlKind.OFFSET && limits != null && base != null && observed != null &&
            absolute?.current == base + observed
        return Target(RoomSlot.OFFSET, shift, absolute?.current, limits ?: IntRange.EMPTY, ready)
    }
    absolute ?: return null
    return Target(RoomSlot.TARGET, absolute, displayed(absolute), 160..280,
        absolute.approved == ControlKind.SETPOINT && ControlKind.SETPOINT in absolute.options)
}

private val sun = Color(0xFFFFC75C)
private val ink = Color(0xFF49330B)
private fun degrees(value: Int) = String.format(Locale.GERMANY, "%.1f°", value / 10.0)

private fun ControlItem.switchConflictText(): String? {
    val sent = conflictingSwitch ?: return null
    val reply = if (current == 1) "Ein" else "Aus"
    val source = lightSource?.let { " von $it" }.orEmpty()
    return "Schaltbefehl ${if (sent == 1) "Ein" else "Aus"} · Leseantwort $reply$source. " +
        "Prüfe die Licht-Rückmeldung in der Raumzuordnung."
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RoomDashboard(
    modifier: Modifier,
    devices: List<DiscoveredKnxDevice>,
    state: ControlState,
    actions: DashboardActions,
    onExpert: (ExpertPage) -> Unit = {},
    onLearn: () -> Unit
) {
    var details by rememberSaveable { mutableStateOf(false) }
    if (details) {
        BackHandler { details = false }
        Column(modifier.fillMaxSize()) {
            TextButton(onClick = { details = false }, modifier = Modifier.testTag("dashboard.back")) {
                Icon(Icons.Default.Home, null)
                Spacer(Modifier.width(6.dp))
                Text("Zur Bedienübersicht")
            }
            ControlScreen(Modifier.weight(1f), devices, state, actions, onLearn)
        }
        return
    }

    val gateway = state.gateway?.controlKey()
    val editable = gateway != null && !state.loading && !state.blocked && state.busyAddress == null && !state.sync.running
    val online = editable && state.active && state.connected
    var setup by remember(gateway, state.blocked) { mutableStateOf<Setup?>(null) }
    var review by remember(gateway, state.blocked, state.sync.running) { mutableStateOf<Assignment?>(null) }
    var draft by remember(gateway, state.connected, state.bindings, state.sync.running) { mutableStateOf<Draft?>(null) }
    var chooseLight by remember(gateway, state.connected, state.bindings, state.sync.running) { mutableStateOf<HomeRoom?>(null) }
    val validDraft = draft?.takeIf {
        val live = state.target(it.room)
        state.connected && live != null && live.approved && it.value in live.limits &&
            live.command?.assignment == it.target.command?.assignment &&
            (live.slot == RoomSlot.TARGET || live == it.target)
    }
    LaunchedEffect(validDraft, state.connected) {
        if (validDraft == null || !state.connected) draft = null
    }
    val openSetup: (HomeRoom, RoomSlot?) -> Unit = { room, slot ->
        draft = null
        setup = Setup(room, slot)
    }
    val onReview: (ControlItem) -> Unit = { draft = null; review = it.assignment }
    Column(modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        DashboardHeader(devices, state, actions, onExpert, onLearn) { details = true }
        if (state.connected && state.active && state.items.isNotEmpty() && !state.blocked) {
            StatusBar(state, online, actions::refresh)
        }
        val notice = when {
            state.blocked -> "Zum Einrichten oder Schalten zuerst die Lesesitzung beenden."
            state.loading -> null
            gateway == null -> "Wähle dein Gateway im Expertenmenü oder suche dort unter „Anlagen“."
            state.busyAddress != null -> "Sende an ${state.busyAddress} …"
            !state.active && state.status.isNotBlank() -> listOfNotNull(state.status, state.message).joinToString(" ")
            !state.message.isNullOrBlank() -> state.message
            state.active && !state.connected -> state.status
            state.bindings.isEmpty() -> "Raum oder + antippen und eine gelernte Funktion zuordnen."
            else -> null
        }
        if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (!notice.isNullOrBlank()) {
            Text(notice, Modifier.widthIn(max = 920.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val pull = rememberPullToRefreshState()
        val connecting = state.active && !state.connected
        // Even a read with no eligible addresses must let Material settle the indicator.
        var requested by remember { mutableStateOf(false) }
        val refreshing = requested || connecting || state.sync.running
        LaunchedEffect(requested) { if (requested) requested = false }
        BoxWithConstraints(Modifier.widthIn(max = 920.dp).fillMaxWidth().weight(1f)
            .pullToRefresh(isRefreshing = refreshing, state = pull, enabled = editable && !connecting) {
                requested = true
                // Recheck on release. Connecting already triggers the first read in RoomController.
                when {
                    online -> actions.refresh()
                    editable && !state.active -> actions.connect()
                }
            }) {
            val scale = LocalDensity.current.fontScale
            val columns = if (maxWidth >= 710.dp * scale.coerceIn(1f, 1.25f)) 2 else 1
            val cellWidth = (maxWidth - 24.dp - 12.dp * (columns - 1)) / columns
            val stacked = cellWidth < 326.dp * scale.coerceAtLeast(1f)
            val icons = cellWidth >= 386.dp * scale.coerceAtLeast(1f) || stacked
            Column(Modifier.fillMaxSize().testTag("home.rooms").verticalScroll(rememberScrollState()).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp)) {
                dashboardRooms.chunked(columns).forEach { groups ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        groups.forEach { group ->
                            key(group) {
                                val controller = state.climateRoom(group, RoomSlot.TARGET)
                                val target = state.target(controller)
                                val pending = validDraft?.takeIf { it.room == controller }
                                Surface(Modifier.weight(1f).testTag("home.group.$group"),
                                    shape = RoundedCornerShape(19.dp),
                                    color = MaterialTheme.colorScheme.surface,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                                    Column(Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
                                        RoomLine(group, state, controller, target, pending?.value, icons, stacked,
                                            editable, online, openSetup, onReview,
                                            onSwitch = { room, item, value ->
                                                if (value == null) chooseLight = room
                                                else actions.sendBound(room, RoomSlot.LIGHT, item, value)
                                            },
                                            onChange = { value ->
                                                if (target != null) draft = Draft(controller, target, value)
                                            })
                                        val command = target?.command
                                        val value = pending?.toSend
                                        if (pending != null && command != null && value != null) {
                                            ConfirmTarget(pending, online, { draft = null }) {
                                                draft = null
                                                actions.sendBound(controller, pending.target.slot, command, value)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                val explanation = if (state.lastCommands.isEmpty()) "Letzte Buswerte" else "Letzte Buswerte · * letzter bestätigter Befehl"
                if (HomeRoom.entries.any { state.lightReading(it).conflict }) {
                    Text("Ein? / Aus? · Schaltbefehl und Leseantwort widersprechen sich. Tippe auf das Licht für Details.",
                        modifier = Modifier.padding(horizontal = 4.dp),
                        color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
                }
                if (HomeRoom.entries.any { state.lightReading(it).let { r -> r.stale && !r.conflict } }) {
                    Text("Ein? / Aus? · Letzter bekannter Zustand ohne neue Rückmeldung",
                        modifier = Modifier.padding(horizontal = 4.dp),
                        color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
                }
                Text("$explanation · Raumnamen zum Zuordnen antippen",
                    modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 10.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            PullToRefreshDefaults.Indicator(
                state = pull, isRefreshing = refreshing, modifier = Modifier.align(Alignment.TopCenter)
            )
        }
    }

    setup?.let { editor ->
        if (gateway != null && !state.loading && !state.blocked) {
            RoomBindingsDialog(editor.room, editor.slot, state,
                onBind = { slot, item -> actions.bind(editor.room, slot, item, gateway) },
                onReview = onReview, onLearn = onLearn, onDismiss = { setup = null })
        }
    }
    review?.let { requested ->
        val item = state.items.singleOrNull { it.assignment == requested }
        if (editable && item != null) {
            ApprovalDialog(item, state.gateway?.ipAddress.orEmpty(), onDismiss = { review = null }) { kind ->
                review = null
                actions.approve(item, kind)
            }
        }
    }
    chooseLight?.let { room ->
        val item = state.linked(room, RoomSlot.LIGHT)
        if (item != null && item.approved == ControlKind.SWITCH && online) {
            AlertDialog(onDismissRequest = { chooseLight = null },
                title = { Text("${room.label} · Licht") },
                text = {
                    val reading = state.lightReading(room)
                    val last = when (reading.value) { 1 -> "Ein"; 0 -> "Aus"; else -> null }
                    val note = when {
                        reading.conflict -> "${item.assignment.address} · ${item.switchConflictText()} "
                        reading.stale && last != null -> listOfNotNull("Zuletzt $last", reading.seen).joinToString(" · ") + ". "
                        else -> ""
                    }
                    Text("${note}Zustand unklar. Prüfe das Licht vor einem weiteren Befehl.",
                        Modifier.verticalScroll(rememberScrollState()))
                },
                confirmButton = {
                    listOf("Aus", "Ein").forEachIndexed { value, label ->
                        Button(onClick = {
                            chooseLight = null
                            actions.sendBound(room, RoomSlot.LIGHT, item, value)
                        }) { Text(label) }
                    }
                }, dismissButton = { TextButton(onClick = { chooseLight = null }) { Text("Abbrechen") } })
        }
    }
}

@Composable
private fun StatusBar(state: ControlState, enabled: Boolean, refresh: () -> Unit) {
    val sync = state.sync
    val total = sync.addresses.size
    val answers = sync.addresses.count { it in sync.answered && it in sync.fresh }
    val additional = sync.addresses.count { it in sync.fresh && it !in sync.answered }
    val missing = total - answers - additional
    val conflicts = state.items.filter { it.conflictingSwitch != null &&
        it.assignment.address !in state.lastCommands }.map { it.assignment.address }.toSet()
    var showReport by remember(state.gateway?.id, sync.addresses) { mutableStateOf(false) }
    val label = when {
        sync.running -> "Synchronisiere … ${sync.sent}/$total"
        total == 0 -> "Status abfragen"
        else -> listOfNotNull(
            if (answers == 1) "1 Antwort" else "$answers Antworten",
            if (additional > 0) "$additional vom Bus" else null,
            if (missing > 0) "$missing offen" else null,
            when (conflicts.size) { 0 -> null; 1 -> "1 Konflikt"; else -> "${conflicts.size} Konflikte" }
        ).joinToString(" · ")
    }
    val colors = MaterialTheme.colorScheme
    Row(Modifier.widthIn(max = 920.dp).fillMaxWidth().padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).testTag("home.sync")
            .clickable(enabled = total > 0, role = Role.Button, onClickLabel = "Status je Adresse") { showReport = true }
            .heightIn(min = 48.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f, fill = false),
                color = if (!sync.running && (missing > 0 || conflicts.isNotEmpty())) colors.tertiary else colors.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium)
            if (total > 0) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, modifier = Modifier.size(18.dp))
        }
        TextButton(onClick = refresh, enabled = enabled, modifier = Modifier.testTag("home.refresh")) {
            Icon(Icons.Default.Refresh, null, Modifier.size(17.dp))
            Spacer(Modifier.width(4.dp))
            Text("Aktualisieren")
        }
    }
    if (showReport) {
        AlertDialog(onDismissRequest = { showReport = false }, title = { Text("Status je Adresse") },
            text = {
                val itemsByAddress = state.items.associateBy { it.assignment.address }
                val roles = state.bindings.associateBy { it.address }
                LazyColumn(Modifier.fillMaxWidth().testTag("home.sync.list"),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        Text("Eine Antwort bestätigt die Leseabfrage. Ein anderes Bustelegramm kann den Wert ebenfalls aktualisieren. Ohne neue Meldung bleibt der letzte Stand sichtbar.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    items(sync.addresses, key = { it }) { address ->
                        val role = roles[address]
                        val item = itemsByAddress[address]
                        val name = if (role != null) "${role.room.label} · ${role.slot.label}"
                            else item?.assignment?.let { "${it.room} · ${it.name}" }
                        val status = when {
                            address in sync.answered && address !in sync.fresh -> "Antwort vor letztem Befehl"
                            address in sync.answered -> "Antwort erhalten"
                            address in sync.fresh -> "Buswert ohne Leseantwort"
                            sync.running -> "Ausstehend"
                            else -> "Keine Rückmeldung"
                        }
                        Column(Modifier.fillMaxWidth().testTag("home.sync.$address")) {
                            HorizontalDivider(Modifier.padding(bottom = 6.dp))
                            if (name != null) Text(name, style = MaterialTheme.typography.titleSmall)
                            Text("$address · $status", style = MaterialTheme.typography.bodySmall,
                                color = if (address in sync.fresh) colors.primary else colors.tertiary)
                            Text(listOfNotNull(item?.value ?: "Kein Wert", item?.seen).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall)
                            if (address in conflicts) {
                                item?.switchConflictText()?.let {
                                    Text(it, color = colors.tertiary, style = MaterialTheme.typography.bodySmall)
                                }
                            } else if (item?.lightSource != null) {
                                Text("Quelle · ${item.lightSource}", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showReport = false }, modifier = Modifier.testTag("home.sync.close")) {
                    Text("Schließen")
                }
            })
    }
}

@Composable
private fun DashboardHeader(
    devices: List<DiscoveredKnxDevice>, state: ControlState, actions: ControlActions,
    onExpert: (ExpertPage) -> Unit, onLearn: () -> Unit, onDetails: () -> Unit
) {
    val lights = HomeRoom.entries.map { state.lightReading(it) }.filter { !it.stale && it.value == 1 }
    val count = lights.size
    val star = if (lights.any { it.commanded }) "*" else ""
    val subtitle = when {
        state.blocked -> "Lesesitzung aktiv"
        state.connected && count > 0 -> if (count == 1) "1 Licht an$star" else "$count Lichter an$star"
        state.connected -> "Verbunden"
        state.active -> "Verbinde …"
        else -> if (state.gateway == null) "Gateway wählen" else "Nicht verbunden"
    }
    Row(Modifier.widthIn(max = 920.dp).fillMaxWidth().padding(start = 13.dp, end = 3.dp, top = 5.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(38.dp).background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(13.dp)),
            contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Home, null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
        }
        Spacer(Modifier.width(9.dp))
        Column(Modifier.weight(1f)
            .heightIn(min = 48.dp), verticalArrangement = Arrangement.Center) {
            Text("Zuhause", Modifier.semantics { heading() }, fontWeight = FontWeight.Bold, fontSize = 22.sp)
            Text(subtitle, style = MaterialTheme.typography.bodySmall,
                color = if (state.connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (state.blocked) {
            TextButton(onClick = onLearn) { Text("Zur Sitzung") }
        } else if (state.active) {
            OutlinedButton(onClick = actions::disconnect, enabled = state.busyAddress == null,
                modifier = Modifier.testTag("home.disconnect")) { Text("Trennen") }
        } else {
            Button(onClick = actions::connect, enabled = state.gateway != null && !state.loading,
                contentPadding = PaddingValues(horizontal = 13.dp), modifier = Modifier.testTag("home.connect")) {
                Text("Verbinden")
            }
        }
        ExpertMenu(onExpert, onDetails, dashboard = state) { dismiss ->
            if (devices.isNotEmpty()) {
                HorizontalDivider()
                Text("Gateway", Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                devices.forEach { device ->
                    DropdownMenuItem(
                        text = { Text("${device.ipAddress} · ${device.friendlyName}") },
                        leadingIcon = if (device.id == state.gateway?.id) { { Icon(Icons.Default.Done, null) } } else null,
                        enabled = !state.active && !state.blocked,
                        onClick = { dismiss(); actions.select(device) })
                }
            }
        }
    }
}

@Composable
private fun ConfirmTarget(draft: Draft, online: Boolean, cancel: () -> Unit, send: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(bottom = 5.dp),
        horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = cancel, modifier = Modifier.testTag("home.cancel.${draft.room}")) {
            Icon(Icons.Default.Close, "Verwerfen")
        }
        Button(onClick = send, enabled = online, modifier = Modifier.testTag("home.send.${draft.room}")) {
            val shift = if (draft.target.slot == RoomSlot.OFFSET)
                draft.toSend?.let { " · ${kelvin(it)}" }.orEmpty() else ""
            Text("${degrees(draft.value)}C$shift senden")
        }
    }
}

@Composable
private fun RoomLine(
    group: HomeRoom, state: ControlState, controller: HomeRoom, target: Target?, draft: Int?,
    icons: Boolean, stacked: Boolean, editable: Boolean, online: Boolean,
    setup: (HomeRoom, RoomSlot?) -> Unit, review: (ControlItem) -> Unit,
    onSwitch: (HomeRoom, ControlItem, Int?) -> Unit, onChange: (Int) -> Unit
) {
    val lights = group.lightRooms()
    val paired = lights.size == 2
    val color = MaterialTheme.colorScheme
    val thermometer: @Composable () -> Unit = {
        TemperaturePad(controller, state, target, draft, editable, online, onChange) {
            val command = target?.command
            when {
                target == null -> setup(controller, RoomSlot.TARGET)
                command != null && (command.approved != null || command.options.isNotEmpty()) -> review(command)
                else -> setup(controller, null)
            }
        }
    }
    if (group.climate) {
        val actualRoom = state.climateRoom(group, RoomSlot.ACTUAL)
        val actual = state.linked(actualRoom, RoomSlot.ACTUAL)
        val heatRoom = state.climateRoom(group, RoomSlot.HEAT)
        val heat = state.linked(heatRoom, RoomSlot.HEAT)
        val title = if (paired) "Wohnzimmer & Küche" else group.label
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                .testTag(if (paired) "home.shared" else "home.setup.$group")
                .clickable(enabled = editable, onClickLabel = "$title zuordnen", role = Role.Button) {
                    setup(actualRoom, null)
                }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                if (icons || paired && !stacked) {
                    Box(Modifier.size(30.dp).background(color.surfaceVariant, RoundedCornerShape(10.dp)),
                        contentAlignment = Alignment.Center) {
                        RoomIcon(group, color.onSurfaceVariant, Modifier.size(19.dp))
                    }
                    Spacer(Modifier.width(6.dp))
                }
                Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                    Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 18.sp)
                    val value = actual?.current?.let { degrees(it) + "C" }
                        ?: if (actual == null) "+ Istwert" else "– °C"
                    TemperatureReading(value, actual?.temperatureReceivedAtMs,
                        style = LocalTextStyle.current.copy(fontSize = 13.sp, lineHeight = 17.sp),
                        color = if (actual == null) color.secondary else color.onSurfaceVariant,
                        modifier = Modifier.testTag("home.actual.$actualRoom"))
                    if (heat != null) {
                        val percent = heat.current?.takeIf { it in 0..100 }?.let { "$it %" } ?: "–"
                        Text("Stellwert $percent", fontSize = 11.sp, lineHeight = 14.sp,
                            color = color.tertiary, modifier = Modifier.testTag("home.heat.$heatRoom"))
                    }
                }
            }
            if (!stacked) thermometer()
            if (!paired) LightSwitch(group, state, editable, online, setup, review, onSwitch)
        }
        if (stacked) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Sollwert", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                thermometer()
            }
        }
        if (paired) HorizontalDivider(color = color.outlineVariant)
    }
    if (paired) {
        val labelAndSwitch: @Composable (HomeRoom) -> Unit = { room ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).testTag("home.setup.$room")
                    .clickable(enabled = editable, role = Role.Button,
                        onClickLabel = "${room.label} zuordnen") { setup(room, null) }
                    .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!group.climate) {
                        RoomIcon(room, color.onSurfaceVariant, Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(room.label, fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 16.sp)
                }
                LightSwitch(room, state, editable, online, setup, review, onSwitch)
            }
        }
        if (stacked) {
            lights.forEach { labelAndSwitch(it) }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { labelAndSwitch(lights.first()) }
                VerticalDivider(Modifier.padding(horizontal = 8.dp).height(24.dp), color = color.outlineVariant)
                Box(Modifier.weight(1f)) { labelAndSwitch(lights.last()) }
            }
        }
    }
}

@Composable
private fun LightSwitch(
    room: HomeRoom, state: ControlState, editable: Boolean, online: Boolean,
    setup: (HomeRoom, RoomSlot?) -> Unit, review: (ControlItem) -> Unit,
    onSwitch: (HomeRoom, ControlItem, Int?) -> Unit
) {
    val color = MaterialTheme.colorScheme
    val light = state.linked(room, RoomSlot.LIGHT)
    val reading = state.lightReading(room)
    val last = reading.value
    val lit = last == 1 && !reading.stale
    val approved = light?.approved == ControlKind.SWITCH && ControlKind.SWITCH in light.options
    val source = when {
        reading.conflict -> "Schaltbefehl und Leseantwort widersprechen sich"
        reading.stale -> listOfNotNull("veraltet", reading.seen).joinToString(", ")
        reading.commanded -> "letzter Befehl"
        reading.separate -> "Rückmeldung"
        else -> "letzter Buswert"
    }
    val value = when (last) {
        1 -> "Ein"
        0 -> "Aus"
        else -> "?"
    }
    val label = when {
        light == null -> "Licht zuordnen"
        last == null -> "Lichtzustand unklar"
        else -> "Licht $value, $source"
    } + when {
        light == null -> ""
        !approved -> ", gesperrt, Freigabe prüfen"
        reading.stale || last == null -> ", Befehl wählen"
        else -> ""
    }
    Box(modifier = Modifier.width(54.dp).height(48.dp).clip(RoundedCornerShape(16.dp))
        .testTag("home.light.$room")
        .semantics { contentDescription = "${room.label} · $label" }
        .clickable(enabled = if (approved) online else editable, role = Role.Button) {
            when {
                light == null -> setup(room, RoomSlot.LIGHT)
                ControlKind.SWITCH !in light.options -> setup(room, null)
                !approved -> review(light)
                else -> onSwitch(room, light, last?.takeUnless { reading.stale }?.let { 1 - it })
            }
        }, contentAlignment = Alignment.Center) {
        when {
            light == null -> Box(Modifier.size(50.dp, 32.dp).background(color.surfaceVariant, CircleShape),
                contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Add, null, tint = color.secondary, modifier = Modifier.size(19.dp))
            }
            !approved || reading.stale || last == null -> {
                val uncertain = reading.stale || last == null
                val tint = if (uncertain) color.onTertiaryContainer else color.onSurfaceVariant
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
                    modifier = Modifier.size(54.dp, 32.dp).background(
                        if (uncertain) color.tertiaryContainer else color.surfaceVariant, CircleShape)) {
                    if (!approved) Icon(Icons.Default.Lock, null, tint = tint, modifier = Modifier.size(13.dp))
                    Text(if (reading.stale && last != null) "$value?" else value,
                        color = tint, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                }
            }
            else -> {
                val alpha = if (online) 1f else .52f
                Box(Modifier.size(52.dp, 32.dp).background(
                    (if (lit) sun else color.outline).copy(alpha = alpha), CircleShape).padding(3.dp),
                    contentAlignment = if (lit) Alignment.CenterEnd else Alignment.CenterStart) {
                    Box(Modifier.size(26.dp).background(Color.White.copy(alpha = alpha), CircleShape),
                        contentAlignment = Alignment.Center) {
                        BulbIcon(if (lit) ink else Color(0xFF3B4D59), Modifier.size(17.dp))
                    }
                }
                if (reading.commanded) Text("*", Modifier.align(Alignment.TopEnd), color = color.tertiary)
            }
        }
    }
}

@Composable
private fun TemperaturePad(
    room: HomeRoom, state: ControlState, target: Target?, draft: Int?,
    editable: Boolean, online: Boolean, change: (Int) -> Unit, setup: () -> Unit
) {
    val color = MaterialTheme.colorScheme
    val current = target?.current
    val shape = RoundedCornerShape(14.dp)
    val modifier = Modifier.width(146.dp).padding(horizontal = 4.dp)
    val tint = if (draft != null) color.tertiary else color.primary
    if (target == null || !target.approved) {
        Row(modifier.clip(shape).testTag("home.target.$room")
            .clickable(enabled = editable, role = Role.Button, onClickLabel = "Sollwert einrichten", onClick = setup)
            .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center) {
            Icon(if (target == null) Icons.Default.Add else Icons.Default.Lock,
                null, tint = color.secondary, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(current?.let(::degrees) ?: "Sollwert", color = color.secondary, style = MaterialTheme.typography.labelLarge)
        }
        return
    }
    val value = draft ?: current
    val command = target.command ?: return
    val baseline = value ?: command.current ?: return
    val snap = ((baseline / 5.0).roundToInt() * 5).coerceIn(target.limits)
    val marker = if (target.slot == RoomSlot.TARGET && draft == null && current != null &&
        command.assignment.address in state.lastCommands) "*" else ""
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxWidth().height(42.dp).background(tint.copy(alpha = .08f), shape))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            for (sign in listOf(-1, 1)) {
                if (sign == 1) {
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Soll", fontSize = 10.sp, lineHeight = 12.sp, color = tint)
                        Text(value?.let { degrees(it) + marker } ?: "?", fontWeight = FontWeight.SemiBold,
                            color = tint, fontSize = 14.sp, lineHeight = 17.sp,
                            modifier = Modifier.testTag("home.value.$room").semantics {
                                liveRegion = LiveRegionMode.Polite
                            })
                    }
                }
                val next = (snap + sign * 5).coerceIn(target.limits)
                val tag = if (sign < 0) "minus" else "plus"
                val enabled = online && next != baseline
                Box(Modifier.width(44.dp).height(48.dp).clip(shape).testTag("home.$tag.$room")
                    .semantics { contentDescription = "${room.label} auf ${degrees(next)}C einstellen" }
                    .clickable(enabled = enabled, role = Role.Button) { change(next) },
                    contentAlignment = Alignment.Center) {
                    Text(if (sign < 0) "−" else "+", fontSize = 21.sp, color = tint.copy(alpha = if (enabled) 1f else .4f))
                }
            }
        }
    }
}
