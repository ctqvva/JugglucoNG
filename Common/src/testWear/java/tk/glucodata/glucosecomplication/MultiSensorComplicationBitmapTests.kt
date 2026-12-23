package tk.glucodata.glucosecomplication

import android.graphics.Bitmap
import android.graphics.Rect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.SensorVisuals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MultiSensorComplicationBitmapTests {
    private val base = 0xffe3e2de.toInt()
    private val firstColor = 0xff60c2ff.toInt()
    private val secondColor = 0xffff7043.toInt()

    private fun row(sensor: String, text: String, value: Float, color: Int) = MultiSensorValue(
        sensor, GlucoseComplicationData.Reading(value, text, true, 1_000L, 0.6f, 0, sensor), color,
    )

    @Test fun circularSlotStacksReadableSensorRowsAndRetainsTheirOrder() {
        val values = listOf(row("one", "5,6", 5.6f, firstColor), row("two", "7,8", 7.8f, secondColor))
        val image = multiSensorBitmap(values, true)
        val primary = image.ink(SensorVisuals.blendArgb(base, firstColor, SensorVisuals.PRIMARY_TEXT_BLEND))
        val peer = image.ink(SensorVisuals.blendArgb(base, secondColor, SensorVisuals.PEER_TEXT_BLEND))
        assertTrue("primary drawn above peer", primary.bottom < peer.top)
        assertTrue("both rows readable", primary.height() > image.height * .15 && peer.height() > image.height * .15)
        assertTrue("the top row must remain within the round slot", primary.top > image.height * .12)
        assertTrue("the bottom row must remain within the round slot", peer.bottom < image.height * .88)
        image.recycle()
    }

    @Test fun bundledHeaderUsesEachLaneWithoutTimestampAndReplacesExpiredReading() {
        val first = row("one", "5,6", 5.6f, firstColor).copy(expiresAt = 2_000L)
        val second = row("two", "7,8", 7.8f, secondColor).copy(expiresAt = 3_000L)
        val values = listOf(first, second)
        val font = android.graphics.Typeface.DEFAULT
        val image = bundledFaceHeaderBitmap(values, font, "No value")
        assertEquals(390, image.width)
        assertEquals(78, image.height)
        val primaryColor = SensorVisuals.blendArgb(base, firstColor, SensorVisuals.PRIMARY_TEXT_BLEND)
        val peerColor = SensorVisuals.blendArgb(base, secondColor, SensorVisuals.PEER_TEXT_BLEND)
        val primary = image.ink(primaryColor)
        val peer = image.ink(peerColor)
        assertTrue(primary.right < image.width * .56f)
        assertTrue(peer.left > image.width * .56f)
        assertTrue("primary reading should be visibly larger", primary.height() > peer.height() * 1.15f)
        // The entire readout is on one line; there is no separate timestamp.
        assertTrue(primary.top > 0 && primary.bottom < image.height)
        val expired = bundledFaceHeaderBitmap(multiSensorAt(values, 2_000L), font, "No value")
        assertEquals(peer, expired.ink(peerColor))
        assertTrue(expired.ink(primaryColor).height() < primary.height())
        image.recycle()
        expired.recycle()
    }

    @Test fun singleBundledHeaderCentersValueAndArrowTogether() {
        for (value in listOf("8,1", "248")) {
            val image = bundledFaceHeaderBitmap(listOf(row("one", value, 8.1f, firstColor)), android.graphics.Typeface.DEFAULT, "No value")
            val ink = image.ink(0xffffffff.toInt())
            assertTrue("combined reading and arrow should be centered", kotlin.math.abs(ink.centerX() - image.width / 2) < 15)
            assertTrue("arrow shouldn't sit at the edge", ink.right < 320)
            image.recycle()
        }
    }

    @Test fun singleMissingReadingUsesExistingNoValueLabelAndNoArrow() {
        val missing = row("one", "248", 248f, firstColor).copy(reading = null)
        val font = android.graphics.Typeface.DEFAULT
        val image = bundledFaceHeaderBitmap(listOf(missing), font, "No value")
        val empty = bundledFaceHeaderBitmap(emptyList(), font, "No value")
        assertTrue(image.sameAs(empty))
        assertTrue(image.ink(0xffb0bec5.toInt()).width() > 45)
        assertFalse((0 until image.height).any { y -> (0 until image.width).any { x -> image.getPixel(x,y) == 0xffffffff.toInt() } })
        image.recycle()
        empty.recycle()
    }

    @Test fun bundledHeaderCapsVisibleLanesAndDrawsOverflowCount() {
        val values = (1..5).map { row("$it", "123", 123f, if (it == 1) firstColor else secondColor) }
        val withOverflow = bundledFaceHeaderBitmap(values, android.graphics.Typeface.DEFAULT, "No value")
        val withoutOverflow = bundledFaceHeaderBitmap(values.take(3), android.graphics.Typeface.DEFAULT, "No value")
        val marker = (22 until 58).any { y -> (364 until 389).any { x ->
            android.graphics.Color.alpha(withOverflow.getPixel(x, y)) > 40 &&
                android.graphics.Color.alpha(withoutOverflow.getPixel(x, y)) == 0
        } }
        assertTrue("overflow indicator ink must be visible", marker)
        withOverflow.recycle()
        withoutOverflow.recycle()
    }

    @Test fun bundledChartUsesActualWideBitmapAndDashedFuture() {
        val now = 10_000_000L
        val points = listOf(tk.glucodata.GlucosePoint(now - 3_600_000L, 7f, 7f),
            tk.glucodata.GlucosePoint(now, 6f, 6f))
        val forecast = listOf(tk.glucodata.data.prediction.GlucosePredictionPoint(now, 6f, 1f),
            tk.glucodata.data.prediction.GlucosePredictionPoint(now + 600_000L, 7f, .8f),
            tk.glucodata.data.prediction.GlucosePredictionPoint(now + 1_200_000L, 8f, .6f))
        val image = ComplicationRenderer.bundledChartBitmap(
            listOf(ComplicationRenderer.SparkSeries(points, forecast = forecast)), now, true)!!
        assertEquals(BUNDLED_CHART_WIDTH, image.width)
        assertEquals(BUNDLED_CHART_HEIGHT, image.height)
        val actual = ComplicationRenderer.bundledChartBitmap(
            listOf(ComplicationRenderer.SparkSeries(points)), now, true)!!
        assertFalse("forecast extends real history with a distinct path", actual.sameAs(image))
        image.recycle()
        actual.recycle()
    }

    @Test fun bundledChartUsesThreeHoursAndFullWidthSubtleBandWithSafeTrace() {
        val now = 16_000_000L
        fun point(minutesAgo: Long, value: Float) = tk.glucodata.GlucosePoint(now - minutesAgo * 60_000L, value, value)
        // The middle of this wide span is within target; actual low/high
        // thresholds must not be changed by clipped/out-of-window samples.
        val points = listOf(point(170, 4f), point(60, 13f), point(0, 6f))
        val image = ComplicationRenderer.bundledChartBitmap(
            listOf(ComplicationRenderer.SparkSeries(points)), now, true,
        )!!
        val withoutOlder = ComplicationRenderer.bundledChartBitmap(
            listOf(ComplicationRenderer.SparkSeries(points.drop(1))), now, true,
        )!!
        val outsideWindow = ComplicationRenderer.bundledChartBitmap(
            listOf(ComplicationRenderer.SparkSeries(listOf(point(181, 30f)) + points)), now, true,
        )!!
        assertEquals(180L * 60_000L, BUNDLED_CHART_WINDOW_MS)
        assertEquals(90L * 60_000L, ComplicationRenderer.SPARK_WINDOW_MS)
        assertEquals(450, image.width)
        assertFalse("170-minute sample must remain on the 3h chart", image.sameAs(withoutOlder))
        assertTrue("out-of-window sample must not alter fitted range", image.sameAs(outsideWindow))

        val edgeAlphas = (0 until image.height).map { y -> android.graphics.Color.alpha(image.getPixel(0, y)) }
        assertTrue("the full-width band is visible but subtle", edgeAlphas.any { it in 12..20 })
        assertTrue("range band must not turn into a solid green slab", edgeAlphas.all { it <= 20 })
        assertEquals(edgeAlphas, (0 until image.height).map { y ->
            android.graphics.Color.alpha(image.getPixel(image.width - 1, y))
        })
        val opaqueBounds = Rect()
        for (y in 0 until image.height) for (x in 0 until image.width) {
            if (android.graphics.Color.alpha(image.getPixel(x, y)) > 80) {
                opaqueBounds.union(x, y, x + 1, y + 1)
            }
        }
        assertFalse("measured trace must be visible", opaqueBounds.isEmpty)
        assertTrue("the 170-minute history reaches closer to the bezel than the old fixed inset", opaqueBounds.left < 44)
        assertTrue("a recent endpoint reaches its actual bezel-safe edge", opaqueBounds.right > image.width - 44)
        assertTrue("the lower metadata overlaps the band, never the measured trace", opaqueBounds.bottom < 334 - 204)
        image.recycle()
        withoutOlder.recycle()
        outsideWindow.recycle()
    }

    @Test fun bundledChartAxisOnlyReservesSpaceForActualEndpoints() {
        val width = 450f
        fun endpoint(fraction: Float, y: Float) = ComplicationRenderer.BundledChartEndpoint(fraction, y)
        fun axis(vararg endpoints: ComplicationRenderer.BundledChartEndpoint) =
            ComplicationRenderer.bundledChartAxis(width, endpoints.toList())
        val atCenter = axis(endpoint(1f, 225f))
        assertEquals(0f, atCenter.left, 0f)
        assertEquals(5f, atCenter.right, .01f)

        val lower = endpoint(1f, 328f)
        val lowerAxis = axis(lower)
        assertEquals(0f, lowerAxis.left, 0f)
        assertTrue("lower dot needs more clearance only at the right", lowerAxis.right in 25f..34f)
        val forecast = axis(endpoint(.8f, 328f))
        assertEquals(ComplicationRenderer.BundledChartAxis(0f, 0f), forecast)

        val stalePeer = endpoint(.02f, 328f)
        val both = axis(stalePeer, lower)
        assertTrue(both.left > 0f)
        for (point in listOf(stalePeer, lower)) {
            val x = both.left + point.fraction * (width - both.left - both.right)
            val dx = x - width / 2
            val dy = point.faceY - width / 2
            val safeRadius = width / 2 - BUNDLED_CHART_ENDPOINT_CLEARANCE
            assertTrue(dx * dx + dy * dy <= safeRadius * safeRadius + .1f)
        }
    }

    @Test fun bundledForecastRejectsWrongBaselineAndExpiredData() {
        val now = 10_000_000L
        val latest = tk.glucodata.GlucosePoint(now, 6f, 6f)
        val points = listOf(tk.glucodata.data.prediction.GlucosePredictionPoint(now, 6f, 1f),
            tk.glucodata.data.prediction.GlucosePredictionPoint(now + 300_000L, 7f, .8f))
        assertEquals(points, matchingBundledForecast(latest, points, now, 60_000L, true))
        assertTrue(matchingBundledForecast(latest, points, now + 60_001L, 60_000L, true).isEmpty())
        assertTrue(matchingBundledForecast(latest, listOf(points[0].copy(value = 8f), points[1]), now, 60_000L, true).isEmpty())
        assertTrue(matchingBundledForecast(latest, listOf(points[0].copy(timestamp = now - 60_000L), points[1]), now, 60_000L, true).isEmpty())
    }

    @Config(sdk = [26, 27], application = android.app.Application::class)
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test fun bundledHeaderTypefaceUsesCompatibleStylesBeforeApi28() {
        val plex = android.graphics.Typeface.DEFAULT
        assertNotNull(bundledFaceTypeface(plex, 700))
        assertNotNull(bundledFaceTypeface(plex, 300))
    }

    private fun Bitmap.ink(color: Int): Rect = Rect().also { bounds ->
        for (y in 0 until height) for (x in 0 until width) {
            if (getPixel(x, y) == color) bounds.union(x, y, x + 1, y + 1)
        }
        assertFalse("reading ink must be visible", bounds.isEmpty)
    }
}
