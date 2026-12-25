package tk.glucodata.data

import android.util.Log
import androidx.annotation.Keep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tk.glucodata.Applic
import tk.glucodata.BatteryTrace
import tk.glucodata.CloneSensorRegistry
import tk.glucodata.GlucoseReadingSource
import tk.glucodata.Natives
import tk.glucodata.SensorIdentity
import tk.glucodata.UiRefreshBus
import java.util.concurrent.ConcurrentHashMap
import java.util.LinkedHashSet

/**
 * Singleton that synchronizes native glucose history with the Room database.
 *
 * Multi-sensor: Iterates ALL active sensors via [Natives.activeSensors] and syncs
 * each one independently using [Natives.getGlucoseHistoryForSensor]. Each reading
 * is tagged with its sensor serial so data from different sensors coexists in the
 * same Room table without conflict.
 *
 * NO MORE clearAllTables() — sensor switching is handled by querying the appropriate
 * sensorSerial, not by destroying and rebuilding the database.
 */
object HistorySync {

    private const val TAG = "HistorySync"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val historyRepository = HistoryRepository(Applic.app)

    // Track if we've done the initial full sync this session
    @Volatile
    private var initialSyncDone = false

    // Per-sensor backfill stability tracking.
    // Key = sensor serial, Value = (lastReadingCount, stableCount).
    private val sensorStability = ConcurrentHashMap<String, Pair<Int, Int>>()
    private val sensorLastSyncTimeMs = ConcurrentHashMap<String, Long>()
    private val sensorSyncInProgress = ConcurrentHashMap.newKeySet<String>()
    private val sensorSyncCoalescer = SensorSyncCoalescer()
    private val sensorLastFullMergeTimeMs = ConcurrentHashMap<String, Long>()
    private val sensorDelayedFullMergePending = ConcurrentHashMap.newKeySet<String>()
    private val sensorResetPreserveUntilMs = ConcurrentHashMap<String, Long>()
    /** Libre 1/2: the sensor's history timestamps as of its last stored sync. */
    private val sensorKnownHistory = ConcurrentHashMap<String, Set<Long>>()
    private const val STABLE_THRESHOLD = 2
    private const val STABLE_GROWTH_TOLERANCE = 2

    private val syncGate = Mutex()
    private val syncRequestLock = Any()
    @Volatile
    private var syncInProgress = false
    @Volatile
    private var pendingForceFull = false

    // Throttle: keep active-dashboard sync responsive enough for reconnect/backfill,
    // but still avoid hammering native history on every 3-second UI tick.
    @Volatile
    private var lastSyncTimeMs = 0L
    private const val MIN_FULL_SYNC_INTERVAL_MS = 5_000L
    private const val MIN_INCR_SYNC_INTERVAL_MS = 3_000L
    private const val MIN_FULL_MERGE_INTERVAL_MS = 30_000L

    // Incremental overlap: keep a generous window so reconnect/vendor repair work
    // does not leave permanent holes, while still avoiding all-history rescans.
    private const val INCREMENTAL_OVERLAP_MS = 6 * 60 * 60 * 1000L
    private const val RECENT_SYNC_BUCKET_MS = NativeWindowSyncRunner.RECENT_SYNC_BUCKET_MS
    private const val HISTORY_LANE_PREFS = "history_sync_libre_history_lane"
    private const val DESTRUCTIVE_RESYNC_RESET_GAP_MS = 60 * 60 * 1000L
    private const val RESET_PRESERVE_WINDOW_MS = 10 * 60 * 1000L
    private const val NATIVE_SYNC_INSERT_CHUNK = 1_000

    /**
     * Sync data from native layer to Room for ALL active sensors.
     *
     * Adaptive sync strategy per sensor:
     * - Explicit force-full calls still sync all data from time 0.
     * - Ordinary calls sync from the stored Room tail when Room already has this sensor.
     * - Empty sensors keep doing full syncs until BLE backfill stabilizes
     *   (same reading count for [STABLE_THRESHOLD] consecutive full syncs).
     *
     * The DAO uses IGNORE on the (timestamp, sensorSerial) unique index so duplicates
     * from full syncs are handled efficiently.
     */
    @JvmOverloads
    fun syncFromNative(forceFull: Boolean = false) {
        BatteryTrace.bump(
            key = "history.sync.all.request",
            logEvery = 20L,
            detail = if (forceFull) "forceFull=true" else null
        )
        queueSync(forceFull, bypassThrottle = false)
    }

    @JvmStatic
    @JvmOverloads
    fun syncSensorFromNative(serial: String, forceFull: Boolean = false) {
        val canonicalSerial = SensorIdentity.resolveAppSensorId(serial) ?: serial
        if (canonicalSerial.isBlank()) return
        if (!SensorIdentity.shouldUseNativeHistorySync(canonicalSerial)) return

        val now = System.currentTimeMillis()
        val (_, stableCount) = sensorStability[canonicalSerial] ?: Pair(-1, 0)
        val sensorStable = stableCount >= STABLE_THRESHOLD
        val minInterval = if (sensorStable && initialSyncDone) MIN_INCR_SYNC_INTERVAL_MS else MIN_FULL_SYNC_INTERVAL_MS
        val lastSensorSync = sensorLastSyncTimeMs[canonicalSerial] ?: 0L

        if (!forceFull && (now - lastSensorSync) < minInterval) {
            return
        }
        if (!sensorSyncInProgress.add(canonicalSerial)) {
            return
        }

        BatteryTrace.bump(
            key = "history.sync.sensor.request",
            logEvery = 20L,
            detail = "serial=$canonicalSerial forceFull=$forceFull"
        )

        scope.launch {
            try {
                syncGate.withLock {
                    doSyncSensor(canonicalSerial, forceFull)
                    sensorLastSyncTimeMs[canonicalSerial] = System.currentTimeMillis()
                    if (!initialSyncDone) {
                        initialSyncDone = true
                    }
                }
            } finally {
                sensorSyncInProgress.remove(canonicalSerial)
            }
        }
    }

