package tk.glucodata.data

import tk.glucodata.NotificationChartDrawer
import tk.glucodata.NotificationMultiSensorSource
import tk.glucodata.ui.util.inDisplayUnit
import tk.glucodata.ui.util.toSharedGlucosePoint
import tk.glucodata.GlucosePoint
import tk.glucodata.HistoryReplaceOutcome
import tk.glucodata.HistoryRepositoryBridge
import tk.glucodata.HistoryWriteListener
import tk.glucodata.HistoryWriteOutcome
import tk.glucodata.HistoryOperationCompletion
import tk.glucodata.chart.MainSensorOwnership

/**
 * Phone implementation of [HistoryRepositoryBridge] (plan P1/Q1). Delegates to
 * the static blocking methods on [HistoryRepository]; kept as its own object so
 * the repository class stays untouched.
 */
object MobileHistoryRepositoryBridge : HistoryRepositoryBridge {
    override fun resetBackfillFlag() = HistoryRepository.resetBackfillFlag()

    override fun storeAidexReadingAsync(timestamp: Long, valueMmol: Float, source: Int) =
        HistoryRepository.storeReadingAsync(timestamp, valueMmol, source)

    override fun storeCurrentReadingAsync(
        timestamp: Long,
        valueMgdl: Float,
        rawValueMgdl: Float,
        rate: Float,
        sensorSerial: String,
    ) = HistoryRepository.storeReadingAsync(timestamp, valueMgdl, rawValueMgdl, rate, sensorSerial)

    override fun storeCurrentReadingWithSourceAsync(
        timestamp: Long,
        valueMgdl: Float,
        rawValueMgdl: Float,
        rate: Float,
        sensorSerial: String,
        source: String,
    ) = HistoryRepository.storeReadingWithSourceAsync(
        timestamp,
        valueMgdl,
        rawValueMgdl,
        rate,
        sensorSerial,
        source,
    )

    override fun storeHistoryBatchAsync(
        sensorSerial: String,
        timestamps: LongArray,
        valuesMgdl: FloatArray,
        rawValuesMgdl: FloatArray,
        listener: HistoryWriteListener?,
    ): HistoryWriteOutcome =
        HistoryRepository.storeHistoryBatchAsync(sensorSerial, timestamps, valuesMgdl, rawValuesMgdl, listener)

    override fun storeHistoryBatchWithCompletionAsync(
        sensorSerial: String,
        timestamps: LongArray,
        valuesMgdl: FloatArray,
        rawValuesMgdl: FloatArray,
        completion: HistoryOperationCompletion,
    ) = HistoryRepository.storeHistoryBatchWithCompletionAsync(
        sensorSerial,
        timestamps,
        valuesMgdl,
        rawValuesMgdl,
        completion,
    )

    override fun storeHistoryBatchBlocking(
        sensorSerial: String,
        timestamps: LongArray,
        valuesMgdl: FloatArray,
        rawValuesMgdl: FloatArray,
    ): Boolean = HistoryRepository.storeHistoryBatchBlocking(sensorSerial, timestamps, valuesMgdl, rawValuesMgdl)

    override fun storeMissingHistoryBatchBlocking(
        sensorSerial: String,
        timestamps: LongArray,
        valuesMgdl: FloatArray,
    ): LongArray? = HistoryRepository.storeMissingHistoryBatchBlocking(sensorSerial, timestamps, valuesMgdl)

    override fun storeHistoryBatchWithSourceBlocking(
        sensorSerial: String,
        timestamps: LongArray,
        valuesMgdl: FloatArray,
        rawValuesMgdl: FloatArray,
        source: String,
    ): Boolean = HistoryRepository.storeHistoryBatchWithSourceBlocking(
        sensorSerial,
        timestamps,
        valuesMgdl,
        rawValuesMgdl,
        source,
    )

    override fun replaceHistoryIntervalsBlocking(
        sensorSerial: String,
        timestamps: LongArray,
        valuesMgdl: FloatArray,
        rawValuesMgdl: FloatArray,
        replacedIntervalsMs: List<LongRange>,
    ): HistoryReplaceOutcome = HistoryRepository.replaceHistoryIntervalsBlocking(
        sensorSerial,
        timestamps,
        valuesMgdl,
        rawValuesMgdl,
        replacedIntervalsMs,
    )

    override fun getLatestTimestampForSensorBlocking(sensorSerial: String): Long =
        HistoryRepository.getLatestTimestampForSensorBlocking(sensorSerial)

    override fun getHistoryTimestampsForSensorBlocking(
        sensorSerial: String,
        startTime: Long,
        endTime: Long,
    ): LongArray? = HistoryRepository.getHistoryTimestampsForSensorBlocking(sensorSerial, startTime, endTime)

    override fun getDeletedHistoryTimestampsForSensorBlocking(
        sensorSerial: String,
        startTime: Long,
        endTime: Long,
    ): LongArray = kotlinx.coroutines.runBlocking {
        HistoryRepository().getDeletedHistoryTimestampsForSensor(sensorSerial, startTime, endTime)
    }

    override fun isMinuteDeletedByUserBlocking(sensorSerial: String, timestamp: Long): Boolean? =
        HistoryRepository.isMinuteDeletedByUserBlocking(sensorSerial, timestamp)

    override fun deleteReadingsForSensorAfterBlocking(
        sensorSerial: String,
        timestampExclusive: Long,
    ): Int = HistoryRepository.deleteReadingsForSensorAfterBlocking(sensorSerial, timestampExclusive)

    override fun replaceProvisionalHistoryAsync(
        sensorSerial: String,
        provisionalTimestamps: LongArray,
        correctedTimestamps: LongArray,
        valuesMgdl: FloatArray,
        rawValuesMgdl: FloatArray,
        completion: HistoryOperationCompletion,
    ) = HistoryRepository.replaceProvisionalHistoryAsync(
        sensorSerial,
        provisionalTimestamps,
        correctedTimestamps,
        valuesMgdl,
        rawValuesMgdl,
        completion,
    )

    override fun getMainSensorOwnershipForNotification(startTimeMs: Long): MainSensorOwnership =
        HistoryRepository.getMainSensorOwnershipForNotification(startTimeMs)

    override fun previousChartSeries(startTimeMs: Long, isMmol: Boolean, excluded: List<String>):
        List<NotificationChartDrawer.PeerSeries> {
        // A registered but deselected sensor must not reappear as an archive.
        val skip = excluded.toSet() + PreviousSensors.currentIds() + PreviousSensors.hidden.value
        val rows = HistoryRepository.withoutReleasedSeals(PreviousSensors.notificationHistory.read(startTimeMs, skip))
        return previousSeries(rows.inDisplayUnit(isMmol), excluded).map { series ->
            NotificationChartDrawer.PeerSeries(
                series.sensorId, series.viewMode, series.colorArgb,
                series.points.map { it.toSharedGlucosePoint() },
                NotificationMultiSensorSource.peerHasCalibration(series.sensorId, series.viewMode),
            )
        }
    }

    override fun getHistoryForNotificationForSensor(
        sensorSerial: String,
        startTimeMs: Long,
        isMmol: Boolean,
    ): List<GlucosePoint> = HistoryRepository.getHistoryForNotificationForSensor(sensorSerial, startTimeMs, isMmol)
}
