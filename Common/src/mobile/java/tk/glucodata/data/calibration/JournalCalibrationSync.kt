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
import tk.glucodata.Natives
import tk.glucodata.SensorIdentity
import tk.glucodata.data.HistoryRepository
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalRepository
import tk.glucodata.ui.util.inDisplayUnit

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

    private const val MGDL_PER_MMOL = 18.0182f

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

            // One successfully loaded snapshot for the whole pass. Reading the
            // cache separately for the linked-entry lookup and for each plan
            // let a load that failed at startup and succeeded later present
            // rows whose entries were never looked up, and the policy read
            // that as confirmed deletions. A failed load defers the pass.
            if (!CalibrationManager.isCalibrationStateLoaded()) {
                Log.w(TAG, "Skipping sync ($reason): calibrations unavailable")
                return
            }
            val calibrations = CalibrationManager.getCachedCalibrations()

            val repository = JournalRepository()
            val entries = runCatching {
                repository.getGlucoseEntriesSince(since)
            }.getOrElse {
                Log.w(TAG, "Skipping sync ($reason): journal unavailable", it)
                return
            }

            // The entries existing derived points link to, by id and
            // regardless of age. Without this, deleting a finger stick
            // older than the lookback — could never remove its
            // point, because the pass only ever saw recent entries.
            val linkedIds = calibrations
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
            // current one: an edit or deletion must reach a retired sensor's
            // points too, or they keep steering that sensor's readings. Each
            // record expands to its whole calibration group: after a driver
            // handover the successor record holds the later readings while
            // every point still names the legacy record, and omitting it
            // would judge a stick corrected into its range as unpairable.
            val sensorIds = SensorIdentity.distinctLogicalSensorIds(
                buildList<String?> {
                    add(currentSensorId)
                    addAll(
                        calibrations
                            .filter { it.journalEntryId != null }
                            .map { it.sensorId }
                    )
                }.flatMap { SensorIdentity.calibrationGroupSensorIds(it) }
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

            val historyRepository = HistoryRepository()
            groups.forEach { group ->
                val histories = mutableListOf<List<JournalCalibrationPolicy.SensorLanes>>()
                val memberStates = mutableListOf<MemberHistoryState>()
                for (sensorId in group) {
                    // History starts one stability window before the
                    // journal cutoff: a stick just inside the cutoff still
                    // needs a reading to pair against and, in meter-only
                    // mode, its pre-stick curve judged, or the rolling
                    // cutoff would delete a valid point it can no longer
                    // recreate. The journal query and checkedSinceMillis
                    // stay at `since`.
                    val historyStart = since - JournalCalibrationPolicy.STABILITY_WINDOW_MS
                    // Only the record's own readings may pair: display
                    // history also carries imported and unknown-source rows,
                    // and a stick retimed past a retired sensor's end into
                    // that stretch must not steer its calibration. A failed
                    // load is told apart from a genuinely empty one, or a
                    // temporary read error deletes accepted points.
                    val roomHistory = historyRepository.getHistoryForSensorOrNull(sensorId, historyStart)
                    val lanes = when {
                        roomHistory == null -> {
                            memberStates += MemberHistoryState.UNAVAILABLE
                            emptyList()
                        }
                        roomHistory.isNotEmpty() -> {
                            memberStates += MemberHistoryState.CONFIRMED
                            roomHistory.map { point ->
                                val display = point.inDisplayUnit(isMmol)
                                JournalCalibrationPolicy.SensorLanes(
                                    timestamp = display.timestamp,
                                    autoValue = display.value,
                                    rawValue = display.rawValue,
                                )
                            }
                        }
                        else -> nativeHistory(sensorId, historyStart, isMmol).also { native ->
                            memberStates += native.state
                        }.lanes
                    }
                    histories += lanes
                }
                val historyUnavailable = groupHistoryUnavailable(memberStates)
                if (historyUnavailable) {
                    Log.w(TAG, "History unavailable for sensors $group ($reason)")
                }
                // A failed history load is not a genuinely empty history:
                // the policy is told so explicitly and defers every
                // pairing-dependent update or deletion, keeping each
                // point whose linked entry is still valid. Only confirmed
                // journal deletions and value-only edits still apply.
                val history = if (historyUnavailable) {
                    emptyList()
                } else {
                    JournalCalibrationPolicy.mergeHistories(histories)
                }

                val plan = JournalCalibrationPolicy.plan(
                    entries = bloodGlucose(entries),
                    history = history,
                    existing = calibrations,
                    sensorId = group.first(),
                    isMmol = isMmol,
                    nowMillis = now,
                    matchesSensor = CalibrationManager::calibrationMatchesSensor,
                    dismissedTimestamps = CalibrationManager.dismissedJournalTimestamps(since),
                    checkedSinceMillis = since,
                    linkedEntries = bloodGlucose(linkedEntries),
                    // Only the current sensor's group creates new points;
                    // other groups are visited to maintain existing links.
                    createNewPoints = currentSensorId.isNotBlank() &&
                        group.any { CalibrationManager.calibrationMatchesSensor(it, currentSensorId) },
                    calibrateAllEntries = CalibrationManager.shouldCalibrateFromJournal(),
                    autoMeterWhenStable = CalibrationManager.shouldAutoMeterCalibration(),
                    historyAvailable = !historyUnavailable,
                )
                CalibrationManager.applyJournalCalibrationPlan(plan, reason)
            }
        }
    }

    /**
     * What one group member's history load proved. [CONFIRMED] covers both
     * readings and a genuinely empty window; [MISSING_RECORD] is a group
     * member native storage has no record for at all (the managed serial a
     * calibration group adds for a sensor that was never taken over), which
     * contributes no readings but must not discard the other members' valid
     * history; [UNAVAILABLE] is a read that failed, where pairing defers
     * rather than deleting points it cannot recreate.
     */
    internal enum class MemberHistoryState { CONFIRMED, MISSING_RECORD, UNAVAILABLE }

    internal data class MemberHistory(
        val state: MemberHistoryState,
        val lanes: List<JournalCalibrationPolicy.SensorLanes> = emptyList(),
    )

    /**
     * A group reconciles against its combined history, so a missing member
     * only blocks the pass when no member confirmed any history — then the
     * points' sensor identity itself is in doubt and they stay untouched.
     * A failed read always blocks: the missing stretch could hold the
     * readings a point pairs against.
     */
    internal fun groupHistoryUnavailable(states: List<MemberHistoryState>): Boolean =
        MemberHistoryState.UNAVAILABLE in states ||
            (MemberHistoryState.MISSING_RECORD in states &&
                MemberHistoryState.CONFIRMED !in states)

    /**
     * A native-backed record's own readings when Room holds none yet, in the
     * display unit. Room-owned records have no native fallback: an empty Room
     * history is genuinely empty for them.
     */
    private fun nativeHistory(
        sensorId: String,
        startTimeMs: Long,
        isMmol: Boolean,
    ): MemberHistory {
        if (!SensorIdentity.shouldUseNativeHistorySync(sensorId)) {
            return MemberHistory(MemberHistoryState.CONFIRMED)
        }
        val names = SensorIdentity.resolveNativeHistorySensorNames(sensorId)
            .ifEmpty { listOf(sensorId) }
        return resolveNativeHistory(
            names = names,
            isMmol = isMmol,
            loadHistory = { name ->
                Natives.getGlucoseHistoryForSensor(name, startTimeMs / 1000L)
            },
            recordExists = { name -> Natives.resolveFullSensorName(name) != null },
        )
    }

    /**
     * The native history call answers an empty array for a record it opened
     * with no readings inside the window, and null only for a record it does
     * not know or whose files it could not open/map. A saved sensor name
     * therefore does not prove an empty window: null for a known record is a
     * failed read and defers pairing, null under every alias is a missing
     * record, and only the empty array confirms a genuinely empty window.
     * A failure under any alias makes the combined history incomplete, even
     * when another alias answered, so it defers rather than deleting points
     * the unread stretch might pair against.
     */
    internal fun resolveNativeHistory(
        names: List<String>,
        isMmol: Boolean,
        loadHistory: (String) -> LongArray?,
        recordExists: (String) -> Boolean,
    ): MemberHistory {
        var confirmedEmpty = false
        var sawFailure = false
        var foundLanes: List<JournalCalibrationPolicy.SensorLanes>? = null
        for (name in names) {
            val history = try {
                loadHistory(name)
            } catch (t: Throwable) {
                Log.w(TAG, "Native history load failed for $name", t)
                sawFailure = true
                null
            }
            if (history == null) {
                val exists = try {
                    recordExists(name)
                } catch (t: Throwable) {
                    Log.w(TAG, "Native sensor lookup failed for $name", t)
                    sawFailure = true
                    false
                }
                if (exists) {
                    // Known record, but native could not open it: the saved
                    // name alone does not prove the window is empty.
                    sawFailure = true
                }
                continue
            }
            val lanes = mutableListOf<JournalCalibrationPolicy.SensorLanes>()
            for (i in history.indices step 3) {
                if (i + 2 >= history.size) break
                var value = history[i + 1] / 10f
                var rawValue = history[i + 2] / 10f
                if (value <= 0f && rawValue <= 0f) continue
                if (isMmol) {
                    value /= MGDL_PER_MMOL
                    rawValue /= MGDL_PER_MMOL
                }
                lanes += JournalCalibrationPolicy.SensorLanes(
                    timestamp = history[i] * 1000L,
                    autoValue = value,
                    rawValue = rawValue,
                )
            }
            if (lanes.isNotEmpty()) {
                if (foundLanes == null) foundLanes = lanes
            } else {
                confirmedEmpty = true
            }
        }
        return when {
            sawFailure -> MemberHistory(MemberHistoryState.UNAVAILABLE)
            foundLanes != null -> MemberHistory(MemberHistoryState.CONFIRMED, foundLanes)
            confirmedEmpty -> MemberHistory(MemberHistoryState.CONFIRMED)
            else -> MemberHistory(MemberHistoryState.MISSING_RECORD)
        }
    }
}
