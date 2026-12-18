package tk.glucodata.drivers.sibionics

import tk.glucodata.drivers.sibionics.SibionicsGs3Protocol.RECORD_INTERVAL_MS

internal data class SibionicsGs3Reading(
    val index: Int,
    val sampleMs: Long,
    val glucoseMgdl: Float,
    val trend: SibionicsProtocol.Trend,
)

internal object SibionicsGs3ReadingTime {
    private const val ANCHOR_TOLERANCE_MS = 3 * RECORD_INTERVAL_MS

    fun restoreLastLiveIndex(savedIndex: Int, startTimeMs: Long, lastReadingTimeMs: Long): Int {
        if (savedIndex >= 0) return savedIndex
        if (startTimeMs <= 0 || lastReadingTimeMs < startTimeMs) return -1
        // Early GS3 builds persisted the live reading's timestamp and the index-zero time.
        return ((lastReadingTimeMs - startTimeMs) / RECORD_INTERVAL_MS).toInt()
    }

    fun isNewLiveRecord(record: SibionicsGs3Protocol.Record, lastLiveIndex: Int): Boolean =
        record.ageRecords == 0 && record.index > lastLiveIndex

    /**
     * Index-zero epoch (`sampleMs = anchor + index * RECORD_INTERVAL_MS`).
     *
     * - Backward phone-clock jumps (`candidate < previous`) NEVER move the anchor backward, so
     *   new record indices cannot collide with or overwrite earlier stored minutes.
     * - Forward phone-clock corrections (`candidate > previous + ANCHOR_TOLERANCE_MS`) on a new
     *   live record advance the anchor forward so live readings recover instead of staying
     *   permanently stale; callers must only write `index > lastLiveIndex` on that step so older
     *   indices are never rewritten under shifted timestamps.
     */
    fun anchor(
        previous: Long,
        reference: SibionicsGs3Protocol.Record,
        lastLiveIndex: Int,
        now: Long,
    ): Long {
        val candidate = now - (reference.ageRecords.toLong() + reference.index) * RECORD_INTERVAL_MS
        if (previous <= 0) return candidate
        if (isNewLiveRecord(reference, lastLiveIndex) && candidate - previous > ANCHOR_TOLERANCE_MS) {
            return candidate
        }
        return previous
    }

    /** Signed backward clock drift (`candidate - anchor`) when a new live record lags by > tolerance. */
    fun backwardClockDriftMs(
        anchor: Long,
        reference: SibionicsGs3Protocol.Record,
        lastLiveIndex: Int,
        now: Long,
    ): Long? {
        if (anchor <= 0 || !isNewLiveRecord(reference, lastLiveIndex)) return null
        val candidate = now - (reference.ageRecords.toLong() + reference.index) * RECORD_INTERVAL_MS
        val drift = candidate - anchor
        return drift.takeIf { it < -ANCHOR_TOLERANCE_MS }
    }
}
