package de.cekay.mertenknx.control

import de.cekay.mertenknx.knx.KnxProtocolParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlCodecTest {
    private val light = ControlCommand("4/3/2", ControlKind.SWITCH, 1)

    private fun hex(bytes: String) = bytes.split(' ').map { it.toInt(16).toByte() }.toByteArray()

    private fun checkWrite(kind: ControlKind, value: Int, expectedNpdu: String) {
        val command = ControlCommand("4/3/2", kind, value)
        assertTrue(ControlCodec.isValid(command))
        assertArrayEquals(hex("11 00 BC E0 00 00 23 02 $expectedNpdu"), ControlCodec.encode(command))
    }

    private fun checkInvalid(command: ControlCommand) {
        assertFalse(command.toString(), ControlCodec.isValid(command))
        assertThrows(IllegalArgumentException::class.java) { ControlCodec.encode(command) }
    }

    @Test
    fun `DPT 1 switch movement and stop step use a single inline bit`() {
        // Weinzierl BAOS User Guide, cEMI examples: 4/3/2 on uses 23 02 01 00 81.
        checkWrite(ControlKind.SWITCH, 0, "01 00 80")
        checkWrite(ControlKind.SWITCH, 1, "01 00 81")
        checkWrite(ControlKind.MOVE, 0, "01 00 80") // up
        checkWrite(ControlKind.MOVE, 1, "01 00 81") // down
        checkWrite(ControlKind.STOP, 0, "01 00 80")
        checkWrite(ControlKind.STOP, 1, "01 00 81")
    }

    @Test
    fun `DPT 3 sends one eighth step or a break`() {
        checkWrite(ControlKind.DIM_REL, -1, "01 00 84")
        checkWrite(ControlKind.DIM_REL, 0, "01 00 80")
        checkWrite(ControlKind.DIM_REL, 1, "01 00 8C")
    }

    @Test
    fun `DPT 5 brightness and position always use a separate unsigned octet`() {
        for (kind in listOf(ControlKind.LEVEL, ControlKind.POSITION)) {
            checkWrite(kind, 0, "02 00 80 00")
            checkWrite(kind, 1, "02 00 80 03")
            checkWrite(kind, 25, "02 00 80 40")
            checkWrite(kind, 50, "02 00 80 80")
            checkWrite(kind, 75, "02 00 80 BF")
            checkWrite(kind, 100, "02 00 80 FF")
        }
    }

    @Test
    fun `DPT 9 setpoints cross the mantissa boundary without rounding`() {
        checkWrite(ControlKind.SETPOINT, 160, "03 00 80 06 40")
        checkWrite(ControlKind.SETPOINT, 200, "03 00 80 07 D0")
        checkWrite(ControlKind.SETPOINT, 205, "03 00 80 0C 01")
        checkWrite(ControlKind.SETPOINT, 215, "03 00 80 0C 33")
        checkWrite(ControlKind.SETPOINT, 280, "03 00 80 0D 78")
        for (value in 160..280 step 5) {
            val encoded = ControlCodec.encode(light.copy(kind = ControlKind.SETPOINT, value = value))
            assertEquals(value / 10.0, KnxProtocolParser.decodeKnxFloat16(encoded[11], encoded[12]), 1e-8)
        }
    }

    @Test
    fun signedOffsetsPreserveTheEntireDelta() {
        checkWrite(ControlKind.OFFSET, -20, "03 00 80 87 38")
        checkWrite(ControlKind.OFFSET, -15, "03 00 80 87 6A")
        checkWrite(ControlKind.OFFSET, -5, "03 00 80 87 CE")
        checkWrite(ControlKind.OFFSET, 0, "03 00 80 00 00")
        checkWrite(ControlKind.OFFSET, 10, "03 00 80 00 64")
        for (value in -30..30 step 5) {
            val encoded = ControlCodec.encode(light.copy(kind = ControlKind.OFFSET, value = value))
            assertEquals(value / 10.0, KnxProtocolParser.decodeKnxFloat16(encoded[11], encoded[12]), 1e-8)
        }
    }

    @Test
    fun `invalid values are rejected before byte conversion`() {
        for (kind in ControlKind.entries) {
            val invalid = when (kind) {
                ControlKind.SWITCH, ControlKind.MOVE, ControlKind.STOP -> listOf(-1, 2)
                ControlKind.DIM_REL -> listOf(-2, 2)
                ControlKind.LEVEL, ControlKind.POSITION -> listOf(-1, 101)
                ControlKind.OFFSET -> listOf(-35, -31, -2, 1, 29, 31, 35)
                ControlKind.SETPOINT -> listOf(155, 159, 161, 204, 279, 281, 285)
            }
            for (value in invalid + listOf(Int.MIN_VALUE, Int.MAX_VALUE)) {
                checkInvalid(light.copy(kind = kind, value = value))
            }
        }
    }

    @Test
    fun `only canonical non broadcast three level group addresses are accepted`() {
        for (address in listOf(
            "", "0/0/0", "0/0", "1.1.1", "32/7/255", "31/8/1", "31/7/256", "-1/0/1",
            "1/0/1/1", "+1/0/1", "01/0/01", " 1/0/1", "1/0/1\n", "1/0/2147483648"
        )) checkInvalid(light.copy(address = address))
        assertArrayEquals(hex("11 00 BC E0 00 00 00 01 01 00 81"), ControlCodec.encode(light.copy(address = "0/0/1")))
        assertArrayEquals(hex("11 00 BC E0 00 00 FF FF 01 00 81"), ControlCodec.encode(light.copy(address = "31/7/255")))
    }

    @Test
    fun `positive and negative confirmations are distinguished from other traffic`() {
        val con = hex("2E 00 BC E0 11 FA 23 02 01 00 81")
        assertEquals(true, ControlCodec.confirmation(light, con, "1.1.250"))
        assertEquals(false, ControlCodec.confirmation(light, hex("2E 00 BD E0 11 FA 23 02 01 00 81")))
        assertNull(ControlCodec.confirmation(light, con, "1.1.251"))
        assertNull(ControlCodec.confirmation(light.copy(address = "4/3/1"), con))
        assertNull(ControlCodec.confirmation(light.copy(value = 0), con))
        assertNull(ControlCodec.confirmation(light.copy(value = 2), con))
        for (i in 0 until con.size) assertNull(ControlCodec.confirmation(light, con.copyOf(i)))
        assertNull(ControlCodec.confirmation(light, con.copyOf(con.size + 1)))
        for ((index, replacement) in listOf(0 to 0x29, 0 to 0x11, 3 to 0x60, 8 to 2, 9 to 1, 10 to 0x41)) {
            assertNull(ControlCodec.confirmation(light, con.copyOf().apply { this[index] = replacement.toByte() }))
        }
    }

    @Test
    fun `confirmation validates all additional blocks and the final data byte`() {
        val setpoint = light.copy(kind = ControlKind.SETPOINT, value = 215)
        val con = hex("2E 04 04 02 00 01 BC E0 11 FA 23 02 03 00 80 0C 33")
        assertEquals(true, ControlCodec.confirmation(setpoint, con, "1.1.250"))
        assertNull(ControlCodec.confirmation(setpoint, con, "1.1.249"))
        assertNull(ControlCodec.confirmation(setpoint, con.copyOf().apply { this[3] = 3 }))
        assertNull(ControlCodec.confirmation(setpoint, con.copyOf().apply { this[1] = -1 }))
        assertNull(ControlCodec.confirmation(setpoint, con.copyOf().apply { this[lastIndex] = 0x32 }))
    }
}
