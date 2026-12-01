package tk.glucodata.drivers.sibionics.gs3

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Locale
import java.util.Random

class SibionicsGs3V3FuzzTests {

    private val mac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
    private val macHex = "AA:BB:CC:DD:EE:FF"
    private val registrationKey = SibionicsGs3V3Constants.REGISTRATION_KEY_EU
    private val accountId = SibionicsGs3V3AccountId.encode("12345")
    private val cipher = SibionicsGs3V3Cipher(mac)
    private val nowMs = 1_700_000_000_123L
    private val nowSeconds = nowMs / 1000L

    private data class FrameCase(val name: String, val plain: ByteArray)

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02X".format(Locale.ROOT, it.toInt() and 0xFF) }

    private fun wire(plain: ByteArray): ByteArray = cipher.apply(plain)

    private fun le16(value: Int): ByteArray =
        byteArrayOf((value and 0xFF).toByte(), ((value shr 8) and 0xFF).toByte())

    private fun le32(value: Long): ByteArray =
        ByteArray(4) { ((value shr (8 * it)) and 0xFF).toByte() }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun checksumIsValid(bytes: ByteArray, length: Int): Boolean =
        (0..length).fold(0) { sum, i -> sum + (bytes[i].toInt() and 0xFF) } % 256 == 0

    private fun revalidate(name: String, plain: ByteArray, parsed: SibionicsGs3V3Frame.Parsed?) {
        if (parsed == null) return
        val length = plain[0].toInt() and 0xFF
        assertTrue("$name: declared length", length >= 2 && length + 1 <= plain.size)
        assertEquals("$name: payload size", length - 2, parsed.payload.size)
        assertEquals("$name: cmd", plain[1].toInt() and 0xFF, parsed.cmd)
        assertTrue("$name: checksum", checksumIsValid(plain, length))
    }

