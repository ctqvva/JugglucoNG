package tk.glucodata.data

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tk.glucodata.Applic
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.DataSmoothing
import tk.glucodata.GlucoseChartGap
import tk.glucodata.GlucosePoint
import tk.glucodata.Log
import tk.glucodata.MultiSensorSelection
import tk.glucodata.NotificationChartModelSource
import tk.glucodata.SensorIdentity
import tk.glucodata.chart.HistoryChartModelBuilder
import tk.glucodata.chart.MainSensorOwnership
import tk.glucodata.data.calibration.CalibrationManager
import tk.glucodata.ui.util.GlucoseFormatter

/**
 * Changes to a presentation during grace are independent of the viewport.
 * Start from recorded minutes only. Neither a source row nor a calibration
 * creates a presentation. Leave a missing lane or missing source alone.
 */
internal class EditableDisplayHistory(
    private val database: HistoryDatabase,
    private val beforeCommitForTests: (suspend () -> Unit)? = null,
) {
    private val display = database.readingDisplayDao()

    private data class SourceWindow(
        val aliases: List<String>,
        val start: Long,
        val end: Long,
        val readings: List<HistoryReading>,
    ) {
        suspend fun unchanged(dao: HistoryDao) =
            dao.getReadingsBetweenForSensors(aliases, start, end) == readings
    }

    suspend fun recalibrate(affected: (String, Boolean) -> Boolean) =
        refresh(null, affected)

    suspend fun changePrimary(primary: String) = refresh(primary) { _, _ -> true }

    private suspend fun refresh(primary: String?, affected: (String, Boolean) -> Boolean) = withContext(Dispatchers.IO) {
        try {
            if (!CalibrationManager.shouldFreezeDisplayedValues()) return@withContext
            // A concurrent edit can supersede the computation while we read
            // the sources. Re-resolve once against the newer calibration.
            repeat(2) {
                val revision = CalibrationManager.revision.value
                val now = System.currentTimeMillis()
                val records = display.getBetween(now - ReadingDisplay.sealGraceMs() + 1, now)
                if (records.isEmpty()) return@withContext
                val (projections, sources) = resolve(records, primary, affected, now)
                if (projections.isEmpty()) return@withContext
                beforeCommitForTests?.invoke()
                val applied = database.withTransaction {
                    // A replay can change a smoothing neighbour without touching
                    // a single display row. Recheck the exact input windows while
                    // Room excludes writers, keeping the expensive math outside.
                    if (sources.any { !it.unchanged(database.historyDao()) }) return@withTransaction false
                    if (revision != CalibrationManager.revision.value) return@withTransaction false
                    if (!CalibrationManager.shouldFreezeDisplayedValues()) return@withTransaction true
                    if (primary != null && !SensorIdentity.matches(MultiSensorSelection.selectedOrder().firstOrNull(), primary)) {
                        return@withTransaction true
                    }
                    val writtenAt = System.currentTimeMillis()
                    val horizon = writtenAt - ReadingDisplay.sealGraceMs()
                    val current = display.getBetween(records.first().timestamp, records.last().timestamp)
                    // Never overwrite a newer presentation, a released seal or a
                    // driver correction that arrived during the calculation.
                    if (current != records) return@withTransaction false
                    val eligible = projections.filter { it.timestamp > horizon }
                    var revised = 0
                    for (row in eligible) {
                        revised += display.reviseIfUnsealed(
                            row.timestamp, row.sensorSerial, row.displayMgdl, row.viewMode,
                            row.calibrationFingerprint, writtenAt, horizon,
                        )
                    }
                    // A slower primary displaces intervening samples only where
                    // two existing minutes actually switched to its stroke.
                    var displaced = 0
                    if (primary != null && eligible.size >= 2) {
                        val anchors = eligible.associate { it.timestamp to it.sensorSerial }
                        val coverage = MainSensorOwnership(anchors, writtenAt, 0L)
                        val extra = records.filter { it.timestamp > horizon && it.timestamp !in anchors &&
                            coverage.isMainAt(it.sensorSerial, it.timestamp) == false }
                        extra.map { it.timestamp }.chunked(500).forEach {
                            displaced += display.deleteAtMinutes(it, horizon)
                        }
                    }
                    Log.i("HistoryRepo", "editable display: primaryChange=${primary != null} " +
                        "matched=${eligible.size} revised=$revised displaced=$displaced")
                    true
                }
                if (applied) return@withContext
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("HistoryRepo", "Could not refresh editable display minutes: ${e.message}")
        }
    }

    private suspend fun resolve(
        records: List<ReadingDisplay>,
        primary: String?,
        affected: (String, Boolean) -> Boolean,
        now: Long,
    ): Pair<List<ReadingDisplay>, List<SourceWindow>> {
        val sources = ArrayList<SourceWindow>()
        val mmol = Applic.unit == 1
        val smoothing = DataSmoothing.graphSmoothingMinutes(Applic.app)
        // Thinning chooses which timestamps to present. The stored keys already
        // made that choice. Reapply it only when selecting a different series.
        val collapse = if (primary == null) 0 else DataSmoothing.graphCollapseMinutes(Applic.app)
        val mode = primary?.let { CurrentDisplaySource.resolveViewModeForSensor(it) }
        val result = ArrayList<ReadingDisplay>()
        for ((sensor, owned) in records.groupBy { primary ?: it.sensorSerial }) {
            val lanes = owned.groupBy { (mode ?: it.viewMode).let { view -> view == 1 || view == 3 } }
                .filterKeys { affected(sensor, it) }
            if (lanes.isEmpty() || sensor.isBlank()) continue
            val aliases = SensorIdentity.resolveRoomQuerySensorIds(sensor)
            val start = owned.first().timestamp - GlucoseChartGap.THRESHOLD_MS
            val source = database.historyDao().getReadingsBetweenForSensors(aliases, start, now)
            sources += SourceWindow(aliases, start, now, source)
            val points = HistoryDisplayMerge.mergeReadings(source, sensor).map { reading ->
                GlucosePoint(reading.timestamp, GlucoseFormatter.displayFromMgDl(reading.value, mmol),
                    GlucoseFormatter.displayFromMgDl(reading.rawValue, mmol)).also { it.sensorSerial = sensor }
            }
            val byMinute = NotificationChartModelSource.smoothPoints(points, smoothing, collapse)
                .associateBy { ReadingDisplay.minuteOf(it.timestamp) }
            for ((raw, lane) in lanes) {
                val series = CalibrationManager.seriesCalibrator(raw, sensor)
                val calibration = HistoryChartModelBuilder.Calibration { value, time, _, _ -> series?.calibrate(value, time) }
                val fingerprint = CalibrationManager.getIntegratedCalibrationFingerprint(sensor, raw)
                for (record in lane) {
                    val point = byMinute[record.timestamp] ?: continue
                    val value = HistoryChartModelBuilder.resolveValue(point, raw, sensor, calibration) ?: continue
                    if (!value.isFinite()) continue
                    val mgdl = if (mmol) GlucoseFormatter.mmolToMg(value) else value
                    if (primary == null && mgdl == record.displayMgdl) continue
                    result += record.copy(sensorSerial = sensor, viewMode = mode ?: record.viewMode,
                        displayMgdl = mgdl, calibrationFingerprint = fingerprint)
                }
            }
        }
        return result to sources
    }
}
