package de.cekay.mertenknx

import de.cekay.mertenknx.knx.KnxProtocolParser
import de.cekay.mertenknx.knx.KnxVendorClassifier
import de.cekay.mertenknx.knx.MertenMatchTier
import de.cekay.mertenknx.knx.NetworkEnvironmentInspector
import de.cekay.mertenknx.ota.OtaUpdateManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class KnxProtocolAndMertenTest {

    @Test
    fun `buildSearchRequest creates valid 14-byte KNXnet IP 0x0201 packet`() {
        val frame = KnxProtocolParser.buildSearchRequest(
            localIpv4 = byteArrayOf(192.toByte(), 168.toByte(), 178.toByte(), 42),
            localPort = 54321
        )
        assertEquals(14, frame.size)
        assertEquals(0x06, frame[0].toInt() and 0xFF)
        assertEquals(0x10, frame[1].toInt() and 0xFF)
        assertEquals(0x02, frame[2].toInt() and 0xFF)
        assertEquals(0x01, frame[3].toInt() and 0xFF)
        assertEquals(0x00, frame[4].toInt() and 0xFF)
        assertEquals(0x0E, frame[5].toInt() and 0xFF)
        assertEquals(0x08, frame[6].toInt() and 0xFF)
        assertEquals(0x01, frame[7].toInt() and 0xFF)
        assertEquals(192, frame[8].toInt() and 0xFF)
        assertEquals(42, frame[11].toInt() and 0xFF)
        assertEquals((54321 ushr 8) and 0xFF, frame[12].toInt() and 0xFF)
        assertEquals(54321 and 0xFF, frame[13].toInt() and 0xFF)
    }

    @Test
    fun `request DIBs includes both IP settings without altering the basic search`() {
        val ip = byteArrayOf(10, 0, 0, 9)
        val basic = KnxProtocolParser.buildSearchRequestExtended(ip, 3671)
        val extended = KnxProtocolParser.buildSearchRequestExtended(ip, 3671, requestExtendedDibs = true)
        assertEquals(14, basic.size)
        assertEquals(24, extended.size)
        assertEquals(24, extended[5].toInt())
        assertArrayEquals(basic.copyOfRange(6, 14), extended.copyOfRange(6, 14))
        assertArrayEquals(byteArrayOf(10, 4, 1, 2, 3, 4, 5, 6, 7, 8), extended.copyOfRange(14, 24))
    }

    @Test
    fun `parseDiscoveryFrame decodes Merten KNX IP Router REG-K SEARCH_RESPONSE`() {
        val packet = buildSyntheticSearchResponse(
            serviceType = KnxProtocolParser.SERVICE_SEARCH_RESPONSE,
            includeHpai = true,
            endpointIp = byteArrayOf(192.toByte(), 168.toByte(), 178.toByte(), 20),
            endpointPort = 3671,
            individualAddressWord = 0x1100, // 1.1.0 (Line coupler)
            programmingMode = true,
            serialSixBytes = byteArrayOf(0x00, 0x0C, 0x12, 0x34, 0x56, 0x78), // 0x000C = Merten
            macSixBytes = byteArrayOf(0x00, 0x0E, 0x8C.toByte(), 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte()),
            friendlyName = "KNX/IP-Router REG-K",
            serviceFamilies = listOf(0x02 to 1, 0x03 to 1, 0x04 to 1, 0x05 to 1),
            includeExtendedDibs = false
        )

        val parsed = KnxProtocolParser.parseDiscoveryFrame(packet)
        assertNotNull(parsed)
        parsed!!
        assertEquals("192.168.178.20", parsed.controlEndpointIp)
        assertEquals(3671, parsed.controlEndpointPort)
        assertEquals("1.1.0", parsed.individualAddress)
        assertEquals("TP1 (KNX Busleitung)", parsed.knxMedium)
        assertTrue(parsed.programmingModeActive)
        assertEquals("000C:12345678", parsed.serialNumberHex)
        assertEquals("00:0E:8C:AA:BB:CC", parsed.macAddress)
        assertEquals("KNX/IP-Router REG-K", parsed.friendlyName)
        assertEquals(4, parsed.serviceFamilies.size)

        val classification = KnxVendorClassifier.classify(
            friendlyName = parsed.friendlyName,
            serialNumberHex = parsed.serialNumberHex,
            explicitMfrCode = parsed.explicitManufacturerCode,
            macAddress = parsed.macAddress,
            supportsRouting = true,
            supportsSecure = false,
            supportsObjectServer = false,
            httpServerTitle = null
        )
        assertEquals(MertenMatchTier.MERTEN_DIRECT, classification.matchTier)
        assertTrue(classification.detectedModelHint.contains("Merten"))
        assertTrue(
            KnxVendorClassifier.describeTopologyRole("1.1.0", supportsRouting = true)
                .contains("Linienkoppler")
        )
    }

    @Test
    fun `parseDiscoveryFrame decodes DESCRIPTION_RESPONSE without HPAI and Extended Tunneling Slots`() {
        val packet = buildSyntheticSearchResponse(
            serviceType = KnxProtocolParser.SERVICE_DESCRIPTION_RESPONSE,
            includeHpai = false,
            endpointIp = byteArrayOf(0, 0, 0, 0),
            endpointPort = 0,
            individualAddressWord = 0x11FA, // 1.1.250
            programmingMode = false,
            serialSixBytes = byteArrayOf(0x00, 0x64, 0x00, 0x01, 0x02, 0x03), // 0x0064 = Schneider Electric
            macSixBytes = byteArrayOf(0x28, 0x29, 0x86.toByte(), 0x10, 0x20, 0x30),
            friendlyName = "Linien-Interface Keller", // Custom ETS name without 'Merten' string!
            serviceFamilies = listOf(0x02 to 2, 0x03 to 2, 0x04 to 2, 0x09 to 1),
            includeExtendedDibs = true
        )

        val parsed = KnxProtocolParser.parseDiscoveryFrame(packet)
        assertNotNull(parsed)
        parsed!!
        assertEquals("1.1.250", parsed.individualAddress)
        assertFalse(parsed.programmingModeActive)
        assertEquals(true, parsed.busVoltageOk)
        assertEquals(254, parsed.maxApduLength)
        assertEquals("0x091A", parsed.maskVersionHex)
        assertEquals(2, parsed.tunnelSlots.size)
        assertEquals("1.1.241", parsed.tunnelSlots[0].individualAddress)
        assertTrue(parsed.tunnelSlots[0].isFree)
        assertTrue(parsed.tunnelSlots[0].isUsable)
        assertTrue(parsed.tunnelSlots[0].isAuthorized)
        assertEquals("1.1.242", parsed.tunnelSlots[1].individualAddress)
        assertFalse(parsed.tunnelSlots[1].isFree)
        assertFalse(parsed.tunnelSlots[1].isUsable)
        assertTrue(parsed.tunnelSlots[1].isAuthorized)

        // Even with custom ETS name "Linien-Interface Keller", hardware fingerprint identifies Schneider/Merten!
        val classification = KnxVendorClassifier.classify(
            friendlyName = parsed.friendlyName,
            serialNumberHex = parsed.serialNumberHex,
            explicitMfrCode = parsed.explicitManufacturerCode,
            macAddress = parsed.macAddress,
            supportsRouting = false,
            supportsSecure = true,
            supportsObjectServer = false,
            httpServerTitle = null
        )
        assertEquals(MertenMatchTier.MERTEN_DIRECT, classification.matchTier)
    }

    @Test
    fun `classic InSideControl response preserves old control endpoint without inventing diagnostics`() {
        val packet = insideControlResponse()
        val frame = requireNotNull(KnxProtocolParser.parseDiscoveryFrame(packet.copyOf(1500), packet.size))
        assertEquals("KNX InSideControl IP-Gateway", frame.friendlyName)
        assertEquals("192.168.1.20", frame.controlEndpointIp)
        assertEquals(3671, frame.controlEndpointPort)
        assertEquals("15.15.250", frame.individualAddress)
        assertEquals(listOf(2, 3, 4), frame.serviceFamilies.map { it.familyId })
        assertNull(frame.busVoltageOk)
        assertTrue(frame.tunnelSlots.isEmpty())
    }

    @Test
    fun `extended search recognizes the standard media and leaves reserved codes unknown`() {
        val packet = insideControlResponse()
        packet[3] = 0x0C
        for ((code, label) in mapOf(1 to "KNX Medium 0x1", 2 to "TP1", 4 to "PL110", 16 to "RF", 32 to "KNX IP")) {
            packet[16] = code.toByte()
            val frame = requireNotNull(KnxProtocolParser.parseDiscoveryFrame(packet))
            assertTrue(frame.knxMedium.startsWith(label))
        }
    }

    @Test
    fun `extended search accepts optional DIBs before device info and excludes primary KNX address`() {
        val source = insideControlResponse()
        val addresses = byteArrayOf(6, 5, 0xFF.toByte(), 0xFA.toByte(), 0x11, 0x21)
        val extended = byteArrayOf(8, 8, 1, 0, 0, 55, 9, 26)
        val packet = source.copyOf(14) + addresses + extended + source.copyOfRange(14, source.size)
        packet[3] = 0x0C
        packet[5] = packet.size.toByte()
        val frame = requireNotNull(KnxProtocolParser.parseDiscoveryFrame(packet))
        assertEquals(listOf("1.1.33"), frame.additionalTunnelAddresses)
        assertEquals(false, frame.busVoltageOk)
        packet[14 + addresses.size + extended.size + 2] = 0x10 // RF
        assertNull(requireNotNull(KnxProtocolParser.parseDiscoveryFrame(packet)).busVoltageOk)
    }

    @Test
    fun `IP configuration distinguishes manual BootP DHCP and AutoIP with current state taking precedence`() {
        val configured = byteArrayOf(16, 3) + ByteArray(13) + 1.toByte()
        val current = byteArrayOf(20, 4) + ByteArray(12) + byteArrayOf(10, 0, 0, 1, 4, 0)
        fun summary(dibs: ByteArray): String {
            val packet = insideControlResponse() + dibs
            packet[3] = 0x0C
            packet[5] = packet.size.toByte()
            return requireNotNull(KnxProtocolParser.parseDiscoveryFrame(packet)?.ipConfigSummary)
        }
        assertTrue(summary(configured).startsWith("Statisch"))
        assertTrue(summary(current + configured).startsWith("DHCP (10.0.0.1)"))
        current[18] = 2
        assertTrue(summary(configured + current).startsWith("BootP (10.0.0.1)"))
        current[18] = 8
        assertTrue(summary(current).startsWith("AutoIP"))
        current[18] = 0
        assertTrue(summary(current).startsWith("Unbekannt"))
    }

    @Test
    fun `truncated datagrams and broken HPAI or DIB boundaries never become devices`() {
        val packet = insideControlResponse()
        for (length in 0 until packet.size) {
            assertNull(KnxProtocolParser.parseDiscoveryFrame(packet, length))
        }
        assertNull(KnxProtocolParser.parseDiscoveryFrame(packet.copyOf().apply { this[5] = 0 }))
        assertNull(KnxProtocolParser.parseDiscoveryFrame(packet.copyOf().apply { this[6] = 7 }))
        assertNull(KnxProtocolParser.parseDiscoveryFrame(packet.copyOf().apply { this[7] = 2 }))
        assertNull(KnxProtocolParser.parseDiscoveryFrame(packet.copyOf().apply { this[68] = 0 }))
        assertNull(KnxProtocolParser.parseDiscoveryFrame(packet.copyOf().apply { this[68] = 9 }))
    }

    @Test
    fun `parseTunnellingOrRoutingTelegram decodes cEMI GroupWrite boolean and DPT9 temperature`() {
        // 1. Boolean GroupWrite EIN (1) from 1.1.14 (0x110E) to 1/2/10 (0x0A0A)
        val tunnelSwitchOn = byteArrayOf(
            0x06, 0x10, 0x04, 0x20, 0x00, 0x15, // KNXnet/IP TUNNELLING_REQUEST (21 bytes)
            0x04, 0x03, 0x07, 0x00,             // ConnHeader: len=4, channel=3, seq=7
            0x29, 0x00,                         // cEMI L_Data.ind, AddInfo len=0
            0xBC.toByte(), 0xE0.toByte(),       // Ctrl1, Ctrl2 (bit7=1 -> Group Address)
            0x11, 0x0E,                         // Source IA = 1.1.14
            0x0A, 0x0A,                         // Dest GA = 1/2/10 ((1<<11)|(2<<8)|10 = 0x0A0A)
            0x01,                               // NPDU len = 1
            0x00, 0x81.toByte()                 // GroupValueWrite (0x0080) | 1
        )

        val (env, tg1) = KnxProtocolParser.parseTunnellingOrRoutingTelegram(tunnelSwitchOn)
        assertNotNull(env)
        assertEquals(3, env!!.channelId)
        assertEquals(7, env.sequenceCounter)
        assertNotNull(tg1)
        assertEquals("1.1.14", tg1!!.sourceAddress)
        assertEquals("1/2/10", tg1.destinationAddress)
        assertEquals("GroupWrite", tg1.apciType)
        assertEquals("1 (evtl. EIN)", tg1.decodedValue)

        // 2. DPT 9.001 Temperature 21.50 °C (0x0C, 0x33 -> E=1, M=1075 -> 0.01*1075*2 = 21.50)
        val tempC = KnxProtocolParser.decodeKnxFloat16(0x0C, 0x33)
        assertEquals(21.50, tempC, 0.01)
    }

    @Test
    fun `computeSubnetHostIps scopes sweep to 253 peers excluding local IP`() {
        val hosts = NetworkEnvironmentInspector.computeSubnetHostIps("192.168.178.42", 24)
        assertEquals(253, hosts.size)
        assertFalse(hosts.contains("192.168.178.42"))
        assertTrue(hosts.contains("192.168.178.1"))
        assertTrue(hosts.contains("192.168.178.254"))
        assertEquals("192.168.178.255", NetworkEnvironmentInspector.computeBroadcastIpv4("192.168.178.42", 24))
    }

    @Test
    fun `OtaUpdateManager parses orphan ota-manifest json`() {
        val json = """
            {
              "versionCode": 2,
              "versionName": "1.1.0",
              "title": "Build #2 (v1.1.0)",
              "notes": "Erweiterte Merten Wiser Erkennung",
              "apkFileName": "merten-knx-scanner.apk",
              "apkSizeBytes": 2650000,
              "apkDownloadUrl": "https://github.com/cekay79/merten-knx-scanner/raw/ota/merten-knx-scanner.apk",
              "publishedAt": "2026-12-27T11:45:00Z"
            }
        """.trimIndent()
        val info = OtaUpdateManager.parseManifestOrReleaseJson(json, currentVersionCode = 1)
        assertTrue(info.isUpdateAvailable)
        assertEquals(2, info.remoteVersionCode)
        assertEquals("1.1.0", info.remoteVersionName)
    }

    private fun buildSyntheticSearchResponse(
        serviceType: Int,
        includeHpai: Boolean,
        endpointIp: ByteArray,
        endpointPort: Int,
        individualAddressWord: Int,
        programmingMode: Boolean,
        serialSixBytes: ByteArray,
        macSixBytes: ByteArray,
        friendlyName: String,
        serviceFamilies: List<Pair<Int, Int>>,
        includeExtendedDibs: Boolean
    ): ByteArray {
        val body = ByteArrayOutputStream()
        if (includeHpai) {
            body.write(
                byteArrayOf(
                    0x08, 0x01,
                    endpointIp[0], endpointIp[1], endpointIp[2], endpointIp[3],
                    ((endpointPort ushr 8) and 0xFF).toByte(),
                    (endpointPort and 0xFF).toByte()
                )
            )
        }

        // DIB 0x01 DEVICE_INFO (54 bytes)
        val devInfo = ByteArray(54)
        devInfo[0] = 54
        devInfo[1] = 0x01
        devInfo[2] = 0x02 // TP1
        devInfo[3] = if (programmingMode) 0x01 else 0x00
        devInfo[4] = ((individualAddressWord ushr 8) and 0xFF).toByte()
        devInfo[5] = (individualAddressWord and 0xFF).toByte()
        devInfo[6] = 0x00
        devInfo[7] = 0x01
        System.arraycopy(serialSixBytes, 0, devInfo, 8, 6)
        devInfo[14] = 224.toByte()
        devInfo[15] = 0
        devInfo[16] = 23
        devInfo[17] = 12
        System.arraycopy(macSixBytes, 0, devInfo, 18, 6)
        val nameBytes = friendlyName.toByteArray(StandardCharsets.ISO_8859_1)
        System.arraycopy(nameBytes, 0, devInfo, 24, minOf(nameBytes.size, 30))
        body.write(devInfo)

        // DIB 0x02 SUPP_SVC_FAMILIES
        val svcDib = ByteArray(2 + serviceFamilies.size * 2)
        svcDib[0] = svcDib.size.toByte()
        svcDib[1] = 0x02
        serviceFamilies.forEachIndexed { idx, (fam, ver) ->
            svcDib[2 + idx * 2] = fam.toByte()
            svcDib[3 + idx * 2] = ver.toByte()
        }
        body.write(svcDib)

        if (includeExtendedDibs) {
            // DIB 0x08 EXT_DEVICE_INFO: local APDU=254, mask=0x091A
            body.write(byteArrayOf(0x08, 0x08, 0x00, 0x00, 0x00, 0xFE.toByte(), 0x09, 0x1A))
            // DIB 0x07 TUNNELLING_INFO: bus APDU=55, reserved status bits all set.
            body.write(
                byteArrayOf(
                    12, 0x07, 0x00, 0x37,
                    0x11, 0xF1.toByte(), 0xFF.toByte(), 0xFF.toByte(), // free, authorized, usable
                    0x11, 0xF2.toByte(), 0xFF.toByte(), 0xFA.toByte()  // occupied, authorized, unusable
                )
            )
        }

        val payload = body.toByteArray()
        val totalLen = 6 + payload.size
        val out = ByteArrayOutputStream()
        out.write(
            byteArrayOf(
                0x06, 0x10,
                ((serviceType ushr 8) and 0xFF).toByte(),
                (serviceType and 0xFF).toByte(),
                ((totalLen ushr 8) and 0xFF).toByte(),
                (totalLen and 0xFF).toByte()
            )
        )
        out.write(payload)
        return out.toByteArray()
    }
}

// Independent wire fixture (synthetic). Core v1, no routing or optional DIBs.
// The control endpoint is on a different subnet than the example phone.
internal fun insideControlResponse(): ByteArray = """
    06 10 02 02 00 4C 08 01 C0 A8 01 14 0E 57
    36 01 02 00 FF FA 00 00 00 0C 00 01 02 03 00 00 00 00 02 11 22 33 44 55
    4B 4E 58 20 49 6E 53 69 64 65 43 6F 6E 74 72 6F 6C 20 49 50 2D 47 61 74 65 77 61 79 00 00
    08 02 02 01 03 01 04 01
""".trim().split(Regex("""\s+""")).map { it.toInt(16).toByte() }.toByteArray()
