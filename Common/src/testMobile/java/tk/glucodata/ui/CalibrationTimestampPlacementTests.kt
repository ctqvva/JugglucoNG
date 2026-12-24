package tk.glucodata.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class CalibrationTimestampPlacementTests {
    @Test
    fun timestampBaselineFollowsAxisAtAnyPlotHeight() {
        val chipHeight = 72
        val textHeight = 42
        val textBaseline = 30f
        for (height in listOf(320, 720, 1_800)) {
            for (inset in listOf(28f, 64f, 256f)) {
                val offset = calibrationTimestampOffsetFromBottomPx(chipHeight, inset, textHeight, textBaseline)
                val actualBaseline = height - chipHeight + offset + (chipHeight - textHeight) / 2f + textBaseline
                assertEquals(height - inset, actualBaseline, 0.5f)
            }
        }
    }

    @Test
    fun textMetricsDoNotShiftAxisAlignment() {
        val smallText = calibrationTimestampOffsetFromBottomPx(72, 64f, 30, 21f)
        val largeText = calibrationTimestampOffsetFromBottomPx(72, 64f, 54, 41f)
        assertEquals(8, smallText - largeText)
    }
}
