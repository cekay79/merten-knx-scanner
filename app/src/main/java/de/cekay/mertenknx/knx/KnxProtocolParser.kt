package de.cekay.mertenknx.knx

import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.pow

data class ParsedKnxDiscoveryFrame(
    val serviceType: Int,
    val controlEndpointIp: String?,
    val controlEndpointPort: Int?,
    val friendlyName: String,
    val individualAddress: String,
    val knxMedium: String,
    val programmingModeActive: Boolean,
    val projectInstallationId: Int,
    val serialNumberHex: String,
    val explicitManufacturerCode: Int?,
    val multicastAddress: String,
    val macAddress: String,
    val busVoltageOk: Boolean?,
    val maxApduLength: Int?,
    val maskVersionHex: String?,
    val serviceFamilies: List<KnxServiceFamilyInfo>,
    val additionalTunnelAddresses: List<String>,
    val tunnelSlots: List<KnxTunnelSlot>,
    val ipConfigSummary: String?
)

data class ParsedConnectResponse(
    val channelId: Int,
    val statusCode: Int,
    val assignedIndividualAddress: String?,
    val statusMessage: String
)

data class ParsedTunnellingEnvelope(
    val channelId: Int,
    val sequenceCounter: Int,
    val telegram: KnxBusTelegram?
)

object KnxProtocolParser {

    const val KNX_HEADER_SIZE = 0x06
    const val KNX_VERSION_10 = 0x10
    const val KNX_PORT = 3671
    const val KNX_MULTICAST_IP = "224.0.23.12"

    const val SERVICE_SEARCH_REQUEST = 0x0201
    const val SERVICE_SEARCH_RESPONSE = 0x0202
    const val SERVICE_DESCRIPTION_REQUEST = 0x0203
    const val SERVICE_DESCRIPTION_RESPONSE = 0x0204
    const val SERVICE_CONNECT_REQUEST = 0x0205
    const val SERVICE_CONNECT_RESPONSE = 0x0206
    const val SERVICE_CONNECTIONSTATE_REQUEST = 0x0207
    const val SERVICE_CONNECTIONSTATE_RESPONSE = 0x0208
    const val SERVICE_DISCONNECT_REQUEST = 0x0209
    const val SERVICE_DISCONNECT_RESPONSE = 0x020A
    const val SERVICE_SEARCH_REQUEST_EXTENDED = 0x020B
    const val SERVICE_SEARCH_RESPONSE_EXTENDED = 0x020C
    const val SERVICE_TUNNELLING_REQUEST = 0x0420
    const val SERVICE_TUNNELLING_ACK = 0x0421
    const val SERVICE_ROUTING_INDICATION = 0x0530

    private const val HPAI_IPV4_UDP = 0x01

    private const val DIB_DEVICE_INFO = 0x01
    private const val DIB_SUPP_SVC_FAMILIES = 0x02
    private const val DIB_IP_CONFIG = 0x03
    private const val DIB_IP_CUR_CONFIG = 0x04
    private const val DIB_KNX_ADDRESSES = 0x05
    private const val DIB_SEC_SUPP_SVC_FAMILIES = 0x06
    private const val DIB_TUNNELLING_INFO = 0x07
    private const val DIB_EXT_DEVICE_INFO = 0x08
    private const val DIB_MFR_DATA = 0xFE

    fun buildSearchRequest(localIpv4: ByteArray, localPort: Int): ByteArray {
        return buildHpaiServiceFrame(SERVICE_SEARCH_REQUEST, localIpv4, localPort)
    }

