package tk.glucodata.drivers.ottai

import kotlin.math.abs

/**
 * Phone clock steps. Live dating trusts a stream anchor (start + dataNo minutes) and two glucose
 * marks once a live frame has set them, and nothing moved any of them again when the wall clock
 * jumped: the user setting the clock by hand, or a phone that booted with a wrong clock getting
 * network time.
 *
 * Forward: every live record dated from the anchor lands further in the past than a fresh
 * sample can be, so nothing was stored, shown or published again until the app restarted.
 * Backward: the marks sit in the future, and no live sample could clear them until the clock
 * caught up, which the persisted publication mark carried across restarts.
 */
internal object OttaiClockStep {
    private const val RECORD_INTERVAL_MS = 60_000L
    // Genuine frames are a minute apart; a missed frame still lands inside this.
    internal const val MAX_PENDING_AGE_MS = 3L * RECORD_INTERVAL_MS
    // Network time keeps a drifting phone clock right in steps of seconds; a step is more.
    private const val CLOCK_NUDGE_MS = 30_000L

    /**
     * The mark a live sample arriving at [receivedAtMs] is compared against. A mark further past
     * that arrival than a fresh sample can be is left over from before a clock step back and
     * counts as none.
     */
    fun markBaseline(receivedAtMs: Long, markMs: Long): Long =
        if (receivedAtMs > 0L && markMs > receivedAtMs && !OttaiBleManager.isFreshLiveSample(receivedAtMs, markMs)) {
            0L
        } else {
            markMs
        }

    /**
     * Decides when the anchor has to move. A single live record off the anchor proves nothing,
     * since a corrupt counter looks the same, so it takes two advancing records that arrive within
     * [MAX_PENDING_AGE_MS] of each other and imply the same start to within a record. Records
     * delivered minutes late in one burst look the same too, so the step must also show on the
     * wall clock against elapsedRealtime, which a late delivery does not move. The anchor then
     * moves by that step alone, so a late record and a corrupt counter do not set where it lands.
     * For that the clock the anchor reads must be known at every move of the anchor: it is noted
     * net of how far before its arrival the record that set the anchor was dated. A record that
     * stepped back is dated by the step before a second record agrees, not at its arrival, which
     * can be later than the next record's time on the moved anchor. An anchor that slips off
     * arrival without a clock step is left alone, as it was before this rule. Network-time
     * nudges are followed from one record on the anchor to the next; drift corrected while no
     * record comes stays in the measured step.
     */
    class Reanchor {
        /** A live record off the anchor by the clock step [stepMs]; [confirmed] once two counters agree. */
        class Step(val stepMs: Long, val confirmed: Boolean)

        private var pendingStartMs = 0L
        private var pendingDataNo = -1
        private var pendingReceivedAtMs = 0L
        // Wall-clock offset (wall clock minus elapsedRealtime) at which the anchor dates a record
        // at its arrival, plus the network-time nudges since; unknown until an anchor is set.
        private var anchorClockOffsetMs = Long.MIN_VALUE
        // The offset at the last record seen on the anchor.
        private var lastOnAnchorOffsetMs = Long.MIN_VALUE
        // How far before its arrival the anchor dated the record that set it: part of the
        // measured step, but no clock change.
        private var seedLagMs = 0L

        /**
         * The anchor was just set or moved for a live record that arrived when the wall clock
         * stood [clockOffsetMs] ahead of elapsedRealtime, and dated it [lagMs] before its arrival.
         */
        @Synchronized
        fun noteAnchorClock(clockOffsetMs: Long, lagMs: Long = 0L) {
            anchorClockOffsetMs = clockOffsetMs - lagMs
            lastOnAnchorOffsetMs = clockOffsetMs
            seedLagMs = lagMs
        }