    @JvmStatic
    fun syncRecentSensorFromNative(serial: String, anchorTimeMs: Long) {
        val canonicalSerial = SensorIdentity.resolveAppSensorId(serial) ?: serial
        if (canonicalSerial.isBlank() || anchorTimeMs <= 0L) return
        if (!SensorIdentity.shouldUseNativeHistorySync(canonicalSerial)) return

        val requestedBucket = NativeWindowSyncRunner.floorToRecentBucket(anchorTimeMs)
        val initialRun = sensorSyncCoalescer.enqueueLive(canonicalSerial, requestedBucket) ?: return

        BatteryTrace.bump(
            key = "history.sync.sensor.live.request",
            logEvery = 20L,
            detail = "serial=$canonicalSerial bucket=$requestedBucket"
        )

        launchSensorSync(canonicalSerial, initialRun, logLabel = null)
    }

    /**
     * Copy native history from [startTimeMs] on into Room, for a driver whose
     * backfill landed behind the live edge. Neither the live sync (a few minutes
     * back) nor the incremental one (from Room's newest row, which the live
     * reading has already moved past the gap) reaches that far (#620).
     */
    @JvmStatic
    fun syncSensorWindowFromNative(serial: String, startTimeMs: Long) {
        val canonicalSerial = SensorIdentity.resolveAppSensorId(serial) ?: serial
        if (canonicalSerial.isBlank()) return
        if (!SensorIdentity.shouldUseNativeHistorySync(canonicalSerial)) return

        val clampedStartMs = startTimeMs.coerceAtLeast(0L)
        val initialRun = sensorSyncCoalescer.enqueueWindow(canonicalSerial, clampedStartMs) ?: return

        BatteryTrace.bump(
            key = "history.sync.sensor.window.request",
            logEvery = 20L,
            detail = "serial=$canonicalSerial start=${initialRun.startMs}"
        )

        launchSensorSync(canonicalSerial, initialRun, logLabel = "Window sync")
    }

    private fun launchSensorSync(
        canonicalSerial: String,
        initialRun: SensorSyncCoalescer.SyncRun,
        logLabel: String?,
    ) {
        scope.launch {
            NativeWindowSyncRunner.drainSync(
                serial = canonicalSerial,
                initialRun = initialRun,
                coalescer = sensorSyncCoalescer,
                withGate = { block -> syncGate.withLock { block() } },
                syncWindow = { startMs ->
                    doSyncSensorWindow(canonicalSerial, startMs / 1000L).also { outcome ->
                        if (logLabel != null) {
                            Log.i(TAG, "$logLabel [$canonicalSerial] from $startMs: $outcome")
                        }
                    }
                },
            )
        }
    }

    private fun queueSync(forceFull: Boolean, bypassThrottle: Boolean) {
        val now = System.currentTimeMillis()

        synchronized(syncRequestLock) {
            if (syncInProgress) {
                if (forceFull) {
                    pendingForceFull = true
                }
                return
            }

            // Determine if ALL sensors have stabilized for throttle interval selection
            val allStable = sensorStability.values.all { (_, stable) -> stable >= STABLE_THRESHOLD }
            val minInterval = if (allStable && initialSyncDone) MIN_INCR_SYNC_INTERVAL_MS else MIN_FULL_SYNC_INTERVAL_MS

            // Throttle: skip if called too frequently (unless it's the first sync, forced,
            // or a queued rerun that arrived while the previous sync was still running).
            if (!bypassThrottle && !forceFull && initialSyncDone && (now - lastSyncTimeMs) < minInterval) {
                return
            }

            syncInProgress = true
        }

        scope.launch {
            try {
                doSyncAllSensors(forceFull)
            } finally {
                var rerunForceFull = false
                synchronized(syncRequestLock) {
                    syncInProgress = false
                    rerunForceFull = pendingForceFull
                    pendingForceFull = false
                }
                if (rerunForceFull) {
                    queueSync(rerunForceFull, bypassThrottle = true)
                }
            }
        }
    }

    /**
     * Sync all active sensors. Iterates [Natives.activeSensors] and syncs each one
     * via [Natives.getGlucoseHistoryForSensor].
     */
    private suspend fun doSyncAllSensors(forceFull: Boolean) {
        syncGate.withLock { syncAllSensorsLocked(forceFull) }
    }

