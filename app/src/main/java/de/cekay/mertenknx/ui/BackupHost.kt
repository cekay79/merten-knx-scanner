package de.cekay.mertenknx.ui

import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import de.cekay.mertenknx.learning.*
import de.cekay.mertenknx.logging.LogFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val MIME = "application/json"

private class SaveBackup : ActivityResultContracts.CreateDocument(MIME) {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

private class OpenBackup : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

// ViewModel lifetime. Never put inventory snapshots or document contents in saved state.
internal class BackupController(
    private val app: Application, private val bus: BusController, private val scope: CoroutineScope
) {
    var visible by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var preview by mutableStateOf<RestorePreview?>(null)
        private set
    var feedback by mutableStateOf<String?>(null)
        private set
    private var pending: LearningState? = null

    fun show() { visible = true }
    fun clearFeedback() { feedback = null }
    fun dismiss() {
        if (busy) return
        visible = false
        preview = null
    }

    fun pick(launch: () -> Unit) {
        val state = bus.state.value
        if (busy || state.active || state.loading || state.gateway == null) return
        busy = true
        pending = state
        try {
            launch()
        } catch (_: Exception) {
            pending = null
            busy = false
            dismiss()
            feedback = "Dateiauswahl konnte nicht geöffnet werden."
        }
    }

    fun selected(uri: Uri?, export: Boolean) {
        val state = pending ?: return
        pending = null
        busy = false
        if (uri == null) return
        execute(if (export) "Sicherung konnte nicht gespeichert werden." else "Datei nicht lesbar oder ungültig.") {
            require(uri.scheme == ContentResolver.SCHEME_CONTENT && !uri.authority.isNullOrBlank())
            if (export) {
                withContext(Dispatchers.IO) { LogFiles.write(app, uri, InventoryBackup.encode(state)) }
                feedback = "Sicherung gespeichert."
            } else {
                val plan = withContext(Dispatchers.IO) {
                    requireNotNull(app.contentResolver.openInputStream(uri)).use {
                        RestorePreview(state, InventoryBackup.read(it, requireNotNull(state.gateway)))
                    }
                }
                if (bus.state.value !== state) throw BackupError("Bestand geändert. Datei erneut wählen.")
                preview = plan
            }
        }
    }

    fun confirm(replace: Boolean) {
        val plan = preview ?: return
        if (busy) return
        execute("Speichern fehlgeschlagen. Lokalen Bestand prüfen.") {
            bus.restoreInventory(plan, replace)
            preview = null
            feedback = "Wiederhergestellt. Alle Schreibfreigaben sind gesperrt."
        }
    }

    private fun execute(error: String, action: suspend () -> Unit) {
        busy = true
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                preview = null
                feedback = (e as? BackupError)?.message ?: error
            } finally {
                busy = false
                if (preview == null) dismiss()
            }
        }
    }
}

