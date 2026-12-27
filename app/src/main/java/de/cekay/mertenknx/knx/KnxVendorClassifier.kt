package de.cekay.mertenknx.knx

import java.util.Locale

data class VendorClassification(
    val vendorName: String,
    val detectedModelHint: String,
    val matchTier: MertenMatchTier,
    val matchReasons: List<String>
)

object KnxVendorClassifier {

    /**
     * Official KNX Association Manufacturer IDs commonly encountered in German/European KNX plants.
     * Note: Merten GmbH & Co. KG = 0x000C (12), Schneider Electric = 0x0064 (100),
     * Weinzierl Engineering (OEM for Merten REG-K IP Interface/Router & InsideControl) = 0x00C5 (197),
     * Embedded Systems SIA / LogicMachine (OEM for Merten/Schneider Wiser for KNX, homeLYnk, spaceLYnk) = 0x015B (347).
     */
    private val KNX_MANUFACTURER_CODES: Map<Int, String> = mapOf(
        0x0001 to "Siemens",
        0x0002 to "ABB",
        0x0004 to "Albrecht Jung",
        0x0007 to "Gira Giersiepen",
        0x0008 to "Hager",
        0x000C to "Merten GmbH & Co. KG",
        0x0018 to " Eberle / Instabus",
        0x0024 to "Elsner Elektronik",
        0x0042 to "Berker",
        0x0048 to "Theben AG",
        0x004C to "Busch-Jaeger",
        0x0053 to "Enertex Bayern",
        0x0062 to "Hager Electro",
        0x0064 to "Schneider Electric (Merten / SpaceLogic)",
        0x0071 to "Zennio",
        0x0083 to "MDT technologies",
        0x009E to "Somfy",
        0x00C5 to "Weinzierl Engineering (Merten REG-K OEM)",
        0x015B to "LogicMachine / Schneider Wiser OEM"
    )

    private val MERTEN_SCHNEIDER_OUIS: Map<String, String> = mapOf(
        "00:0E:8C" to "Merten GmbH & Co. KG",
        "00:80:F4" to "Schneider Electric / Merten",
        "00:00:54" to "Schneider Electric / Merten",
        "28:29:86" to "Schneider Electric (SpaceLogic / Wiser)",
        "E4:E7:49" to "Schneider Electric (SpaceLogic / Wiser)",
        "74:FE:48" to "Schneider Electric",
        "D4:6A:91" to "Schneider Electric"
    )

    private val MERTEN_OEM_OUIS: Map<String, String> = mapOf(
        "00:24:6D" to "Weinzierl Engineering (OEM für Merten REG-K IP)",
        "C4:7C:8D" to "Weinzierl Engineering",
        "C8:A0:30" to "LogicMachine OEM (Wiser for KNX / spaceLYnk)",
        "54:10:EC" to "LogicMachine OEM (Wiser for KNX / homeLYnk)",
        "00:50:C2" to "IEEE Embedded OEM (KNX IP / LogicMachine)"
    )

    private val OTHER_KNX_OUIS: Map<String, String> = mapOf(
        "00:0E:DC" to "Gira Giersiepen",
        "00:05:26" to "ABB Stotz-Kontakt",
        "AC:CC:8E" to "MDT / KNX IP",
        "CC:CE:1E" to "MDT technologies",
        "00:1E:C0" to "Microchip / MDT / Enertex KNX",
        "70:B3:D5" to "IEEE KNX Embedded (MDT / Weinzierl / Theben)",
        "00:07:7C" to "Albrecht Jung",
        "00:0F:7D" to "Hager Electro",
        "00:1C:06" to "Siemens Building Technologies",
        "00:13:95" to "Theben AG"
    )

    fun describeTopologyRole(individualAddress: String, supportsRouting: Boolean): String {
        val parts = individualAddress.split(".")
        if (parts.size == 3) {
            val area = parts[0].toIntOrNull() ?: -1
            val line = parts[1].toIntOrNull() ?: -1
            val device = parts[2].toIntOrNull() ?: -1
            if (area >= 0 && line == 0 && device == 0) {
                return "Bereichskoppler (Backbone $area.0.0)"
            }
            if (area >= 0 && line > 0 && device == 0) {
                return if (supportsRouting) {
                    "KNX/IP-Router & Linienkoppler (Linie $area.$line)"
                } else {
                    "Linienkoppler (Linie $area.$line)"
                }
            }
            if (area >= 0 && line >= 0 && device > 0) {
                return if (supportsRouting) {
                    "KNX/IP-Router (Linie $area.$line, Teilnehmer $device)"
                } else {
                    "KNX/IP-Schnittstelle (Linie $area.$line, Teilnehmer $device)"
                }
            }
        }
        return if (supportsRouting) "KNX/IP-Router" else "KNX/IP-Schnittstelle"
    }

