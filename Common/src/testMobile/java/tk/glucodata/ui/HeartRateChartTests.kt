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

    @Test
    fun theCurrentHeartRateIsTheNewestBucket() {
        val older = bucket(0, avg = 70)
        val newer = bucket(5, avg = 74)
        assertSame(newer, currentHeartRate(listOf(newer, older), now = 12 * minute))
    }

    // Samsung Health can write heart rate hours late, so the chip shows the newest value with
    // its age instead of hiding it after 15 minutes (user decision, 2026-12-13).
    @Test
    fun aHeartRateOlderThanADayIsNotShown() {
        val day = 24 * 60 * minute
        val newest = bucket(0, avg = 70) // ends at 5 min
        assertSame(newest, currentHeartRate(listOf(newest), now = 5 * minute + day))
        assertNull(currentHeartRate(listOf(newest), now = 6 * minute + day))
        assertNull(currentHeartRate(emptyList(), now = 21 * minute))
    }

    @Test
    fun theAgeShowsOnlyWhenTheValueIsOlderThanFifteenMinutes() {
        val newest = bucket(0, avg = 70) // ends at 5 min
        assertFalse(heartRateShowsAge(newest, now = 20 * minute))
        assertTrue(heartRateShowsAge(newest, now = 21 * minute))
    }

    @Test
    fun theStripIsNotDrawnWhenTheChartIsTooShort() {
        assertNull(heartRateStripBounds(100f, 1f))
        val bounds = heartRateStripBounds(400f, 1f)!!
        assertEquals(108f, bounds.start, 0.001f)
        assertEquals(136f, bounds.endInclusive, 0.001f)
    }
}
