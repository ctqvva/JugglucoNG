package tk.glucodata.drivers.sibionics.gs3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class SibionicsGs3V3CaptureDecoderTests {

    private val mac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
    private val macHex = "AA:BB:CC:DD:EE:FF"
    private val registrationKey = SibionicsGs3V3Constants.REGISTRATION_KEY_EU
    private val accountId = SibionicsGs3V3AccountId.encode("12345")
    private val cipher = SibionicsGs3V3Cipher(mac)

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02X".format(Locale.ROOT, it.toInt() and 0xFF) }

    private fun wire(plain: ByteArray): ByteArray = cipher.apply(plain)

    private fun le16(value: Int): ByteArray =
        byteArrayOf((value and 0xFF).toByte(), ((value shr 8) and 0xFF).toByte())

    private fun record(displayGlucoseRaw: Int): ByteArray {
        val record = ByteArray(16)
        record[6] = (displayGlucoseRaw and 0xFF).toByte()
        record[7] = ((displayGlucoseRaw shr 8) and 0xFF).toByte()
        return record
    }

    private fun fixtures(): List<String> {
        val auth = wire(SibionicsGs3V3Commands.auth(mac, registrationKey, accountId))
        val activation = wire(SibionicsGs3V3Commands.activate(0x6AF905FBL, accountId))
        val pagePlain = SibionicsGs3V3Frame.build(
            SibionicsGs3V3Constants.CMD_DATA_HISTORY,
            byteArrayOf(2) + le16(100) + record(123) + record(456) + le16(7),
        )
        val page = wire(pagePlain)
        val ack = wire(SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_AUTH, byteArrayOf(1, 0)))
        val corruptPlain = SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_INFO, byteArrayOf(3))
        corruptPlain[corruptPlain.lastIndex] = (corruptPlain.last().toInt() xor 0xFF).toByte()
        val corrupt = wire(corruptPlain)
        return listOf(
            "sensor: ${hex(auth)}",
            "phone ${hex(activation)}",
            "tx:${hex(page)}",
            "rx ${hex(ack)}",
            "this is not a hex line",
            "sensor: ${hex(corrupt)}",
        )
    }

    @Test
    fun classifiesSyntheticCaptureWithOriginalLineNumbers() {
        val decoded = SibionicsGs3V3CaptureDecoder.decodeLines(fixtures(), macHex)

        assertEquals(5, decoded.size)
        assertEquals(listOf(1, 2, 3, 4, 6), decoded.map { it.line })
        assertEquals(listOf("sensor", "phone", "tx", "rx", "sensor"), decoded.map { it.direction })
        assertEquals(listOf("auth", "activation", "page", "ack", "undecryptable"), decoded.map { it.kind })
        assertEquals(
            listOf(
                SibionicsGs3V3Constants.CMD_AUTH,
                SibionicsGs3V3Constants.CMD_ACTIVATE,
                SibionicsGs3V3Constants.CMD_DATA_HISTORY,
                SibionicsGs3V3Constants.CMD_AUTH,
                -1,
            ),
            decoded.map { it.cmd },
        )
    }

    @Test
    fun authDetailShowsRegistrationKeyAndAccountId() {
        val decoded = SibionicsGs3V3CaptureDecoder.decodeLines(fixtures(), macHex)

        assertTrue(decoded[0].detail.contains("reg=${hex(registrationKey)}"))
        assertTrue(decoded[0].detail.contains("account=${hex(accountId)}"))
    }

    @Test
    fun activationDetailShowsUnixSecondsAndAccountId() {
        val decoded = SibionicsGs3V3CaptureDecoder.decodeLines(fixtures(), macHex)

        assertTrue(decoded[1].detail.contains("unix=1794704891"))
        assertTrue(decoded[1].detail.contains("account=${hex(accountId)}"))
    }

    @Test
    fun activationReplyWithTrailingBytesShowsStatusAndEchoedTimestamp() {
        val payload = byteArrayOf(1, 0, 0xFB.toByte(), 0x05, 0xF9.toByte(), 0x6A.toByte(), 0x3C, 0x22)
        val reply = SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_ACTIVATE, payload)
        val decoded = SibionicsGs3V3CaptureDecoder.decodeLines(listOf("sensor: ${hex(wire(reply))}"), macHex)

        assertEquals(1, decoded.size)
        assertEquals("activation", decoded[0].kind)
        assertTrue(decoded[0].detail.contains("status=1"))
        assertTrue(decoded[0].detail.contains("timestamp=1794704891"))
        assertFalse(decoded[0].detail.contains("unix="))
    }

    @Test
    fun pageDetailShowsCmdStartCountAndMmolTimesTen() {
        val decoded = SibionicsGs3V3CaptureDecoder.decodeLines(fixtures(), macHex)

        assertTrue(decoded[2].detail.contains("cmd=0x39"))
        assertTrue(decoded[2].detail.contains("start=100"))
        assertTrue(decoded[2].detail.contains("count=2"))
        assertTrue(decoded[2].detail.contains("mmol10=[123,456]"))
    }

    @Test
    fun ackDetailShowsCmdStatusAndDetail() {
        val decoded = SibionicsGs3V3CaptureDecoder.decodeLines(fixtures(), macHex)

        assertEquals("cmd=0xE2 status=1 detail=0", decoded[3].detail)
    }

    @Test
    fun outputIsDeterministicAndMacSeparatorsDoNotMatter() {
        val lines = fixtures()

        assertEquals(
            SibionicsGs3V3CaptureDecoder.decodeLines(lines, macHex),
            SibionicsGs3V3CaptureDecoder.decodeLines(lines, macHex),
        )
        assertEquals(
            SibionicsGs3V3CaptureDecoder.decodeLines(lines, macHex),
            SibionicsGs3V3CaptureDecoder.decodeLines(lines, hex(mac)),
        )
    }

    @Test
    fun malformedMacOrFrameNeverThrows() {
        val lines = fixtures()

        val badMac = SibionicsGs3V3CaptureDecoder.decodeLines(lines, "AABBCCDDEE")
        assertEquals(5, badMac.size)
        assertTrue(badMac.all { it.kind == "undecryptable" })

        val mixed = SibionicsGs3V3CaptureDecoder.decodeLines(listOf("", "GG:HH", "123", "ZZ:ZZ"), macHex)
        assertTrue(mixed.isEmpty())
    }
}
