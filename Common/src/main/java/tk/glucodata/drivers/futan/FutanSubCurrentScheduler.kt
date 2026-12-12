package tk.glucodata.drivers.futan

/**
 * Schedules `SUB_CURRENT (0x0B)` polls away from Futan's 15-second ADC acquisition boundaries.
 *
 * Physical trace evidence showed that polling at phase `0..2 s` relative to ordinary 5-minute
 * realtime notifications frequently returns `glucoseAdc = 0`, whereas phase `8..15 s` returns
 * valid nonzero ADC samples. Every supported [FutanUpdateInterval] is an integer multiple of
 * [ACQUISITION_GRID_MS] (15 s), so scheduling at `anchor + k * interval - (15s - phaseOffset)`
 * preserves exact cadence while keeping polls centered around [DEFAULT_PHASE_OFFSET_MS] (~10 s).
 *
 * If a response still reports `glucoseAdc == 0` (e.g. clock drift or unanchored startup),
 * [onSampleResponse] applies a bounded phase shift for the next cadence tick without creating
 * retry bursts or breaking transport serialization.
 */
internal class FutanSubCurrentScheduler {

    private var realtimeAnchorMs: Long = 0L
    private var lastPollSentMs: Long = 0L
    private var phaseIndex: Int = 0
    private var unanchoredNudgeMs: Long = 0L
    private var consecutiveZeroAdcCount: Int = 0
    private var adjustmentsThisPeriod: Int = 0

    fun currentPhaseOffsetMs(): Long = SAFE_PHASE_OFFSETS_MS[phaseIndex]

    fun hasRealtimeAnchor(): Boolean = realtimeAnchorMs > 0L

    fun phaseRelativeToGridMs(nowMs: Long): Long {
        if (realtimeAnchorMs <= 0L) return -1L
        val delta = nowMs - realtimeAnchorMs
        return Math.floorMod(delta, ACQUISITION_GRID_MS)
    }

    fun reset() {
        realtimeAnchorMs = 0L
        lastPollSentMs = 0L
        phaseIndex = 0
        unanchoredNudgeMs = 0L
        consecutiveZeroAdcCount = 0
        adjustmentsThisPeriod = 0
    }

    /**
     * Records arrival of an ordinary 5-minute live realtime record, anchoring the 15-second
     * acquisition grid without discarding a working phase offset.
     */
    fun onLiveRealtimeAnchor(nowMs: Long) {
        if (nowMs <= 0L) return
        realtimeAnchorMs = nowMs
        unanchoredNudgeMs = 0L
        adjustmentsThisPeriod = 0
        if (consecutiveZeroAdcCount > 0) {
            phaseIndex = 0
            consecutiveZeroAdcCount = 0
        }
    }

    fun notePollSent(nowMs: Long) {
        if (nowMs > 0L) {
            lastPollSentMs = nowMs
        }
    }

    /**
     * Updates adaptive phase state based on whether the received `SUB_CURRENT` sample carried a
     * nonzero ADC value. Returns `true` when the target phase shifted and pending poll timers
     * should be rescheduled for the next cadence tick.
     */
    fun onSampleResponse(nowMs: Long, glucoseAdc: Int): Boolean {
        if (glucoseAdc > 0) {
            consecutiveZeroAdcCount = 0
            unanchoredNudgeMs = 0L
            return false
        }
        consecutiveZeroAdcCount++
        if (adjustmentsThisPeriod >= MAX_ADJUSTMENTS_PER_PERIOD) return false
        adjustmentsThisPeriod++
        if (realtimeAnchorMs > 0L) {
            phaseIndex = (phaseIndex + 1) % SAFE_PHASE_OFFSETS_MS.size
        } else {
            unanchoredNudgeMs = UNANCHORED_PHASE_NUDGE_MS
        }
        return true
    }

    /**
     * Computes delay (in ms) until the next `SUB_CURRENT` poll for [interval], preserving the
     * selected cadence while aligning to [currentPhaseOffsetMs] relative to the 15-second grid.
     * Returns `-1L` when [interval] disables polling (`5m`).
     */
    fun nextPollDelayMs(
        nowMs: Long,
        interval: FutanUpdateInterval,
        ignorePreviousCadence: Boolean = false,
    ): Long {
        if (!interval.requiresSubCurrentPolling) return -1L
        val intervalMs = interval.intervalMs
        val earliestMs = if (!ignorePreviousCadence && lastPollSentMs > 0L) {
            maxOf(nowMs + MIN_LEAD_MS, lastPollSentMs + intervalMs - MAX_CADENCE_JITTER_MS)
        } else {
            nowMs + MIN_LEAD_MS
        }

        if (realtimeAnchorMs <= 0L) {
            val baseTarget = when {
                ignorePreviousCadence && lastPollSentMs > 0L -> maxOf(nowMs + MIN_LEAD_MS, lastPollSentMs + intervalMs)
                lastPollSentMs > 0L -> lastPollSentMs + intervalMs
                else -> nowMs + intervalMs
            }
            val nudged = baseTarget + unanchoredNudgeMs
            unanchoredNudgeMs = 0L
            return (maxOf(earliestMs, nudged) - nowMs).coerceAtLeast(MIN_LEAD_MS)
        }

        val phaseOffsetMs = currentPhaseOffsetMs()
        // Every tick `anchor + k * intervalMs - (15s - phaseOffsetMs)` (k >= 1) lands at exact
        // `phaseOffsetMs` modulo 15s while keeping consecutive polls spaced by `intervalMs`.
        val firstTickMs = realtimeAnchorMs + intervalMs - (ACQUISITION_GRID_MS - phaseOffsetMs)
        val targetMs = if (earliestMs <= firstTickMs) {
            firstTickMs
        } else {
            val steps = ((earliestMs - firstTickMs) + intervalMs - 1L) / intervalMs
            firstTickMs + steps * intervalMs
        }
        return (targetMs - nowMs).coerceAtLeast(MIN_LEAD_MS)
    }

    companion object {
        const val ACQUISITION_GRID_MS = 15_000L
        const val DEFAULT_PHASE_OFFSET_MS = 10_000L

        /** Safe phase candidates inside the empirically validated 8..15 s window (avoids 0..2 s). */
        internal val SAFE_PHASE_OFFSETS_MS = longArrayOf(10_000L, 12_500L, 8_000L, 13_500L)
        const val MAX_ADJUSTMENTS_PER_PERIOD = 4
        const val UNANCHORED_PHASE_NUDGE_MS = 4_000L
        const val MIN_LEAD_MS = 1_000L
        const val MAX_CADENCE_JITTER_MS = 5_000L
    }
}
