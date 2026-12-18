package tk.glucodata.drivers.sibionics

import kotlin.math.abs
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
     * Index-zero epoch (`sampleMs = anchor + index * RECORD_INTERVAL_MS`). Once established
     * (`previous > 0`), the anchor is immutable so phone-clock jumps never write new or replayed
     * indices under shifted timestamps that would overwrite stored readings.
     */
    fun anchor(
        previous: Long,
        reference: SibionicsGs3Protocol.Record,
        now: Long,
    ): Long {
        if (previous > 0) return previous
        return now - (reference.ageRecords.toLong() + reference.index) * RECORD_INTERVAL_MS
    }

    /** Signed clock drift (`candidate - anchor`) when a new live record exceeds tolerance, else null. */
    fun liveClockDriftMs(
        anchor: Long,
        reference: SibionicsGs3Protocol.Record,
        lastLiveIndex: Int,
        now: Long,
    ): Long? {
        if (anchor <= 0 || !isNewLiveRecord(reference, lastLiveIndex)) return null
        val candidate = now - (reference.ageRecords.toLong() + reference.index) * RECORD_INTERVAL_MS
        val drift = candidate - anchor
        return drift.takeIf { abs(it) > ANCHOR_TOLERANCE_MS }
    }
}
