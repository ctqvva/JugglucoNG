package tk.glucodata.drivers.sibionics

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.drivers.sibionics.SibionicsGs3Protocol.FrameCipher
import tk.glucodata.drivers.sibionics.SibionicsGs3Protocol.Message

class SibionicsGs3ProtocolTest {
    private val mac = bytes("C1 02 03 A4 B5 F6")

    @Test
    fun `sysinfo frames match the vendor's hardcoded bytes`() {
        // The vendor hardcodes these; they pin the CRC rule (-sum & 0xFF) and the framing.
        assertArrayEquals(bytes("03 F0 0F FE"), SibionicsGs3Protocol.buildSysInfo(15))
        assertArrayEquals(bytes("03 F0 01 0C"), SibionicsGs3Protocol.buildSysInfo(1))
        assertArrayEquals(bytes("03 F0 07 06"), SibionicsGs3Protocol.buildSysInfo(7))
    }

    @Test
    fun `auth v3 carries mac, session key and the fixed nonce`() {
        val p = SibionicsGs3Protocol.buildAuthV3(mac)
        assertEquals(38, p.size)
        assertEquals(0x25, p[0].u())
        assertEquals(0xE2, p[1].u())
        assertEquals(0x00, p[2].u())
        assertArrayEquals(mac, p.copyOfRange(3, 9))
        assertArrayEquals("GKSHGDU0TYA456G4".toByteArray(), p.copyOfRange(9, 25))
        assertArrayEquals(bytes("1C 7C 8B DB 4E 02 00 00 00 00 00 00"), p.copyOfRange(25, 37))
        assertTrue(SibionicsGs3Protocol.isValidFrame(p))
    }

    @Test
    fun `auth v2 is the 26-byte form`() {
        val p = SibionicsGs3Protocol.buildAuthV2(mac)
        assertEquals(26, p.size)
        assertArrayEquals(bytes("19 01 00"), p.copyOfRange(0, 3))
        assertArrayEquals(mac, p.copyOfRange(3, 9))
        assertArrayEquals("GKSHGDU0TYA456G4".toByteArray(), p.copyOfRange(9, 25))
        assertTrue(SibionicsGs3Protocol.isValidFrame(p))
    }

    @Test
    fun `session key is the one the CN registration key derives`() {
        assertArrayEquals(
            SibionicsProtocol.deriveSessionKey(SibionicsConstants.Variant.CHINESE),
            SibionicsGs3Protocol.SESSION_KEY,
        )
        assertArrayEquals(
            SibionicsProtocol.deriveSessionKey(SibionicsConstants.Variant.GS3_CN),
            SibionicsGs3Protocol.SESSION_KEY,
        )
    }

    @Test
    fun `bind-in, id-bind, activate, time and get-data layouts`() {
        val time = 0x6543_2101L
        val bindIn = SibionicsGs3Protocol.buildBindIn(time)
        assertEquals(19, bindIn.size)
        assertArrayEquals(bytes("12 35 01 21 43 65"), bindIn.copyOfRange(0, 6))
        assertArrayEquals(SibionicsGs3Protocol.FIXED_NONCE, bindIn.copyOfRange(6, 18))

        val idBind = SibionicsGs3Protocol.buildIdBind(1)
        assertEquals(16, idBind.size)
        assertArrayEquals(bytes("0F 13 01"), idBind.copyOfRange(0, 3))
        assertArrayEquals(SibionicsGs3Protocol.FIXED_NONCE, idBind.copyOfRange(3, 15))
        assertEquals(2, SibionicsGs3Protocol.buildIdBind(2)[2].u())

        assertArrayEquals(bytes("06 0F 01 21 43 65"), SibionicsGs3Protocol.buildActivate(time).copyOf(6))
        assertArrayEquals(bytes("06 03 01 21 43 65"), SibionicsGs3Protocol.buildTime(time).copyOf(6))
        assertArrayEquals(bytes("06 39 34 12 00 00"), SibionicsGs3Protocol.buildGetDataV3(0x1234).copyOf(6))
        assertArrayEquals(bytes("06 14 34 12 00 00"), SibionicsGs3Protocol.buildGetDataV2(0x1234).copyOf(6))
        listOf(bindIn, idBind, SibionicsGs3Protocol.buildGetDataV3(7)).forEach {
            assertTrue(SibionicsGs3Protocol.isValidFrame(it))
        }
    }

