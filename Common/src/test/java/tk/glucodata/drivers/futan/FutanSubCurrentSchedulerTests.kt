package tk.glucodata.drivers.futan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FutanSubCurrentSchedulerTests {

    @Test
    fun anchoredPollingUsesTenSecondPhaseOffsetAndPreservesSelectedCadence() {
        val anchorMs = 1_796_625_754_169L
        val activeIntervals = listOf(
            FutanUpdateInterval.SEC_15,
            FutanUpdateInterval.SEC_30,
            FutanUpdateInterval.MIN_1,
            FutanUpdateInterval.MIN_2,
            FutanUpdateInterval.MIN_3,
        )

        for (interval in activeIntervals) {
            val scheduler = FutanSubCurrentScheduler()
            scheduler.onLiveRealtimeAnchor(anchorMs)
            assertEquals(FutanSubCurrentScheduler.DEFAULT_PHASE_OFFSET_MS, scheduler.currentPhaseOffsetMs())

            var nowMs = anchorMs
            val pollTimes = mutableListOf<Long>()
            while (true) {
                val delayMs = scheduler.nextPollDelayMs(nowMs, interval)
                assertTrue("Expected positive delay for $interval", delayMs >= FutanSubCurrentScheduler.MIN_LEAD_MS)
                val fireAtMs = nowMs + delayMs
                if (fireAtMs >= anchorMs + FutanShadowEstimator.AUTHORITATIVE_INTERVAL_MS) break
                pollTimes += fireAtMs
                val phaseMs = scheduler.phaseRelativeToGridMs(fireAtMs)
                assertEquals(
                    "Poll for $interval must land at 10s phase offset away from 0..2s boundary",
                    10_000L,
                    phaseMs,
                )
                scheduler.notePollSent(fireAtMs)
                scheduler.onSampleResponse(fireAtMs + 250L, glucoseAdc = 490)
                nowMs = fireAtMs + 250L
            }

            assertTrue("Expected at least one intermediate poll for $interval", pollTimes.isNotEmpty())
            for (i in 1 until pollTimes.size) {
                assertEquals(
                    "Consecutive polls must preserve exact cadence for $interval",
                    interval.intervalMs,
                    pollTimes[i] - pollTimes[i - 1],
                )
            }
        }
    }

    @Test
    fun fiveMinuteIntervalDisablesPollingCompletely() {
        val scheduler = FutanSubCurrentScheduler()
        assertEquals(-1L, scheduler.nextPollDelayMs(1_796_625_754_169L, FutanUpdateInterval.MIN_5))
        scheduler.onLiveRealtimeAnchor(1_796_625_754_169L)
        assertEquals(-1L, scheduler.nextPollDelayMs(1_796_625_760_000L, FutanUpdateInterval.MIN_5))
    }

    @Test
    fun liveIntervalSwitchAtZeroBoundaryStillAlignsToSafePhase() {
        val anchorMs = 1_796_625_454_000L
        val scheduler = FutanSubCurrentScheduler()
        scheduler.onLiveRealtimeAnchor(anchorMs)

        // User switches from 3m to 15s right at phase 0.3s (the exact zero-ADC danger zone)
        val switchAtMs = anchorMs + 120_300L
        val delayMs = scheduler.nextPollDelayMs(
            nowMs = switchAtMs,
            interval = FutanUpdateInterval.SEC_15,
            ignorePreviousCadence = true,
        )
        val targetMs = switchAtMs + delayMs
        assertEquals(10_000L, scheduler.phaseRelativeToGridMs(targetMs))
        assertEquals(9_700L, delayMs)
    }

    @Test
    fun boundedAdaptivePhaseAdjustmentOnZeroAdcResponsesPreservesCadenceAndStops() {
        val anchorMs = 1_796_625_454_000L
        val scheduler = FutanSubCurrentScheduler()
        scheduler.onLiveRealtimeAnchor(anchorMs)

        // First poll fires at +55s (phase 10.0s) for 1m cadence
        val poll1Ms = anchorMs + scheduler.nextPollDelayMs(anchorMs, FutanUpdateInterval.MIN_1)
        assertEquals(anchorMs + 55_000L, poll1Ms)
        scheduler.notePollSent(poll1Ms)

        // Zero ADC response nudges phase from 10.0s -> 12.5s without triggering a burst retry
        assertTrue(scheduler.onSampleResponse(poll1Ms + 300L, glucoseAdc = 0))
        assertEquals(12_500L, scheduler.currentPhaseOffsetMs())
        val delayAfterZero = scheduler.nextPollDelayMs(poll1Ms + 300L, FutanUpdateInterval.MIN_1)
        val poll2Ms = poll1Ms + 300L + delayAfterZero
        assertEquals(12_500L, scheduler.phaseRelativeToGridMs(poll2Ms))
        assertTrue("Adaptive shift must preserve cadence (no immediate retry burst)", poll2Ms - poll1Ms >= 55_000L)

        // Valid nonzero ADC locks the working phase (no further shifts)
        scheduler.notePollSent(poll2Ms)
        assertFalse(scheduler.onSampleResponse(poll2Ms + 300L, glucoseAdc = 485))
        assertEquals(12_500L, scheduler.currentPhaseOffsetMs())

        // Repeated zero-ADC responses are strictly bounded per 5-minute period
        var adjustments = 1 // already did 1 above
        for (i in 0 until 8) {
            if (scheduler.onSampleResponse(poll2Ms + (i + 1) * 15_000L, glucoseAdc = 0)) {
                adjustments++
            }
        }
        assertEquals(FutanSubCurrentScheduler.MAX_ADJUSTMENTS_PER_PERIOD, adjustments)

        // Next live 5-minute realtime record resets adjustment budget and returns to default 10s phase
        scheduler.onLiveRealtimeAnchor(anchorMs + 300_000L)
        assertEquals(FutanSubCurrentScheduler.DEFAULT_PHASE_OFFSET_MS, scheduler.currentPhaseOffsetMs())
    }

    @Test
    fun unanchoredZeroAdcAppliesBoundedPhaseNudge() {
        val scheduler = FutanSubCurrentScheduler()
        val t0 = 1_796_625_000_000L
        assertEquals(-1L, scheduler.phaseRelativeToGridMs(t0))

        val d1 = scheduler.nextPollDelayMs(t0, FutanUpdateInterval.SEC_30)
        assertEquals(30_000L, d1)
        val poll1 = t0 + d1
        scheduler.notePollSent(poll1)

        // Zero ADC while unanchored adds +4s nudge once to step off the acquisition boundary
        assertTrue(scheduler.onSampleResponse(poll1 + 200L, glucoseAdc = 0))
        val d2 = scheduler.nextPollDelayMs(poll1 + 200L, FutanUpdateInterval.SEC_30)
        assertEquals(poll1 + 34_000L, poll1 + 200L + d2)

        // Subsequent poll without zero ADC returns to exact 30s cadence
        val poll2 = poll1 + 200L + d2
        scheduler.notePollSent(poll2)
        assertFalse(scheduler.onSampleResponse(poll2 + 200L, glucoseAdc = 490))
        val d3 = scheduler.nextPollDelayMs(poll2 + 200L, FutanUpdateInterval.SEC_30)
        assertEquals(poll2 + 30_000L, poll2 + 200L + d3)
    }
}