    /** The body of [doSyncAllSensors]; the caller holds [syncGate]. */
    private suspend fun syncAllSensorsLocked(forceFull: Boolean) {
        try {
            BatteryTrace.bump(
                key = "history.sync.all.run",
                logEvery = 20L,
                detail = if (forceFull) "forceFull=true" else null
            )
            val sensorsToSync = linkedSetOfSensors(
                Natives.activeSensors(),
                Natives.lastsensorname()
            ).filter(SensorIdentity::shouldUseNativeHistorySync)
            if (sensorsToSync.isEmpty()) {
                Log.w(TAG, "No active sensors and no main sensor — nothing to sync")
                lastSyncTimeMs = 0L
                return
            }

            for (serial in sensorsToSync) {
                doSyncSensor(serial, forceFull)
            }

            lastSyncTimeMs = System.currentTimeMillis()
            if (!initialSyncDone) {
                initialSyncDone = true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error syncing all sensors: ${e.message}")
        }
    }

    /**
     * Brings Room level with what the sensors hold natively, then runs [block] before any other
     * sync pass can write. "Clear history" runs inside it, for two reasons that one pass of
     * [syncGate] settles:
     *  - A reading the sensor already holds but the periodic sync has not mirrored yet has no
     *    Room row to tombstone, so it would be imported right after the clear. The catch-up
     *    mirrors it first, and the clear tombstones it with the rest.
     *  - A pass already running has filtered its batch against the tombstones that existed when
     *    it started; it must finish before the clear, not write behind it.
     *
     * Drivers that write straight to Room do not take [syncGate]; what they have queued is the
     * business of [HistoryRepository.clearingPendingWrites].
     */
    suspend fun <T> catchUpThen(block: suspend () -> T): T = syncGate.withLock {
        syncAllSensorsLocked(forceFull = false)
        block()
    }

    private fun linkedSetOfSensors(activeSensors: Array<String?>?, mainSensor: String?): LinkedHashSet<String> {
        val result = LinkedHashSet<String>()
        activeSensors?.forEach { serial ->
            (SensorIdentity.resolveAppSensorId(serial) ?: serial)
                ?.takeIf { it.isNotBlank() }
                ?.let(result::add)
        }
        (SensorIdentity.resolveAppSensorId(mainSensor) ?: mainSensor)
            ?.takeIf { it.isNotBlank() }
            ?.let(result::add)
        return result
    }

    /**
     * Sync a single sensor's native data into Room.
     */
    private suspend fun doSyncSensor(
        serial: String,
        forceFull: Boolean,
        /** Rows a destructive resync deleted, so records drawn from them can still be judged. */
        deletedRowsByMinute: Map<Long, HistoryReading>? = null,
    ) {
        try {
            if (!SensorIdentity.shouldUseNativeHistorySync(serial)) {
                Log.d(TAG, "Skipping native sync for driver-owned Room sensor $serial")
                return
            }
            BatteryTrace.bump(
                key = "history.sync.sensor.run",
                logEvery = 20L,
                detail = "serial=$serial forceFull=$forceFull"
            )
            val (lastCount, stableCount) = sensorStability[serial] ?: Pair(-1, 0)
            val sensorStable = stableCount >= STABLE_THRESHOLD
            val latestStoredTimestamp = if (forceFull) 0L else historyRepository.getSyncTailForSensor(serial)

            val baseStartMs: Long
            val isFullSync: Boolean

            if (forceFull || (latestStoredTimestamp <= 0L && (!initialSyncDone || !sensorStable))) {
                // Full sync: first sync, forced, or backfill still in progress for this sensor
                baseStartMs = 0L
                isFullSync = true
            } else {
                // Backfill done for this sensor: incremental only
                baseStartMs = if (latestStoredTimestamp > INCREMENTAL_OVERLAP_MS) {
                    latestStoredTimestamp - INCREMENTAL_OVERLAP_MS
                } else {
                    0L
                }
                isFullSync = false
            }

            val repairKey = SensorIdentity.resolveAppSensorId(serial) ?: serial
            val effectiveStartMs = sensorSyncCoalescer.effectiveStartMs(repairKey, baseStartMs)
            val observedRepairGeneration = sensorSyncCoalescer.repairGeneration(repairKey)
            val startSec = effectiveStartMs / 1000L

            val syncOutcome = doSyncSensorWindow(serial, startSec, deletedRowsByMinute)
            sensorSyncCoalescer.recordExportOutcome(repairKey, effectiveStartMs, syncOutcome, observedRepairGeneration)
            val currentCount = syncOutcome.parsed
            if (currentCount > 0) {
                if (isFullSync) {
                    Log.i(TAG, "Full sync [$serial]: ${currentCount} readings (lastCount=$lastCount, stable=$stableCount)")
                } else if (currentCount > 10) {
                    Log.i(TAG, "Incremental sync [$serial]: ${currentCount} readings")
                }
            }

            // Track backfill progress per sensor
            if (isFullSync && syncOutcome !is ExportOutcome.Failed && syncOutcome !is ExportOutcome.Unavailable) {
                val growth = if (lastCount >= 0) currentCount - lastCount else Int.MAX_VALUE
                if (growth in 0..STABLE_GROWTH_TOLERANCE) {
                    val newStable = stableCount + 1
                    sensorStability[serial] = Pair(currentCount, newStable)
                    if (newStable >= STABLE_THRESHOLD) {
                        Log.i(TAG, "Backfill stabilized [$serial] after $newStable near-stable full syncs ($currentCount readings, growth=$growth)")
                    }
                } else {
                    // New data arrived — reset stability counter for this sensor
                    sensorStability[serial] = Pair(currentCount, 0)
                }
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error syncing sensor $serial: ${e.message}")
        }
    }

    private suspend fun doSyncSensorWindow(
        serial: String,
        requestedStartSec: Long,
        deletedRowsByMinute: Map<Long, HistoryReading>? = null,
    ): ExportOutcome {
        // Libre 1/2 History lands on the stream reading of its own minute, which
        // is ~16 minutes old by then -- and an NFC scan brings hours at once --
        // so any window reaches back to the earliest history this sync has not
        // stored yet. Empty for every other sensor.
        val historyTimestamps = loadNativeHistoryTimestamps(serial, 0L)
        val startSec = startForNewHistory(serial, requestedStartSec, historyTimestamps)
        val rawHistory = loadNativeHistory(serial, startSec)
        if (rawHistory == null) {
            Log.d(TAG, "getGlucoseHistoryForSensor($serial, $startSec) returned null — skipping")
            return ExportOutcome.Unavailable
        }

        val roomSerial = SensorIdentity.resolveRoomStorageSensorId(serial) ?: serial
        val readingSource = GlucoseReadingSource.forCloneTransport(
            CloneSensorRegistry.transportForSensor(serial)
        ).takeIf { CloneSensorRegistry.isCloneSensor(serial) } ?: GlucoseReadingSource.SENSOR

        val outcome = NativeWindowSyncRunner.writeNativeHistoryWindow(
            roomSerial = roomSerial,
            readingSource = readingSource,
            rawHistory = rawHistory,
            startSec = startSec,
            historyTimestamps = historyTimestamps,
            deletedRowsByMinute = deletedRowsByMinute,
            chunkSize = NATIVE_SYNC_INSERT_CHUNK,
            storeChunk = { chunk ->
                storeNativeChunk(roomSerial, chunk, historyTimestamps, deletedRowsByMinute)
            },
            loadStoredByMinute = { exportStartMs ->
                historyRepository.storedReadingsByMinuteForSensor(roomSerial, exportStartMs)
            },
            removeLeftBehind = { leftBehind ->
                historyRepository.removeSensorHistoryLeftBehind(roomSerial, leftBehind)
            },
        )

        if (outcome.wroteAny) {
            UiRefreshBus.requestDataRefresh()
            UiRefreshBus.requestStatusRefresh()
        }
        // A failed write or cleanup leaves the markers where they were, so the
        // next sync reaches back to the same history and tries again.
        if (historyTimestamps.isNotEmpty() && (outcome is ExportOutcome.Success || outcome is ExportOutcome.Empty)) {
            sensorKnownHistory[serial] = historyTimestamps
            markHistoryLaneBackfilled(serial)
        }
        return outcome
    }

    private fun startForNewHistory(serial: String, requestedStartSec: Long, historyTimestamps: Set<Long>): Long =
        LibreHistorySyncWindow.startSec(
            requestedStartSec = requestedStartSec,
            historyTimestamps = historyTimestamps,
            known = sensorKnownHistory[serial],
            backfilled = historyTimestamps.isNotEmpty() && isHistoryLaneBackfilled(serial),
        )

    private fun historyLanePrefs() =
        Applic.app?.getSharedPreferences(HISTORY_LANE_PREFS, android.content.Context.MODE_PRIVATE)

    private fun isHistoryLaneBackfilled(serial: String): Boolean =
        historyLanePrefs()?.getBoolean(serial, false) ?: false

    private fun markHistoryLaneBackfilled(serial: String) {
        val prefs = historyLanePrefs() ?: return
        if (!prefs.getBoolean(serial, false)) prefs.edit().putBoolean(serial, true).apply()
    }

    /**
     * Writes one chunk; for a Libre 1/2 ([historyTimestamps] non-empty) also
     * voids, in the same transaction, records the chunk took off the Stream
     * lane -- history rows that older exports mixed into it.
     */
    private suspend fun storeNativeChunk(
        roomSerial: String,
        readings: List<HistoryReading>,
        historyTimestamps: Set<Long>,
        deletedRowsByMinute: Map<Long, HistoryReading>?,
    ): HistoryRepository.BucketReplaceOutcome =
        historyRepository.replaceSensorBuckets(
            sensorSerial = roomSerial,
            readings = readings,
            bucketDurationMs = RECENT_SYNC_BUCKET_MS,
            historyTimestamps = historyTimestamps,
            deletedRowsByMinute = deletedRowsByMinute,
        )

    /** Libre 1/2 only: the epoch-ms times of the sensor's stored history; empty for every other sensor. */
    private fun loadNativeHistoryTimestamps(serial: String, startSec: Long): Set<Long> {
        val from = (startSec - 1L).coerceAtLeast(0L)
        for (nativeName in SensorIdentity.resolveNativeHistorySensorNames(serial).ifEmpty { listOf(serial) }) {
            val packed = try {
                Natives.getSensorHistoryLane(nativeName, from)
            } catch (_: Throwable) {
                null
            } ?: continue
            val times = HashSet<Long>(packed.size / 2)
            var i = 0
            while (i + 1 < packed.size) {
                times.add(packed[i] * 1000L)
                i += 2
            }
            return times
        }
        return emptySet()
    }

    private fun loadNativeHistory(serial: String, startSec: Long): LongArray? {
        var confirmedEmpty: LongArray? = null
        for (nativeName in SensorIdentity.resolveNativeHistorySensorNames(serial).ifEmpty { listOf(serial) }) {
            val exact = try {
                Natives.getGlucoseHistoryForSensor(nativeName, startSec)
            } catch (_: Throwable) {
                null
            }
            if (exact != null && exact.isNotEmpty()) {
                return exact
            }
            // A known record with no samples in the window answers empty;
            // keep looking under the other aliases before settling for it.
            if (exact != null) confirmedEmpty = exact
        }
        return confirmedEmpty
    }

    /**
     * Force a full resync of ALL active sensors.
     * Useful after vendor history download or sensor data changes.
     *
     * Multi-sensor: NO LONGER clears the entire Room DB. Instead, resets sync
     * state and does a full re-sync for every active sensor. Data from all sensors
     * coexists via the sensorSerial column. The DAO's IGNORE strategy handles
     * duplicates efficiently.
     */
    fun forceFullSync() {
        Log.i(TAG, "forceFullSync() called — resetting sync state for all sensors (NO clearAllTables)")
        lastSyncTimeMs = 0L
        initialSyncDone = false
        sensorStability.clear()
        sensorLastSyncTimeMs.clear()
        syncFromNative(forceFull = true)
    }

    /**
     * Force a full resync of a SPECIFIC sensor with DELETE-then-INSERT.
     *
     * After localReplay(), the native polls[] have been overwritten with
     * recalibrated values, but the Room DB still has the OLD values.
     * Since the DAO uses IGNORE on conflict (timestamp + sensorSerial),
     * a plain re-sync would silently skip the updated values.
     *
     * Fix: DELETE all Room rows for this sensor first, then re-insert from native.
     * This triggers Room's Flow observers so the chart redraws instantly.
     */
    fun forceFullSyncForSensor(serial: String) {
        Log.i(TAG, "forceFullSyncForSensor($serial) — full Room/native resync requested")
        if (!SensorIdentity.shouldUseNativeHistorySync(serial)) {
            Log.i(TAG, "forceFullSyncForSensor($serial) skipped: driver-owned Room history")
            return
        }
        sensorStability.remove(serial)
        sensorLastSyncTimeMs.remove(serial)
        val legacyAliases = SensorIdentity.resolveNativeHistorySensorNames(serial)
        legacyAliases.forEach {
            sensorStability.remove(it)
            sensorLastSyncTimeMs.remove(it)
        }
        lastSyncTimeMs = 0L  // Allow immediate sync
        scope.launch {
            syncGate.withLock {
                val preserveExistingHistory = shouldPreserveExistingHistoryOnFullResync(serial, legacyAliases)
                var deletedRowsByMinute: Map<Long, HistoryReading>? = null
                if (!preserveExistingHistory) {
                    try {
                        // A Libre's records drawn from history rows are judged against
                        // the rows they came from, which this delete removes.
                        if (loadNativeHistoryTimestamps(serial, 0L).isNotEmpty()) {
                            val roomSerial = SensorIdentity.resolveRoomStorageSensorId(serial) ?: serial
                            deletedRowsByMinute = historyRepository.storedReadingsByMinuteForSensor(roomSerial)
                        }
                        historyRepository.deleteForSensor(serial)
                        legacyAliases.forEach { historyRepository.deleteForSensor(it) }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error deleting Room data for $serial before resync: ${e.message}")
                    }
                }
                doSyncSensor(serial, forceFull = true, deletedRowsByMinute = deletedRowsByMinute)
            }
        }
    }

    /**
     * Force a full resync of a SPECIFIC sensor without deleting existing Room rows first.
     *
     * Use this for ordinary sensor switching/history import completion where native history
     * should merge into Room and overwrite only conflicting timestamps. This avoids wiping
     * older Room history when native currently exposes only a recent tail.
     */
    fun mergeFullSyncForSensor(serial: String) {
        val canonicalSerial = SensorIdentity.resolveAppSensorId(serial) ?: serial
        Log.i(TAG, "mergeFullSyncForSensor($canonicalSerial) — full non-destructive Room/native merge requested")
        if (canonicalSerial.isBlank()) {
            return
        }
        if (!SensorIdentity.shouldUseNativeHistorySync(canonicalSerial)) {
            Log.i(TAG, "mergeFullSyncForSensor($canonicalSerial) skipped: driver-owned Room history")
            return
        }

        val now = System.currentTimeMillis()
        val lastFullMerge = sensorLastFullMergeTimeMs[canonicalSerial] ?: 0L
        val elapsedSinceFullMerge = now - lastFullMerge
        if (elapsedSinceFullMerge < MIN_FULL_MERGE_INTERVAL_MS) {
            val delayMs = MIN_FULL_MERGE_INTERVAL_MS - elapsedSinceFullMerge
            Log.d(TAG, "mergeFullSyncForSensor($canonicalSerial) delayed: recent full merge ${elapsedSinceFullMerge}ms ago")
            scheduleDelayedFullMerge(canonicalSerial, delayMs)
            return
        }
        if (!sensorSyncInProgress.add(canonicalSerial)) {
            Log.d(TAG, "mergeFullSyncForSensor($canonicalSerial) delayed: sync already in progress")
            scheduleDelayedFullMerge(canonicalSerial, MIN_FULL_MERGE_INTERVAL_MS)
            return
        }
        sensorLastFullMergeTimeMs[canonicalSerial] = now

        sensorStability.remove(canonicalSerial)
        sensorLastSyncTimeMs.remove(canonicalSerial)
        SensorIdentity.resolveNativeHistorySensorNames(canonicalSerial).forEach {
            sensorStability.remove(it)
            sensorLastSyncTimeMs.remove(it)
        }
        lastSyncTimeMs = 0L
        scope.launch {
            try {
                syncGate.withLock {
                    doSyncSensor(canonicalSerial, forceFull = true)
                    sensorLastSyncTimeMs[canonicalSerial] = System.currentTimeMillis()
                }
            } finally {
                sensorSyncInProgress.remove(canonicalSerial)
            }
        }
    }

    private fun scheduleDelayedFullMerge(serial: String, delayMs: Long) {
        if (!sensorDelayedFullMergePending.add(serial)) {
            return
        }
        scope.launch {
            try {
                delay(delayMs.coerceAtLeast(1L))
                sensorDelayedFullMergePending.remove(serial)
                mergeFullSyncForSensor(serial)
            } finally {
                sensorDelayedFullMergePending.remove(serial)
            }
        }
    }

    /** Resolved by name from [tk.glucodata.HistorySyncAccess], so the name must survive R8. */
    @Keep
    fun markSensorReset(serial: String) {
        if (serial.isBlank()) return
        val deadline = System.currentTimeMillis() + RESET_PRESERVE_WINDOW_MS
        sensorResetPreserveUntilMs[serial] = deadline
        SensorIdentity.resolveNativeHistorySensorNames(serial).forEach { sensorResetPreserveUntilMs[it] = deadline }
    }

    private suspend fun shouldPreserveExistingHistoryOnFullResync(
        serial: String,
        legacyAliases: List<String>
    ): Boolean {
        val candidateSerials = linkedSetOf(serial, *legacyAliases.toTypedArray()).filterNotNull()
        val now = System.currentTimeMillis()
        val resetMarked = candidateSerials.any { candidate ->
            val deadline = sensorResetPreserveUntilMs[candidate] ?: return@any false
            deadline >= now
        }
        if (!resetMarked) {
            return false
        }
        var roomOldest = Long.MAX_VALUE
        var roomNewest = 0L
        var roomCount = 0

        for (candidate in candidateSerials) {
            val count = historyRepository.getReadingCountForSensor(candidate)
            if (count <= 0) continue
            roomCount += count
            val oldest = historyRepository.getOldestTimestampForSensor(candidate)
            if (oldest > 0L) {
                roomOldest = minOf(roomOldest, oldest)
            }
            val latest = historyRepository.getLatestTimestampForSensor(candidate)
            if (latest > 0L) {
                roomNewest = maxOf(roomNewest, latest)
            }
        }

        if (roomCount <= 0 || roomOldest == Long.MAX_VALUE) {
            return false
        }

        val nativeHistory = loadNativeHistory(serial, 0L)
        if (nativeHistory == null || nativeHistory.size < 3) {
            clearResetPreserveMarkers(candidateSerials)
            Log.w(
                TAG,
                "forceFullSyncForSensor($serial): preserving Room history because native history is empty/truncated"
            )
            return true
        }

        val nativeOldest = nativeHistory.first() * 1000L
        val nativeNewest = nativeHistory[nativeHistory.size - 3] * 1000L
        val nativeLooksReset = nativeOldest > (roomOldest + DESTRUCTIVE_RESYNC_RESET_GAP_MS) &&
            nativeNewest < roomNewest
        if (nativeLooksReset) {
            clearResetPreserveMarkers(candidateSerials)
            Log.w(
                TAG,
                "forceFullSyncForSensor($serial): preserving Room history because native history appears reset " +
                    "(roomOldest=$roomOldest nativeOldest=$nativeOldest roomNewest=$roomNewest nativeNewest=$nativeNewest roomCount=$roomCount nativeCount=${nativeHistory.size / 3})"
            )
        }
        return nativeLooksReset
    }

    private fun clearResetPreserveMarkers(candidateSerials: Collection<String>) {
        for (candidate in candidateSerials) {
            sensorResetPreserveUntilMs.remove(candidate)
        }
    }
}

internal sealed interface ExportOutcome {
    /** Native loaded and every write/cleanup succeeded with at least one parsed reading. */
    data class Success(val parsedCount: Int, val storedAny: Boolean) : ExportOutcome
    /** Native loaded with zero exportable readings and no failure; [storedAny] tracks cleanup mutations. */
    data class Empty(val storedAny: Boolean = false) : ExportOutcome
    /** Native history could not be opened or read (returned null). */
    data object Unavailable : ExportOutcome
    /** At least one Room write or cleanup failed; retry from [retryFromMs] (exclusive ms). */
    data class Failed(
        val parsedCount: Int,
        val storedAny: Boolean,
        val retryFromMs: Long,
    ) : ExportOutcome

    val parsed: Int
        get() = when (this) {
            is Success -> parsedCount
            is Failed -> parsedCount
            is Empty, Unavailable -> 0
        }

    val wroteAny: Boolean
        get() = when (this) {
            is Success -> storedAny
            is Failed -> storedAny
            is Empty -> storedAny
            Unavailable -> false
        }
}

internal object NativeWindowSyncRunner {
    const val RECENT_SYNC_BUCKET_MS = 60_000L
    const val RECENT_SYNC_DEFAULT_LOOKBACK_MS = 5 * 60 * 1000L
    const val RECENT_SYNC_MAX_LOOKBACK_MS = 30 * 60 * 1000L
    const val FAILED_RETRY_INITIAL_BACKOFF_MS = 1_000L
    const val FAILED_RETRY_MAX_BACKOFF_MS = 15_000L
    const val MAX_CONSECUTIVE_FAILED_FOLLOWUPS = 3

    fun floorToRecentBucket(timeMs: Long): Long =
        if (timeMs <= 0L) 0L else (timeMs / RECENT_SYNC_BUCKET_MS) * RECENT_SYNC_BUCKET_MS

    /**
     * Native `getGlucoseHistoryForSensor` exports strictly `timestamp > starttime`.
     * Keeping a failed minute bucket's retry floor at `floorSec - 1` guarantees a
     * sample sitting exactly on the minute boundary is re-exported on retry.
     */
    fun exclusiveRetryStartMs(timeMs: Long): Long =
        (floorToRecentBucket(timeMs) - 1_000L).coerceAtLeast(0L)

    fun retryBackoffMs(consecutiveFailures: Int): Long {
        if (consecutiveFailures <= 0) return 0L
        val shift = (consecutiveFailures - 1).coerceAtMost(4)
        return minOf(FAILED_RETRY_INITIAL_BACKOFF_MS shl shift, FAILED_RETRY_MAX_BACKOFF_MS)
    }

    fun resolveRecentSyncStartMs(
        currentBucket: Long,
        previousBucket: Long?,
        retryFromMs: Long? = null,
    ): Long {
        val defaultStart = (currentBucket - RECENT_SYNC_DEFAULT_LOOKBACK_MS).coerceAtLeast(0L)
        val normalStart = if (previousBucket == null || previousBucket <= 0L) {
            defaultStart
        } else {
            val earliestNeeded = (previousBucket - RECENT_SYNC_BUCKET_MS).coerceAtLeast(0L)
            val boundedEarliest = earliestNeeded.coerceAtLeast(
                (currentBucket - RECENT_SYNC_MAX_LOOKBACK_MS).coerceAtLeast(0L),
            )
            minOf(defaultStart, boundedEarliest)
        }
        return if (retryFromMs == null || retryFromMs < 0L) normalStart else minOf(normalStart, retryFromMs)
    }

    suspend fun writeNativeHistoryWindow(
        roomSerial: String,
        readingSource: String,
        rawHistory: LongArray?,
        startSec: Long,
        historyTimestamps: Set<Long> = emptySet(),
        deletedRowsByMinute: Map<Long, HistoryReading>? = null,
        chunkSize: Int = 1_000,
        storeChunk: suspend (List<HistoryReading>) -> HistoryRepository.BucketReplaceOutcome,
        loadStoredByMinute: suspend (Long) -> Map<Long, HistoryReading> = { emptyMap() },
        removeLeftBehind: suspend (List<HistoryReading>) -> Int? = { 0 },
    ): ExportOutcome {
        if (rawHistory == null) return ExportOutcome.Unavailable

        val readings = ArrayList<HistoryReading>(chunkSize.coerceAtLeast(1))
        var parsedCount = 0
        var storedAny = false
        var earliestFailedStartMs: Long? = null
        val exportedMinutes = HashSet<Long>()

        suspend fun flushChunk() {
            if (readings.isEmpty()) return
            val chunkMinMs = readings.minOf(HistoryReading::timestamp)
            val outcome = storeChunk(readings)
            readings.clear()
            when (outcome) {
                HistoryRepository.BucketReplaceOutcome.STORED -> storedAny = true
                HistoryRepository.BucketReplaceOutcome.FAILED -> {
                    val retryStartMs = exclusiveRetryStartMs(chunkMinMs)
                    earliestFailedStartMs = earliestFailedStartMs?.let { minOf(it, retryStartMs) } ?: retryStartMs
                }
                HistoryRepository.BucketReplaceOutcome.NOTHING_TO_STORE -> Unit
            }
        }

        for (i in rawHistory.indices step 3) {
            if (i + 2 >= rawHistory.size) break
            val timeMs = rawHistory[i] * 1000L
            val value = rawHistory[i + 1] / 10f
            val rawValue = rawHistory[i + 2] / 10f
            if (value > 0 || rawValue > 0) {
                // A minute split across two chunks would keep only the second
                // chunk's row -- losing the History a Libre's other reading of
                // that minute carries.
                if (HistoryBucketReplacement.mayCloseChunk(readings, timeMs, chunkSize, RECENT_SYNC_BUCKET_MS)) {
                    flushChunk()
                }
                if (historyTimestamps.isNotEmpty()) exportedMinutes.add(ReadingDisplay.minuteOf(timeMs))
                readings.add(
                    HistoryReading(
                        timestamp = timeMs,
                        sensorSerial = roomSerial,
                        value = value,
                        rawValue = rawValue,
                        rate = null,
                        source = readingSource,
                    )
                )
                parsedCount++
            }
        }
        flushChunk()

        if (historyTimestamps.isNotEmpty()) {
            val exportStartMs = (startSec * 1000L).coerceAtLeast(0L)
            val failedAt = earliestFailedStartMs
            if (failedAt != null) {
                // Failed chunks skipped left-behind cleanup; retain the original
                // export start so the retry runs cleanup across the full range.
                earliestFailedStartMs = minOf(failedAt, exportStartMs)
            } else {
                val stored = deletedRowsByMinute ?: loadStoredByMinute(exportStartMs)
                val leftBehind = LibreHistorySyncWindow.rowsLeftBehind(
                    stored.values, exportedMinutes, historyTimestamps, exportStartMs,
                )
                when (val removed = removeLeftBehind(leftBehind)) {
                    null -> earliestFailedStartMs = exportStartMs
                    else -> if (removed > 0) storedAny = true
                }
            }
        }

        val failedRetryStartMs = earliestFailedStartMs
        return when {
            failedRetryStartMs != null -> ExportOutcome.Failed(parsedCount, storedAny, failedRetryStartMs)
            parsedCount == 0 -> ExportOutcome.Empty(storedAny)
            else -> ExportOutcome.Success(parsedCount, storedAny)
        }
    }

    suspend fun drainSync(
        serial: String,
        initialRun: SensorSyncCoalescer.SyncRun,
        coalescer: SensorSyncCoalescer,
        syncWindow: suspend (startMs: Long) -> ExportOutcome,
        withGate: suspend (suspend () -> Pair<ExportOutcome, SensorSyncCoalescer.SyncRun?>) -> Pair<ExportOutcome, SensorSyncCoalescer.SyncRun?> = { it() },
        delayMs: suspend (Long) -> Unit = { delay(it) },
    ) {
        var current: SensorSyncCoalescer.SyncRun? = initialRun
        var activeStartMs: Long? = null
        var consecutiveFailures = 0
        try {
            while (current != null) {
                val run = current
                // Record completion under the same gate as the export so a
                // full resync cannot fail after the export finishes and then
                // have its newer repair floor cleared by this older Success.
                val (outcome, nextRun) = withGate {
                    val effectiveStartMs = coalescer.effectiveStartMs(serial, run.startMs)
                    val observedGen = coalescer.repairGeneration(serial)
                    val actualRun = if (effectiveStartMs == run.startMs) run else run.copy(startMs = effectiveStartMs)
                    activeStartMs = actualRun.startMs
                    val result = syncWindow(actualRun.startMs)
                    activeStartMs = null
                    val retryable = result is ExportOutcome.Failed || result is ExportOutcome.Unavailable
                    val nextFailures = when {
                        retryable -> consecutiveFailures + 1
                        result is ExportOutcome.Success -> 0
                        else -> consecutiveFailures
                    }
                    val allowFollowUp = !retryable || nextFailures < MAX_CONSECUTIVE_FAILED_FOLLOWUPS
                    val allowAutoRetry = retryable && nextFailures == 1
                    val followUp = coalescer.complete(
                        serial = serial,
                        completed = actualRun,
                        outcome = result,
                        observedRepairGeneration = observedGen,
                        allowPendingFollowUp = allowFollowUp,
                        allowAutoRetry = allowAutoRetry,
                    )
                    consecutiveFailures = nextFailures
                    result to followUp
                }
                current = nextRun
                if ((outcome is ExportOutcome.Failed || outcome is ExportOutcome.Unavailable) && current != null) {
                    delayMs(retryBackoffMs(consecutiveFailures))
                }
            }
        } finally {
            if (current != null) {
                coalescer.abort(serial, activeStartMs = activeStartMs)
            }
        }
    }
}

/**
 * Single per-sensor sync queue shared by live ticks, explicit catch-up windows,
 * and full/incremental exports so concurrent requests merge to the earliest
 * start and newest live bucket and failed/unavailable exports never strand
 * historical windows.
 */
internal class SensorSyncCoalescer {
    internal data class SyncRun(
        val startMs: Long,
        val liveBucketMs: Long?,
    )

    private class SensorSyncState {
        var running: Boolean = false
        var pendingStartMs: Long? = null
        var pendingLiveBucketMs: Long? = null
        var lastSyncedBucketMs: Long? = null
        var repairStartMs: Long? = null
        var repairGeneration: Long = 0L
    }

    private val lock = Any()
    private val states = HashMap<String, SensorSyncState>()

    private fun stateOf(serial: String): SensorSyncState =
        states.getOrPut(serial) { SensorSyncState() }

    private fun retainRepairLocked(state: SensorSyncState, candidateStartMs: Long) {
        val clamped = candidateStartMs.coerceAtLeast(0L)
        state.repairStartMs = state.repairStartMs?.let { minOf(it, clamped) } ?: clamped
        state.repairGeneration++
    }

    private fun computeLiveStartMs(bucketMs: Long, state: SensorSyncState): Long =
        NativeWindowSyncRunner.resolveRecentSyncStartMs(
            currentBucket = bucketMs,
            previousBucket = state.lastSyncedBucketMs,
            retryFromMs = state.repairStartMs,
        )

    private fun updateRepairStateLocked(
        state: SensorSyncState,
        runStartMs: Long,
        outcome: ExportOutcome,
        observedRepairGeneration: Long?,
    ) {
        when (outcome) {
            is ExportOutcome.Failed -> retainRepairLocked(state, outcome.retryFromMs)
            ExportOutcome.Unavailable -> retainRepairLocked(state, runStartMs)
            is ExportOutcome.Empty -> Unit
            is ExportOutcome.Success -> {
                val existing = state.repairStartMs
                val expectedGen = observedRepairGeneration ?: state.repairGeneration
                if (existing != null && runStartMs <= existing && expectedGen == state.repairGeneration) {
                    state.repairStartMs = null
                }
            }
        }
    }

    fun repairGeneration(serial: String): Long = synchronized(lock) {
        states[serial]?.repairGeneration ?: 0L
    }

    fun effectiveStartMs(serial: String, requestedStartMs: Long): Long = synchronized(lock) {
        val clamped = requestedStartMs.coerceAtLeast(0L)
        val repair = states[serial]?.repairStartMs
        repair?.let { minOf(clamped, it) } ?: clamped
    }

    fun recordExportOutcome(
        serial: String,
        runStartMs: Long,
        outcome: ExportOutcome,
        observedRepairGeneration: Long? = null,
    ) = synchronized(lock) {
        updateRepairStateLocked(stateOf(serial), runStartMs, outcome, observedRepairGeneration)
    }

    fun enqueueLive(serial: String, bucketMs: Long): SyncRun? = synchronized(lock) {
        val state = stateOf(serial)
        val lastSynced = state.lastSyncedBucketMs
        if (state.repairStartMs == null && state.pendingStartMs == null &&
            lastSynced != null && lastSynced >= bucketMs
        ) {
            return null
        }
        if (state.running) {
            state.pendingLiveBucketMs = state.pendingLiveBucketMs?.let { maxOf(it, bucketMs) } ?: bucketMs
            return null
        }
        state.running = true
        SyncRun(
            startMs = computeLiveStartMs(bucketMs, state),
            liveBucketMs = bucketMs,
        )
    }

    fun enqueueWindow(serial: String, startTimeMs: Long): SyncRun? = synchronized(lock) {
        val clamped = startTimeMs.coerceAtLeast(0L)
        val state = stateOf(serial)
        if (state.running) {
            state.pendingStartMs = state.pendingStartMs?.let { minOf(it, clamped) } ?: clamped
            return null
        }
        state.running = true
        val effectiveStart = state.repairStartMs?.let { minOf(clamped, it) } ?: clamped
        SyncRun(startMs = effectiveStart, liveBucketMs = null)
    }

    fun complete(
        serial: String,
        completed: SyncRun,
        outcome: ExportOutcome,
        observedRepairGeneration: Long? = null,
        allowPendingFollowUp: Boolean = true,
        allowAutoRetry: Boolean = false,
    ): SyncRun? = synchronized(lock) {
        val state = stateOf(serial)
        updateRepairStateLocked(state, completed.startMs, outcome, observedRepairGeneration)

        if (outcome is ExportOutcome.Success && completed.liveBucketMs != null) {
            val existing = state.lastSyncedBucketMs
            if (existing == null || completed.liveBucketMs > existing) {
                state.lastSyncedBucketMs = completed.liveBucketMs
            }
        }

        val pendingStart = state.pendingStartMs
        val pendingBucket = state.pendingLiveBucketMs
        state.pendingStartMs = null
        state.pendingLiveBucketMs = null

        val repairStart = state.repairStartMs
        val lastSynced = state.lastSyncedBucketMs
        val hasPendingLive = pendingBucket != null &&
            (repairStart != null || pendingStart != null || lastSynced == null || pendingBucket > lastSynced)

        if (pendingStart != null || hasPendingLive) {
            val nextStart = listOfNotNull(
                pendingStart,
                if (hasPendingLive) computeLiveStartMs(pendingBucket, state) else null,
                repairStart,
            ).minOrNull()!!
            if (allowPendingFollowUp) {
                return SyncRun(
                    startMs = nextStart,
                    liveBucketMs = if (hasPendingLive) pendingBucket else null,
                )
            }
            if (pendingStart != null) {
                retainRepairLocked(state, pendingStart)
            }
        } else if ((outcome is ExportOutcome.Failed || outcome is ExportOutcome.Unavailable) &&
            allowAutoRetry && repairStart != null
        ) {
            val retryStart = if (completed.liveBucketMs != null) {
                computeLiveStartMs(completed.liveBucketMs, state)
            } else {
                repairStart
            }
            return SyncRun(startMs = retryStart, liveBucketMs = completed.liveBucketMs)
        }

        state.running = false
        null
    }

    fun abort(serial: String, activeStartMs: Long? = null) {
        synchronized(lock) {
            val state = states[serial] ?: return
            val pendingStart = state.pendingStartMs
            state.pendingStartMs = null
            state.pendingLiveBucketMs = null
            listOfNotNull(activeStartMs, pendingStart).minOrNull()?.let {
                retainRepairLocked(state, it)
            }
            state.running = false
        }
    }
}
