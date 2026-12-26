package tk.glucodata

import org.junit.Assert.*
import org.junit.Test

class WearTailPushCoalescerTests {
    private val interval = 45_000L
    private val now = 1_800_000_000_000L
    private val elapsed = 120_000L
    private val freshness = 330_000L

    @Test fun staggeredSecondaryAfterPrimarySendGetsOneTrailingFlush() {
        val tail = WearTailPushCoalescer(interval, 4)
        assertEquals(0L, tail.offer("primary", now, now, elapsed, freshness))
        assertTrue(tail.wake(elapsed).sensors.isNotEmpty())
        // The second sensor arrives after the first tail is already in transit.
        assertEquals(40_000L, tail.offer("secondary", now + 5_000L, now + 5_000L, elapsed + 5_000L, freshness))
        // An identical sample and another callback in the same wire second don't add a task.
        assertNull(tail.offer("secondary", now + 5_000L, now + 6_000L, elapsed + 6_000L, freshness))
        assertNull(tail.offer("secondary", now + 5_500L, now + 6_000L, elapsed + 6_000L, freshness))
        assertTrue(tail.takeReady(elapsed + interval - 1).isEmpty())
        assertTrue(tail.wake(elapsed + interval).sensors.isNotEmpty())
        assertFalse(tail.wake(elapsed + interval * 2).sensors.isNotEmpty())
    }

    @Test fun simultaneousLanesAndDeepHistoryInterleaveConsumeOnlyOneReadyTail() {
        val tail = WearTailPushCoalescer(interval, 4)
        assertEquals(0L, tail.offer("primary", now, now, elapsed, freshness))
        assertNull(tail.offer("secondary", now, now, elapsed, freshness))
        assertEquals(listOf("primary", "secondary"), tail.takeReady(elapsed).map { it.serial })
        assertFalse(tail.wake(elapsed).sensors.isNotEmpty())
        assertEquals(interval - 1, tail.offer("secondary", now + 1_000L, now + 1_000L, elapsed + 1, freshness))
        val early = tail.wake(elapsed + interval - 1)
        assertFalse(early.sensors.isNotEmpty())
        assertEquals(1L, early.delayMs)
        assertEquals(listOf("secondary"), tail.takeReady(elapsed + interval).map { it.serial })
        assertFalse(tail.wake(elapsed + interval).sensors.isNotEmpty())
    }

    @Test fun staleFutureReplayAndExpiredPendingDoNotWakeTheLink() {
        val tail = WearTailPushCoalescer(interval, 4)
        assertNull(tail.offer("secondary", now + 15_001L, now, elapsed, freshness))
        assertNull(tail.offer("secondary", now - freshness - 1, now, elapsed, freshness))
        assertFalse(tail.wake(elapsed).sensors.isNotEmpty())
        assertEquals(0L, tail.offer("secondary", now, now, elapsed, freshness))
        assertTrue(tail.wake(elapsed).sensors.isNotEmpty())
        assertNull(tail.offer("secondary", now - 60_000L, now + 10_000L, elapsed + 10_000L, freshness))
        // A live request already near expiry is delayed by the throttle; once
        // stale it is no longer a reason to run radio work, and it cannot loop.
        assertNull( tail.offer("primary", now - freshness + 11_000L,
            now + 10_000L, elapsed + 10_000L, freshness))
        assertFalse(tail.wake(elapsed + interval).sensors.isNotEmpty())
        assertFalse(tail.wake(elapsed + interval * 2).sensors.isNotEmpty())
    }

    @Test fun boundedWakesPreserveExactNamesAndDoNotResurrectAnExpiredLane() {
        val tail = WearTailPushCoalescer(interval, 2)
        assertEquals(0L, tail.offer("Lane-A", now, now, elapsed, freshness))
        assertNull(tail.offer("lane-a", now, now, elapsed, freshness)) // Same wire reading.
        assertNull(tail.offer("Lane-B", now, now, elapsed, freshness))
        assertNull(tail.offer("Lane-C", now, now, elapsed, freshness))
        assertNull(tail.offer("Stale", now - freshness + 100L, now, elapsed, freshness))
        val first = tail.wake(elapsed)
        assertEquals(listOf("Lane-A", "Lane-B"), first.sensors)
        assertEquals(interval, first.delayMs)
        val second = tail.wake(elapsed + interval)
        assertEquals(listOf("Lane-C"), second.sensors)
        assertNull(second.delayMs)
    }

    @Test fun failuresKeepOwnDeadlineAndRetryOnlyUnsentLanes() {
        val tail = WearTailPushCoalescer(interval, 4)
        tail.offer("Primary", now, now, elapsed, freshness)
        tail.offer("Secondary", now, now, elapsed, freshness)
        val first = tail.wake(elapsed)
        assertEquals(interval, tail.complete(first.attempts, setOf(first.attempts[0]), true, elapsed))
        for (i in 1..7) {
            val at = elapsed + i * interval
            val wake = tail.wake(at)
            assertEquals(listOf("Secondary"), wake.sensors)
            assertFalse(wake.attempts.single().includeRoster)
            // Duplicate accepted seconds do not renew the original deadline.
            assertNull(tail.offer("secondary", now, now + i * interval, at, freshness))
            assertEquals(if (i == 7) null else interval,
                tail.complete(wake.attempts, emptySet(), true, at))
        }
        assertTrue(tail.wake(elapsed + 8 * interval).sensors.isEmpty())
    }

