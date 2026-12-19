package tk.glucodata.car

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class AndroidAutoGlucoseFormatterTests {
    @Test
    fun arrowUsesPhoneTrendBoundaries() {
        assertEquals("⇈", AndroidAutoGlucoseFormatter.arrowForRate(2.1f))
        assertEquals("↑", AndroidAutoGlucoseFormatter.arrowForRate(1.1f))
        assertEquals("↗", AndroidAutoGlucoseFormatter.arrowForRate(0.6f))
        assertEquals("→", AndroidAutoGlucoseFormatter.arrowForRate(0f))
        assertEquals("↘", AndroidAutoGlucoseFormatter.arrowForRate(-0.6f))
        assertEquals("↓", AndroidAutoGlucoseFormatter.arrowForRate(-1.1f))
        assertEquals("⇊", AndroidAutoGlucoseFormatter.arrowForRate(-2.1f))
        assertEquals("→", AndroidAutoGlucoseFormatter.arrowForRate(Float.NaN))
    }

    @Test
    fun ageNeverGoesNegative() {
        assertEquals(0L, AndroidAutoGlucoseFormatter.ageMinutes(120_000L, 60_000L))
        assertEquals(0L, AndroidAutoGlucoseFormatter.ageMinutes(60_000L, 119_999L))
        assertEquals(2L, AndroidAutoGlucoseFormatter.ageMinutes(60_000L, 180_000L))
    }

    @Test
    fun rateIsConvertedToDisplayUnit() {
        assertEquals(
            "+0.10 mmol/L/min",
            AndroidAutoGlucoseFormatter.formatRate(1.80182f, true, "mmol/L", Locale.US)
        )
        assertEquals(
            "-1.5 mg/dL/min",
            AndroidAutoGlucoseFormatter.formatRate(-1.5f, false, "mg/dL", Locale.US)
        )
        assertEquals(
            "— mmol/L/min",
            AndroidAutoGlucoseFormatter.formatRate(Float.NaN, true, "mmol/L", Locale.US)
        )
    }
}
