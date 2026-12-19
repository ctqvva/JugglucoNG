package tk.glucodata.drivers.sibionics

import tk.glucodata.drivers.sibionics.SibionicsGs3Protocol.RECORD_INTERVAL_MS

internal data class SibionicsGs3Reading(
    val index: Int,
    val sampleMs: Long,
    val autoMgdl: Float,
    val rawMgdl: Float = Float.NaN,
    val tempC: Float = 0f,
    val trend: SibionicsProtocol.Trend = SibionicsProtocol.Trend.NOT_DETERMINED,
) {
    val hasAuto: Boolean get() = autoMgdl.isFinite() && autoMgdl > 0f
    val hasRaw: Boolean get() = rawMgdl.isFinite() && rawMgdl > 0f
    val storedAutoMgdl: Float get() = if (hasAuto) autoMgdl else 0f
    val storedRawMgdl: Float get() = if (hasRaw) rawMgdl else 0f
}

internal data class SibionicsGs3Anchor(
    val anchorMs: Long,
    val minIndex: Int,
    val previousAnchorMs: Long = 0L,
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
     * Resolves the index-zero epoch (`sampleMs = anchorMs + index * RECORD_INTERVAL_MS`), the
     * persistent minimum index (`minIndex`) allowed to use it, and the pre-shift anchor
     * (`previousAnchorMs`) retained for unfinished backfill below `minIndex`.
     *
     * - Forward phone-clock corrections (`drift > 3 min`) on a new live record advance `anchorMs`
     *   immediately, raise `minIndex` past already-stored indices, and retain the pre-shift anchor
     *   so missing backfill indices (`cursor < index < minIndex`) keep their original timeline
     *   instead of being discarded or rewritten under the shifted clock.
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
        priorAnchorMs: Long = 0L,
    ): SibionicsGs3Anchor {
        val floor = previousMinIndex.coerceAtLeast(0)
        val retainedPrior = priorAnchorMs.coerceAtLeast(0L)
        val candidate = now - (reference.ageRecords.toLong() + reference.index) * RECORD_INTERVAL_MS
        if (previousAnchorMs <= 0L) return SibionicsGs3Anchor(candidate, floor, retainedPrior)
        if (!isNewLiveRecord(reference, lastLiveIndex)) {
            return SibionicsGs3Anchor(previousAnchorMs, floor, retainedPrior)
        }

        val drift = candidate - previousAnchorMs
        val canShiftForward = drift > ANCHOR_TOLERANCE_MS
        val canShiftBackwardSafely = drift < -ANCHOR_TOLERANCE_MS &&
            (latestReadingTimeMs <= 0L || now >= latestReadingTimeMs + RECORD_INTERVAL_MS)
        if (!canShiftForward && !canShiftBackwardSafely) {
            return SibionicsGs3Anchor(previousAnchorMs, floor, retainedPrior)
        }
        val afterStoredTimeIndex = if (latestReadingTimeMs > 0L && latestReadingTimeMs + RECORD_INTERVAL_MS > candidate) {
            // Ceiling of (latestReadingTimeMs + RECORD_INTERVAL_MS - candidate) / RECORD_INTERVAL_MS
            // guarantees every record at index >= minIndex lands in a strictly newer minute slot.
            ((latestReadingTimeMs + 2 * RECORD_INTERVAL_MS - 1 - candidate) / RECORD_INTERVAL_MS).toInt()
        } else {
            0
        }
        val nextMinIndex = maxOf(floor, maxOf(lastLiveIndex, maxStoredIndex) + 1, afterStoredTimeIndex)
        val nextPreviousAnchorMs = if (retainedPrior > 0L && maxStoredIndex < floor) {
            // Unfinished backfill below the earlier shift boundary still needs its original anchor.
            retainedPrior
        } else {
            previousAnchorMs
        }
        return SibionicsGs3Anchor(candidate, nextMinIndex, nextPreviousAnchorMs)
    }

    /**
     * Maps [index] to its epoch millisecond timestamp, or `null` when the record should be skipped:
     * - `index >= minIndex`: timestamped under the active [anchorMs].
     * - `index < minIndex` (normal delivery): already-stored indices (`index <= cursor`) are
     *   skipped so overlapping pages never rewrite history; missing pre-shift backfill
     *   (`index > cursor`) uses [previousAnchorMs] while strictly before the post-shift boundary
     *   (`anchorMs + minIndex * 1 min`).
     * - `index < minIndex` (late-anchor revision): uses [previousAnchorMs] under the same boundary
     *   guard so revisions overwrite the exact timestamp of the original write.
     */
    fun sampleTimeMs(
        index: Int,
        cursor: Int,
        anchorMs: Long,
        previousAnchorMs: Long,
        minIndex: Int,
        isRevision: Boolean = false,
    ): Long? {
        if (index >= minIndex) {
            if (anchorMs <= 0L) return null
            return (anchorMs + index * RECORD_INTERVAL_MS).takeIf { it > 0L }
        }
        if (!isRevision && index <= cursor) return null
        if (previousAnchorMs <= 0L) return null
        val sampleMs = previousAnchorMs + index * RECORD_INTERVAL_MS
        if (sampleMs <= 0L) return null
        if (anchorMs > 0L && sampleMs >= anchorMs + minIndex * RECORD_INTERVAL_MS) return null
        return sampleMs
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
