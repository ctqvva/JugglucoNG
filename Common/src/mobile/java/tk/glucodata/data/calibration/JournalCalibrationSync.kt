package tk.glucodata.data.calibration

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tk.glucodata.Applic
import tk.glucodata.NotificationHistorySource
import tk.glucodata.SensorIdentity
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalRepository

/**
 * Keeps the calibration table in step with the journal's blood-glucose entries
 * while "calibrate from journal BG" or the narrower "auto-calibrate from a
 * connected meter when stable" is on.
 *
 * The work is a reconciliation, not an append, because a journal entry can be
 * edited, re-timed or deleted after the calibration was derived from it. It is
 * coalesced: bulk importers (Nightscout, AAPS, a meter dumping its stored
 * history) write entries in tight loops, and each write must not cost a pass
 * over the journal and the sensor history.
 */
object JournalCalibrationSync {
    private const val TAG = "JournalCalibSync"

    /**
     * How far back entries are paired. A sensor session never outlives this, so
     * anything older can no longer pair with a reading from the current sensor.
     */
    private const val LOOKBACK_MS = 30L * 24L * 60L * 60L * 1000L

    /** Long enough to swallow an import loop, short enough to feel immediate. */
    private const val COALESCE_MS = 1_500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncLock = Mutex()
    private val scheduleLock = Any()
    private var pending: Job? = null

    /**
     * Runs a user's change to the calibration table between passes. A pass plans
     * from a snapshot of the table and commits later, so a point removed while one
     * was in flight could otherwise be written straight back.
     */
    suspend fun <T> betweenSyncs(block: suspend () -> T): T = syncLock.withLock { block() }

    /** Called whenever journal entries change; cheap when the feature is off. */
    fun onJournalChanged() {
        if (!CalibrationManager.shouldSyncJournalCalibrations()) return
        requestSync("journalChanged")
    }

    /** [enabled] is either mode still being on; both off purges the derived points. */
    fun onSettingChanged(enabled: Boolean) {
        if (enabled) {
            requestSync("settingEnabled")
        } else {
            synchronized(scheduleLock) { pending?.cancel() }
            scope.launch {
                syncLock.withLock {
                    // Re-check under the lock: a mode switched back on
                    // while this purge waited must not lose its points.
                    if (!CalibrationManager.shouldSyncJournalCalibrations()) {
                        CalibrationManager.purgeJournalCalibrations()
                    }
                }
            }
        }
    }

    /** Re-pairs on startup, so entries added while the app was gone are picked up. */
    fun onAppStart() {
        if (!CalibrationManager.shouldSyncJournalCalibrations()) return
        requestSync("appStart")
    }

    fun requestSync(reason: String) {
        synchronized(scheduleLock) {
            pending?.cancel()
            pending = scope.launch {
                delay(COALESCE_MS)
                runCatching { syncNow(reason) }
                    .onFailure { Log.w(TAG, "Journal calibration sync failed ($reason)", it) }
            }
        }
    }

