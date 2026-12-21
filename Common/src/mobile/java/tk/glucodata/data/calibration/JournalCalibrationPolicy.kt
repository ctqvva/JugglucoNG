package tk.glucodata.data.calibration

import kotlin.math.abs

/**
 * Decides which journal blood-glucose entries become calibration points.
 *
 * A finger stick logged in the journal — typed in by hand, or pushed in by a
 * Bluetooth meter — already carries everything a manual calibration needs: a
 * time and a reference value. All that is missing is the sensor lane reading
 * from the same moment, which is why every entry has to be paired against the
 * stored history before it can be used.
 *
 * The plan is a full reconciliation rather than an append: journal entries get
 * edited, re-timed and deleted, and the calibration derived from one has to
 * follow. Anything the user entered by hand is left strictly alone, and a point
 * the user removed stays removed: the journal entry behind it is still there, so
 * without that record every pass would derive it straight back.
 */
object JournalCalibrationPolicy {
    /**
     * How far a sensor reading may sit from the finger stick and still be
     * treated as the value the meter was measured against. A CGM reports every
     * one to five minutes, so a wider gap means the pairing is interpolated
     * across a stretch nothing was recorded in — exactly where a calibration
     * does the most damage.
     */
    const val MATCH_WINDOW_MS = 10L * 60L * 1000L

    /**
     * A hand-entered calibration this close to an entry is taken to be that same
     * finger stick, entered through the calibration sheet. The manual point wins
     * and the journal entry is skipped, so one measurement never lands twice.
     */
    const val DUPLICATE_WINDOW_MS = 60L * 1000L

    /** Shared by journal reconciliation and manual-profile import. */
    fun manualPointTakesPrecedence(timestamp: Long, manualTimestamps: Iterable<Long>): Boolean =
        manualTimestamps.any { abs(it - timestamp) <= DUPLICATE_WINDOW_MS }

    /** Values outside a plausible meter range are treated as mistyped, not as truth. */
    const val MIN_MGDL = 20f
    const val MAX_MGDL = 600f

    /** A clock-skewed entry from the future must not steer the current curve. */
    const val FUTURE_TOLERANCE_MS = 5L * 60L * 1000L

    /** A journal entry that carries a blood-glucose value. */
    data class JournalBloodGlucose(
        val entryId: Long,
        val timestamp: Long,
        val glucoseMgDl: Float,
    )

    /** Both sensor lanes as stored at one moment, in the user's display unit. */
    data class SensorLanes(
        val timestamp: Long,
        val autoValue: Float,
        val rawValue: Float,
    )

    data class Plan(
        val inserts: List<CalibrationEntity> = emptyList(),
        val updates: List<CalibrationEntity> = emptyList(),
        val deleteIds: List<Int> = emptyList(),
    ) {
        val isEmpty: Boolean get() = inserts.isEmpty() && updates.isEmpty() && deleteIds.isEmpty()
    }