    @Test
    fun `reply types map wire cmd to vendor internal reply type`() {
        val expected = mapOf(
            0x00 to 0xC001,
            0x01 to 0xC002,
            0xE2 to 0xC0E3,
            0x03 to 0xC004,
            0x0F to 0xC010,
            0x13 to 0xC014,
            0x14 to 0xC015,
            0x35 to 0xC039,
            0x38 to 0xC045,
            0x39 to 0xC03A,
        )
        expected.forEach { (cmd, reply) -> assertEquals(reply, SibionicsGs3Protocol.replyType(cmd)) }
    }

    @Test
    fun `aes keystream is standard OFB`() {
        val data = ByteArray(53) { (it * 7 + 3).toByte() }
        val iv = SibionicsGs3Protocol.registeredIv(mac)
        val jce = Cipher.getInstance("AES/OFB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(SibionicsGs3Protocol.AUTH_KEY, "AES"), IvParameterSpec(iv))
        }.doFinal(data)
        assertArrayEquals(jce, SibionicsGs3Protocol.aesOfb(SibionicsGs3Protocol.AUTH_KEY, iv, data))
    }

    @Test
    fun `registered iv is the mac followed by ten zero bytes`() {
        assertArrayEquals(mac + ByteArray(10), SibionicsGs3Protocol.registeredIv(mac))
    }

    @Test
    fun `rc4 fallback uses the shared master key`() {
        val plain = SibionicsGs3Protocol.buildAuthV2(mac)
        assertArrayEquals(
            SibionicsProtocol.encrypt(plain),
            SibionicsGs3Protocol.applyCipher(FrameCipher.RC4, mac, plain),
        )
    }

    @Test
    fun `every cipher round-trips and is recognised on the way in`() {
        val plain = SibionicsGs3Protocol.frame(0xE3, bytes("00 00"))
        FrameCipher.entries.forEach { cipher ->
            val wire = SibionicsGs3Protocol.applyCipher(cipher, mac, plain)!!
            assertArrayEquals(cipher.name, plain, SibionicsGs3Protocol.applyCipher(cipher, mac, wire))
            val decoded = SibionicsGs3Protocol.decodeIncoming(wire, FrameCipher.REGISTERED_V3, mac)
            assertArrayEquals(cipher.name, plain, decoded?.plain)
        }
    }

    @Test
    fun `registered cipher needs an identity`() {
        assertNull(SibionicsGs3Protocol.applyCipher(FrameCipher.REGISTERED_V3, null, bytes("01 02")))
    }

    @Test
    fun `incoming order tries plain then the current cipher`() {
        assertEquals(
            listOf(FrameCipher.PLAIN, FrameCipher.RC4, FrameCipher.REGISTERED_V3, FrameCipher.AES_OFB_ZERO),
            SibionicsGs3Protocol.incomingOrder(FrameCipher.RC4),
        )
        assertEquals(
            listOf(FrameCipher.PLAIN, FrameCipher.REGISTERED_V3, FrameCipher.AES_OFB_ZERO, FrameCipher.RC4),
            SibionicsGs3Protocol.incomingOrder(FrameCipher.REGISTERED_V3),
        )
    }

    @Test
    fun `frame validation needs exact length and crc`() {
        val good = SibionicsGs3Protocol.frame(0xE3, bytes("00 00"))
        assertTrue(SibionicsGs3Protocol.isValidFrame(good))
        assertFalse(SibionicsGs3Protocol.isValidFrame(good + byteArrayOf(0)))
        assertFalse(SibionicsGs3Protocol.isValidFrame(good.copyOf(good.size - 1)))
        assertFalse(SibionicsGs3Protocol.isValidFrame(good.copyOf().also { it[2] = 1 }))
    }

