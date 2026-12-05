package tk.glucodata.drivers.ziki

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZikiFormulaTests {

    @Test
    fun electrodeCurrentMatchesTheVendorSdk() {
        assertEquals(331.5104f, ZikiFormula.adcToNanoAmpere(1000), 0.01f)
    }

    @Test
    fun defaultCoefficientsMatchTheVendorSdk() {
        assertEquals(8.896f, ZikiFormula.glucoseMmol(1000), 0.02f)
        assertEquals(8.896f * ZikiFormula.MGDL_PER_MMOL, ZikiFormula.glucoseMgdl(1000), 0.5f)
    }

    @Test
    fun explicitCoefficientsAreApplied() {
        // (nA / 100) * k - b, with the nA value above.
        val expected = (331.5104f / 100f) * 5f - 2f
        assertEquals(expected, ZikiFormula.glucoseMmol(1000, 5f, 2f), 0.02f)
    }

    @Test
    fun plausibilityGatesRejectNonReadings() {
        assertTrue(ZikiFormula.isPlausibleMmol(5.5f))
        assertTrue(ZikiFormula.isPlausibleMmol(39.9f))
        assertFalse(ZikiFormula.isPlausibleMmol(0f))
        assertFalse(ZikiFormula.isPlausibleMmol(-2f))
        assertFalse(ZikiFormula.isPlausibleMmol(Float.NaN))
        assertFalse(ZikiFormula.isPlausibleMmol(40.1f))
    }

    @Test
    fun calibrationPlausibilityUsesTheSameRangeAsTheParser() {
        assertTrue(ZikiFormula.isPlausibleCalibration(3.63487f, 3.15434f))
        assertTrue(ZikiFormula.isPlausibleCalibration(0.5f, -12f))
        assertFalse(ZikiFormula.isPlausibleCalibration(0f, 0f))
        assertFalse(ZikiFormula.isPlausibleCalibration(1000f, 0f))
        assertFalse(ZikiFormula.isPlausibleCalibration(3f, 1000f))
        assertFalse(ZikiFormula.isPlausibleCalibration(Float.NaN, 0f))
    }
}