    /**
     * Builds KNXnet/IP Core v2 Extended Search Request (0x020B).
     * When [requestExtendedDibs] is true, appends SRP 0x04 (REQUEST_DIBS)
     * requesting device info, service families, configured and current IP settings,
     * KNX addresses, secured families,
     * tunnelling info (0x07) and extended device info (0x08).
     */
    fun buildSearchRequestExtended(
        localIpv4: ByteArray,
        localPort: Int,
        requestExtendedDibs: Boolean = false
    ): ByteArray {
        require(localIpv4.size == 4) { "IPv4 address must be 4 bytes" }
        val srpBytes = if (requestExtendedDibs) {
            byteArrayOf(
                0x0A, // SRP block length (2 + 8 DIB codes)
                0x04, // REQUEST_DIBS, optional
                DIB_DEVICE_INFO.toByte(),
                DIB_SUPP_SVC_FAMILIES.toByte(),
                DIB_IP_CONFIG.toByte(),
                DIB_IP_CUR_CONFIG.toByte(),
                DIB_KNX_ADDRESSES.toByte(),
                DIB_SEC_SUPP_SVC_FAMILIES.toByte(),
                DIB_TUNNELLING_INFO.toByte(),
                DIB_EXT_DEVICE_INFO.toByte()
            )
        } else {
            ByteArray(0)
        }
        val totalLen = 14 + srpBytes.size
        val out = ByteArray(totalLen)
        out[0] = KNX_HEADER_SIZE.toByte()
        out[1] = KNX_VERSION_10.toByte()
        out[2] = ((SERVICE_SEARCH_REQUEST_EXTENDED ushr 8) and 0xFF).toByte()
        out[3] = (SERVICE_SEARCH_REQUEST_EXTENDED and 0xFF).toByte()
        out[4] = ((totalLen ushr 8) and 0xFF).toByte()
        out[5] = (totalLen and 0xFF).toByte()
        writeHpai(out, 6, localIpv4, localPort)
        if (srpBytes.isNotEmpty()) {
            System.arraycopy(srpBytes, 0, out, 14, srpBytes.size)
        }
        return out
    }

    fun buildDescriptionRequest(localIpv4: ByteArray, localPort: Int): ByteArray {
        return buildHpaiServiceFrame(SERVICE_DESCRIPTION_REQUEST, localIpv4, localPort)
    }

    fun buildTunnelConnectRequest(localIpv4: ByteArray, localPort: Int): ByteArray {
        require(localIpv4.size == 4) { "IPv4 address must be 4 bytes" }
        val totalLen = 26
        val out = ByteArray(totalLen)
        out[0] = KNX_HEADER_SIZE.toByte()
        out[1] = KNX_VERSION_10.toByte()
        out[2] = ((SERVICE_CONNECT_REQUEST ushr 8) and 0xFF).toByte()
        out[3] = (SERVICE_CONNECT_REQUEST and 0xFF).toByte()
        out[4] = 0x00
        out[5] = totalLen.toByte()
        // Control endpoint HPAI
        writeHpai(out, 6, localIpv4, localPort)
        // Data endpoint HPAI
        writeHpai(out, 14, localIpv4, localPort)
        // CRI: length=4, type=0x04 (TUNNEL_CONNECTION), layer=0x02 (TUNNEL_LINKLAYER), reserved=0x00
        out[22] = 0x04
        out[23] = 0x04
        out[24] = 0x02
        out[25] = 0x00
        return out
    }

    fun buildConnectionStateRequest(channelId: Int, localIpv4: ByteArray, localPort: Int): ByteArray {
        val totalLen = 16
        val out = ByteArray(totalLen)
        out[0] = KNX_HEADER_SIZE.toByte()
        out[1] = KNX_VERSION_10.toByte()
        out[2] = ((SERVICE_CONNECTIONSTATE_REQUEST ushr 8) and 0xFF).toByte()
        out[3] = (SERVICE_CONNECTIONSTATE_REQUEST and 0xFF).toByte()
        out[4] = 0x00
        out[5] = totalLen.toByte()
        out[6] = (channelId and 0xFF).toByte()
        out[7] = 0x00
        writeHpai(out, 8, localIpv4, localPort)
        return out
    }

    fun buildDisconnectRequest(channelId: Int, localIpv4: ByteArray, localPort: Int): ByteArray {
        val totalLen = 16
        val out = ByteArray(totalLen)
        out[0] = KNX_HEADER_SIZE.toByte()
        out[1] = KNX_VERSION_10.toByte()
        out[2] = ((SERVICE_DISCONNECT_REQUEST ushr 8) and 0xFF).toByte()
        out[3] = (SERVICE_DISCONNECT_REQUEST and 0xFF).toByte()
        out[4] = 0x00
        out[5] = totalLen.toByte()
        out[6] = (channelId and 0xFF).toByte()
        out[7] = 0x00
        writeHpai(out, 8, localIpv4, localPort)
        return out
    }

