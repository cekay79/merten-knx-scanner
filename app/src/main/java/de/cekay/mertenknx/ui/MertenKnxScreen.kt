package de.cekay.mertenknx.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import de.cekay.mertenknx.BuildConfig
import de.cekay.mertenknx.auth.GoogleAuthHelper
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.KnxBusTelegram
import de.cekay.mertenknx.knx.KnxInventoryRepository
import de.cekay.mertenknx.knx.LocalLanSnapshot
import de.cekay.mertenknx.knx.MertenMatchTier
import de.cekay.mertenknx.logging.DebugLogEntry
import de.cekay.mertenknx.logging.LogLevel
import de.cekay.mertenknx.logging.RemoteDebugLogger
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MertenKnxScreen(
    activity: Activity,
    vm: KnxScannerViewModel = viewModel()
) {
    val uiState by vm.uiState.collectAsState()
    val logs by RemoteDebugLogger.logs.collectAsState()
    val currentUser by RemoteDebugLogger.currentUser.collectAsState()
    val cloudStatus by RemoteDebugLogger.cloudStatus.collectAsState()
    val cloudCount by RemoteDebugLogger.cloudSyncedCount.collectAsState()

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                vm.refreshLanInfo()
                vm.resumePendingOtaInstallIfPermitted()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun copyToClipboard(label: String, text: String, toastMessage: String) {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        scope.launch { snackbarHostState.showSnackbar(toastMessage) }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                title = {
                    Column {
                        Text(
                            text = "Merten KNX Scanner",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        val mertenCount = uiState.devices.count {
                            it.matchTier != MertenMatchTier.STANDARD_KNX_GATEWAY
                        }
                        Text(
                            text = when {
                                uiState.isScanning -> "Suche Merten KNX im Netzwerk..."
                                mertenCount > 0 -> "$mertenCount Merten/OEM-Anlage(n) erkannt • v${BuildConfig.VERSION_NAME}"
                                uiState.devices.isNotEmpty() -> "${uiState.devices.size} KNX-Gateway(s) erkannt • v${BuildConfig.VERSION_NAME}"
                                else -> "Build #${BuildConfig.VERSION_CODE} • ${uiState.lanSnapshot.transportLabel}"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    FilledTonalButton(
                        onClick = {
                            selectedTab = 0
                            vm.startAutomaticScan()
                        },
                        enabled = !uiState.isScanning,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.padding(end = 8.dp)
                    ) {
                        if (uiState.isScanning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "Scan",
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (uiState.isScanning) "Scannt..." else "Scan")
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.Search, contentDescription = "Scanner") },
                    label = { Text("Anlagen (${uiState.devices.size})") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.PlayArrow, contentDescription = "Live-Bus") },
                    label = {
                        Text(
                            if (uiState.isBusMonitorRunning) "Bus LIVE (${uiState.telegrams.size})"
                            else "Bus-Monitor"
                        )
                    }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.Settings, contentDescription = "Cloud & OTA") },
                    label = { Text("OTA & Cloud") }
                )
            }
        }
    ) { innerPadding ->
        when (selectedTab) {
            0 -> DiscoveryTabContent(
                modifier = Modifier.padding(innerPadding),
                uiState = uiState,
                onStartScan = { vm.startAutomaticScan() },
                onManualIpChanged = { vm.updateManualTargetIp(it) },
                onTestTunnel = { vm.runTunnelHandshakeTest(it) },
                onOpenBusMonitor = { device ->
                    selectedTab = 1
                    vm.startBusMonitor(device)
                },
                onCopyReport = { device ->
                    val report = KnxInventoryRepository.formatExportReport(device, uiState.lanSnapshot)
                    copyToClipboard(
                        "Merten KNX Bericht",
                        report,
                        "KNX-Bericht & Home-Assistant YAML kopiert!"
                    )
                },
                onOpenWebUi = { url ->
                    runCatching {
                        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    }
                }
            )

            1 -> BusMonitorTabContent(
                modifier = Modifier.padding(innerPadding),
                uiState = uiState,
                onSelectDevice = { vm.selectMonitorDevice(it) },
                onStartMonitor = { vm.startBusMonitor() },
                onStopMonitor = { vm.stopBusMonitor() },
                onClearTelegrams = { vm.clearTelegrams() },
                onTriggerScan = {
                    selectedTab = 0
                    vm.startAutomaticScan()
                }
            )

            2 -> OtaAndCloudTabContent(
                modifier = Modifier.padding(innerPadding),
                activity = activity,
                uiState = uiState,
                currentUserName = currentUser?.displayName ?: currentUser?.email,
                isSignedIn = currentUser != null,
                cloudStatus = cloudStatus,
                cloudSyncedCount = cloudCount,
                logs = logs,
                onCheckOta = { vm.checkForOtaUpdate() },
                onInstallOta = { vm.downloadAndInstallOta() },
                onGoogleSignIn = {
                    scope.launch {
                        val res = GoogleAuthHelper.signInWithGoogle(activity)
                        res.onSuccess {
                            vm.syncCloudInventoryAfterSignIn()
                            snackbarHostState.showSnackbar("Mit Google Cloud verbunden (${BuildConfig.FIRESTORE_DB_ID})")
                        }.onFailure { err ->
                            snackbarHostState.showSnackbar(err.message ?: "Anmeldung fehlgeschlagen")
                        }
                    }
                },
                onGoogleSignOut = {
                    GoogleAuthHelper.signOut()
                    scope.launch { snackbarHostState.showSnackbar("Abgemeldet") }
                },
                onCopyLogs = {
                    copyToClipboard(
                        "Merten KNX Logs",
                        RemoteDebugLogger.formatLogsForClipboard(),
                        "Debug-Logs in Zwischenablage kopiert"
                    )
                },
                onClearLogs = {
                    scope.launch { RemoteDebugLogger.clearCloudAndLocalLogs() }
                }
            )
        }
    }
}

