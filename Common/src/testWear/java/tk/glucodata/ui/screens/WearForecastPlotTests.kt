package tk.glucodata.ui.screens

import org.junit.Assert.*
import org.junit.Test
import tk.glucodata.data.prediction.GlucosePredictionPoint

class WearForecastPlotTests {
    private val points = listOf(
        GlucosePredictionPoint(100L, 4f, 1f),
        GlucosePredictionPoint(200L, 6f, .8f),
        GlucosePredictionPoint(300L, 8f, .6f),
    )

    @Test fun clipsAtBothViewportEdgesWithoutShorteningPartiallyVisibleSegment() {
        assertEquals(listOf(ForecastPlotPoint(150L, 5f), ForecastPlotPoint(200L, 6f),
            ForecastPlotPoint(250L, 7f)), visibleForecastPoints(points, 150L, 250L))
    }

    @Test fun neverExtendsAfterModelHorizonOrOutsideViewport() {
        assertEquals(listOf(ForecastPlotPoint(100L, 4f), ForecastPlotPoint(200L, 6f),
            ForecastPlotPoint(300L, 8f)), visibleForecastPoints(points, 50L, 400L))
        assertTrue(visibleForecastPoints(points, 301L, 500L).isEmpty())
        assertTrue(visibleForecastPoints(points, 0L, 50L).isEmpty())
        assertTrue(visibleForecastPoints(points.take(1), 0L, 500L).isEmpty())
    }
}
