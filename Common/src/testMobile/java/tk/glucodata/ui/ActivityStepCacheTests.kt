package tk.glucodata.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityStepCacheTests {
    private val day = 86_400_000L
    private val now = 15 * day + 18 * 3_600_000L

    @Test
    fun nearbyPanAndReturnReuseVisibleAndPrefetchedDays() = runBlocking {
        val requested = mutableListOf<Long>()
        val cache = ActivityStepCache()
        val duration = 6 * 3_600_000L
        val today = activityStepDays(now - 4 * 3_600_000L, duration, now)
        val yesterday = activityStepDays(now - day, duration, now)
        val read: suspend (Long, Long, Long) -> List<StepRibbonBucket> = { start, _, _ ->
            requested += start
            listOf(StepRibbonBucket(start, start + 300_000L, 20L))
        }

        cache.refresh(today, now, read = read)
        assertEquals(listOf(15 * day, 14 * day), requested)
        assertTrue(cache.buckets(yesterday).any { it.start == 14 * day })
        cache.refresh(yesterday, now + 5_000L, read = read)
        cache.refresh(today, now + 10_000L, read = read)
        assertEquals(listOf(15 * day, 14 * day, 13 * day), requested)
    }

    @Test
    fun movingTheChartKeepsTheInFlightDayAndSkipsTheOldViewportsPrefetch() = runBlocking {
        val history = ActivityChartHistory()
        val firstDay = ActivityStepDay(13 * day, 5)
        val oldPrefetch = firstDay.copy(start = 12 * day)
        val newDay = firstDay.copy(start = 14 * day)
        val requested = mutableListOf<Long>()
        val finishFirstRead = CompletableDeferred<Unit>()
        val read: suspend (Long, Long, Long) -> List<StepRibbonBucket> = { start, _, _ ->
            requested += start
            if (start == firstDay.start) finishFirstRead.await()
            listOf(StepRibbonBucket(start, start + 300_000L, 20L))
        }

        history.requestSteps(listOf(firstDay, oldPrefetch))
        val first = launch(start = CoroutineStart.UNDISPATCHED) { history.refreshRequestedSteps(now, read) }
        assertEquals(listOf(firstDay.start), requested)
        history.requestSteps(listOf(newDay, firstDay))
        finishFirstRead.complete(Unit)
        first.join()

        assertEquals(listOf(firstDay.start), requested)
        assertEquals(listOf(firstDay.start), history.steps.buckets(listOf(firstDay)).map { it.start })
        history.refreshRequestedSteps(now, read)
        assertEquals(listOf(firstDay.start, newDay.start), requested)
    }

    @Test
    fun fullHistoryZoomPlansAtMostTheActivityHistoryAndIgnoresOlderWindows() {
        assertEquals(15, activityStepDays(now, 365 * day, now).size)
        assertTrue(activityStepDays(now - 20 * day, day, now).isEmpty())
    }

    @Test
    fun zoomKeepsAWholeCachedDayUntilThePreferredResolutionIsReady() = runBlocking {
        val cache = ActivityStepCache()
        val fine = ActivityStepDay(14 * day, 1)
        val coarse = fine.copy(bucketMinutes = 15)
        val fineRead = StepRibbonBucket(fine.start, fine.start + 60_000L, 20L)
        val coarseRead = StepRibbonBucket(fine.start, fine.start + 900_000L, 25L)
        cache.refresh(listOf(fine), now) { _, _, _ -> listOf(fineRead) }
        assertEquals(listOf(fineRead), cache.buckets(listOf(coarse)))
        cache.refresh(listOf(coarse), now) { _, _, _ -> listOf(coarseRead) }
        assertEquals(listOf(coarseRead), cache.buckets(listOf(coarse)))
        cache.clear()
        assertTrue(cache.buckets(listOf(fine, coarse)).isEmpty())
    }

    @Test
    fun failedLiveRefreshKeepsTheLastReadAndSuccessfulEmptyRefreshClearsIt() = runBlocking {
        val cache = ActivityStepCache()
        val live = ActivityStepDay(15 * day, 5)
        val steps = listOf(StepRibbonBucket(live.start, live.start + 300_000L, 20L))
        cache.refresh(listOf(live), now) { _, _, _ -> steps }
        cache.refresh(listOf(live), now + ACTIVITY_REFRESH_MS) { _, _, _ -> null }
        assertEquals(steps, cache.buckets(listOf(live)))
        cache.refresh(listOf(live), now + ACTIVITY_REFRESH_MS) { _, _, _ -> emptyList() }
        assertTrue(cache.buckets(listOf(live)).isEmpty())
    }
}
