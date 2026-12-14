package tk.glucodata.drivers.futan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class FutanProtocolTests {

    @Test
    fun crc16MatchesCcittFalseVector() {
        assertEquals(0x29B1, FutanProtocol.crc16("123456789".toByteArray()))
    }

    @Test
    fun genericCommandHasTotalLengthAndLittleEndianCrc() {
        val frame = FutanProtocol.genericCommand(0x0C)
        assertEquals(7, frame.size)
        assertEquals(0x02.toByte(), frame[0])
        assertEquals(7.toByte(), frame[1])
        assertEquals(0x4A.toByte(), frame[2])
        assertEquals(0x0C.toByte(), frame[3])
        assertEquals(0x03.toByte(), frame[4])
        val crc = FutanProtocol.crc16(frame.copyOf(5))
        assertEquals((crc and 0xFF).toByte(), frame[5])
        assertEquals(((crc ushr 8) and 0xFF).toByte(), frame[6])
    }

    @Test
    fun authCommandCarriesKeyAndSlice() {
        val key = ByteArray(8) { (it + 1).toByte() }
        val frame = FutanProtocol.authCommand(key)
        assertEquals(19, frame.size)
        assertEquals(0x13.toByte(), frame[1])
        assertEquals(0x2A.toByte(), frame[2])
        assertEquals(0x01.toByte(), frame[11])
        assertEquals(0x03.toByte(), frame[16])
        for (i in key.indices) assertEquals(key[i], frame[3 + i])
        assertEquals(0xAA.toByte(), frame[12])
        assertEquals(0xBB.toByte(), frame[13])
        assertEquals(0xCC.toByte(), frame[14])
        assertEquals(0xDD.toByte(), frame[15])
    }

    @Test
    fun historyRequestIsLittleEndian() {
        val frame = FutanProtocol.historyRequest(0x1234, 0x0002)
        assertEquals(10, frame.size)
        assertEquals(0x0A.toByte(), frame[1])
        assertEquals(0x3D.toByte(), frame[2])
        assertEquals(0x34.toByte(), frame[3])
        assertEquals(0x12.toByte(), frame[4])
        assertEquals(0x02.toByte(), frame[5])
        assertEquals(0x00.toByte(), frame[6])
        assertEquals(0x03.toByte(), frame[7])
    }

    private fun put16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun put32(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 4) b[off + i] = ((v ushr (8 * i)) and 0xFF).toByte()
    }

    private fun realtimeFrame(record: ByteArray): ByteArray {
        val out = ByteArray(61)
        out[0] = 0x02
        out[1] = 61
        out[2] = 0x3C
        record.copyInto(out, 3)
        put16(out, 59, FutanProtocol.crc16(out.copyOf(59)))
        return out
    }

    private fun historyFrame(records: List<ByteArray>, last: Boolean): ByteArray {
        val stride = records.first().size
        val out = ByteArray(6 + records.size * stride + 2)
        out[0] = 0x02
        out[1] = out.size.toByte()
        out[2] = 0x3D
        out[3] = records.size.toByte()
        out[5] = if (last) 1 else 0
        records.forEachIndexed { i, r -> r.copyInto(out, 6 + i * stride) }
        put16(out, out.size - 2, FutanProtocol.crc16(out.copyOf(out.size - 2)))
        return out
    }

    private fun record52(order: Int = 42): ByteArray {
        val b = ByteArray(52)
        put16(b, 0, order)
        put16(b, 2, 1)
        put16(b, 4, 88)
        put16(b, 6, 2550)
        put16(b, 8, 314)
        put32(b, 48, 1_700_000_000L)
        return b
    }

    private fun record56(): ByteArray {
        val b = ByteArray(56)
        put16(b, 0, 7)
        put16(b, 6, 2500)
        put16(b, 48, 2024)
        b[50] = 11
        b[51] = 24
        b[52] = 10
        b[53] = 30
        b[54] = 0
        b[55] = 3
        return b
    }

    @Test
    fun parsesRealtimeAndRejectsBadCrc() {
        val packet = FutanProtocol.parseNotification(realtimeFrame(ByteArray(56)))
        assertTrue(packet is FutanProtocol.Packet.Realtime)
        assertEquals(56, (packet as FutanProtocol.Packet.Realtime).ciphertext.size)
        val bad = realtimeFrame(ByteArray(56))
        bad[59] = (bad[59].toInt() xor 0xFF).toByte()
        assertNull(FutanProtocol.parseNotification(bad))
    }

    @Test
    fun parsesHistoryFrames() {
        val packet = FutanProtocol.parseNotification(
            historyFrame(listOf(record52(1), record52(2)), last = true),
        )
        assertTrue(packet is FutanProtocol.Packet.History)
        val history = packet as FutanProtocol.Packet.History
        assertEquals(2, history.records.size)
        assertTrue(history.last)
    }

    @Test
    fun anEmptyHistoryCompletionParses() {
        val out = ByteArray(6 + 1 + 2)
        out[0] = 0x02
        out[1] = out.size.toByte()
        out[2] = 0x3D
        out[3] = 0
        out[5] = 1
        out[6] = 0x03
        put16(out, out.size - 2, FutanProtocol.crc16(out.copyOf(out.size - 2)))
        val packet = FutanProtocol.parseNotification(out) as FutanProtocol.Packet.History
        assertTrue(packet.records.isEmpty())
        assertTrue(packet.last)
    }

    @Test
    fun parsesBothRecordSizes() {
        val short = FutanProtocol.parseRecord(record52(), eightByteTimestamp = false)!!
        assertEquals(42, short.order)
        assertEquals(1, short.state)
        assertEquals(88, short.battery)
        assertEquals(25.5f, short.temperatureC, 0.001f)
        assertEquals(3.14f, short.adc[0], 0.001f)
        assertEquals(1_700_000_000_000L, short.timestampMs)

        val long = FutanProtocol.parseRecord(record56(), eightByteTimestamp = true)!!
        assertEquals(1732433400000L, long.timestampMs)
        assertEquals(20, long.adc.size)
    }

    @Test
    fun dirtyOrderIsRejected() {
        assertNull(FutanProtocol.parseRecord(record52(4044), eightByteTimestamp = false))
    }

    @Test
    fun malformedAndBadCrcNotificationsAreDropped() {
        assertNull(FutanProtocol.parseNotification(byteArrayOf(0x02, 0x03)))
        assertNull(FutanProtocol.parseNotification(byteArrayOf(0x02, 0x08, 0x3C, 0, 0, 0, 0, 0)))
        val bad = historyFrame(listOf(record52(1)), last = false)
        bad[bad.lastIndex] = (bad.last().toInt() xor 0xFF).toByte()
        assertNull(FutanProtocol.parseNotification(bad))
    }

    @Test
    fun authNotifyParsesOkAndFailure() {
        assertEquals(
            FutanProtocol.Packet.AuthOk,
            FutanProtocol.parseNotification(byteArrayOf(0x02, 0x08, 0x2A, 0, 0, 0x03, 0, 0), fromAuth = true),
        )
        assertEquals(
            FutanProtocol.Packet.AuthFailed(1),
            FutanProtocol.parseNotification(byteArrayOf(0x02, 0x08, 0x2A, 1, 0, 0x03, 0, 0), fromAuth = true),
        )
    }

    @Test
    fun shortSettingsFramesAreDropped() {
        assertNull(FutanProtocol.parseNotification(byteArrayOf(0x02, 0x05, 0x2A, 0x01, 0x03)))
        assertNull(FutanProtocol.parseNotification(byteArrayOf(0x02, 0x06, 0x2A, 0x01, 0x03, 0x00)))
        assertNull(FutanProtocol.parseNotification(byteArrayOf(0x03, 0x07, 0x2A, 0x01, 0x00, 0x03, 0x00)))
    }

    @Test
    fun ivIsSixteenBytes() {
        assertEquals(16, FutanProtocol.IV.size)
    }

    @Test
    fun realtimeTimestampIsUnixSecondsRegardlessOfRecordSize() {
        val record = record56()
        put32(record, 48, 1_700_000_000L)
        val parsed = FutanProtocol.parseRecord(record, eightByteTimestamp = false)!!
        assertEquals(1_700_000_000_000L, parsed.timestampMs)
    }

    @Test
    fun keyDerivationMatchesPinnedVector() {
        val key = FutanProtocol.deriveAesKey(ByteArray(8) { (it + 1).toByte() })
        assertEquals("7266756a734d575f7266756a734d575f", key.joinToString("") { "%02x".format(it) })
    }

    @Test
    fun oddSumUsesAlternateByteOrder() {
        val key = FutanProtocol.deriveAesKey(byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0))
        assertEquals("6e617261714d51576e617261714d5157", key.joinToString("") { "%02x".format(it) })
    }

    @Test
    fun decryptRoundTrip() {
        val key = FutanProtocol.deriveAesKey(ByteArray(8) { (it + 1).toByte() })
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(FutanProtocol.IV))
        val plaintext = ByteArray(56) { (it * 7).toByte() }
        val encrypted = cipher.doFinal(plaintext)
        val decrypted = FutanProtocol.decryptRecord(key, encrypted)!!
        assertEquals(plaintext.toList(), decrypted.toList())
    }
    @Test
    fun aTerminatedRealtimeFrameFromTheSensorParses() {
        val out = ByteArray(58)
        out[0] = 0x02
        out[1] = 58
        out[2] = 0x3C
        record52(7).copyInto(out, 3)
        out[55] = 0x03
        put16(out, 56, FutanProtocol.crc16(out.copyOf(56)))
        val packet = FutanProtocol.parseNotification(out) as FutanProtocol.Packet.Realtime
        assertEquals(52, packet.ciphertext.size)
    }

    @Test
    fun aTerminatedHistoryFrameFromTheSensorParses() {
        val records = listOf(record52(1), record52(2), record52(3))
        val out = ByteArray(6 + records.size * 52 + 1 + 2)
        out[0] = 0x02
        out[1] = out.size.toByte()
        out[2] = 0x3D
        out[3] = records.size.toByte()
        records.forEachIndexed { i, r -> r.copyInto(out, 6 + i * 52) }
        out[out.size - 3] = 0x03
        put16(out, out.size - 2, FutanProtocol.crc16(out.copyOf(out.size - 2)))
        val packet = FutanProtocol.parseNotification(out) as FutanProtocol.Packet.History
        assertEquals(3, packet.records.size)
    }

}
