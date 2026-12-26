package tk.glucodata.drivers.icanhealth

/**
 * A hole between two accepted live sequence numbers.
 *
 * [endSequenceExclusive] is the newer live sequence, which is already stored and must remain an
 * overlap. Only cadence-aligned records inside the window are eligible for gap repair.
 */
internal data class ICanHealthSequenceGap(
    val startSequence: Int,
    val endSequenceExclusive: Int,
    val intervalMinutes: Int,
) {
    val readingCount: Int
        get() = (endSequenceExclusive - startSequence) / intervalMinutes

    fun contains(sequenceNumber: Int): Boolean =
        sequenceNumber >= startSequence &&
            sequenceNumber < endSequenceExclusive &&
            (sequenceNumber - startSequence) % intervalMinutes == 0


}

/** Pure history decisions shared by the BLE manager and JVM regression tests. */
internal object ICanHealthHistoryPolicy {
    private const val MIN_TZ_REPAIR_BATCH_RECORDS = 20
    private const val MIN_TZ_REPAIR_BATCH_SPAN_MS = 60 * 60 * 1000L
    private const val NATIVE_REBUILD_RETRY_BASE_MS = 30_000L
    private const val NATIVE_REBUILD_RETRY_MAX_MS = 15 * 60_000L
    private const val RECENT_HISTORY_MINUTES = 60
    private const val RECENT_SLOT_BASE_MS = 60_000L
    private const val RECENT_SLOT_MAX_MS = 5 * 60_000L
    private const val OLD_SLOT_BASE_MS = 30 * 60_000L
    private const val OLD_SLOT_MAX_MS = 24 * 60 * 60_000L
    // All supported sparse iCan profiles have a 3-minute measurement cadence.
    // Strictly less than half that period identifies at most one neighboring
    // sequence. At the midpoint neither sequence has sufficient support.
    const val SPARSE_PHASE_TOLERANCE_MS = 89_999L

    /**
     * The recovered reading that should become the driver's current one, or null when the
     * reading it already holds is as new or the recovered ones are no longer current.
     */
    fun newerCurrentReading(
        recovered: List<ICanHealthHistoryReading>,
        currentTimestampMs: Long,
        nowMs: Long,
        maxAgeMs: Long,
    ): ICanHealthHistoryReading? = recovered
        .filter { it.glucoseMgdl.isFinite() && it.glucoseMgdl > 0f && nowMs - it.timestampMs in 0L..maxAgeMs }
        .maxByOrNull { it.timestampMs }
        ?.takeIf { it.timestampMs > currentTimestampMs }

    fun nativeSlotFits(originSec: Long, readingSec: Long, capacity: Int): Boolean =
        originSec > 0L && readingSec >= originSec && capacity > 0 &&
            (readingSec - originSec) / 60L < capacity

    /** Wait before rebuilding the native stream once more; doubles per failure in a row. */
    fun nativeRebuildRetryDelayMs(consecutiveFailures: Int): Long =
        (NATIVE_REBUILD_RETRY_BASE_MS shl (consecutiveFailures - 1).coerceIn(0, 5))
            .coerceAtMost(NATIVE_REBUILD_RETRY_MAX_MS)

    fun persistRetryDelayMs(consecutiveFailures: Int): Long = nativeRebuildRetryDelayMs(consecutiveFailures)

    private fun isRecentHistorySlot(sequence: Int, currentSequence: Int): Boolean =
        sequence <= currentSequence && currentSequence - sequence <= RECENT_HISTORY_MINUTES

    /** Sequences are elapsed sensor minutes, independent of wall-clock or timestamp anchors. */
    fun slotRetryDelayMs(sequence: Int, currentSequence: Int, failures: Int, unanchored: Boolean): Long {
        val recent = isRecentHistorySlot(sequence, currentSequence)
        if (unanchored) {
            // Give the clock/session anchor two short chances before ordinary slot backoff.
            if (failures == 1) return RECENT_SLOT_BASE_MS
            if (failures == 2 || recent && failures > 2) return RECENT_SLOT_MAX_MS
        }
        val base = if (recent) RECENT_SLOT_BASE_MS else OLD_SLOT_BASE_MS
        val cap = if (recent) RECENT_SLOT_MAX_MS else OLD_SLOT_MAX_MS
        return (base shl (failures - 1).coerceIn(0, 6)).coerceAtMost(cap)
    }

