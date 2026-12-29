package de.cekay.mertenknx.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import de.cekay.mertenknx.control.ControlState
import de.cekay.mertenknx.control.climateDiagnosis

internal enum class ExpertPage(val label: String, val icon: ImageVector) {
    DEVICES("Anlagen", Icons.Default.Search),
    LIVE("Live-Bus", Icons.Default.PlayArrow),
    LEARN("Lernen", Icons.Default.Star),
    OTA("OTA & Cloud", Icons.Default.Refresh)
}

@Composable
internal fun ExpertMenu(
    onExpert: (ExpertPage) -> Unit,
    onDetails: (() -> Unit)? = null,
    dashboard: ControlState? = null,
    extras: @Composable ColumnScope.(dismiss: () -> Unit) -> Unit = {}
) {
    var open by remember { mutableStateOf(false) }
    var showDiagnosis by rememberSaveable { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.testTag("home.menu")) {
            Icon(Icons.Default.Settings, contentDescription = "Expertenmenü",
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false },
            modifier = Modifier.widthIn(min = 224.dp)) {
            Text("Experten", Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            if (onDetails != null) {
                DropdownMenuItem(text = { Text("Alle Funktionen") },
                    leadingIcon = { Icon(Icons.Default.List, null) },
                    onClick = { open = false; onDetails() }, modifier = Modifier.testTag("home.details"))
            }
            if (dashboard != null) {
                val warn = !dashboard.loading && dashboard.climateDiagnosis().run { controllerConflict || missingTarget }
                DropdownMenuItem(
                    text = { Text("Reglerzuordnung") },
                    leadingIcon = {
                        if (warn) Icon(Icons.Default.Warning, "Zuordnung prüfen", tint = MaterialTheme.colorScheme.tertiary)
                        else Icon(Icons.Default.Info, null)
                    },
                    onClick = { open = false; showDiagnosis = true },
                    modifier = Modifier.testTag("home.climate")
                )
            }
            ExpertPage.entries.forEach { page ->
                DropdownMenuItem(text = { Text(page.label) }, leadingIcon = { Icon(page.icon, null) },
                    onClick = { open = false; onExpert(page) }, modifier = Modifier.testTag("expert.$page"))
            }
            extras { open = false }
        }
    }
    // Keep the dashboard mounted. Navigating away would close its control connection.
    if (showDiagnosis && dashboard != null) {
        ClimateDiagnosisDialog(dashboard) { showDiagnosis = false }
    }
}