@Composable
internal fun BackupHost(controller: BackupController, state: LearningState, onMessage: (String) -> Unit) {
    val save = rememberLauncherForActivityResult(remember { SaveBackup() }) { controller.selected(it, true) }
    val open = rememberLauncherForActivityResult(remember { OpenBackup() }) { controller.selected(it, false) }
    LaunchedEffect(controller.feedback) {
        controller.feedback?.let {
            onMessage(it)
            controller.clearFeedback()
        }
    }
    if (!controller.visible) return
    val plan = controller.preview
    val busy = controller.busy
    val available = !busy && !state.loading && !state.active && state.gateway != null
    var replacing by remember(plan) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = controller::dismiss,
        title = { Text(when {
            replacing -> "Bestand ersetzen?"
            plan != null -> "Importvorschau"
            else -> "Lokale Sicherung"
        }) },
        text = {
            LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    val device = (plan?.before ?: state).gateway
                    Text("${device?.friendlyName.orEmpty()} · ${device?.ipAddress.orEmpty()}")
                }
                if (replacing && plan != null) {
                    item {
                        Text("Der bisherige Bestand dieser Schnittstelle wird vollständig ersetzt. " +
                            "Das lässt sich nur mit einer eigenen Sicherung rückgängig machen.",
                            color = MaterialTheme.colorScheme.error)
                    }
                    item { Text("Bisher\n" + plan.local.summary() + "\nDanach\n" + plan.incoming.summary()) }
                    plan.replacementWarning?.let { warning ->
                        item { Text(warning, color = MaterialTheme.colorScheme.error) }
                    }
                    item { Text("Alle lokalen Schreibfreigaben werden widerrufen.") }
                } else if (plan == null) {
                    item {
                        Text("Die unverschlüsselte JSON-Datei enthält Räume, Adressen und letzte Messwerte. " +
                            "Nur an einem geschützten Ort speichern. Keine Schreibfreigaben oder Busprotokolle.")
                    }
                    item {
                        Button(onClick = {
                            val date = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT))
                            controller.pick { save.launch("knx-inventar-v${InventoryBackup.VERSION}-$date.json") }
                        }, enabled = available && (state.groups.isNotEmpty() || state.assignments.isNotEmpty()),
                            modifier = Modifier.fillMaxWidth()) { Text("Sicherung speichern") }
                    }
                    item {
                        OutlinedButton(onClick = { controller.pick { open.launch(arrayOf(MIME, "application/octet-stream")) } },
                            enabled = available, modifier = Modifier.fillMaxWidth()) { Text("Sicherung öffnen") }
                    }
                } else {
                    item {
                        val date = plan.backup.createdAt.atZone(ZoneId.systemDefault())
                        Text("Datei vom ${date.format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"))} · v${InventoryBackup.VERSION}\n" +
                            plan.incoming.summary() + "\nLokal bisher\n" + plan.local.summary())
                    }
                    item {
                        val count = plan.local.permissions.size
                        val notice = when (count) {
                            0 -> "Alle Adressen bleiben gesperrt."
                            1 -> "Die lokale Schreibfreigabe wird widerrufen."
                            else -> "Alle $count lokalen Schreibfreigaben werden widerrufen."
                        }
                        Text("$notice Adressen einzeln neu freigeben. Offene Lernvorschläge werden verworfen.",
                            color = MaterialTheme.colorScheme.error)
                    }
                    if (plan.backup.ignoredGrantRows > 0) {
                        item {
                            Text("Freigabefelder in der Datei werden ignoriert. " +
                                "Das betrifft ${plan.backup.ignoredGrantRows} Zuordnung(en).",
                                color = MaterialTheme.colorScheme.error)
                        }
                    }
                    plan.replacementWarning?.let { warning ->
                        item { Text("Beim Ersetzen gilt folgende Auswahl. $warning", color = MaterialTheme.colorScheme.error) }
                    }
                    if (plan.conflicts.isEmpty() && plan.additions.isEmpty()) {
                        item { Text("Keine neuen Zuordnungen oder Adressen zum Ergänzen.") }
                    }
                    if (plan.conflicts.isNotEmpty()) {
                        item { Text("Konflikte · Ergänzen gesperrt", color = MaterialTheme.colorScheme.error) }
                        items(plan.conflicts) { Text(it) }
                    }
                    plan.merged?.let { merged ->
                        item { Text("Nach dem Ergänzen\n" + merged.summary()) }
                    }
                    if (plan.additions.isNotEmpty()) {
                        item { Text("Neu", style = MaterialTheme.typography.titleSmall) }
                        items(plan.additions) { Text(it) }
                    }
                    item { Text("${plan.changedGroups} abweichende Beobachtungen. Beim Ergänzen bleiben die lokalen Werte erhalten.") }
                    if (plan.removals.isNotEmpty()) {
                        item { Text("Entfällt beim Ersetzen", color = MaterialTheme.colorScheme.error) }
                        items(plan.removals) { Text(it) }
                    }
                }
                if (plan != null && state !== plan.before && !busy) item { Text("Bestand geändert. Datei erneut öffnen.") }
                if (busy) item { Text("Bitte warten …") }
            }
        },
        confirmButton = {
            if (plan != null) {
                val current = available && state === plan.before
                Column {
                    if (!replacing) {
                        Button(onClick = { controller.confirm(false) },
                            enabled = current && plan.merged != null && plan.additions.isNotEmpty()) { Text("Ergänzen") }
                        TextButton(onClick = { replacing = true }, enabled = current) { Text("Ersetzen …") }
                    } else {
                        Button(onClick = { controller.confirm(true) }, enabled = current) { Text("Jetzt ersetzen") }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = controller::dismiss, enabled = !busy) { Text("Abbrechen") } }
    )
}