    fun buildTunnellingAck(channelId: Int, sequenceCounter: Int, status: Int = 0x00): ByteArray {
        return byteArrayOf(
            KNX_HEADER_SIZE.toByte(),
            KNX_VERSION_10.toByte(),
            0x04,
            0x21,
            0x00,
            0x0A,
            0x04,
            (channelId and 0xFF).toByte(),
            (sequenceCounter and 0xFF).toByte(),
            (status and 0xFF).toByte()
        )
    }

    private fun buildHpaiServiceFrame(serviceType: Int, localIpv4: ByteArray, localPort: Int): ByteArray {
        require(localIpv4.size == 4) { "IPv4 address must be 4 bytes" }
        val out = ByteArray(14)
        out[0] = KNX_HEADER_SIZE.toByte()
        out[1] = KNX_VERSION_10.toByte()
        out[2] = ((serviceType ushr 8) and 0xFF).toByte()
        out[3] = (serviceType and 0xFF).toByte()
        out[4] = 0x00
        out[5] = 0x0E
        writeHpai(out, 6, localIpv4, localPort)
        return out
    }

    private fun writeHpai(target: ByteArray, offset: Int, ipv4: ByteArray, port: Int) {
        target[offset] = 0x08
        target[offset + 1] = HPAI_IPV4_UDP.toByte()
        System.arraycopy(ipv4, 0, target, offset + 2, 4)
        target[offset + 6] = ((port ushr 8) and 0xFF).toByte()
        target[offset + 7] = (port and 0xFF).toByte()
    }

