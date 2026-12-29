package de.cekay.mertenknx.knx

import android.content.Context
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.Query
import de.cekay.mertenknx.logging.LogLevel
import de.cekay.mertenknx.logging.RemoteDebugLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

object KnxInventoryRepository {

    private const val PREFS_NAME = "merten_knx_inventory"
    private const val KEY_SAVED_DEVICES = "saved_knx_gateways_v1"

    fun loadLocalDevices(context: Context): List<DiscoveredKnxDevice> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SAVED_DEVICES, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(jsonToDevice(obj))
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveLocalDevices(context: Context, devices: List<DiscoveredKnxDevice>) {
        val arr = JSONArray()
        devices.take(30).forEach { dev ->
            arr.put(deviceToJson(dev))
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SAVED_DEVICES, arr.toString())
            .apply()
    }

    suspend fun syncDevicesToCloudIfSignedIn(devices: List<DiscoveredKnxDevice>) = withContext(Dispatchers.IO) {
        val user = FirebaseAuth.getInstance().currentUser ?: return@withContext
        if (devices.isEmpty()) return@withContext
        val db = RemoteDebugLogger.firestoreDb()

        for (dev in devices.take(25)) {
            val safeGatewayId = dev.id.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(128).ifBlank { "knx_gw" }
            val payload = mapOf(
                "ownerId" to user.uid.take(128),
                "gatewayId" to safeGatewayId,
                "friendlyName" to dev.friendlyName.ifBlank { "KNX Gateway" }.take(120),
                "ipAddress" to dev.ipAddress.ifBlank { "0.0.0.0" }.take(64),
                "port" to dev.port.coerceIn(1, 65535),
                "individualAddress" to dev.individualAddress.ifBlank { "0.0.0" }.take(32),
                "macAddress" to dev.macAddress.ifBlank { "unbekannt" }.take(32),
                "serialNumberHex" to dev.serialNumberHex.ifBlank { "0000:00000000" }.take(32),
                "vendorName" to dev.vendorName.ifBlank { "KNX Hersteller" }.take(120),
                "detectedModelHint" to dev.detectedModelHint.ifBlank { "KNXnet/IP Gateway" }.take(120),
                "matchTier" to dev.matchTier.name,
                "topologyRole" to dev.topologyRole.ifBlank { "KNX/IP-Schnittstelle" }.take(120),
                "supportsRouting" to dev.supportsRouting,
                "supportsTunnelling" to dev.supportsTunnelling,
                "supportsKnxSecure" to dev.supportsKnxSecure,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            try {
                db.collection("users")
                    .document(user.uid)
                    .collection("knx_gateways")
                    .document(safeGatewayId)
                    .set(payload)
                    .await()
            } catch (t: Throwable) {
                RemoteDebugLogger.log(
                    LogLevel.WARN,
                    "CloudInventory",
                    "Gateway-Sync Warnung (${dev.ipAddress}): ${t.message?.take(100)}"
                )
            }
        }
    }

    suspend fun fetchCloudDevicesIfSignedIn(): List<DiscoveredKnxDevice> = withContext(Dispatchers.IO) {
        val user = FirebaseAuth.getInstance().currentUser ?: return@withContext emptyList()
        return@withContext try {
            val snap = RemoteDebugLogger.firestoreDb()
                .collection("users")
                .document(user.uid)
                .collection("knx_gateways")
                .orderBy("updatedAt", Query.Direction.DESCENDING)
                .limit(25)
                .get()
                .await()

            snap.documents.mapNotNull { doc ->
                val tierStr = doc.getString("matchTier") ?: MertenMatchTier.STANDARD_KNX_GATEWAY.name
                val tier = runCatching { MertenMatchTier.valueOf(tierStr) }
                    .getOrDefault(MertenMatchTier.STANDARD_KNX_GATEWAY)
                val families = buildList {
                    add(KnxServiceFamilyInfo(0x02, "Core", 1))
                    if (doc.getBoolean("supportsTunnelling") == true) {
                        add(KnxServiceFamilyInfo(0x04, "Tunneling", 1))
                    }
                    if (doc.getBoolean("supportsRouting") == true) {
                        add(KnxServiceFamilyInfo(0x05, "Routing", 1))
                    }
                    if (doc.getBoolean("supportsKnxSecure") == true) {
                        add(KnxServiceFamilyInfo(0x09, "KNX IP Secure", 1, requiresSecurity = true))
                    }
                }
                DiscoveredKnxDevice(
                    id = doc.getString("gatewayId") ?: doc.id,
                    ipAddress = doc.getString("ipAddress") ?: return@mapNotNull null,
                    port = (doc.getLong("port") ?: 3671L).toInt(),
                    friendlyName = doc.getString("friendlyName") ?: "KNX Gateway",
                    individualAddress = doc.getString("individualAddress") ?: "0.0.0",
                    topologyRole = doc.getString("topologyRole") ?: "KNX/IP-Schnittstelle",
                    knxMedium = "TP1 (KNX Busleitung)",
                    serialNumberHex = doc.getString("serialNumberHex") ?: "0000:00000000",
                    knxManufacturerCode = null,
                    macAddress = doc.getString("macAddress") ?: "unbekannt",
                    multicastAddress = KnxProtocolParser.KNX_MULTICAST_IP,
                    projectInstallationId = 0,
                    programmingModeActive = false,
                    serviceFamilies = families,
                    discoveryVectors = setOf("Cloud-Inventar"),
                    vendorName = doc.getString("vendorName") ?: "KNX Hersteller",
                    detectedModelHint = doc.getString("detectedModelHint") ?: "KNXnet/IP Gateway",
                    matchTier = tier,
                    matchReasons = listOf("Aus Cloud-Inventar geladen (zuletzt erkannt)"),
                    lastSeenLabel = "Cloud"
                )
            }
        } catch (t: Throwable) {
            RemoteDebugLogger.log(LogLevel.WARN, "CloudInventory", "Cloud-Inventar Abruf fehlgeschlagen: ${t.message}")
            emptyList()
        }
    }

    fun formatExportReport(device: DiscoveredKnxDevice, lan: LocalLanSnapshot, appName: String): String {
        return buildString {
            appendLine("=== $appName · KNX-Anlagenbericht ===")
            appendLine("Gerätename (ETS): ${device.friendlyName}")
            appendLine("Modell / Typ:     ${device.detectedModelHint}")
            appendLine("Hersteller:       ${device.vendorName} [${device.matchTier.badgeLabel}]")
            appendLine("IP-Endpunkt:      ${device.ipAddress}:${device.port} (TCP: ${if (device.tcpKnxSupported) "erreichbar" else "nicht bestätigt"})")
            if (lan.isConnectedToLan && !NetworkEnvironmentInspector.isInSubnet(
                    lan.localIpv4, lan.cidrPrefix, device.ipAddress
                )
            ) {
                appendLine("Hinweis: IP außerhalb des lokalen Subnetzes. Direkte Erreichbarkeit separat prüfen.")
            }
            appendLine("Phys. Adresse:    ${device.individualAddress} (${device.topologyRole})")
            appendLine("Medium:           ${device.knxMedium}")
            appendLine("MAC-Adresse:      ${device.macAddress}")
            appendLine("KNX Seriennummer: ${device.serialNumberHex}")
            appendLine("Multicast-IP:     ${device.multicastAddress}")
            appendLine("Programmiermodus: ${if (device.programmingModeActive) "AKTIV (LED an)" else "Inaktiv"}")
            device.busVoltageOk?.let { ok ->
                appendLine("TP1 Busspannung:  ${if (ok) "OK (Bus aktiv)" else "STÖRUNG (Keine Busspannung!)"}")
            }
            if (device.serviceFamilies.isNotEmpty()) {
                val svcs = device.serviceFamilies.joinToString(", ") {
                    "${it.name} v${it.version}" + if (it.requiresSecurity) " [Secure]" else ""
                }
                appendLine("KNX Dienste:      $svcs")
            }
            if (device.additionalTunnelAddresses.isNotEmpty()) {
                appendLine("Tunnel-Adressen:  ${device.additionalTunnelAddresses.joinToString(", ")}")
            }
            if (device.tunnelSlots.isNotEmpty()) {
                val freeCount = device.tunnelSlots.count { it.isFree }
                appendLine("Tunnel-Kanäle:    $freeCount/${device.tunnelSlots.size} frei")
            }
            device.ipConfigSummary?.let { appendLine("IP-Konfig:        $it") }
            device.httpWebUiUrl?.let { appendLine("Web-Interface:    $it ${device.httpServerTitle?.let { t -> "($t)" }.orEmpty()}") }
            device.lastTunnelTest?.let { appendLine("Tunnel-Test:      ${it.summary}") }
            appendLine("Erkannt über:     ${device.discoveryVectors.joinToString(", ")}")
            appendLine("Lokales Subnetz:  ${lan.subnetCidrLabel} (${lan.interfaceName})")
            appendLine()
            appendLine("--- Home Assistant / YAML Vorlage ---")
            appendLine("knx:")
            if (device.supportsTunnelling) {
                appendLine("  tunneling:")
                appendLine("    host: \"${device.ipAddress}\"")
                appendLine("    port: ${device.port}")
                if (device.tcpKnxSupported && device.supportsKnxSecure) {
                    appendLine("    route_back: false")
                    appendLine("    # KNX IP Secure aktiv: knxkeys-Datei in HA hinterlegen")
                }
            } else if (device.supportsRouting) {
                appendLine("  routing:")
                appendLine("    multicast_group: \"${device.multicastAddress}\"")
            }
        }
    }

    internal fun deviceToJson(d: DiscoveredKnxDevice): JSONObject {
        return JSONObject().apply {
            put("id", d.id)
            put("ipAddress", d.ipAddress)
            put("port", d.port)
            put("friendlyName", d.friendlyName)
            put("individualAddress", d.individualAddress)
            put("topologyRole", d.topologyRole)
            put("knxMedium", d.knxMedium)
            put("serialNumberHex", d.serialNumberHex)
            put("macAddress", d.macAddress)
            put("multicastAddress", d.multicastAddress)
            put("vendorName", d.vendorName)
            put("detectedModelHint", d.detectedModelHint)
            put("matchTier", d.matchTier.name)
            put("httpWebUiUrl", d.httpWebUiUrl ?: "")
            put("httpServerTitle", d.httpServerTitle ?: "")
            put("tcpKnxSupported", d.tcpKnxSupported)
            put("lastSeenLabel", d.lastSeenLabel)
            put("supportsTunnelling", d.supportsTunnelling)
            put("supportsRouting", d.supportsRouting)
            put("supportsKnxSecure", d.supportsKnxSecure)
            put("tunnelSecure", d.serviceFamilies.any { it.familyId == 4 && it.requiresSecurity })
            put("routingSecure", d.serviceFamilies.any { it.familyId == 5 && it.requiresSecurity })
        }
    }

    internal fun jsonToDevice(o: JSONObject): DiscoveredKnxDevice {
        val tier = runCatching { MertenMatchTier.valueOf(o.optString("matchTier")) }
            .getOrDefault(MertenMatchTier.STANDARD_KNX_GATEWAY)
        val families = buildList {
            add(KnxServiceFamilyInfo(0x02, "Core", 1))
            if (o.optBoolean("supportsTunnelling", true)) add(KnxServiceFamilyInfo(0x04, "Tunneling", 1, o.optBoolean("tunnelSecure")))
            if (o.optBoolean("supportsRouting", false)) add(KnxServiceFamilyInfo(0x05, "Routing", 1, o.optBoolean("routingSecure")))
            if (o.optBoolean("supportsKnxSecure", false)) add(KnxServiceFamilyInfo(0x09, "KNX IP Secure", 1, true))
        }
        return DiscoveredKnxDevice(
            id = o.optString("id"),
            ipAddress = o.optString("ipAddress"),
            port = o.optInt("port", 3671),
            friendlyName = o.optString("friendlyName", "KNX Gateway"),
            individualAddress = o.optString("individualAddress", "0.0.0"),
            topologyRole = o.optString("topologyRole", "KNX/IP-Schnittstelle"),
            knxMedium = o.optString("knxMedium", "TP1 (KNX Busleitung)"),
            serialNumberHex = o.optString("serialNumberHex", "0000:00000000"),
            knxManufacturerCode = null,
            macAddress = o.optString("macAddress", "unbekannt"),
            multicastAddress = o.optString("multicastAddress", KnxProtocolParser.KNX_MULTICAST_IP),
            projectInstallationId = 0,
            programmingModeActive = false,
            serviceFamilies = families,
            httpWebUiUrl = o.optString("httpWebUiUrl").takeIf { it.isNotBlank() },
            httpServerTitle = o.optString("httpServerTitle").takeIf { it.isNotBlank() },
            tcpKnxSupported = o.optBoolean("tcpKnxSupported", false),
            discoveryVectors = setOf("Gespeichert"),
            vendorName = o.optString("vendorName", "KNX Hersteller"),
            detectedModelHint = o.optString("detectedModelHint", "KNXnet/IP Gateway"),
            matchTier = tier,
            matchReasons = listOf("Zuletzt lokal gespeichert"),
            lastSeenLabel = o.optString("lastSeenLabel", "Cache")
        )
    }
}