@Composable
private fun DiscoveryTabContent(
    modifier: Modifier,
    uiState: KnxScannerUiState,
    onStartScan: () -> Unit,
    onManualIpChanged: (String) -> Unit,
    onTestTunnel: (DiscoveredKnxDevice) -> Unit,
    onOpenBusMonitor: (DiscoveredKnxDevice) -> Unit,
    onCopyReport: (DiscoveredKnxDevice) -> Unit,
    onOpenWebUi: (String) -> Unit
) {
    var showManualTarget by rememberSaveable { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            LanOverviewCard(
                lan = uiState.lanSnapshot,
                manualIp = uiState.manualTargetIp,
                showManualIp = showManualTarget,
                onToggleManualIp = { showManualTarget = !showManualTarget },
                onManualIpChanged = onManualIpChanged,
                onScanManual = onStartScan
            )
        }

        item {
            ScanStatusCard(
                uiState = uiState,
                onStartScan = onStartScan
            )
        }

        if (uiState.devices.isEmpty() && !uiState.isScanning) {
            item {
                EmptyDiscoveryGuideCard(
                    lan = uiState.lanSnapshot,
                    onRetry = onStartScan,
                    onExpandManualIp = { showManualTarget = true }
                )
            }
        } else {
            items(uiState.devices, key = { it.id }) { device ->
                DiscoveredDeviceCard(
                    device = device,
                    isTestingTunnel = uiState.testingTunnelDeviceId == device.id,
                    onTestTunnel = { onTestTunnel(device) },
                    onOpenBusMonitor = { onOpenBusMonitor(device) },
                    onCopyReport = { onCopyReport(device) },
                    onOpenWebUi = device.httpWebUiUrl?.let { url -> { onOpenWebUi(url) } }
                )
            }
        }
    }
}

