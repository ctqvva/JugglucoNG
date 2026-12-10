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
    private const val TRANSIENT_UNANCHORED_FIRST_DELAY_MS = 60_000L
    private const val TRANSIENT_UNANCHORED_SECOND_DELAY_MS = 5 * 60_000L

    /** Wait before rebuilding the native stream once more; doubles per failure in a row. */
    fun nativeRebuildRetryDelayMs(consecutiveFailures: Int): Long =
        (NATIVE_REBUILD_RETRY_BASE_MS shl (consecutiveFailures - 1).coerceIn(0, 5))
            .coerceAtMost(NATIVE_REBUILD_RETRY_MAX_MS)

    fun persistRetryDelayMs(consecutiveFailures: Int): Long = nativeRebuildRetryDelayMs(consecutiveFailures)

    /**
     * Bounded short retry when a completed RACP transfer decoded valid glucose records that could
     * not be anchored yet (for example, a freshly produced reading whose session-derived timestamp
     * sits a few seconds ahead of wall clock). Returns null once transient retries are exhausted
     * so ordinary empty-slot backoff takes over.
     */
    fun transientUnanchoredRetryDelayMs(consecutiveUnanchoredAttempts: Int): Long? =
        when (consecutiveUnanchoredAttempts) {
            1 -> TRANSIENT_UNANCHORED_FIRST_DELAY_MS
            2 -> TRANSIENT_UNANCHORED_SECOND_DELAY_MS
            else -> null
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

    fun storedSequencesOnCadence(
        timestamps: LongArray,
        anchorSequence: Int,
        anchorTimeMs: Long,
        intervalMinutes: Int,
        throughSequence: Int,
    ): List<Int> {
        val minuteMs = 60_000L
        val intervalMs = intervalMinutes * minuteMs
        val sessionStart = anchorTimeMs - anchorSequence * minuteMs
        return timestamps.asSequence().mapNotNull { timestamp ->
            val periods = kotlin.math.round((anchorTimeMs - timestamp).toDouble() / intervalMs).toInt()
            val sequence = anchorSequence - periods * intervalMinutes
            val expected = sessionStart + sequence * minuteMs
            sequence.takeIf {
                it in intervalMinutes..throughSequence && kotlin.math.abs(timestamp - expected) <= 25_000L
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
    ): Map<Int, Long> {
        val minuteMs = 60_000L
        val sessionStart = anchorTimeMs - anchorSequence * minuteMs
        val occupiedMinutes = (timestamps.asSequence() + deletedTimestamps.asSequence())
            .map { it / minuteMs }.toHashSet()
        val missing = mutableMapOf<Int, Long>()
        for ((left, right) in storedSequences.zipWithNext()) {
            for (sequence in (left + intervalMinutes) until right step intervalMinutes) {
                val timestamp = sessionStart + sequence * minuteMs
                if (timestamp / minuteMs !in occupiedMinutes) missing[sequence] = timestamp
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
