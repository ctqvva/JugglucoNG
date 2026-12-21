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
     * [history] must hold the sensor's own readings in the display unit and must
     * not be empty — an empty history is indistinguishable from "no entry pairs
     * any more", and acting on it would wipe every derived point. The caller
     * checks that before planning.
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
    ): Plan {
        if (sensorId.isBlank()) return Plan()

        val ownRows = existing.filter { matchesSensor(it.sensorId, sensorId) }
        val derivedRows = ownRows.filter { it.journalEntryId != null }
        val settledTimestamps = ownRows.filter { it.journalEntryId == null }.map { it.timestamp } +
            dismissedTimestamps

        val orderedHistory = history.sortedBy { it.timestamp }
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
        // In meter-only mode duplicate selection happens after the guards:
        // candidates arrive newest first, and only a candidate that actually
        // qualifies (or is settled by a manual/dismissed point) blocks the
        // rest of its duplicate window. A second meter reading rejected by
        // the deviation guard must not discard an accepted first reading.
        val blockedDuplicateTimestamps = mutableListOf<Long>()

        eligibleEntries(entries, nowMillis, calibrateAllEntries, autoMeterWhenStable).forEach { entry ->
            if (meterOnly && blockedDuplicateTimestamps.any {
                    abs(it - entry.timestamp) <= DUPLICATE_WINDOW_MS
                }
            ) {
                return@forEach
            }
            if (manualPointTakesPrecedence(entry.timestamp, settledTimestamps)) {
                if (meterOnly) blockedDuplicateTimestamps += entry.timestamp
                return@forEach
            }
            val lanes = lanesFor(entry.timestamp) ?: return@forEach
            val autoValue = lanes.autoValue.takeIf { it.isFinite() && it > 0f }
                ?: lanes.rawValue.takeIf { it.isFinite() && it > 0f }
                ?: return@forEach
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
            if (meterOnly) blockedDuplicateTimestamps += entry.timestamp
        }

        val existingByEntryId = derivedRows.associateBy { it.journalEntryId }
        val inserts = mutableListOf<CalibrationEntity>()
        val updates = mutableListOf<CalibrationEntity>()
        desired.forEach { (entryId, row) ->
            val current = existingByEntryId[entryId]
            if (current == null) {
                inserts += row
                return@forEach
            }
            // The user's own on/off choice for a derived point survives a re-pair.
            val merged = row.copy(id = current.id, isEnabled = current.isEnabled)
            if (merged != current) updates += merged
        }

        val deleteIds = derivedRows
            .filter { it.journalEntryId !in desired.keys }
            .map { it.id }

        return Plan(inserts = inserts, updates = updates, deleteIds = deleteIds)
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
     * weight that moment double in the fit. The broad journal mode chooses
     * the newest here; meter-only mode returns every candidate so [plan]
     * can choose the newest one that passes its guards instead.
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

        if (!calibrateAllEntries && autoMeterWhenStable) return ordered

        val kept = mutableListOf<JournalBloodGlucose>()
        ordered.forEach { candidate ->
            if (kept.none { abs(it.timestamp - candidate.timestamp) <= DUPLICATE_WINDOW_MS }) {
                kept += candidate
            }
        }
        return kept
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