    /**
     * Reconciles the journal-derived calibrations of one sensor.
     *
     * [history] must hold the sensor's own readings in the display unit.
     * [historyAvailable] separates a genuinely empty history from a failed
     * load: when the load failed, pairing-dependent updates and deletions
     * are deferred instead of reading the missing history as a confirmed
     * lack of pairing. Confirmed journal deletions and value-only edits at
     * the original time need no history and still apply.
     *
     * [existing] is the whole calibration table; rows belonging to other sensors
     * are ignored rather than deleted, since their history was never loaded.
     *
     * [dismissedTimestamps] are moments the user took a calibration away from. An
     * entry there counts as settled, the same way one beside a manual point does.
     *
     * [checkedSinceMillis] is the start of the period [entries] was loaded
     * for. A derived point older than that, or outside the span [history]
     * covers, was never actually rechecked — its entry may simply not have
     * been loaded — so it is kept rather than deleted. Without this, a
     * retired sensor whose tail still falls inside the lookback would lose
     * the calibrations from before the cutoff, rewriting historical values.
     *
     * [linkedEntries] is the authoritative lookup of the journal entries the
     * existing derived points link to, loaded by id regardless of age, or
     * null when that lookup was not done. It separates "not loaded" from
     * "confirmed gone or excluded": a point whose linked entry no longer
     * exists as a finger stick, whose value is no longer plausible is deleted even when it predates
     * the checked period or no history covers it. A still-valid linked
     * entry outside the checked period keeps its point, because pairing could not be rejudged for it; a value edit is
     * still reflected in that point, and a time edit only when a valid
     * pairing exists at the corrected time.
     */
    fun plan(
        entries: List<JournalBloodGlucose>,
        history: List<SensorLanes>,
        existing: List<CalibrationEntity>,
        sensorId: String,
        isMmol: Boolean,
        nowMillis: Long,
        matchesSensor: (String, String) -> Boolean,
        dismissedTimestamps: Set<Long>,
        checkedSinceMillis: Long = Long.MIN_VALUE,
        linkedEntries: List<JournalBloodGlucose>? = null,
        createNewPoints: Boolean = true,
        historyAvailable: Boolean = true,
    ): Plan {
        if (sensorId.isBlank()) return Plan()

        val ownRows = existing.filter { matchesSensor(it.sensorId, sensorId) }
        val derivedRows = ownRows.filter { it.journalEntryId != null }
        val settledTimestamps = ownRows.filter { it.journalEntryId == null }.map { it.timestamp } +
            dismissedTimestamps

        val orderedHistory = if (historyAvailable) history.sortedBy { it.timestamp } else emptyList()
        val desired = LinkedHashMap<Long, CalibrationEntity>()
        // Duplicate selection happens after pairing: candidates arrive
        // newest first, and only one that can actually be saved (or is
        // settled by a manual/dismissed point) blocks its duplicate
        // window. An unrelated entry just beyond the match window must
        // not discard an accepted point it can never replace — on a
        // retired sensor that replacement would not be inserted anyway.
        val blockedDuplicateTimestamps = mutableListOf<Long>()

        eligibleEntries(entries, nowMillis).forEach { entry ->
            if (blockedDuplicateTimestamps.any {
                    abs(it - entry.timestamp) <= DUPLICATE_WINDOW_MS
                }
            ) {
                return@forEach
            }
            if (manualPointTakesPrecedence(entry.timestamp, settledTimestamps)) {
                blockedDuplicateTimestamps += entry.timestamp
                return@forEach
            }
            val lanes = nearestLanes(orderedHistory, entry.timestamp) ?: return@forEach
            val autoValue = lanes.pairedValue() ?: return@forEach
            val rawValue = lanes.rawValue.takeIf { it.isFinite() && it > 0f } ?: autoValue
            desired[entry.entryId] = CalibrationEntity(
                timestamp = entry.timestamp,
                sensorId = sensorId,
                sensorValue = autoValue,
                sensorValueRaw = rawValue,
                userValue = displayValue(entry.glucoseMgDl, isMmol),
                isRawMode = false,
                journalEntryId = entry.entryId,
                valueUnit = if (isMmol) 1 else 0,
            )
            blockedDuplicateTimestamps += entry.timestamp
        }

        val existingByEntryId = derivedRows.associateBy { it.journalEntryId }
        // Only desired rows that will actually be saved may supersede an
        // existing point. On a retired sensor (createNewPoints = false) a
        // newly imported stick can win duplicate eligibility over the
        // linked stick, yet its point is never inserted; deleting the
        // existing point as superseded would leave neither calibration.
        val persistedDesired = desired.filter { (entryId, _) ->
            createNewPoints || entryId in existingByEntryId
        }
        val nonPersistedDesired = desired.filterKeys { it !in persistedDesired }
        val inserts = mutableListOf<CalibrationEntity>()
        val updates = mutableListOf<CalibrationEntity>()
        desired.forEach { (entryId, row) ->
            val current = existingByEntryId[entryId]
            if (current == null) {
                // Creating and maintaining are separate: a sensor group visited
                // only because it holds existing links (a retired sensor) must
                // not gain new points from unrelated recent sticks. Edits and
                // deletions of its existing links still reach it below.
                if (createNewPoints) inserts += row
                return@forEach
            }
            // The user's own on/off choice for a derived point survives a
            // re-pair, as does the record it was first derived under: records
            // sharing calibrations (a driver handover) reconcile together,
            // and rewriting the owner id would churn rows for no gain.
            val merged = row.copy(
                id = current.id,
                isEnabled = current.isEnabled,
                sensorId = current.sensorId,
            )
            if (merged != current) updates += merged
        }

        // A point this pass could actually judge may be deleted: its entry
        // was inside the loaded period and its moment inside the loaded
        // history's span. Anything older or outside that span was not
        // rechecked, however absent it looks from the desired set — unless
        // the linked-entry lookup confirms the entry itself is gone or
        // excluded, which needs no history to judge.
        val coverageStart = orderedHistory.firstOrNull()?.timestamp?.minus(MATCH_WINDOW_MS)
        val coverageEnd = orderedHistory.lastOrNull()?.timestamp?.plus(MATCH_WINDOW_MS)
        val linkedByEntryId = linkedEntries?.associateBy { it.entryId }
        val loadedEntryIds = entries.mapTo(hashSetOf()) { it.entryId }
        val linkedUpdates = mutableListOf<CalibrationEntity>()
        val linkedDeleteIds = mutableSetOf<Int>()

        // Duplicate winners are chosen across every surviving linked
        // point, not only against [desired]: correcting one entry's time
        // to within the duplicate window of another point — pre-cutoff,
        // or loaded but outside the history coverage so the later pass
        // preserves it — must not leave both calibrations weighting one
        // measurement twice. The winner rule matches eligibleEntries —
        // newest entry first, then highest id — and points already
        // superseded by a manual point or a persisted desired point, or
        // judged and rejected in the loaded period, do not compete.
        val oldDuplicateLoserIds = run {
            val candidates = derivedRows.mapNotNull { row ->
                val entryId = row.journalEntryId ?: return@mapNotNull null
                if (entryId in desired.keys) return@mapNotNull null
                val linked = linkedByEntryId?.get(entryId) ?: return@mapNotNull null
                if (linked.timestamp >= checkedSinceMillis &&
                    coverageStart != null && coverageEnd != null &&
                    linked.timestamp in coverageStart..coverageEnd &&
                    entryId in loadedEntryIds
                ) {
                    // Judged in the loaded period and not desired: this
                    // point is deleted below and must not knock out a
                    // surviving neighbour first. A point kept only
                    // because its duplicate replacement will not be
                    // persisted is the exception — it survives, so it
                    // competes like any other surviving point.
                    val keptForUnpersistedDuplicate = nonPersistedDesired.values.any {
                        abs(it.timestamp - linked.timestamp) <= DUPLICATE_WINDOW_MS
                    }
                    if (!keptForUnpersistedDuplicate) return@mapNotNull null
                }
                if (linkedEntryConfirmedGoneOrExcluded(
                        linkedByEntryId,
                        entryId,
                        nowMillis,
                    )
                ) {
                    return@mapNotNull null
                }
                if (manualPointTakesPrecedence(linked.timestamp, settledTimestamps) ||
                    persistedDesired.values.any {
                        abs(it.timestamp - linked.timestamp) <= DUPLICATE_WINDOW_MS
                    }
                ) {
                    return@mapNotNull null
                }
                // A retimed entry without a valid pairing at its corrected
                // time leaves the fit below; it must not first knock out
                // the still-valid point it now sits beside.
                if (linked.timestamp != row.timestamp &&
                    nearestLanes(orderedHistory, linked.timestamp)?.pairedValue() == null
                ) {
                    return@mapNotNull null
                }
                row to linked
            }.sortedWith(
                compareByDescending<Pair<CalibrationEntity, JournalBloodGlucose>> {
                    it.second.timestamp
                }.thenByDescending { it.second.entryId }
            )
            val keptTimestamps = mutableListOf<Long>()
            val losers = mutableSetOf<Int>()
            candidates.forEach { (row, linked) ->
                if (keptTimestamps.any {
                        abs(it - linked.timestamp) <= DUPLICATE_WINDOW_MS
                    }
                ) {
                    losers += row.id
                } else {
                    keptTimestamps += linked.timestamp
                }
            }
            losers
        }

        // Points whose only duplicate rival is a desired row that will
        // not be persisted survive this pass; the coverage deletion at
        // the end must not remove them for losing eligibility to a
        // replacement that is never saved.
        val protectedIds = derivedRows.mapNotNull { row ->
            val entryId = row.journalEntryId ?: return@mapNotNull null
            if (entryId in desired.keys) return@mapNotNull null
            val linked = linkedByEntryId?.get(entryId) ?: return@mapNotNull null
            if (linkedEntryConfirmedGoneOrExcluded(linkedByEntryId, entryId, nowMillis)) {
                return@mapNotNull null
            }
            val superseded = manualPointTakesPrecedence(linked.timestamp, settledTimestamps) ||
                persistedDesired.values.any {
                    it.journalEntryId != entryId &&
                        abs(it.timestamp - linked.timestamp) <= DUPLICATE_WINDOW_MS
                }
            if (superseded) return@mapNotNull null
            val rivalUnpersisted = nonPersistedDesired.values.any {
                abs(it.timestamp - linked.timestamp) <= DUPLICATE_WINDOW_MS
            }
            if (rivalUnpersisted) row.id else null
        }.toSet()

        // The linked lookup also carries edits to entries too old to be in
        // [entries]. Reflect a corrected value in the existing point
        // instead of leaving the stale pair behind. A corrected time is
        // applied only with a valid pairing at the new moment: the stored
        // sensor lanes belong to the old moment, so moving the point
        // without re-pairing would fit the stick against readings from
        // another time.
        derivedRows
            .filter { it.journalEntryId !in desired.keys }
            .forEach { row ->
                val entryId = row.journalEntryId ?: return@forEach
                val linked = linkedByEntryId?.get(entryId) ?: return@forEach
                if (linkedEntryConfirmedGoneOrExcluded(
                        linkedByEntryId,
                        entryId,
                        nowMillis,
                    )
                ) {
                    return@forEach
                }
                val judgeable = linked.timestamp >= checkedSinceMillis &&
                    coverageStart != null && coverageEnd != null &&
                    linked.timestamp in coverageStart..coverageEnd
                val superseded = manualPointTakesPrecedence(linked.timestamp, settledTimestamps) ||
                    persistedDesired.values.any {
                        it.journalEntryId != entryId &&
                            abs(it.timestamp - linked.timestamp) <= DUPLICATE_WINDOW_MS
                    }
                if (superseded || row.id in oldDuplicateLoserIds ||
                    (judgeable && entryId in loadedEntryIds && row.id !in protectedIds)
                ) {
                    // This pass saw the entry and deliberately did not
                    // desire it (manual precedence, a duplicate winner, or
                    // a failed guard), so the old point must not survive
                    // merely because its previous timestamp was unchecked.
                    linkedDeleteIds += row.id
                    return@forEach
                }
                if (!historyAvailable && linked.timestamp != row.timestamp) {
                    // The history load failed, so whether a valid pairing
                    // exists at the corrected time is unknown. Defer the
                    // retime — point, timestamp and value stay as they
                    // are — instead of deleting a still-valid point for
                    // a pairing this pass never actually checked. A
                    // genuinely empty history still drops it below.
                    return@forEach
                }

                val rowIsMmol = when (row.valueUnit) {
                    1 -> true
                    0 -> false
                    else -> isMmol
                }
                val linkedUserValue = displayValue(linked.glucoseMgDl, rowIsMmol)
                if (linked.timestamp == row.timestamp &&
                    abs(linkedUserValue - row.userValue) <= 0.001f
                ) {
                    return@forEach
                }

                val lanes = if (historyAvailable) nearestLanes(orderedHistory, linked.timestamp) else null
                if (lanes == null && linked.timestamp != row.timestamp) {
                    // The entry moved to a moment with no sensor reading
                    // to pair against — before the sensor started, after
                    // it ended, into a gap, or simply outside the loaded
                    // history. Whether the history is empty, starts after
                    // the corrected time or never covered it, no valid
                    // pairing at the corrected time can be established,
                    // and the stored lanes belong to the old moment.
                    // Keeping the point would fit the stick against
                    // readings from hours earlier or later, so the
                    // mismatched pair leaves the fit; the journal entry
                    // itself remains and can still be calibrated by hand.
                    // A value-only edit at the original time does not
                    // reach this branch and keeps its pairing below.
                    linkedDeleteIds += row.id
                    return@forEach
                }
                if (lanes != null) {
                    val autoValue = lanes.pairedValue()
                    if (autoValue == null) {
                        // A point kept because its duplicate replacement
                        // will not be persisted keeps its stored pairing
                        // at the original time even when the nearest lane
                        // now reads invalid; only the value follows.
                        if (!(row.id in protectedIds && linked.timestamp == row.timestamp)) {
                            linkedDeleteIds += row.id
                            return@forEach
                        }
                    } else {
                        val rawValue = lanes.rawValue.takeIf { it.isFinite() && it > 0f } ?: autoValue
                        linkedUpdates += row.copy(
                            timestamp = linked.timestamp,
                            sensorValue = autoValue,
                            sensorValueRaw = rawValue,
                            userValue = displayValue(linked.glucoseMgDl, isMmol),
                            isRawMode = false,
                            valueUnit = if (isMmol) 1 else 0,
                        )
                        return@forEach
                    }
                }

                linkedUpdates += row.copy(
                    timestamp = linked.timestamp,
                    userValue = linkedUserValue,
                    valueUnit = if (row.valueUnit == -1) {
                        if (isMmol) 1 else 0
                    } else {
                        row.valueUnit
                    },
                )
            }

        val linkedUpdateIds = linkedUpdates.mapTo(hashSetOf()) { it.id }
        val deleteIds = derivedRows
            .filter { it.journalEntryId !in desired.keys && it.id !in linkedUpdateIds }
            .filter { row ->
                row.id in linkedDeleteIds ||
                    linkedEntryConfirmedGoneOrExcluded(
                        linkedByEntryId,
                        row.journalEntryId,
                        nowMillis,
                    ) || (row.id !in protectedIds &&
                        row.timestamp >= checkedSinceMillis &&
                        coverageStart != null && coverageEnd != null &&
                        row.timestamp in coverageStart..coverageEnd)
            }
            .map { it.id }

        return Plan(
            inserts = inserts,
            updates = updates + linkedUpdates,
            deleteIds = deleteIds,
        )
    }

