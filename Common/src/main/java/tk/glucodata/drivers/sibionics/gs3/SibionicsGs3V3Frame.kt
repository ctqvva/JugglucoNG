package tk.glucodata.drivers.sibionics.gs3

object SibionicsGs3V3Frame {

    data class Parsed(val cmd: Int, val payload: ByteArray)

    // cksum = (-sum(all plaintext bytes)) & 0xFF; SibionicsKit Protocol/SibionicsFrame.swift:36-46.
    fun checksum(bytes: ByteArray, count: Int): Byte {
        var sum = 0
        for (i in 0 until count) sum += bytes[i].toInt() and 0xFF
        return (-sum and 0xFF).toByte()
    }

    // [len][cmd][payload…][cksum], len = 2 + payload size; SibionicsKit Protocol/SibionicsFrame.swift:75-100.
    fun build(cmd: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val len = 2 + payload.size
        require(len <= 0xFF) { "Frame too long" }
        val out = ByteArray(len + 1)
        out[0] = len.toByte()
        out[1] = cmd.toByte()
        payload.copyInto(out, 2)
        out[len] = checksum(out, len)
        return out
    }

    // Trim decrypted notifications to bytes[0] + 1; trailing block padding is tolerated.
    // SibionicsKit Crypto/SibionicsCipher.swift:73-88, Protocol/SibionicsFrame.swift:75-100.
    fun parse(plain: ByteArray): Parsed? {
        if (plain.size < 3) return null
        val len = plain[0].toInt() and 0xFF
        val end = len + 1
        if (len < 2 || end > plain.size) return null
        val frame = plain.copyOfRange(0, end)
        if (sum(frame) % 256 != 0) return null
        return Parsed(frame[1].toInt() and 0xFF, frame.copyOfRange(2, len))
    }

    private fun sum(bytes: ByteArray): Int {
        var total = 0
        for (byte in bytes) total += byte.toInt() and 0xFF
        return total
    }
}