@Composable
private fun LanOverviewCard(
    lan: LocalLanSnapshot,
    manualIp: String,
    showManualIp: Boolean,
    onToggleManualIp: () -> Unit,
    onManualIpChanged: (String) -> Unit,
    onScanManual: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(
                                if (lan.isConnectedToLan) Color(0xFF10B981)
                                else MaterialTheme.colorScheme.error
                            )
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (lan.isConnectedToLan) {
                            "${lan.transportLabel} aktiv (${lan.interfaceName})"
                        } else {
                            "Kein lokales WLAN/Ethernet aktiv"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Text(
                    text = if (showManualIp) "Ziel-IP ausblenden" else "+ Ziel-IP (VPN/VLAN)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.clickable { onToggleManualIp() }
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                MetricMiniColumn("Smartphone-IP", lan.localIpv4)
                MetricMiniColumn("Subnetz", lan.subnetCidrLabel)
                MetricMiniColumn("Gateway", lan.gatewayIpv4)
            }

            AnimatedVisibility(visible = showManualIp) {
                Column(modifier = Modifier.padding(top = 12.dp)) {
                    OutlinedTextField(
                        value = manualIp,
                        onValueChange = onManualIpChanged,
                        label = { Text("Optionale KNX-Gateway IP (z. B. 192.168.10.20)") },
                        placeholder = { Text("Für anderes VLAN oder Fritz!Box WireGuard VPN") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (manualIp.isNotBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        FilledTonalButton(
                            onClick = onScanManual,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Ziel-IP ${manualIp.trim()} + Subnetz prüfen")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScanStatusCard(
    uiState: KnxScannerUiState,
    onStartScan: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
        ),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = "Automatische 4-Stufen Merten KNX-Erkennung",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = uiState.scanPhaseLabel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
            )

            if (uiState.isScanning) {
                Spacer(modifier = Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { uiState.scanProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(4.dp))
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "UDP 3671 Multicast • Core v2 • Subnetz-Unicast • SSDP/mDNS\n" +
                        "Pakete: ${uiState.packetsSent} gesendet • ${uiState.responsesReceived} KNX-Antworten",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 15.sp
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = onStartScan,
                enabled = !uiState.isScanning,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    if (uiState.isScanning) "Netzwerk wird gescannt..."
                    else "Merten KNX Anlage automatisch erkennen"
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiscoveredDeviceCard(
    device: DiscoveredKnxDevice,
    isTestingTunnel: Boolean,
    onTestTunnel: () -> Unit,
    onOpenBusMonitor: () -> Unit,
    onCopyReport: () -> Unit,
    onOpenWebUi: (() -> Unit)?
) {
    var expandedDetails by rememberSaveable(device.id) {
        mutableStateOf(device.matchTier != MertenMatchTier.STANDARD_KNX_GATEWAY)
    }

    val accentColor = when (device.matchTier) {
        MertenMatchTier.MERTEN_DIRECT -> Color(0xFF10B981)
        MertenMatchTier.MERTEN_OEM_COMPATIBLE -> Color(0xFF38BDF8)
        MertenMatchTier.STANDARD_KNX_GATEWAY -> Color(0xFF94A3B8)
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = if (device.matchTier == MertenMatchTier.MERTEN_DIRECT) 1.5.dp else 1.dp,
            color = accentColor.copy(alpha = 0.55f)
        ),
        shape = RoundedCornerShape(18.dp)
    ) {
        Column(modifier = Modifier.padding(15.dp)) {
            // Top Badge Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    color = accentColor.copy(alpha = 0.18f),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = "✓ ${device.matchTier.badgeLabel}",
                        color = accentColor,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (device.responseTimeMs > 0) {
                        Text(
                            text = "${device.responseTimeMs} ms",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = device.friendlyName,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "${device.detectedModelHint} • ${device.vendorName}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary
            )

            // Critical alerts: Programming mode active or Bus voltage error!
            if (device.programmingModeActive) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    color = Color(0xFFF59E0B).copy(alpha = 0.2f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.Warning,
                            contentDescription = null,
                            tint = Color(0xFFF59E0B),
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "ETS Programmiermodus ist am Gerät AKTIV (rote Prog-LED leuchtet)!",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFFDE68A)
                        )
                    }
                }
            }

            if (device.busVoltageOk == false) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    color = MaterialTheme.colorScheme.error.copy(alpha = 0.2f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "⚠ KNX TP1 Busspannungs-Fehler vom Gateway gemeldet!",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(8.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Core Key-Value Grid
            Surface(
                color = MaterialTheme.colorScheme.background.copy(alpha = 0.55f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    KeyValRow("IP-Endpunkt", "${device.ipAddress}:${device.port}" + if (device.tcpKnxSupported) " (UDP + TCP)" else " (UDP)")
                    KeyValRow("Phys. KNX-Adresse", "${device.individualAddress} • ${device.topologyRole}")
                    KeyValRow("MAC / Serien-Nr.", "${device.macAddress} • ${device.serialNumberHex}")
                    device.busVoltageOk?.let { ok ->
                        KeyValRow("TP1 Busspannung", if (ok) "OK (29V KNX-Bus aktiv)" else "Keine Busspannung!")
                    }
                    if (device.tunnelSlots.isNotEmpty()) {
                        val free = device.tunnelSlots.count { it.isFree }
                        KeyValRow("Tunnel-Kanäle", "$free von ${device.tunnelSlots.size} Kanälen frei")
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Service Family Chips
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                device.serviceFamilies.forEach { svc ->
                    ProtocolBadge(
                        text = "${svc.name} v${svc.version}" + if (svc.requiresSecurity) " 🔒" else "",
                        highlight = svc.familyId == 0x04 || svc.familyId == 0x05 || svc.familyId == 0x09
                    )
                }
                if (device.tcpKnxSupported) {
                    ProtocolBadge(text = "TCP 3671", highlight = false)
                }
                device.discoveryVectors.forEach { vec ->
                    ProtocolBadge(text = vec, highlight = false)
                }
            }

            // Tunnel test result banner
            device.lastTunnelTest?.let { test ->
                Spacer(modifier = Modifier.height(10.dp))
                val testColor = if (test.success) Color(0xFF10B981) else Color(0xFFF59E0B)
                Surface(
                    color = testColor.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (test.success) Icons.Default.CheckCircle else Icons.Default.Info,
                            contentDescription = null,
                            tint = testColor,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "[${test.timestampLabel}] ${test.summary}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            // Expandable Hardware & Merten Fingerprint Details
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = if (expandedDetails) "▲ Technische Details & Merten-Signatur ausblenden"
                else "▼ Technische Details, Tunnel-Slots & Merten-Signatur anzeigen",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier
                    .clickable { expandedDetails = !expandedDetails }
                    .padding(vertical = 4.dp)
            )

            AnimatedVisibility(visible = expandedDetails) {
                Column(
                    modifier = Modifier.padding(top = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                    Spacer(modifier = Modifier.height(2.dp))
                    KeyValRow("KNX Medium", device.knxMedium)
                    KeyValRow("Routing Multicast", device.multicastAddress)
                    device.ipConfigSummary?.let { KeyValRow("IP-Zuweisung", it) }
                    device.maxApduLength?.let { KeyValRow("Max. APDU-Länge", "$it Bytes") }
                    device.maskVersionHex?.let { KeyValRow("Maskenversion", it) }
                    device.httpServerTitle?.let { KeyValRow("Web-Controller", it) }
                    if (device.additionalTunnelAddresses.isNotEmpty()) {
                        KeyValRow("Tunnel-Adressen", device.additionalTunnelAddresses.joinToString(", "))
                    }
                    if (device.tunnelSlots.isNotEmpty()) {
                        Text(
                            text = "Tunnel-Slot Belegung:",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            device.tunnelSlots.forEach { slot ->
                                val slotColor = if (slot.isFree) Color(0xFF10B981) else Color(0xFFF59E0B)
                                Surface(
                                    color = slotColor.copy(alpha = 0.16f),
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Text(
                                        text = "${slot.individualAddress}: ${if (slot.isFree) "FREI" else "BELEGT"}",
                                        color = slotColor,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }
                    }

                    Text(
                        text = "Erkennungsmerkmale:",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                    device.matchReasons.forEach { reason ->
                        Text(
                            text = "• $reason",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Action Buttons Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = onTestTunnel,
                    enabled = !isTestingTunnel,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                ) {
                    if (isTestingTunnel) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    Text("⚡ Tunnel-Test", style = MaterialTheme.typography.labelMedium)
                }

                Button(
                    onClick = onOpenBusMonitor,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                ) {
                    Text("📡 Live-Bus", style = MaterialTheme.typography.labelMedium)
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onCopyReport,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Bericht / YAML", style = MaterialTheme.typography.labelMedium)
                }

                if (onOpenWebUi != null) {
                    OutlinedButton(
                        onClick = onOpenWebUi,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                    ) {
                        Text("🌐 Web-UI öffnen", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyDiscoveryGuideCard(
    lan: LocalLanSnapshot,
    onRetry: () -> Unit,
    onExpandManualIp: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Noch kein Merten KNX IP-Gateway im aktuellen Subnetz geantwortet",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Prüfpunkte für Merten KNX Anlagen:\n" +
                    "1. Ist dein Smartphone im selben Heim-WLAN (${lan.subnetCidrLabel}) wie der Schaltschrank-Switch (kein Gäste-WLAN)?\n" +
                    "2. Besitzt deine Merten KNX-Anlage eine IP-Schnittstelle (z. B. Merten KNX/IP-Router REG-K, KNX/IP-Interface REG-K, SpaceLogic KNX IP, Wiser for KNX oder spaceLYnk)?\n" +
                    "3. Leuchtet die grüne Betriebs-/LAN-LED am Merten IP-Modul im Verteiler?\n" +
                    "4. Liegt das KNX-Gateway in einem eigenen IoT-VLAN oder hinter VPN? Dann gib oben die Ziel-IP manuell ein.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 18.sp
            )
            Spacer(modifier = Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = onRetry, modifier = Modifier.weight(1f)) {
                    Text("Erneut scannen")
                }
                OutlinedButton(onClick = onExpandManualIp, modifier = Modifier.weight(1f)) {
                    Text("Ziel-IP eingeben")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BusMonitorTabContent(
    modifier: Modifier,
    uiState: KnxScannerUiState,
    onSelectDevice: (DiscoveredKnxDevice) -> Unit,
    onStartMonitor: () -> Unit,
    onStopMonitor: () -> Unit,
    onClearTelegrams: () -> Unit,
    onTriggerScan: () -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Live KNX Bus-Monitor",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Surface(
                        color = Color(0xFF10B981).copy(alpha = 0.18f),
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = "🔒 100% READ-ONLY",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF10B981),
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = uiState.busMonitorStatus,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (uiState.devices.isEmpty()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    FilledTonalButton(onClick = onTriggerScan, modifier = Modifier.fillMaxWidth()) {
                        Text("Zuerst Merten KNX Gateway im Netzwerk suchen")
                    }
                } else {
                    Spacer(modifier = Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        uiState.devices.forEach { dev ->
                            val isSelected = uiState.selectedMonitorDevice?.id == dev.id
                            AssistChip(
                                onClick = { onSelectDevice(dev) },
                                label = {
                                    Text(
                                        "${dev.friendlyName} (${dev.ipAddress})",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                colors = AssistChipDefaults.assistChipColors(
                                    containerColor = if (isSelected) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    }
                                )
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (uiState.isBusMonitorRunning) {
                            Button(
                                onClick = onStopMonitor,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error
                                ),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Monitor trennen")
                            }
                        } else {
                            Button(
                                onClick = onStartMonitor,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Bus-Monitor starten")
                            }
                        }

                        if (uiState.telegrams.isNotEmpty()) {
                            OutlinedButton(onClick = onClearTelegrams) {
                                Icon(Icons.Default.Delete, contentDescription = "Leeren", modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        if (uiState.telegrams.isEmpty()) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f)
                ),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = if (uiState.isBusMonitorRunning) {
                        "Warte auf KNX-Telegramme vom Bus... Drücke jetzt z. B. einen Merten-Wandtaster oder warte auf ein Temperatur-Telegramm."
                    } else {
                        "Starte den Read-Only Bus-Monitor, um Live-Gruppentelegramme (z. B. Merten Taster, Dimmer, Jalousien & Raumthermostate) in Echtzeit zu sehen. Es werden niemals Schreibbefehle gesendet."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(uiState.telegrams, key = { it.id }) { tg ->
                    TelegramRowCard(tg)
                }
            }
        }
    }
}

@Composable
private fun TelegramRowCard(tg: KnxBusTelegram) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "${tg.sourceAddress}  →  ${tg.destinationAddress}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "${tg.timestampLabel} • ${tg.viaTransport}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.height(3.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "${tg.apciType}: ${tg.decodedValue}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Text(
                text = "cEMI: ${tg.rawHex}",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun OtaAndCloudTabContent(
    modifier: Modifier,
    activity: Activity,
    uiState: KnxScannerUiState,
    currentUserName: String?,
    isSignedIn: Boolean,
    cloudStatus: String,
    cloudSyncedCount: Int,
    logs: List<DebugLogEntry>,
    onCheckOta: () -> Unit,
    onInstallOta: () -> Unit,
    onGoogleSignIn: () -> Unit,
    onGoogleSignOut: () -> Unit,
    onCopyLogs: () -> Unit,
    onClearLogs: () -> Unit
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. 1-Tap OTA Update Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        text = "1-Tap In-App OTA Updater",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Repo: ${BuildConfig.GITHUB_REPO} (Branch '${BuildConfig.OTA_RELEASE_TAG}')",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = uiState.otaStatusText,
                        style = MaterialTheme.typography.bodySmall
                    )

                    uiState.otaReleaseInfo?.takeIf { it.releaseNotes.isNotBlank() }?.let { info ->
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Changelog: ${info.releaseNotes}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }

                    if (uiState.isDownloadingOta) {
                        Spacer(modifier = Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { uiState.otaDownloadPercent / 100f },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = onCheckOta,
                            enabled = !uiState.isCheckingOta && !uiState.isDownloadingOta,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("🔄 Auf neues Build prüfen")
                        }

                        if (uiState.otaReleaseInfo?.isUpdateAvailable == true) {
                            Button(
                                onClick = onInstallOta,
                                enabled = !uiState.isDownloadingOta,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("🚀 Jetzt installieren")
                            }
                        }
                    }
                }
            }
        }

        // 2. Optional Google Sign-In & Cloud Backup Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.AccountCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(
                                text = "Cloud-Inventar & Smartphone-Diagnose",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = cloudStatus,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    if (isSignedIn) {
                        Text(
                            text = "Angemeldet als ${currentUserName ?: "Google-Nutzer"} • $cloudSyncedCount Diagnose-Logs synchronisiert",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(onClick = onGoogleSignOut, modifier = Modifier.fillMaxWidth()) {
                            Text("Von Cloud-Sync abmelden")
                        }
                    } else {
                        Text(
                            text = "Optional: Mit Google anmelden, um erkannte Merten KNX Gateways und Diagnose-Logs verschlüsselt in ${BuildConfig.FIRESTORE_DB_ID} zu sichern.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        FilledTonalButton(onClick = onGoogleSignIn, modifier = Modifier.fillMaxWidth()) {
                            Text("Mit Google verbinden (1-Tap)")
                        }
                    }
                }
            }
        }

        // 3. Live Debug Console Header
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Diagnose-Protokoll (${logs.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onCopyLogs,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("📋 Kopieren", style = MaterialTheme.typography.labelSmall)
                    }
                    OutlinedButton(
                        onClick = onClearLogs,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("Leeren", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }

        items(logs.take(40), key = { it.id }) { entry ->
            val levelColor = when (entry.level) {
                LogLevel.INFO -> Color(0xFF38BDF8)
                LogLevel.WARN -> Color(0xFFF59E0B)
                LogLevel.ERROR, LogLevel.CRASH -> Color(0xFFF87171)
            }
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text(
                        text = "[${entry.timestampLabel}] ${entry.level}/${entry.tag}" +
                            if (entry.syncedToCloud) " • CLOUD" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = levelColor,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = entry.message,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricMiniColumn(label: String, value: String) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun KeyValRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.38f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(0.62f)
        )
    }
}

@Composable
private fun ProtocolBadge(text: String, highlight: Boolean) {
    val bg = if (highlight) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val fg = if (highlight) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        color = bg,
        shape = RoundedCornerShape(6.dp)
    ) {
        Text(
            text = text,
            color = fg,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
        )
    }
}