        /**
         * Offer a live record about to be dated from [anchorStartMs], arriving when the wall clock
         * stood [clockOffsetMs] ahead of elapsedRealtime. Returns the clock step it sits off the
         * anchor by, or null when it is on the anchor or off it without a step.
         */
        @Synchronized
        fun offer(dataNo: Int, lastDataNo: Int, receivedAtMs: Long, anchorStartMs: Long, clockOffsetMs: Long): Step? {
            // A record read again (the poll behind a notify, a stopped counter) says nothing new.
            if (anchorStartMs <= 0L || receivedAtMs <= 0L || dataNo < 0 || dataNo <= lastDataNo) return null
            val anchoredMs = anchorStartMs + dataNo.toLong() * RECORD_INTERVAL_MS
            if (OttaiBleManager.isFreshLiveSample(receivedAtMs, anchoredMs)) {
                // Follow network-time nudges from record to record. A larger change, such as a step
                // still inside the window or a corrupt counter on the old anchor after one, is not.
                if (anchorClockOffsetMs != Long.MIN_VALUE) {
                    val nudgeMs = clockOffsetMs - lastOnAnchorOffsetMs
                    if (abs(nudgeMs) <= CLOCK_NUDGE_MS) anchorClockOffsetMs += nudgeMs
                    lastOnAnchorOffsetMs = clockOffsetMs
                }
                clear()
                return null
            }
            val impliedStartMs = receivedAtMs - dataNo.toLong() * RECORD_INTERVAL_MS
            val stepMs = if (anchorClockOffsetMs == Long.MIN_VALUE) null else clockOffsetMs - anchorClockOffsetMs
            // Off the anchor after the wall clock moved against elapsedRealtime: a step, whatever
            // the record's own delay. A seed delivered late alone moves no clock.
            val stepped = stepMs != null && abs(stepMs - seedLagMs) > CLOCK_NUDGE_MS
            val agrees = stepped && pendingDataNo in 0 until dataNo &&
                receivedAtMs - pendingReceivedAtMs in 1..MAX_PENDING_AGE_MS &&
                abs(impliedStartMs - pendingStartMs) <= RECORD_INTERVAL_MS
            if (agrees) {
                clear()
                return Step(stepMs!!, confirmed = true)
            }
            pendingStartMs = impliedStartMs
            pendingDataNo = dataNo
            pendingReceivedAtMs = receivedAtMs
            return if (stepped) Step(stepMs!!, confirmed = false) else null
        }

        @Synchronized
        fun clear() {
            pendingStartMs = 0L
            pendingDataNo = -1
            pendingReceivedAtMs = 0L
        }
    }

    /**
     * Warmup is judged against a start recorded on the clock of its time. A re-anchor after a clock
     * step moves record times by the step but not that start, so the step is taken back out for
     * the warmup verdict, as long as the start it was measured against is still the one in use.
     */
    class WarmupClock {
        private var startMs = 0L
        private var shiftMs = 0L

        /**
         * The anchor that started at [anchorStartMs] moves by [offMs]. The step is kept only when
         * that anchor was on the warmup start's clock, taken as within one warmup of it once the
         * shift already kept is taken back out: a start from the cloud or an earlier run was
         * recorded on another clock, and an anchor seeded on a clock far off does not match it.
         * Kept, the shift holds the verdict that was in force before the step, so an error of up
         * to one warmup is carried across it.
         */
        @Synchronized
        fun noteReanchor(warmupStartMs: Long, anchorStartMs: Long, offMs: Long) {
            if (warmupStartMs <= 0L) return
            if (startMs != warmupStartMs) {
                startMs = warmupStartMs
                shiftMs = 0L
            }
            if (abs(anchorStartMs - shiftMs - warmupStartMs) <= OttaiConstants.WARMUP_SUPPRESS_MS) shiftMs += offMs
        }

        /** [sampleMs] on the clock [warmupStartMs] was recorded on. */
        @Synchronized
        fun onStartClock(warmupStartMs: Long, sampleMs: Long): Long =
            if (warmupStartMs > 0L && warmupStartMs == startMs) sampleMs - shiftMs else sampleMs
    }
}
