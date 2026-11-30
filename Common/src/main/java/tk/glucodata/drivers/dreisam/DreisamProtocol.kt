package tk.glucodata.drivers.dreisam

data class DreisamFrame(
    val version: Int,
    val command: Byte,
    val payload: ByteArray,
)

object DreisamProtocol {
    private val PREAMBLES = mapOf(
        0 to byteArrayOf(0x55, 0xaa.toByte()),
        1 to byteArrayOf(0x3c, 0x3c),
        2 to byteArrayOf(0x5e, 0xe5.toByte()),
        3 to byteArrayOf(0x2e, 0xe2.toByte()),
    )

    fun frame(command: Byte, payload: ByteArray? = null, version: Int = DreisamConstants.DEFAULT_PROTOCOL_VERSION): ByteArray {
        val preamble = PREAMBLES[version] ?: PREAMBLES.getValue(DreisamConstants.DEFAULT_PROTOCOL_VERSION)
        val body = ByteArray(2 + (payload?.size ?: 0))
        body[0] = command
        body[1] = (payload?.size ?: 0).toByte()
        payload?.copyInto(body, destinationOffset = 2)
        val checksum = when (version) {
            2, 3 -> throw UnsupportedOperationException("CRC table variant $version is not ported")
            else -> body.fold(0) { acc, byte -> acc + (byte.toInt() and 0xff) }
        }
        val out = ByteArray(preamble.size + body.size + 1)
        preamble.copyInto(out)
        body.copyInto(out, preamble.size)
        out[out.lastIndex] = checksum.toByte()
        return out
    }

    fun parse(frame: ByteArray): DreisamFrame? {
        if (frame.size < 5) return null
        val version = PREAMBLES.entries.firstOrNull { (_, preamble) ->
            frame[0] == preamble[0] && frame[1] == preamble[1]
        }?.key ?: return null
        val payloadLength = frame[3].toInt() and 0xff
        if (frame.size != payloadLength + 5) return null
        if (version == 2 || version == 3) return null
        val body = frame.copyOfRange(2, frame.lastIndex)
        val checksum = body.fold(0) { acc, byte -> acc + (byte.toInt() and 0xff) }
        if (checksum.toByte() != frame.last()) return null
        return DreisamFrame(
            version = version,
            command = frame[2],
            payload = frame.copyOfRange(4, frame.lastIndex),
        )
    }

    fun u16(frame: ByteArray, offset: Int): Int =
        ((frame[offset + 1].toInt() and 0xff) shl 8) or (frame[offset].toInt() and 0xff)

    fun u16Bytes(value: Int): ByteArray =
        byteArrayOf((value and 0xff).toByte(), ((value shr 8) and 0xff).toByte())
}