    suspend fun syncNow(reason: String) {
        syncLock.withLock {
            if (!CalibrationManager.shouldSyncJournalCalibrations()) return
            val currentSensorId = CalibrationManager.getResolvedCurrentSensorId()
            val now = System.currentTimeMillis()
            val since = now - LOOKBACK_MS
            val isMmol = Applic.unit == 1

            val repository = JournalRepository()
            val entries = runCatching {
                repository.getGlucoseEntriesSince(since)
            }.getOrElse {
                Log.w(TAG, "Skipping sync ($reason): journal unavailable", it)
                return
            }

            // The entries existing derived points link to, by id and
            // regardless of age. Without this, deleting a finger stick
            // older than the lookback — or narrowing the mode so an older
            // typed entry no longer qualifies — could never remove its
            // point, because the pass only ever saw recent entries.
            val linkedIds = CalibrationManager.getCachedCalibrations()
                .mapNotNull { it.journalEntryId }
                .distinct()
            val linkedEntries = runCatching {
                repository.getGlucoseEntriesByIds(linkedIds)
            }.getOrElse {
                // A failed lookup must not read as "every linked entry is
                // deleted", so the whole pass waits.
                Log.w(TAG, "Skipping sync ($reason): linked journal entries unavailable", it)
                return
            }

            // Every sensor holding derived points is reconciled, not just the
            // current one: narrowing the mode (journal-wide off, meter-only on)
            // must also drop the points the wider mode derived for a sensor the
            // user has since switched away from, or they keep steering that
            // sensor's readings.
            val sensorIds = SensorIdentity.distinctLogicalSensorIds(
                buildList<String?> {
                    add(currentSensorId)
                    addAll(
                        CalibrationManager.getCachedCalibrations()
                            .filter { it.journalEntryId != null }
                            .map { it.sensorId }
                    )
                }
            )
            if (sensorIds.isEmpty()) {
                Log.d(TAG, "Skipping sync ($reason): no current sensor")
                return
            }

            // Records sharing one calibration table (a driver handover leaves
            // a legacy and a current record with separate histories) reconcile
            // together against their combined history. Planned one by one,
            // the finished record's pass cannot pair entries taken after the
            // handover and would delete the points the current record derived.
            val groups = JournalCalibrationPolicy.groupSharingSensorIds(
                sensorIds,
                CalibrationManager::calibrationMatchesSensor,
            )
            fun bloodGlucose(
                journalEntries: List<JournalEntry>,
            ) = journalEntries.map { entry ->
                JournalCalibrationPolicy.JournalBloodGlucose(
                    entryId = entry.id,
                    timestamp = entry.timestamp,
                    glucoseMgDl = entry.glucoseValueMgDl ?: 0f,
                    fromMeter = entry.source == JournalEntrySource.METER,
                )
            }

            groups.forEach { group ->
                val histories = mutableListOf<List<JournalCalibrationPolicy.SensorLanes>>()
                var historyUnavailable = false
                for (sensorId in group) {
                    val history = runCatching {
                        // History starts one stability window before the
                        // journal cutoff: a stick just inside the cutoff
                        // still needs its full pre-stick curve judged, or
                        // the rolling cutoff would delete a valid point it
                        // can no longer recreate. The journal query and
                        // checkedSinceMillis stay at `since`.
                        NotificationHistorySource.getDisplayHistory(
                            since - JournalCalibrationPolicy.STABILITY_WINDOW_MS,
                            isMmol,
                            sensorId,
                        )
                    }.getOrElse {
                        // A partial combined history would judge the missing
                        // record's points against a stretch they are not part
                        // of, so pairing waits for the next pass. The
                        // linked-entry cleanup below needs no history and
                        // still runs.
                        Log.w(TAG, "History unavailable for sensors $group ($reason)", it)
                        historyUnavailable = true
                        emptyList()
                    }
                    histories += history.map { point ->
                        JournalCalibrationPolicy.SensorLanes(
                            timestamp = point.timestamp,
                            autoValue = point.value,
                            rawValue = point.rawValue,
                        )
                    }
                }
                // With no usable history nothing pairs, and the policy keeps
                // every point whose linked entry is still valid; only
                // confirmed deletions and mode exclusions are removed.
                val history = if (historyUnavailable) {
                    emptyList()
                } else {
                    JournalCalibrationPolicy.mergeHistories(histories)
                }

                val plan = JournalCalibrationPolicy.plan(
                    entries = bloodGlucose(entries),
                    history = history,
                    existing = CalibrationManager.getCachedCalibrations(),
                    sensorId = group.first(),
                    isMmol = isMmol,
                    nowMillis = now,
                    matchesSensor = CalibrationManager::calibrationMatchesSensor,
                    dismissedTimestamps = CalibrationManager.dismissedJournalTimestamps(since),
                    calibrateAllEntries = CalibrationManager.shouldCalibrateFromJournal(),
                    autoMeterWhenStable = CalibrationManager.shouldAutoMeterCalibration(),
                    checkedSinceMillis = since,
                    linkedEntries = bloodGlucose(linkedEntries),
                )
                CalibrationManager.applyJournalCalibrationPlan(plan, reason)
            }
        }
    }
}
