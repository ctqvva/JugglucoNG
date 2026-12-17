package tk.glucodata

/**
 * Registration seam for [HistoryRepositoryBridge] (plan P1/Q1).
 *
 * Shared/main display and export code used to find `tk.glucodata.data.HistoryRepository`
 * by name. The keep rule was a hand-copy of the reflective names and nothing
 * checked the two agreed; once they did not, and the Ottai driver re-pulled whole
 * histories in silence (713631f9). Explicit registration leaves ordinary
 * interface calls behind.
 *
 * Every method keeps the old reflective failure contract: a failure degrades to
 * the default instead of reaching the shared caller.
 */
object HistoryRepositoryAccess {
    private const val TAG = "HistoryRepoAccess"

    @Volatile
    private var bridge: HistoryRepositoryBridge? = null

    @JvmStatic
    fun register(bridge: HistoryRepositoryBridge) {
        this.bridge = bridge
    }

    /** Registration-completeness check (plan §6 Q1). */
    @JvmStatic
    fun isRegistered(): Boolean = bridge != null

    @JvmStatic
    fun resetBackfillFlag() {
        runCatching { bridge?.resetBackfillFlag() }
            .onFailure { Log.stack(TAG, "resetBackfillFlag failed", it) }
    }

    @JvmStatic
    fun storeAidexReadingAsync(timestamp: Long, valueMmol: Float, source: Int) {
        runCatching { bridge?.storeAidexReadingAsync(timestamp, valueMmol, source) }
            .onFailure { Log.stack(TAG, "storeAidexReadingAsync failed", it) }
    }

    @JvmStatic
    fun storeCurrentReadingAsync(
        timestamp: Long,
        valueMgdl: Float,
        rawValueMgdl: Float,
        rate: Float,
        sensorSerial: String,
    ) {
        runCatching { bridge?.storeCurrentReadingAsync(timestamp, valueMgdl, rawValueMgdl, rate, sensorSerial) }
            .onFailure { Log.stack(TAG, "storeCurrentReadingAsync failed", it) }
    }

    @JvmStatic
    fun storeCurrentReadingWithSourceAsync(
        timestamp: Long,
        valueMgdl: Float,
        rawValueMgdl: Float,
        rate: Float,
        sensorSerial: String,
        source: String,
    ) {
        runCatching {
            bridge?.storeCurrentReadingWithSourceAsync(
                timestamp,
                valueMgdl,
                rawValueMgdl,
                rate,
                sensorSerial,
                source,
            )
        }.onFailure { Log.stack(TAG, "storeCurrentReadingWithSourceAsync failed", it) }
    }

    @JvmStatic
    fun storeHistoryBatchAsync(
        sensorSerial: String,
        timestamps: LongArray,
        valuesMgdl: FloatArray,
        rawValuesMgdl: FloatArray,
        listener: HistoryWriteListener? = null,
    ): HistoryWriteOutcome =
        runCatching {
            bridge?.storeHistoryBatchAsync(sensorSerial, timestamps, valuesMgdl, rawValuesMgdl, listener)
                // The watch registers no bridge: it keeps no Room history to write to.
                ?: HistoryWriteOutcome.SKIPPED
        }.onFailure { Log.stack(TAG, "storeHistoryBatchAsync failed", it) }
            .getOrDefault(HistoryWriteOutcome.FAILED)

    @JvmStatic
    fun storeHistoryBatchWithCompletionAsync(
        sensorSerial: String,
        timestamps: LongArray,
        valuesMgdl: FloatArray,
        rawValuesMgdl: FloatArray,
        completion: HistoryOperationCompletion,
    ) {
        val registered = bridge
        if (registered == null) {
            completion.complete(false)
            return
        }
        runCatching {
            registered.storeHistoryBatchWithCompletionAsync(
                sensorSerial,
                timestamps,
                valuesMgdl,
                rawValuesMgdl,
                completion,
            )
        }.onFailure {
            Log.stack(TAG, "storeHistoryBatchWithCompletionAsync failed", it)
            completion.complete(false)
        }
    }

    @JvmStatic
    fun storeHistoryBatchBlocking(
        sensorSerial: String,
        timestamps: LongArray,
        valuesMgdl: FloatArray,
        rawValuesMgdl: FloatArray,
    ): Boolean =
        runCatching { bridge?.storeHistoryBatchBlocking(sensorSerial, timestamps, valuesMgdl, rawValuesMgdl) }
            .onFailure { Log.stack(TAG, "storeHistoryBatchBlocking failed", it) }
            .getOrNull() ?: false

    @JvmStatic
    fun storeHistoryBatchWithSourceBlocking(
        sensorSerial: String,
        timestamps: LongArray,
        valuesMgdl: FloatArray,
        rawValuesMgdl: FloatArray,
        source: String,
    ): Boolean =
        // No retry without the source on failure: that would store a follower's
        // readings under the sensor default, which the old bridge never did.
        runCatching {
            bridge?.storeHistoryBatchWithSourceBlocking(
                sensorSerial,
                timestamps,
                valuesMgdl,
                rawValuesMgdl,
                source,
            )
        }.onFailure { Log.stack(TAG, "storeHistoryBatchWithSourceBlocking failed", it) }
            .getOrNull() ?: false