    fun parseDiscoveryFrame(raw: ByteArray, length: Int = raw.size): ParsedKnxDiscoveryFrame? {
        if (length < 8 || raw.size < length) return null
        val headerLen = raw[0].toInt() and 0xFF
        val protoVersion = raw[1].toInt() and 0xFF
        if (headerLen != KNX_HEADER_SIZE || (protoVersion != 0x10 && protoVersion != 0x20)) return null

        val serviceType = readUInt16(raw, 2)
        // The socket reuses a larger receive buffer. Never complete a truncated
        // datagram from stale bytes, even if the device DIB already fits.
        val effectiveLen = readUInt16(raw, 4)
        if (effectiveLen !in headerLen..length) return null

        if (serviceType != SERVICE_SEARCH_RESPONSE &&
            serviceType != SERVICE_SEARCH_RESPONSE_EXTENDED &&
            serviceType != SERVICE_DESCRIPTION_RESPONSE
        ) {
            return null
        }

        var offset = headerLen
        var controlIp: String? = null
        var controlPort: Int? = null

        // SEARCH_RESPONSE (0x0202) and SEARCH_RESPONSE_EXTENDED (0x020C) start with an HPAI block;
        // DESCRIPTION_RESPONSE (0x0204) begins directly with DIB blocks!
        if (serviceType == SERVICE_SEARCH_RESPONSE || serviceType == SERVICE_SEARCH_RESPONSE_EXTENDED) {
            if (offset + 8 > effectiveLen) return null
            val hpaiLen = raw[offset].toInt() and 0xFF
            if (hpaiLen != 8 || (raw[offset + 1].toInt() and 0xFF) != HPAI_IPV4_UDP) return null
            val rawIp = formatIpv4(raw, offset + 2)
            val rawPort = readUInt16(raw, offset + 6)
            if (rawIp != "0.0.0.0") controlIp = rawIp
            if (rawPort > 0) controlPort = rawPort
            offset += hpaiLen
        }

        var friendlyName = ""
        var individualAddress = "0.0.0"
        var mediumCode = 0
        var programmingModeActive = false
        var projectInstallationId = 0
        var serialNumberHex = ""
        var explicitMfrCode: Int? = null
        var multicastAddress = KNX_MULTICAST_IP
        var macAddress = ""
        var busVoltageOk: Boolean? = null
        var maxApduLength: Int? = null
        var maskVersionHex: String? = null
        var ipConfigSummary: String? = null

        val baseFamilies = linkedMapOf<Int, KnxServiceFamilyInfo>()
        val securedFamilyIds = mutableSetOf<Int>()
        val additionalAddresses = mutableListOf<String>()
        val tunnelSlots = mutableListOf<KnxTunnelSlot>()
        var parsedDeviceInfo = false

        while (offset < effectiveLen) {
            if (offset + 2 > effectiveLen) return null
            val dibLen = raw[offset].toInt() and 0xFF
            if (dibLen < 2 || offset + dibLen > effectiveLen) return null
            val dibType = raw[offset + 1].toInt() and 0xFF

            when (dibType) {
                DIB_DEVICE_INFO -> {
                    if (dibLen >= 54) {
                        parsedDeviceInfo = true
                        mediumCode = raw[offset + 2].toInt() and 0xFF
                        val devStatus = raw[offset + 3].toInt() and 0xFF
                        programmingModeActive = (devStatus and 0x01) != 0
                        individualAddress = formatIndividualAddress(readUInt16(raw, offset + 4))
                        projectInstallationId = readUInt16(raw, offset + 6)
                        serialNumberHex = formatSerialNumber(raw, offset + 8)
                        multicastAddress = formatIpv4(raw, offset + 14)
                        macAddress = formatMac(raw, offset + 18)
                        friendlyName = decodeFriendlyName(raw, offset + 24, 30)
                    }
                }

                DIB_SUPP_SVC_FAMILIES -> {
                    var i = offset + 2
                    while (i + 1 < offset + dibLen) {
                        val famId = raw[i].toInt() and 0xFF
                        val famVer = raw[i + 1].toInt() and 0xFF
                        baseFamilies[famId] = KnxServiceFamilyInfo(
                            familyId = famId,
                            name = formatServiceFamilyName(famId),
                            version = famVer
                        )
                        i += 2
                    }
                }

                DIB_SEC_SUPP_SVC_FAMILIES -> {
                    var i = offset + 2
                    while (i + 1 < offset + dibLen) {
                        val famId = raw[i].toInt() and 0xFF
                        val secVer = raw[i + 1].toInt() and 0xFF
                        securedFamilyIds += famId
                        if (!baseFamilies.containsKey(famId)) {
                            baseFamilies[famId] = KnxServiceFamilyInfo(
                                familyId = famId,
                                name = formatServiceFamilyName(famId),
                                version = secVer,
                                requiresSecurity = true
                            )
                        }
                        i += 2
                    }
                    // Presence of DIB 0x06 implies KNX IP Security support
                    if (!baseFamilies.containsKey(0x09) && dibLen > 2) {
                        baseFamilies[0x09] = KnxServiceFamilyInfo(
                            familyId = 0x09,
                            name = formatServiceFamilyName(0x09),
                            version = 1,
                            requiresSecurity = true
                        )
                    }
                }

                DIB_IP_CONFIG -> {
                    if (dibLen >= 16) {
                        val mask = formatIpv4(raw, offset + 6)
                        val gw = formatIpv4(raw, offset + 10)
                        val assign = raw[offset + 15].toInt() and 0xFF
                        val mode = formatIpAssignment(assign)
                        if (ipConfigSummary == null) {
                            ipConfigSummary = "$mode • Subnetz $mask • Gateway $gw"
                        }
                    }
                }

                DIB_IP_CUR_CONFIG -> {
                    if (dibLen >= 20) {
                        val mask = formatIpv4(raw, offset + 6)
                        val gw = formatIpv4(raw, offset + 10)
                        val dhcpServer = formatIpv4(raw, offset + 14)
                        val assign = raw[offset + 18].toInt() and 0xFF
                        val mode = formatIpAssignment(assign, dhcpServer)
                        ipConfigSummary = "$mode • Maske $mask • GW $gw"
                    }
                }

                DIB_KNX_ADDRESSES -> {
                    // [2..3] is main device IA, subsequent 2-byte entries are additional tunneling IAs
                    var i = offset + 2
                    while (i + 1 < offset + dibLen) {
                        val addr = formatIndividualAddress(readUInt16(raw, i))
                        if (addr != individualAddress && addr !in additionalAddresses) {
                            additionalAddresses += addr
                        }
                        i += 2
                    }
                }

                DIB_EXT_DEVICE_INFO -> {
                    if (dibLen >= 8) {
                        val mediumStatus = raw[offset + 2].toInt() and 0xFF
                        busVoltageOk = (mediumStatus and 0x01) == 0
                        val apdu = readUInt16(raw, offset + 4)
                        if (apdu > 0) maxApduLength = apdu
                        val maskVer = readUInt16(raw, offset + 6)
                        if (maskVer > 0) {
                            maskVersionHex = "0x" + maskVer.toString(16).uppercase(Locale.ROOT).padStart(4, '0')
                        }
                    }
                }

                DIB_TUNNELLING_INFO -> {
                    if (dibLen >= 8 && dibLen % 4 == 0) {
                        val apdu = readUInt16(raw, offset + 2)
                        if (apdu > 0 && maxApduLength == null) maxApduLength = apdu
                        var i = offset + 4
                        while (i + 3 < offset + dibLen) {
                            val slotIa = formatIndividualAddress(readUInt16(raw, i))
                            // ISO 22510 Fig. 59: bits 15..3 are reserved and normally set.
                            val flags = readUInt16(raw, i + 2)
                            val isUsable = (flags and 0x04) != 0
                            val isAuthorized = (flags and 0x02) != 0
                            val isFree = (flags and 0x01) != 0
                            tunnelSlots += KnxTunnelSlot(
                                individualAddress = slotIa,
                                isFree = isFree,
                                isAuthorized = isAuthorized,
                                isUsable = isUsable
                            )
                            if (slotIa !in additionalAddresses) {
                                additionalAddresses += slotIa
                            }
                            i += 4
                        }
                    }
                }

                DIB_MFR_DATA -> {
                    if (dibLen >= 4) {
                        val code = readUInt16(raw, offset + 2)
                        if (code > 0) explicitMfrCode = code
                    }
                }
            }

            offset += dibLen
        }

        if (!parsedDeviceInfo) return null

        val mergedFamilies = baseFamilies.values.map { fam ->
            if (fam.familyId in securedFamilyIds) fam.copy(requiresSecurity = true) else fam
        }.sortedBy { it.familyId }

        return ParsedKnxDiscoveryFrame(
            serviceType = serviceType,
            controlEndpointIp = controlIp,
            controlEndpointPort = controlPort,
            friendlyName = friendlyName.ifBlank { "KNXnet/IP Gerät ($individualAddress)" },
            individualAddress = individualAddress,
            knxMedium = formatKnxMedium(mediumCode),
            programmingModeActive = programmingModeActive,
            projectInstallationId = projectInstallationId,
            serialNumberHex = serialNumberHex,
            explicitManufacturerCode = explicitMfrCode,
            multicastAddress = multicastAddress,
            macAddress = macAddress,
            // Only a TP1 connection has an associated wired bus status.
            busVoltageOk = if (mediumCode == 0x02) busVoltageOk else null,
            maxApduLength = maxApduLength,
            maskVersionHex = maskVersionHex,
            serviceFamilies = mergedFamilies,
            // The address DIB may precede the device DIB in extended responses.
            additionalTunnelAddresses = additionalAddresses.filterNot { it == individualAddress },
            tunnelSlots = tunnelSlots,
            ipConfigSummary = ipConfigSummary
        )
    }

