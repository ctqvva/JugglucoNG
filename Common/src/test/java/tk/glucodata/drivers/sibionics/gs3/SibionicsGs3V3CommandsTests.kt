package tk.glucodata.drivers.sibionics.gs3

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SibionicsGs3V3CommandsTests {

    private val mac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
    private val accountId = SibionicsGs3V3AccountId.encode("12345")

    private fun le16(value: Int): ByteArray =
        byteArrayOf((value and 0xFF).toByte(), ((value shr 8) and 0xFF).toByte())

    private fun le32(value: Long): ByteArray =
        ByteArray(4) { ((value shr (8 * it)) and 0xFF).toByte() }

    @Test
    fun authFrameIsThirtyEightBytes() {
        val frame = SibionicsGs3V3Commands.auth(mac, SibionicsGs3V3Constants.REGISTRATION_KEY_EU, accountId)
        assertEquals(38, frame.size)
        assertArrayEquals(byteArrayOf(0x25, 0xE2.toByte(), 0), frame.copyOfRange(0, 3))
        assertArrayEquals(mac, frame.copyOfRange(3, 9))
    }

    @Test(expected = IllegalArgumentException::class)
    fun authRejectsWrongSizedMac() {
        SibionicsGs3V3Commands.auth(mac.copyOf(5), SibionicsGs3V3Constants.REGISTRATION_KEY_EU, accountId)
    }

    @Test
    fun activationFrameIsNineteenBytes() {
        val frame = SibionicsGs3V3Commands.activate(0x6AF905FBL, accountId)
        assertEquals(19, frame.size)
        assertArrayEquals(
            byteArrayOf(0x12, 0x35, 0xFB.toByte(), 0x05, 0xF9.toByte(), 0x6A.toByte()),
            frame.copyOfRange(0, 6),
        )
    }

    @Test
    fun infoChecksumIsComplement() {
        val frame = SibionicsGs3V3Commands.info(0x03)
        assertArrayEquals(
            byteArrayOf(3, 0xF0.toByte(), 3, 0x0A),
            frame,
        )
        assertEquals(0, frame.fold(0) { sum, byte -> sum + (byte.toInt() and 0xFF) } % 256)
    }

    @Test
    fun historyRequestsToEnd() {
        val frame = SibionicsGs3V3Commands.history(1)
        assertArrayEquals(
            byteArrayOf(6, 0x39, 1, 0, 0, 0, 0xC0.toByte()),
            frame,
        )
        assertEquals(0, frame[3].toInt())
        assertEquals(0, frame[4].toInt())
        assertEquals(-1, frame.indexOf(0xFF.toByte()))
    }

    @Test
    fun ackParsesFiveByteForm() {
        assertEquals(
            SibionicsGs3V3Reply.Ack(0xE2, 1, 0),
            SibionicsGs3V3Reply.ack(byteArrayOf(4, 0xE2.toByte(), 1, 0, 0x19)),
        )
    }

    @Test
    fun clockParsesLittleEndianFields() {
        val activation = 0x6AF905FBL
        val current = 0x6AF905FCL
        val last = 0x6AF905FDL
        val lastIndex = 0x0102
        val startover = 7
        val payload = le16(startover) + le32(activation) + le32(current) + le32(last) + le16(lastIndex)
        assertEquals(16, payload.size)

        val plain = SibionicsGs3V3Frame.build(0xF0, payload)
        val clock = SibionicsGs3V3Reply.clock(plain)
        assertNotNull(clock)
        assertEquals(activation, clock!!.activationSeconds)
        assertEquals(current, clock.currentSeconds)
        assertEquals(last, clock.lastSeconds)
        assertEquals(lastIndex, clock.lastIndex)
        assertEquals(startover, clock.startover)

        val withSubOpcode = SibionicsGs3V3Frame.build(0xF0, byteArrayOf(0x03) + payload)
        assertEquals(clock, SibionicsGs3V3Reply.clock(withSubOpcode))
    }

    @Test
    fun clockWithStartoverThreeParsesBothFormsIdentically() {
        val activation = 0x6AF905FBL
        val current = 0x6AF905FCL
        val last = 0x6AF905FDL
        val lastIndex = 0x0102
        val startover = 3
        val payload = le16(startover) + le32(activation) + le32(current) + le32(last) + le16(lastIndex)
        assertEquals(16, payload.size)
        assertEquals(0x03.toByte(), payload[0])

        val unprefixed = SibionicsGs3V3Reply.clock(SibionicsGs3V3Frame.build(0xF0, payload))
        val prefixed = SibionicsGs3V3Reply.clock(SibionicsGs3V3Frame.build(0xF0, byteArrayOf(0x03) + payload))

        assertNotNull(unprefixed)
        assertNotNull(prefixed)
        assertEquals(unprefixed, prefixed)
        assertEquals(activation, unprefixed!!.activationSeconds)
        assertEquals(current, unprefixed.currentSeconds)
        assertEquals(last, unprefixed.lastSeconds)
        assertEquals(lastIndex, unprefixed.lastIndex)
        assertEquals(startover, unprefixed.startover)
    }

    @Test
    fun activationAckParsesEchoedTimestamp() {
        val ack = SibionicsGs3V3Reply.activationAck(
            byteArrayOf(9, 0x35, 1, 0, 0xFB.toByte(), 0x05, 0xF9.toByte(), 0x6A.toByte(), 0x3C, 0x22),
        )
        assertNotNull(ack)
        assertEquals(1, ack!!.status)
        assertEquals(0x6AF905FBL, ack.timestamp)

        val truncated = byteArrayOf(9, 0x35, 1, 0, 0xFB.toByte(), 0x05, 0xF9.toByte(), 0x6A.toByte(), 0x3C)
        assertEquals(9, truncated.size)
        assertNull(SibionicsGs3V3Reply.activationAck(truncated))

        val tooShortPayload = SibionicsGs3V3Frame.build(0x35, byteArrayOf(1, 0, 0xFB.toByte(), 0x05, 0xF9.toByte()))
        assertNull(SibionicsGs3V3Reply.activationAck(tooShortPayload))
    }

    @Test
    fun shortReplyIsNotAnAck() {
        assertNull(SibionicsGs3V3Reply.ack(byteArrayOf(4, 0x39, 0, 5)))
    }

    @Test
    fun clockPayloadUnderWrongOpcodeIsRejected() {
        val payload = le16(7) + le32(0x6AF905FBL) + le32(0x6AF905FCL) + le32(0x6AF905FDL) + le16(4)
        assertNotNull(SibionicsGs3V3Reply.clock(SibionicsGs3V3Frame.build(0xF0, payload)))
        assertNotNull(SibionicsGs3V3Reply.clock(SibionicsGs3V3Frame.build(0xF1, payload)))
        assertNull(SibionicsGs3V3Reply.clock(SibionicsGs3V3Frame.build(0x35, payload)))
    }

    @Test
    fun activationPayloadUnderWrongOpcodeIsRejected() {
        val payload = byteArrayOf(1, 0) + le32(0x6AF905FBL)
        assertNotNull(SibionicsGs3V3Reply.activationAck(SibionicsGs3V3Frame.build(0x35, payload)))
        assertNull(SibionicsGs3V3Reply.activationAck(SibionicsGs3V3Frame.build(0xF0, payload)))
    }
}
