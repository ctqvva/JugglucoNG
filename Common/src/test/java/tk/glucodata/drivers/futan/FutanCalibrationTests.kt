package tk.glucodata.drivers.futan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FutanCalibrationTests {

    @Test
    fun fourteenCharacterSnUsesLastEightDigitsAsVendorParams() {
        val first = FutanCalibration.fromSn("CB123412750817")!!
        assertEquals("12750817", first.params)
        assertEquals(1.275f, first.k)
        assertEquals(0.817f, first.b)

        val leadingZeros = FutanCalibration.fromSn("CB123400050010")!!
        assertEquals("00050010", leadingZeros.params)
        assertEquals(0.005f, leadingZeros.k)
        assertEquals(0.01f, leadingZeros.b)

        val extreme = FutanCalibration.fromSn("CB123499991234")!!
        assertEquals("99991234", extreme.params)
        assertEquals(9.999f, extreme.k)
        assertEquals(1.234f, extreme.b)
    }

    @Test
    fun paddedSnUsesTheSameCanonicalDerivation() {
        assertEquals(FutanCalibration.fromSn("CB123412750817"), FutanCalibration.fromSn(" CB123412750817 "))
    }

    @Test
    fun shortNegativeLongCodeIsRejectedLikeVendor() {
        assertNull(FutanCalibration.fromLongSensorCode("CB12000001000000ABCD"))
    }

    @Test
    fun nonNumericSnTailIsRejected() {
        assertNull(FutanCalibration.fromSn("CB1234567890AB"))
        assertNull(FutanCalibration.fromSn("CB1234ABCDEFGH"))
        assertNull(FutanCalibration.fromSn(""))
    }

    @Test
    fun longScanCodeUsesBase32SliceWithoutSubtraction() {
        val calibration = FutanCalibration.fromLongScanCode("CB1234A1B2C3D4E5F6G7")!!
        assertEquals("406229445", calibration.params)
        assertEquals(4.062f, calibration.k)
        assertEquals(29.445f, calibration.b)

        val padded = FutanCalibration.fromLongScanCode("CB12FFFFFF000001ABCD")!!
        assertEquals("00000001", padded.params)
        assertEquals(0f, padded.k)
        assertEquals(0.001f, padded.b)
    }

    @Test
    fun longSensorCodeUsesBase32MinusHexSliceWhenStoredSnIsLong() {
        val calibration = FutanCalibration.fromLongSensorCode("CB1234A1B2C3D4E5F6G7")!!
        assertEquals("402780179", calibration.params)
        assertEquals(4.027f, calibration.k)
        assertEquals(80.179f, calibration.b)

        val small = FutanCalibration.fromLongSensorCode("CB1200000000016IABCD")!!
        assertEquals("00001234", small.params)
        assertEquals(0f, small.k)
        assertEquals(1.234f, small.b)
    }

    @Test
    fun negativeLongSensorDifferenceKeepsSignInParams() {
        val calibration = FutanCalibration.fromLongSensorCode("CB12FFFFFF000001ABCD")!!
        assertEquals("-16777214", calibration.params)
        assertEquals(-0.167f, calibration.k)
        assertEquals(77.214f, calibration.b)
    }

    @Test
    fun malformedLongCodesAreRejected() {
        assertNull(FutanCalibration.fromLongScanCode("CB123412750817"))
        assertNull(FutanCalibration.fromLongScanCode("CB1234ZZZZZZZZZZZZZZ"))
        assertNull(FutanCalibration.fromLongSensorCode("CB12FFFFFFZZZZZZABCD"))
    }
    @Test
    fun aPortableSerialNumberUsesItsLastEightCharacters() {
        // The sensor's portable serial is longer than the typed code (20 chars seen on
        // hardware); the vendor always takes the last eight.
        val calibration = FutanCalibration.fromSn("00000000000012340056")!!
        assertEquals(1.234f, calibration.k, 0.0001f)
        assertEquals(0.056f, calibration.b, 0.0001f)
    }

}