    fun parseConnectResponse(raw: ByteArray, length: Int = raw.size): ParsedConnectResponse? {
        if (length < 8 || raw.size < length) return null
        if ((raw[0].toInt() and 0xFF) != KNX_HEADER_SIZE) return null
        val serviceType = readUInt16(raw, 2)
        if (serviceType != SERVICE_CONNECT_RESPONSE) return null

        val channelId = raw[6].toInt() and 0xFF
        val status = raw[7].toInt() and 0xFF
        if (status != 0x00) {
            return ParsedConnectResponse(
                channelId = channelId,
                statusCode = status,
                assignedIndividualAddress = null,
                statusMessage = describeConnectStatus(status)
            )
        }

        // Data endpoint HPAI starts at 8, CRD follows after HPAI
        var assignedIa: String? = null
        if (length >= 20) {
            val hpaiLen = raw[8].toInt() and 0xFF
            val crdOffset = 8 + hpaiLen
            if (crdOffset + 4 <= length) {
                val crdLen = raw[crdOffset].toInt() and 0xFF
                val connType = raw[crdOffset + 1].toInt() and 0xFF
                if (crdLen >= 4 && connType == 0x04) {
                    assignedIa = formatIndividualAddress(readUInt16(raw, crdOffset + 2))
                }
            }
        }

        return ParsedConnectResponse(
            channelId = channelId,
            statusCode = 0x00,
            assignedIndividualAddress = assignedIa,
            statusMessage = "OK (Tunnel-Kanal #$channelId${assignedIa?.let { ", IA $it" }.orEmpty()})"
        )
    }

