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
     * [MAX_PENDING_AGE_MS] of each other and imply the same start to within a record.
     */
    class Reanchor {
        private var pendingStartMs = 0L
        private var pendingDataNo = -1
        private var pendingReceivedAtMs = 0L

        /**
         * Offer a live record about to be dated from [anchorStartMs]. True when the caller should
         * re-seed the anchor from this record's arrival instead.
         */
        @Synchronized
        fun offer(dataNo: Int, lastDataNo: Int, receivedAtMs: Long, anchorStartMs: Long): Boolean {
            // A record read again (the poll behind a notify, a stopped counter) says nothing new.
            if (anchorStartMs <= 0L || receivedAtMs <= 0L || dataNo < 0 || dataNo <= lastDataNo) return false
            val anchoredMs = anchorStartMs + dataNo.toLong() * RECORD_INTERVAL_MS
            if (OttaiBleManager.isFreshLiveSample(receivedAtMs, anchoredMs)) {
                clear()
                return false
            }
            val impliedStartMs = receivedAtMs - dataNo.toLong() * RECORD_INTERVAL_MS
            val agrees = pendingDataNo in 0 until dataNo &&
                receivedAtMs - pendingReceivedAtMs in 1..MAX_PENDING_AGE_MS &&
                abs(impliedStartMs - pendingStartMs) <= RECORD_INTERVAL_MS
            if (agrees) {
                clear()
                return true
            }
            pendingStartMs = impliedStartMs
            pendingDataNo = dataNo
            pendingReceivedAtMs = receivedAtMs
            return false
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
