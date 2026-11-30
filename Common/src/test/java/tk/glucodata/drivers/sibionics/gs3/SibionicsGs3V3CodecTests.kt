package tk.glucodata.drivers.sibionics.gs3

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SibionicsGs3V3CodecTests {

    private val mac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())

    private fun sum(bytes: ByteArray): Int = bytes.fold(0) { acc, byte -> acc + (byte.toInt() and 0xFF) }

    @Test
    fun ivIsMacPlusTenZeros() {
        val cipher = SibionicsGs3V3Cipher(mac)
        assertArrayEquals(mac + ByteArray(10), cipher.iv)
        mac[0] = 0
        assertArrayEquals(byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()) + ByteArray(10), cipher.iv)
    }

    @Test
    fun mutatingExposedIvDoesNotChangeCiphertext() {
        val frame = ByteArray(38) { (it * 19 + 3).toByte() }
        val cipher = SibionicsGs3V3Cipher(mac)
        val expected = cipher.apply(frame)
        cipher.iv[0] = (cipher.iv[0].toInt() xor 0xFF).toByte()
        assertArrayEquals(expected, cipher.apply(frame))
    }

    @Test(expected = IllegalArgumentException::class)
    fun cipherRequiresSixByteMac() {
        SibionicsGs3V3Cipher(mac.copyOf(5))
    }

    @Test
    fun ofbIsSelfInverse() {
        val frame = ByteArray(38) { (it * 13 + 7).toByte() }
        val cipher = SibionicsGs3V3Cipher(mac)
        assertArrayEquals(frame, cipher.apply(cipher.apply(frame)))
    }

    @Test
    fun identicalPlaintextGivesIdenticalCiphertext() {
        val frame = ByteArray(38) { (it * 11 + 5).toByte() }
        val cipher = SibionicsGs3V3Cipher(mac)
        assertArrayEquals(cipher.apply(frame), cipher.apply(frame))
        assertArrayEquals(cipher.apply(frame), SibionicsGs3V3Cipher(mac).apply(frame))
    }

    @Test
    fun cipherDoesNotMutateInput() {
        val frame = ByteArray(38) { (it * 17 + 9).toByte() }
        val snapshot = frame.copyOf()
        SibionicsGs3V3Cipher(mac).apply(frame)
        assertArrayEquals(snapshot, frame)
    }

    @Test
    fun checksumMatchesVendorRule() {
        assertEquals(0x06.toByte(), SibionicsGs3V3Frame.checksum(byteArrayOf(3, 0xF0.toByte(), 7), 3))
    }

    @Test
    fun frameRoundTrip() {
        val frame = SibionicsGs3V3Frame.build(0xF0, byteArrayOf(7, 6))
        assertEquals(0, sum(frame) % 256)
        val parsed = SibionicsGs3V3Frame.parse(frame)
        assertNotNull(parsed)
        assertEquals(0xF0, parsed!!.cmd)
        assertArrayEquals(byteArrayOf(7, 6), parsed.payload)
    }

    @Test
    fun corruptFrameIsRejected() {
        val frame = SibionicsGs3V3Frame.build(0xF0, byteArrayOf(7, 6))
        frame[3] = (frame[3].toInt() xor 0x01).toByte()
        assertNull(SibionicsGs3V3Frame.parse(frame))
    }

    @Test
    fun paddedTrailingBytesAreIgnored() {
        val frame = SibionicsGs3V3Frame.build(0xF0, byteArrayOf(7, 6))
        val parsed = SibionicsGs3V3Frame.parse(frame + ByteArray(2))
        assertNotNull(parsed)
        assertEquals(0xF0, parsed!!.cmd)
        assertArrayEquals(byteArrayOf(7, 6), parsed.payload)
    }

    @Test
    fun declaredLengthMustFitBuffer() {
        assertNull(SibionicsGs3V3Frame.parse(byteArrayOf(0x10, 0xF0.toByte(), 0)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun buildRejectsOversizedPayload() {
        SibionicsGs3V3Frame.build(0xF0, ByteArray(254))
    }
}