    fun parseTunnellingOrRoutingTelegram(
        raw: ByteArray,
        length: Int = raw.size
    ): Pair<ParsedTunnellingEnvelope?, KnxBusTelegram?> {
        if (length < 10 || raw.size < length) return null to null
        if ((raw[0].toInt() and 0xFF) != KNX_HEADER_SIZE) return null to null
        val serviceType = readUInt16(raw, 2)

        return when (serviceType) {
            SERVICE_TUNNELLING_REQUEST -> {
                val connHeaderLen = raw[6].toInt() and 0xFF
                if (connHeaderLen < 4 || 6 + connHeaderLen >= length) return null to null
                val channelId = raw[7].toInt() and 0xFF
                val seq = raw[8].toInt() and 0xFF
                val cemiOffset = 6 + connHeaderLen
                val telegram = parseCemiTelegram(
                    raw = raw,
                    cemiOffset = cemiOffset,
                    endExclusive = length,
                    viaTransport = "Tunnel #$channelId"
                )
                ParsedTunnellingEnvelope(channelId, seq, telegram) to telegram
            }

            SERVICE_ROUTING_INDICATION -> {
                val telegram = parseCemiTelegram(
                    raw = raw,
                    cemiOffset = 6,
                    endExclusive = length,
                    viaTransport = "IP-Routing"
                )
                null to telegram
            }

            else -> null to null
        }
    }

