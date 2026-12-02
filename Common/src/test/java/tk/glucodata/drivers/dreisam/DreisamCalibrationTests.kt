package tk.glucodata.drivers.dreisam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DreisamCalibrationTests {
    @Test
    fun decodesCoefficientsFromNineCharacterCode() {
        val coefficients = DreisamCalibration.fromCode("1AB001001")
        assertEquals(33.1f, coefficients?.k)
        assertEquals(1.0f, coefficients?.b)
        assertEquals(1.0f, coefficients?.v)
    }

    @Test
    fun filtersSeparatorsAndLowercase() {
        val coefficients = DreisamCalibration.fromCode("1ab-00/10 01")
        assertEquals(33.1f, coefficients?.k)
        assertEquals(1.0f, coefficients?.b)
        assertEquals(1.0f, coefficients?.v)
    }

    @Test
    fun matchesVendorOracleVectors() {
        val vectors = listOf(
            "100001001" to floatArrayOf(0f, 1f, 1f),
            "1AB001001" to floatArrayOf(33.1f, 1f, 1f),
            "200002002" to floatArrayOf(0f, 2f, 2f),
            "G01002003" to floatArrayOf(-1f, 2f, 3f),
            "H01002003" to floatArrayOf(-0.1f, 2f, 3f),
            "GAB001001" to floatArrayOf(-331f, 1f, 1f),
            "000000000" to floatArrayOf(0f, 0f, 0f),
            "A0A0A0A0A" to floatArrayOf(0f, 320f, 0f),
            "123456789" to floatArrayOf(6.7f, 0.02f, 0f),
            "G99001001" to floatArrayOf(-297f, 1f, 1f),
        )
        vectors.forEach { (code, expected) ->
            val actual = DreisamCalibration.fromCode(code)
            assertEquals(code, expected[0], actual?.k ?: Float.NaN, 0.001f)
            assertEquals(code, expected[1], actual?.b ?: Float.NaN, 0.001f)
            assertEquals(code, expected[2], actual?.v ?: Float.NaN, 0.001f)
        }
    }

    @Test
    fun rejectsWrongLengthCode() {
        assertNull(DreisamCalibration.fromCode("12345"))
        assertNull(DreisamCalibration.fromCode("!!!!!"))
    }

    @Test
    fun glucoseUsesQuadraticAndClampsToVendorRange() {
        val coefficients = DreisamCoefficients(0f, 1f, 1f)
        assertEquals(2.23f, DreisamCalibration.glucose(123, coefficients))
        val high = DreisamCoefficients(33.1f, 1f, 1f)
        assertEquals(30f, DreisamCalibration.glucose(123, high))
        assertEquals(2f, DreisamCalibration.glucose(0, coefficients))
    }
}
