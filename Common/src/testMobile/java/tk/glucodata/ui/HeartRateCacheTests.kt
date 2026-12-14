package tk.glucodata.ui

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartRateCacheTests {
    private val day = 86_400_000L
    private val now = 15 * day + 18 * 3_600_000L
    private val today = ActivityStepDay(15 * day, 5)

    private fun bucketAt(start: Long, avg: Int = 80) = HeartRateBucket(start, start + 300_000L, avg, avg - 10, avg + 10)

    @Test
    fun aFreshDayIsNotReadAgainWithinTheRefreshInterval() = runBlocking {
        val cache = HeartRateCache()
        val requested = mutableListOf<Long>()
        val read: suspend (Long, Long, Long) -> List<HeartRateBucket> = { start, _, _ ->
            requested += start
            listOf(bucketAt(start))
        }
        cache.refresh(listOf(today), now, read = read)
        cache.refresh(listOf(today), now + 5_000L, read = read)
        assertEquals(listOf(today.start), requested)
    }

    @Test
    fun aFailedReadKeepsTheOldPage() = runBlocking {
        val cache = HeartRateCache()
        val first = bucketAt(today.start)
        cache.refresh(listOf(today), now) { _, _, _ -> listOf(first) }
        cache.refresh(listOf(today), now + ACTIVITY_REFRESH_MS) { _, _, _ -> null }
        assertEquals(listOf(first), cache.buckets(listOf(today)))
    }

    @Test
    fun daysOlderThanTheHistoryWindowAreDropped() = runBlocking {
        val cache = HeartRateCache()
        val old = ActivityStepDay(now - 13 * day - (now % day), 5)
        cache.refresh(listOf(old), now) { start, _, _ -> listOf(bucketAt(start)) }
        assertTrue(cache.buckets(listOf(old)).isNotEmpty())
        cache.refresh(listOf(today), now + 2 * day) { start, _, _ -> listOf(bucketAt(start)) }
        assertTrue(cache.buckets(listOf(old)).isEmpty())
    }

    // Ruling (Task 2): the plan's "does not wake the steps refresh" needs real time to
    // observe a timeout; this checks the same separation through the caches instead.
    @Test
    fun requestingHeartRateReadsOnlyHeartRate() = runBlocking {
        val history = ActivityChartHistory()
        val requested = mutableListOf<Long>()
        history.requestHeartRate(listOf(today))
        history.refreshRequestedHeartRate(now) { start, _, _ ->
            requested += start
            listOf(bucketAt(start))
        }
        assertEquals(listOf(today.start), requested)
        assertEquals(1, history.heartRate.buckets(listOf(today)).size)
        assertTrue(history.steps.changes.value.isEmpty())
    }
}
