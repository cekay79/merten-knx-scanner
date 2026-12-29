package de.cekay.mertenknx.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import de.cekay.mertenknx.control.ClimateSelection
import de.cekay.mertenknx.control.ControlState
import de.cekay.mertenknx.control.climateDiagnosis
import de.cekay.mertenknx.control.linked

@Composable
internal fun ClimateDiagnosisDialog(state: ControlState, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("Wohnzimmer & Küche") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (state.loading) {
                    Text("Zuordnungen werden geladen …")
                } else {
                    val diagnosis = state.climateDiagnosis()
                    Text(diagnosis.controller?.let { "Regler · ${it.label}" } ?: "Kein Regler zugeordnet",
                        Modifier.testTag("climate.controller").semantics { heading() },
                        style = MaterialTheme.typography.titleMedium)
                    if (diagnosis.controllerConflict) {
                        Text("Zuordnungskonflikt", Modifier.testTag("climate.conflict"),
                            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.tertiary)
                        val reason = when {
                            diagnosis.missingTarget -> "Schon die Verschiebung im Wohnzimmer hat Vorrang."
                            diagnosis.offset.selected.isEmpty() -> "Schon der Sollwert im Wohnzimmer hat Vorrang."
                            else -> "Der Wohnzimmerregler hat Vorrang."
                        }
                        Text("$reason Auch bei einer Sperre wechselt die Übersicht nicht zum Küchenregler.")
                    }
                    when {
                        diagnosis.missingTarget -> Text("Zur Verschiebung fehlt der Sollwert im selben Raum. " +
                            "Die Regelung bleibt gesperrt.", color = MaterialTheme.colorScheme.error)
                        diagnosis.offset.selected.isNotEmpty() -> Text("Der Sollwert dient als Rückmeldung. " +
                            "Änderungen sind nur über die Verschiebung desselben Reglers möglich.")
                        diagnosis.controller != null -> Text("Am gewählten Regler ist nur der Sollwert zugeordnet. " +
                            "Ein absoluter Sollwert benötigt keine Verschiebung.")
                    }
                    for (selection in listOf(diagnosis.target, diagnosis.offset, diagnosis.actual, diagnosis.heat)) {
                        HorizontalDivider()
                        ClimateRow(selection, state)
                    }
                    HorizontalDivider()
                    Text("Alle Adressen bleiben gespeichert. Die Auswahl ist keine Schreibfreigabe. " +
                        "Zum Prüfen in „Zuhause“ den Raumnamen beim Licht antippen.",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("climate.close")) { Text("Schließen") }
        }
    )
}

@Composable
private fun ClimateRow(selection: ClimateSelection, state: ControlState) {
    val slot = selection.slot
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(slot.label, style = MaterialTheme.typography.labelLarge)
        val selected = selection.selected
        val source = when {
            selected.isEmpty() -> "Nicht zugeordnet"
            selected.size > 1 -> "${selection.room.label} · Mehrdeutig · ${selected.joinToString { it.address }}"
            state.linked(selection.room, slot) == null ->
                "${selection.room.label} · ${selected.single().address} · Funktion nicht eindeutig gefunden"
            else -> "${selection.room.label} · ${selected.single().address}"
        }
        Text(source, Modifier.testTag("climate.selected.$slot"), color = MaterialTheme.colorScheme.onSurface)
        for (binding in selection.ignored) {
            Text("Nicht verwendet · ${binding.room.label} · ${binding.address}",
                Modifier.testTag("climate.ignored.$slot"), style = MaterialTheme.typography.bodySmall)
        }
    }
}
