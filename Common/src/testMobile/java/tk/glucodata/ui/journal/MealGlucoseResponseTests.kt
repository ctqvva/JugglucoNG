package tk.glucodata.ui.journal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.ui.GlucosePoint
import tk.glucodata.ui.util.GlucoseFormatter
import tk.glucodata.ui.util.inDisplayUnit

class MealGlucoseResponseTests {
    private val meal = 1_700_000_000_000L
    private val minute = 60_000L
    private val hour = 60 * minute

    private fun point(offsetMinutes: Long, value: Float, sensorSerial: String? = null) =
        GlucosePoint(
            value = value,
            time = "",
            timestamp = meal + offsetMinutes * minute,
            sensorSerial = sensorSerial,
        )

    private fun completePoints() = listOf(
        point(-3, 5.6f),
        point(30, 6.9f),
        point(80, 8.4f),
        point(118, 7.1f),
        point(180, 6.2f),
    )

    @Test
    fun `complete response derives anchors difference and peak`() {
        val response = MealGlucoseResponses.compute(completePoints(), meal, meal + 4 * hour)

        assertEquals(MealGlucoseResponse.State.COMPLETE, response.state)
        assertEquals(5.6f, response.before!!.value, 0.001f)
        assertEquals(meal - 3 * minute, response.before!!.timestamp)
        assertEquals(7.1f, response.afterTwoHours!!.value, 0.001f)
        assertEquals(meal + 118 * minute, response.afterTwoHours!!.timestamp)
        assertEquals(1.5f, response.difference!!, 0.001f)
        assertEquals(8.4f, response.peak!!.value, 0.001f)
        assertEquals(meal + 80 * minute, response.peak!!.timestamp)
        assertEquals(4, response.chartPoints.size)
    }

    @Test
    fun `anchors accept the window edge and reject beyond it`() {
        val atEdge = listOf(point(-20, 5.0f), point(140, 7.0f))
        val edge = MealGlucoseResponses.compute(atEdge, meal, meal + 4 * hour)
        assertEquals(5.0f, edge.before!!.value, 0.001f)
        assertEquals(7.0f, edge.afterTwoHours!!.value, 0.001f)

        val beyond = listOf(point(-21, 5.0f), point(141, 7.0f))
        val response = MealGlucoseResponses.compute(beyond, meal, meal + 4 * hour)
        assertNull(response.before)
        assertNull(response.afterTwoHours)
        assertNull(response.difference)
        assertEquals(MealGlucoseResponse.State.MISSING_VALUE, response.state)
    }

    @Test
    fun `nearest reading wins inside the window`() {
        val points = listOf(point(-18, 9.9f), point(4, 5.6f), point(101, 8.8f), point(126, 7.1f))
        val response = MealGlucoseResponses.compute(points, meal, meal + 4 * hour)

        assertEquals(5.6f, response.before!!.value, 0.001f)
        assertEquals(7.1f, response.afterTwoHours!!.value, 0.001f)
    }

    @Test
    fun `before two hours there is not enough data`() {
        val response = MealGlucoseResponses.compute(completePoints(), meal, meal + 90 * minute)

        assertEquals(MealGlucoseResponse.State.NOT_ENOUGH_DATA, response.state)
        assertNull(response.afterTwoHours)
        assertNull(response.difference)
        assertTrue(response.chartPoints.all { it.timestamp <= meal + 90 * minute })
    }

    @Test
    fun `two hour result is withheld until two hours have passed`() {
        // A reading at +100 minutes already sits inside the ±20-minute
        // window, but the 2-hour value and change must not appear before
        // the mark — and the state is still waiting, not missing.
        val points = listOf(point(0, 5.6f), point(100, 7.1f))
        for (nowMinutes in listOf(100L, 119L)) {
            val response = MealGlucoseResponses.compute(points, meal, meal + nowMinutes * minute)
            assertEquals(MealGlucoseResponse.State.NOT_ENOUGH_DATA, response.state)
            assertNull(response.afterTwoHours)
            assertNull(response.difference)
        }

        val atMark = MealGlucoseResponses.compute(points, meal, meal + 120 * minute)
        assertEquals(MealGlucoseResponse.State.COLLECTING, atMark.state)
        assertEquals(7.1f, atMark.afterTwoHours!!.value, 0.001f)
        assertEquals(meal + 100 * minute, atMark.afterTwoHours!!.timestamp)
        assertEquals(1.5f, atMark.difference!!, 0.001f)
    }