    @JvmStatic
    fun replaceHistoryIntervalsBlocking(
        sensorSerial: String,
        timestamps: LongArray,
        valuesMgdl: FloatArray,
        rawValuesMgdl: FloatArray,
        replacedIntervalsMs: List<LongRange>,
    ): HistoryReplaceOutcome =
        runCatching {
            bridge?.replaceHistoryIntervalsBlocking(
                sensorSerial,
                timestamps,
                valuesMgdl,
                rawValuesMgdl,
                replacedIntervalsMs,
            )
        }.onFailure { Log.stack(TAG, "replaceHistoryIntervalsBlocking failed", it) }
            .getOrNull() ?: HistoryReplaceOutcome.FAILED

    @JvmStatic
    fun getLatestTimestampForSensorBlocking(sensorSerial: String): Long =
        runCatching { bridge?.getLatestTimestampForSensorBlocking(sensorSerial) }
            .onFailure { Log.stack(TAG, "getLatestTimestampForSensorBlocking failed", it) }
            .getOrNull() ?: 0L

    /**
     * Timestamps already stored, or null when the question could not be asked at
     * all. Callers diff this against what a sensor claims to hold; collapsing
     * "could not ask" into an empty array made the Ottai driver re-pull a whole
     * history on every reconnect (713631f9).
     */
    @JvmStatic
    fun getHistoryTimestampsForSensorOrNull(
        sensorSerial: String,
        startTime: Long,
        endTime: Long,
    ): LongArray? =
        runCatching { bridge?.getHistoryTimestampsForSensorBlocking(sensorSerial, startTime, endTime) }
            .onFailure { Log.stack(TAG, "getHistoryTimestampsForSensorOrNull failed", it) }
            .getOrNull()

    @JvmStatic
    fun getHistoryTimestampsForSensor(
        sensorSerial: String,
        startTime: Long,
        endTime: Long,
    ): LongArray = getHistoryTimestampsForSensorOrNull(sensorSerial, startTime, endTime) ?: LongArray(0)

    fun storeMissingHistoryBatchBlocking(
        sensorSerial: String,
        timestamps: LongArray,
        valuesMgdl: FloatArray,
    ): LongArray? =
        runCatching { bridge?.storeMissingHistoryBatchBlocking(sensorSerial, timestamps, valuesMgdl) }
            .onFailure { Log.stack(TAG, "storeMissingHistoryBatchBlocking failed", it) }
            .getOrNull()

    fun getDeletedHistoryTimestampsForSensorOrNull(
        sensorSerial: String,
        startTime: Long,
        endTime: Long,
    ): LongArray? =
        runCatching { bridge?.getDeletedHistoryTimestampsForSensorBlocking(sensorSerial, startTime, endTime) }
            .onFailure { Log.stack(TAG, "getDeletedHistoryTimestampsForSensorOrNull failed", it) }
            .getOrNull()

    @JvmStatic
    fun isMinuteDeletedByUserOrNull(sensorSerial: String, timestamp: Long): Boolean? =
        runCatching { bridge?.isMinuteDeletedByUserBlocking(sensorSerial, timestamp) }
            .onFailure { Log.stack(TAG, "isMinuteDeletedByUserOrNull failed", it) }
            .getOrNull()

    @JvmStatic
    fun deleteReadingsForSensorAfterBlocking(sensorSerial: String, timestampExclusive: Long): Int =
        runCatching { bridge?.deleteReadingsForSensorAfterBlocking(sensorSerial, timestampExclusive) }
            .onFailure { Log.stack(TAG, "deleteReadingsForSensorAfterBlocking failed", it) }
            .getOrNull() ?: 0

    @JvmStatic
    fun replaceProvisionalHistoryAsync(
        sensorSerial: String,
        provisionalTimestamps: LongArray,
        correctedTimestamps: LongArray,
        valuesMgdl: FloatArray,
        rawValuesMgdl: FloatArray,
        completion: HistoryOperationCompletion,
    ) {
        val registered = bridge
        if (registered == null) {
            completion.complete(false)
            return
        }
        runCatching {
            registered.replaceProvisionalHistoryAsync(
                sensorSerial,
                provisionalTimestamps,
                correctedTimestamps,
                valuesMgdl,
                rawValuesMgdl,
                completion,
            )
        }
            .onFailure {
                Log.stack(TAG, "replaceProvisionalHistoryAsync failed", it)
                completion.complete(false)
            }
    }

    @JvmStatic
    fun getMainSensorOwnership(startTimeMs: Long): tk.glucodata.chart.MainSensorOwnership =
        runCatching { bridge?.getMainSensorOwnershipForNotification(startTimeMs) }
            .onFailure { Log.stack(TAG, "getMainSensorOwnership failed", it) }
            .getOrNull() ?: tk.glucodata.chart.MainSensorOwnership.NONE

    internal fun previousChartSeries(startTimeMs: Long, isMmol: Boolean, excluded: List<String>) =
        runCatching { bridge?.previousChartSeries(startTimeMs, isMmol, excluded) }
            .onFailure { Log.stack(TAG, "Previous sensor chart query failed", it) }
            .getOrNull().orEmpty()

    @JvmStatic
    fun getHistoryForSensor(
        sensorSerial: String?,
        startTimeMs: Long,
        isMmol: Boolean,
    ): List<GlucosePoint>? {
        val resolvedSerial = sensorSerial?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { bridge?.getHistoryForNotificationForSensor(resolvedSerial, startTimeMs, isMmol) }
            .onFailure { Log.stack(TAG, "getHistoryForSensor failed", it) }
            .getOrNull()
    }
}