    fun parseCemiTelegram(
        raw: ByteArray,
        cemiOffset: Int,
        endExclusive: Int,
        viaTransport: String
    ): KnxBusTelegram? {
        if (cemiOffset + 9 > endExclusive) return null
        val messageCode = raw[cemiOffset].toInt() and 0xFF
        // L_Data.ind = 0x29, L_Data.con = 0x2E, L_Data.req = 0x11
        if (messageCode != 0x29 && messageCode != 0x2E && messageCode != 0x11) return null

        val addInfoLen = raw[cemiOffset + 1].toInt() and 0xFF
        val base = cemiOffset + 2 + addInfoLen
        if (base + 8 > endExclusive) return null

        val ctrl2 = raw[base + 1].toInt() and 0xFF
        val isGroupAddress = (ctrl2 and 0x80) != 0
        val srcIa = formatIndividualAddress(readUInt16(raw, base + 2))
        val dstWord = readUInt16(raw, base + 4)
        val dstFormatted = if (isGroupAddress) {
            formatGroupAddress3Level(dstWord)
        } else {
            formatIndividualAddress(dstWord)
        }

        val npduLen = raw[base + 6].toInt() and 0xFF
        val tpciApciHi = raw[base + 7].toInt() and 0xFF
        if (base + 8 >= endExclusive) {
            // Transport control frame without APCI
            return null
        }
        val apciLo = raw[base + 8].toInt() and 0xFF
        val apci10Bit = ((tpciApciHi and 0x03) shl 8) or apciLo
        val apciGroupOp = apci10Bit and 0x03C0

        val apciLabel = when (apciGroupOp) {
            0x0000 -> "GroupRead"
            0x0040 -> "GroupResponse"
            0x0080 -> "GroupWrite"
            else -> "APCI 0x${apci10Bit.toString(16).uppercase(Locale.ROOT)}"
        }

        val payloadBytesCount = (npduLen - 1).coerceAtLeast(0)
        val payloadStart = base + 9
        val payloadEnd = (payloadStart + payloadBytesCount).coerceAtMost(endExclusive)
        val extraPayload = if (payloadEnd > payloadStart) {
            raw.copyOfRange(payloadStart, payloadEnd)
        } else {
            ByteArray(0)
        }

        val decodedValue = when {
            apciGroupOp == 0x0000 -> "Status-Abfrage"
            extraPayload.isEmpty() -> {
                // 6-bit small payload inside apciLo & 0x3F (e.g., DPT 1 boolean or DPT 3 dimming)
                val sixBit = apciLo and 0x3F
                when (sixBit) {
                    0 -> "AUS (0)"
                    1 -> "EIN (1)"
                    else -> "$sixBit (6-Bit 0x${sixBit.toString(16).uppercase(Locale.ROOT)})"
                }
            }
            extraPayload.size == 1 -> {
                val u8 = extraPayload[0].toInt() and 0xFF
                val pct = ((u8 * 100) / 255)
                "$u8 ($pct % • 0x${u8.toString(16).uppercase(Locale.ROOT).padStart(2, '0')})"
            }
            extraPayload.size == 2 -> {
                val dpt9 = decodeKnxFloat16(extraPayload[0], extraPayload[1])
                val hex = toHexString(extraPayload)
                String.format(Locale.GERMANY, "%.2f (DPT9) • %s", dpt9, hex)
            }
            else -> toHexString(extraPayload)
        }

        return KnxBusTelegram(
            id = UUID.randomUUID().toString(),
            timestampLabel = SimpleDateFormat("HH:mm:ss.SSS", Locale.GERMANY).format(Date()),
            sourceAddress = srcIa,
            destinationAddress = dstFormatted,
            isGroupAddress = isGroupAddress,
            apciType = apciLabel,
            decodedValue = decodedValue,
            rawHex = toHexString(raw.copyOfRange(cemiOffset, endExclusive)),
            viaTransport = viaTransport
        )
    }

    /**
     * Decodes 2-byte KNX Float (DPT 9.xxx, e.g., Merten Room Temperature / Lux / Humidity):
     * FloatValue = (0.01 * M) * 2^E where M is signed 12-bit two's complement and E is 4-bit exponent.
     */
    fun decodeKnxFloat16(hiByte: Byte, loByte: Byte): Double {
        val raw = ((hiByte.toInt() and 0xFF) shl 8) or (loByte.toInt() and 0xFF)
        val sign = (raw and 0x8000) != 0
        val exp = (raw ushr 11) and 0x0F
        var mantissa = raw and 0x07FF
        if (sign) {
            mantissa -= 2048
        }
        return 0.01 * mantissa * 2.0.pow(exp.toDouble())
    }

    fun formatIndividualAddress(word: Int): String {
        val area = (word ushr 12) and 0x0F
        val line = (word ushr 8) and 0x0F
        val device = word and 0xFF
        return "$area.$line.$device"
    }

    fun formatGroupAddress3Level(word: Int): String {
        val main = (word ushr 11) and 0x1F
        val middle = (word ushr 8) and 0x07
        val sub = word and 0xFF
        return "$main/$middle/$sub"
    }

    fun describeConnectStatus(status: Int): String {
        return when (status) {
            0x00 -> "Verbindung erfolgreich"
            0x21 -> "E_HOST_PROTOCOL_TYPE (0x21): Host-Protokoll nicht unterstützt"
            0x22 -> "E_VERSION_NOT_SUPPORTED (0x22): KNXnet/IP Version nicht unterstützt"
            0x24 -> "E_NO_MORE_CONNECTIONS (0x24): Alle Tunnel-Kanäle aktuell belegt (z. B. ETS / Home Assistant / Wiser)"
            0x25 -> "E_NO_MORE_UNIQUE_CONNECTIONS (0x25): Keine eindeutige Tunnel-Adresse mehr frei"
            0x26 -> "E_DATA_CONNECTION (0x26): Datenverbindung gestört"
            0x27 -> "E_KNX_CONNECTION (0x27): Kein Kontakt zum KNX TP1-Bus (Busspannung prüfen!)"
            0x28 -> "E_AUTHORISATION_ERROR (0x28): KNX IP Secure Authentifizierung erforderlich"
            0x29 -> "E_TUNNELLING_LAYER (0x29): Tunneling-Layer nicht unterstützt"
            else -> "KNX Fehlercode 0x${status.toString(16).uppercase(Locale.ROOT).padStart(2, '0')}"
        }
    }