    @Test
    fun `displayed points follow calibration recorded values and the raw lane`() {
        val points = listOf(
            GlucosePoint(
                value = 5.6f, rawValue = 6.4f, time = "", timestamp = meal,
                sensorSerial = "sensor-a",
            ),
            GlucosePoint(
                value = 7.1f, rawValue = 7.9f, time = "",
                timestamp = meal + 120 * minute, sensorSerial = "sensor-a",
                sealedDisplayValue = 6.8f,
            ),
        )
        // Auto lane with a live calibration on the first reading and a
        // recorded display value on the second, as SealedGlucoseValue
        // hands them over: the detail must use those, not point.value.
        val displayed = MealGlucoseResponses.displayedPoints(points, viewMode = 0, unit = "mmol/L") { point, isRawMode ->
            assertEquals(false, isRawMode)
            if (point.timestamp == meal) 5.9f else point.sealedDisplayValue
        }
        val response = MealGlucoseResponses.compute(displayed, meal, meal + 4 * hour)
        assertEquals(5.9f, response.before!!.value, 0.001f)
        assertEquals(6.8f, response.afterTwoHours!!.value, 0.001f)
        assertEquals(0.9f, response.difference!!, 0.001f)

        // Raw lane selected and no calibration: the raw values the chart
        // draws are the response values.
        val rawDisplayed = MealGlucoseResponses.displayedPoints(points, viewMode = 1, unit = "mmol/L") { _, isRawMode ->
            assertEquals(true, isRawMode)
            null
        }
        val rawResponse = MealGlucoseResponses.compute(rawDisplayed, meal, meal + 4 * hour)
        assertEquals(6.4f, rawResponse.before!!.value, 0.001f)
        assertEquals(7.9f, rawResponse.afterTwoHours!!.value, 0.001f)
    }

    @Test
    fun `between two and three hours the response is still collecting`() {
        val response = MealGlucoseResponses.compute(completePoints(), meal, meal + 150 * minute)

        assertEquals(MealGlucoseResponse.State.COLLECTING, response.state)
        assertEquals(1.5f, response.difference!!, 0.001f)
    }

    @Test
    fun `missing anchor is shown missing and never interpolated`() {
        val points = listOf(point(0, 5.6f), point(60, 8.0f), point(180, 6.0f))
        val response = MealGlucoseResponses.compute(points, meal, meal + 4 * hour)

        assertEquals(MealGlucoseResponse.State.MISSING_VALUE, response.state)
        assertNull(response.afterTwoHours)
        assertNull(response.difference)
        assertEquals(8.0f, response.peak!!.value, 0.001f)
    }

    @Test
    fun `gaps split the chart into separate runs`() {
        val points = listOf(point(0, 5.6f), point(5, 6.0f), point(70, 8.0f), point(75, 7.8f), point(170, 6.1f))
        val segments = MealGlucoseResponses.segments(points, gapThresholdMs = 17 * minute)

        assertEquals(listOf(2, 2, 1), segments.map { it.size })
    }

    @Test
    fun `invalid readings do not become anchors or peak`() {
        val points = listOf(point(0, 0f), point(60, Float.NaN), point(120, 7.0f))
        val response = MealGlucoseResponses.compute(points, meal, meal + 4 * hour)

        assertNull(response.before)
        assertEquals(7.0f, response.peak!!.value, 0.001f)
    }

    @Test
    fun `readings at or below the chart validity threshold are not used`() {
        // The main chart draws nothing at or below 0.1; such a sample must
        // not become an anchor, the peak, or a chart point here either.
        val points = listOf(point(0, 0.1f), point(60, 0.05f), point(120, 7.0f))
        val response = MealGlucoseResponses.compute(points, meal, meal + 4 * hour)

        assertNull(response.before)
        assertEquals(7.0f, response.peak!!.value, 0.001f)
        assertEquals(listOf(7.0f), response.chartPoints.map { it.value })
    }

    @Test
    fun `a sensor swap inside the window breaks the chart line`() {
        val points = listOf(
            point(0, 5.6f, sensorSerial = "sensor-a"),
            point(5, 6.0f, sensorSerial = "sensor-a"),
            point(10, 6.4f, sensorSerial = "sensor-b"),
            point(15, 6.8f, sensorSerial = "sensor-b"),
        )
        val segments = MealGlucoseResponses.segments(points, gapThresholdMs = 17 * minute)

        assertEquals(listOf(2, 2), segments.map { it.size })
        assertEquals("sensor-a", segments[0].last().sensorSerial)
        assertEquals("sensor-b", segments[1].first().sensorSerial)
    }

    @Test
    fun `mgdl and mmol give the same response in display units`() {
        val mgdl = listOf(
            GlucosePoint(value = 101f, time = "", timestamp = meal),
            GlucosePoint(value = 151f, time = "", timestamp = meal + 80 * minute),
            GlucosePoint(value = 128f, time = "", timestamp = meal + 120 * minute),
        )
        val inMgdl = MealGlucoseResponses.compute(mgdl, meal, meal + 4 * hour)
        val inMmol = MealGlucoseResponses.compute(mgdl.inDisplayUnit("mmol/L"), meal, meal + 4 * hour)

        assertEquals(27f, inMgdl.difference!!, 0.001f)
        assertEquals("5.6", GlucoseFormatter.format(inMmol.before!!.value, isMmol = true))
        assertEquals("7.1", GlucoseFormatter.format(inMmol.afterTwoHours!!.value, isMmol = true))
        assertEquals("8.4", GlucoseFormatter.format(inMmol.peak!!.value, isMmol = true))
        assertEquals(inMgdl.before!!.timestamp, inMmol.before!!.timestamp)
        assertEquals(inMgdl.peak!!.timestamp, inMmol.peak!!.timestamp)
    }
}
