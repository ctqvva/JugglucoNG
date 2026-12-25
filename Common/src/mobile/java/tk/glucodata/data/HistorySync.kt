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

        val requestedBucket = (anchorTimeMs / RECENT_SYNC_BUCKET_MS) * RECENT_SYNC_BUCKET_MS
        val initialRequest = sensorSyncCoalescer.enqueueRecent(canonicalSerial, requestedBucket) ?: return

        BatteryTrace.bump(
            key = "history.sync.sensor.live.request",
            logEvery = 20L,
            detail = "serial=$canonicalSerial bucket=${initialRequest.bucketMs}"
        )

        scope.launch {
            NativeWindowSyncRunner.drainRecentSync(
                serial = canonicalSerial,
                initialRequest = initialRequest,
                coalescer = sensorSyncCoalescer,
                syncWindow = { startMs ->
                    syncGate.withLock {
                        doSyncSensorWindow(canonicalSerial, startMs / 1000L)
                    }
                },
            )
        }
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
        val initialStartMs = sensorSyncCoalescer.enqueueWindow(canonicalSerial, clampedStartMs) ?: return

        BatteryTrace.bump(
            key = "history.sync.sensor.window.request",
            logEvery = 20L,
            detail = "serial=$canonicalSerial start=$initialStartMs"
        )

        scope.launch {
            NativeWindowSyncRunner.drainWindowSync(
                serial = canonicalSerial,
                initialStartMs = initialStartMs,
                coalescer = sensorSyncCoalescer,
                syncWindow = { startMs ->
                    syncGate.withLock {
                        doSyncSensorWindow(canonicalSerial, startMs / 1000L).also { result ->
                            Log.i(
                                TAG,
                                "Window sync [$canonicalSerial] from $startMs: " +
                                    "${result.parsedCount} readings (failed=${result.failedAny})"
                            )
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
            val startSec = effectiveStartMs / 1000L

            val syncResult = doSyncSensorWindow(serial, startSec, deletedRowsByMinute)
            sensorSyncCoalescer.recordExportOutcome(repairKey, effectiveStartMs, syncResult)
            val currentCount = syncResult.parsedCount
            if (currentCount > 0) {
                if (isFullSync) {
                    Log.i(TAG, "Full sync [$serial]: ${currentCount} readings (lastCount=$lastCount, stable=$stableCount)")
                } else if (currentCount > 10) {
                    Log.i(TAG, "Incremental sync [$serial]: ${currentCount} readings")
                }
            }

            // Track backfill progress per sensor
            if (isFullSync && !syncResult.failedAny) {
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
    ): WindowSyncResult {
        // Libre 1/2 History lands on the stream reading of its own minute, which
        // is ~16 minutes old by then -- and an NFC scan brings hours at once --
        // so any window reaches back to the earliest history this sync has not
        // stored yet. Empty for every other sensor.
        val historyTimestamps = loadNativeHistoryTimestamps(serial, 0L)
        val startSec = startForNewHistory(serial, requestedStartSec, historyTimestamps)
        val rawHistory = loadNativeHistory(serial, startSec)
        if (rawHistory == null) {
            Log.d(TAG, "getGlucoseHistoryForSensor($serial, $startSec) returned null — skipping")
            return WindowSyncResult(
                parsedCount = 0,
                storedAny = false,
                failedAny = false,
                earliestFailedStartMs = null,
                nativeLoaded = false,
            )
        }

        val roomSerial = SensorIdentity.resolveRoomStorageSensorId(serial) ?: serial
        val readingSource = GlucoseReadingSource.forCloneTransport(
            CloneSensorRegistry.transportForSensor(serial)
        ).takeIf { CloneSensorRegistry.isCloneSensor(serial) } ?: GlucoseReadingSource.SENSOR

        val result = NativeWindowSyncRunner.writeNativeHistoryWindow(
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

        if (result.storedAny) {
            UiRefreshBus.requestDataRefresh()
            UiRefreshBus.requestStatusRefresh()
        }
        // A failed write or cleanup leaves the markers where they were, so the
        // next sync reaches back to the same history and tries again.
        if (historyTimestamps.isNotEmpty() && result.clean) {
            sensorKnownHistory[serial] = historyTimestamps
            markHistoryLaneBackfilled(serial)
        }
        return result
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

internal data class WindowSyncResult(
    val parsedCount: Int,
    val storedAny: Boolean,
    val failedAny: Boolean,
    val earliestFailedStartMs: Long? = null,
    val nativeLoaded: Boolean = true,
) {
    /**
     * Durable progress was confirmed for this window: native history loaded,
     * every write and cleanup succeeded, and at least one reading was processed
     * (including a clean no-op where Room already held identical/tombstoned rows).
     */
    val durableProgress: Boolean
        get() = nativeLoaded && !failedAny && parsedCount > 0

    /**
     * True when native history loaded and every write and cleanup succeeded,
     * even if the window contained zero readings.
     */
    val clean: Boolean
        get() = nativeLoaded && !failedAny
}

internal object NativeWindowSyncRunner {
    const val RECENT_SYNC_BUCKET_MS = 60_000L
    const val RECENT_SYNC_DEFAULT_LOOKBACK_MS = 5 * 60 * 1000L
    const val RECENT_SYNC_MAX_LOOKBACK_MS = 30 * 60 * 1000L
    const val FAILED_RETRY_INITIAL_BACKOFF_MS = 1_000L
    const val FAILED_RETRY_MAX_BACKOFF_MS = 15_000L
    const val MAX_CONSECUTIVE_FAILED_FOLLOWUPS = 3

    fun floorToRecentBucket(timeMs: Long): Long {
        if (timeMs <= 0L) return 0L
        return (timeMs / RECENT_SYNC_BUCKET_MS) * RECENT_SYNC_BUCKET_MS
    }

    /**
     * Native `getGlucoseHistoryForSensor` exports strictly `timestamp > starttime`.
     * Keeping a failed minute bucket's retry floor at `floorSec - 1` guarantees a
     * sample sitting exactly on the minute boundary is re-exported on retry.
     */
    fun exclusiveRetryStartMs(timeMs: Long): Long {
        val floorMs = floorToRecentBucket(timeMs)
        return (floorMs - 1_000L).coerceAtLeast(0L)
    }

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
        if (retryFromMs == null || retryFromMs < 0L) {
            return normalStart
        }
        // Keep the stored exclusive retry start exact without re-flooring.
        return minOf(normalStart, retryFromMs)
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
    ): WindowSyncResult {
        if (rawHistory == null) {
            return WindowSyncResult(
                parsedCount = 0,
                storedAny = false,
                failedAny = false,
                earliestFailedStartMs = null,
                nativeLoaded = false,
            )
        }

        val readings = ArrayList<HistoryReading>(chunkSize.coerceAtLeast(1))
        var parsedCount = 0
        var storedAny = false
        var failedAny = false
        var earliestFailedStartMs: Long? = null
        val exportedMinutes = HashSet<Long>()

        suspend fun flushChunk() {
            if (readings.isEmpty()) return
            var chunkMinMs = Long.MAX_VALUE
            for (reading in readings) {
                if (reading.timestamp < chunkMinMs) chunkMinMs = reading.timestamp
            }
            val outcome = storeChunk(readings)
            readings.clear()
            when (outcome) {
                HistoryRepository.BucketReplaceOutcome.STORED -> storedAny = true
                HistoryRepository.BucketReplaceOutcome.FAILED -> {
                    failedAny = true
                    val retryStartMs = exclusiveRetryStartMs(chunkMinMs)
                    earliestFailedStartMs = earliestFailedStartMs?.let { minOf(it, retryStartMs) } ?: retryStartMs
                }
                HistoryRepository.BucketReplaceOutcome.NOTHING_TO_STORE -> Unit
            }
        }

        for (i in rawHistory.indices step 3) {
            if (i + 2 >= rawHistory.size) break

            val timeSec = rawHistory[i]
            val timeMs = timeSec * 1000L

            val valueAutoRaw = rawHistory[i + 1]
            val valueRawRaw = rawHistory[i + 2]

            val value = valueAutoRaw / 10f
            val rawValue = valueRawRaw / 10f

            if (value > 0 || rawValue > 0) {
                // A minute split across two chunks would keep only the second
                // chunk's row -- losing the History a Libre's other reading of
                // that minute carries.
                if (HistoryBucketReplacement.mayCloseChunk(
                        readings, timeMs, chunkSize, RECENT_SYNC_BUCKET_MS,
                    )
                ) {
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
            if (failedAny) {
                // Failed chunks skipped left-behind cleanup; retain the original
                // export start so the retry runs cleanup across the full range.
                earliestFailedStartMs = earliestFailedStartMs?.let { minOf(it, exportStartMs) } ?: exportStartMs
            } else {
                val stored = deletedRowsByMinute ?: loadStoredByMinute(exportStartMs)
                val leftBehind = LibreHistorySyncWindow.rowsLeftBehind(
                    stored.values, exportedMinutes, historyTimestamps, exportStartMs,
                )
                when (val removed = removeLeftBehind(leftBehind)) {
                    null -> {
                        failedAny = true
                        earliestFailedStartMs = earliestFailedStartMs?.let { minOf(it, exportStartMs) } ?: exportStartMs
                    }
                    else -> if (removed > 0) storedAny = true
                }
            }
        }

        return WindowSyncResult(
            parsedCount = parsedCount,
            storedAny = storedAny,
            failedAny = failedAny,
            earliestFailedStartMs = earliestFailedStartMs,
            nativeLoaded = true,
        )
    }

    suspend fun drainRecentSync(
        serial: String,
        initialRequest: SensorSyncCoalescer.RecentRun,
        coalescer: SensorSyncCoalescer,
        syncWindow: suspend (startMs: Long) -> WindowSyncResult,
        delayMs: suspend (Long) -> Unit = { delay(it) },
    ) {
        var current: SensorSyncCoalescer.RecentRun? = initialRequest
        var activeStartMs: Long? = null
        var consecutiveFailures = 0
        try {
            while (current != null) {
                val run = current
                val startMs = resolveRecentSyncStartMs(run.bucketMs, run.previousBucketMs, run.retryFromMs)
                activeStartMs = startMs
                val result = syncWindow(startMs)
                activeStartMs = null
                if (result.failedAny) {
                    consecutiveFailures++
                } else if (result.durableProgress) {
                    consecutiveFailures = 0
                }
                val allowFollowUp = !result.failedAny || consecutiveFailures < MAX_CONSECUTIVE_FAILED_FOLLOWUPS
                val allowAutoRetry = result.failedAny && consecutiveFailures == 1
                current = coalescer.completeRecent(
                    serial = serial,
                    runStartMs = startMs,
                    completedBucketMs = run.bucketMs,
                    result = result,
                    allowPendingFollowUp = allowFollowUp,
                    allowAutoRetry = allowAutoRetry,
                )
                if (result.failedAny && current != null) {
                    delayMs(retryBackoffMs(consecutiveFailures))
                }
            }
        } finally {
            if (current != null) {
                coalescer.abortRecent(serial, failedStartMs = activeStartMs)
            }
        }
    }

    suspend fun drainWindowSync(
        serial: String,
        initialStartMs: Long,
        coalescer: SensorSyncCoalescer,
        syncWindow: suspend (startMs: Long) -> WindowSyncResult,
        delayMs: suspend (Long) -> Unit = { delay(it) },
    ) {
        var nextStartMs: Long? = initialStartMs
        var activeStartMs: Long? = null
        var consecutiveFailures = 0
        try {
            while (nextStartMs != null) {
                val startMs = nextStartMs
                activeStartMs = startMs
                val result = syncWindow(startMs)
                activeStartMs = null
                if (result.failedAny) {
                    consecutiveFailures++
                } else if (result.durableProgress) {
                    consecutiveFailures = 0
                }
                val allowFollowUp = !result.failedAny || consecutiveFailures < MAX_CONSECUTIVE_FAILED_FOLLOWUPS
                val allowAutoRetry = result.failedAny && consecutiveFailures == 1
                nextStartMs = coalescer.completeWindow(
                    serial = serial,
                    runStartMs = startMs,
                    result = result,
                    allowPendingFollowUp = allowFollowUp,
                    allowAutoRetry = allowAutoRetry,
                )
                if (result.failedAny && nextStartMs != null) {
                    delayMs(retryBackoffMs(consecutiveFailures))
                }
            }
        } finally {
            if (nextStartMs != null) {
                coalescer.abortWindow(serial, failedStartMs = activeStartMs)
            }
        }
    }
}

/**
 * Per-sensor coalescing for [HistorySync.syncRecentSensorFromNative],
 * [HistorySync.syncSensorWindowFromNative], and full/incremental exports so
 * concurrent Clone bursts never silently drop newer live ticks, earlier
 * catch-up windows, or failed chunks across lanes.
 */
internal class SensorSyncCoalescer {
    internal data class RecentRun(
        val bucketMs: Long,
        val previousBucketMs: Long?,
        val retryFromMs: Long? = null,
    )

    private val lock = Any()
    private val recentInProgress = HashSet<String>()
    private val recentLastSyncedBucket = HashMap<String, Long>()
    private val recentPendingBucket = HashMap<String, Long>()

    private val windowInProgress = HashSet<String>()
    private val windowPendingStart = HashMap<String, Long>()

    // Shared per-serial exclusive retry floor across recent, explicit window,
    // and full/incremental exports so a failed catch-up is repaired by the next
    // ordinary live tick or sync rather than stranded.
    private val failedRepairStartMs = HashMap<String, Long>()

    private fun retainFailedRepairFloorLocked(serial: String, candidateStartMs: Long) {
        val clamped = candidateStartMs.coerceAtLeast(0L)
        val existing = failedRepairStartMs[serial]
        failedRepairStartMs[serial] = existing?.let { minOf(it, clamped) } ?: clamped
    }

    private fun updateFailedRepairFloorLocked(
        serial: String,
        runStartMs: Long,
        result: WindowSyncResult,
    ) {
        if (result.failedAny) {
            retainFailedRepairFloorLocked(serial, result.earliestFailedStartMs ?: runStartMs)
        } else if (result.durableProgress) {
            // Only clear the repair obligation when durable progress confirmed
            // readings across the retained floor; an unexplained null or empty
            // export must not acknowledge failed work.
            val existing = failedRepairStartMs[serial]
            if (existing != null && runStartMs <= existing) {
                failedRepairStartMs.remove(serial)
            }
        }
    }

    fun effectiveStartMs(serial: String, requestedStartMs: Long): Long = synchronized(lock) {
        val clamped = requestedStartMs.coerceAtLeast(0L)
        val failedStart = failedRepairStartMs[serial]
        failedStart?.let { minOf(clamped, it) } ?: clamped
    }

    fun recordExportOutcome(serial: String, runStartMs: Long, result: WindowSyncResult) = synchronized(lock) {
        updateFailedRepairFloorLocked(serial, runStartMs, result)
    }

    fun enqueueRecent(serial: String, bucketMs: Long): RecentRun? = synchronized(lock) {
        val lastSynced = recentLastSyncedBucket[serial]
        val failedStart = failedRepairStartMs[serial]
        if (failedStart == null && lastSynced != null && lastSynced >= bucketMs) {
            return null
        }
        if (serial in recentInProgress) {
            val existing = recentPendingBucket[serial]
            if (existing == null || bucketMs > existing) {
                recentPendingBucket[serial] = bucketMs
            }
            return null
        }
        recentInProgress.add(serial)
        RecentRun(bucketMs = bucketMs, previousBucketMs = lastSynced, retryFromMs = failedStart)
    }

    fun completeRecent(
        serial: String,
        runStartMs: Long,
        completedBucketMs: Long,
        result: WindowSyncResult,
        allowPendingFollowUp: Boolean = true,
        allowAutoRetry: Boolean = false,
    ): RecentRun? = synchronized(lock) {
        updateFailedRepairFloorLocked(serial, runStartMs, result)

        if (result.durableProgress) {
            val existing = recentLastSyncedBucket[serial]
            if (existing == null || completedBucketMs > existing) {
                recentLastSyncedBucket[serial] = completedBucketMs
            }
        }

        val lastSynced = recentLastSyncedBucket[serial]
        val failedStart = failedRepairStartMs[serial]
        val pending = recentPendingBucket.remove(serial)
        if (allowPendingFollowUp && pending != null &&
            (failedStart != null || lastSynced == null || pending > lastSynced)
        ) {
            return RecentRun(
                bucketMs = pending,
                previousBucketMs = lastSynced,
                retryFromMs = failedStart,
            )
        }
        if (result.failedAny && allowAutoRetry && failedStart != null) {
            return RecentRun(
                bucketMs = completedBucketMs,
                previousBucketMs = lastSynced,
                retryFromMs = failedStart,
            )
        }
        recentInProgress.remove(serial)
        null
    }

    fun abortRecent(serial: String, failedStartMs: Long? = null) = synchronized(lock) {
        if (failedStartMs != null) {
            retainFailedRepairFloorLocked(serial, failedStartMs)
        }
        recentInProgress.remove(serial)
        recentPendingBucket.remove(serial)
    }

    fun enqueueWindow(serial: String, startTimeMs: Long): Long? = synchronized(lock) {
        val clamped = startTimeMs.coerceAtLeast(0L)
        if (serial in windowInProgress) {
            val existing = windowPendingStart[serial]
            if (existing == null || clamped < existing) {
                windowPendingStart[serial] = clamped
            }
            return null
        }
        windowInProgress.add(serial)
        val failedStart = failedRepairStartMs[serial]
        failedStart?.let { minOf(clamped, it) } ?: clamped
    }

    fun completeWindow(
        serial: String,
        runStartMs: Long,
        result: WindowSyncResult,
        allowPendingFollowUp: Boolean = true,
        allowAutoRetry: Boolean = false,
    ): Long? = synchronized(lock) {
        updateFailedRepairFloorLocked(serial, runStartMs, result)

        val pending = windowPendingStart.remove(serial)
        if (pending != null) {
            val failedStart = failedRepairStartMs[serial]
            val earliest = failedStart?.let { minOf(pending, it) } ?: pending
            if (allowPendingFollowUp) {
                return earliest
            }
            retainFailedRepairFloorLocked(serial, earliest)
        } else if (result.failedAny && allowAutoRetry) {
            val failedStart = failedRepairStartMs[serial]
            if (failedStart != null) {
                return failedStart
            }
        }
        windowInProgress.remove(serial)
        null
    }

    fun abortWindow(serial: String, failedStartMs: Long? = null) = synchronized(lock) {
        val pending = windowPendingStart.remove(serial)
        val retained = listOfNotNull(
            failedRepairStartMs[serial],
            failedStartMs?.coerceAtLeast(0L),
            pending,
        ).minOrNull()
        if (retained != null) {
            failedRepairStartMs[serial] = retained
        }
        windowInProgress.remove(serial)
    }
}