    fun classify(
        friendlyName: String,
        serialNumberHex: String,
        explicitMfrCode: Int?,
        macAddress: String,
        supportsRouting: Boolean,
        supportsSecure: Boolean,
        supportsObjectServer: Boolean,
        httpServerTitle: String?
    ): VendorClassification {
        val reasons = mutableListOf<String>()
        val lowerName = friendlyName.lowercase(Locale.ROOT)
        val lowerHttp = httpServerTitle.orEmpty().lowercase(Locale.ROOT)
        val combinedText = "$lowerName $lowerHttp"

        val serialPrefixCode = parseSerialManufacturerPrefix(serialNumberHex)
        val mfrCode = explicitMfrCode ?: serialPrefixCode
        val macPrefix = macAddress.uppercase(Locale.ROOT).take(8)

        var isDirectMerten = false
        var isOemMerten = false
        var resolvedVendor: String? = null
        var modelHint: String? = null

        // 1. Check direct Merten / Schneider Electric naming & HTTP signatures
        when {
            "merten" in combinedText -> {
                isDirectMerten = true
                resolvedVendor = "Merten GmbH & Co. KG (Schneider Electric)"
                reasons += "Gerätename/Web-Kennung enthält 'Merten'"
            }
            "spacelogic" in combinedText || "mtn6500" in combinedText || "mtn6502" in combinedText || "mtn680" in combinedText -> {
                isDirectMerten = true
                resolvedVendor = "Merten / Schneider Electric (SpaceLogic KNX)"
                modelHint = if (supportsRouting) {
                    "Merten SpaceLogic KNX IP-Router (MTN6500-0103)"
                } else {
                    "Merten SpaceLogic KNX IP-Schnittstelle (MTN6502-0105)"
                }
                reasons += "SpaceLogic / MTN-Artikelkennung erkannt"
            }
            "wiser" in combinedText || "homelynk" in combinedText || "lss100100" in combinedText -> {
                isDirectMerten = true
                resolvedVendor = "Merten / Schneider Electric"
                modelHint = "Wiser for KNX / homeLYnk Controller"
                reasons += "Wiser for KNX / homeLYnk Signatur erkannt"
            }
            "spacelynk" in combinedText || "lss100200" in combinedText -> {
                isDirectMerten = true
                resolvedVendor = "Merten / Schneider Electric"
                modelHint = "spaceLYnk KNX Logic Controller"
                reasons += "spaceLYnk Signatur erkannt"
            }
            "insidecontrol" in combinedText || "680599" in combinedText -> {
                isDirectMerten = true
                resolvedVendor = "Merten GmbH & Co. KG"
                modelHint = "Merten InsideControl KNX IP-Gateway"
                reasons += "Merten InsideControl Kennung erkannt"
            }
            "reg-k" in combinedText || "680329" in combinedText || "680229" in combinedText -> {
                isDirectMerten = true
                resolvedVendor = "Merten GmbH & Co. KG"
                modelHint = if (supportsRouting) {
                    "Merten KNX/IP-Router REG-K (680329)"
                } else {
                    "Merten KNX/IP-Interface REG-K (680229 / MTN680204)"
                }
                reasons += "Merten REG-K Baureihe im ETS-Gerätenamen erkannt"
            }
            "schneider" in combinedText -> {
                isDirectMerten = true
                resolvedVendor = "Schneider Electric / Merten KNX"
                reasons += "Schneider Electric / Merten Kennung erkannt"
            }
        }

        // 2. Check KNX Manufacturer Code (DIB 0xFE or KNX Serial Number prefix)
        when (mfrCode) {
            0x000C -> {
                isDirectMerten = true
                if (resolvedVendor == null) resolvedVendor = "Merten GmbH & Co. KG"
                reasons += "KNX Hersteller-Code 0x000C (Merten GmbH & Co. KG)"
            }
            0x0064 -> {
                isDirectMerten = true
                if (resolvedVendor == null) resolvedVendor = "Schneider Electric / Merten"
                reasons += "KNX Hersteller-Code 0x0064 (Schneider Electric / Merten)"
            }
            0x00C5 -> {
                if (!isDirectMerten) isOemMerten = true
                if (resolvedVendor == null) resolvedVendor = "Weinzierl Engineering (Merten REG-K OEM)"
                reasons += "KNX Seriennummer 0x00C5 (Weinzierl — OEM-Plattform für Merten REG-K IP)"
            }
            0x015B -> {
                if (!isDirectMerten) isOemMerten = true
                if (resolvedVendor == null) resolvedVendor = "LogicMachine OEM (Wiser for KNX / spaceLYnk)"
                reasons += "KNX Seriennummer 0x015B (OEM-Plattform für Wiser for KNX / spaceLYnk)"
            }
            else -> {
                if (mfrCode != null && KNX_MANUFACTURER_CODES.containsKey(mfrCode)) {
                    if (resolvedVendor == null) {
                        resolvedVendor = KNX_MANUFACTURER_CODES[mfrCode]
                    }
                    reasons += "KNX Seriennummer-Hersteller: ${KNX_MANUFACTURER_CODES[mfrCode]} (0x${mfrCode.toString(16).uppercase(Locale.ROOT).padStart(4, '0')})"
                }
            }
        }

        // 3. Check IEEE MAC OUI
        MERTEN_SCHNEIDER_OUIS[macPrefix]?.let { ouiVendor ->
            isDirectMerten = true
            if (resolvedVendor == null) resolvedVendor = ouiVendor
            reasons += "MAC-OUI $macPrefix gehört zu $ouiVendor"
        }
        MERTEN_OEM_OUIS[macPrefix]?.let { oemVendor ->
            if (!isDirectMerten) isOemMerten = true
            if (resolvedVendor == null) resolvedVendor = oemVendor
            reasons += "MAC-OUI $macPrefix ($oemVendor)"
        }
        if (resolvedVendor == null) {
            OTHER_KNX_OUIS[macPrefix]?.let { otherVendor ->
                resolvedVendor = otherVendor
                reasons += "MAC-OUI $macPrefix ($otherVendor)"
            }
        }

        // 4. ObjectServer BAOS hint (used by Merten InsideControl & Weinzierl BAOS)
        if (supportsObjectServer) {
            if (!isDirectMerten) isOemMerten = true
            reasons += "KNX ObjectServer (BAOS 0x08) aktiv (typisch für Merten InsideControl / BAOS)"
        }

        val finalTier = when {
            isDirectMerten -> MertenMatchTier.MERTEN_DIRECT
            isOemMerten -> MertenMatchTier.MERTEN_OEM_COMPATIBLE
            else -> MertenMatchTier.STANDARD_KNX_GATEWAY
        }

        val finalVendor = resolvedVendor ?: "KNXnet/IP Hersteller"
        val finalModel = modelHint ?: when {
            isDirectMerten && supportsRouting && supportsSecure -> "Merten SpaceLogic KNX IP-Router Secure"
            isDirectMerten && !supportsRouting && supportsSecure -> "Merten SpaceLogic KNX IP-Interface Secure"
            isDirectMerten && supportsRouting -> "Merten KNX/IP-Router REG-K"
            isDirectMerten -> "Merten KNX/IP-Schnittstelle"
            isOemMerten && supportsObjectServer -> "KNX IP BAOS / InsideControl Gateway"
            isOemMerten && supportsRouting -> "KNX/IP-Router (Merten REG-K kompatibel)"
            isOemMerten -> "KNX/IP-Interface (Merten REG-K kompatibel)"
            supportsRouting && supportsSecure -> "KNXnet/IP Secure Router"
            supportsRouting -> "KNXnet/IP Router"
            supportsSecure -> "KNXnet/IP Secure Interface"
            else -> "KNXnet/IP Tunneling-Schnittstelle"
        }

        if (reasons.isEmpty()) {
            reasons += "Standardkonformes KNXnet/IP Gerät auf UDP 3671 (verbindet auf den Merten KNX TP1-Bus)"
        }

        return VendorClassification(
            vendorName = finalVendor,
            detectedModelHint = finalModel,
            matchTier = finalTier,
            matchReasons = reasons
        )
    }

    fun parseSerialManufacturerPrefix(serialHex: String): Int? {
        val clean = serialHex.replace(":", "").replace("-", "").trim()
        if (clean.length < 4) return null
        val code = clean.substring(0, 4).toIntOrNull(16) ?: return null
        return if (code == 0) null else code
    }
}
