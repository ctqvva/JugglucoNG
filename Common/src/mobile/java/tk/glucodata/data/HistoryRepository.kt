package tk.glucodata.data

import tk.glucodata.ui.util.toSharedGlucosePoint
import android.content.Context
import android.util.Log
import tk.glucodata.chart.MainSensorOwnership
import androidx.annotation.Keep
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import tk.glucodata.Applic
import tk.glucodata.BatteryTrace
import tk.glucodata.CloneSensorRegistry
import tk.glucodata.GlucoseReadingSource
import tk.glucodata.HistoryReplaceOutcome
import tk.glucodata.HistorySourceProvenance
import tk.glucodata.HistoryWriteListener
import tk.glucodata.HistoryWriteOutcome
import tk.glucodata.HistoryOperationCompletion
import tk.glucodata.Natives
import tk.glucodata.SensorIdentity
import tk.glucodata.UiRefreshBus
import tk.glucodata.XdripBackfill
import tk.glucodata.share.DexcomShareBackfillTrend
import tk.glucodata.share.DexcomShareSettings
import tk.glucodata.share.DexcomShareUploader
import tk.glucodata.share.lumiflex.LumiflexCloudSettings
import tk.glucodata.share.lumiflex.LumiflexCloudUploader
import tk.glucodata.data.calibration.CalibrationManager
import tk.glucodata.ui.GlucosePoint
import tk.glucodata.ui.util.GlucoseFormatter
import tk.glucodata.ui.util.inDisplayUnit
import java.io.File
import java.util.HashMap
import java.util.LinkedHashSet
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Repository for managing the independent glucose history database.
 * Handles:
 * - Storing new readings from the native layer (tagged with sensor serial)
 * - Backfilling ALL existing history from ALL active sensors on first run
 * - Querying history for chart display (per-sensor or all)
 */
class HistoryRepository internal constructor(private val database: HistoryDatabase) {
    @JvmOverloads
    constructor(context: Context = Applic.app) : this(HistoryDatabase.getInstance(context))

    private val dao = database.historyDao()
    private val uncertaintyDao = database.readingUncertaintyDao()
    private val displayDao = database.readingDisplayDao()

    private fun resolveQuerySensorSerials(sensorSerial: String?): List<String> =
        SensorIdentity.resolveRoomQuerySensorIds(sensorSerial)
            .ifEmpty {
                sensorSerial?.trim()?.takeIf { it.isNotEmpty() }?.let(::listOf) ?: emptyList()
            }

    private fun resolveDisplayQuerySensorSerials(sensorSerial: String?): List<String> {
        val resolved = LinkedHashSet<String>()
        resolveQuerySensorSerials(sensorSerial).forEach(resolved::add)
        IMPORTED_HISTORY_SENSOR_SERIALS.forEach(resolved::add)
        return resolved.toList()
    }
    
