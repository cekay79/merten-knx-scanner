package de.cekay.mertenknx.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.cekay.mertenknx.BuildConfig
import de.cekay.mertenknx.knx.BusMonitorEvent
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.KnxBusTelegram
import de.cekay.mertenknx.knx.KnxDiagnosticClient
import de.cekay.mertenknx.knx.KnxDiscoveryEngine
import de.cekay.mertenknx.knx.KnxInventoryRepository
import de.cekay.mertenknx.knx.LocalLanSnapshot
import de.cekay.mertenknx.knx.NetworkEnvironmentInspector
import de.cekay.mertenknx.logging.LogLevel
import de.cekay.mertenknx.logging.RemoteDebugLogger
import de.cekay.mertenknx.ota.InstallAttemptResult
import de.cekay.mertenknx.ota.OtaReleaseInfo
import de.cekay.mertenknx.ota.OtaUpdateManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import de.cekay.mertenknx.knx.DiscoveryDiagnostics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import java.io.File

data class KnxScannerUiState(
    val lanSnapshot: LocalLanSnapshot = LocalLanSnapshot(
        isConnectedToLan = false,
        transportLabel = "Prüfe Netzwerk...",
        interfaceName = "-",
        localIpv4 = "0.0.0.0",
        cidrPrefix = 24,
        subnetCidrLabel = "-",
        broadcastIpv4 = "255.255.255.255",
        gatewayIpv4 = "-"
    ),
    val isScanning: Boolean = false,
    val scanPhaseLabel: String = "Bereit für automatische Merten KNX-Erkennung",
    val scanProgress: Float = 0f,
    val packetsSent: Int = 0,
    val responsesReceived: Int = 0,
    val diagnostics: DiscoveryDiagnostics = DiscoveryDiagnostics(),
    val showingInventory: Boolean = false,
    val manualTargetIp: String = "",
    val devices: List<DiscoveredKnxDevice> = emptyList(),
    val testingTunnelDeviceId: String? = null,
    // Bus Monitor state
    val selectedMonitorDevice: DiscoveredKnxDevice? = null,
    val isBusMonitorRunning: Boolean = false,
    val busMonitorStatus: String = "Kein Live-Monitor aktiv (100% Read-Only Modus)",
    val telegrams: List<KnxBusTelegram> = emptyList(),
    // OTA state
    val isCheckingOta: Boolean = false,
    val isDownloadingOta: Boolean = false,
    val otaDownloadPercent: Int = 0,
    val otaReleaseInfo: OtaReleaseInfo? = null,
    val otaStatusText: String = "Installiert: Build #${BuildConfig.VERSION_CODE} (v${BuildConfig.VERSION_NAME})",
    val pendingApkForPermissionResume: File? = null
)

class KnxScannerViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(KnxScannerUiState())
    val uiState: StateFlow<KnxScannerUiState> = _uiState.asStateFlow()

    private var scanJob: Job? = null
    private var monitorJob: Job? = null

    init {
        refreshLanInfo()
        // Preload cached devices immediately, then trigger automatic network discovery!
        val cached = KnxInventoryRepository.loadLocalDevices(application)
        if (cached.isNotEmpty()) {
            _uiState.update {
                it.copy(
                    devices = cached,
                    showingInventory = true,
                    selectedMonitorDevice = cached.firstOrNull()
                )
            }
        }
        startAutomaticScan()
    }

    fun refreshLanInfo() {
        if (_uiState.value.isScanning) return
        try {
            val lan = NetworkEnvironmentInspector.inspectActiveLan(getApplication())
            _uiState.update { it.copy(lanSnapshot = lan.snapshot) }
        } catch (e: Exception) {
            RemoteDebugLogger.log(LogLevel.WARN, "Discovery", "Netzwerkauswahl fehlgeschlagen (${e.javaClass.simpleName})")
        }
    }

    fun updateManualTargetIp(ip: String) {
        _uiState.update { it.copy(manualTargetIp = ip) }
    }

    fun startAutomaticScan() {
        if (scanJob?.isCompleted == false) return
        val manualIp = _uiState.value.manualTargetIp.trim().takeIf { it.isNotBlank() }
        val previous = _uiState.value.devices
        val previousTests = previous.associate { it.id to it.lastTunnelTest }
        scanJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isScanning = true,
                    scanProgress = 0f,
                    scanPhaseLabel = "Starte KNX-Suche …",
                    packetsSent = 0,
                    responsesReceived = 0,
                    diagnostics = DiscoveryDiagnostics(),
                    showingInventory = previous.isNotEmpty()
                )
            }
            try {
                val discovered = KnxDiscoveryEngine.runFullDiscovery(
                    context = getApplication(),
                    manualTargetIp = manualIp
                ) { progress ->
                    _uiState.update { st ->
                        val live = progress.devices.map { device ->
                            device.copy(lastTunnelTest = st.devices.find { it.id == device.id }?.lastTunnelTest
                                ?: previousTests[device.id])
                        }
                        st.copy(
                            lanSnapshot = progress.lan,
                            scanPhaseLabel = progress.phaseLabel,
                            scanProgress = progress.progressFraction,
                            packetsSent = progress.packetsSent,
                            responsesReceived = progress.responsesReceived,
                            diagnostics = progress.diagnostics,
                            devices = live.ifEmpty { st.devices },
                            showingInventory = live.isEmpty() && st.devices.isNotEmpty()
                        )
                    }
                }
                if (discovered.isNotEmpty()) {
                    val live = _uiState.value.devices
                    KnxInventoryRepository.saveLocalDevices(getApplication(), live)
                    viewModelScope.launch { KnxInventoryRepository.syncDevicesToCloudIfSignedIn(live) }
                } else if (_uiState.value.devices.isEmpty()) {
                    val cloud = withTimeoutOrNull(1_500L) {
                        KnxInventoryRepository.fetchCloudDevicesIfSignedIn()
                    }.orEmpty()
                    if (cloud.isNotEmpty()) {
                        _uiState.update { it.copy(devices = cloud, showingInventory = true) }
                    }
                }
            } catch (e: CancellationException) {
                _uiState.update { it.copy(scanPhaseLabel = "Suche abgebrochen.") }
                throw e
            } catch (e: Exception) {
                val note = "Suche fehlgeschlagen (${e.javaClass.simpleName})."
                RemoteDebugLogger.log(LogLevel.ERROR, "Discovery", note)
                _uiState.update { it.copy(scanPhaseLabel = note) }
            } finally {
                _uiState.update { st ->
                    st.copy(
                        isScanning = false,
                        selectedMonitorDevice = if (st.isBusMonitorRunning) st.selectedMonitorDevice
                        else st.devices.find { it.id == st.selectedMonitorDevice?.id } ?: st.devices.firstOrNull()
                    )
                }
            }
        }
    }

    fun stopScan() {
        scanJob?.cancel()
    }

    fun runTunnelHandshakeTest(device: DiscoveredKnxDevice) {
        if (_uiState.value.testingTunnelDeviceId != null) return
        viewModelScope.launch {
            _uiState.update { it.copy(testingTunnelDeviceId = device.id) }
            val result = try {
                KnxDiagnosticClient.testTunnelConnection(getApplication(), device)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RemoteDebugLogger.log(LogLevel.WARN, "TunnelTest", "Kein Zugriff (${e.javaClass.simpleName})")
                _uiState.update { it.copy(testingTunnelDeviceId = null, scanPhaseLabel = "Tunnel-Test fehlgeschlagen.") }
                return@launch
            }
            _uiState.update { st ->
                val updatedList = st.devices.map {
                    if (it.id == device.id) it.copy(lastTunnelTest = result) else it
                }
                st.copy(
                    testingTunnelDeviceId = null,
                    devices = updatedList,
                    selectedMonitorDevice = if (st.selectedMonitorDevice?.id == device.id) {
                        st.selectedMonitorDevice.copy(lastTunnelTest = result)
                    } else {
                        st.selectedMonitorDevice
                    }
                )
            }
        }
    }

    fun selectMonitorDevice(device: DiscoveredKnxDevice) {
        val wasRunning = _uiState.value.isBusMonitorRunning
        stopBusMonitor()
        _uiState.update { it.copy(selectedMonitorDevice = device) }
        if (wasRunning) {
            startBusMonitor(device)
        }
    }

    fun startBusMonitor(target: DiscoveredKnxDevice? = _uiState.value.selectedMonitorDevice) {
        val device = target ?: _uiState.value.devices.firstOrNull() ?: return
        stopBusMonitor()
        _uiState.update {
            it.copy(
                selectedMonitorDevice = device,
                isBusMonitorRunning = true,
                busMonitorStatus = "Starte Read-Only KNX Bus-Monitor für ${device.friendlyName}..."
            )
        }
        monitorJob = viewModelScope.launch {
            KnxDiagnosticClient.observeReadOnlyBusMonitor(getApplication(), device)
                .catch { failure ->
                    emit(BusMonitorEvent.StatusChanged("Monitor fehlgeschlagen (${failure.javaClass.simpleName}).", false))
                }
                .onCompletion { cause ->
                    if (cause == null) _uiState.update { it.copy(isBusMonitorRunning = false) }
                }
                .collect { event ->
                    when (event) {
                        is BusMonitorEvent.StatusChanged -> {
                            _uiState.update { st ->
                                st.copy(busMonitorStatus = event.statusText)
                            }
                        }
                        is BusMonitorEvent.TelegramReceived -> {
                            _uiState.update { st ->
                                st.copy(
                                    telegrams = (listOf(event.telegram) + st.telegrams).take(120)
                                )
                            }
                        }
                    }
                }
        }
    }

    fun stopBusMonitor() {
        monitorJob?.cancel()
        monitorJob = null
        _uiState.update {
            it.copy(
                isBusMonitorRunning = false,
                busMonitorStatus = "Bus-Monitor gestoppt (Tunnel sauber getrennt)"
            )
        }
    }

    fun clearTelegrams() {
        _uiState.update { it.copy(telegrams = emptyList()) }
    }

    fun syncCloudInventoryAfterSignIn() {
        viewModelScope.launch {
            val current = _uiState.value.devices
            if (current.isNotEmpty()) {
                KnxInventoryRepository.syncDevicesToCloudIfSignedIn(current)
            } else {
                val cloud = KnxInventoryRepository.fetchCloudDevicesIfSignedIn()
                if (cloud.isNotEmpty()) {
                    _uiState.update {
                        if (it.devices.isNotEmpty()) it else it.copy(
                            devices = cloud,
                            showingInventory = true,
                            selectedMonitorDevice = cloud.firstOrNull()
                        )
                    }
                }
            }
        }
    }

    fun checkForOtaUpdate() {
        if (_uiState.value.isCheckingOta || _uiState.value.isDownloadingOta) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isCheckingOta = true,
                    otaStatusText = "Prüfe GitHub Branch '${BuildConfig.OTA_RELEASE_TAG}' auf neues Build..."
                )
            }
            try {
                val info = OtaUpdateManager.fetchReleaseInfo(
                    githubRepo = BuildConfig.GITHUB_REPO,
                    releaseTag = BuildConfig.OTA_RELEASE_TAG,
                    currentVersionCode = BuildConfig.VERSION_CODE
                )
                val statusMsg = if (info.isUpdateAvailable) {
                    "Neues Build verfügbar: ${info.releaseTitle}"
                } else {
                    "Aktuellstes Build ist installiert (${info.releaseTitle})"
                }
                RemoteDebugLogger.log(LogLevel.INFO, "OTA", statusMsg)
                _uiState.update {
                    it.copy(
                        isCheckingOta = false,
                        otaReleaseInfo = info,
                        otaStatusText = statusMsg
                    )
                }
            } catch (t: Throwable) {
                val errMsg = "OTA-Prüfung: ${t.message}"
                RemoteDebugLogger.log(LogLevel.WARN, "OTA", errMsg)
                _uiState.update {
                    it.copy(
                        isCheckingOta = false,
                        otaStatusText = errMsg
                    )
                }
            }
        }
    }

    fun downloadAndInstallOta() {
        val info = _uiState.value.otaReleaseInfo ?: return
        if (_uiState.value.isDownloadingOta) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isDownloadingOta = true,
                    otaDownloadPercent = 0,
                    otaStatusText = "Lade ${info.apkFileName} herunter..."
                )
            }
            try {
                val apkFile = OtaUpdateManager.downloadApk(
                    context = getApplication(),
                    downloadUrl = info.apkDownloadUrl,
                    onProgressPercent = { pct ->
                        _uiState.update { st -> st.copy(otaDownloadPercent = pct) }
                    }
                )
                when (val res = OtaUpdateManager.triggerApkInstall(getApplication(), apkFile)) {
                    is InstallAttemptResult.InstallerLaunched -> {
                        _uiState.update {
                            it.copy(
                                isDownloadingOta = false,
                                pendingApkForPermissionResume = null,
                                otaStatusText = "Android Package-Installer geöffnet."
                            )
                        }
                    }
                    is InstallAttemptResult.NeedsInstallPermission -> {
                        _uiState.update {
                            it.copy(
                                isDownloadingOta = false,
                                pendingApkForPermissionResume = apkFile,
                                otaStatusText = "Bitte 'Unbekannte Apps installieren' erlauben — Installation startet danach automatisch."
                            )
                        }
                    }
                    is InstallAttemptResult.Failed -> {
                        _uiState.update {
                            it.copy(
                                isDownloadingOta = false,
                                otaStatusText = "Installation fehlgeschlagen: ${res.reason}"
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                RemoteDebugLogger.log(LogLevel.ERROR, "OTA", "OTA Download Fehler: ${t.message}")
                _uiState.update {
                    it.copy(
                        isDownloadingOta = false,
                        otaStatusText = "Download fehlgeschlagen: ${t.message}"
                    )
                }
            }
        }
    }

    fun resumePendingOtaInstallIfPermitted() {
        val pendingFile = _uiState.value.pendingApkForPermissionResume ?: return
        if (!OtaUpdateManager.canInstallPackages(getApplication())) return
        when (val res = OtaUpdateManager.triggerApkInstall(getApplication(), pendingFile)) {
            is InstallAttemptResult.InstallerLaunched -> {
                _uiState.update {
                    it.copy(
                        pendingApkForPermissionResume = null,
                        otaStatusText = "Berechtigung erkannt — Android Package-Installer gestartet."
                    )
                }
            }
            is InstallAttemptResult.Failed -> {
                _uiState.update {
                    it.copy(
                        pendingApkForPermissionResume = null,
                        otaStatusText = "Installer-Fehler: ${res.reason}"
                    )
                }
            }
            is InstallAttemptResult.NeedsInstallPermission -> Unit
        }
    }

    override fun onCleared() {
        super.onCleared()
        stopBusMonitor()
    }
}
