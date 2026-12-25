package tk.glucodata

data class HistoryLiveRate(val timestampMs: Long, val mgdlPerMinute: Float)

/** NOTHING_TO_STORE: every reading of the batch is one the user deleted. */
enum class HistoryReplaceOutcome { REPLACED, NOTHING_TO_STORE, FAILED }

/**
 * The mobile-only Room history repository, as the shared code needs it
 * (plan P1/Q1).
 *
 * Registered from the mobile `Specific.registerBridges`; the watch registers
 * nothing and [HistoryRepositoryAccess] then behaves as the old absent class did.
 */
interface HistoryRepositoryBridge {
    fun resetBackfillFlag()

    fun storeAidexReadingAsync(timestamp: Long, valueMmol: Float, source: Int)

    fun storeCurrentReadingAsync(
        timestamp: Long,
        valueMgdl: Float,
        rawValueMgdl: Float,
        rate: Float,
        sensorSerial: String,
    )

    fun storeCurrentReadingWithSourceAsync(
        timestamp: Long,
        valueMgdl: Float,
        rawValueMgdl: Float,
        rate: Float,
        sensorSerial: String,
        source: String,
    )

    fun storeHistoryBatchAsync(
        sensorSerial: String,
        timestamps: LongArray,
        valuesMgdl: FloatArray,
        rawValuesMgdl: FloatArray,
        listener: HistoryWriteListener?,
    ): HistoryWriteOutcome

    /** Store the annotated watch packet; true only if its exact end newly advanced this Room lane.
     * False is a committed duplicate/history-only result; null permits retry as ordinary history. */
    fun storeWatchTailBlocking(
        sensorSerial: String, timestamps: LongArray, valuesMgdl: FloatArray, rawValuesMgdl: FloatArray,
    ): Boolean? = null

    fun storeHistoryBatchBlocking(
        sensorSerial: String,
        timestamps: LongArray,
        valuesMgdl: FloatArray,
        rawValuesMgdl: FloatArray,
        liveRate: HistoryLiveRate? = null,
    ): Boolean

    /** Returns the timestamps inserted in vacant minutes, or null on failure. */
    fun storeMissingHistoryBatchBlocking(
        sensorSerial: String,
        timestamps: LongArray,
        valuesMgdl: FloatArray,
    ): LongArray? = null

    fun storeHistoryBatchWithSourceBlocking(
        sensorSerial: String,
        timestamps: LongArray,
        valuesMgdl: FloatArray,
        rawValuesMgdl: FloatArray,
        source: String,
    ): Boolean

    /**
     * Stores the batch and, in the same transaction, drops every other row the
     * sensor holds inside [replacedIntervalsMs] (inclusive). Rows outside them
     * stay. Anything but REPLACED means nothing changed: neither the delete nor
     * the write.
     */
    fun replaceHistoryIntervalsBlocking(
        sensorSerial: String,
        timestamps: LongArray,
        valuesMgdl: FloatArray,
        rawValuesMgdl: FloatArray,
        replacedIntervalsMs: List<LongRange>,
    ): HistoryReplaceOutcome

    fun getLatestTimestampForSensorBlocking(sensorSerial: String): Long

    /**
     * Timestamps already stored, or null when the question could not be asked at
     * all. Null must reach the caller: collapsing it into an empty array made the
     * Ottai driver re-pull a whole history on every reconnect (713631f9).
     */
    fun getHistoryTimestampsForSensorBlocking(
        sensorSerial: String,
        startTime: Long,
        endTime: Long,
    ): LongArray?

    fun getDeletedHistoryTimestampsForSensorBlocking(
        sensorSerial: String,
        startTime: Long,
        endTime: Long,
    ): LongArray? = null

    /** As [getDeletedHistoryTimestampsForSensorBlocking], without rows that were in the future when deleted. */
    fun getDeletedPastHistoryTimestampsForSensorBlocking(
        sensorSerial: String,
        startTime: Long,
        endTime: Long,
    ): LongArray? = null

    /** Whether the user deleted a reading of this sensor in the minute of [timestamp]; null when unknown. */
    fun isMinuteDeletedByUserBlocking(sensorSerial: String, timestamp: Long): Boolean?

    fun deleteReadingsForSensorAfterBlocking(sensorSerial: String, timestampExclusive: Long): Int

    /**
     * Who is the main sensor, minute by minute, since [startTimeMs] — from the
     * same record the dashboard reads.
     */
    fun getMainSensorOwnershipForNotification(startTimeMs: Long): tk.glucodata.chart.MainSensorOwnership

    fun previousChartSeries(startTimeMs: Long, isMmol: Boolean, excluded: List<String>):
        List<NotificationChartDrawer.PeerSeries> = emptyList()

    fun getHistoryForNotificationForSensor(
        sensorSerial: String,
        startTimeMs: Long,
        isMmol: Boolean,
    ): List<GlucosePoint>?

    /**
     * Only [sensorSerial]'s own stored rows, never imported or unknown-source
     * history, or null when the query could not be answered.
     */
    fun getHistoryForSensorBlocking(
        sensorSerial: String,
        startTimeMs: Long,
        isMmol: Boolean,
    ): List<GlucosePoint>?
}
