package tk.glucodata.drivers.sibionics.gs3

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class SibionicsGs3V3IdentityTests {

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    @Test
    fun transportKeyIsCaptureVerified() {
        assertEquals("01380b9a005b025dcd9ec3990937aae8", hex(SibionicsGs3V3Constants.TRANSPORT_KEY))
    }

    @Test
    fun glucoseMaskMatchesVendorKey() {
        assertEquals(0x2CFC, SibionicsGs3V3Constants.GLUCOSE_MASK)
    }

    @Test
    fun v2RevisionIsRefused() {
        assertEquals(Generation.V2, SibionicsGs3V3Version.generation("1.1.6I_V2.4.0"))
        assertEquals(Generation.V2, SibionicsGs3V3Version.generation(null))
        assertEquals(Generation.V3, SibionicsGs3V3Version.generation("1.1.6I_V3.4.0"))
        assertEquals(Generation.V3, SibionicsGs3V3Version.generation("1.1.6I_v3.4.0"))
    }

    @Test
    fun decimalAccountIdIsBigEndianPlusZeros() {
        assertArrayEquals(
            byteArrayOf(0, 0, 0, 0, 0, 0, 0x30, 0x39, 0, 0, 0, 0),
            SibionicsGs3V3AccountId.encode("12345"),
        )
    }

    @Test
    fun nonDecimalAccountIdIsSha256Prefix() {
        val encoded = SibionicsGs3V3AccountId.encode("abc")
        assertEquals(12, encoded.size)
        val digest = MessageDigest.getInstance("SHA-256").digest("abc".toByteArray(Charsets.UTF_8))
        assertArrayEquals(digest.copyOfRange(0, 12), encoded)
        assertFalse(encoded.contentEquals(SibionicsGs3V3AccountId.encode("12345")))
    }

    @Test
    fun generatedIdIsDecimalUInt64() {
        val id = SibionicsGs3V3AccountId.generate()
        assertTrue(id.matches(Regex("\\d+")))
        assertEquals(id, id.toULong().toString())
    }
}
