package tk.glucodata.drivers.sibionics.gs3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SibionicsGs3V3RecordTests {

    private fun le16(value: Int): ByteArray =
        byteArrayOf((value and 0xFF).toByte(), ((value shr 8) and 0xFF).toByte())

    private fun putU16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private fun recordBytes(
        display: Int = 100,
        algorithm: Int = 0x1234 xor SibionicsGs3V3Constants.GLUCOSE_MASK,
        byte10: Int = 0,
        byte11: Int = 0,
        current: Int = 0x0506,
    ): ByteArray {
        val bytes = ByteArray(16)
        putU16(bytes, 0, 0x0102)
        putU16(bytes, 2, 0x0304)
        putU16(bytes, 4, current)
        putU16(bytes, 6, display)
        putU16(bytes, 8, algorithm)
        bytes[10] = byte10.toByte()
        bytes[11] = byte11.toByte()
        bytes[12] = 0x02
        bytes[13] = 0x03
        bytes[14] = 0x04
        bytes[15] = 0x05
        return bytes
    }

    private fun page(vararg records: ByteArray): ByteArray {
        val body = records.fold(ByteArray(0)) { acc, record -> acc + record }
        return byteArrayOf(records.size.toByte()) + le16(100) + body + le16(0x0102)
    }

    @Test
    fun recordFieldOffsets() {
        val bytes = recordBytes(display = 123, byte10 = 0b0000_1010, byte11 = 0b0000_0110)
        val record = SibionicsGs3V3Record.decode(bytes, 7)
        assertNotNull(record)
        assertEquals(7, record!!.index)
        assertEquals(0x0102, record.temperatureRaw)
        assertEquals(0x0304, record.dumpRaw)
        assertEquals(0x0506, record.currentRaw)
        assertEquals(123, record.displayGlucoseRaw)
        assertEquals(2, record.trend)
        assertTrue(record.presentCState)
        assertEquals(0, record.algorithmCState)
        assertEquals(2, record.tstate)
        assertEquals(1, record.dstate)
        assertEquals(0x0302, record.ceRaw)
        assertEquals(0x0504, record.reRaw)
        assertEquals(12.3, record.mmol!!, 1e-9)
        assertEquals(12.3 * SibionicsGs3V3Constants.MGDL_PER_MMOLL, record.mgdl!!, 1e-9)
    }

    @Test
    fun noResultSentinelIsNotGlucose() {
        val record = SibionicsGs3V3Record.decode(recordBytes(display = 0xFF01), 60)!!
        assertEquals(0xFF01, record.displayGlucoseRaw)
        assertFalse(record.hasGlucose)
        assertNull(record.mmol)
        assertNull(record.mgdl)
    }

    @Test
    fun algorithmGlucoseIsUnmaskedForDiagnostics() {
        val masked = 0x1234 xor SibionicsGs3V3Constants.GLUCOSE_MASK
        val record = SibionicsGs3V3Record.decode(recordBytes(algorithm = masked), 60)!!
        assertEquals(0x1234, record.algorithmGlucoseRaw)
    }

    @Test
    fun pageParsesGlobalIndices() {
        val plain = SibionicsGs3V3Frame.build(
            0x39,
            page(recordBytes(display = 123), recordBytes(display = 456)),
        )
        val parsed = SibionicsGs3V3Page.parse(plain)
        assertNotNull(parsed)
        assertEquals(0x39, parsed!!.cmd)
        assertEquals(100, parsed.startIndex)
        assertEquals(listOf(100, 101), parsed.records.map { it.index })
        assertEquals(0x0102, parsed.tail)
        assertEquals(123, parsed.records[0].displayGlucoseRaw)
        assertEquals(456, parsed.records[1].displayGlucoseRaw)
    }

    @Test
    fun zeroCountPageIsTerminator() {
        val ackLikePayload = byteArrayOf(0, 0x05)
        val terminator = SibionicsGs3V3Page.parse(
            SibionicsGs3V3Frame.build(0x39, ackLikePayload),
        )
        assertNotNull(terminator)
        assertTrue(terminator!!.records.isEmpty())

        val withTrailer = SibionicsGs3V3Page.parse(
            SibionicsGs3V3Frame.build(0x39, byteArrayOf(0) + le16(100) + le16(0x0102)),
        )
        assertNotNull(withTrailer)
        assertTrue(withTrailer!!.records.isEmpty())
    }

    @Test
    fun onlyEveryFifthValuedRecordIsForwarded() {
        val nowMs = 1_000_000_000_000L
        val activatedAtMs = nowMs - 120 * 60_000L
        val valued = SibionicsGs3V3Record.decode(recordBytes(display = 100), 60)!!
        val offGrid = SibionicsGs3V3Record.decode(recordBytes(display = 100), 61)!!
        val sentinel = SibionicsGs3V3Record.decode(recordBytes(display = 0xFF01), 60)!!
        val presentCState = SibionicsGs3V3Record.decode(
            recordBytes(display = 100, byte10 = 0b0000_1000), 60,
        )!!
        val activatedTenMinutesAgo = nowMs - 10 * 60_000L

        assertTrue(SibionicsGs3V3Forwarding.shouldForward(valued, activatedAtMs, nowMs))
        assertFalse(SibionicsGs3V3Forwarding.shouldForward(offGrid, activatedAtMs, nowMs))
        assertFalse(SibionicsGs3V3Forwarding.shouldForward(sentinel, activatedAtMs, nowMs))
        assertFalse(SibionicsGs3V3Forwarding.shouldForward(presentCState, activatedAtMs, nowMs))
        assertFalse(SibionicsGs3V3Forwarding.shouldForward(valued, activatedTenMinutesAgo, nowMs))
    }

    @Test
    fun subFloorDisplayGlucoseIsNotForwarded() {
        val nowMs = 1_000_000_000_000L
        val activatedAtMs = nowMs - 120 * 60_000L
        val subFloor = SibionicsGs3V3Record.decode(recordBytes(display = 5), 60)!!
        val atFloor = SibionicsGs3V3Record.decode(recordBytes(display = 10), 60)!!

        assertEquals(5, subFloor.displayGlucoseRaw)
        assertTrue(subFloor.hasGlucose)
        assertEquals(0.5, subFloor.mmol!!, 1e-9)
        assertFalse(SibionicsGs3V3Forwarding.shouldForward(subFloor, activatedAtMs, nowMs))
        assertTrue(SibionicsGs3V3Forwarding.shouldForward(atFloor, activatedAtMs, nowMs))
    }

    @Test
    fun lateConnectionGatesByRecordTime() {
        val activatedAtMs = 1_000_000_000_000L
        val nowMs = activatedAtMs + 120 * 60_000L
        fun at(index: Int) = SibionicsGs3V3Record.decode(recordBytes(display = 100), index)!!

        assertFalse(SibionicsGs3V3Forwarding.shouldForward(at(5), activatedAtMs, nowMs))
        assertFalse(SibionicsGs3V3Forwarding.shouldForward(at(55), activatedAtMs, nowMs))
        assertFalse(SibionicsGs3V3Forwarding.shouldForward(at(59), activatedAtMs, nowMs))
        assertTrue(SibionicsGs3V3Forwarding.shouldForward(at(60), activatedAtMs, nowMs))
    }

    @Test
    fun futureRecordIsNotForwarded() {
        val activatedAtMs = 1_000_000_000_000L
        val future = SibionicsGs3V3Record.decode(recordBytes(display = 100), 65)!!
        assertFalse(
            SibionicsGs3V3Forwarding.shouldForward(future, activatedAtMs, activatedAtMs + 64 * 60_000L),
        )
    }

    @Test
    fun wearBoundariesUseRecordTime() {
        val lastOnGridBeforeWear = SibionicsGs3V3Record.decode(
            recordBytes(display = 100), 14 * 24 * 60 - 5,
        )!!
        assertTrue(
            SibionicsGs3V3Forwarding.shouldForward(
                lastOnGridBeforeWear, 0L, SibionicsGs3V3Constants.WEAR_MS - 60_000L,
            ),
        )

        val offGridBeforeWear = SibionicsGs3V3Record.decode(
            recordBytes(display = 100), 14 * 24 * 60 - 1,
        )!!
        assertFalse(
            SibionicsGs3V3Forwarding.shouldForward(
                offGridBeforeWear, 0L, SibionicsGs3V3Constants.WEAR_MS - 60_000L,
            ),
        )

        val atWear = SibionicsGs3V3Record.decode(recordBytes(display = 100), 14 * 24 * 60)!!
        assertFalse(
            SibionicsGs3V3Forwarding.shouldForward(atWear, 0L, SibionicsGs3V3Constants.WEAR_MS),
        )
        assertFalse(
            SibionicsGs3V3Forwarding.shouldForward(atWear, 0L, SibionicsGs3V3Constants.WEAR_MS + 60_000L),
        )
    }

    @Test
    fun fullHistoryBeforeWearIsForwardedAfterWear() {
        val nowMs = SibionicsGs3V3Constants.WEAR_MS + 60_000L
        val lastOnGridBeforeWear = SibionicsGs3V3Record.decode(
            recordBytes(display = 100), 14 * 24 * 60 - 5,
        )!!
        assertTrue(SibionicsGs3V3Forwarding.shouldForward(lastOnGridBeforeWear, 0L, nowMs))

        val atWear = SibionicsGs3V3Record.decode(recordBytes(display = 100), 14 * 24 * 60)!!
        assertFalse(SibionicsGs3V3Forwarding.shouldForward(atWear, 0L, nowMs))
    }

    @Test
    fun pastWearIsNotForwarded() {
        val pastWear = SibionicsGs3V3Record.decode(
            recordBytes(display = 100), 14 * 24 * 60 + 1,
        )!!
        assertFalse(
            SibionicsGs3V3Forwarding.shouldForward(pastWear, 0L, SibionicsGs3V3Constants.WEAR_MS + 60_000L),
        )
    }
}
