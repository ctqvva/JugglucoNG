package tk.glucodata.drivers.ottai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OttaiClockStepTests {
    private val minute = 60_000L
    private val start = 1_793_227_980_000L
    private fun arrival(dataNo: Int, stepMs: Long = 0L) = start + dataNo * minute + 5_000L + stepMs

    @Test
    fun aMarkInsideTheFreshWindowIsKept() {
        val now = arrival(30)
        assertEquals(now + 60_000L, OttaiClockStep.markBaseline(now, now + 60_000L))
        assertEquals(now - 600_000L, OttaiClockStep.markBaseline(now, now - 600_000L))
    }

    @Test
    fun aMarkAClockStepBackLeftInTheFutureCountsAsNone() {
        val now = arrival(30)
        assertEquals(0L, OttaiClockStep.markBaseline(now, now + 3_600_000L))
        assertEquals(0L, OttaiClockStep.markBaseline(now, now + 181_000L))
    }

    @Test
    fun liveAfterAClockStepBackIsStoredAndPublishedAgain() {
        val before = arrival(30)
        val state = OttaiCurrentReadingState()
        assertTrue(state.accept(live = true, receivedAtMs = before, sampleMs = before).publishCurrent)
        val after = before + minute - 3_600_000L
        val decision = state.accept(live = true, receivedAtMs = after, sampleMs = after)
        assertTrue(decision.publishCurrent)
        assertTrue(decision.displayAdvanced)
        assertEquals(0L, decision.previousDisplayedHighWaterMs)
    }

    @Test
    fun aPersistedPublicationMarkFromAFastClockDoesNotSilenceLiveAfterRestart() {
        val now = arrival(30)
        val state = OttaiCurrentReadingState(initialPublishedHighWaterMs = now + 86_400_000L)
        assertTrue(state.accept(live = true, receivedAtMs = now, sampleMs = now).publishCurrent)
    }

    @Test
    fun historyKeepsTheDisplayedMarkAsItWas() {
        val now = arrival(30)
        val state = OttaiCurrentReadingState()
        state.accept(live = true, receivedAtMs = now, sampleMs = now)
        val history = state.accept(live = false, receivedAtMs = now - 3_600_000L, sampleMs = now - 3_000_000L)
        assertEquals(now, history.previousDisplayedHighWaterMs)
        assertFalse(history.displayAdvanced)
    }

    @Test
    fun twoAdvancingCountersAfterAForwardStepMoveTheAnchor() {
        val reanchor = OttaiClockStep.Reanchor()
        val step = 3_600_000L
        assertFalse(reanchor.offer(31, 30, arrival(31, step), start))
        assertTrue(reanchor.offer(32, 31, arrival(32, step), start))
    }

    @Test
    fun twoAdvancingCountersAfterABackwardStepMoveTheAnchor() {
        val reanchor = OttaiClockStep.Reanchor()
        val step = -3_600_000L
        assertFalse(reanchor.offer(31, 30, arrival(31, step), start))
        assertTrue(reanchor.offer(32, 31, arrival(32, step), start))
    }

    @Test
    fun recordsOnTheAnchorNeverMoveIt() {
        val reanchor = OttaiClockStep.Reanchor()
        for (n in 31..40) assertFalse(reanchor.offer(n, n - 1, arrival(n), start))
    }

    @Test
    fun aSingleCorruptCounterCannotMoveTheAnchor() {
        val reanchor = OttaiClockStep.Reanchor()
        // dataNo 90 instead of 31: dated an hour from its arrival, then the genuine stream resumes.
        assertFalse(reanchor.offer(90, 30, arrival(31), start))
        assertFalse(reanchor.offer(32, 31, arrival(32), start))
        assertFalse(reanchor.offer(33, 32, arrival(33), start))
    }

    @Test
    fun aCorruptCounterAfterAStepDoesNotAgreeWithAGenuineOne() {
        val reanchor = OttaiClockStep.Reanchor()
        val step = 3_600_000L
        assertFalse(reanchor.offer(31, 30, arrival(31, step), start))
        // 150 instead of 32: off the old anchor too, and two hours off the start 31 implies.
        assertFalse(reanchor.offer(150, 31, arrival(32, step), start))
        assertFalse(reanchor.offer(33, 32, arrival(33, step), start))
        assertTrue(reanchor.offer(34, 33, arrival(34, step), start))
    }

    @Test
    fun warmupIsJudgedOnTheClockItsStartWasRecordedOn() {
        val clock = OttaiClockStep.WarmupClock()
        val step = 3_600_000L
        assertEquals(arrival(5), clock.onStartClock(start, arrival(5)))
        clock.noteReanchor(start, start, step)
        assertEquals(arrival(5), clock.onStartClock(start, arrival(5, step)))
        clock.noteReanchor(start, start + step, -step) // and the correction back
        assertEquals(arrival(5), clock.onStartClock(start, arrival(5)))
        // A start committed after the step is on the new clock already.
        clock.noteReanchor(start, start, step)
        assertEquals(arrival(5, step), clock.onStartClock(start + step, arrival(5, step)))
        assertEquals(arrival(5), clock.onStartClock(0L, arrival(5)))
    }

    @Test
    fun anAnchorSeededOnAWrongClockLeavesWarmupOnTheNewOne() {
        val clock = OttaiClockStep.WarmupClock()
        val behind = 30L * 86_400_000L
        // The start is true time; the anchor was seeded while the phone ran 30 days behind.
        clock.noteReanchor(start, start - behind, behind)
        assertEquals(arrival(5), clock.onStartClock(start, arrival(5)))
        // Or an hour ahead, then put back: the warmup ramp must not pass for later readings.
        val fast = OttaiClockStep.WarmupClock()
        fast.noteReanchor(start, start + 3_600_000L, -3_600_000L)
        assertEquals(arrival(5), fast.onStartClock(start, arrival(5)))
    }

    @Test
    fun aReReadCounterDoesNotCorroborate() {
        val reanchor = OttaiClockStep.Reanchor()
        val step = 3_600_000L
        assertFalse(reanchor.offer(31, 30, arrival(31, step), start))
        assertFalse(reanchor.offer(31, 31, arrival(31, step) + 8_000L, start))
        assertTrue(reanchor.offer(32, 31, arrival(32, step), start))
    }

    @Test
    fun aCandidateExpiresAcrossAGapAndAnOnTimeRecordDropsIt() {
        val reanchor = OttaiClockStep.Reanchor()
        val step = 3_600_000L
        assertFalse(reanchor.offer(31, 30, arrival(31, step), start))
        assertFalse(reanchor.offer(35, 31, arrival(35, step), start)) // four minutes later
        assertFalse(reanchor.offer(36, 35, arrival(36), start)) // back on the anchor
        assertFalse(reanchor.offer(37, 36, arrival(37, step), start))
        assertTrue(reanchor.offer(38, 37, arrival(38, step), start))
    }
}
