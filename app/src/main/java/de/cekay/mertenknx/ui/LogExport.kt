package de.cekay.mertenknx.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import de.cekay.mertenknx.BuildConfig
import de.cekay.mertenknx.R
import de.cekay.mertenknx.logging.BusLogCounts
import de.cekay.mertenknx.logging.BusLogSnapshot
import de.cekay.mertenknx.logging.DebugLogEntry
import de.cekay.mertenknx.logging.LogFiles
import de.cekay.mertenknx.logging.diagnosticText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class LogDocument(val title: String, prefix: String, val notice: String, val render: () -> String) {
    private val date = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT))
    val filename = "knx-$prefix-$date.txt"
}

private fun BusLogCounts.summary() = "$telegrams Telegramme · $markers Marken" +
    if (dropped > 0) "\n$dropped ältere Einträge verworfen" else ""

// ViewModel lifetime. Never save a multi-megabyte trace in an Android state bundle.
internal class LogExporter(private val app: Application, private val scope: CoroutineScope) {
    private val appVersionLabel = app.getString(R.string.app_name) + " " + BuildConfig.VERSION_NAME
    var pending by mutableStateOf<LogDocument?>(null)
        private set
    var writing by mutableStateOf(false)
        private set
    var feedback by mutableStateOf<String?>(null)
        private set
    private var picking = false

    fun showBus(snapshot: BusLogSnapshot) {
        if (pending != null || snapshot.counts.telegrams == 0) return
        pending = LogDocument("Busprotokoll", "bus", snapshot.counts.summary() +
            "\n\nEnthält Uhrzeiten, KNX-Adressen und Rohdaten. Auch Aktivitäten anderer Räume können sichtbar sein. " +
            "Teile die Datei nur mit vertrauten Empfängern.") { snapshot.text(appVersionLabel) }
    }

    fun showDiagnostics(logs: List<DebugLogEntry>) {
        if (pending != null || logs.isEmpty()) return
        val copy = logs.toList()
        pending = LogDocument("Diagnose-Protokoll", "diagnose",
            "App-Meldungen ohne Anmeldeprotokoll und Stacktraces. Für die Heizung bitte das Busprotokoll unter „Live-Bus“ verwenden.") {
            diagnosticText(copy, appVersionLabel)
        }
    }

    fun dismiss() {
        if (!writing && !picking) pending = null
    }

    fun requestSave(launch: (String) -> Unit) {
        val document = pending ?: return
        if (picking || writing) return
        picking = true
        try {
            launch(document.filename)
        } catch (_: Exception) {
            picking = false
            fail("Dateiauswahl konnte nicht geöffnet werden.")
        }
    }

    fun finishSave(uri: Uri?) {
        val document = pending
        val expected = picking
        picking = false
        if (uri == null) return
        if (!expected || document == null) {
            feedback = "Aufzeichnung nicht mehr verfügbar. Bitte erneut exportieren."
            return
        }
        writing = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { LogFiles.write(app, uri, document.render()) }
                feedback = "Protokoll gespeichert."
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                feedback = "Speichern fehlgeschlagen. Bitte ein anderes Ziel wählen."
            } finally {
                writing = false
                pending = null
            }
        }
    }

    fun fail(message: String) {
        dismiss()
        feedback = message
    }

    fun clearFeedback() { feedback = null }
}

@Composable
internal fun LogExportHost(exporter: LogExporter, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) {
        exporter.finishSave(it)
    }
    LaunchedEffect(exporter.feedback) {
        exporter.feedback?.let {
            onMessage(it)
            exporter.clearFeedback()
        }
    }
    val document = exporter.pending ?: return
    var sharing by remember(document) { mutableStateOf(false) }
    val busy = sharing || exporter.writing
    val close = { if (!busy) exporter.dismiss() }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(document.title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(document.filename, style = MaterialTheme.typography.labelLarge)
                Text(document.notice)
                Button(onClick = { exporter.requestSave { picker.launch(it) } }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth()) { Text(if (exporter.writing) "Speichert …" else "Speichern") }
                OutlinedButton(onClick = {
                    sharing = true
                    scope.launch {
                        try {
                            val send = withContext(Dispatchers.IO) {
                                LogFiles.share(context.applicationContext, document.filename, document.render())
                            }
                            context.startActivity(Intent.createChooser(send, "Protokoll teilen"))
                            exporter.dismiss()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            exporter.fail("Teilen fehlgeschlagen. Bitte die Datei speichern.")
                        } finally {
                            sharing = false
                        }
                    }
                }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Teilen") }
            }
        },
        confirmButton = { TextButton(onClick = close, enabled = !busy) { Text("Abbrechen") } }
    )
}

@Composable
internal fun BusLogPanel(
    counts: BusLogCounts,
    canMark: Boolean,
    onMark: (Boolean) -> Unit,
    onExport: () -> Unit,
    onClear: () -> Unit
) {
    var confirmClear by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Busprotokoll", style = MaterialTheme.typography.titleMedium)
            Text(counts.summary(), style = MaterialTheme.typography.bodyMedium)
            Text(
                if (canMark) "Kurz vor dem Verstellen am Wandregler markieren. Marken senden nichts an die Heizung."
                else "Für Temperaturtests den Monitor starten. Vor App-Neustart oder Gateway-Wechsel exportieren.",
                style = MaterialTheme.typography.bodySmall
            )
            if (canMark) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton({ onMark(true) }, Modifier.weight(1f)) { Text("Marke +") }
                    OutlinedButton({ onMark(false) }, Modifier.weight(1f)) { Text("Marke −") }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = onExport, enabled = counts.telegrams > 0, modifier = Modifier.weight(1f)) {
                    Text("Datei exportieren")
                }
                TextButton(onClick = { confirmClear = true }, enabled = counts.telegrams + counts.markers > 0) {
                    Text("Leeren")
                }
            }
        }
    }
    if (confirmClear) {
        AlertDialog(onDismissRequest = { confirmClear = false },
            title = { Text("Busprotokoll leeren?") },
            text = { Text("Die Telegramme und Marken im Speicher werden gelöscht. Lerndaten und Zuordnungen bleiben erhalten.") },
            confirmButton = {
                TextButton(onClick = { confirmClear = false; onClear() }) { Text("Jetzt leeren") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Abbrechen") } }
        )
    }
}