    /**
     * Groups sensor records that share one calibration table — after a driver
     * handover the legacy and current records have separate histories but the
     * same calibration rows. They must reconcile in one pass against their
     * combined history: planned separately, the finished record's pass cannot
     * pair entries taken after the handover and would delete their points.
     * Order is preserved, so the first id of a group (the current sensor,
     * when the caller lists it first) stays its representative.
     */
    internal fun groupSharingSensorIds(
        sensorIds: List<String>,
        sharesCalibrations: (String, String) -> Boolean,
    ): List<List<String>> {
        val groups = mutableListOf<MutableList<String>>()
        sensorIds.forEach { sensorId ->
            val group = groups.firstOrNull { sharesCalibrations(it.first(), sensorId) }
            if (group == null) groups += mutableListOf(sensorId) else group += sensorId
        }
        return groups
    }

    /**
     * One history out of several records' histories, oldest first. Where two
     * records hold a reading for the same moment the earlier-listed record
     * wins, so callers list the current record before the legacy one.
     */
    internal fun mergeHistories(histories: List<List<SensorLanes>>): List<SensorLanes> {
        val byTimestamp = LinkedHashMap<Long, SensorLanes>()
        histories.forEach { history ->
            history.forEach { lanes -> byTimestamp.putIfAbsent(lanes.timestamp, lanes) }
        }
        return byTimestamp.values.sortedBy { it.timestamp }
    }