    @Test
    fun `acks echo the request cmd on the wire in short and bind-in forms`() {
        // Real hardware trace (SIBI:AAA263101PZ6): 04 E2 01 00 19 -> Ack(cmd=226, result=1, arg=0).
        val ack = SibionicsGs3Protocol.parse(SibionicsGs3Protocol.frame(0xE2, bytes("01 00"))) as Message.Ack
        assertEquals(0xE2, ack.cmd)
        assertEquals(0xC0E3, ack.replyType)
        assertEquals(1, ack.result)
        assertEquals(0, ack.arg)

        val bindIn = SibionicsGs3Protocol.frame(0x35, bytes("01 00 44 33 22 11 3C"))
        assertEquals(10, bindIn.size)
        val parsed = SibionicsGs3Protocol.parse(bindIn) as Message.Ack
        assertEquals(0x35, parsed.cmd)
        assertEquals(0xC039, parsed.replyType)
        assertEquals(1, parsed.result)
        assertEquals(0, parsed.arg)
    }

    @Test
    fun `sysinfo replies parse their subtype and format hex in toString`() {
        val reply = SibionicsGs3Protocol.parse(SibionicsGs3Protocol.frame(0xF0, bytes("0F AA BB"))) as Message.SysInfo
        assertEquals(15, reply.subtype)
        assertArrayEquals(bytes("AA BB"), reply.payload)
        assertTrue(reply.toString().contains("AA BB"))

        val f1Reply = SibionicsGs3Protocol.parse(SibionicsGs3Protocol.frame(0xF1, bytes("0F 01"))) as Message.SysInfo
        assertEquals(15, f1Reply.subtype)
        assertArrayEquals(bytes("01"), f1Reply.payload)

        val unknown = Message.Unknown(bytes("DE AD BE EF"))
        assertTrue(unknown.toString().contains("DE AD BE EF"))
    }

    @Test
    fun `parseClock handles standard 16-byte, 0x03-prefixed 17-byte, and truncated payloads`() {
        val standard = bytes("02 00 10 20 30 65 20 20 30 65 18 20 30 65 34 01")
        val clock = SibionicsGs3Protocol.parseClock(standard)!!
        assertEquals(2, clock.startover)
        assertEquals(0x65302010L, clock.activationTimeSec)
        assertEquals(0x65302020L, clock.currentTimeSec)
        assertEquals(0x65302018L, clock.lastTimeSec)
        assertEquals(0x0134, clock.lastIndex)

        val prefixed = byteArrayOf(0x03) + standard
        assertEquals(clock, SibionicsGs3Protocol.parseClock(prefixed))

        assertNull(SibionicsGs3Protocol.parseClock(standard.copyOf(15)))
    }

    @Test
    fun `history page decodes glucose, indices, ages and v3 byte-10 trend without reading re_voltage`() {
        // Real hardware captures carry 0x61 at byte 14 (re_voltage 0x2B61) and V3 trend in byte 10 & 7.
        val page = page(cmd = 0x39, start = 100, trailer = 3, glucoseX10 = listOf(56, 61, 123), trendFlags = 0x61, v3FlagsA = 0x05)
        assertEquals(3 * 16 + 8, page.size)
        val parsed = SibionicsGs3Protocol.parse(page) as Message.GlucosePage
        assertTrue(parsed.isHistoryPage)
        assertEquals(100, parsed.startIndex)
        assertEquals(3, parsed.trailer)
        assertEquals(listOf(100, 101, 102), parsed.records.map { it.index })
        assertEquals(listOf(56, 61, 123), parsed.records.map { it.glucoseX10 })
        // (last + count - 1) - i
        assertEquals(listOf(5, 4, 3), parsed.records.map { it.ageRecords })
        assertEquals(SibionicsProtocol.Trend.NOT_DETERMINED, parsed.records.first().trend)
        assertEquals(12.3f * SibionicsConstants.MGDL_PER_MMOLL, parsed.records.last().mgdl, 0.001f)
    }

