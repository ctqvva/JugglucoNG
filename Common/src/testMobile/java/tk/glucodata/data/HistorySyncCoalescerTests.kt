package tk.glucodata.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HistorySyncCoalescerTests {
    private companion object {
        const val MINUTE_MS = 60_000L
        const val SERIAL = "X-22222G3B78"
    }

    @Test
    fun recentSyncCoalescesConcurrentBurstsToLatestBucketWithoutDropping() {
        val coalescer = SensorSyncCoalescer()

        val first = coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS)
        assertEquals(SensorSyncCoalescer.RecentRun(10 * MINUTE_MS, null), first)

        // Newer ticks arriving while the first sync is in flight are queued, not dropped.
        assertNull(coalescer.enqueueRecent(SERIAL, 11 * MINUTE_MS))
        assertNull(coalescer.enqueueRecent(SERIAL, 13 * MINUTE_MS))
        assertNull(coalescer.enqueueRecent(SERIAL, 12 * MINUTE_MS))

        val followUp = coalescer.completeRecent(SERIAL, 10 * MINUTE_MS, syncedReadings = true)
        assertEquals(SensorSyncCoalescer.RecentRun(13 * MINUTE_MS, 10 * MINUTE_MS), followUp)

        assertNull(coalescer.completeRecent(SERIAL, 13 * MINUTE_MS, syncedReadings = true))
        // Already synced through minute 13; duplicate/older ticks are ignored.
        assertNull(coalescer.enqueueRecent(SERIAL, 13 * MINUTE_MS))
        assertNull(coalescer.enqueueRecent(SERIAL, 12 * MINUTE_MS))
    }

    @Test
    fun recentSyncDoesNotAdvanceBucketWhenNoReadingsWereSynced() {
        val coalescer = SensorSyncCoalescer()

        val first = coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS)
        assertEquals(SensorSyncCoalescer.RecentRun(10 * MINUTE_MS, null), first)
        assertNull(coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS))

        val retry = coalescer.completeRecent(SERIAL, 10 * MINUTE_MS, syncedReadings = false)
        assertEquals(SensorSyncCoalescer.RecentRun(10 * MINUTE_MS, null), retry)
        assertNull(coalescer.completeRecent(SERIAL, 10 * MINUTE_MS, syncedReadings = true))
        assertNull(coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS))
    }

    @Test
    fun windowSyncCoalescesConcurrentRequestsToEarliestStartTime() {
        val coalescer = SensorSyncCoalescer()

        assertEquals(50 * MINUTE_MS, coalescer.enqueueWindow(SERIAL, 50 * MINUTE_MS))
        // Concurrent catch-up windows collapse to the earliest requested start.
        assertNull(coalescer.enqueueWindow(SERIAL, 40 * MINUTE_MS))
        assertNull(coalescer.enqueueWindow(SERIAL, 20 * MINUTE_MS))
        assertNull(coalescer.enqueueWindow(SERIAL, 35 * MINUTE_MS))

        assertEquals(20 * MINUTE_MS, coalescer.completeWindow(SERIAL))
        assertNull(coalescer.completeWindow(SERIAL))
        // Subsequent request starts a fresh run.
        assertEquals(60 * MINUTE_MS, coalescer.enqueueWindow(SERIAL, 60 * MINUTE_MS))
    }

    @Test
    fun abortReleasesInProgressStateForBothLanes() {
        val coalescer = SensorSyncCoalescer()

        assertEquals(
            SensorSyncCoalescer.RecentRun(10 * MINUTE_MS, null),
            coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS),
        )
        coalescer.abortRecent(SERIAL)
        assertEquals(
            SensorSyncCoalescer.RecentRun(10 * MINUTE_MS, null),
            coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS),
        )

        assertEquals(5 * MINUTE_MS, coalescer.enqueueWindow(SERIAL, 5 * MINUTE_MS))
        coalescer.abortWindow(SERIAL)
        assertEquals(5 * MINUTE_MS, coalescer.enqueueWindow(SERIAL, 5 * MINUTE_MS))
    }
}