    /**
     * Whether the linked-entry lookup proves a derived point's entry is gone
     * or can no longer calibrate in the selected mode. A null lookup proves
     * nothing, so the point is judged by the checked period and history
     * coverage alone; a still-valid linked entry likewise proves nothing
     * about pairing, so it does not condemn the point by itself.
     */
    private fun linkedEntryConfirmedGoneOrExcluded(
        linkedByEntryId: Map<Long, JournalBloodGlucose>?,
        journalEntryId: Long?,
        nowMillis: Long,
    ): Boolean {
        if (linkedByEntryId == null || journalEntryId == null) return false
        val linked = linkedByEntryId[journalEntryId] ?: return true
        return linked.timestamp <= 0L ||
            linked.timestamp > nowMillis + FUTURE_TOLERANCE_MS ||
            !linked.glucoseMgDl.isFinite() ||
            linked.glucoseMgDl !in MIN_MGDL..MAX_MGDL
    }

    /**
     * Entries worth pairing, newest first. Two finger sticks a few seconds
     * apart are one measurement entered twice, and counting both would
     * weight that moment double in the fit, so [plan] keeps only the
     * newest candidate in each duplicate window that can actually pair.
     */
    private fun eligibleEntries(
        entries: List<JournalBloodGlucose>,
        nowMillis: Long,
    ): List<JournalBloodGlucose> = entries
        .asSequence()
        .filter { it.timestamp > 0L && it.timestamp <= nowMillis + FUTURE_TOLERANCE_MS }
        .filter { it.glucoseMgDl.isFinite() && it.glucoseMgDl in MIN_MGDL..MAX_MGDL }
        .sortedWith(compareByDescending<JournalBloodGlucose> { it.timestamp }.thenByDescending { it.entryId })
        .toList()

