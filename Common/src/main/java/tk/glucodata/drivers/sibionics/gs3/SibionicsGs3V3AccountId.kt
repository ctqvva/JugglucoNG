package tk.glucodata.drivers.sibionics.gs3

import java.security.MessageDigest
import java.security.SecureRandom

object SibionicsGs3V3AccountId {

    // SibionicsKit Protocol/SibionicsAccountID.swift:88-104.
    fun encode(raw: String): ByteArray {
        val decimal = raw.toULongOrNull()
        if (decimal != null) {
            val out = ByteArray(12)
            for (i in 0 until 8) out[7 - i] = (decimal shr (8 * i)).toByte()
            return out
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .copyOfRange(0, 12)
    }

    fun generate(): String {
        val bytes = ByteArray(8)
        SecureRandom().nextBytes(bytes)
        var value = 0UL
        for (byte in bytes) value = (value shl 8) or byte.toUByte().toULong()
        return value.toString()
    }
}
