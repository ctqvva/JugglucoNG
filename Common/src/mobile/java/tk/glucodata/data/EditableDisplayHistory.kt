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

    // Throw from inside Room's transaction so a superseded projection cannot
    // leave a partially revised presentation or coverage behind.
    private class SupersededPrimaryProjection : RuntimeException()

    private fun isSelectedPrimary(primary: String): Boolean =
        SensorIdentity.matches(MultiSensorSelection.selectedOrder().firstOrNull(), primary)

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
                if (primary != null && !isSelectedPrimary(primary)) return@withContext
                val revision = CalibrationManager.revision.value
                val selectionRevision = MultiSensorSelection.revision.value
                val mode = primary?.let { CurrentDisplaySource.resolveViewModeForSensor(it) }
                fun primaryProjectionIsCurrent(): Boolean = primary == null ||
                    (selectionRevision == MultiSensorSelection.revision.value &&
                        isSelectedPrimary(primary) &&
                        mode == CurrentDisplaySource.resolveViewModeForSensor(primary))
                val now = System.currentTimeMillis()
                val grace = ReadingDisplay.sealGraceMs()
                val horizon = now - grace
                val from = horizon - MainSensorOwnership.MAX_SAMPLE_SPAN_MS
                val slots = display.presentationSlots(from, now)
                val records = slots.filter { it.timestamp > horizon && (primary != null || it.hasOwner) }
                if (records.isEmpty()) return@withContext
                val (projections, sources) = resolve(records, primary, mode, affected, now)
                if (projections.isEmpty()) return@withContext
                beforeCommitForTests?.invoke()
                val applied = try {
                    database.withTransaction {
                        // A replay can change a smoothing neighbour without touching
                        // a single display row. Recheck the exact input windows while
                        // Room excludes writers, keeping the expensive math outside.
                        if (sources.any { !it.unchanged(database.historyDao()) }) return@withTransaction false
                        if (revision != CalibrationManager.revision.value) return@withTransaction false
                        if (!CalibrationManager.shouldFreezeDisplayedValues()) return@withTransaction true
                        // Include the predecessor and the whole editable range in
                        // the check, even when a new presentation extends the range.
                        if (display.presentationSlots(from, now) != slots) return@withTransaction false
                        if (ReadingDisplay.sealGraceMs() != grace) return@withTransaction false
                        // A -> B -> A cannot validate an older projection just
                        // because the selected serial happens to agree again.
                        if (!primaryProjectionIsCurrent()) return@withTransaction false
                        val writes = display.applyPresentation(
                            projections, slots, System.currentTimeMillis(), grace, changePrimary = primary != null,
                        )
                        // Room calls suspend: selection can change even after the
                        // pre-write check. Roll back this entire presentation.
                        if (!primaryProjectionIsCurrent()) throw SupersededPrimaryProjection()
                        Log.i("HistoryRepo", "editable display: primaryChange=${primary != null} " +
                            "matched=${writes.accepted} revised=${writes.revised}")
                        true
                    }
                } catch (_: SupersededPrimaryProjection) {
                    false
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
        mode: Int?,
        affected: (String, Boolean) -> Boolean,
        now: Long,
    ): Pair<List<ReadingDisplay>, List<SourceWindow>> {
        val sources = ArrayList<SourceWindow>()
        val mmol = Applic.unit == 1
        val smoothing = DataSmoothing.graphSmoothingMinutes(Applic.app)
        // Thinning chooses which timestamps to present. The stored keys already
        // made that choice. Reapply it only when selecting a different series.
        val collapse = if (primary == null) 0 else DataSmoothing.graphCollapseMinutes(Applic.app)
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