    private fun malformedFrames(): List<FrameCase> {
        val valid = SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_HISTORY, byteArrayOf(0, 1, 2))
        val badCrc = valid.copyOf()
        badCrc[badCrc.lastIndex] = (badCrc.last().toInt() xor 0x01).toByte()
        return listOf(
            FrameCase("corrupted CRC", badCrc),
            FrameCase("truncated frame", valid.copyOf(2)),
            FrameCase("frame longer than 256", ByteArray(300) { (it * 7 + 3).toByte() }),
            FrameCase("empty payload", SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_HISTORY)),
            FrameCase("declared length mismatch", byteArrayOf(0x10, 0xF0.toByte(), 0)),
            FrameCase("no bytes", ByteArray(0)),
        )
    }

    private fun assertIllegalArgument(name: String, block: () -> Unit) {
        try {
            block()
            fail("$name must throw IllegalArgumentException")
        } catch (ignored: IllegalArgumentException) {
        }
    }

    private fun historyFirst(cursor: Int): Int {
        val session = SibionicsGs3V3Session(
            mac, registrationKey, accountId, "1.1.6I_V3.4.0", { nowMs }, cursor,
        )
        session.start()
        session.onNotification(wire(SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_AUTH, byteArrayOf(1, 0))))
        val clockPayload = le16(7) + le32(nowSeconds) + le32(nowSeconds) + le32(nowSeconds) + le16(4)
        val actions = session.onNotification(wire(SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_INFO, clockPayload)))
        assertEquals(SibionicsGs3V3Session.State.STREAMING, session.state)

        val history = actions.filterIsInstance<SibionicsGs3V3Session.Action.Send>().first { it.label == "history" }
        val parsed = SibionicsGs3V3Frame.parse(cipher.apply(history.wire))
        assertNotNull("history request", parsed)
        assertEquals(4, parsed!!.payload.size)
        assertEquals(0, parsed.payload[2].toInt())
        assertEquals(0, parsed.payload[3].toInt())
        return u16(parsed.payload, 0)
    }

    @Test
    fun malformedFramesDoNotThrowAndDecodeSafely() {
        for (case in malformedFrames()) {
            val parsed = SibionicsGs3V3Frame.parse(case.plain)
            revalidate(case.name, case.plain, parsed)

            val decoded = SibionicsGs3V3CaptureDecoder.decodeLines(
                listOf("sensor: ${hex(wire(case.plain))}"),
                macHex,
            )
            assertTrue("${case.name}: at most one entry", decoded.size <= 1)
            if (decoded.isNotEmpty()) {
                assertTrue(
                    "${case.name}: unexpected kind ${decoded[0].kind}",
                    decoded[0].kind in setOf("undecryptable", "unknown", "auth", "activation", "info", "page", "ack"),
                )
            }
        }
    }

    @Test
    fun cipherRejectsWrongMacSizesAndValidMacHandlesGarbage() {
        for (size in listOf(0, 1, 5, 7, 8)) {
            assertIllegalArgument("MAC of $size bytes") { SibionicsGs3V3Cipher(ByteArray(size)) }
        }

        val garbage = ByteArray(64) { (it * 31 + 7).toByte() }
        val decrypted = cipher.apply(garbage)
        assertArrayEquals(garbage, cipher.apply(decrypted))
        revalidate("valid MAC over garbage", decrypted, SibionicsGs3V3Frame.parse(decrypted))
    }

    @Test
    fun frameParseNeverThrowsOnSeededRandomBytes() {
        val random = Random(20_261_130L)
        for (size in 0..40) {
            repeat(25) {
                val bytes = ByteArray(size) { random.nextInt(256).toByte() }
                revalidate("random length $size", bytes, SibionicsGs3V3Frame.parse(bytes))
            }
        }
    }

    @Test
    fun infoWrapsOutOfRangeSubModulo256() {
        for (sub in listOf(-1, 14, 255, 256, -256)) {
            val frame = SibionicsGs3V3Commands.info(sub)
            val parsed = SibionicsGs3V3Frame.parse(frame)
            assertNotNull("sub $sub", parsed)
            assertEquals(SibionicsGs3V3Constants.CMD_INFO, parsed!!.cmd)
            assertArrayEquals(byteArrayOf((sub and 0xFF).toByte()), parsed.payload)
            assertTrue("sub $sub checksum", checksumIsValid(frame, frame[0].toInt() and 0xFF))
        }
    }

    @Test
    fun authAndActivateRejectWrongSizedKeysAndAccountIds() {
        assertIllegalArgument("auth 5-byte MAC") {
            SibionicsGs3V3Commands.auth(mac.copyOf(5), registrationKey, accountId)
        }
        assertIllegalArgument("auth 15-byte key") {
            SibionicsGs3V3Commands.auth(mac, registrationKey.copyOf(15), accountId)
        }
        assertIllegalArgument("auth 17-byte key") {
            SibionicsGs3V3Commands.auth(mac, registrationKey.copyOf(17), accountId)
        }
        assertIllegalArgument("auth 11-byte account id") {
            SibionicsGs3V3Commands.auth(mac, registrationKey, accountId.copyOf(11))
        }
        assertIllegalArgument("auth 13-byte account id") {
            SibionicsGs3V3Commands.auth(mac, registrationKey, accountId.copyOf(13))
        }
        assertIllegalArgument("activate 0-byte account id") {
            SibionicsGs3V3Commands.activate(nowSeconds, ByteArray(0))
        }
        assertIllegalArgument("activate 11-byte account id") {
            SibionicsGs3V3Commands.activate(nowSeconds, accountId.copyOf(11))
        }
        assertIllegalArgument("activate 13-byte account id") {
            SibionicsGs3V3Commands.activate(nowSeconds, accountId.copyOf(13))
        }
    }

    @Test
    fun sessionFirstRequestStaysInSixteenBitRange() {
        for ((cursor, expected) in listOf(
            -100 to 0,
            -1 to 0,
            0 to 0,
            100 to 101,
            0xFFFE to 0xFFFF,
            0xFFFF to 0xFFFF,
            0x1_0000 to 0xFFFF,
        )) {
            val first = historyFirst(cursor)
            assertTrue("cursor $cursor produced $first", first in 0..0xFFFF)
            assertEquals("cursor $cursor", expected, first)
        }
    }

    @Test
    fun recordDecodeRejectsShortBytesAndToleratesGarbage() {
        for ((index, bytes) in listOf(
            ByteArray(0),
            byteArrayOf(0xFF.toByte()),
            ByteArray(15) { 0xFF.toByte() },
        ).withIndex()) {
            assertNull("short case $index", SibionicsGs3V3Record.decode(bytes, index))
        }

        val garbage = ByteArray(16) { (it * 41 + 9).toByte() }
        val record = SibionicsGs3V3Record.decode(garbage, 7)
        assertNotNull("16-byte garbage is decoded as a record", record)
        assertEquals(7, record!!.index)
        assertNull(SibionicsGs3V3Page.parse(garbage))
    }
}
