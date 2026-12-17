package tk.glucodata.drivers.ottai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OttaiClockStepTests {
    private val minute = 60_000L
    private val start = 1_793_227_980_000L
    private fun arrival(dataNo: Int, stepMs: Long = 0L) = start + dataNo * minute + 5_000L + stepMs
    // Wall clock minus elapsedRealtime while the anchor is on the wall clock.
    private val offset = 1_793_000_000_000L
    private fun reanchor() = OttaiClockStep.Reanchor().apply { noteAnchorClock(offset) }
    // The step the anchor moves by, or null while it stays.
    private fun OttaiClockStep.Reanchor.moves(dataNo: Int, lastDataNo: Int, receivedAtMs: Long, anchorStartMs: Long, clockOffsetMs: Long) =
        offer(dataNo, lastDataNo, receivedAtMs, anchorStartMs, clockOffsetMs)?.takeIf { it.confirmed }?.stepMs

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
        val reanchor = reanchor()
        val step = 3_600_000L
        assertNull(reanchor.moves(31, 30, arrival(31, step), start, offset + step))
        assertEquals(step, reanchor.moves(32, 31, arrival(32, step), start, offset + step))
    }

    @Test
    fun twoAdvancingCountersAfterABackwardStepMoveTheAnchor() {
        val reanchor = reanchor()
        val step = -3_600_000L
        assertNull(reanchor.moves(31, 30, arrival(31, step), start, offset + step))
        assertEquals(step, reanchor.moves(32, 31, arrival(32, step), start, offset + step))
    }

    @Test
    fun recordsOnTheAnchorNeverMoveIt() {
        val reanchor = reanchor()
        for (n in 31..40) assertNull(reanchor.moves(n, n - 1, arrival(n), start, offset))
    }

    @Test
    fun aSingleCorruptCounterCannotMoveTheAnchor() {
        val reanchor = reanchor()
        // dataNo 90 instead of 31: dated an hour from its arrival, then the genuine stream resumes.
        assertNull(reanchor.moves(90, 30, arrival(31), start, offset))
        assertNull(reanchor.moves(32, 31, arrival(32), start, offset))
        assertNull(reanchor.moves(33, 32, arrival(33), start, offset))
    }

    @Test
    fun aCorruptCounterAfterAStepDoesNotAgreeWithAGenuineOne() {
        val reanchor = reanchor()
        val step = 3_600_000L
        assertNull(reanchor.moves(31, 30, arrival(31, step), start, offset + step))
        // 34 instead of 32: off the anchor by the step like a genuine counter, but it implies a
        // start two minutes off the one 31 implies.
        assertNull(reanchor.moves(34, 31, arrival(32, step), start, offset + step))
        assertNull(reanchor.moves(33, 32, arrival(33, step), start, offset + step))
        assertEquals(step, reanchor.moves(34, 33, arrival(34, step), start, offset + step))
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
        val reanchor = reanchor()
        val step = 3_600_000L
        assertNull(reanchor.moves(31, 30, arrival(31, step), start, offset + step))
        assertNull(reanchor.moves(31, 31, arrival(31, step) + 8_000L, start, offset + step))
        assertEquals(step, reanchor.moves(32, 31, arrival(32, step), start, offset + step))
    }

    @Test
    fun recordsDeliveredLateInOneBurstDoNotMoveTheAnchor() {
        // A stalled callback thread lets minutes of counters through at once; the clock never moved.
        val reanchor = reanchor()
        val late = arrival(31) + 5 * minute
        assertNull(reanchor.moves(31, 30, late, start, offset))
        assertNull(reanchor.moves(32, 31, late + 5L, start, offset))
        // The same burst after a real five-minute step does move it.
        val stepped = reanchor()
        assertNull(stepped.moves(31, 30, late, start, offset + 5 * minute))
        assertEquals(5 * minute, stepped.moves(32, 31, late + 5L, start, offset + 5 * minute))
    }

    @Test
    fun withoutTheClockTheAnchorWasSetOnAStepIsNotTaken() {
        val step = 3_600_000L
        val reanchor = OttaiClockStep.Reanchor()
        assertNull(reanchor.moves(31, 30, arrival(31), start, offset))
        assertNull(reanchor.moves(32, 31, arrival(32, step), start, offset + step))
        assertNull(reanchor.moves(33, 32, arrival(33, step), start, offset + step))
    }

    @Test
    fun aStepInsideTheFreshWindowIsStillMeasuredLater() {
        // 150 s forward: the first record after it still looks on time, later ones arrive later.
        val reanchor = reanchor()
        val step = 150_000L
        assertNull(reanchor.moves(31, 30, start + 31 * minute + 4_000L + step, start, offset + step))
        assertNull(reanchor.moves(32, 31, start + 32 * minute + 40_000L + step, start, offset + step))
        assertEquals(step, reanchor.moves(33, 32, start + 33 * minute + 40_000L + step, start, offset + step))
    }

    @Test
    fun aCorruptCounterOnTheOldAnchorDoesNotHideAStep() {
        val reanchor = reanchor()
        val step = 3_600_000L
        assertNull(reanchor.moves(31, 30, arrival(31, step), start, offset + step))
        // 92 instead of 32 lands on the old anchor an hour on; the clock still stepped.
        assertNull(reanchor.moves(92, 31, arrival(32, step), start, offset + step))
        assertNull(reanchor.moves(33, 32, arrival(33, step), start, offset + step))
        assertEquals(step, reanchor.moves(34, 33, arrival(34, step), start, offset + step))
    }

    @Test
    fun networkTimeNudgesAreFollowedSoALateBurstStaysLate() {
        // A slow phone clock that network time puts forward ten seconds at a time.
        val reanchor = reanchor()
        for (k in 1..5) assertNull(reanchor.moves(30 + k, 29 + k, arrival(30 + k), start, offset + k * 10_000L))
        val late = arrival(36) + 260_000L
        assertNull(reanchor.moves(36, 35, late, start, offset + 50_000L))
        assertNull(reanchor.moves(37, 36, late + 5L, start, offset + 50_000L))
    }

    @Test
    fun aStalledBurstAfterAStepInsideTheWindowGivesTheStepAlone() {
        val reanchor = reanchor()
        val step = 40_000L
        assertNull(reanchor.moves(31, 30, arrival(31, step), start, offset + step)) // 45 s off: on the anchor
        val stalled = start + 32 * minute + 250_000L
        assertNull(reanchor.moves(32, 31, stalled, start, offset + step))
        assertEquals(step, reanchor.moves(33, 32, stalled + 5L, start, offset + step))
    }

    @Test
    fun nudgesAreStillFollowedAfterAChangeThatStayedOnTheAnchor() {
        val reanchor = reanchor()
        val change = 40_000L
        // The change stays inside the window; network time then nudges the clock 5 s at a time.
        for (k in 0..40) {
            assertNull(reanchor.moves(31 + k, 30 + k, arrival(31 + k, change), start, offset + change + k * 5_000L))
        }
        val step = 3_600_000L
        val now = offset + change + 200_000L + step
        assertNull(reanchor.moves(72, 71, arrival(72, change + step), start, now))
        assertEquals(change + step, reanchor.moves(73, 72, arrival(73, change + step), start, now))
    }

    @Test
    fun theFirstRecordOffByAStepIsReportedButOnlyTheSecondMovesTheAnchor() {
        val reanchor = reanchor()
        val step = -3_600_000L
        val first = reanchor.offer(31, 30, arrival(31, step), start, offset + step)!!
        assertEquals(step, first.stepMs)
        assertFalse(first.confirmed)
        assertTrue(reanchor.offer(32, 31, arrival(32, step), start, offset + step)!!.confirmed)
        // Off the anchor without a step: nothing to report.
        assertNull(reanchor().offer(31, 30, arrival(31) + 5 * minute, start, offset))
    }

    @Test
    fun aSlowSensorClockDoesNotHideALaterStep() {
        // The sensor's minutes run slow: each record comes 2 s later than the last, 80 s in all.
        val reanchor = reanchor()
        for (k in 0..40) assertNull(reanchor.moves(31 + k, 30 + k, arrival(31 + k) + k * 2_000L, start, offset))
        val step = 3_600_000L
        assertNull(reanchor.moves(72, 71, arrival(72, step) + 82_000L, start, offset + step))
        assertEquals(step, reanchor.moves(73, 72, arrival(73, step) + 84_000L, start, offset + step))
    }

    @Test
    fun aCounterOneAheadOnTheSecondRecordStillMovesTheAnchorByTheStep() {
        val reanchor = reanchor()
        val step = 3_600_000L
        assertNull(reanchor.moves(31, 30, arrival(31, step), start, offset + step))
        // 33 instead of 32: it implies a start a minute before the one 31 implies.
        assertEquals(step, reanchor.moves(33, 31, arrival(32, step), start, offset + step))
    }

    @Test
    fun countersThatJumpAheadTogetherWithoutAClockStepDoNotMoveTheAnchor() {
        val reanchor = reanchor()
        // 91 and 92 instead of 31 and 32: they agree with each other, but the clock never moved.
        assertNull(reanchor.moves(91, 30, arrival(31), start, offset))
        assertNull(reanchor.moves(92, 91, arrival(32), start, offset))
    }

    @Test
    fun aCandidateExpiresAcrossAGapAndAnOnTimeRecordDropsIt() {
        val reanchor = reanchor()
        val step = 3_600_000L
        assertNull(reanchor.moves(31, 30, arrival(31, step), start, offset + step))
        assertNull(reanchor.moves(35, 31, arrival(35, step), start, offset + step)) // four minutes later
        assertNull(reanchor.moves(36, 35, arrival(36), start, offset)) // back on the anchor
        assertNull(reanchor.moves(37, 36, arrival(37, step), start, offset + step))
        assertEquals(step, reanchor.moves(38, 37, arrival(38, step), start, offset + step))
    }
}
