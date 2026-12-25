package tk.glucodata.drivers.ziki

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZikiProtocolTests {

    @Test
    fun sensorCodeNormalizesTheVendorForms() {
        assertEquals("A1B2C3", ZikiConstants.normalizeSensorCode("a1b2c3"))
        assertEquals("A1B2C3", ZikiConstants.normalizeSensorCode(" BECGMCARE_A1B2C3 "))
        assertEquals("A1B2C3", ZikiConstants.normalizeSensorCode("BECGMCARE_a1b2c3"))
        assertNull(ZikiConstants.normalizeSensorCode("A1B2C"))
        assertNull(ZikiConstants.normalizeSensorCode("A1B2C3D"))
        assertNull(ZikiConstants.normalizeSensorCode("GGGGGG"))
        assertNull(ZikiConstants.normalizeSensorCode("https://example.test/A1B2C3"))
        assertTrue(ZikiConstants.isBroadcastName("BECGMCARE_A1B2C3"))
        assertFalse(ZikiConstants.isBroadcastName("BECGMCARE_"))
        assertTrue(ZikiConstants.codesMatch("a1b2c3", "BECGMCARE_A1B2C3"))
    }

    @Test
    fun realAdvertisedNameMayCarryTrailingReplacementBytes() {
        val realName = "BECGMCARE_1214FC\uFFFD\uFFFD"
        assertEquals("1214FC", ZikiConstants.normalizeBroadcastName(realName))
        assertNull(ZikiConstants.normalizeSensorCode(realName))
        assertTrue(ZikiConstants.codesMatch("1214FC", realName))
        assertTrue(ZikiConstants.isBroadcastName(realName))
    }

    @Test
    fun flashInquiryMatchesTheVendorSdk() {
        assertArrayEquals(
            byteArrayOf(0x8A.toByte(), 0xA8.toByte(), 0x09, 0x00, 0x00, 0x00),
            ZikiProtocol.inqFlashData(),
        )
    }

    @Test
    fun flashRequestUsesLittleEndianPositionAndCount() {
        assertArrayEquals(
            byteArrayOf(
                0x8A.toByte(), 0xA8.toByte(), 0x0A, 0x00,
                0x02, 0x01,
                0x64, 0x00,
            ),
            ZikiProtocol.getFlashData(0x0102, 100),
        )
    }

    @Test
    fun realtimeFrameCarriesAdcBatteryTemperatureAndIndex() {
        val frame = byteArrayOf(
            0x8A.toByte(), 0xA8.toByte(), 0x02, 0x00,
            0x03, 0xE8.toByte(),
            0x00, 0x00,
            0x0B, 0xB8.toByte(),
            0x0C, 0x80.toByte(),
            0x12, 0x34,
        )
        val parsed = ZikiProtocol.parseRealtime(frame)
        assertEquals(1000, parsed?.adc)
        assertEquals(3000, parsed?.batteryRaw)
        assertEquals(3200, parsed?.temperatureRaw)
        assertEquals(0x1234, parsed?.index)
        assertEquals(3200 / 100f, parsed?.temperatureCelsius)
        assertEquals((3000 / 4096f * 3600f).toInt(), parsed?.batteryMillivolts)
    }

    @Test
    fun shortOrMisframedRealtimeIsRejected() {
        assertNull(ZikiProtocol.parseRealtime(ByteArray(13)))
        assertNull(
            ZikiProtocol.parseRealtime(
                byteArrayOf(0, 0, 0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
            )
        )
    }

    @Test
    fun flashInquiryParsesLittleEndianFields() {
        val frame = byteArrayOf(
            0x8A.toByte(), 0xA8.toByte(), 0x09, 0x00,
            0x34, 0x12,
            0x2C, 0x01,
        )
        val parsed = ZikiProtocol.parseFlashInfo(frame)
        assertEquals(0x1234, parsed?.queryPosition)
        assertEquals(300, parsed?.totalPoints)
    }

    @Test
    fun flashChunkParsesLittleEndianHeaderAndBigEndianAdc() {
        val frame = byteArrayOf(
            0x8A.toByte(), 0xA8.toByte(), 0x0A, 0x00,
            0x02, 0x00,
            0x03, 0x00,
            0x01, 0x2C,
            0x03, 0xE8.toByte(),
            0x00, 0x00,
        )
        val parsed = ZikiProtocol.parseFlashChunk(frame)
        assertEquals(2, parsed?.position)
        assertArrayEquals(intArrayOf(300, 1000, 0), parsed?.samples)
    }

    @Test
    fun flashChunkRejectsAnIncompletePayload() {
        val frame = byteArrayOf(
            0x8A.toByte(), 0xA8.toByte(), 0x0A, 0x00,
            0x00, 0x00,
            0x00, 0x02,
            0x01,
        )
        assertNull(ZikiProtocol.parseFlashChunk(frame))
    }

    @Test
    fun calibrationFrameIsNegatedAndRangeChecked() {
        val frame = byteArrayOf(
            0x8A.toByte(), 0xA8.toByte(), 0x0C,
            0x00, 0x03,
            0x00, 0x0A,
            0x00, 0x00,
        )
        val parsed = ZikiProtocol.parseCalibration(frame)
        assertEquals(3f, parsed?.k)
        assertEquals(-10f, parsed?.b)
    }

    @Test
    fun implausibleCalibrationIsRejected() {
        val hugeK = byteArrayOf(
            0x8A.toByte(), 0xA8.toByte(), 0x0C,
            0x03, 0xE8.toByte(),
            0x00, 0x0A,
            0x00, 0x00,
        )
        assertNull(ZikiProtocol.parseCalibration(hugeK))
    }

    @Test
    fun expectedFrameLengthFollowsTheCommand() {
        assertEquals(
            14,
            ZikiProtocol.expectedFrameLength(
                byteArrayOf(0x8A.toByte(), 0xA8.toByte(), 0x02)
            ),
        )
        assertEquals(
            8 + 2 * 0x0102,
            ZikiProtocol.expectedFrameLength(
                byteArrayOf(0x8A.toByte(), 0xA8.toByte(), 0x0A, 0, 0, 0, 0x02, 0x01)
            ),
        )
    }

    @Test
    fun timestampWalksBackOneMinutePerIndex() {
        val newest = 1_800_000_000_000L
        assertEquals(newest, ZikiProtocol.timestampForIndex(9, 10, newest))
        assertEquals(newest - 9 * 60_000L, ZikiProtocol.timestampForIndex(0, 10, newest))
    }
}