    companion object {
        private const val TAG = "HistoryRepo"

        // Dashboard history flows can still hold the previous Room snapshot
        // after a calibration change settles. Invalidate those specific seals,
        // never a later presentation at the same minute (even at equal glucose).
        private val releasedAt = java.util.concurrent.ConcurrentHashMap<Long, Long>()

        internal fun withoutReleasedSeals(points: List<GlucosePoint>): List<GlucosePoint> {
            if (releasedAt.isEmpty()) return points
            var result: MutableList<GlucosePoint>? = null
            for ((i, point) in points.withIndex()) {
                if (point.sealedDisplayValue == null ||
                    releasedAt[ReadingDisplay.minuteOf(point.timestamp)] != point.sealedDisplayRecordedAt) continue
                if (result == null) result = points.toMutableList()
                result[i] = point.copy(sealedDisplayValue = null, sealedDisplayViewMode = null, sealedDisplayRecordedAt = 0L)
            }
            return result ?: points
        }

        @Volatile
        private var timestampIndexTracker: HistoryTimestampIndexTracker? = null

        /** The one timestamp index for the database; see [HistoryTimestampIndexTracker]. */
        internal fun timestampIndex(dao: HistoryDao): HistoryTimestampIndexTracker =
            timestampIndexTracker ?: synchronized(this) {
                timestampIndexTracker ?: HistoryTimestampIndexTracker(dao).also { timestampIndexTracker = it }
            }

        /** Drops the shared index, so the next [timestampIndex] call binds to a test's database. */
        @androidx.annotation.VisibleForTesting
        internal fun resetTimestampIndexForTests() {
            synchronized(this) { timestampIndexTracker = null }
        }

        /**
         * Every serial a sensor's rows may be stored under: the id the caller
         * holds, the ids Room queries resolve it to, and the native names the
         * sync wrote with. Order is kept so logs read naturally; blanks and
         * repeats are dropped.
         */
        internal fun historyDeletionTargets(
            serial: String,
            roomQueryIds: List<String>,
            nativeNames: List<String>,
        ): List<String> {
            val targets = LinkedHashSet<String>()
            (listOf(serial) + roomQueryIds + nativeNames)
                .map(String::trim)
                .filter(String::isNotEmpty)
                .forEach(targets::add)
            return targets.toList()
        }
        private const val SENSOR_MINUTE_BUCKET_MS = 60_000L
        private const val NATIVE_BACKFILL_OVERLAP_MS = 6L * 60L * 60L * 1000L
        private const val HISTORY_COVERAGE_TOLERANCE_MS = 5L * 60L * 1000L
        private const val BACKFILL_RETRY_COOLDOWN_MS = 2L * 60L * 1000L
        private const val NATIVE_BACKFILL_INSERT_CHUNK = 1_000
        private const val DELETED_TIMESTAMP_QUERY_CHUNK = 900

        /**
         * How far ahead of the clock a reading may be before it is worth saying so.
         *
         * A sensor's sample can legitimately be dated a few seconds ahead — clocks
         * drift, the driver rounds to the second, the write lands after the sample
         * time it names. A whole minute ahead is not that; it means whatever
         * produced the row is working from a different clock than the phone, and
         * the reading will render under a minute label the user has not reached
         * yet.
         *
         * Kept out of the write path's decisions on purpose: the reading is still
         * stored exactly as given. Inventing or shifting a glucose timestamp to
         * make a label look right would be far worse than a wrong label.
         */
        private const val FUTURE_TIMESTAMP_REPORT_MS = 45_000L
        private val futureTimestampLastReportMs = HashMap<String, Long>()

        private var lastCompositionReportMs = 0L

        /**
         * Reports which sensor each of the newest points came from, once a minute.
         *
         * The dashboard line is merged across sensors, and the chart starts a new
         * segment whenever the sensor changes — so a line that alternates between
         * two sensors minute by minute draws as a row of disconnected fragments,
         * which looks exactly like missing data and is not. This says which of the
         * two is happening without needing a guess: if the tail is one serial, the
         * gaps are real dropouts; if it alternates, they are seams.
         */
        @JvmStatic
        fun reportRecentSensorComposition(points: List<GlucosePoint>) {
            if (points.isEmpty()) return
            val nowMs = System.currentTimeMillis()
            synchronized(futureTimestampLastReportMs) {
                if ((nowMs - lastCompositionReportMs) < 60_000L) return
                lastCompositionReportMs = nowMs
            }
            val tail = points.takeLast(12)
            val runs = StringBuilder()
            var currentSerial: String? = null
            var runLength = 0
            fun flush() {
                if (runLength > 0) runs.append(currentSerial ?: "null").append('x').append(runLength).append(' ')
            }
            tail.forEach { point ->
                if (point.sensorSerial != currentSerial) {
                    flush()
                    currentSerial = point.sensorSerial
                    runLength = 0
                }
                runLength++
            }
            flush()
            val newest = tail.last()
            Log.i(
                TAG,
                "dashboard tail: total=${points.size} newest=${formatMinute(newest.timestamp)} " +
                    "(${newest.timestamp}, serial=${newest.sensorSerial}) clock=${formatMinute(nowMs)} " +
                    "runs=[${runs.toString().trim()}]"
            )
        }

        /**
         * Reports a reading dated meaningfully ahead of the phone's clock, at most
         * once a minute per sensor, naming who wrote it.
         */
        @JvmStatic
        fun reportIfFutureTimestamp(sensorSerial: String, timestamp: Long, writer: String) {
            val nowMs = System.currentTimeMillis()
            val aheadMs = timestamp - nowMs
            if (aheadMs < FUTURE_TIMESTAMP_REPORT_MS) return
            synchronized(futureTimestampLastReportMs) {
                val last = futureTimestampLastReportMs[sensorSerial] ?: 0L
                if ((nowMs - last) < 60_000L) return
                futureTimestampLastReportMs[sensorSerial] = nowMs
            }
            Log.w(
                TAG,
                "future reading: sensor=$sensorSerial writer=$writer " +
                    "stamped=$timestamp now=$nowMs ahead=${aheadMs}ms " +
                    "(row will show as ${formatMinute(timestamp)} while the clock reads ${formatMinute(nowMs)})"
            )
        }

        const val IMPORTED_SENSOR_SERIAL = "__imported_csv__"
        private val IMPORTED_HISTORY_SENSOR_SERIALS = listOf(
            IMPORTED_SENSOR_SERIAL,
            "imported",
            "unknown"
        )

        /** A row no sensor owns: imported, or stored before the serial was known. */
        fun isImportedHistorySerial(serial: String): Boolean = serial in IMPORTED_HISTORY_SENSOR_SERIALS

        /**
         * "HH:mm" for a reading's time string, which exactly one place reads —
         * the chart tooltip — and which is produced for every reading on every
         * emission. See [tk.glucodata.MinuteTimeFormat] for why it is a table
         * keyed by local minute of the day rather than a cache keyed by minute.
         */
        private fun formatMinute(timestamp: Long): String = tk.glucodata.MinuteTimeFormat.format(timestamp)
        private val backfillLock = ReentrantLock()
        private val backfillFinished = backfillLock.newCondition()
        private val backfilledSensorStartMs = HashMap<String, Long>()
        private val backfillInProgressStartMs = HashMap<String, Long>()
        private val backfillAttemptStartMs = HashMap<String, Long>()
        private val backfillAttemptWallMs = HashMap<String, Long>()
        
        /**
         * Reset per-sensor backfill tracking so [ensureBackfilled] re-checks native
         * history on the next subscription. Used when a vendor/driver history import
         * completes after an earlier empty native snapshot.
         */
        @JvmStatic
        fun resetBackfillFlag() {
            backfillLock.withLock {
                backfilledSensorStartMs.clear()
                backfillInProgressStartMs.clear()
                backfillAttemptStartMs.clear()
                backfillAttemptWallMs.clear()
                backfillFinished.signalAll()
            }
            Log.d(TAG, "backfill sensor tracking reset — ensureBackfilled() will re-run")
        }
        
        /**
         * Blocking version of getHistory for Java access.
         * This runs the suspend function on a blocking coroutine.
         * Should be called from a background thread.
         */
        @JvmStatic
        fun getHistoryBlocking(startTime: Long, isMmol: Boolean): List<GlucosePoint> {
            return kotlinx.coroutines.runBlocking {
                HistoryRepository()
                    .getDisplayHistory(SensorIdentity.resolveMainSensor(), startTime)
                    .inDisplayUnit(isMmol)
            }
        }
        
        const val HISTORY_SOURCE_NATIVE = 1
        const val GLUCODATA_SOURCE_AIDEX = 4
        
        @JvmStatic
        fun storeReadingAsync(timestamp: Long, valueMmol: Float, source: Int) {
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val valueMgDl = GlucoseFormatter.mmolToMg(valueMmol)
                    // Use main sensor serial for source tagging
                    val serial = SensorIdentity.resolveMainSensor() ?: Natives.lastsensorname() ?: "unknown"
                    HistoryRepository().storeReading(
                        timestamp = timestamp,
                        value = valueMgDl,
                        rawValue = valueMgDl,
                        rate = 0f,
                        sensorSerial = serial
                    )
                    Log.d(TAG, "Stored reading: $valueMgDl mg/dL from source $source [$serial]")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to store reading", e)
                }
            }
        }

        /**
         * Blocking bridge for main/shared code that needs the persisted tail for one sensor.
         * Used by HistorySyncAccess from non-suspending Java/main paths.
         */
        @JvmStatic
        fun getLatestTimestampForSensorBlocking(sensorSerial: String): Long {
            val resolvedSerial = sensorSerial.takeIf { it.isNotBlank() }
                ?: return 0L
            return kotlinx.coroutines.runBlocking {
                HistoryRepository().getLatestTimestampForSensor(resolvedSerial)
            }
        }

        /**
         * Resolved by name from [tk.glucodata.HistorySyncAccess], so the name must survive R8.
         * The manual keep list in proguard-rules.my did not cover this one: in every minified
         * build the lookup threw, the bridge answered "no rows", and the Ottai driver read that
         * as "nothing stored" and re-pulled the sensor's entire history on every reconnect.
         * @Keep pins it at the declaration, where it cannot drift away from the caller.
         */
        @Keep
        @JvmStatic
        fun getHistoryTimestampsForSensorBlocking(
            sensorSerial: String,
            startTime: Long,
            endTime: Long
        ): LongArray? {
            val resolvedSerial = sensorSerial.takeIf { it.isNotBlank() }
                ?: return LongArray(0)
            if (endTime < startTime) return LongArray(0)
            // null propagates "the query failed" all the way to the caller; an empty array here
            // means the store really holds nothing for this window.
            return kotlinx.coroutines.runBlocking {
                HistoryRepository()
                    .getHistoryTimestampsForSensorOrNull(resolvedSerial, startTime, endTime)
                    ?.toLongArray()
            }
        }

        /** See [tk.glucodata.HistoryRepositoryBridge.isMinuteDeletedByUserBlocking]. */
        fun isMinuteDeletedByUserBlocking(sensorSerial: String, timestamp: Long): Boolean? =
            kotlinx.coroutines.runBlocking { HistoryRepository().isMinuteDeletedByUser(sensorSerial, timestamp) }

        /** Resolved by name from [tk.glucodata.HistorySyncAccess] — see [getHistoryTimestampsForSensorBlocking]. */
        @Keep
        @JvmStatic
        fun deleteReadingsForSensorAfterBlocking(sensorSerial: String, timestampExclusive: Long): Int {
            val resolvedSerial = sensorSerial.takeIf { it.isNotBlank() }
                ?: return 0
            if (timestampExclusive <= 0L) return 0
            return kotlinx.coroutines.runBlocking {
                HistoryRepository().deleteReadingsForSensorAfter(resolvedSerial, timestampExclusive)
            }
        }

        /**
         * Blocking version for Notify.java that returns tk.glucodata.GlucosePoint.
         * Filters by main sensor serial.
         */
        @JvmStatic
        fun getHistoryForNotification(startTime: Long, isMmol: Boolean): List<tk.glucodata.GlucosePoint> {
            return kotlinx.coroutines.runBlocking {
                val serial = SensorIdentity.resolveMainSensor() ?: ""
                val repo = HistoryRepository()
                val uiPoints = if (serial.isNotEmpty()) {
                    repo.getHistoryForDisplaySensor(serial, startTime)
                } else {
                    Log.w(TAG, "getHistoryForNotification: no main sensor serial, returning empty list")
                    emptyList()
                }
                uiPoints.inDisplayUnit(isMmol).map { p ->
                    p.toSharedGlucosePoint()
                }
            }
        }

        /**
         * Blocking version for shared/main code that needs the same Room-backed
         * history for a specific sensor as the dashboard rows.
         */
        @JvmStatic
        fun getHistoryForNotificationForSensor(
            sensorSerial: String?,
            startTime: Long,
            isMmol: Boolean
        ): List<tk.glucodata.GlucosePoint> {
            return kotlinx.coroutines.runBlocking {
                val serial = SensorIdentity.resolveAppSensorId(sensorSerial)
                    ?: SensorIdentity.resolveMainSensor()
                    ?: ""
                if (serial.isEmpty()) {
                    Log.w(TAG, "getHistoryForNotificationForSensor: no sensor serial, returning empty list")
                    return@runBlocking emptyList()
                }
                HistoryRepository()
                    .getHistoryForDisplaySensor(serial, startTime)
                    .inDisplayUnit(isMmol)
                    .map { p ->
                        p.toSharedGlucosePoint()
                    }
            }
        }
        
        /**
         * Blocking ownership for shared/main renderers, so the notification
         * resolves who is main at each minute from the same record the
         * dashboard does rather than approximating it.
         */
        @Keep
        @JvmStatic
        fun getMainSensorOwnershipForNotification(startTime: Long): MainSensorOwnership {
            return kotlinx.coroutines.runBlocking {
                runCatching { HistoryRepository().mainSensorOwnership(startTime = startTime) }
                    .getOrDefault(MainSensorOwnership.NONE)
            }
        }

        /**
         * Blocking version for Notify.java returning raw mg/dL.
         * Filters by main sensor serial.
         */
        @JvmStatic
        fun getHistoryRawForNotification(startTime: Long): List<tk.glucodata.GlucosePoint> {
            return kotlinx.coroutines.runBlocking {
                val serial = SensorIdentity.resolveMainSensor() ?: ""
                val repo = HistoryRepository()
                val uiPoints = if (serial.isNotEmpty()) {
                    repo.getHistoryForDisplaySensor(serial, startTime)
                } else {
                    Log.w(TAG, "getHistoryRawForNotification: no main sensor serial, returning empty list")
                    emptyList()
                }
                uiPoints.map { p ->
                    p.toSharedGlucosePoint()
                }
            }
        }

        private val historyBatchScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
        )

        /** Preference setters can run on the UI thread. Use the existing history IO scope. */
        internal fun refreshEditableCalibration(sensor: String? = null, raw: Boolean? = null) {
            historyBatchScope.launch {
                val app = Applic.app ?: return@launch
                if (!CalibrationManager.shouldFreezeDisplayedValues() || !CalibrationManager.isCalibrationStateLoaded()) return@launch
                val points = CalibrationManager.calibrations.value
                if (points.isEmpty()) return@launch
                EditableDisplayHistory(HistoryDatabase.getInstance(app)).recalibrate { owner, lane ->
                    (raw == null || raw == lane) &&
                        (sensor == null || CalibrationManager.calibrationMatchesSensor(sensor, owner)) &&
                        !tk.glucodata.drivers.ManagedSensorRuntime.integratesUserCalibration(owner, lane) &&
                        points.any { CalibrationManager.matchesMode(it, lane) &&
                            CalibrationManager.calibrationMatchesSensor(it.sensorId, owner) }
                }
            }
        }

        /** Watch commands arrive on the message receiver, outside the UI's coroutine. */
        internal fun requestPrimaryChange(sensor: String) {
            historyBatchScope.launch { primaryChanged(sensor) }
        }

        /** Only explicit primary changes can reassign off-screen minutes. */
        internal suspend fun primaryChanged(sensor: String) {
            EditableDisplayHistory(HistoryDatabase.getInstance(Applic.app)).changePrimary(sensor)
        }

        /** Every asynchronous batch write; the direct writes below keep their order with it. */
        internal val batchWriter: HistoryBatchWriter by lazy {
            HistoryBatchWriter(
                scope = historyBatchScope,
                openJournal = {
                    // Not backed up: readings a restored phone never took are not pending on it.
                    Applic.app?.noBackupFilesDir?.let { HistoryBatchJournal(File(it, "pending_history.log")) }
                },
                store = { sensorSerial, readings ->
                    HistoryRepository().writeBuckets(sensorSerial, readings, SENSOR_MINUTE_BUCKET_MS)
                },
                onStored = { stored ->
                    HistoryRepository().afterBucketsStored(stored.rows)
                    UiRefreshBus.requestDataRefresh()
                },
            )
        }

        /** Writes what an earlier process accepted but did not get to store. */
        @JvmStatic
        fun resumePendingHistoryWrites() {
            historyBatchScope.launch { batchWriter.resume() }
        }

        /**
         * Runs [clear], which empties the readings, so that batches accepted before it do not
         * bring readings back: they are written first, to be cleared and tombstoned with the
         * rest. [clear] is given what still could not be written, to tombstone it as well, and
         * once it has succeeded that is dropped. Nothing is dropped if [clear] fails.
         *
         * Not inside a transaction: [clear] opens its own, after the queued writes are held.
         */
        suspend fun <T> clearingPendingWrites(clear: suspend (unwritten: List<HistoryReading>) -> T): T {
            val ticket = batchWriter.ticket()
            batchWriter.flushPending()
            return batchWriter.exclusive {
                clear(batchWriter.waiting(ticket)).also { batchWriter.discard(sensorSerials = null, ticket = ticket) }
            }
        }

        /**
         * Async helper for Java callers (e.g. AiDexProbe) to store readings without blocking.
         * Launches a coroutine in IO scope.
         */
        @JvmStatic
        fun storeReadingAsync(timestamp: Long, value: Float, rawValue: Float, rate: Float) {
            val writeTicket = batchWriter.ticket()
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                HistoryRepository().storeReading(timestamp, value, rawValue, rate, writeTicket = writeTicket)
            }
        }

        /**
         * Async helper that includes sensor serial. Preferred over the 4-arg variant.
         */
        @JvmStatic
        fun storeReadingAsync(timestamp: Long, value: Float, rawValue: Float, rate: Float, sensorSerial: String) {
            val writeTicket = batchWriter.ticket()
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                HistoryRepository().storeReading(
                    timestamp, value, rawValue, rate, sensorSerial, writeTicket = writeTicket,
                )
            }
        }

        @JvmStatic
        fun storeReadingWithSourceAsync(
            timestamp: Long,
            value: Float,
            rawValue: Float,
            rate: Float,
            sensorSerial: String,
            source: String
        ) {
            val writeTicket = batchWriter.ticket()
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                HistoryRepository().storeReading(timestamp, value, rawValue, rate, sensorSerial, source, writeTicket)
            }
        }

        @JvmStatic
        @JvmOverloads
        fun storeHistoryBatchAsync(
            sensorSerial: String,
            timestamps: LongArray,
            values: FloatArray,
            rawValues: FloatArray,
            listener: HistoryWriteListener? = null,
        ): HistoryWriteOutcome = storeHistoryBatchWithSourceAsync(
            sensorSerial,
            timestamps,
            values,
            rawValues,
            GlucoseReadingSource.SENSOR,
            listener,
        )

        /**
         * Store one history payload without the coalescing delay and signal only after its Room
         * transaction has finished. Drivers use this when a follow-up native reconciliation must
         * observe the rows just accepted from BLE.
         */
        @JvmStatic
        fun storeHistoryBatchWithCompletionAsync(
            sensorSerial: String,
            timestamps: LongArray,
            values: FloatArray,
            rawValues: FloatArray,
            completion: HistoryOperationCompletion,
        ) {
            historyBatchScope.launch {
                val stored = runCatching {
                    storeHistoryBatchWithSourceBlocking(
                        sensorSerial,
                        timestamps,
                        values,
                        rawValues,
                        GlucoseReadingSource.SENSOR,
                    )
                }.getOrDefault(false)
                completion.complete(stored)
            }
        }

        @JvmStatic
        fun replaceProvisionalHistoryAsync(
            sensorSerial: String,
            provisionalTimestamps: LongArray,
            correctedTimestamps: LongArray,
            values: FloatArray,
            rawValues: FloatArray,
            completion: HistoryOperationCompletion,
        ) {
            historyBatchScope.launch {
                val stored = runCatching {
                    HistoryRepository().replaceProvisionalHistory(
                        sensorSerial,
                        provisionalTimestamps,
                        correctedTimestamps,
                        values,
                        rawValues,
                    )
                }.getOrDefault(false)
                completion.complete(stored)
            }
        }

        @JvmStatic
        fun storeHistoryBatchWithSourceAsync(
            sensorSerial: String,
            timestamps: LongArray,
            values: FloatArray,
            rawValues: FloatArray,
            source: String,
            listener: HistoryWriteListener? = null,
        ): HistoryWriteOutcome {
            val roomSerial = SensorIdentity.resolveRoomStorageSensorId(sensorSerial) ?: sensorSerial
            if (roomSerial.isBlank()) return HistoryWriteOutcome.FAILED
            if (timestamps.isEmpty()) return HistoryWriteOutcome.SKIPPED
            if (timestamps.size != values.size || timestamps.size != rawValues.size) {
                Log.w(
                    TAG,
                    "storeHistoryBatchAsync rejected mismatched arrays for $roomSerial " +
                        "(timestamps=${timestamps.size}, values=${values.size}, raw=${rawValues.size})"
                )
                return HistoryWriteOutcome.FAILED
            }

            val readings = ArrayList<HistoryReading>(timestamps.size)
            for (index in timestamps.indices) {
                val timestamp = timestamps[index]
                val value = values[index]
                val rawValue = rawValues[index]
                if (timestamp <= 0L) continue
                if ((!value.isFinite() || value <= 0f) && (!rawValue.isFinite() || rawValue <= 0f)) continue
                readings.add(
                    HistoryReading(
                        timestamp = timestamp,
                        sensorSerial = roomSerial,
                        value = if (value.isFinite()) value else 0f,
                        rawValue = if (rawValue.isFinite()) rawValue else 0f,
                        rate = null,
                        source = source,
                    )
                )
            }
            return batchWriter.submit(roomSerial, readings, listener)
        }

        /** Resolved by name from [tk.glucodata.HistorySyncAccess] — see [getHistoryTimestampsForSensorBlocking]. */
        @Keep
        @JvmStatic
        fun storeHistoryBatchBlocking(
            sensorSerial: String,
            timestamps: LongArray,
            values: FloatArray,
            rawValues: FloatArray
        ): Boolean = storeHistoryBatchWithSourceBlocking(
            sensorSerial,
            timestamps,
            values,
            rawValues,
            GlucoseReadingSource.SENSOR,
        )

        @Keep
        @JvmStatic
        fun storeHistoryBatchWithSourceBlocking(
            sensorSerial: String,
            timestamps: LongArray,
            values: FloatArray,
            rawValues: FloatArray,
            source: String
        ): Boolean =
            // Rows the user deleted stay deleted: a batch made only of them
            // has nothing to store, and its caller has nothing to retry.
            storeHistoryBatch(sensorSerial, timestamps, values, rawValues, source, emptyList()) !=
                BucketReplaceOutcome.FAILED

        /** See [tk.glucodata.HistoryRepositoryBridge.replaceHistoryIntervalsBlocking]. */
        fun replaceHistoryIntervalsBlocking(
            sensorSerial: String,
            timestamps: LongArray,
            values: FloatArray,
            rawValues: FloatArray,
            replacedIntervalsMs: List<LongRange>,
        ): HistoryReplaceOutcome = when (
            storeHistoryBatch(
                sensorSerial,
                timestamps,
                values,
                rawValues,
                GlucoseReadingSource.SENSOR,
                replacedIntervalsMs,
            )
        ) {
            BucketReplaceOutcome.STORED -> HistoryReplaceOutcome.REPLACED
            BucketReplaceOutcome.NOTHING_TO_STORE -> HistoryReplaceOutcome.NOTHING_TO_STORE
            BucketReplaceOutcome.FAILED -> HistoryReplaceOutcome.FAILED
        }

        fun storeMissingHistoryBatchBlocking(
            sensorSerial: String,
            timestamps: LongArray,
            valuesMgdl: FloatArray,
        ): LongArray? {
            var stored = LongArray(0)
            val outcome = storeHistoryBatch(
                sensorSerial, timestamps, valuesMgdl, FloatArray(timestamps.size),
                GlucoseReadingSource.SENSOR, emptyList(), preserveExistingBuckets = true,
                onStored = { readings -> stored = readings.map(HistoryReading::timestamp).toLongArray() },
            )
            return stored.takeUnless { outcome == BucketReplaceOutcome.FAILED }
        }

        private fun storeHistoryBatch(
            sensorSerial: String,
            timestamps: LongArray,
            values: FloatArray,
            rawValues: FloatArray,
            source: String,
            replacedIntervalsMs: List<LongRange>,
            preserveExistingBuckets: Boolean = false,
            onStored: (List<HistoryReading>) -> Unit = {},
        ): BucketReplaceOutcome {
            val roomSerial = SensorIdentity.resolveRoomStorageSensorId(sensorSerial) ?: sensorSerial
            if (roomSerial.isBlank()) return BucketReplaceOutcome.FAILED
            if (timestamps.isEmpty()) return BucketReplaceOutcome.NOTHING_TO_STORE
            if (timestamps.size != values.size || timestamps.size != rawValues.size) {
                Log.w(
                    TAG,
                    "storeHistoryBatchBlocking rejected mismatched arrays for $roomSerial " +
                        "(timestamps=${timestamps.size}, values=${values.size}, raw=${rawValues.size})"
                )
                return BucketReplaceOutcome.FAILED
            }

            return try {
                kotlinx.coroutines.runBlocking {
                    val readings = ArrayList<HistoryReading>(timestamps.size)
                    for (index in timestamps.indices) {
                        val timestamp = timestamps[index]
                        val value = values[index]
                        val rawValue = rawValues[index]
                        if (timestamp <= 0L) continue
                        if ((!value.isFinite() || value <= 0f) && (!rawValue.isFinite() || rawValue <= 0f)) continue
                        readings.add(
                            HistoryReading(
                                timestamp = timestamp,
                                sensorSerial = roomSerial,
                                value = if (value.isFinite()) value else 0f,
                                rawValue = if (rawValue.isFinite()) rawValue else 0f,
                                rate = null,
                                source = source,
                            )
                        )
                    }
                    val repository = HistoryRepository()
                    val outcome = repository.replaceSensorBuckets(
                        sensorSerial = roomSerial,
                        readings = readings,
                        bucketDurationMs = SENSOR_MINUTE_BUCKET_MS,
                        replacedIntervalsMs = replacedIntervalsMs,
                        preserveExistingBuckets = preserveExistingBuckets,
                        onStored = onStored,
                        invalidateAutoDisplayRecords = runCatching {
                            tk.glucodata.drivers.ManagedSensorRuntime.integratesUserCalibration(sensorSerial, false) ||
                                tk.glucodata.drivers.ManagedSensorRuntime.rewritesAutoHistory(sensorSerial)
                        }.getOrDefault(false),
                        invalidateRawDisplayRecords = runCatching {
                            tk.glucodata.drivers.ManagedSensorRuntime.integratesUserCalibration(sensorSerial, true)
                        }.getOrDefault(false),
                    )
                    if (outcome == BucketReplaceOutcome.STORED) UiRefreshBus.requestDataRefresh()
                    outcome
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed storing blocking history batch for $roomSerial", e)
                BucketReplaceOutcome.FAILED
            }
        }
    }
    
    /**
     * Store a new glucose reading in the history database.
     * Values should be in mg/dL (will be converted on display).
     * Uses main sensor serial if none specified.
     */
    suspend fun storeReading(
        timestamp: Long,
        value: Float,
        rawValue: Float,
        rate: Float,
        sensorSerial: String? = null,
        source: String = GlucoseReadingSource.SENSOR,
        writeTicket: Long = batchWriter.ticket(),
    ) {
        // Don't store invalid readings
        if (value <= 0 && rawValue <= 0) return
        
        val rawSerial = sensorSerial
            ?: SensorIdentity.resolveMainSensor()
            ?: Natives.lastsensorname()
            ?: "unknown"
        val serial = SensorIdentity.resolveRoomStorageSensorId(rawSerial) ?: rawSerial
        // The sensor's own numbers, stored as measured. A calibrated projection
        // used to be written into `value` here, which made the stored reading a
        // function of whatever calibration happened to be configured at the
        // moment it arrived; the projection is now recorded beside it instead.
        val reading = HistoryReading(
            timestamp = timestamp,
            sensorSerial = serial,
            value = value,
            rawValue = rawValue,
            rate = rate,
            source = source,
        )
        reportIfFutureTimestamp(serial, timestamp, writer = "storeReading")
        withContext(Dispatchers.IO) {
            try {
                batchWriter.exclusive {
                    // A direct live write can wait behind removal without entering the batch queue.
                    if (dao.isReadingDeleted(serial, timestamp) > 0) {
                        Log.d(TAG, "Skipped tombstoned reading for $serial at $timestamp")
                        return@exclusive
                    }
                    database.withTransaction {
                        val bucketStart = (timestamp / SENSOR_MINUTE_BUCKET_MS) * SENSOR_MINUTE_BUCKET_MS
                        val existing = dao.getSensorReadingsInTimeRange(
                            sensorSerial = serial,
                            startTimeInclusive = bucketStart,
                            endTimeExclusive = bucketStart + SENSOR_MINUTE_BUCKET_MS,
                        ).firstOrNull { it.timestamp == timestamp }
                        deleteSensorRowsInBucketRanges(
                            sensorSerial = serial,
                            bucketDurationMs = SENSOR_MINUTE_BUCKET_MS,
                            bucketRanges = listOf(
                                HistoryBucketReplacement.BucketRange(
                                    firstBucketId = timestamp / SENSOR_MINUTE_BUCKET_MS,
                                    lastBucketId = timestamp / SENSOR_MINUTE_BUCKET_MS
                                )
                            )
                        )
                        dao.insert(
                            reading.copy(
                                source = HistorySourceProvenance.stableSource(existing?.source, reading.source),
                                firstStoredAt = HistorySourceProvenance.stableFirstStoredAt(
                                    existing?.firstStoredAt,
                                    reading.firstStoredAt,
                                ),
                            )
                        )
                    }
                    batchWriter.supersede(serial, listOf(timestamp), writeTicket, retainedOnly = true)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error storing reading", e)
            }
        }
    }

    private fun resolveSensorViewMode(sensorSerial: String): Int {
        return try {
            val snapshot = Natives.getSensorUiSnapshot(sensorSerial)
            if (snapshot != null && snapshot.size >= 2) snapshot[1].toInt() else 0
        } catch (_: Throwable) {
            0
        }
    }


    /**
     * Hands a stored batch to every exchange output that needs history: the xDrip broadcast, so
     * readings missed live still reach AAPS, and Dexcom Share, so a disconnect does not leave a
     * hole in the shared stream.
     */
    private fun forwardBackfillToExchanges(readings: List<HistoryReading>) {
        readings.groupBy(HistoryReading::sensorSerial).forEach { (serial, rows) ->
            val backfillRows = rows.map {
                XdripBackfill.Row(it.timestamp, it.value, it.rawValue, it.rate, it.firstStoredAt)
            }
            XdripBackfill.onHistoryStored(serial, backfillRows)
            // Resolving a row to the value a live send would carry costs a native snapshot,
            // smoothing and calibration per row, so it is skipped for the many users who never
            // switch Share on. The uploader checks the same flag again before it sends anything.
            val app = Applic.app
            if (app != null && DexcomShareSettings.isEnabled(app)) {
                DexcomShareUploader.onHistoryStored(
                    serial,
                    dexcomRows(backfillRows, XdripBackfill.displayedRows(serial, backfillRows)),
                )
            }
            if (app != null && LumiflexCloudSettings.isEnabled(app)) {
                LumiflexCloudUploader.onHistoryStored(
                    serial,
                    lumiflexRows(serial, backfillRows, XdripBackfill.displayedRows(serial, backfillRows)),
                )
            }
        }
    }

    /** The rows Dexcom Share should hear about, each with its trend ([DexcomShareBackfillTrend]). */
    private fun dexcomRows(
        rows: List<XdripBackfill.Row>,
        displayed: List<XdripBackfill.DisplayedRow>,
    ): List<DexcomShareUploader.Row> {
        val rateByTime = rows.associate { it.timeMs to it.rate }
        return DexcomShareBackfillTrend.rows(
            displayed.map { DexcomShareBackfillTrend.Source(it.timeMs, it.mgdl, rateByTime[it.timeMs]) },
        )
    }

    /** The rows the Lumiflex cloud should hear about. */
    private fun lumiflexRows(
        serial: String,
        rows: List<XdripBackfill.Row>,
        displayed: List<XdripBackfill.DisplayedRow>,
    ): List<LumiflexCloudUploader.Row> {
        val rateByTime = rows.associate { it.timeMs to it.rate }
        return displayed.map { r ->
            LumiflexCloudUploader.Row(serial, r.timeMs, r.mgdl, (rateByTime[r.timeMs] ?: 0.0).toInt())
        }
    }

    /**
     * Store multiple readings at once (used for backfill).
     * Readings must already have sensorSerial set.
     */
    suspend fun storeReadings(readings: List<HistoryReading>) {
        if (readings.isEmpty()) return
        
        withContext(Dispatchers.IO) {
            try {
                val filteredReadings = filterDeletedReadings(readings)
                if (filteredReadings.isEmpty()) {
                    Log.d(TAG, "Skipped ${readings.size} tombstoned readings")
                    return@withContext
                }
                filteredReadings.maxByOrNull { it.timestamp }?.let { newest ->
                    reportIfFutureTimestamp(newest.sensorSerial, newest.timestamp, writer = "storeReadings")
                }
                // With their stored provenance: the backfill tells live rows from late ones by it.
                var earliestReleasedMinuteMs = Long.MAX_VALUE
                val storedReadings = database.withTransaction {
                    val existingByKey = HashMap<Pair<String, Long>, HistoryReading>()
                    filteredReadings.groupBy(HistoryReading::sensorSerial).forEach { (serial, rows) ->
                        rows.map(HistoryReading::timestamp).distinct().chunked(DELETED_TIMESTAMP_QUERY_CHUNK)
                            .forEach { timestamps ->
                                dao.getSensorReadingsAtTimestamps(serial, timestamps).forEach { existing ->
                                    existingByKey[serial to existing.timestamp] = existing
                                }
                            }
                    }
                    val readingsWithStableProvenance = filteredReadings.map { incoming ->
                        val existing = existingByKey[incoming.sensorSerial to incoming.timestamp]
                        incoming.copy(
                            source = HistorySourceProvenance.stableSource(existing?.source, incoming.source),
                            firstStoredAt = HistorySourceProvenance.stableFirstStoredAt(
                                existing?.firstStoredAt,
                                incoming.firstStoredAt,
                            ),
                        )
                    }
                    dao.insertAll(readingsWithStableProvenance)
                    readingsWithStableProvenance
                }
                BatteryTrace.bump("room.history.insert_batch", logEvery = 20L, detail = "size=${filteredReadings.size}")
                forwardBackfillToExchanges(storedReadings)
                // Only log small batches (likely genuine new data, not re-syncs)
                if (filteredReadings.size <= 10) {
                    Log.d(TAG, "Stored ${filteredReadings.size} readings")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error storing readings batch", e)
            }
        }
    }

    /**
     * Some history imports provide a canonical timestamp for a coarse sensor bucket
     * after an earlier provisional row was already stored for that same bucket.
     * Replace older rows in those buckets before inserting the canonical batch.
     */
    suspend fun storeReadingsReplacingSensorBuckets(
        sensorSerial: String,
        readings: List<HistoryReading>,
        bucketDurationMs: Long,
        invalidateAutoDisplayRecords: Boolean = false,
        invalidateRawDisplayRecords: Boolean = false,
    ): Boolean = replaceSensorBuckets(
        sensorSerial, readings, bucketDurationMs,
        invalidateAutoDisplayRecords = invalidateAutoDisplayRecords,
        invalidateRawDisplayRecords = invalidateRawDisplayRecords,
    ) == BucketReplaceOutcome.STORED

    enum class BucketReplaceOutcome { STORED, NOTHING_TO_STORE, FAILED }

    /**
     * [storeReadingsReplacingSensorBuckets], telling a failed write apart from an empty or tombstoned batch.
     *
     * For a Libre 1/2 ([historyTimestamps] non-empty) the same transaction voids
     * records drawn from history rows the batch takes off the Stream lane, so a
     * crash in between cannot destroy the rows they are judged against. Those
     * rows are the ones replaced, or [deletedRowsByMinute] when a full resync
     * already deleted them.
     *
     * Inside [replacedIntervalsMs] (inclusive) the batch replaces the sensor's
     * history rather than only its own minutes: the same transaction drops every
     * other row there, so a failed or interrupted write leaves all of them.
     */
    suspend fun replaceSensorBuckets(
        sensorSerial: String,
        readings: List<HistoryReading>,
        bucketDurationMs: Long,
        historyTimestamps: Set<Long> = emptySet(),
        deletedRowsByMinute: Map<Long, HistoryReading>? = null,
        invalidateAutoDisplayRecords: Boolean = false,
        invalidateRawDisplayRecords: Boolean = false,
        replacedIntervalsMs: List<LongRange> = emptyList(),
        preserveExistingBuckets: Boolean = false,
        onStored: (List<HistoryReading>) -> Unit = {},
    ): BucketReplaceOutcome {
        if (sensorSerial.isBlank() || readings.isEmpty()) return BucketReplaceOutcome.NOTHING_TO_STORE
        val ticket = batchWriter.ticket()
        val stored = batchWriter.exclusive {
            writeBuckets(
                sensorSerial, readings, bucketDurationMs,
                historyTimestamps, deletedRowsByMinute,
                invalidateAutoDisplayRecords, invalidateRawDisplayRecords, replacedIntervalsMs,
                preserveExistingBuckets = preserveExistingBuckets,
            ).also { written ->
                batchWriter.supersede(sensorSerial, written.rows.map(HistoryReading::timestamp), ticket)
                if (written.outcome == BucketReplaceOutcome.STORED && replacedIntervalsMs.isNotEmpty()) {
                    // Readings queued before the replacement go the way of the rows it dropped.
                    batchWriter.discard(replacedSerials(sensorSerial), ticket) { waiting ->
                        replacedIntervalsMs.any { waiting.timestamp in it }
                    }
                }
            }
        }
        if (stored.rows.isNotEmpty()) onStored(stored.rows)
        if (stored.refreshDisplay) {
            EditableDisplayHistory(database).recalibrate { owner, raw ->
                (if (raw) invalidateRawDisplayRecords else invalidateAutoDisplayRecords) &&
                    SensorIdentity.matches(owner, sensorSerial)
            }
        }
        afterBucketsStored(stored.rows)
        return stored.outcome
    }

    /** What follows a committed batch. The rows are stored, so a failure here is not a failed write. */
    private suspend fun afterBucketsStored(rows: List<HistoryReading>) {
        if (rows.isEmpty()) return
        withContext(Dispatchers.IO) {
            try {
                forwardBackfillToExchanges(rows)
            } catch (e: Exception) {
                Log.e(TAG, "Error forwarding stored history", e)
            }
        }
    }

    /** Every name [sensorSerial] may have rows or queued readings under. */
    private fun replacedSerials(sensorSerial: String): List<String> =
        (resolveQuerySensorSerials(sensorSerial) + sensorSerial).distinct()

    /** The database half of [replaceSensorBuckets]; the caller holds [HistoryBatchWriter.exclusive]. */
    internal suspend fun writeBuckets(
        sensorSerial: String,
        readings: List<HistoryReading>,
        bucketDurationMs: Long,
        historyTimestamps: Set<Long> = emptySet(),
        deletedRowsByMinute: Map<Long, HistoryReading>? = null,
        invalidateAutoDisplayRecords: Boolean = false,
        invalidateRawDisplayRecords: Boolean = false,
        replacedIntervalsMs: List<LongRange> = emptyList(),
        preserveExistingBuckets: Boolean = false,
    ): HistoryBatchWriter.Stored {
        return withContext(Dispatchers.IO) {
            try {
                val filteredReadings = filterDeletedReadings(readings)
                if (filteredReadings.isEmpty()) {
                    Log.d(TAG, "Skipped bucket replace for $sensorSerial — all readings were tombstoned")
                    return@withContext HistoryBatchWriter.Stored(BucketReplaceOutcome.NOTHING_TO_STORE)
                }
                val collapsedReadings = HistoryBucketReplacement.collapseReadings(
                    readings = filteredReadings,
                    bucketDurationMs = bucketDurationMs,
                )
                if (collapsedReadings.isEmpty()) {
                    return@withContext HistoryBatchWriter.Stored(BucketReplaceOutcome.NOTHING_TO_STORE)
                }
                collapsedReadings.maxByOrNull { it.timestamp }?.let { newest ->
                    reportIfFutureTimestamp(
                        newest.sensorSerial,
                        newest.timestamp,
                        writer = "storeReadingsReplacingSensorBuckets"
                    )
                }
                val plan = HistoryBucketReplacement.planForCollapsedReadings(
                    collapsedReadings = collapsedReadings,
                    bucketDurationMs = bucketDurationMs,
                ) ?: return@withContext HistoryBatchWriter.Stored(BucketReplaceOutcome.NOTHING_TO_STORE)
                var earliestReleasedMinuteMs = Long.MAX_VALUE
                var refreshDisplay = false
                val storedReadings = database.withTransaction {
                    if (preserveExistingBuckets) {
                        val serials = (resolveQuerySensorSerials(sensorSerial) + sensorSerial).distinct()
                        val occupiedBuckets = HashSet<Long>()
                        val start = collapsedReadings.first().timestamp / bucketDurationMs * bucketDurationMs
                        val end = (collapsedReadings.last().timestamp / bucketDurationMs + 1) * bucketDurationMs - 1
                        dao.getTimestampsForSensors(serials, start, end).forEach {
                            occupiedBuckets += it / bucketDurationMs
                        }
                        dao.getDeletedTimestampsForSensors(serials, start, end).forEach {
                            occupiedBuckets += it / bucketDurationMs
                        }
                        val missing = collapsedReadings.filter { it.timestamp / bucketDurationMs !in occupiedBuckets }
                        if (missing.isNotEmpty()) dao.insertAll(missing)
                        return@withTransaction missing
                    }
                    val existingProvenance = HashMap<Long, HistoryReading>()
                    for (range in plan.bucketRanges) {
                        val startTimeInclusive = range.firstBucketId * bucketDurationMs
                        val endTimeExclusive = (range.lastBucketId + 1L) * bucketDurationMs
                        dao.getSensorReadingsInTimeRange(
                            sensorSerial = sensorSerial,
                            startTimeInclusive = startTimeInclusive,
                            endTimeExclusive = endTimeExclusive,
                        ).forEach { existing -> existingProvenance[existing.timestamp] = existing }
                    }
                    val readingsWithStableSources = collapsedReadings.map { incoming ->
                        val existing = existingProvenance[incoming.timestamp]
                        incoming.copy(
                            source = HistorySourceProvenance.stableSource(
                                existing?.source,
                                incoming.source,
                            ),
                            firstStoredAt = HistorySourceProvenance.stableFirstStoredAt(
                                existing?.firstStoredAt,
                                incoming.firstStoredAt,
                            ),
                        )
                    }
                    // The record may be smoothed or calibrated, so comparing it
                    // with a sensor value cannot establish that history changed.
                    // Compare the actual source rows, under the same transaction
                    // as the replacement and invalidation. Even a real source
                    // change cannot remove a locked presentation while "Keep
                    // displayed values" is on: the new source belongs in the
                    // preview. Only still-settling records may be released then.
                    if (invalidateAutoDisplayRecords || invalidateRawDisplayRecords) {
                        val radius = runCatching { tk.glucodata.DataSmoothing.graphSmoothingMinutes(Applic.app) }
                            .getOrDefault(0) * ReadingDisplay.MINUTE_MS / 2
                        val records = displayDao.getBetween(
                            ReadingDisplay.minuteOf(collapsedReadings.first().timestamp - radius),
                            ReadingDisplay.minuteOf(collapsedReadings.last().timestamp + radius),
                        )
                        val minutes = RecordedDisplayVoiding.changedMinutes(
                            records, sensorSerial, existingProvenance.values.toList(), readingsWithStableSources,
                            invalidateAutoDisplayRecords, invalidateRawDisplayRecords,
                        )
                        val sealHorizon = if (runCatching {
                                CalibrationManager.shouldFreezeDisplayedValues()
                            }.getOrDefault(true)) {
                            System.currentTimeMillis() - ReadingDisplay.sealGraceMs()
                        } else null
                        // A rewritten neighbour can change the smoothed value
                        // even if its own minute was never presented. Recompute
                        // after commit, but release only proven direct rewrites.
                        refreshDisplay = sealHorizon != null && (minutes.any { it > sealHorizon } ||
                            (radius > 0 && records.any { it.timestamp > sealHorizon &&
                                SensorIdentity.matches(it.sensorSerial, sensorSerial) } &&
                                readingsWithStableSources.any { row ->
                                    val old = existingProvenance[row.timestamp]
                                    (invalidateAutoDisplayRecords && old?.value != row.value) ||
                                        (invalidateRawDisplayRecords && old?.rawValue != row.rawValue)
                                }))
                        if (minutes.isNotEmpty()) {
                            var released = 0
                            minutes.chunked(500).forEach {
                                released += if (sealHorizon == null) displayDao.deleteAtMinutes(it, null)
                                else displayDao.releaseValues(it, sealHorizon)
                            }
                            if (released > 0) {
                                minutes.minOrNull()?.let { minTs ->
                                    earliestReleasedMinuteMs = minOf(earliestReleasedMinuteMs, minTs)
                                }
                            }
                            tk.glucodata.Log.i(
                                TAG,
                                "source changed under ${minutes.size} recorded minutes for $sensorSerial: " +
                                    "released $released, kept ${minutes.size - released} locked"
                            )
                        }
                    }
                    deleteSensorRowsInBucketRanges(
                        sensorSerial = sensorSerial,
                        bucketDurationMs = bucketDurationMs,
                        bucketRanges = plan.bucketRanges
                    )
                    if (replacedIntervalsMs.isNotEmpty()) {
                        val serials = replacedSerials(sensorSerial)
                        var dropped = 0
                        for (interval in replacedIntervalsMs) {
                            for (serial in serials) {
                                dropped += dao.deleteSensorRowsInTimeRange(serial, interval.first, interval.last + 1L)
                            }
                        }
                        tk.glucodata.Log.i(
                            TAG,
                            "replacing ${replacedIntervalsMs.size} interval(s) for $sensorSerial: dropped $dropped " +
                                "rows besides the ${readingsWithStableSources.size} being written"
                        )
                    }
                    dao.insertAll(readingsWithStableSources)
                    if (historyTimestamps.isNotEmpty()) {
                        val previousByMinute = deletedRowsByMinute
                            ?: existingProvenance.values.associateBy { ReadingDisplay.minuteOf(it.timestamp) }
                        val voidedEarliest = voidRecordsOfDisplacedSensorHistory(
                            sensorSerial, readingsWithStableSources, previousByMinute, historyTimestamps,
                        )
                        if (voidedEarliest != Long.MAX_VALUE) {
                            earliestReleasedMinuteMs = minOf(earliestReleasedMinuteMs, voidedEarliest)
                        }
                    }
                    readingsWithStableSources
                }
                if (earliestReleasedMinuteMs != Long.MAX_VALUE) {
                    val fromSec = ((earliestReleasedMinuteMs / 1000L) - 60L).coerceAtLeast(0L)
                    tk.glucodata.WearSync2.onSealPolicyChanged(fromSec)
                }
                if (storedReadings.isEmpty()) {
                    return@withContext HistoryBatchWriter.Stored(BucketReplaceOutcome.NOTHING_TO_STORE)
                }
                BatteryTrace.bump(
                    "room.history.replace_bucket_batch",
                    logEvery = 20L,
                    detail = "serial=$sensorSerial size=${collapsedReadings.size} bucket=${bucketDurationMs}"
                )
                HistoryBatchWriter.Stored(BucketReplaceOutcome.STORED, storedReadings, refreshDisplay)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error replacing bucket history batch for $sensorSerial", e)
                HistoryBatchWriter.Stored(BucketReplaceOutcome.FAILED)
            }
        }
    }

    /** Every stored row of [roomSerial] from [fromMs] on, per minute. */
    suspend fun storedReadingsByMinuteForSensor(roomSerial: String, fromMs: Long = 0L): Map<Long, HistoryReading> =
        withContext(Dispatchers.IO) {
            HashMap<Long, HistoryReading>().also { rows ->
                dao.getSensorReadingsInTimeRange(roomSerial, fromMs, Long.MAX_VALUE).forEach { row ->
                    rows[ReadingDisplay.minuteOf(row.timestamp)] = row
                }
            }
        }

    /**
     * Atomically replace history dated from a provisional Ottai anchor with the same records
     * dated from its first reliable live anchor. This is an internal correction, not a user
     * deletion: the discarded timestamps must never enter [DeletedHistoryReading], because a
     * neighbouring record can legitimately occupy one of those minutes after the anchor moves.
     * A tombstone the user set on a provisional sample does move with it, so the sample stays
     * deleted at its corrected minute and the vacated minute is free for its neighbour.
     */
    suspend fun replaceProvisionalHistory(
        sensorSerial: String,
        provisionalTimestamps: LongArray,
        correctedTimestamps: LongArray,
        values: FloatArray,
        rawValues: FloatArray,
    ): Boolean {
        val roomSerial = SensorIdentity.resolveRoomStorageSensorId(sensorSerial) ?: sensorSerial
        if (roomSerial.isBlank() || provisionalTimestamps.isEmpty()) return false
        if (provisionalTimestamps.size != correctedTimestamps.size ||
            provisionalTimestamps.size != values.size ||
            provisionalTimestamps.size != rawValues.size
        ) {
            Log.w(TAG, "replaceProvisionalHistory rejected mismatched arrays for $roomSerial")
            return false
        }

        val replacementsByTimestamp = LinkedHashMap<Long, Pair<Long, HistoryReading>>()
        for (index in provisionalTimestamps.indices) {
            val oldTimestamp = provisionalTimestamps[index]
            val correctedTimestamp = correctedTimestamps[index]
            val value = values[index]
            val rawValue = rawValues[index]
            if (oldTimestamp <= 0L || correctedTimestamp <= 0L) continue
            if ((!value.isFinite() || value <= 0f) && (!rawValue.isFinite() || rawValue <= 0f)) continue
            replacementsByTimestamp[correctedTimestamp] = oldTimestamp to HistoryReading(
                timestamp = correctedTimestamp,
                sensorSerial = roomSerial,
                value = if (value.isFinite()) value else 0f,
                rawValue = if (rawValue.isFinite()) rawValue else 0f,
                rate = null,
                source = GlucoseReadingSource.SENSOR,
            )
        }
        if (replacementsByTimestamp.isEmpty()) return false

        val provisionalSet = provisionalTimestamps.asSequence().filter { it > 0L }.toHashSet()
        val ticket = batchWriter.ticket()
        return withContext(Dispatchers.IO) {
            try {
                batchWriter.exclusive {
                    database.withTransaction {
                        val oldRows = HashMap<Long, HistoryReading>()
                        provisionalTimestamps.asSequence().filter { it > 0L }.distinct().toList()
                            .chunked(DELETED_TIMESTAMP_QUERY_CHUNK)
                            .forEach { timestamps ->
                                dao.getSensorReadingsAtTimestamps(roomSerial, timestamps).forEach { row ->
                                    oldRows[row.timestamp] = row
                                }
                            }
                        // A user deletion follows its sample through the retime: the provisional
                        // minute's tombstone must neither resurrect the deleted reading at its
                        // corrected minute nor suppress a neighbour that moves onto that minute.
                        val deletedProvisional = HashSet<Long>()
                        provisionalTimestamps.asSequence().filter { it > 0L }.distinct().toList()
                            .chunked(DELETED_TIMESTAMP_QUERY_CHUNK)
                            .forEach { timestamps ->
                                deletedProvisional.addAll(dao.getDeletedTimestampsForSensor(roomSerial, timestamps))
                            }
                        val deletedCorrected = HashSet<Long>()
                        replacementsByTimestamp.keys.toList()
                            .chunked(DELETED_TIMESTAMP_QUERY_CHUNK)
                            .forEach { timestamps ->
                                deletedCorrected.addAll(dao.getDeletedTimestampsForSensor(roomSerial, timestamps))
                            }
                        val deletedAt = System.currentTimeMillis()
                        val movedTombstones = ArrayList<Long>()
                        val deletedCorrectedTimestamps = ArrayList<Long>()
                        val corrected = replacementsByTimestamp.values.mapNotNull { (oldTimestamp, incoming) ->
                            if (oldTimestamp in deletedProvisional) {
                                movedTombstones.add(oldTimestamp)
                                deletedCorrectedTimestamps.add(incoming.timestamp)
                                return@mapNotNull null
                            }
                            // A tombstone on a provisional minute belongs to the sample that is
                            // being moved away from it, not to a neighbour that lands there.
                            if (incoming.timestamp in deletedCorrected &&
                                incoming.timestamp !in deletedProvisional
                            ) {
                                return@mapNotNull null
                            }
                            val old = oldRows[oldTimestamp]
                            incoming.copy(
                                source = HistorySourceProvenance.stableSource(old?.source, incoming.source),
                                firstStoredAt = HistorySourceProvenance.stableFirstStoredAt(
                                    old?.firstStoredAt,
                                    incoming.firstStoredAt,
                                ),
                            )
                        }
                        if (movedTombstones.isNotEmpty()) {
                            movedTombstones.forEach { timestamp ->
                                dao.deleteTombstonesAtTimestamp(listOf(roomSerial), timestamp)
                            }
                        }
                        if (deletedCorrectedTimestamps.isNotEmpty()) {
                            dao.insertDeletedReadings(
                                deletedCorrectedTimestamps.map {
                                    DeletedHistoryReading(it, roomSerial, deletedAt)
                                },
                            )
                        }
                        provisionalTimestamps.asSequence().filter { it > 0L }.distinct().toList()
                            .chunked(DELETED_TIMESTAMP_QUERY_CHUNK)
                            .forEach { timestamps ->
                                dao.deleteSensorReadingsAtTimestamps(roomSerial, timestamps)
                            }
                        if (corrected.isNotEmpty()) dao.insertAll(corrected)
                    }
                    // A direct write like replaceSensorBuckets: a reading queued before it
                    // must neither recreate a provisional minute the retime deleted nor
                    // overwrite a corrected one it stored.
                    batchWriter.supersede(roomSerial, replacementsByTimestamp.keys.toList(), ticket)
                    batchWriter.discard(replacedSerials(roomSerial), ticket) { it.timestamp in provisionalSet }
                }
                UiRefreshBus.requestDataRefresh()
                BatteryTrace.bump(
                    "room.history.retime_provisional",
                    detail = "serial=$roomSerial size=${replacementsByTimestamp.size}",
                )
                true
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed replacing provisional history for $roomSerial", e)
                false
            }
        }
    }

    /**
     * Drops Auto records drawn from a Libre history row that a re-sync has taken
     * off the Auto line; see [RecordedDisplayVoiding.displacedHistoryMinutes].
     * Runs inside [replaceSensorBuckets]' transaction: a failure rolls the
     * replace back with it.
     */
    private suspend fun voidRecordsOfDisplacedSensorHistory(
        roomSerial: String,
        rewritten: List<HistoryReading>,
        previousByMinute: Map<Long, HistoryReading>,
        historyTimestamps: Set<Long>,
    ): Long {
        if (rewritten.isEmpty() || previousByMinute.isEmpty()) return Long.MAX_VALUE
        val start = ReadingDisplay.minuteOf(rewritten.minOf { it.timestamp })
        val end = ReadingDisplay.minuteOf(rewritten.maxOf { it.timestamp })
        val minutes = RecordedDisplayVoiding.displacedHistoryMinutes(
            displayDao.getBetween(start, end), roomSerial, rewritten, previousByMinute, historyTimestamps,
        )
        if (minutes.isEmpty()) return Long.MAX_VALUE
        var deleted = 0
        // This is the Libre lane migration's removal of an invalid source,
        // rather than a recalibration/replay of a retained sensor lane.
        minutes.chunked(500).forEach { chunk -> deleted += displayDao.deleteAtMinutes(chunk, sealHorizon = null) }
        tk.glucodata.Log.i(TAG, "voided $deleted recorded minutes for $roomSerial: history left the Stream lane")
        return if (deleted > 0) minutes.minOrNull() ?: Long.MAX_VALUE else Long.MAX_VALUE
    }

    /**
     * Deletes Libre history rows the export left behind, and the values
     * recorded from them; see [LibreHistorySyncWindow.rowsLeftBehind]. Null
     * when the database failed, so the caller can retry.
     */
    suspend fun removeSensorHistoryLeftBehind(roomSerial: String, rows: List<HistoryReading>): Int? {
        if (rows.isEmpty()) return 0
        return withContext(Dispatchers.IO) {
            try {
                val minutes = rows.mapTo(HashSet()) { ReadingDisplay.minuteOf(it.timestamp) }
                val recorded = displayDao.getBetween(minutes.minOf { it }, minutes.maxOf { it })
                    .filter { it.timestamp in minutes && tk.glucodata.SensorIdentity.matches(it.sensorSerial, roomSerial) }
                    .map { it.timestamp }
                database.withTransaction {
                    rows.forEach { dao.deleteReadingsAtTimestamp(listOf(roomSerial), it.timestamp) }
                    recorded.chunked(500).forEach { displayDao.deleteAtMinutes(it, sealHorizon = null) }
                }
                if (recorded.isNotEmpty()) {
                    val fromSec = ((recorded.min() / 1000L) - 60L).coerceAtLeast(0L)
                    tk.glucodata.WearSync2.onSealPolicyChanged(fromSec)
                }
                tk.glucodata.Log.i(TAG, "removed ${rows.size} history rows left off the Stream lane for $roomSerial")
                rows.size
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed removing history rows left behind for $roomSerial", e)
                null
            }
        }
    }

    private suspend fun deleteSensorRowsInBucketRanges(
        sensorSerial: String,
        bucketDurationMs: Long,
        bucketRanges: List<HistoryBucketReplacement.BucketRange>
    ): Int {
        if (sensorSerial.isBlank() || bucketDurationMs <= 0L || bucketRanges.isEmpty()) return 0

        var deleted = 0
        for (range in bucketRanges) {
            if (range.firstBucketId > range.lastBucketId) continue
            val startTimeInclusive = range.firstBucketId * bucketDurationMs
            val endTimeExclusive = (range.lastBucketId + 1L) * bucketDurationMs
            if (endTimeExclusive <= startTimeInclusive) continue

            deleted += dao.deleteSensorRowsInTimeRange(
                sensorSerial = sensorSerial,
                startTimeInclusive = startTimeInclusive,
                endTimeExclusive = endTimeExclusive
            )
        }
        return deleted
    }

    /**
     * Physically fold imported readings into a real sensor once that sensor's
     * native history has been backfilled. Scoped to the sensor's coverage
     * window so unrelated imported data (different time period) is left alone.
     *
     * Within the window:
     *  - imported readings whose minute bucket the sensor already covers are
     *    dropped (the live sensor is authoritative on overlap);
     *  - imported readings that fill gaps are retagged to the sensor serial so
     *    they become part of that sensor's history.
     *
     * This mirrors the display-time merge in [HistoryDisplayMerge] but makes it
     * durable in the database.
     */
    suspend fun reconcileImportedIntoSensor(serial: String) {
        withContext(Dispatchers.IO) {
            try {
                val nativeSerials = resolveQuerySensorSerials(serial)
                if (nativeSerials.isEmpty()) return@withContext
                val importedSerials = IMPORTED_HISTORY_SENSOR_SERIALS.filterNot { it in nativeSerials }
                if (importedSerials.isEmpty()) return@withContext

                // Cheap guard: nothing to reconcile if there are no imported rows at all.
                if (dao.getCountForSensors(importedSerials) == 0) return@withContext

                val oldest = dao.getOldestTimestampForSensors(nativeSerials) ?: return@withContext
                val latest = dao.getLatestReadingForSensors(nativeSerials)?.timestamp ?: return@withContext
                if (oldest <= 0L || latest < oldest) return@withContext

                val importedInWindow = dao.getReadingsSinceForSensors(importedSerials, oldest)
                    .filter { it.timestamp <= latest }
                if (importedInWindow.isEmpty()) return@withContext

                val nativeBuckets = HashSet<Long>()
                dao.getTimestampsForSensors(nativeSerials, oldest, latest)
                    .forEach { nativeBuckets.add(it / SENSOR_MINUTE_BUCKET_MS) }

                val roomSerial = SensorIdentity.resolveRoomStorageSensorId(serial) ?: serial
                val gapFillers = importedInWindow
                    .filter { (it.timestamp / SENSOR_MINUTE_BUCKET_MS) !in nativeBuckets }
                    .map { it.copy(id = 0L, sensorSerial = roomSerial) }
                val retagReadings = filterDeletedReadings(gapFillers)

                database.withTransaction {
                    for (importedSerial in importedSerials) {
                        dao.deleteSensorRowsInTimeRange(
                            sensorSerial = importedSerial,
                            startTimeInclusive = oldest,
                            endTimeExclusive = latest + 1L
                        )
                    }
                    if (retagReadings.isNotEmpty()) {
                        dao.insertAll(retagReadings)
                    }
                }
                Log.d(
                    TAG,
                    "Reconciled imported history into $roomSerial: retagged ${retagReadings.size}, " +
                        "dropped ${importedInWindow.size - gapFillers.size}, window=$oldest..$latest"
                )
            } catch (e: Exception) {
                Log.e(TAG, "Error reconciling imported history into $serial", e)
            }
        }
    }

    private suspend fun filterDeletedReadings(readings: List<HistoryReading>): List<HistoryReading> {
        if (readings.isEmpty()) return emptyList()

        val deletedBySensor = mutableMapOf<String, MutableSet<Long>>()
        readings.groupBy(HistoryReading::sensorSerial).forEach { (sensorSerial, sensorReadings) ->
            val timestamps = sensorReadings.map(HistoryReading::timestamp).distinct()
            if (timestamps.isEmpty()) return@forEach
            val deletedTimestamps = LinkedHashSet<Long>()
            timestamps.chunked(DELETED_TIMESTAMP_QUERY_CHUNK).forEach { chunk ->
                deletedTimestamps.addAll(dao.getDeletedTimestampsForSensor(sensorSerial, chunk))
            }
            if (deletedTimestamps.isNotEmpty()) {
                deletedBySensor[sensorSerial] = deletedTimestamps
            }
        }

        if (deletedBySensor.isEmpty()) {
            return readings
        }

        return readings.filterNot { reading ->
            deletedBySensor[reading.sensorSerial]?.contains(reading.timestamp) == true
        }
    }

    // ── Per-sensor query methods (for dashboard, chart, current reading) ──
    
    /**
     * Get history for a specific sensor as a Flow (Raw mg/dL).
     */
    fun getHistoryFlowForSensor(serial: String, startTime: Long = 0L): kotlinx.coroutines.flow.Flow<List<GlucosePoint>> {
        val serials = resolveQuerySensorSerials(serial)
        if (serials.isEmpty()) {
            return kotlinx.coroutines.flow.flowOf(emptyList())
        }
        return withSealedDisplay(
            serials,
            startTime,
            withUncertainty(serials, startTime) {
                readings, uncertainty ->
                mapReadings(mergeQueryReadings(readings, serial), uncertainty)
            }
        )
    }

    /**
     * Display/history UI query for one live sensor plus CSV imports. Imported
     * readings are intentionally kept out of sync/latest cursors so native
     * backfill and current-glucose code cannot mistake them for sensor data.
     */
    fun getHistoryFlowForDisplaySensor(
        serial: String,
        startTime: Long = 0L
    ): kotlinx.coroutines.flow.Flow<List<GlucosePoint>> {
        val serials = resolveDisplayQuerySensorSerials(serial)
        if (serials.isEmpty()) {
            return kotlinx.coroutines.flow.flowOf(emptyList())
        }
        return withSealedDisplay(
            serials,
            startTime,
            withUncertainty(serials, startTime) {
                readings, uncertainty ->
                mapReadings(mergeQueryReadings(readings, serial), uncertainty)
            }
        )
    }

    /**
     * Joins a readings flow with the credible intervals recorded for the same
     * sensors, for the paths that actually draw a chart.
     *
     * This exists as one helper rather than an argument threaded through each
     * query because the last two attempts to attach uncertainty each wired up a
     * single method and missed the one the dashboard actually calls — the
     * feature then looks completely absent with nothing failing anywhere.
     * Anything that renders glucose should go through here; the stats and
     * export paths deliberately do not, and say so at their call site.
     */
    private fun withUncertainty(
        serials: List<String>,
        startTime: Long,
        endTime: Long = Long.MAX_VALUE,
        sensorOnly: Boolean = false,
        map: (List<HistoryReading>, Map<Long, ReadingUncertainty>) -> List<GlucosePoint>
    ): kotlinx.coroutines.flow.Flow<List<GlucosePoint>> =
        uncertaintyDao.getReadingsWithUncertaintyFlow(serials, startTime, endTime, sensorOnly)
            .map { joined -> map(joined.map { it.toReading() }, joined.indexedUncertainty()) }
            .flowOn(Dispatchers.IO)

    /**
     * The same idea as [withUncertainty], for the recorded display value: one
     * helper, so a display path cannot be wired up and quietly left out.
     *
     * A point that carries a sealed value shows it. That is the whole guarantee
     * — see [ReadingDisplay] — and it has to hold on every query that renders
     * glucose, not just the one that was in front of whoever added the feature.
     */
    private fun withSealedDisplay(
        serials: List<String>,
        startTime: Long,
        points: kotlinx.coroutines.flow.Flow<List<GlucosePoint>>,
        endTime: Long = Long.MAX_VALUE,
    ): kotlinx.coroutines.flow.Flow<List<GlucosePoint>> =
        kotlinx.coroutines.flow.combine(
            points,
            if (endTime == Long.MAX_VALUE) displayDao.getFlow(ReadingDisplay.minuteOf(startTime))
            else displayDao.getBetweenFlow(ReadingDisplay.minuteOf(startTime), endTime),
            // Preferences can change without either Room table emitting. Read the
            // effective policy below, including lazy initialization and defaults.
            CalibrationManager.freezeDisplayedValues,
            CalibrationManager.displaySealGraceHours,
        ) { mapped, display, _, _ ->
            if (display.isEmpty() ||
                !runCatching { CalibrationManager.shouldFreezeDisplayedValues() }.getOrDefault(false)
            ) {
                mapped
            } else {
                val nowMs = System.currentTimeMillis()
                val graceMs = ReadingDisplay.sealGraceMs()
                val indexed = display.indexedDisplay()
                mapped.map { point ->
                    val sealed = indexed[displayKey(point.timestamp)]
                        ?.takeIf { it.isUsable && it.isSealedAt(nowMs, graceMs) }
                        ?.takeIf { SensorIdentity.matches(point.sensorSerial, it.sensorSerial) }
                        ?: return@map point
                    point.copy(sealedDisplayValue = sealed.displayMgdl, sealedDisplayViewMode = sealed.viewMode,
                        sealedDisplayRecordedAt = sealed.recordedAt)
                }
            }
        }.flowOn(Dispatchers.IO)

    private fun HistoryReadingWithUncertainty.toReading(): HistoryReading = HistoryReading(
        id = id,
        timestamp = timestamp,
        sensorSerial = sensorSerial,
        value = value,
        rawValue = rawValue,
        rate = rate,
    )

    private fun List<HistoryReadingWithUncertainty>.indexedUncertainty(): Map<Long, ReadingUncertainty> {
        val rows = HashMap<Long, ReadingUncertainty>()
        forEach { joined ->
            val lower = joined.lowerMgdl ?: return@forEach
            val upper = joined.upperMgdl ?: return@forEach
            val row = ReadingUncertainty(
                sensorSerial = joined.sensorSerial,
                timestamp = joined.timestamp,
                lowerMgdl = lower,
                upperMgdl = upper,
                intervalMass = joined.intervalMass ?: tk.glucodata.GlucoseUncertainty.DEFAULT_INTERVAL_MASS,
                confidence = joined.confidence,
                artifactProbability = joined.artifactProbability,
            )
            if (row.isUsable) rows[uncertaintyKey(row)] = row
        }
        return rows
    }

    internal fun hasPreviousSensors() = dao.localSensorIds(0L, Long.MAX_VALUE).map { ids ->
        val current = PreviousSensors.currentIds()
        ids.any { PreviousSensors.eligible(it, current) }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    internal fun previousSensors() = dao.sensorSummaries().map { rows ->
        PreviousSensors.list(rows, PreviousSensors.currentIds())
    }.flowOn(Dispatchers.IO)

    /** Browse only this card's stored identities, even when hidden on the dashboard.
     * Keep provenance and recorded values, and never fall back to the merged timeline. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal fun previousSensorHistory(id: String) = previousSensors()
        .map { sensors -> sensors.firstOrNull { it.id == id }?.serials.orEmpty() }
        .distinctUntilChanged()
        .flatMapLatest { serials ->
            if (serials.isEmpty()) return@flatMapLatest kotlinx.coroutines.flow.flowOf(emptyList())
            val points = kotlinx.coroutines.flow.combine(
                dao.getHistoryFlowForSensors(serials, 0L),
                uncertaintyDao.getFlowForSensors(serials, 0L),
            ) { readings, intervals ->
                mapReadings(HistoryDisplayMerge.collapseSensorLines(readings), intervals.indexed())
            }
            withSealedDisplay(serials, 0L, points)
        }.flowOn(Dispatchers.IO)

    /** Only query the names present in this chart window. Never feed these rows to live selection. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal fun previousChartPoints(
        start: Long, end: Long, excluded: Collection<String>,
    ): kotlinx.coroutines.flow.Flow<List<GlucosePoint>> {
        // Decide alias winners over whole minutes before clipping at the viewport edges.
        val from = ReadingDisplay.minuteOf(start)
        val until = ReadingDisplay.minuteOf(end).coerceAtMost(Long.MAX_VALUE - ReadingDisplay.MINUTE_MS + 1) +
            (ReadingDisplay.MINUTE_MS - 1)
        return dao.localSensorIds(from, until).distinctUntilChanged().flatMapLatest { ids ->
            val serials = ids.filter { PreviousSensors.eligible(it, excluded) }
            if (serials.isEmpty()) return@flatMapLatest kotlinx.coroutines.flow.flowOf(emptyList())
            val points = withUncertainty(serials, from, until, sensorOnly = true) { rows, uncertainty ->
                mapReadings(HistoryDisplayMerge.collapseSensorLines(rows), uncertainty).trimTo(start, end)
            }
            withSealedDisplay(serials, start, points, end)
        }.flowOn(Dispatchers.IO)
    }

    internal suspend fun exportPreviousSensor(sensor: PreviousSensor, writer: java.io.Writer) {
        val (readings, records) = database.withTransaction {
            dao.getReadingsBetweenForSensors(sensor.serials, sensor.firstMs, sensor.lastMs) to
                displayDao.getBetween(ReadingDisplay.minuteOf(sensor.firstMs), sensor.lastMs)
        }
        check(readings.isNotEmpty())
        writeSensorHistory(writer, readings, records)
    }

    /** Re-check the dialog snapshot under the same writer lock used for disconnect. */
    internal suspend fun removePreviousSensor(
        sensor: PreviousSensor,
        current: () -> List<String> = PreviousSensors::currentIds,
    ) = withContext(Dispatchers.IO) {
        batchWriter.exclusive {
            database.withTransaction {
                val active = current()
                check(PreviousSensors.eligible(sensor.id, active))
                for (row in sensor.rows) {
                    check(PreviousSensors.eligible(row.sensorSerial, active))
                    check(dao.getCountForSensor(row.sensorSerial) == row.readings &&
                        dao.getLatestReadingForSensor(row.sensorSerial)?.timestamp == row.lastMs)
                }
                dao.tombstoneSensorReadings(sensor.serials, System.currentTimeMillis())
                deleteHistoryRows(sensor.serials, sensor.serials + sensor.id)
                // Submissions do not take exclusive. Check at the commit boundary, after
                // the last SQL write. Roll back on a new pending batch. Later submissions
                // still encounter the tombstones before they can replay a deleted row.
                check(batchWriter.waiting(batchWriter.ticket()).none {
                    SensorIdentity.matches(it.sensorSerial, sensor.id)
                })
            }
        }
    }

    private suspend fun deleteHistoryRows(serials: List<String>, owners: List<String> = serials) {
        serials.forEach { dao.deleteForSensor(it) }
        uncertaintyDao.deleteForSensors(serials)
        displayDao.deleteForSensors(owners)
    }

    /**
     * Display/history UI query for a bounded set of live sensors. This keeps
     * peer dashboard charts off the all-sensor Room stream while preserving
     * each sensor's rows for per-minute grouping and tooltips.
     */
    fun getHistoryFlowForDisplaySensors(
        sensorIds: List<String>,
        startTime: Long,
        endTime: Long = Long.MAX_VALUE,
    ): kotlinx.coroutines.flow.Flow<List<GlucosePoint>> {
        val serials = sensorIds
            .flatMap { resolveDisplayQuerySensorSerials(it) }
            .distinct()
        if (serials.isEmpty()) {
            return kotlinx.coroutines.flow.flowOf(emptyList())
        }
        return withSealedDisplay(
            serials,
            startTime,
            withUncertainty(serials, startTime, endTime) { readings, uncertainty ->
                mapReadings(readings, uncertainty)
            },
            endTime,
        )
    }

    /**
     * Stats-only flow optimized for large datasets:
     * - No per-point time formatting
     * - No extra sorting/distinct pass (DAO already returns ASC by timestamp)
     */
    fun getHistoryFlowForStatsSensor(
        serial: String,
        startTime: Long
    ): kotlinx.coroutines.flow.Flow<List<GlucosePoint>> {
        val serials = resolveQuerySensorSerials(serial)
        if (serials.isEmpty()) {
            return kotlinx.coroutines.flow.flowOf(emptyList())
        }
        return dao.getHistoryFlowForSensors(serials, startTime).map { readings ->
            mergeQueryReadings(readings, serial).map { reading ->
                GlucosePoint(
                    value = reading.value,
                    time = "",
                    timestamp = reading.timestamp,
                    rawValue = reading.rawValue,
                    rate = reading.rate,
                    sensorSerial = reading.sensorSerial,
                    source = reading.source,
                )
            }
        }.flowOn(Dispatchers.IO)
    }

    /**
     * Stats should cover the persisted historical timeline, including imported
     * CSV data and previous sensors. This uses all Room history and only applies
     * merge preference to overlapping timestamps, so imported/old sensor data is
     * visible without changing live sensor or native sync behavior.
     */
    fun getDisplayHistoryFlowForStats(
        preferredSerial: String?,
        startTime: Long
    ): kotlinx.coroutines.flow.Flow<List<GlucosePoint>> {
        // Stats deliberately skip the uncertainty join (they consume the value
        // only), but not the display record: a statistic computed over numbers
        // the user was never shown would disagree with the chart it summarises.
        val from = statsQueryStart(startTime)
        return kotlinx.coroutines.flow.combine(
            dao.getHistoryFlow(from),
            displayDao.getFlow(from),
        ) { readings, display ->
            val indexed = display.indexedDisplay()
            val freezeEnabled = indexed.isNotEmpty() &&
                runCatching { CalibrationManager.shouldFreezeDisplayedValues() }.getOrDefault(false)
            val nowMs = System.currentTimeMillis()
            val graceMs = ReadingDisplay.sealGraceMs()
            statsHistory(readings, preferredSerial, if (freezeEnabled) indexed else emptyMap(), nowMs, graceMs, startTime)
        }.flowOn(Dispatchers.IO)
    }

    /**
     * Get the latest reading for a specific sensor as a reactive Flow.
     */
    fun getLatestReadingFlowForSensor(serial: String): kotlinx.coroutines.flow.Flow<GlucosePoint?> {
        val serials = resolveQuerySensorSerials(serial)
        if (serials.isEmpty()) {
            return kotlinx.coroutines.flow.flowOf(null)
        }
        return dao.getLatestReadingFlowForSensors(serials).map { reading ->
            reading?.let {
                GlucosePoint(
                    value = it.value,
                    time = formatTime(it.timestamp),
                    timestamp = it.timestamp,
                    rawValue = it.rawValue,
                    rate = it.rate,
                    sensorSerial = it.sensorSerial,
                    source = it.source,
                )
            }
        }.flowOn(Dispatchers.IO)
    }

    /**
     * Get history for a specific sensor (suspend, Raw mg/dL).
     */
    suspend fun getHistoryForSensor(serial: String, startTime: Long, endTime: Long = Long.MAX_VALUE): List<GlucosePoint> {
        val serials = resolveQuerySensorSerials(serial)
        if (serials.isEmpty()) return emptyList()
        return withContext(Dispatchers.IO) {
            try {
                val readings = dao.getReadingsBetweenForSensors(serials, startTime, endTime)
                mapReadings(
                    mergeQueryReadings(readings, serial),
                    runCatching { uncertaintyDao.getBetween((startTime / 60_000L) * 60_000L, endTime)
                        .filter { it.sensorSerial in serials }.indexed() }.getOrDefault(emptyMap()),
                    displayRecordsFor(startTime, endTime)
                )
            } catch (e: Exception) {
                Log.e(TAG, "Error getting history for sensor $serial", e)
                emptyList()
            }
        }
    }

    suspend fun getHistoryForDisplaySensor(serial: String, startTime: Long): List<GlucosePoint> {
        val serials = resolveDisplayQuerySensorSerials(serial)
        if (serials.isEmpty()) return emptyList()
        return withContext(Dispatchers.IO) {
            try {
                val readings = dao.getReadingsSinceForSensors(serials, startTime)
                mapReadings(
                    mergeQueryReadings(readings, serial),
                    uncertaintyFor(serials, startTime),
                    displayRecordsFor(startTime)
                )
            } catch (e: Exception) {
                Log.e(TAG, "Error getting display history for sensor $serial", e)
                emptyList()
            }
        }
    }

    suspend fun getDisplayHistoryForStats(preferredSerial: String?, startTime: Long): List<GlucosePoint> {
        return withContext(Dispatchers.IO) {
            try {
                val from = statsQueryStart(startTime)
                val readings = dao.getReadingsSince(from)
                val display = displayRecordsFor(from)
                val nowMs = System.currentTimeMillis()
                val graceMs = ReadingDisplay.sealGraceMs()
                statsHistory(readings, preferredSerial, display, nowMs, graceMs, startTime)
            } catch (e: Exception) {
                Log.e(TAG, "Error getting stats display history", e)
                emptyList()
            }
        }
    }

    suspend fun getHistoryTimestampsForSensor(
        serial: String,
        startTime: Long,
        endTime: Long
    ): List<Long> = getHistoryTimestampsForSensorOrNull(serial, startTime, endTime) ?: emptyList()

    /**
     * Stored timestamps in the window, or null when the query could not be answered.
     *
     * Callers diff this against what a sensor reports and treat an empty list as "nothing is
     * stored" — a conclusion that costs a full history re-download. A failed query must not
     * masquerade as that answer, so it is reported as null and the caller decides.
     */
    suspend fun getHistoryTimestampsForSensorOrNull(
        serial: String,
        startTime: Long,
        endTime: Long
    ): List<Long>? {
        val serials = resolveQuerySensorSerials(serial)
        if (serials.isEmpty() || endTime < startTime) return emptyList()
        return withContext(Dispatchers.IO) {
            try {
                dao.getTimestampsForSensors(serials, startTime, endTime)
            } catch (e: Exception) {
                Log.e(TAG, "Error getting history timestamps for sensor $serial", e)
                null
            }
        }
    }

    suspend fun getDeletedHistoryTimestampsForSensor(serial: String, startTime: Long, endTime: Long): LongArray {
        val storageSerial = SensorIdentity.resolveRoomStorageSensorId(serial) ?: serial
        val serials = (resolveQuerySensorSerials(serial) + storageSerial).distinct()
        return dao.getDeletedTimestampsForSensors(serials, startTime, endTime).toLongArray()
    }

    /**
     * Whether the user deleted a reading of [serial] in the minute of [timestamp], or null when the
     * query could not be answered. By minute, because a stored row need not carry the exact time the
     * driver gave the reading: a live one is stored at its whole second.
     */
    suspend fun isMinuteDeletedByUser(serial: String, timestamp: Long): Boolean? {
        val storageSerial = SensorIdentity.resolveRoomStorageSensorId(serial) ?: serial
        val serials = (resolveQuerySensorSerials(serial) + storageSerial).distinct()
        val minuteStart = (timestamp / SENSOR_MINUTE_BUCKET_MS) * SENSOR_MINUTE_BUCKET_MS
        return withContext(Dispatchers.IO) {
            try {
                dao.countDeletedReadings(serials, minuteStart, minuteStart + SENSOR_MINUTE_BUCKET_MS) > 0
            } catch (e: Exception) {
                Log.e(TAG, "Error checking deleted readings for sensor $serial", e)
                null
            }
        }
    }

    /**
     * Get the timestamp of the latest stored reading for a specific sensor.
     * Returns 0 if no readings exist for that sensor.
     */
    suspend fun getLatestTimestampForSensor(serial: String): Long {
        val serials = resolveQuerySensorSerials(serial)
        if (serials.isEmpty()) return 0L
        return withContext(Dispatchers.IO) {
            try {
                dao.getLatestReadingForSensors(serials)?.timestamp ?: 0L
            } catch (e: Exception) {
                Log.e(TAG, "Error getting latest timestamp for sensor $serial", e)
                0L
            }
        }
    }

    /**
     * Where a sync from the sensor's own store resumes: the newest stored reading. When the
     * sensor has none stored, the newest tombstoned one: after "Clear history" every row is
     * tombstoned and nothing is stored, and without that each sync would start from zero and
     * re-read the whole sensor history just to drop it again until a new reading arrived.
     *
     * Tombstones count only then. They also arrive from a Clone peer, possibly newer than
     * anything stored here, and letting one of those move the tail would skip native readings
     * this phone is still missing.
     */
    suspend fun getSyncTailForSensor(serial: String): Long {
        val serials = resolveQuerySensorSerials(serial)
        if (serials.isEmpty()) return 0L
        return withContext(Dispatchers.IO) {
            try {
                dao.getLatestReadingForSensors(serials)?.timestamp
                    ?: dao.getLatestDeletedTimestampForSensors(serials)
                    ?: 0L
            } catch (e: Exception) {
                Log.e(TAG, "Error getting sync tail for sensor $serial", e)
                0L
            }
        }
    }

    suspend fun getOldestTimestampForSensor(serial: String): Long {
        val serials = resolveQuerySensorSerials(serial)
        if (serials.isEmpty()) return 0L
        return withContext(Dispatchers.IO) {
            try {
                dao.getOldestTimestampForSensors(serials) ?: 0L
            } catch (e: Exception) {
                Log.e(TAG, "Error getting oldest timestamp for sensor $serial", e)
                0L
            }
        }
    }

    suspend fun getOldestDisplayTimestamp(): Long {
        return withContext(Dispatchers.IO) {
            try {
                dao.getOldestTimestamp() ?: 0L
            } catch (e: Exception) {
                Log.e(TAG, "Error getting oldest display timestamp", e)
                0L
            }
        }
    }

    suspend fun getReadingCountForSensor(serial: String): Int {
        val serials = resolveQuerySensorSerials(serial)
        if (serials.isEmpty()) return 0
        return withContext(Dispatchers.IO) {
            try {
                dao.getCountForSensors(serials)
            } catch (e: Exception) {
                Log.e(TAG, "Error getting count for sensor $serial", e)
                0
            }
        }
    }

    // ── All-sensor query methods (for export, legacy compatibility) ──
    
    /**
     * Get history as a Flow for reactive updates (Raw mg/dL, all sensors).
     */
    fun getHistoryFlow(startTime: Long = 0L): kotlinx.coroutines.flow.Flow<List<GlucosePoint>> {
        return dao.getHistoryFlow(startTime).map { readings ->
            mapReadings(readings)
        }.flowOn(Dispatchers.IO)
    }

    /**
     * Get the latest reading as a reactive Flow (any sensor).
     * Legacy: use getLatestReadingFlowForSensor() for per-sensor queries.
     */
    fun getLatestReadingFlow(): kotlinx.coroutines.flow.Flow<GlucosePoint?> {
        return dao.getLatestReadingFlow().map { reading ->
            reading?.let {
                GlucosePoint(
                    value = it.value,
                    time = formatTime(it.timestamp),
                    timestamp = it.timestamp,
                    rawValue = it.rawValue,
                    rate = it.rate,
                    sensorSerial = it.sensorSerial,
                    source = it.source,
                )
            }
        }.flowOn(Dispatchers.IO)
    }

    /**
     * Get history for chart display (Raw mg/dL, all sensors).
     * @param startTime Start time in milliseconds (0 = all data)
     */
    suspend fun getHistory(startTime: Long): List<GlucosePoint> {
        return withContext(Dispatchers.IO) {
            try {
                val readings = dao.getReadingsSince(startTime)
                mapReadings(readings)
            } catch (e: Exception) {
                Log.e(TAG, "Error getting history", e)
                emptyList()
            }
        }
    }

    /**
     * Get history in raw mg/dL (no conversion, all sensors).
     */
    suspend fun getHistoryRaw(startTime: Long): List<GlucosePoint> {
        return withContext(Dispatchers.IO) {
            try {
                val readings = dao.getReadingsSince(startTime)
                mapReadings(readings)
            } catch (e: Exception) {
                Log.e(TAG, "Error getting raw history", e)
                emptyList()
            }
        }
    }

    /**
     * Get display history as a merged multi-sensor timeline.
     * Preserves older non-conflicting rows while preferring the currently selected
     * sensor when multiple sensors have readings at the same timestamp.
     */
    suspend fun getDisplayHistory(preferredSerial: String?, startTime: Long): List<GlucosePoint> {
        return withContext(Dispatchers.IO) {
            try {
                val readings = dao.getReadingsSince(startTime)
                val uncertainty = runCatching {
                    uncertaintyDao.getForSensors(
                        readings.map { it.sensorSerial }.distinct(),
                        startTime,
                    )
                }.getOrDefault(emptyList())
                mapDisplayReadings(readings, preferredSerial, uncertainty.indexed(), displayRecordsFor(startTime))
            } catch (e: Exception) {
                Log.e(TAG, "Error getting display history", e)
                emptyList()
            }
        }
    }

    /**
     * Reactive display-history flow using the same merged multi-sensor timeline
     * as the dashboard and chart, unbounded. The chart no longer reads this —
     * see [observeMergedWindow] — but the stats and export paths still do.
     */
    fun getDisplayHistoryFlow(
        preferredSerial: String?,
        startTime: Long = 0L
    ): kotlinx.coroutines.flow.Flow<List<GlucosePoint>> {
        return kotlinx.coroutines.flow.combine(
            dao.getHistoryFlow(startTime),
            uncertaintyDao.getFlow(startTime),
            displayDao.getFlow(ReadingDisplay.minuteOf(startTime)),
        ) { readings, uncertainty, display ->
            mapDisplayReadings(
                readings,
                preferredSerial,
                uncertainty.indexed(),
                display.indexedDisplay()
            )
        }.flowOn(Dispatchers.IO)
    }

    // ── The windowed timeline ──
    //
    // The merged display timeline over a window of time, correct at the edges
    // and identical to the whole merge restricted to that window — see
    // HistoryDisplayMerge.mergeWindow. The rows are read for the padded window
    // only; the whole store's coverage comes from the timestamp index. This is
    // what the chart, the history screen and the journal draw from, so a write
    // costs the window, not the store.

    private val timestampIndex: HistoryTimestampIndexTracker get() = timestampIndex(dao)

    /** Oldest and newest stored reading and the row count, live. */
    fun observeTimelineExtents(): kotlinx.coroutines.flow.Flow<TimelineExtents?> =
        dao.getTableFingerprintFlow()
            .map { fingerprint ->
                val earliest = fingerprint.minTimestamp
                val latest = fingerprint.maxTimestamp
                if (earliest == null || latest == null) null else TimelineExtents(earliest, latest, fingerprint.rowCount)
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    /**
     * The merged display timeline for [startTime]..[endTime], live.
     *
     * Emits a provisional merge of the window's own rows first when the index
     * has not been built yet — the same answer the dashboard's first paint
     * always gave — so a large store does not hold the first frame.
     */
    fun observeMergedWindow(
        preferredSerial: String?,
        startTime: Long,
        endTime: Long,
    ): kotlinx.coroutines.flow.Flow<List<GlucosePoint>> {
        val padded = HistoryDisplayMerge.paddedWindow(startTime, endTime)
        val paddedStart = padded.first
        val paddedEnd = padded.last
        return kotlinx.coroutines.flow.combine(
            dao.getReadingsBetweenFlow(paddedStart, paddedEnd),
            uncertaintyDao.getBetweenFlow(paddedStart, paddedEnd),
            displayDao.getBetweenFlow(paddedStart, paddedEnd),
        ) { readings, uncertainty, display ->
            Triple(readings, uncertainty, display)
        }.transform { (readings, uncertainty, display) ->
            if (!timestampIndex.isReady) {
                emit(
                    mapReadings(
                        HistoryDisplayMerge.mergeReadings(readings, preferredSerial),
                        uncertainty.indexed(),
                        display.indexedDisplay()
                    ).trimTo(startTime, endTime)
                )
            }
            emit(mergeWindowRows(readings, preferredSerial, uncertainty, display, startTime, endTime))
        }.flowOn(Dispatchers.IO)
    }

    /**
     * One-shot form of [observeMergedWindow].
     *
     * @param allowProvisional answer from the window's own rows while the
     *   index is still to be built, rather than building it first — for a first
     *   paint, where the wait is what matters and the flow that follows will
     *   correct the edges.
     */
    suspend fun loadMergedWindow(
        preferredSerial: String?,
        startTime: Long,
        endTime: Long,
        allowProvisional: Boolean = false,
    ): List<GlucosePoint> =
        withContext(Dispatchers.IO) {
            val padded = HistoryDisplayMerge.paddedWindow(startTime, endTime)
            val readings = dao.getReadingsBetween(padded.first, padded.last)
            val uncertainty = runCatching { uncertaintyDao.getBetween(padded.first, padded.last) }.getOrDefault(emptyList())
            val display = runCatching { displayDao.getBetween(padded.first, padded.last) }.getOrDefault(emptyList())
            if (allowProvisional && !timestampIndex.isReady) {
                mapReadings(
                    HistoryDisplayMerge.mergeReadings(readings, preferredSerial),
                    uncertainty.indexed(),
                    display.indexedDisplay()
                ).trimTo(startTime, endTime)
            } else {
                mergeWindowRows(readings, preferredSerial, uncertainty, display, startTime, endTime)
            }
        }

    private suspend fun mergeWindowRows(
        readings: List<HistoryReading>,
        preferredSerial: String?,
        uncertainty: List<ReadingUncertainty>,
        display: List<ReadingDisplay>,
        startTime: Long,
        endTime: Long,
    ): List<GlucosePoint> {
        val merged = timestampIndex.withIndex { coverage ->
            HistoryDisplayMerge.mergeWindow(readings, preferredSerial, coverage)
        }
        return mapReadings(merged, uncertainty.indexed(), display.indexedDisplay()).trimTo(startTime, endTime)
    }

    /**
     * The merged readings in [startTime]..[endTime], counted and bounded — what
     * the history screen's range selector shows and where its chart may pan.
     * The merge runs on the rows' identities alone, since which of two rows
     * wins a minute changes neither how many minutes there are nor which is
     * first or last. Null when the range holds nothing.
     */
    suspend fun mergedRangeSummary(preferredSerial: String?, startTime: Long, endTime: Long): TimelineRangeSummary? =
        withContext(Dispatchers.IO) {
            val padded = HistoryDisplayMerge.paddedWindow(startTime, endTime)
            val rows = dao.getIndexRowsBetween(padded.first, padded.last).map {
                HistoryReading(id = it.id, timestamp = it.timestamp, sensorSerial = it.sensorSerial, value = 1f, rawValue = 1f, rate = null)
            }
            val merged = timestampIndex.withIndex { coverage ->
                HistoryDisplayMerge.mergeWindow(rows, preferredSerial, coverage)
            }.filter { it.timestamp in startTime..endTime }
            if (merged.isEmpty()) null else TimelineRangeSummary(merged.size, merged.first().timestamp, merged.last().timestamp)
        }

    /** Bumped when the timestamp index was rebuilt after a rewrite of the store; per-timestamp caches drop on it. */
    fun observeTimelineRewrites(): kotlinx.coroutines.flow.Flow<Long> = timestampIndex.rebuilds

    private fun List<GlucosePoint>.trimTo(startTime: Long, endTime: Long): List<GlucosePoint> {
        if (isEmpty()) return this
        if (first().timestamp >= startTime && last().timestamp <= endTime) return this
        val from = indexOfFirst { it.timestamp >= startTime }.let { if (it < 0) size else it }
        val to = indexOfLast { it.timestamp <= endTime } + 1
        return if (from >= to) emptyList() else subList(from, to).toList()
    }

    
    /**
     * Get the count of stored readings (all sensors).
     */
    suspend fun getReadingCount(): Int {
        return withContext(Dispatchers.IO) {
            try {
                dao.getCount()
            } catch (e: Exception) {
                Log.e(TAG, "Error getting count", e)
                0
            }
        }
    }
    
    /**
     * Get the timestamp of the latest stored reading (any sensor).
     * Returns 0 if no readings exist.
     */
    suspend fun getLatestTimestamp(): Long {
        return withContext(Dispatchers.IO) {
            try {
                dao.getLatestReading()?.timestamp ?: 0L
            } catch (e: Exception) {
                Log.e(TAG, "Error getting latest timestamp", e)
                0L
            }
        }
    }

    /**
     * @param uncertainty credible intervals keyed by [uncertaintyKey]. Callers
     *   that render a chart must pass these — see [withUncertainty]. Stats,
     *   export and notification paths pass nothing on purpose: they consume the
     *   value only, and joining a second table for them would be wasted work.
     */
    private fun mapReadings(
        readings: List<HistoryReading>,
        uncertainty: Map<Long, ReadingUncertainty> = emptyMap(),
        display: Map<Long, ReadingDisplay> = emptyMap()
    ): List<GlucosePoint> {
        val nowMs = System.currentTimeMillis()
        val freezeEnabled = display.isNotEmpty() &&
            runCatching { CalibrationManager.shouldFreezeDisplayedValues() }.getOrDefault(false)
        val graceMs = if (freezeEnabled) ReadingDisplay.sealGraceMs() else 0L
        return readings.map { reading ->
            val sealed = if (!freezeEnabled) null else sealedRecordForLine(reading, display, nowMs, graceMs)
            GlucosePoint(
                value = reading.value,
                time = formatTime(reading.timestamp),
                timestamp = reading.timestamp,
                rawValue = reading.rawValue,
                rate = reading.rate,
                sensorSerial = reading.sensorSerial,
                source = reading.source,
                uncertainty = uncertainty[uncertaintyKey(reading)]?.toGlucoseUncertainty(),
                sealedDisplayValue = sealed?.displayMgdl,
                sealedDisplayViewMode = sealed?.viewMode,
                sealedDisplayRecordedAt = sealed?.recordedAt ?: 0L,
            )
        }
    }

    /**
     * Recorded main values since [startTime], indexed by [displayKey].
     *
     * Not scoped to a sensor: the record describes the minute the dashboard
     * drew, whichever sensor won it. Scoping this by serial is what made a
     * two-sensor store fall back to live derivation for every minute the other
     * sensor owned.
     */
    private suspend fun displayRecordsFor(startTime: Long, endTime: Long = Long.MAX_VALUE): Map<Long, ReadingDisplay> {
        if (!runCatching { CalibrationManager.shouldFreezeDisplayedValues() }.getOrDefault(false)) {
            return emptyMap()
        }
        return runCatching { displayDao.getBetween(ReadingDisplay.minuteOf(startTime), endTime).indexedDisplay() }
            .getOrDefault(emptyMap())
    }

    private fun List<ReadingDisplay>.indexedDisplay(): Map<Long, ReadingDisplay> =
        if (isEmpty()) emptyMap() else associateBy { displayKey(it.timestamp) }

    /**
     * Intervals are keyed by sensor and **minute**, not by exact timestamp.
     *
     * A reading's millisecond does not survive the native round trip — the
     * driver writes `sampleMs / 1000` and the sync reads back `sec * 1000` — so
     * matching on equality silently dropped the interval for every reading
     * whose time was not already second-aligned, which is most of them. At one
     * reading a minute the bucket is still unambiguous.
     *
     * A reading with no matching row keeps a null uncertainty, which is what
     * every pre-existing reading has.
     */
    private fun uncertaintyKey(timestamp: Long, sensorSerial: String): Long =
        (timestamp / 60_000L) * 31L + sensorSerial.hashCode()

    private fun uncertaintyKey(reading: HistoryReading): Long =
        uncertaintyKey(reading.timestamp, reading.sensorSerial)

    private fun uncertaintyKey(row: ReadingUncertainty): Long =
        uncertaintyKey(row.timestamp, row.sensorSerial)

    private fun List<ReadingUncertainty>.indexed(): Map<Long, ReadingUncertainty> =
        if (isEmpty()) emptyMap() else associateBy { uncertaintyKey(it) }

    /** Blocking uncertainty lookup for the suspend query paths. */
    private suspend fun uncertaintyFor(
        serials: List<String>,
        startTime: Long
    ): Map<Long, ReadingUncertainty> =
        runCatching { uncertaintyDao.getForSensors(serials, startTime).indexed() }
            .getOrDefault(emptyMap())

    /**
     * Drops every stored interval for a sensor.
     *
     * Called when the algorithm changes away from one that estimates
     * uncertainty: the stored bands describe values that are about to be
     * replaced, and leaving them would draw a V2 ribbon around a stock line
     * until the rebuild happens to overwrite them.
     */
    suspend fun clearUncertaintyForSensor(serial: String) {
        val serials = resolveQuerySensorSerials(serial).ifEmpty { listOf(serial) }
        runCatching { uncertaintyDao.deleteForSensors(serials) }
            .onFailure { Log.w(TAG, "clearUncertaintyForSensor failed for $serial", it) }
    }

    // A report may begin between two sealed samples. Include the left
    // endpoint for ownership only, then trim by the actual reading time.
    private fun statsQueryStart(startTime: Long) =
        ReadingDisplay.minuteOf(startTime) - MainSensorOwnership.MAX_SAMPLE_SPAN_MS

    /**
     * The current merge can have an entirely different cadence. Overlay the
     * recorded samples using their own source rows, including those absent
     * from the merge. Keep the ordinary merge outside recorded coverage.
     */
    private fun statsHistory(
        readings: List<HistoryReading>,
        preferredSerial: String?,
        display: Map<Long, ReadingDisplay>,
        nowMs: Long,
        graceMs: Long,
        startTime: Long,
    ): List<GlucosePoint> {
        if (display.isEmpty()) {
            val first = readings.indexOfFirst { it.timestamp >= startTime }
            if (first < 0) return emptyList()
            return mergeQueryReadings(readings.subList(first, readings.size), preferredSerial)
                .map { mapReadingForStats(it, null) }
        }
        val merged = HistoryDisplayMerge.mergeReadings(readings, preferredSerial) { sources ->
            // Keep a break even when replica deduplication discarded the
            // named source. Only surviving, matching rows can supply a value.
            val owners = HashMap<Long, String?>()
            for (record in display.values) {
                if (record.hasOwner && record.isSealedAt(nowMs, graceMs)) owners[record.timestamp] = null
            }
            for (reading in sources) {
                val record = sealedOwnerForLine(reading, display, nowMs, graceMs) ?: continue
                owners[record.timestamp] = record.sensorSerial
            }
            MainSensorOwnership(owners, nowMs, graceMs)
        }
        return merged.mapNotNull { reading ->
            if (reading.timestamp < startTime) return@mapNotNull null
            mapReadingForStats(reading, sealedRecordForLine(reading, display, nowMs, graceMs))
        }
    }

    private fun mapReadingForStats(reading: HistoryReading, sealed: ReadingDisplay?): GlucosePoint {
        return GlucosePoint(
            value = reading.value,
            time = "",
            timestamp = reading.timestamp,
            rawValue = reading.rawValue,
            rate = reading.rate,
            sensorSerial = reading.sensorSerial,
            source = reading.source,
            sealedDisplayValue = sealed?.displayMgdl,
            sealedDisplayViewMode = sealed?.viewMode,
            sealedDisplayRecordedAt = sealed?.recordedAt ?: 0L,
        )
    }

    private fun mapDisplayReadings(
        readings: List<HistoryReading>,
        preferredSerial: String?,
        uncertainty: Map<Long, ReadingUncertainty> = emptyMap(),
        display: Map<Long, ReadingDisplay> = emptyMap()
    ): List<GlucosePoint> {
        // The merge decides ownership from today's facts, and the recorded
        // owner is deliberately NOT applied here. Substituting it per minute
        // shattered the main line: the record is sparse, so the series
        // alternated sensors at every boundary between a recorded minute and
        // an unrecorded one, and GlucosePointSegments breaks the line on a
        // sensor change — holes, fragments, single-minute dots. Freezing who
        // owns a minute is a rendering problem that has to understand the
        // record; it cannot be done by rewriting sensor identity underneath a
        // chart that was not told.
        return mapReadings(
            HistoryDisplayMerge.mergeReadings(readings, preferredSerial),
            uncertainty,
            display
        )
    }

    private fun mergeQueryReadings(
        readings: List<HistoryReading>,
        preferredSerial: String?
    ): List<HistoryReading> {
        return HistoryDisplayMerge.mergeReadings(readings, preferredSerial)
    }

    private fun formatTime(timestamp: Long): String = formatMinute(timestamp)
    
    /**
     * Backfill native history for any sensor that the current UI/session needs and
     * has not yet been merged into Room during this process lifetime.
     */
    suspend fun ensureBackfilled(preferredSerial: String? = null, startTime: Long = 0L) {
        val preferred = (SensorIdentity.resolveAppSensorId(preferredSerial) ?: preferredSerial)
            ?.takeIf { it.isNotBlank() }
        val sensorsToCheck = if (preferred != null) {
            linkedSetOf(preferred)
        } else {
            linkedSetOfSensors(
                Natives.activeSensors(),
                Natives.lastsensorname()
            )
        }.filter { sensor ->
            sensor != IMPORTED_SENSOR_SERIAL && SensorIdentity.shouldUseNativeHistorySync(sensor)
        }
        if (sensorsToCheck.isEmpty()) {
            Log.d(TAG, "No sensors for backfill")
            return
        }

        withContext(Dispatchers.IO) {
            val requestedStart = startTime.coerceAtLeast(0L)
            Log.d(TAG, "Merging native history into Room for sensors=$sensorsToCheck start=$requestedStart")
            for (serial in sensorsToCheck) {
                var shouldBackfill = false
                while (!shouldBackfill) {
                    var alreadyCovered = false
                    backfillLock.withLock {
                        val coveredStart = backfilledSensorStartMs[serial]
                        val lastAttemptStart = backfillAttemptStartMs[serial]
                        val lastAttemptWall = backfillAttemptWallMs[serial] ?: 0L
                        val recentAttemptCovers = lastAttemptStart != null &&
                            lastAttemptStart <= requestedStart &&
                            (System.currentTimeMillis() - lastAttemptWall) < BACKFILL_RETRY_COOLDOWN_MS
                        if (coveredStart != null && coveredStart <= requestedStart) {
                            alreadyCovered = true
                        } else if (recentAttemptCovers) {
                            alreadyCovered = true
                        } else if (!backfillInProgressStartMs.containsKey(serial)) {
                            backfillInProgressStartMs[serial] = requestedStart
                            backfillAttemptStartMs[serial] = requestedStart
                            backfillAttemptWallMs[serial] = System.currentTimeMillis()
                            shouldBackfill = true
                        } else {
                            backfillFinished.awaitUninterruptibly()
                        }
                    }
                    if (alreadyCovered) {
                        break
                    }
                }
                if (!shouldBackfill) {
                    continue
                }
                val success = backfillSensor(serial, startTime)
                backfillLock.withLock {
                    backfillInProgressStartMs.remove(serial)
                    if (success) {
                        val previousStart = backfilledSensorStartMs[serial]
                        backfilledSensorStartMs[serial] = if (previousStart == null) {
                            requestedStart
                        } else {
                            minOf(previousStart, requestedStart)
                        }
                    }
                    backfillFinished.signalAll()
                }
                if (success) {
                    // Fold any overlapping imported history into this real sensor.
                    reconcileImportedIntoSensor(serial)
                }
            }
        }
    }

    /**
     * Backfill a single sensor's data from the native layer.
     */
    private suspend fun backfillSensor(serial: String, requestedStartTimeMs: Long): Boolean {
        try {
            val roomSerial = SensorIdentity.resolveRoomStorageSensorId(serial) ?: serial
            val readingSource = if (CloneSensorRegistry.isCloneSensor(roomSerial)) {
                GlucoseReadingSource.forCloneTransport(
                    CloneSensorRegistry.transportForSensor(roomSerial)
                )
            } else {
                GlucoseReadingSource.SENSOR
            }
            val startSec = resolveNativeBackfillStartSec(serial, requestedStartTimeMs)
            val rawHistory = loadNativeHistory(serial, startSec)
            if (rawHistory == null) {
                Log.d(TAG, "Native history for $serial returned null from start=$startSec")
                return false
            }

            val readings = ArrayList<HistoryReading>(NATIVE_BACKFILL_INSERT_CHUNK)
            var storedCount = 0
            for (i in rawHistory.indices step 3) {
                if (i + 2 >= rawHistory.size) break

                val timeSec = rawHistory[i]
                val valueAutoRaw = rawHistory[i + 1]
                val valueRawRaw = rawHistory[i + 2]

                // Values from native are in mg/dL * 10
                if (timeSec < startSec) continue
                val value = valueAutoRaw / 10f
                val rawValue = valueRawRaw / 10f

                if (value > 0 || rawValue > 0) {
                    // Never split a minute across chunks: the second would replace
                    // the first's row of it, and with it a Libre's History value.
                    if (HistoryBucketReplacement.mayCloseChunk(
                            readings, timeSec * 1000L, NATIVE_BACKFILL_INSERT_CHUNK, SENSOR_MINUTE_BUCKET_MS,
                        )
                    ) {
                        storedCount += insertBackfillChunk(serial, readings)
                        readings.clear()
                    }
                    readings.add(HistoryReading(
                        timestamp = timeSec * 1000L,
                        sensorSerial = roomSerial,
                        value = value,
                        rawValue = rawValue,
                        rate = 0f, // Rate not available from history
                        source = readingSource,
                    ))
                }
            }

            if (readings.isNotEmpty()) {
                storedCount += insertBackfillChunk(serial, readings)
                readings.clear()
            }
            if (storedCount > 0) {
                Log.d(TAG, "Backfilled $storedCount readings from native for sensor $serial start=$startSec")
            } else {
                Log.d(TAG, "Backfill for $serial completed with 0 readings")
            }
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error backfilling sensor $serial", e)
            return false
        }
    }

    private suspend fun insertBackfillChunk(serial: String, readings: List<HistoryReading>): Int {
        if (readings.isEmpty()) return 0
        val filteredReadings = filterDeletedReadings(readings)
        if (filteredReadings.isEmpty()) return 0
        val roomSerial = filteredReadings.firstOrNull()?.sensorSerial
            ?: SensorIdentity.resolveRoomStorageSensorId(serial)
            ?: serial
        val collapsedCount = HistoryBucketReplacement
            .collapseReadings(filteredReadings, SENSOR_MINUTE_BUCKET_MS)
            .size
        return if (storeReadingsReplacingSensorBuckets(roomSerial, filteredReadings, SENSOR_MINUTE_BUCKET_MS)) {
            collapsedCount
        } else {
            0
        }
    }

    private suspend fun resolveNativeBackfillStartSec(serial: String, requestedStartTimeMs: Long): Long {
        val requestedStart = requestedStartTimeMs.coerceAtLeast(0L)
        val oldest = getOldestTimestampForSensor(serial)
        val latest = getLatestTimestampForSensor(serial)
        val startMs = when {
            latest <= 0L -> requestedStart
            requestedStart > 0L && (oldest <= 0L || oldest > requestedStart + HISTORY_COVERAGE_TOLERANCE_MS) -> requestedStart
            else -> (latest - NATIVE_BACKFILL_OVERLAP_MS).coerceAtLeast(0L)
        }
        return startMs / 1000L
    }

    private fun loadNativeHistory(serial: String, startSec: Long): LongArray? {
        val queryNames = SensorIdentity.resolveNativeHistorySensorNames(serial)
            .ifEmpty { listOf(serial) }
        for (queryName in queryNames) {
            val exact = try {
                Natives.getGlucoseHistoryForSensor(queryName, startSec)
            } catch (_: Throwable) {
                null
            }
            if (exact != null) {
                return exact
            }
        }
        return null
    }

    /**
     * Delete all Room history for a specific sensor.
     * Used before re-syncing after localReplay — since the DAO uses IGNORE on
     * conflict, recalibrated values with unchanged timestamps would be silently
     * skipped. Deleting first forces a clean re-insert.
     */
    suspend fun deleteForSensor(serial: String) {
        val ticket = batchWriter.ticket()
        withContext(Dispatchers.IO) {
            try {
                batchWriter.exclusive {
                    dao.deleteForSensor(serial)
                    batchWriter.discard(listOf(serial), ticket)
                }
                Log.d(TAG, "Deleted Room data for sensor $serial")
            } catch (e: Exception) {
                Log.e(TAG, "Error deleting data for sensor $serial", e)
            }
        }
    }

    /**
     * Forget a removed sensor's glucose history: readings, uncertainty bands and
     * the recorded display values, under every id the rows may have been stored
     * with. Unlike [deleteForSensor] nothing re-syncs afterwards — the sensor is
     * no longer in [tk.glucodata.Natives.activeSensors], which is what the sync
     * iterates — so this is the deletion the "Delete glucose history" checkbox
     * promises. Returns the serials that were cleared.
     */
    suspend fun deleteAllHistoryForSensor(serial: String): List<String> {
        val targets = historyDeletionTargets(
            serial,
            resolveQuerySensorSerials(serial),
            SensorIdentity.resolveNativeHistorySensorNames(serial),
        )
        if (targets.isEmpty()) return emptyList()
        val ticket = batchWriter.ticket()
        withContext(Dispatchers.IO) {
            try {
                batchWriter.exclusive {
                    database.withTransaction {
                        deleteHistoryRows(targets)
                    }
                    batchWriter.discard(targets, ticket)
                }
                Log.i(TAG, "Deleted all Room history for sensor $serial as $targets")
            } catch (e: Exception) {
                Log.e(TAG, "Error deleting all history for sensor $serial", e)
            }
        }
        return targets
    }

    /**
     * Clears every glucose reading, with the uncertainty bands and recorded display values that
     * hang off them, and tombstones each row first. A sensor that keeps its own history (every
     * native one) is read back into Room on the next sync, and so is a driver that re-pulls on
     * reconnect; the tombstones are what the per-reading delete already uses to refuse that.
     * Nothing outside the reading tables is touched: the journal, its libraries and the
     * settings stay.
     *
     * Does not ask the UI to refresh; the caller does, once it has cleared whatever else it is
     * clearing.
     *
     * @param unwritten readings that were accepted but have no row yet; tombstoned like the rest
     * @return how many readings were removed
     */
    suspend fun clearAllReadings(unwritten: List<HistoryReading> = emptyList()): Int = withContext(Dispatchers.IO) {
        val removed = database.withTransaction {
            val count = dao.getCount()
            val deletedAt = System.currentTimeMillis()
            dao.tombstoneAllReadings(deletedAt)
            if (unwritten.isNotEmpty()) {
                dao.insertDeletedReadings(
                    unwritten.map { DeletedHistoryReading(it.timestamp, it.sensorSerial, deletedAt) }
                )
            }
            displayDao.deleteAll()
            uncertaintyDao.deleteAll()
            dao.deleteAllReadings()
            count
        }
        releasedAt.clear()
        Log.i(TAG, "Cleared $removed readings")
        removed
    }

    /** What [deleteReading] removed, for [restoreDeletedReading] to put back exactly. */
    class DeletedReading internal constructor(
        val timestamp: Long,
        internal val rows: List<HistoryReading>,
        /** Tombstones this delete added; ones already there before it stay on undo. */
        internal val addedTombstoneSerials: List<String>,
    ) {
        val removedCount: Int get() = rows.size
    }

    suspend fun deleteReading(timestamp: Long, sensorSerial: String): DeletedReading? {
        if (timestamp <= 0L || sensorSerial.isBlank()) return null
        val serials = resolveQuerySensorSerials(sensorSerial).ifEmpty { listOf(sensorSerial) }
        if (serials.isEmpty()) return null
        val ticket = batchWriter.ticket()

        return withContext(Dispatchers.IO) {
            try {
                val deleted = batchWriter.exclusive {
                    deleteReadingRows(serials, timestamp).also {
                        val minute = timestamp / SENSOR_MINUTE_BUCKET_MS
                        batchWriter.discard((serials + sensorSerial).distinct(), ticket) {
                            it.timestamp / SENSOR_MINUTE_BUCKET_MS == minute
                        }
                    }
                }
                UiRefreshBus.requestDataRefresh()
                Log.d(TAG, "Deleted reading at $timestamp for serials=$serials removed=${deleted.removedCount}")
                deleted
            } catch (e: Exception) {
                Log.e(TAG, "Error deleting reading at $timestamp for $sensorSerial", e)
                null
            }
        }
    }

    /** Undoes one [deleteReading]: its rows come back and its tombstones go. */
    suspend fun restoreDeletedReading(deleted: DeletedReading) {
        val ticket = batchWriter.ticket()
        withContext(Dispatchers.IO) {
            try {
                batchWriter.exclusive {
                    restoreReadingRows(deleted)
                    deleted.rows.groupBy(HistoryReading::sensorSerial).forEach { (serial, rows) ->
                        batchWriter.supersede(serial, rows.map(HistoryReading::timestamp), ticket)
                    }
                }
                UiRefreshBus.requestDataRefresh()
                Log.d(TAG, "Restored reading at ${deleted.timestamp} rows=${deleted.removedCount}")
            } catch (e: Exception) {
                Log.e(TAG, "Error restoring reading at ${deleted.timestamp}", e)
            }
        }
    }

    /** The store half of [deleteReading]: tombstone and remove, remembering what went. */
    internal suspend fun deleteReadingRows(serials: List<String>, timestamp: Long): DeletedReading =
        database.withTransaction {
            val rows = dao.getReadingsAtTimestamp(serials, timestamp)
            val alreadyTombstoned = dao.getDeletedSerialsAtTimestamp(serials, timestamp).toSet()
            val deletedAt = System.currentTimeMillis()
            dao.insertDeletedReadings(
                serials.map { serial ->
                    DeletedHistoryReading(
                        timestamp = timestamp,
                        sensorSerial = serial,
                        deletedAt = deletedAt
                    )
                }
            )
            dao.deleteReadingsAtTimestamp(serials, timestamp)
            DeletedReading(
                timestamp = timestamp,
                rows = rows,
                addedTombstoneSerials = serials.filterNot { it in alreadyTombstoned },
            )
        }

    /** The store half of [restoreDeletedReading]. */
    internal suspend fun restoreReadingRows(deleted: DeletedReading) {
        database.withTransaction {
            if (deleted.addedTombstoneSerials.isNotEmpty()) {
                dao.deleteTombstonesAtTimestamp(deleted.addedTombstoneSerials, deleted.timestamp)
            }
            if (deleted.rows.isNotEmpty()) dao.insertAll(deleted.rows)
        }
        // The rows return under their old ids, below the index's max id, so its delta never
        // sees them; paired with another delete, count and extents can even match its own. Only
        // a rebuild is sure to have them.
        timestampIndex.invalidate()
    }

    suspend fun deleteReadingsForSensorAfter(sensorSerial: String, timestampExclusive: Long): Int {
        if (timestampExclusive <= 0L || sensorSerial.isBlank()) return 0
        val serials = resolveQuerySensorSerials(sensorSerial).ifEmpty { listOf(sensorSerial) }
        if (serials.isEmpty()) return 0
        val ticket = batchWriter.ticket()

        return withContext(Dispatchers.IO) {
            try {
                val removedCount = batchWriter.exclusive {
                    dao.deleteReadingsForSensorsAfter(serials, timestampExclusive).also {
                        batchWriter.discard(serials, ticket) { it.timestamp > timestampExclusive }
                    }
                }
                if (removedCount > 0) {
                    UiRefreshBus.requestDataRefresh()
                    Log.w(TAG, "Deleted $removedCount future readings for serials=$serials after $timestampExclusive")
                }
                removedCount
            } catch (e: Exception) {
                Log.e(TAG, "Error deleting future readings for $sensorSerial after $timestampExclusive", e)
                0
            }
        }
    }





    /** One minute of the main line, as it was actually put in front of the user. */
    data class PresentedMinute(
        val minuteMs: Long,
        val displayMgdl: Float,
        val sensorSerial: String,
        val viewMode: Int,
        val previousMainMinuteMs: Long? = null,
    )

    /**
     * Records the main value for minutes the user has actually been shown.
     *
     * Presentation is the only writer. A background pass over stored readings
     * cannot produce a record, because the decision it would have to reproduce
     * is not reproducible: [HistoryDisplayMerge] ranks sensors by how recently
     * each last read and builds coverage segments out of whatever readings exist
     * at query time, so one sensor reading again tomorrow, or one late backfill
     * row landing inside a fifteen-minute gap, changes who owns a minute from
     * last week. Replaying it later yields a plausible answer with no way to
     * tell when it is wrong. Capturing the output as it is drawn has nothing to
     * reproduce.
     *
     * Only what was **visible** may be recorded. A minute the chart queried,
     * prefetched or held off-screen was presented to nobody, and recording it
     * would be the same backdating a background pass does, triggered by a scroll
     * instead. Enforcing that is the caller's job — see [PresentedMinuteRecorder].
     *
     * A minute older than the grace window freezes on first presentation:
     * nothing was on screen for it before, so the first time it is shown is the
     * only honest answer, and it must not move afterwards. A minute still inside
     * the window is revised, because it is still settling — by a calibration
     * change or a view-mode switch alike, so it seals as it was last shown.
     * Which of the two happens is decided by the database rather than here — see
     * [ReadingDisplayDao.reviseIfUnsealed].
     *
     * @param calibrationRevision the revision the presented values were resolved
     *   under. A write from an older one is refused, inside the transaction, so
     *   it either lands before [releaseRecordsMadeUnderCalibration] runs or not
     *   at all: a chart still drawing a calibration that has just gone must not
     *   put its value back.
     * @return newly inserted minutes, or null if disabled, stale or the transaction failed.
     */
    suspend fun recordPresentedMinutes(
        entries: List<PresentedMinute>,
        calibrationRevision: Long? = null,
        selectionRevision: Long? = null,
    ): Int? {
        if (entries.isEmpty()) return 0
        if (!runCatching { CalibrationManager.shouldFreezeDisplayedValues() }.getOrDefault(false)) {
            return null
        }
        return withContext(Dispatchers.IO) {
            try {
                val nowMs = System.currentTimeMillis()
                val fingerprints = HashMap<String, Long>()
                val rows = entries.mapNotNull { entry ->
                    if (!entry.displayMgdl.isFinite() || entry.displayMgdl <= 0f) return@mapNotNull null
                    val serial = entry.sensorSerial.trim().takeIf { it.isNotEmpty() }
                        ?: return@mapNotNull null
                    ReadingDisplay(
                        timestamp = ReadingDisplay.minuteOf(entry.minuteMs),
                        sensorSerial = serial,
                        displayMgdl = entry.displayMgdl,
                        viewMode = entry.viewMode,
                        calibrationFingerprint = fingerprints.getOrPut(serial) {
                            runCatching {
                                CalibrationManager.getIntegratedCalibrationFingerprint(
                                    serial,
                                    entry.viewMode == 1 || entry.viewMode == 3
                                )
                            }.getOrDefault(0L)
                        },
                        recordedAt = nowMs,
                    )
                }
                if (rows.isEmpty()) return@withContext 0

                val (inserted, revised, acceptedCount) = database.withTransaction {
                    if (selectionRevision != null && selectionRevision != tk.glucodata.MultiSensorSelection.revision.value) {
                        return@withTransaction null
                    }
                    if (!CalibrationManager.canPresent(calibrationRevision ?: CalibrationManager.revision.value)) {
                        return@withTransaction null
                    }
                    val writeTime = System.currentTimeMillis()
                    val graceMs = ReadingDisplay.sealGraceMs()
                    val padding = MainSensorOwnership.MAX_SAMPLE_SPAN_MS
                    val existing = displayDao.presentationSlots(
                        rows.minOf { it.timestamp } - padding, rows.maxOf { it.timestamp } + padding,
                    )
                    displayDao.applyPresentation(rows, existing, writeTime, graceMs, viewport = entries)
                } ?: return@withContext null
                // No data refresh here. Recording a presentation changes nothing
                // that is displayed — the value written is the value already on
                // screen — and requesting one after every newly presented minute
                // reloaded the whole history each time the chart drew a new
                // minute, which rebuilt the chart, which presented, which
                // recorded. That loop is what a 200MB GC per cycle looked like.
                // Ownership catches up with the record on the next peer emission.
                // tk.glucodata.Log, not android.util.Log: only the former reaches
                // the trace ring the exported log is built from. A 20k-line trace
                // of a run where this had supposedly executed contained nothing
                // from this class, because nothing here could be seen.
                tk.glucodata.Log.i(
                    TAG,
                    "presented ${entries.size} minutes: inserted=$inserted revised=$revised " +
                        "unchanged=${acceptedCount - inserted - revised} rejected=${entries.size - acceptedCount}"
                )
                inserted
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                tk.glucodata.Log.e(TAG, "Failed recording presented minutes: ${e.message}")
                Log.e(TAG, "Failed recording presented minutes", e)
                null
            }
        }
    }

    /**
     * Takes back what a calibration wrote into the record after the fact, when
     * that calibration is removed or changed.
     *
     * A minute older than the grace window seals on first presentation. If a
     * calibration added for the past is in force at that moment, the minute
     * seals with a number that only that calibration ever produced, and removing
     * the calibration used to leave it there for good: a stretch of the main line
     * sitting a calibration's offset away from the sensor, with the minutes that
     * already had a record showing through it. A driver rewrite makes that worse
     * in a two-sensor store, because it releases one sensor's minutes and leaves
     * holes along exactly that sensor's ownership.
     *
     * Only those minutes are released: from before the moment the calibration
     * was added, and recorded since. That is its arrival, not the point's own
     * timestamp: the point can sit anywhere in the past and reaches the minutes
     * after it. A minute recorded before it arrived never carried it.
     * A minute lived through while it was in force was shown that way as it
     * happened, and stays, and so does one recorded while it was switched off,
     * which was never under it. The lock does not apply, since it protects what was
     * seen, and this is a value that no longer has any standing. Released minutes
     * follow their recorded sensor's recalculated line until next presented.
     *
     * @param addedAt when the calibration appeared on this device.
     * @param pointSwitches when it was switched, as [CalibrationPointSwitches] has them.
     * @return how many minutes were released.
     */
    internal data class ReleasedDisplayRecords(
        val count: Int,
        val earliestMinuteMs: Long,
    )

    suspend fun releaseRecordsMadeUnderCalibration(
        sensorId: String,
        addedAt: Long,
        rawLane: Boolean,
        autoLane: Boolean,
        pointSwitches: List<Long> = emptyList(),
    ): Int = releaseRecordsMadeUnderCalibrationWithSpan(
        sensorId = sensorId,
        addedAt = addedAt,
        rawLane = rawLane,
        autoLane = autoLane,
        pointSwitches = pointSwitches,
    ).count

    internal suspend fun releaseRecordsMadeUnderCalibrationWithSpan(
        sensorId: String,
        addedAt: Long,
        rawLane: Boolean,
        autoLane: Boolean,
        pointSwitches: List<Long> = emptyList(),
    ): ReleasedDisplayRecords = withContext(Dispatchers.IO) {
        val invalidated = HashMap<Long, Long>()
        val result = database.withTransaction {
            val candidates = displayDao.getWrittenAfterTheFact(addedAt)
            val minutes = RecordedDisplayVoiding.minutesOfCalibratedLane(
                candidates, sensorId, rawLane, autoLane, pointSwitches,
            )
            if (minutes.isNotEmpty()) {
                val keys = minutes.toHashSet()
                for (row in candidates) {
                    if (row.timestamp in keys) invalidated[row.timestamp] = row.recordedAt
                }
            }
            val released = minutes.chunked(500).sumOf { displayDao.releaseValues(it) }
            ReleasedDisplayRecords(
                count = released,
                earliestMinuteMs = if (released > 0) minutes.minOrNull() ?: 0L else 0L,
            )
        }
        releasedAt.putAll(invalidated)
        tk.glucodata.Log.i(
            TAG,
            "calibration of $sensorId added at $addedAt is gone: released ${result.count} minutes recorded under it"
        )
        result
    }

    /**
     * The main-sensor ownership for the live tail and optional older chart window.
     *
     * Only sealed records carry an opinion; everywhere else the predicate says
     * nothing and the live merge stands. See [MainSensorOwnership].
     */
    suspend fun mainSensorOwnership(
        startTime: Long,
        nowMs: Long = System.currentTimeMillis(),
        olderWindow: LongRange? = null,
    ): MainSensorOwnership {
        if (!runCatching { CalibrationManager.shouldFreezeDisplayedValues() }.getOrDefault(false)) {
            return MainSensorOwnership.NONE
        }
        val recorded = withContext(Dispatchers.IO) {
            runCatching {
                val padding = MainSensorOwnership.MAX_SAMPLE_SPAN_MS
                val live = displayDao.mainLineOwners(ReadingDisplay.minuteOf(startTime) - padding)
                val older = olderWindow?.let {
                    displayDao.mainLineOwnersBetween(ReadingDisplay.minuteOf(it.first) - padding, it.last + padding)
                }.orEmpty()
                (older.asSequence() + live.asSequence()).associate { it.timestamp to it.sensorSerial }
            }.getOrDefault(emptyMap())
        }
        // The extra anchors are context, not another loaded chart range.
        val windows = olderWindow?.let { listOf(it, startTime..Long.MAX_VALUE) }
        return MainSensorOwnership(recorded, nowMs, ReadingDisplay.sealGraceMs(), windows)
    }

    /**
     * The recorded value for [reading], if the record is about this reading.
     *
     * A record says "sensor X showed V at minute M". V belongs on X's line and
     * nowhere else. Attached by minute alone it landed on whichever sensor's
     * reading the merge produced for that minute — so after a swap, the new
     * main's line snapped to the old main's recorded numbers wherever the
     * calibrated lane consulted the record, with a cliff where the records
     * stopped. Statistics also use this check to find the original source row.
     */
    private fun sealedRecordForLine(
        reading: HistoryReading,
        display: Map<Long, ReadingDisplay>,
        nowMs: Long,
        graceMs: Long,
    ): ReadingDisplay? = sealedOwnerForLine(reading, display, nowMs, graceMs)?.takeIf { it.isUsable }

    private fun sealedOwnerForLine(
        reading: HistoryReading,
        display: Map<Long, ReadingDisplay>,
        nowMs: Long,
        graceMs: Long,
    ): ReadingDisplay? {
        val record = display[displayKey(reading.timestamp)] ?: return null
        if (!record.hasOwner || !record.isSealedAt(nowMs, graceMs)) return null
        if (!SensorIdentity.matches(reading.sensorSerial, record.sensorSerial)) return null
        return record
    }

    /**
     * The recorded main value's key: the minute, and nothing else.
     *
     * It used to mix the sensor in — `(minute * 31) + sensorSerial.hashCode()`
     * — which made the record per-sensor and therefore unable to say which
     * sensor the dashboard actually showed. See [ReadingDisplay].
     */
    private fun displayKey(timestamp: Long): Long = ReadingDisplay.minuteOf(timestamp)

    private fun linkedSetOfSensors(
        activeSensors: Array<String?>?,
        mainSensor: String?,
        preferredSerial: String? = null
    ): LinkedHashSet<String> {
        val result = LinkedHashSet<String>()
        activeSensors?.forEach { serial ->
            (SensorIdentity.resolveAppSensorId(serial) ?: serial)
                ?.takeIf { it.isNotBlank() }
                ?.let(result::add)
        }
        (SensorIdentity.resolveAppSensorId(mainSensor) ?: mainSensor)
            ?.takeIf { it.isNotBlank() }
            ?.let(result::add)
        (SensorIdentity.resolveAppSensorId(preferredSerial) ?: preferredSerial)
            ?.takeIf { it.isNotBlank() }
            ?.let(result::add)
        return result
    }
}
