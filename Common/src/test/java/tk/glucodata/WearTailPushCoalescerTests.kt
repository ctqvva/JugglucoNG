package tk.glucodata

import org.junit.Assert.*
import org.junit.Test

class WearTailPushCoalescerTests {
    private val interval = 45_000L
    private val now = 1_800_000_000_000L
    private val elapsed = 120_000L
    private val freshness = 330_000L

    @Test fun staggeredSecondaryAfterPrimarySendGetsOneTrailingFlush() {
        val tail = WearTailPushCoalescer(interval)
        assertEquals(0L, tail.offer("primary", now, now, elapsed, freshness))
        assertTrue(tail.wake(elapsed).send)
        // The second sensor arrives after the first tail is already in transit.
        assertEquals(40_000L, tail.offer("secondary", now + 5_000L, now + 5_000L, elapsed + 5_000L, freshness))
        // An identical sample and another callback in the same wire second don't add a task.
        assertNull(tail.offer("secondary", now + 5_000L, now + 6_000L, elapsed + 6_000L, freshness))
        assertNull(tail.offer("secondary", now + 5_500L, now + 6_000L, elapsed + 6_000L, freshness))
        assertFalse(tail.takeReady(elapsed + interval - 1))
        assertTrue(tail.wake(elapsed + interval).send)
        assertFalse(tail.wake(elapsed + interval * 2).send)
    }

    @Test fun simultaneousLanesAndDeepHistoryInterleaveConsumeOnlyOneReadyTail() {
        val tail = WearTailPushCoalescer(interval)
        assertEquals(0L, tail.offer("primary", now, now, elapsed, freshness))
        assertNull(tail.offer("secondary", now, now, elapsed, freshness))
        assertTrue(tail.takeReady(elapsed))
        assertFalse(tail.wake(elapsed).send)
        assertEquals(interval - 1, tail.offer("secondary", now + 1_000L, now + 1_000L, elapsed + 1, freshness))
        val early = tail.wake(elapsed + interval - 1)
        assertFalse(early.send)
        assertEquals(1L, early.delayMs)
        assertTrue(tail.takeReady(elapsed + interval))
        assertFalse(tail.wake(elapsed + interval).send)
    }

    @Test fun staleFutureReplayAndExpiredPendingDoNotWakeTheLink() {
        val tail = WearTailPushCoalescer(interval)
        assertNull(tail.offer("secondary", now + 15_001L, now, elapsed, freshness))
        assertNull(tail.offer("secondary", now - freshness - 1, now, elapsed, freshness))
        assertFalse(tail.wake(elapsed).send)
        assertEquals(0L, tail.offer("secondary", now, now, elapsed, freshness))
        assertTrue(tail.wake(elapsed).send)
        assertNull(tail.offer("secondary", now - 60_000L, now + 10_000L, elapsed + 10_000L, freshness))
        // A live request already near expiry is delayed by the throttle; once
        // stale it is no longer a reason to run radio work, and it cannot loop.
        assertEquals(interval - 10_000L, tail.offer("primary", now - freshness + 11_000L,
            now + 10_000L, elapsed + 10_000L, freshness))
        assertFalse(tail.wake(elapsed + interval).send)
        assertFalse(tail.wake(elapsed + interval * 2).send)
    }

    @Test fun smallSkewDoesNotDropOrDuplicateAnAcceptedTail() {
        val tail = WearTailPushCoalescer(interval)
        assertEquals(0L, tail.offer("secondary", now + 15_000L, now, elapsed, freshness))
        assertTrue(tail.wake(elapsed).send)
        assertNull(tail.offer("secondary", now + 15_000L, now + 1_000L, elapsed + 1_000L, freshness))
        assertNull(tail.offer("secondary", now + 14_000L, now + 1_000L, elapsed + 1_000L, freshness))
        assertFalse(tail.wake(elapsed + interval).send)
    }

    @Test fun monotonicThrottleSurvivesWallClockRollbackWithoutBlockingFreshReading() {
        val tail = WearTailPushCoalescer(interval)
        tail.offer("secondary", now, now, elapsed, freshness)
        assertTrue(tail.wake(elapsed).send)
        val corrected = now - 3_600_000L
        assertEquals(interval - 5_000L, tail.offer("secondary", corrected, corrected, elapsed + 5_000L, freshness))
        assertTrue(tail.wake(elapsed + interval).send)
    }
}
