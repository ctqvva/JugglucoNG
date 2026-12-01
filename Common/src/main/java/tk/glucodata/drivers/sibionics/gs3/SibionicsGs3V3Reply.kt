package tk.glucodata.drivers.sibionics.gs3

// Raw reply fields; meaning is left to session policy; SibionicsKit Protocol/SibionicsReply.swift:27-46.
object SibionicsGs3V3Reply {

    data class Ack(val cmd: Int, val status: Int, val detail: Int)

    data class Clock(
        val activationSeconds: Long,
        val currentSeconds: Long,
        val lastSeconds: Long,
        val lastIndex: Int,
        val startover: Int,
    )

    data class ActivationAck(val status: Int, val timestamp: Long)

    // [04][cmd][status][detail][cksum]; SibionicsKit Protocol/SibionicsReply.swift:27-46.
    fun ack(plain: ByteArray): Ack? {
        val frame = SibionicsGs3V3Frame.parse(plain) ?: return null
        val payload = frame.payload
        if (payload.size != 2) return null
        return Ack(frame.cmd, u8(payload[0]), u8(payload[1]))
    }

    // startover u16 | activation u32 | current u32 | last u32 | lastIndex u16, all little-endian.
    // A leading 0x03 sub-opcode is stripped only on the 17+ byte form; a 16-byte payload is unprefixed.
    // SibionicsKit BLE/SibionicsSession.swift:367-386.
    fun clock(plain: ByteArray): Clock? {
        val frame = SibionicsGs3V3Frame.parse(plain) ?: return null
        if (frame.cmd != SibionicsGs3V3Constants.CMD_INFO && frame.cmd != 0xF1) return null
        val payload = frame.payload
        val data = if (payload.size >= 17 && payload[0] == 0x03.toByte()) {
            payload.copyOfRange(1, payload.size)
        } else {
            payload
        }
        if (data.size < 16) return null
        return Clock(
            activationSeconds = u32(data, 2),
            currentSeconds = u32(data, 6),
            lastSeconds = u32(data, 10),
            lastIndex = u16(data, 14),
            startover = u16(data, 0),
        )
    }

    // status u8 | 0x00 | timestamp u32le; trailing bytes are ignored; SibionicsKit BLE/SibionicsSession.swift:287-302.
    fun activationAck(plain: ByteArray): ActivationAck? {
        val frame = SibionicsGs3V3Frame.parse(plain) ?: return null
        if (frame.cmd != SibionicsGs3V3Constants.CMD_ACTIVATE) return null
        val payload = frame.payload
        if (payload.size < 6) return null
        return ActivationAck(u8(payload[0]), u32(payload, 2))
    }

    private fun u8(byte: Byte): Int = byte.toInt() and 0xFF

    private fun u16(bytes: ByteArray, offset: Int): Int =
        u8(bytes[offset]) or (u8(bytes[offset + 1]) shl 8)

    private fun u32(bytes: ByteArray, offset: Int): Long =
        u8(bytes[offset]).toLong() or
            (u8(bytes[offset + 1]).toLong() shl 8) or
            (u8(bytes[offset + 2]).toLong() shl 16) or
            (u8(bytes[offset + 3]).toLong() shl 24)
}
