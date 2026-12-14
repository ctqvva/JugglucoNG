package tk.glucodata.drivers.futan

/**
 * The code on the box. The vendor's own reader takes no GS1 identifiers for this family: a
 * payload of at least 60 characters, whose last 14 are the sensor's serial. Everything the
 * radio needs follows from that serial — the auth key from its first five bytes and the
 * device address from them reversed — so one scan is enough to activate.
 */
data class FutanQrPayload(val serialNumber: String, val authKeyHex: String, val mac: String)

object FutanQrCode {
    private const val MIN_LENGTH = 60
    private const val GS_SEPARATOR = '\u001D'
    private const val SERIAL_LENGTH = 14
    private val EVEN_HEAD = intArrayOf(1, 3, 0, 2, 4)
    private val ODD_HEAD = intArrayOf(0, 2, 4, 1, 3)
    private val MASTER = intArrayOf(99, 111, 102, 111, 101, 67, 71, 77)

    fun parse(raw: String): FutanQrPayload? {
        val code = raw.replace(GS_SEPARATOR, ' ').trim().uppercase()
        if (code.length < MIN_LENGTH) return null
        return fromSerial(code.takeLast(SERIAL_LENGTH))
    }

    /** Everything the radio needs when only the 14-character serial is known. */
    fun fromSerial(serial: String): FutanQrPayload? {
        val sn = serial.trim().uppercase()
        if (!FutanPersistence.isValidSn(sn)) return null
        val head = sn.take(10).chunked(2).mapNotNull { it.toIntOrNull(16) }
        if (head.size != 5) return null
        return FutanQrPayload(sn, authKeyHex(head), mac(sn))
    }

    /**
     * Five bytes of the serial, rearranged by the parity of their sum and padded to eight,
     * exclusive-or'ed with the shifted master word.
     */
    private fun authKeyHex(head: List<Int>): String {
        val order = if (head.sum() % 2 == 0) EVEN_HEAD else ODD_HEAD
        return order.map { head[it] }
            .plus(listOf(0, 0, 0))
            .mapIndexed { index, byte -> "%02X".format(byte xor master(index)) }
            .joinToString("")
    }

    private fun master(index: Int): Int {
        val letter = MASTER[index]
        return if (letter in 65..90) letter + 3 else letter + 6
    }

    private fun mac(serial: String): String =
        "C0:" + listOf(8, 6, 4, 2, 0).map { serial.substring(it, it + 2) }.joinToString(":")
}