    @Test fun advancingOverflowKeepsItsPlaceAndDoesNotNeedPrimaryAgain() {
        val tail = WearTailPushCoalescer(interval, 2)
        tail.offer("A", now, now, elapsed, freshness)
        tail.offer("B", now, now, elapsed, freshness)
        val first = tail.wake(elapsed)
        assertTrue(tail.beginTransport(first.attempts[0], elapsed))
        // B was reserved in the batch but not sent: primary and A used capacity.
        tail.complete(first.attempts, setOf(first.attempts[0]), true, elapsed)
        tail.offer("A", now + interval, now + interval, elapsed + interval, freshness)
        tail.offer("b", now + interval, now + interval, elapsed + interval, freshness)
        val next = tail.wake(elapsed + interval)
        assertEquals(listOf("b", "A"), next.sensors)
        assertFalse(next.attempts[0].includeRoster)
        assertEquals(now / 1000L + interval / 1000L, next.attempts[0].wireSec)
    }

    @Test fun genuinelyAdvancingReadingCanOutliveOldGenerationsDeadline() {
        val tail = WearTailPushCoalescer(interval, 2)
        tail.offer("A", now - freshness + 2 * interval, now, elapsed, freshness)
        val first = tail.wake(elapsed)
        tail.complete(first.attempts, emptySet(), true, elapsed)
        tail.offer("A", now + interval, now + interval, elapsed + interval, freshness)
        val second = tail.wake(elapsed + interval)
        tail.complete(second.attempts, emptySet(), true, elapsed + interval)
        val third = tail.wake(elapsed + 2 * interval)
        tail.complete(third.attempts, emptySet(), true, elapsed + 2 * interval)
        assertEquals(listOf("A"), tail.wake(elapsed + 3 * interval).sensors)
    }

    @Test fun busyLaneReplacementCannotConsumeTheWaitingLanesTurn() {
        val tail = WearTailPushCoalescer(interval, 2)
        tail.offer("A", now, now, elapsed, freshness)
        tail.offer("B", now, now, elapsed, freshness)
        val first = tail.wake(elapsed)
        assertTrue(tail.beginTransport(first.attempts[0], elapsed))
        // Advance A/B while the transport for A's older generation is blocked.
        tail.offer("A", now + 1000L, now + 1000L, elapsed + 1000L, freshness)
        tail.offer("B", now + 1000L, now + 1000L, elapsed + 1000L, freshness)
        tail.complete(first.attempts, setOf(first.attempts[0]), true, elapsed + 2000L)
        val next = tail.wake(elapsed + interval)
        assertEquals(listOf("B", "A"), next.sensors)
        assertTrue(next.attempts.all { it.wireSec == now / 1000L + 1 })
    }

    @Test fun olderCompletionCannotConsumeOrRequeueNewerOfferDuringSend() {
        val tail = WearTailPushCoalescer(interval, 4)
        tail.offer("Secondary", now, now, elapsed, freshness)
        val first = tail.wake(elapsed).attempts.single()
        tail.offer("secondary", now + 1000L, now + 1000L, elapsed + 1000L, freshness)
        assertFalse(tail.isCurrent(first, elapsed + 1000L))
        tail.complete(listOf(first), setOf(first), true, elapsed + 2000L)
        val second = tail.wake(elapsed + interval).attempts.single()
        assertEquals(now / 1000L + 1, second.wireSec)
        tail.complete(listOf(first), emptySet(), false, elapsed + interval)
        assertTrue(tail.isCurrent(second, elapsed + interval))
        tail.complete(listOf(second), setOf(second), true, elapsed + interval)
        assertTrue(tail.wake(elapsed + 2 * interval).sensors.isEmpty())
    }

    @Test fun smallSkewDoesNotDropOrDuplicateAnAcceptedTail() {
        val tail = WearTailPushCoalescer(interval, 4)
        assertEquals(0L, tail.offer("secondary", now + 15_000L, now, elapsed, freshness))
        assertTrue(tail.wake(elapsed).sensors.isNotEmpty())
        assertNull(tail.offer("secondary", now + 15_000L, now + 1_000L, elapsed + 1_000L, freshness))
        assertNull(tail.offer("secondary", now + 14_000L, now + 1_000L, elapsed + 1_000L, freshness))
        assertFalse(tail.wake(elapsed + interval).sensors.isNotEmpty())
    }

    @Test fun monotonicThrottleSurvivesWallClockRollbackWithoutBlockingFreshReading() {
        val tail = WearTailPushCoalescer(interval, 4)
        tail.offer("secondary", now, now, elapsed, freshness)
        assertTrue(tail.wake(elapsed).sensors.isNotEmpty())
        val corrected = now - 3_600_000L
        assertEquals(interval - 5_000L, tail.offer("secondary", corrected, corrected, elapsed + 5_000L, freshness))
        assertTrue(tail.wake(elapsed + interval).sensors.isNotEmpty())
    }
}
