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
        val shown = visibleForecastPoints(points, 150L, 250L)
        assertEquals(listOf(150L, 200L, 250L), shown.map { it.timestamp })
        assertEquals(listOf(5f, 6f, 7f), shown.map { it.value })
        listOf(.9f, .8f, .7f).zip(shown).forEach { (expected, actual) ->
            assertEquals(expected, actual.confidence, .0001f)
        }
    }

    @Test fun neverExtendsAfterModelHorizonOrOutsideViewport() {
        assertEquals(listOf(ForecastPlotPoint(100L, 4f, 1f), ForecastPlotPoint(200L, 6f, .8f),
            ForecastPlotPoint(300L, 8f, .6f)), visibleForecastPoints(points, 50L, 400L))
        assertTrue(visibleForecastPoints(points, 301L, 500L).isEmpty())
        assertTrue(visibleForecastPoints(points, 0L, 50L).isEmpty())
        assertTrue(visibleForecastPoints(points.take(1), 0L, 500L).isEmpty())
    }
    @Test fun noEnvelopeForMirroredWireWithoutConfidenceAndNoBridgeAcrossInvalidModelPoints() {
        val mirrored = points.map { it.copy(confidence = Float.NaN) }
        assertTrue(forecastEnvelope(visibleForecastPoints(mirrored, 100L, 300L), true).isEmpty())
        val local = forecastEnvelope(visibleForecastPoints(points, 100L, 300L), true)
        assertEquals(3, local.size)
        assertTrue(local.last().upper - local.last().lower > local.first().upper - local.first().lower)
        assertTrue(visibleForecastPoints(points.mapIndexed { i, p -> if (i == 1) p.copy(value = Float.NaN) else p },
            100L, 300L).isEmpty())
    }
}
