package tk.glucodata.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartRateChartTests {
    private val minute = 60_000L

    private fun bucket(startMinute: Long, avg: Int = 80, min: Int = avg, max: Int = avg) =
        HeartRateBucket(startMinute * minute, (startMinute + 5) * minute, avg, min, max)

    @Test
    fun anUnknownStoredViewReadsAsOff() {
        assertEquals(HeartRateChartView.OFF, HeartRateChartView.fromStorage(null))
        assertEquals(HeartRateChartView.OFF, HeartRateChartView.fromStorage(""))
        assertEquals(HeartRateChartView.OFF, HeartRateChartView.fromStorage("bars"))
        assertEquals(HeartRateChartView.LINE, HeartRateChartView.fromStorage("line"))
    }

    @Test
    fun aBucketWithoutAnAverageIsDropped() {
        assertNull(heartRateBucket(0, 5 * minute, null, 60, 90))
    }

    @Test
    fun aMissingMinimumOrMaximumTakesTheAverage() {
        assertEquals(
            HeartRateBucket(0, 5 * minute, 80, 80, 80),
            heartRateBucket(0, 5 * minute, 80, null, null),
        )
    }

    @Test
    fun bucketsAreNeverShorterThanFiveMinutes() {
        val day = 86_400_000L
        val now = 15 * day + 18 * 3_600_000L
        val hour = heartRateDays(now - 30 * minute, 3_600_000L, now)
        assertTrue(hour.isNotEmpty())
        assertTrue(hour.all { it.bucketMinutes == 5L })
        val wholeDay = heartRateDays(now - 12 * 3_600_000L, day, now)
        assertTrue(wholeDay.all { it.bucketMinutes == 15L })
    }

    @Test
    fun valuesOutsideTheScaleAreClampedToItsEdges() {
        assertEquals(10f, heartRateY(220, 10f, 100f), 0.001f)
        assertEquals(110f, heartRateY(35, 10f, 100f), 0.001f)
        assertEquals(80f, heartRateY(120, 0f, 160f), 0.001f)
    }

    @Test
    fun aGapOfMoreThanTwoBucketsBreaksTheLine() {
        assertEquals(2, heartRateRuns(listOf(bucket(0), bucket(5), bucket(10), bucket(30))).size)
        assertEquals(1, heartRateRuns(listOf(bucket(0), bucket(15))).size)
    }

    @Test
    fun theTooltipUsesTheBucketThatContainsTheTime() {
        val only = bucket(0)
        assertSame(only, heartRateAt(listOf(only), 2 * minute))
    }

    @Test
    fun theTooltipFindsNothingFartherThanTenMinutes() {
        val only = bucket(0)
        assertNull(heartRateAt(listOf(only), 16 * minute))
        assertSame(only, heartRateAt(listOf(only), 14 * minute))
    }

    @Test
    fun theTooltipShowsAverageMinimumAndMaximum() {
        val buckets = listOf(bucket(0, avg = 92, min = 78, max = 110))
        assertEquals(Triple(92, 78, 110), heartRateTooltipValues(buckets, 3 * minute))
        assertNull(heartRateTooltipValues(buckets, 30 * minute))
    }

    // PR #1149 review (Greptile P1): the header used a bucket's end as the reading time, so with
    // hourly buckets a 14:01 reading looked current at 15:05, and zoom changed the value. The
    // header now uses the newest real sample and its own time.
    @Test
    fun theCurrentHeartRateIsTheNewestSampleNotABucket() {
        val samples = listOf(HeartRateSample(14 * minute, 70), HeartRateSample(61 * minute, 74), HeartRateSample(30 * minute, 90))
        assertEquals(HeartRateSample(61 * minute, 74), newestHeartRateSample(samples))
        assertNull(newestHeartRateSample(emptyList()))
    }

    @Test
    fun anHourOldSampleShowsItsAgeWhateverTheBucketSize() {
        val sample = HeartRateSample(time = 61 * minute, bpm = 72) // 14:01 in the review's example
        assertTrue(heartRateShowsAge(sample, now = 125 * minute)) // 15:05
        assertFalse(heartRateShowsAge(sample, now = 76 * minute))
    }

    // Samsung Health can write heart rate hours late, so the chip shows the newest value with
    // its age instead of hiding it after 15 minutes (user decision, 2026-12-13).
    @Test
    fun aHeartRateOlderThanADayIsNotShown() {
        val day = 24 * 60 * minute
        val sample = HeartRateSample(time = 5 * minute, bpm = 70)
        assertEquals(sample, currentHeartRate(sample, now = 5 * minute + day))
        assertNull(currentHeartRate(sample, now = 6 * minute + day))
        assertNull(currentHeartRate(null, now = 21 * minute))
    }

    @Test
    fun theStripIsNotDrawnWhenTheChartIsTooShort() {
        assertNull(heartRateStripBounds(100f, 1f))
        val bounds = heartRateStripBounds(400f, 1f)!!
        assertEquals(108f, bounds.start, 0.001f)
        assertEquals(136f, bounds.endInclusive, 0.001f)
    }

    @Test
    fun restingHeartRateLookupMatchesNearestWithinReachAndHandlesEmpty() {
        assertNull(restingHeartRateAt(emptyList(), 30 * minute))
        val samples = listOf(
            HeartRateSample(10 * minute, 62),
            HeartRateSample(50 * minute, 70),
        )
        assertEquals(HeartRateSample(10 * minute, 62), restingHeartRateAt(samples, 20 * minute))
        assertEquals(HeartRateSample(50 * minute, 70), restingHeartRateAt(samples, 42 * minute))
        assertNull(restingHeartRateAt(samples, 30 * minute))
    }

    @Test
    fun findTappedRestingHeartRateSelectsDiamondIndependentlyOfGlucoseSamples() {
        val samples = listOf(
            HeartRateSample(30 * minute, 60),
            HeartRateSample(90 * minute, 120),
        )
        val viewportStart = 0L
        val viewportEnd = 120 * minute
        val timeToX: (Long) -> Float = { ts -> ((ts - viewportStart).toFloat() / (viewportEnd - viewportStart)) * 400f }
        val top = 0f
        val height = 160f

        // Direct tap near the 30-min diamond (x=100, y=heartRateY(60, 0, 160)=140).
        assertEquals(
            samples[0],
            findTappedRestingHeartRate(
                samples, tapX = 105f, tapY = heartRateY(60, top, height) - 4f,
                top = top, height = height, viewportStart = viewportStart, viewportEnd = viewportEnd,
                hitRadiusPx = 24f, timeToX = timeToX,
            ),
        )
        // Far away tap returns null.
        assertNull(
            findTappedRestingHeartRate(
                samples, tapX = 200f, tapY = 20f,
                top = top, height = height, viewportStart = viewportStart, viewportEnd = viewportEnd,
                hitRadiusPx = 24f, timeToX = timeToX,
            ),
        )
        // Out-of-viewport sample is ignored even if timeToX would project near tap.
        assertNull(
            findTappedRestingHeartRate(
                samples, tapX = 100f, tapY = heartRateY(60, top, height),
                top = top, height = height, viewportStart = 60 * minute, viewportEnd = viewportEnd,
                hitRadiusPx = 24f, timeToX = timeToX,
            ),
        )
    }
}
