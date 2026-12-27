package de.cekay.mertenknx

import de.cekay.mertenknx.knx.KnxVendorClassifier
import de.cekay.mertenknx.knx.MertenMatchTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KnxVendorClassifierTest {
    private fun classify(
        name: String = "Wohnung",
        serial: String = "0000:00000000",
        code: Int? = null,
        mac: String = "",
        baos: Boolean = false,
        title: String? = null
    ) = KnxVendorClassifier.classify(
        friendlyName = name,
        serialNumberHex = serial,
        explicitMfrCode = code,
        macAddress = mac,
        supportsRouting = false,
        supportsSecure = false,
        supportsObjectServer = baos,
        httpServerTitle = title
    )

    @Test
    fun `recognizes InSideControl before generic brand and MTN6500 product names`() {
        val names = listOf(
            "KNX InSideControl IP-Gateway", "Merten InSideControl",
            "Schneider Electric KNX InSide Control IP-Gateway",
            "MEG6500-0113", "MTN6500-0113", "mtn 6500 0113", "MEG6500‑0113"
        )
        for (name in names) {
            val result = classify(name)
            assertEquals(name, MertenMatchTier.MERTEN_DIRECT, result.matchTier)
            assertTrue(name, result.detectedModelHint.contains("InSideControl"))
        }
        assertTrue(classify(title = "MEG6500-0113").detectedModelHint.contains("InSideControl"))
    }

    @Test
    fun `neighboring models and malformed part numbers are not InSideControl`() {
        for (name in listOf("MTN6500-0103", "MTN6500-01130", "MEG6500", "680599", "NotInsideControl")) {
            assertFalse(name, KnxVendorClassifier.isInsideControl(name))
            assertFalse(name, classify(name).detectedModelHint.contains("InSideControl"))
        }
        assertFalse(classify(name = "MTN6500", title = "0113").detectedModelHint.contains("InSideControl"))
    }

    @Test
    fun `brand codes classify custom ETS names without guessing the model`() {
        for (serial in listOf("000C:12345678", "00-64-12-34-56-78", "00f912345678")) {
            val result = classify(serial = serial)
            assertEquals(serial, MertenMatchTier.MERTEN_DIRECT, result.matchTier)
            assertFalse(result.detectedModelHint.contains("InSideControl"))
        }
        val conflicting = classify(serial = "000C:12345678", code = 8, title = "InSideControl")
        assertEquals("Gira Giersiepen", conflicting.vendorName)
        assertEquals(MertenMatchTier.STANDARD_KNX_GATEWAY, conflicting.matchTier)
        assertFalse(conflicting.detectedModelHint.contains("InSideControl"))
        assertEquals("Merten", classify(serial = "000C:12345678", code = 0).vendorName)
    }

    @Test
    fun `OEM prefix shared address block or BAOS does not establish a Merten product`() {
        val codes = mapOf(
            0x015B to "Zehnder", 0x00A9 to "Embedded Systems", 0x00C5 to "Weinzierl"
        )
        for ((code, vendor) in codes) {
            val result = classify(code = code, baos = true, mac = "00:50:C2:00:00:01")
            assertEquals(vendor, MertenMatchTier.STANDARD_KNX_GATEWAY, result.matchTier)
            assertTrue(result.vendorName.contains(vendor))
            assertFalse(result.detectedModelHint.contains("InSideControl"))
        }
        assertEquals(MertenMatchTier.STANDARD_KNX_GATEWAY, classify(mac = "00:0E:8C:00:00:01").matchTier)
        assertEquals(MertenMatchTier.STANDARD_KNX_GATEWAY, classify(mac = "00:00:54:00:00:01").matchTier)
        assertEquals(MertenMatchTier.MERTEN_OEM_COMPATIBLE, classify("Merten REG-K", code = 0x00C5).matchTier)
    }

    @Test
    fun `empty invalid or truncated serial numbers have no trusted manufacturer`() {
        for (serial in listOf("0000:00000000", "", "FFFF:FFFFFFFF", "000C", "000C:XXXXXXXX")) {
            assertNull(serial, KnxVendorClassifier.parseSerialManufacturerPrefix(serial))
        }
    }
}
