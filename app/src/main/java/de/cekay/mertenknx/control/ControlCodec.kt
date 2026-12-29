package de.cekay.mertenknx.control

import de.cekay.mertenknx.knx.KnxProtocolParser

enum class ControlKind { SWITCH, DIM_REL, LEVEL, MOVE, STOP, POSITION, SETPOINT, OFFSET }

/**
 * Value units: SWITCH off/on, MOVE up/down and STOP step directions use 0/1.
 * DIM_REL uses -1/0/+1 for darker/break/brighter. LEVEL and POSITION are
 * percentages. SETPOINT is an absolute temperature in tenths of a degree Celsius.
 * OFFSET is the whole signed shift in tenths of a kelvin, never a step command.
 */
data class ControlCommand(val address: String, val kind: ControlKind, val value: Int)

/** Only targeted group reads and the listed writes. Assignment approval belongs to the caller. */
object ControlCodec {
    private val addressPattern = Regex("""(0|[1-9][0-9]?)/([0-7])/(0|[1-9][0-9]{0,2})""")

    private fun groupAddress(address: String): Int? {
        val (main, middle, sub) = addressPattern.matchEntire(address)?.destructured ?: return null
        if (main.toInt() > 31 || sub.toInt() > 255) return null
        val word = (main.toInt() shl 11) or (middle.toInt() shl 8) or sub.toInt()
        return word.takeIf { it != 0 } // 0/0/0 is the KNX broadcast address.
    }

    private fun validValue(command: ControlCommand): Boolean = when (command.kind) {
        ControlKind.SWITCH, ControlKind.MOVE, ControlKind.STOP -> command.value in 0..1
        ControlKind.DIM_REL -> command.value in -1..1
        ControlKind.LEVEL, ControlKind.POSITION -> command.value in 0..100
        ControlKind.OFFSET -> command.value in -30..30 && command.value % 5 == 0
        ControlKind.SETPOINT -> command.value in 160..280 && command.value % 5 == 0
    }

    fun isValid(command: ControlCommand): Boolean =
        validValue(command) && groupAddress(command.address) != null

    /** GroupValueRead has a fixed two-byte APDU, with neither a value nor write bits. */
    internal fun encodeRead(address: String): ByteArray? {
        val group = groupAddress(address) ?: return null
        return byteArrayOf(
            0x11, 0x00, 0xBC.toByte(), 0xE0.toByte(), 0x00, 0x00,
            (group ushr 8).toByte(), group.toByte(), 0x01, 0x00, 0x00
        )
    }

    /** cEMI L_Data.req for a KNXnet/IP tunnel. The interface supplies the source IA. */
    fun encode(command: ControlCommand): ByteArray {
        val address = requireNotNull(groupAddress(command.address)) { "Ungültige KNX-Gruppenadresse" }
        require(validValue(command)) { "Unzulässiger Wert für ${command.kind}" }

        val value = command.value
        var inline = 0
        val data = when (command.kind) {
            ControlKind.SWITCH, ControlKind.MOVE, ControlKind.STOP -> {
                inline = value // DPT 1.001, 1.008, 1.007
                byteArrayOf()
            }
            ControlKind.DIM_REL -> {
                // DPT 3.007: step code 4 divides the range into 8 intervals, code 0 stops.
                inline = when (value) {
                    -1 -> 0x04
                    1 -> 0x0C
                    else -> 0
                }
                byteArrayOf()
            }
            ControlKind.LEVEL, ControlKind.POSITION ->
                byteArrayOf(((value * 255 + 50) / 100).toByte()) // DPT 5.001, nearest octet
            ControlKind.OFFSET -> {
                // DPT 9.002. Exponent zero, sign bit and low 11 bits of the signed mantissa.
                val mantissa = value * 10
                val word = (mantissa and 0x07FF) or (if (mantissa < 0) 0x8000 else 0)
                byteArrayOf((word ushr 8).toByte(), word.toByte())
            }
            ControlKind.SETPOINT -> {
                // DPT 9.001: all permitted half-degree values fit exactly at exponent 0 or 1.
                val hundredths = value * 10
                val word = if (hundredths <= 0x07FF) hundredths else 0x0800 or (hundredths / 2)
                byteArrayOf((word ushr 8).toByte(), word.toByte())
            }
        }
        return byteArrayOf(
            0x11, 0x00, 0xBC.toByte(), 0xE0.toByte(), 0x00, 0x00,
            (address ushr 8).toByte(), address.toByte(),
            (1 + data.size).toByte(), 0x00, (0x80 or inline).toByte()
        ) + data
    }

    /**
     * True/false is the link-layer result of this request, not the physical actuator state.
     * Ignore unrelated, incomplete or malformed confirmations. ACK and repeat flags may vary.
     */
    fun confirmation(command: ControlCommand, cemi: ByteArray, expectedSource: String? = null): Boolean? {
        if (cemi.size < 11 || cemi[0].toInt() != 0x2E || !isValid(command)) return null
        val request = encode(command)
        val infoLength = cemi[1].toInt() and 0xFF
        if (cemi.size != infoLength + request.size) return null
        val base = 2 + infoLength
        var info = 2
        while (info < base) {
            if (info + 2 > base) return null
            info += 2 + (cemi[info + 1].toInt() and 0xFF)
            if (info > base) return null
        }

        val ctrl1 = cemi[base].toInt() and 0xFF
        val ctrl2 = cemi[base + 1].toInt() and 0xFF
        if ((ctrl1 and 0xC0) != 0x80 || (ctrl2 and 0x8F) != 0x80) return null
        if (expectedSource != null) {
            val source = ((cemi[base + 2].toInt() and 0xFF) shl 8) or (cemi[base + 3].toInt() and 0xFF)
            if (KnxProtocolParser.formatIndividualAddress(source) != expectedSource) return null
        }
        // Compare destination, NPDU length, TPCI, APCI and the entire typed value.
        for (i in 6 until request.size) if (cemi[infoLength + i] != request[i]) return null
        return (ctrl1 and 1) == 0
    }
}