    /** Prefer the earliest due slot in the recent window, then the oldest due slot outside it. */
    fun dueRecoveryStart(
        candidates: Sequence<Int>,
        readingIntervalMinutes: Int,
        currentSequence: Int,
        isDue: (Int) -> Boolean,
    ): Int? {
        var recent: Int? = null
        var old: Int? = null
        for (sequence in candidates) {
            if (sequence !in readingIntervalMinutes..currentSequence || !isDue(sequence)) continue
            if (isRecentHistorySlot(sequence, currentSequence)) {
                if (recent == null || sequence < recent) recent = sequence
            } else if (old == null || sequence < old) {
                old = sequence
            }
        }
        return recent ?: old
    }

    fun liveGapBetween(
        previousSequence: Int,
        currentSequence: Int,
        readingIntervalMinutes: Int,
    ): ICanHealthSequenceGap? {
        val missedReadings = ICanHealthConstants.missedReadingsBetween(
            previousSequence = previousSequence,
            currentSequence = currentSequence,
            readingIntervalMinutes = readingIntervalMinutes,
        )
        if (missedReadings < 1) return null
        return ICanHealthSequenceGap(
            startSequence = previousSequence + readingIntervalMinutes,
            endSequenceExclusive = currentSequence,
            intervalMinutes = readingIntervalMinutes,
        )
    }

    fun automaticGlucoseHistoryStartSequence(
        readingIntervalMinutes: Int,
        currentSequence: Int,
        latestKnownSequence: Int,
        firstMissingSequence: Int?,
    ): Int? {
        if (firstMissingSequence != null && firstMissingSequence in readingIntervalMinutes..currentSequence) {
            return firstMissingSequence
        }
        if (latestKnownSequence >= readingIntervalMinutes) {
            val nextMissingSequence = latestKnownSequence + readingIntervalMinutes
            return nextMissingSequence.takeIf { currentSequence >= it }
        }
        return readingIntervalMinutes
    }

    fun shouldSkipHistoryOverlap(
        sequenceNumber: Int,
        sampleTimeMs: Long,
        coveredSequence: Int,
        coveredTimestampMs: Long,
        ignoreCoveredSequence: Boolean,
    ): Boolean =
        (!ignoreCoveredSequence && sequenceNumber in 0..coveredSequence) ||
            (sampleTimeMs > 0L && sampleTimeMs <= coveredTimestampMs)

    /**
     * Keep the established sequence phase for an unambiguous sparse-cadence
     * disagreement. The caller validates the covered edge against the counter
     * before using this; larger discrepancies keep the existing anchor recovery.
     * One-minute profiles must not inherit the sparse-cadence tolerance.
     */
    fun preferCoveredTimeline(
        sessionCandidateMs: Long,
        sequence: Int,
        coveredSequence: Int,
        coveredTimestampMs: Long,
        intervalMinutes: Int,
    ): Long {
        if (intervalMinutes < 3 || sequence < 0 || coveredSequence < 0 || coveredTimestampMs <= 0L) {
            return sessionCandidateMs
        }
        val projected = coveredTimestampMs + (sequence.toLong() - coveredSequence) * 60_000L
        return if (projected > 0L && kotlin.math.abs(projected - sessionCandidateMs) <= SPARSE_PHASE_TOLERANCE_MS) {
            projected
        } else sessionCandidateMs
    }

    /** Additional phase evidence is only valid when two independent anchors disagree
     * by one minute or more, but less than half of a sparse measurement period. */
    fun sparseAlternatePhaseOffsetMs(intervalMinutes: Int, sessionTimeMs: Long, coveredTimeMs: Long): Long {
        if (intervalMinutes < 3 || sessionTimeMs <= 0L || coveredTimeMs <= 0L) return 0L
        val offset = sessionTimeMs - coveredTimeMs
        return offset.takeIf { kotlin.math.abs(it) in 60_000L..SPARSE_PHASE_TOLERANCE_MS } ?: 0L
    }

    fun matchesSparsePhase(timestampMs: Long, expectedMs: Long, alternatePhaseOffsetMs: Long): Boolean {
        val offset = timestampMs - expectedMs
        // The original coverage rule admits sub-minute timing variation, without
        // needing a session start. A wider match requires a known second phase.
        if (kotlin.math.abs(offset) < 60_000L) return true
        return kotlin.math.abs(offset) <= SPARSE_PHASE_TOLERANCE_MS &&
            kotlin.math.abs(alternatePhaseOffsetMs) in 60_000L..SPARSE_PHASE_TOLERANCE_MS &&
            kotlin.math.abs(offset - alternatePhaseOffsetMs) <= 25_000L
    }

