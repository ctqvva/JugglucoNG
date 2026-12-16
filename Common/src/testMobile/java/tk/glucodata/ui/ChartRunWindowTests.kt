package tk.glucodata.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import tk.glucodata.chart.ChartPointModel
import tk.glucodata.chart.HistoryChartModelBuilder
import tk.glucodata.chart.MainSensorOwnership
import tk.glucodata.ui.util.toSharedGlucosePoint

/**
 * The draw path walks only the stretch of a run under the viewport. These pin
 * the two bounds to what the per-point `continue` used to select, duplicates
 * and edges included.
 */
class ChartRunWindowTests {
    private fun run(vararg timestamps: Long) = timestamps.map { ChartPointModel(it, 100f) }

    private fun expected(points: List<ChartPointModel>, start: Long, end: Long): List<Long> =
        points.filter { it.timestamp in start..end }.map { it.timestamp }

    private fun windowed(points: List<ChartPointModel>, start: Long, end: Long): List<Long> {
        val from = points.firstIndexAtOrAfter(start)
        val to = points.firstIndexAfter(end)
        return (from until to).map { points[it].timestamp }
    }

    @Test
    fun boundsSelectExactlyWhatThePerPointFilterSelected() {
        val points = run(10, 20, 20, 30, 40, 40, 40, 50, 60)
        for (start in listOf(0L, 5L, 10L, 15L, 20L, 21L, 40L, 55L, 60L, 61L, 100L)) {
            for (end in listOf(0L, 9L, 10L, 20L, 25L, 40L, 41L, 60L, 70L)) {
                assertEquals("start=$start end=$end", expected(points, start, end), windowed(points, start, end))
            }
        }
    }

    @Test
    fun guidesRespectVisibleSourceLanesAndNeverPointAtAnUndrawnSource() {
        val point = GlucosePoint(1.6f, "", 20, rawValue = 2f)
        val recorded = point.copy(timestamp = 30, sealedDisplayValue = 4f)
        for (mode in 0..3) {
            val input = HistoryChartModelBuilder.SeriesInput(
                "A", true, mode, 0, listOf(point, recorded).map { it.toSharedGlucosePoint() },
            )
            fun series(calibrated: Boolean, hide: Boolean) = HistoryChartModelBuilder.build(
                listOf(input), MainSensorOwnership.NONE,
                calibration = { base, _, _, _ -> base + 1.5f },
                hasCalibration = calibrated, hideInitialWhenCalibrated = hide,
            ).primary!!

            val source = if (mode == 1 || mode == 3) point.rawValue else point.value
            val shown = series(calibrated = true, hide = false)
            assertEquals(source, shown.indicatorValue(point), 0f)
            assertEquals(source, shown.indicatorValue(recorded), 0f)

            // The current sensor may have no calibration while older points still do.
            for (line in listOf(series(true, true), series(false, true), series(false, false))) {
                assertEquals(source + 1.5f, line.indicatorValue(point), 0.001f)
                assertEquals(4f, line.indicatorValue(recorded), 0f)
            }
        }
    }

    @Test
    fun emptyRunHasAnEmptyWindow() {
        assertEquals(emptyList<Long>(), windowed(emptyList(), 0L, 100L))
    }
}