    // IP_CONFIG advertises enabled methods, IP_CUR_CONFIG identifies the current one.
    private fun formatIpAssignment(methods: Int, server: String? = null): String {
        val labels = buildList {
            if ((methods and 0x01) != 0) add("Statisch (ETS)")
            if ((methods and 0x02) != 0) add("BootP")
            if ((methods and 0x04) != 0) add("DHCP")
            if ((methods and 0x08) != 0) add("AutoIP")
        }
        val mode = labels.joinToString(" / ").ifEmpty { "Unbekannt" }
        return if ((methods and 0x06) != 0 && server != null && server != "0.0.0.0") {
            "$mode ($server)"
        } else mode
    }

    private fun formatKnxMedium(code: Int): String {
        return when (code) {
            0x02 -> "TP1 (KNX Busleitung)"
            0x04 -> "PL110 (Powerline)"
            0x10 -> "RF (KNX Funk)"
            0x20 -> "KNX IP"
            else -> "KNX Medium 0x${code.toString(16).uppercase(Locale.ROOT)}"
        }
    }

    private fun formatServiceFamilyName(familyId: Int): String {
        return when (familyId) {
            0x02 -> "Core"
            0x03 -> "Device Mgmt"
            0x04 -> "Tunneling"
            0x05 -> "Routing"
            0x06 -> "Remote Logging"
            0x07 -> "Remote Config"
            0x08 -> "ObjectServer (BAOS)"
            0x09 -> "KNX IP Secure"
            else -> "Service 0x${familyId.toString(16).uppercase(Locale.ROOT)}"
        }
    }

    private fun readUInt16(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
    }

    private fun formatIpv4(data: ByteArray, offset: Int): String {
        return "${data[offset].toInt() and 0xFF}." +
            "${data[offset + 1].toInt() and 0xFF}." +
            "${data[offset + 2].toInt() and 0xFF}." +
            "${data[offset + 3].toInt() and 0xFF}"
    }

    private fun formatSerialNumber(data: ByteArray, offset: Int): String {
        val mfr = String.format(
            Locale.ROOT,
            "%02X%02X",
            data[offset].toInt() and 0xFF,
            data[offset + 1].toInt() and 0xFF
        )
        val rest = String.format(
            Locale.ROOT,
            "%02X%02X%02X%02X",
            data[offset + 2].toInt() and 0xFF,
            data[offset + 3].toInt() and 0xFF,
            data[offset + 4].toInt() and 0xFF,
            data[offset + 5].toInt() and 0xFF
        )
        return "$mfr:$rest"
    }

    private fun formatMac(data: ByteArray, offset: Int): String {
        return (0 until 6).joinToString(":") { idx ->
            String.format(Locale.ROOT, "%02X", data[offset + idx].toInt() and 0xFF)
        }
    }

    private fun decodeFriendlyName(data: ByteArray, offset: Int, maxLen: Int): String {
        var actualLen = 0
        while (actualLen < maxLen && offset + actualLen < data.size && data[offset + actualLen] != 0.toByte()) {
            actualLen++
        }
        if (actualLen == 0) return ""
        val slice = data.copyOfRange(offset, offset + actualLen)
        // KNXnet/IP specs define friendly name as ISO-8859-1 (Latin-1), though some v2 tools write UTF-8
        val utf8 = String(slice, StandardCharsets.UTF_8)
        return if ('\uFFFD' in utf8) {
            String(slice, StandardCharsets.ISO_8859_1).trim()
        } else {
            utf8.trim()
        }
    }

    fun toHexString(bytes: ByteArray): String {
        return bytes.joinToString(" ") { b ->
            String.format(Locale.ROOT, "%02X", b.toInt() and 0xFF)
        }
    }
}
