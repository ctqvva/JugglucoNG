package tk.glucodata.drivers.sibionics

import tk.glucodata.drivers.sibionics.SibionicsGs3Protocol.RECORD_INTERVAL_MS

internal data class SibionicsGs3Reading(
    val index: Int,
    val sampleMs: Long,
    val glucoseMgdl: Float,
    val trend: SibionicsProtocol.Trend,
)

internal data class SibionicsGs3Anchor(
    val anchorMs: Long,
    val minIndex: Int,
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
     * Resolves the index-zero epoch (`sampleMs = anchorMs + index * RECORD_INTERVAL_MS`) and the
     * persistent minimum index (`minIndex`) allowed to use it.
     *
     * - Forward phone-clock corrections (`drift > 3 min`) on a new live record advance `anchorMs`
     *   immediately and raise `minIndex` past already-stored indices so later overlapping pages and
     *   reconnects never rewrite older records under shifted timestamps.
     * - Backward phone-clock rollbacks (`drift < -3 min`) keep `anchorMs` fixed while `now` still
     *   overlaps previously stored minutes (`now < latestReadingTimeMs + 1 min`). Once `now` moves
     *   past `latestReadingTimeMs + 1 min`, `anchorMs` re-anchors to `now` and `minIndex` rises past
     *   every index whose new timestamp would collide with stored history, recovering live readings
     *   without overwriting earlier minutes.
     */
    fun resolveAnchor(
        previousAnchorMs: Long,
        previousMinIndex: Int,
        reference: SibionicsGs3Protocol.Record,
        lastLiveIndex: Int,
        maxStoredIndex: Int,
        latestReadingTimeMs: Long,
        now: Long,
    ): SibionicsGs3Anchor {
        val floor = previousMinIndex.coerceAtLeast(0)
        val candidate = now - (reference.ageRecords.toLong() + reference.index) * RECORD_INTERVAL_MS
        if (previousAnchorMs <= 0L) return SibionicsGs3Anchor(candidate, floor)
        if (!isNewLiveRecord(reference, lastLiveIndex)) return SibionicsGs3Anchor(previousAnchorMs, floor)

        val drift = candidate - previousAnchorMs
        val canShiftForward = drift > ANCHOR_TOLERANCE_MS
        val canShiftBackwardSafely = drift < -ANCHOR_TOLERANCE_MS &&
            (latestReadingTimeMs <= 0L || now >= latestReadingTimeMs + RECORD_INTERVAL_MS)
        if (!canShiftForward && !canShiftBackwardSafely) {
            return SibionicsGs3Anchor(previousAnchorMs, floor)
        }
        val afterStoredTimeIndex = if (latestReadingTimeMs > 0L && latestReadingTimeMs + RECORD_INTERVAL_MS > candidate) {
            // Ceiling of (latestReadingTimeMs + RECORD_INTERVAL_MS - candidate) / RECORD_INTERVAL_MS
            // guarantees every record at index >= minIndex lands in a strictly newer minute slot.
            ((latestReadingTimeMs + 2 * RECORD_INTERVAL_MS - 1 - candidate) / RECORD_INTERVAL_MS).toInt()
        } else {
            0
        }
        val nextMinIndex = maxOf(floor, maxOf(lastLiveIndex, maxStoredIndex) + 1, afterStoredTimeIndex)
        return SibionicsGs3Anchor(candidate, nextMinIndex)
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