    /** The stored reading closest to [timestamp], or null when none is near enough. */
    private fun nearestLanes(orderedHistory: List<SensorLanes>, timestamp: Long): SensorLanes? {
        if (orderedHistory.isEmpty()) return null
        var low = 0
        var high = orderedHistory.size - 1
        var best: SensorLanes? = null
        var bestDistance = Long.MAX_VALUE
        while (low <= high) {
            val mid = (low + high) / 2
            val candidate = orderedHistory[mid]
            val distance = abs(candidate.timestamp - timestamp)
            if (distance < bestDistance) {
                bestDistance = distance
                best = candidate
            }
            when {
                candidate.timestamp < timestamp -> low = mid + 1
                candidate.timestamp > timestamp -> high = mid - 1
                else -> return candidate
            }
        }
        return best?.takeIf { bestDistance <= MATCH_WINDOW_MS }
    }

    /**
     * The lane value a calibration pairs against: the auto value when valid,
     * otherwise the raw value.
     */
    private fun SensorLanes.pairedValue(): Float? =
        autoValue.takeIf { it.isFinite() && it > 0f }
            ?: rawValue.takeIf { it.isFinite() && it > 0f }

    /**
     * Calibrations are stored in the display unit, the way the calibration sheet
     * writes them; the journal always stores mg/dL.
     */
    private fun displayValue(mgdl: Float, isMmol: Boolean): Float =
        if (isMmol) mgdl / MGDL_PER_MMOL else mgdl

    private const val MGDL_PER_MMOL = 18.0182f
}
