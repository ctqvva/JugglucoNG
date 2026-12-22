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

    /**
     * Guards for the opt-in "auto-calibrate from a connected meter" mode, which
     * needs no per-reading confirmation from the user and therefore only accepts
     * a finger stick taken while the CGM curve was flat. The slope limit is the
     * same one the calibration sheet calls "optimal conditions"
     * (|trend| < 1 mg/dL per minute); the window and range caps keep a noisy or
     * gappy stretch from passing on endpoints alone.
     */
    const val STABILITY_WINDOW_MS = 15L * 60L * 1000L
    const val STABILITY_MIN_SPAN_MS = 10L * 60L * 1000L
    const val STABILITY_MIN_POINTS = 3
    const val STABILITY_MAX_SLOPE_MGDL_PER_MIN = 1.0f
    const val STABILITY_MAX_RANGE_MGDL = 20f

    /**
     * How far the curve may stray from the straight line between the window's
     * endpoints. Endpoint slope alone lets an excursion that climbs away and
     * returns to its starting value pass as flat; the stick was still taken
     * on a curve that had just moved.
     */
    const val STABILITY_MAX_EXCURSION_MGDL = 10f

    /**
     * The most recent stretch is judged on its own as well: a curve flat for ten
     * minutes and then rising steeply averages out over the whole window, but the
     * finger stick still lands on the rise.
     */
    const val STABILITY_RECENT_WINDOW_MS = 5L * 60L * 1000L

    /**
     * A meter value further than this from the sensor is not auto-calibrated:
     * that far apart, a contaminated strip, a wrong pairing or a sensor fault is
     * more likely than a correction the fit should absorb unseen. The reading
     * stays in the journal and can still be calibrated by hand.
     */
    const val AUTO_MAX_DEVIATION_MGDL = 25f
    const val AUTO_MAX_DEVIATION_FRACTION = 0.30f

    /** A journal entry that carries a blood-glucose value. */
    data class JournalBloodGlucose(
        val entryId: Long,
        val timestamp: Long,
        val glucoseMgDl: Float,
        /** Pushed in by a connected Bluetooth meter, not typed or imported. */
        val fromMeter: Boolean = false,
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
     * [calibrateAllEntries] is the existing "calibrate from BG entries" mode:
     * every entry pairs. [autoMeterWhenStable] is the narrower mode beside it:
     * only a connected meter's own reading pairs, and only while the CGM curve
     * was stable and the two values are not implausibly far apart. With both
     * off nothing is desired, which is how switching both off removes the
     * derived points.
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
        calibrateAllEntries: Boolean = true,
        autoMeterWhenStable: Boolean = false,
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
        // The guarded auto-meter mode pairs against the last reading at or
        // before the stick, never one after it: its stability guard only
        // judged the curve before the stick. The broad journal mode keeps
        // nearest-sample pairing.
        val lanesFor = { timestamp: Long ->
            if (!calibrateAllEntries && autoMeterWhenStable) {
                latestLanesAtOrBefore(orderedHistory, timestamp)
            } else {
                nearestLanes(orderedHistory, timestamp)
            }
        }
        val desired = LinkedHashMap<Long, CalibrationEntity>()
        val meterOnly = !calibrateAllEntries && autoMeterWhenStable
        // Duplicate selection happens after pairing and, in meter-only
        // mode, after the guards: candidates arrive newest first, and only
        // a candidate that can actually be saved (or is settled by a
        // manual/dismissed point) blocks the rest of its duplicate window.
        // A rejected second meter reading, or an unrelated entry beyond
        // the match window, must not discard an accepted first reading.
        val blockedDuplicateTimestamps = mutableListOf<Long>()

        eligibleEntries(entries, nowMillis, calibrateAllEntries, autoMeterWhenStable).forEach { entry ->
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
            val lanes = lanesFor(entry.timestamp) ?: return@forEach
            val autoValue = lanes.pairedValue() ?: return@forEach
            val rawValue = lanes.rawValue.takeIf { it.isFinite() && it > 0f } ?: autoValue
            if (!calibrateAllEntries &&
                !(autoMeterWhenStable && entry.fromMeter &&
                    autoMeterGuardsPass(orderedHistory, lanes, entry, isMmol))
            ) {
                return@forEach
            }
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
                        calibrateAllEntries,
                        autoMeterWhenStable,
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
            if (linkedEntryConfirmedGoneOrExcluded(
                    linkedByEntryId,
                    entryId,
                    nowMillis,
                    calibrateAllEntries,
                    autoMeterWhenStable,
                )
            ) {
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
            if (!rivalUnpersisted) return@mapNotNull null
            // In meter-only mode the retained point must itself pass the
            // guards: a correction the mode rejects must not stay active
            // merely because its passing replacement will not be saved on
            // this (retired) sensor. The rival passed at nearly the same
            // moment, so the history needed to judge this point is loaded.
            if (meterOnly) {
                val lanes = lanesFor(linked.timestamp) ?: return@mapNotNull null
                if (!autoMeterGuardsPass(orderedHistory, lanes, linked, isMmol)) {
                    return@mapNotNull null
                }
            }
            row.id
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
                        calibrateAllEntries,
                        autoMeterWhenStable,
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
                        calibrateAllEntries,
                        autoMeterWhenStable,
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
        calibrateAllEntries: Boolean = true,
        autoMeterWhenStable: Boolean = false,
    ): Boolean {
        if (linkedByEntryId == null || journalEntryId == null) return false
        val linked = linkedByEntryId[journalEntryId] ?: return true
        // Switching from journal-wide to meter-only excludes typed links
        // wherever they sit, including on a retired sensor visited only
        // to maintain them; with both modes off every link is excluded.
        if (!calibrateAllEntries && !(autoMeterWhenStable && linked.fromMeter)) return true
        return linked.timestamp <= 0L ||
            linked.timestamp > nowMillis + FUTURE_TOLERANCE_MS ||
            !linked.glucoseMgDl.isFinite() ||
            linked.glucoseMgDl !in MIN_MGDL..MAX_MGDL
    }

    /**
     * The auto-meter guards, judged per lane. A journal-derived point is
     * consumed by both the auto and the raw calibration lane, so a lane
     * that is present at the stick must pass its own stability and
     * deviation checks: auto steady at 100 while raw rises 120 to 160 must
     * not fit the raw lane to the meter value, including after the user
     * switches display mode later. A lane with no valid reading at the
     * stick stores the other lane's value, so there is nothing separate
     * to judge for it.
     */
    private fun autoMeterGuardsPass(
        orderedHistory: List<SensorLanes>,
        lanes: SensorLanes,
        entry: JournalBloodGlucose,
        isMmol: Boolean,
    ): Boolean {
        val auto = lanes.autoValue.takeIf { it.isFinite() && it > 0f }
        val raw = lanes.rawValue.takeIf { it.isFinite() && it > 0f }
        if (auto == null && raw == null) return false
        if (auto != null &&
            !(isStableAt(orderedHistory, entry.timestamp, isMmol) { it.autoValue } &&
                deviationAcceptable(entry.glucoseMgDl, auto, isMmol))
        ) {
            return false
        }
        if (raw != null &&
            !(isStableAt(orderedHistory, entry.timestamp, isMmol) { it.rawValue } &&
                deviationAcceptable(entry.glucoseMgDl, raw, isMmol))
        ) {
            return false
        }
        return true
    }

    /**
     * Entries worth pairing, newest first. Two finger sticks a few seconds
     * apart are one measurement entered twice, and counting both would
     * weight that moment double in the fit, so [plan] keeps only the
     * newest candidate in each duplicate window that can actually pair
     * and, in meter-only mode, pass its guards.
     */
    private fun eligibleEntries(
        entries: List<JournalBloodGlucose>,
        nowMillis: Long,
        calibrateAllEntries: Boolean,
        autoMeterWhenStable: Boolean,
    ): List<JournalBloodGlucose> {
        val ordered = entries
            .asSequence()
            // Sources that cannot calibrate in the selected mode are excluded
            // before the duplicate winner is chosen: in auto-meter-only mode a
            // typed copy logged seconds after the meter reading must not win
            // the window and then be rejected, discarding the meter reading.
            .filter { calibrateAllEntries || (autoMeterWhenStable && it.fromMeter) }
            .filter { it.timestamp > 0L && it.timestamp <= nowMillis + FUTURE_TOLERANCE_MS }
            .filter { it.glucoseMgDl.isFinite() && it.glucoseMgDl in MIN_MGDL..MAX_MGDL }
            .sortedWith(compareByDescending<JournalBloodGlucose> { it.timestamp }.thenByDescending { it.entryId })
            .toList()

        return ordered
    }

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

    /** The stored reading at or just before [timestamp], within the match window. */
    private fun latestLanesAtOrBefore(
        orderedHistory: List<SensorLanes>,
        timestamp: Long,
    ): SensorLanes? {
        val lanes = orderedHistory.lastOrNull { it.timestamp <= timestamp } ?: return null
        return lanes.takeIf { timestamp - it.timestamp <= MATCH_WINDOW_MS }
    }

    /**
     * The lane value a calibration pairs against: the auto value when valid,
     * otherwise the raw value. Raw-only history is paired this way, so the
     * stability guard must judge the same lane instead of rejecting it.
     */
    private fun SensorLanes.pairedValue(): Float? =
        autoValue.takeIf { it.isFinite() && it > 0f }
            ?: rawValue.takeIf { it.isFinite() && it > 0f }

    /**
     * Whether one lane's curve was flat in the [STABILITY_WINDOW_MS] before
     * [timestamp]. Needs enough readings spread over most of the window: with a
     * gap where the curve could have moved unseen, the answer is no. Only
     * readings where [laneValue] is valid count, so a lane that was absent
     * for most of the window cannot borrow the other lane's flatness.
     */
    internal fun isStableAt(
        history: List<SensorLanes>,
        timestamp: Long,
        isMmol: Boolean,
        laneValue: (SensorLanes) -> Float = { it.pairedValue() ?: Float.NaN },
    ): Boolean {
        val window = history.mapNotNull { lanes ->
            if (lanes.timestamp !in (timestamp - STABILITY_WINDOW_MS)..timestamp) {
                null
            } else {
                laneValue(lanes).takeIf { it.isFinite() && it > 0f }
                    ?.let { lanes.timestamp to mgdl(it, isMmol) }
            }
        }.sortedBy { it.first }
        if (window.size < STABILITY_MIN_POINTS) return false
        val first = window.first()
        val last = window.last()
        val spanMs = last.first - first.first
        if (spanMs < STABILITY_MIN_SPAN_MS) return false
        val valuesMgDl = window.map { it.second }
        if (valuesMgDl.max() - valuesMgDl.min() > STABILITY_MAX_RANGE_MGDL) return false
        val slope = abs(valuesMgDl.last() - valuesMgDl.first()) / (spanMs / 60_000f)
        if (slope >= STABILITY_MAX_SLOPE_MGDL_PER_MIN) return false
        // An excursion away from the endpoint line and back has zero endpoint
        // slope, so judge the stray itself, not only where the curve ended.
        val excursion = window.maxOf { (pointTimestamp, valueMgDl) ->
            val fraction = (pointTimestamp - first.first).toFloat() / spanMs
            val onLine = valuesMgDl.first() + fraction * (valuesMgDl.last() - valuesMgDl.first())
            abs(valueMgDl - onLine)
        }
        if (excursion > STABILITY_MAX_EXCURSION_MGDL) return false
        // The whole-window slope averages a recent rise away, so the last few
        // minutes have to be flat on their own. With sparse readings the recent
        // stretch is extended back to the previous reading so it always holds
        // at least two points to judge.
        var recentStart = window.indexOfFirst { it.first >= timestamp - STABILITY_RECENT_WINDOW_MS }
        if (recentStart < 0) recentStart = window.lastIndex
        if (window.size - recentStart < 2) recentStart = window.lastIndex - 1
        val recentSpanMs = window.last().first - window[recentStart].first
        if (recentSpanMs <= 0L) return false
        val recentSlope = abs(valuesMgDl.last() - valuesMgDl[recentStart]) / (recentSpanMs / 60_000f)
        return recentSlope < STABILITY_MAX_SLOPE_MGDL_PER_MIN
    }

    internal fun deviationAcceptable(meterMgDl: Float, sensorDisplayValue: Float, isMmol: Boolean): Boolean {
        val sensorMgDl = mgdl(sensorDisplayValue, isMmol)
        if (!meterMgDl.isFinite() || !sensorMgDl.isFinite() || sensorMgDl <= 0f) return false
        val allowed = maxOf(AUTO_MAX_DEVIATION_MGDL, AUTO_MAX_DEVIATION_FRACTION * sensorMgDl)
        return abs(meterMgDl - sensorMgDl) <= allowed
    }

    private fun mgdl(displayValue: Float, isMmol: Boolean): Float =
        if (isMmol) displayValue * MGDL_PER_MMOL else displayValue

    /**
     * Calibrations are stored in the display unit, the way the calibration sheet
     * writes them; the journal always stores mg/dL.
     */
    private fun displayValue(mgdl: Float, isMmol: Boolean): Float =
        if (isMmol) mgdl / MGDL_PER_MMOL else mgdl

    private const val MGDL_PER_MMOL = 18.0182f
}