    @Test
    fun `v3 byte-10 trend codes and captured gs3 records feed gs1 pro storage policy`() {
        assertEquals(SibionicsProtocol.Trend.FALLING_RAPIDLY, SibionicsGs3Protocol.v3Trend(0))
        assertEquals(SibionicsProtocol.Trend.FALLING, SibionicsGs3Protocol.v3Trend(1))
        assertEquals(SibionicsProtocol.Trend.STABLE, SibionicsGs3Protocol.v3Trend(2))
        assertEquals(SibionicsProtocol.Trend.RISING, SibionicsGs3Protocol.v3Trend(3))
        assertEquals(SibionicsProtocol.Trend.RISING_RAPIDLY, SibionicsGs3Protocol.v3Trend(4))
        assertEquals(SibionicsProtocol.Trend.NOT_DETERMINED, SibionicsGs3Protocol.v3Trend(5))

        // Captured records from SIBI:AAA263101PZ6 post-warm-up trace (idx=705 anchor, 707, 708).
        val rec705Raw = bytes("B0 2D 77 27 C5 2C 37 00 CB 2C 01 04 CD 2A 61 2B")
        val rec707Raw = bytes("B2 2D 70 27 BD 2C 01 FF CB 2C 01 04 D6 2A 61 2B")
        val rec708Raw = bytes("B3 2D 75 27 BC 2C 01 FF CB 2C 01 04 D6 2A 61 2B")
        val rec600Raw = bytes("CA 2D 75 27 D1 2C 36 00 CA 2C 02 04 BD 2A 61 2B")
        val rec696Raw = bytes("B6 2D 77 27 BC 2C 01 FF C6 2C 00 04 C4 2A 61 2B")

        fun parseSingle(cmd: Int, index: Int, raw: ByteArray): SibionicsGs3Protocol.Record {
            val payload = ByteArray(3 + 16 + 2)
            payload[0] = 1
            payload[1] = (index and 0xFF).toByte()
            payload[2] = (index ushr 8).toByte()
            raw.copyInto(payload, 3)
            val parsed = SibionicsGs3Protocol.parse(SibionicsGs3Protocol.frame(cmd, payload)) as Message.GlucosePage
            return parsed.records.single()
        }

        val r600 = parseSingle(0x39, 600, rec600Raw)
        val r696 = parseSingle(0x39, 696, rec696Raw)
        val r705 = parseSingle(0x39, 705, rec705Raw)
        val r707 = parseSingle(0x39, 707, rec707Raw)
        val r708 = parseSingle(0x32, 708, rec708Raw)

        assertEquals(SibionicsProtocol.Trend.STABLE, r600.trend)
        assertEquals(SibionicsProtocol.Trend.FALLING_RAPIDLY, r696.trend)
        assertEquals(SibionicsProtocol.Trend.FALLING, r705.trend)
        assertEquals(SibionicsProtocol.Trend.FALLING, r708.trend)

        val policy = SibionicsGs1ProStoragePolicy()
        val eval = policy.evaluate(listOfNotNull(r705.toV3GsRecord(), r707.toV3GsRecord(), r708.toV3GsRecord()))
        assertEquals(3, eval.decisions.size)
        // idx=705: anchor display=55 (5.5 mmol/L), current=57 (5.7 mmol/L) -> delta = -2
        assertEquals(5.5f * SibionicsConstants.MGDL_PER_MMOLL, eval.decisions[0].autoMgdl!!, 0.01f)
        assertEquals(5.7f * SibionicsConstants.MGDL_PER_MMOLL, eval.decisions[0].rawMgdl!!, 0.01f)
        assertEquals(0f, eval.decisions[0].tempC, 0.001f)
        // idx=707: display=65281 sentinel, current=65 -> Auto=63 (6.3 mmol/L), Raw=65 (6.5 mmol/L)
        assertEquals(6.3f * SibionicsConstants.MGDL_PER_MMOLL, eval.decisions[1].autoMgdl!!, 0.01f)
        assertEquals(6.5f * SibionicsConstants.MGDL_PER_MMOLL, eval.decisions[1].rawMgdl!!, 0.01f)
        // idx=708: live push, current=64 -> Auto=62 (6.2 mmol/L), Raw=64 (6.4 mmol/L)
        assertEquals(6.2f * SibionicsConstants.MGDL_PER_MMOLL, eval.decisions[2].autoMgdl!!, 0.01f)
        assertEquals(6.4f * SibionicsConstants.MGDL_PER_MMOLL, eval.decisions[2].rawMgdl!!, 0.01f)
    }

    @Test
    fun `live page is current`() {
        val parsed = SibionicsGs3Protocol.parse(page(cmd = 0x32, start = 9, trailer = 0, glucoseX10 = listOf(70))) as Message.GlucosePage
        assertFalse(parsed.isHistoryPage)
        assertEquals(0, parsed.records.single().ageRecords)
        // A multi-record live page counts back from its newest record.
        assertEquals(listOf(2, 1, 0), (0 until 3).map { SibionicsGs3Protocol.ageRecords(0x32, 0, 3, it) })
    }