    fun storedSequencesOnCadence(
        timestamps: LongArray,
        anchorSequence: Int,
        anchorTimeMs: Long,
        intervalMinutes: Int,
        throughSequence: Int,
        alternatePhaseOffsetMs: Long = 0L,
    ): List<Int> {
        val minuteMs = 60_000L
        val intervalMs = intervalMinutes * minuteMs
        val sessionStart = anchorTimeMs - anchorSequence * minuteMs
        return timestamps.asSequence().mapNotNull { timestamp ->
            val periods = kotlin.math.round((anchorTimeMs - timestamp).toDouble() / intervalMs).toInt()
            val sequence = anchorSequence - periods * intervalMinutes
            val expected = sessionStart + sequence * minuteMs
            sequence.takeIf {
                it in intervalMinutes..throughSequence &&
                    if (intervalMinutes >= 3) matchesSparsePhase(timestamp, expected, alternatePhaseOffsetMs)
                    else kotlin.math.abs(timestamp - expected) <= 25_000L
            }
        }.distinct().sorted().toList()
    }

    /** Infer missing slots only when actual stored readings bound the hole on both sides. */
    fun missingStoredReadings(
        storedSequences: List<Int>,
        timestamps: LongArray,
        deletedTimestamps: LongArray,
        anchorSequence: Int,
        anchorTimeMs: Long,
        intervalMinutes: Int,
        alternatePhaseOffsetMs: Long = 0L,
    ): Map<Int, Long> {
        val minuteMs = 60_000L
        val sessionStart = anchorTimeMs - anchorSequence * minuteMs
        val occupiedMinutes = (timestamps.asSequence() + deletedTimestamps.asSequence())
            .map { it / minuteMs }.toHashSet()
        // A deletion on the old phase must not be re-imported on the new one.
        val deletedSequences = if (intervalMinutes >= 3) storedSequencesOnCadence(
            deletedTimestamps, anchorSequence, anchorTimeMs, intervalMinutes, storedSequences.maxOrNull() ?: anchorSequence,
            alternatePhaseOffsetMs,
        ).toHashSet() else emptySet()
        val missing = mutableMapOf<Int, Long>()
        for ((left, right) in storedSequences.zipWithNext()) {
            for (sequence in (left + intervalMinutes) until right step intervalMinutes) {
                val timestamp = sessionStart + sequence * minuteMs
                if (timestamp / minuteMs !in occupiedMinutes && sequence !in deletedSequences) missing[sequence] = timestamp
            }
        }
        return missing
    }

    /**
     * The time a timezone-repair batch really replaces, as inclusive ranges, or nothing when the
     * batch is too small to stand in for stored history.
     *
     * Only runs of consecutive readings count. Where the batch skips a reading, whatever is stored
     * there has no replacement: it may be the live copy of a record this transfer lost.
     */
    fun timezoneRepairIntervals(
        sortedTimestampsMs: LongArray,
        readingIntervalMs: Long,
    ): List<LongRange> {
        if (sortedTimestampsMs.size < MIN_TZ_REPAIR_BATCH_RECORDS) return emptyList()
        if (sortedTimestampsMs.last() - sortedTimestampsMs.first() < MIN_TZ_REPAIR_BATCH_SPAN_MS) return emptyList()
        // One missed reading leaves a step of two intervals; half an interval is for anchor jitter.
        val maxStepMs = readingIntervalMs + readingIntervalMs / 2
        val intervals = ArrayList<LongRange>()
        var start = sortedTimestampsMs.first()
        var end = start
        for (timestamp in sortedTimestampsMs) {
            if (timestamp - end > maxStepMs) {
                intervals += start..end
                start = timestamp
            }
            end = timestamp
        }
        intervals += start..end
        return intervals
    }

    /**
     * Whether a decrypted glucose-history batch shows that this sensor's history lane is unusable.
     *
     * Only a batch where no record decoded to a usable reading counts. A record dropped because it
     * is already stored ([skippedCoveredCount]) or because no timestamp anchor was available yet
     * ([skippedUnanchoredCount]) decoded correctly, so the lane works. A decoded invalid glucose
     * slot ([invalidCount]) also does not imply an unsupported format. Counting covered records as
     * "unsupported" disabled automatic and live-gap backfill for the whole callback after a single
     * duplicate-only batch, until the app restarted (#742).
     */
    fun glucoseBatchShowsUnsupportedHistory(
        importedCount: Int,
        skippedUnanchoredCount: Int,
        skippedCoveredCount: Int,
        invalidCount: Int = 0,
    ): Boolean = importedCount <= 0 && skippedUnanchoredCount <= 0 && skippedCoveredCount <= 0 && invalidCount <= 0
}
