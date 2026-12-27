package de.cekay.mertenknx.knx

enum class MertenMatchTier(val badgeLabel: String, val sortPriority: Int) {
    MERTEN_DIRECT("Merten / Schneider KNX", 0),
    MERTEN_OEM_COMPATIBLE("Merten OEM-Plattform", 1),
    STANDARD_KNX_GATEWAY("KNXnet/IP Gateway", 2)
}

data class KnxServiceFamilyInfo(
    val familyId: Int,
    val name: String,
    val version: Int,
    val requiresSecurity: Boolean = false
)

data class KnxTunnelSlot(
    val individualAddress: String,
    val isFree: Boolean,
    val isAuthorized: Boolean,
    val isUsable: Boolean
)

data class TunnelTestResult(
    val timestampLabel: String,
    val success: Boolean,
    val latencyMs: Long,
    val assignedAddress: String?,
    val channelId: Int?,
    val statusCode: Int,
    val summary: String
)

data class DiscoveredKnxDevice(
    val id: String,
    val ipAddress: String,
    val port: Int = 3671,
    val friendlyName: String,
    val individualAddress: String,
    val topologyRole: String,
    val knxMedium: String,
    val serialNumberHex: String,
    val knxManufacturerCode: Int?,
    val macAddress: String,
    val multicastAddress: String,
    val projectInstallationId: Int,
    val programmingModeActive: Boolean,
    val busVoltageOk: Boolean? = null,
    val maxApduLength: Int? = null,
    val maskVersionHex: String? = null,
    val serviceFamilies: List<KnxServiceFamilyInfo> = emptyList(),
    val additionalTunnelAddresses: List<String> = emptyList(),
    val tunnelSlots: List<KnxTunnelSlot> = emptyList(),
    val ipConfigSummary: String? = null,
    val httpWebUiUrl: String? = null,
    val httpServerTitle: String? = null,
    val tcpKnxSupported: Boolean = false,
    val discoveryVectors: Set<String> = emptySet(),
    val vendorName: String,
    val detectedModelHint: String,
    val matchTier: MertenMatchTier,
    val matchReasons: List<String> = emptyList(),
    val responseTimeMs: Long = 0L,
    val lastSeenLabel: String = "",
    val lastTunnelTest: TunnelTestResult? = null
) {
    val supportsTunnelling: Boolean
        get() = serviceFamilies.any { it.familyId == 0x04 }

    val supportsRouting: Boolean
        get() = serviceFamilies.any { it.familyId == 0x05 }

    val supportsKnxSecure: Boolean
        get() = serviceFamilies.any { it.familyId == 0x09 || it.requiresSecurity }

    val supportsObjectServerBaos: Boolean
        get() = serviceFamilies.any { it.familyId == 0x08 }
}

data class KnxBusTelegram(
    val id: String,
    val timestampLabel: String,
    val sourceAddress: String,
    val destinationAddress: String,
    val isGroupAddress: Boolean,
    val apciType: String,
    val decodedValue: String,
    val rawHex: String,
    val viaTransport: String,
    // Empty for reads, one low-six-bit value for inline data, unsigned octets otherwise.
    val payload: List<Int> = emptyList(),
    val inlineValue: Boolean = false
)

data class LocalLanSnapshot(
    val isConnectedToLan: Boolean,
    val transportLabel: String,
    val interfaceName: String,
    val localIpv4: String,
    val cidrPrefix: Int,
    val subnetCidrLabel: String,
    val broadcastIpv4: String,
    val gatewayIpv4: String
)