    @Test
    fun `empty page and wrong sizes`() {
        val empty = SibionicsGs3Protocol.parse(page(cmd = 0x39, start = 1, trailer = 0, glucoseX10 = emptyList()))
        assertTrue(empty is Message.GlucosePage && empty.records.isEmpty())
        // A 0x39 frame of ACK size is the GetData V3 ACK, not data.
        val ack = SibionicsGs3Protocol.parse(SibionicsGs3Protocol.frame(0x39, bytes("01 00"))) as Message.Ack
        assertEquals(0x39, ack.cmd)
        assertEquals(0xC03A, ack.replyType)
    }

    @Test
    fun `record diagnostic includes decoded candidate fields and raw hex`() {
        val parsed = SibionicsGs3Protocol.parse(page(cmd = 0x39, start = 5, trailer = 0, glucoseX10 = listOf(54))) as Message.GlucosePage
        val diag = SibionicsGs3Protocol.formatRecordDiagnostic(parsed.records.single())
        assertTrue(diag.contains("idx=5"))
        assertTrue(diag.contains("off4Dec=54"))
        assertTrue(diag.contains("raw="))
    }

    @Test
    fun `glucose bytes carry their own encryption layer`() {
        // The record bytes on the wire are not the plain value.
        val wire = page(cmd = 0x32, start = 1, trailer = 0, glucoseX10 = listOf(0x0102))
        val stored = (wire[9].u()) or (wire[10].u() shl 8)
        assertTrue(stored != 0x0102)
        assertEquals(0x0102, (SibionicsGs3Protocol.parse(wire) as Message.GlucosePage).records.single().glucoseX10)
    }

    @Test
    fun `implausible values are flagged`() {
        val parsed = SibionicsGs3Protocol.parse(page(0x32, 1, 0, listOf(0, 501, 500))) as Message.GlucosePage
        assertEquals(listOf(false, false, true), parsed.records.map { it.isPlausible })
    }

    @Test
    fun `data request start index`() {
        assertEquals(1, SibionicsGs3Protocol.requestStartIndex(0))
        assertEquals(43, SibionicsGs3Protocol.requestStartIndex(42))
        assertEquals(0xFFFF, SibionicsGs3Protocol.requestStartIndex(0xFFFF))
    }

    @Test
    fun `a split frame is recognised as a prefix`() {
        val frame = SibionicsGs3Protocol.applyCipher(FrameCipher.REGISTERED_V3, mac, page(0x39, 1, 0, listOf(50, 51)))!!
        assertNull(SibionicsGs3Protocol.decodeIncoming(frame.copyOf(20), FrameCipher.REGISTERED_V3, mac))
        assertTrue(SibionicsGs3Protocol.couldBeFramePrefix(frame.copyOf(20), FrameCipher.REGISTERED_V3, mac))
    }

    companion object {
        fun bytes(hex: String): ByteArray =
            hex.split(' ').filter { it.isNotBlank() }.map { it.toInt(16).toByte() }.toByteArray()

        private fun Byte.u(): Int = toInt() and 0xFF

        /** A plaintext glucose page as the sensor would frame it. */
        fun page(
            cmd: Int,
            start: Int,
            trailer: Int,
            glucoseX10: List<Int>,
            trendFlags: Int = 0x20,
            v3FlagsA: Int = 0x05,
        ): ByteArray {
            val count = glucoseX10.size
            val payload = ByteArray(3 + count * 16 + 2)
            payload[0] = count.toByte()
            payload[1] = (start and 0xFF).toByte()
            payload[2] = (start ushr 8).toByte()
            glucoseX10.forEachIndexed { i, value ->
                val base = 3 + i * 16
                val enc = SibionicsGs3Protocol.aesOfb(
                    SibionicsGs3Protocol.GLUCOSE_KEY,
                    ByteArray(16),
                    byteArrayOf((value and 0xFF).toByte(), (value ushr 8).toByte()),
                )
                payload[base + 4] = enc[0]
                payload[base + 5] = enc[1]
                payload[base + 10] = v3FlagsA.toByte()
                payload[base + 14] = trendFlags.toByte()
            }
            payload[3 + count * 16] = (trailer and 0xFF).toByte()
            payload[3 + count * 16 + 1] = (trailer ushr 8).toByte()
            return SibionicsGs3Protocol.frame(cmd, payload)
        }
    }
}
