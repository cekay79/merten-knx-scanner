package de.cekay.mertenknx.knx

import java.util.Locale

data class VendorClassification(
    val vendorName: String,
    val detectedModelHint: String,
    val matchTier: MertenMatchTier,
    val matchReasons: List<String>
)

object KnxVendorClassifier {

    // KNX manufacturer IDs, IT GmbH (January 2026).
    // https://www.it-gmbh.de/fileadmin/redaktion/documents/de/reconstruction/Hersteller-ID.pdf
    private val manufacturers = mapOf(
        0x0001 to "Siemens",
        0x0002 to "ABB Stotz-Kontakt",
        0x0004 to "Albrecht Jung",
        0x0006 to "Berker",
        0x0007 to "ABB Busch-Jaeger",
        0x0008 to "Gira Giersiepen",
        0x0009 to "Hager Electro",
        0x000C to "Merten",
        0x0018 to "Eberle",
        0x0048 to "Theben AG",
        0x004E to "Somfy",
        0x0064 to "Schneider Electric Industries",
        0x0071 to "Zennio",
        0x0083 to "MDT technologies",
        0x00A6 to "Enertex Bayern",
        0x00A9 to "Embedded Systems SIA",
        0x00C5 to "Weinzierl Engineering",
        0x00C9 to "Elsner Elektronik",
        0x00F9 to "Schneider Electric (MG)",
        0x015B to "Zehnder Group International"
    )

    // An OUI identifies an address block. It cannot establish the product brand.
    private val networkVendors = mapOf(
        "00:00:54" to "Schneider Electric",
        "00:0E:8C" to "Siemens",
        "00:24:6D" to "Weinzierl Engineering",
        "00:80:F4" to "Telemecanique Electrique",
        "28:29:86" to "APC by Schneider Electric"
    )

    private val insideControlPattern = Regex(
        """(?<![a-z0-9])(?:inside[\s_-]*control|(?:meg|mtn)[\s_-]*6500[\s_‐‑–-]*0113)(?![a-z0-9])""",
        RegexOption.IGNORE_CASE
    )

    fun isInsideControl(value: String): Boolean = insideControlPattern.containsMatchIn(value)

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
        val name = friendlyName.lowercase(Locale.ROOT)
        val http = httpServerTitle.orEmpty().lowercase(Locale.ROOT)
        val text = "$name $http"
        val manufacturerId = explicitMfrCode?.takeIf { it in 1..0xFFFE }
            ?: parseSerialManufacturerPrefix(serialNumberHex)
        val manufacturer = manufacturerId?.let { manufacturers[it] }
        val directCode = manufacturerId == 0x000C || manufacturerId == 0x0064 || manufacturerId == 0x00F9
        val oemCode = manufacturerId == 0x00C5 || manufacturerId == 0x00A9

        if (manufacturerId != null) {
            val id = "%04X".format(Locale.ROOT, manufacturerId)
            reasons += "KNX-Herstellerkennung 0x$id · ${manufacturer ?: "Hersteller unbekannt"}"
        }
        val oui = macAddress.uppercase(Locale.ROOT).replace('-', ':').take(8)
        networkVendors[oui]?.let { reasons += "MAC-Präfix $oui · $it" }
        if (supportsObjectServer) reasons += "KNX ObjectServer (BAOS) verfügbar"

        // Match the exact family before the broader MTN6500 and brand labels.
        // Do not join the name and HTTP title to form a new article number.
        val insideControl = isInsideControl(name) || isInsideControl(http)
        val product = when {
            insideControl -> "Merten InSideControl IP-Gateway (MEG6500-0113 / MTN6500-0113)"
            "spacelynk" in text || "lss100200" in text -> "spaceLYnk KNX Logic Controller"
            "wiser for knx" in text || "homelynk" in text || "lss100100" in text ->
                "Wiser for KNX / homeLYnk Controller"
            "mtn6500-0103" in text -> "Merten SpaceLogic KNX IP-Router (MTN6500-0103)"
            "mtn6502-0105" in text -> "Merten SpaceLogic KNX IP-Schnittstelle (MTN6502-0105)"
            "spacelogic" in text -> "Schneider Electric SpaceLogic KNX"
            "reg-k" in text || "680329" in text || "680229" in text || "mtn680204" in text ->
                if (supportsRouting) "Merten KNX/IP-Router REG-K" else "Merten KNX/IP-Schnittstelle REG-K"
            else -> null
        }
        val brand = "merten" in text || "schneider electric" in text
        when {
            product != null -> reasons += "Modellhinweis aus Gerätename oder Web-Kennung · $product"
            brand -> reasons += "Gerätename oder Web-Kennung enthält Merten oder Schneider Electric"
        }

        // Generic interfaces, including BAOS devices, can be sold under many brands.
        val tier = when {
            directCode -> MertenMatchTier.MERTEN_DIRECT
            product == null && !brand -> MertenMatchTier.STANDARD_KNX_GATEWAY
            oemCode -> MertenMatchTier.MERTEN_OEM_COMPATIBLE
            manufacturer == null -> MertenMatchTier.MERTEN_DIRECT
            else -> MertenMatchTier.STANDARD_KNX_GATEWAY
        }
        val vendor = manufacturer ?: when (tier) {
            MertenMatchTier.STANDARD_KNX_GATEWAY -> "Hersteller unbekannt"
            else -> "Merten / Schneider Electric"
        }
        val confirmedHint = product?.takeUnless { tier == MertenMatchTier.STANDARD_KNX_GATEWAY }
        val model = confirmedHint ?: when {
            supportsRouting && supportsSecure -> "KNXnet/IP Secure Router"
            supportsRouting -> "KNXnet/IP Router"
            supportsSecure -> "KNXnet/IP Secure Schnittstelle"
            supportsObjectServer -> "KNX IP BAOS Gateway"
            else -> "KNXnet/IP-Schnittstelle"
        }
        return VendorClassification(
            vendorName = vendor,
            detectedModelHint = model,
            matchTier = tier,
            matchReasons = reasons.ifEmpty { listOf("Kein eindeutiger Herstellerhinweis") }
        )
    }

    fun parseSerialManufacturerPrefix(serialHex: String): Int? {
        val clean = serialHex.trim().replace(":", "").replace("-", "")
        if (clean.length != 12 || clean.any { it.digitToIntOrNull(16) == null }) return null
        return clean.take(4).toInt(16).takeIf { it in 1..0xFFFE }
    }
}
