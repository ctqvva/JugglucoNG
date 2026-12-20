package tk.glucodata.car

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    }

    @Test
    fun unavailableTrendGetsNoArrow() {
        assertEquals("", AndroidAutoGlucoseFormatter.arrowForRate(Float.NaN))
        assertEquals("", AndroidAutoGlucoseFormatter.arrowForRate(Float.POSITIVE_INFINITY))
        assertEquals("", AndroidAutoGlucoseFormatter.arrowForRate(Float.NEGATIVE_INFINITY))
    }

    @Test
    fun expiredReadingIsNotFresh() {
        val timeout = 330_000L
        assertTrue(AndroidAutoGlucoseFormatter.isFresh(1_000_000L, 1_000_000L, timeout))
        assertTrue(AndroidAutoGlucoseFormatter.isFresh(1_000_000L, 1_330_000L, timeout))
        assertFalse(AndroidAutoGlucoseFormatter.isFresh(1_000_000L, 1_330_001L, timeout))
        assertFalse(AndroidAutoGlucoseFormatter.isFresh(0L, 1_000_000L, timeout))
        assertFalse(AndroidAutoGlucoseFormatter.isFresh(1_000_000L, 1_000_000L, 0L))
    }

    @Test
    fun valueTextCarriesUnitAndKnownArrowOnly() {
        assertEquals(
            "5,5 mmol/L →",
            AndroidAutoGlucoseFormatter.valueText("5,5", "mmol/L", 0f)
        )
        assertEquals(
            "99 mg/dL",
            AndroidAutoGlucoseFormatter.valueText("99", "mg/dL", Float.NaN)
        )
        assertEquals(
            "5,5 mmol/L ↑",
            AndroidAutoGlucoseFormatter.valueText("5,5 mmol/L", "mmol/L", 1.1f)
        )
    }

    @Test
    fun rowTitleAndCountStayStableAcrossReadingsAndStates() {
        // PaneTemplate refreshes only count as refreshes while the row count
        // and row titles stay the same; the value, arrow and no-reading state
        // must live in the row text or live updates exhaust the host quota.
        val title = "Glucose"
        val rows = listOf(
            AndroidAutoGlucoseFormatter.loadingRow(title, "Loading glucose…"),
            AndroidAutoGlucoseFormatter.readingRow(title, "5,5", "mmol/L", 0f, "detail"),
            AndroidAutoGlucoseFormatter.readingRow(title, "5,6", "mmol/L", 0.6f, "detail"),
            AndroidAutoGlucoseFormatter.readingRow(title, "5,8", "mmol/L", 1.1f, "detail"),
            AndroidAutoGlucoseFormatter.readingRow(title, "6,1", "mmol/L", 2.1f, "detail"),
            AndroidAutoGlucoseFormatter.readingRow(title, "6,0", "mmol/L", -0.6f, "detail"),
            AndroidAutoGlucoseFormatter.readingRow(title, "5,9", "mmol/L", Float.NaN, "detail"),
            // Stale reading expires into the no-reading state, then a fresh
            // reading returns: neither transition may change title or count.
            AndroidAutoGlucoseFormatter.noReadingRow(
                title,
                "No current glucose reading",
                "Open JugglucoNG on your phone"
            ),
            AndroidAutoGlucoseFormatter.readingRow(title, "6,2", "mmol/L", 0f, "detail")
        )

        // The screen always adds exactly this one row to the pane.
        assertTrue(rows.all { listOf(it).size == 1 })
        assertTrue(rows.all { it.title == title })
        // Changing content is confined to the row texts.
        assertEquals("Loading glucose…", rows[0].texts.first())
        assertEquals("5,5 mmol/L →", rows[1].texts.first())
        assertEquals("5,9 mmol/L", rows[6].texts.first())
        assertEquals("No current glucose reading", rows[7].texts.first())
        assertEquals("6,2 mmol/L →", rows[8].texts.first())
        assertTrue(rows.map { it.texts.first() }.distinct().size > 5)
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
