package tk.glucodata.data.calibration

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.data.ExportPackageExporter

class JournalCalibrationPolicyTests {
    private val now = 1_700_000_000_000L
    private val sensor = "SENSOR-A"
    private val exactMatch: (String, String) -> Boolean = { a, b -> a == b }

    private fun minutesAgo(minutes: Long) = now - minutes * 60_000L

    private fun entry(id: Long, timestamp: Long, mgdl: Float, fromMeter: Boolean = false) =
        JournalCalibrationPolicy.JournalBloodGlucose(id, timestamp, mgdl, fromMeter)

    /** A reading every five minutes for the last two hours, flat at [autoValue]. */
    private fun history(autoValue: Float = 100f, rawValue: Float = 96f) =
        (0..24).map { step ->
            JournalCalibrationPolicy.SensorLanes(
                timestamp = minutesAgo(step * 5L),
                autoValue = autoValue,
                rawValue = rawValue,
            )
        }

    private fun plan(
        entries: List<JournalCalibrationPolicy.JournalBloodGlucose>,
        existing: List<CalibrationEntity> = emptyList(),
        history: List<JournalCalibrationPolicy.SensorLanes> = history(),
        isMmol: Boolean = false,
        dismissed: Set<Long> = emptySet(),
        calibrateAllEntries: Boolean = true,
        autoMeterWhenStable: Boolean = false,
        checkedSinceMillis: Long = Long.MIN_VALUE,
        linkedEntries: List<JournalCalibrationPolicy.JournalBloodGlucose>? = null,
        matchesSensor: (String, String) -> Boolean = exactMatch,
        sensorId: String = sensor,
        createNewPoints: Boolean = true,
        historyAvailable: Boolean = true,
    ) = JournalCalibrationPolicy.plan(
        entries = entries,
        history = history,
        existing = existing,
        sensorId = sensorId,
        isMmol = isMmol,
        nowMillis = now,
        matchesSensor = matchesSensor,
        dismissedTimestamps = dismissed,
        calibrateAllEntries = calibrateAllEntries,
        autoMeterWhenStable = autoMeterWhenStable,
        checkedSinceMillis = checkedSinceMillis,
        linkedEntries = linkedEntries,
        createNewPoints = createNewPoints,
        historyAvailable = historyAvailable,
    )


    /** Auto-meter mode alone: the journal-wide mode is off. */
    private fun autoPlan(
        entries: List<JournalCalibrationPolicy.JournalBloodGlucose>,
        existing: List<CalibrationEntity> = emptyList(),
        history: List<JournalCalibrationPolicy.SensorLanes> = history(),
        isMmol: Boolean = false,
        checkedSinceMillis: Long = Long.MIN_VALUE,
        linkedEntries: List<JournalCalibrationPolicy.JournalBloodGlucose>? = null,
        sensorId: String = sensor,
        createNewPoints: Boolean = true,
    ) = plan(
        entries = entries,
        existing = existing,
        history = history,
        isMmol = isMmol,
        calibrateAllEntries = false,
        autoMeterWhenStable = true,
        checkedSinceMillis = checkedSinceMillis,
        linkedEntries = linkedEntries,
        sensorId = sensorId,
        createNewPoints = createNewPoints,
    )

    /** Readings every five minutes, rising [perStep] mg/dL each step towards now. */
    private fun risingHistory(perStep: Float) =
        (0..24).map { step ->
            JournalCalibrationPolicy.SensorLanes(
                timestamp = minutesAgo(step * 5L),
                autoValue = 140f - step * perStep,
                rawValue = 136f - step * perStep,
            )
        }

    @Test
    fun pairsAnEntryWithTheSensorLanesFromTheSameMoment() {
        val result = plan(listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 120f)))

        assertEquals(1, result.inserts.size)
        val point = result.inserts.single()
        assertEquals(minutesAgo(10), point.timestamp)
        assertEquals(sensor, point.sensorId)
        assertEquals(100f, point.sensorValue, 0.001f)
        assertEquals(96f, point.sensorValueRaw, 0.001f)
        assertEquals(120f, point.userValue, 0.001f)
        assertEquals(1L, point.journalEntryId)
    }

    @Test
    fun storesTheReferenceValueInTheDisplayUnit() {
        val result = plan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 180f)),
            isMmol = true,
        )

        assertEquals(9.99f, result.inserts.single().userValue, 0.01f)
    }

    @Test
    fun skipsAnEntryWithNoReadingNearIt() {
        val stale = listOf(
            JournalCalibrationPolicy.SensorLanes(minutesAgo(120), 100f, 96f),
        )
        val result = plan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 120f)),
            history = stale,
        )

        assertTrue(result.isEmpty)
    }

    @Test
    fun skipsImplausibleValues() {
        val result = plan(
            listOf(
                entry(id = 1L, timestamp = minutesAgo(10), mgdl = 4f),
                entry(id = 2L, timestamp = minutesAgo(20), mgdl = 900f),
                entry(id = 3L, timestamp = now + 60L * 60_000L, mgdl = 120f),
            )
        )

        assertTrue(result.isEmpty)
    }

    @Test
    fun leavesAHandEnteredCalibrationToStandForItsOwnFingerStick() {
        val manual = CalibrationEntity(
            id = 7,
            timestamp = minutesAgo(10),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 118f,
        )
        val result = plan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10) + 20_000L, mgdl = 120f)),
            existing = listOf(manual),
        )

        assertTrue(result.isEmpty)
    }

    @Test
    fun countsOneMeasurementOnceWhenItWasLoggedTwice() {
        val result = plan(
            listOf(
                entry(id = 1L, timestamp = minutesAgo(10), mgdl = 120f),
                entry(id = 2L, timestamp = minutesAgo(10) + 15_000L, mgdl = 121f),
            )
        )

        assertEquals(1, result.inserts.size)
        assertEquals(2L, result.inserts.single().journalEntryId)
    }

    @Test
    fun rePairsADerivedPointWhenItsEntryIsEdited() {
        val derived = CalibrationEntity(
            id = 3,
            timestamp = minutesAgo(10),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 120f,
            isEnabled = false,
            journalEntryId = 1L,
        )
        val result = plan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 145f)),
            existing = listOf(derived),
        )

        assertTrue(result.inserts.isEmpty())
        val updated = result.updates.single()
        assertEquals(3, updated.id)
        assertEquals(145f, updated.userValue, 0.001f)
        // The user switched this point off; re-pairing must not switch it back on.
        assertEquals(false, updated.isEnabled)
    }

    @Test
    fun leavesAnUnchangedDerivedPointAlone() {
        val derived = CalibrationEntity(
            id = 3,
            timestamp = minutesAgo(10),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 120f,
            journalEntryId = 1L,
        )
        val result = plan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 120f)),
            existing = listOf(derived),
        )

        assertTrue(result.isEmpty)
    }

    @Test
    fun removesADerivedPointWhoseEntryIsGone() {
        val derived = CalibrationEntity(
            id = 3,
            timestamp = minutesAgo(10),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 120f,
            journalEntryId = 1L,
        )
        val result = plan(entries = emptyList(), existing = listOf(derived))

        assertEquals(listOf(3), result.deleteIds)
    }

    @Test
    fun neverTouchesHandEnteredOrOtherSensorRows() {
        val manual = CalibrationEntity(
            id = 4,
            timestamp = minutesAgo(45),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 110f,
        )
        val otherSensor = CalibrationEntity(
            id = 5,
            timestamp = minutesAgo(30),
            sensorId = "SENSOR-B",
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 130f,
            journalEntryId = 9L,
        )
        val result = plan(entries = emptyList(), existing = listOf(manual, otherSensor))

        assertTrue(result.isEmpty)
    }

    @Test
    fun aRemovedPointIsNotDerivedAgainWhileItsEntryRemains() {
        val result = plan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 120f)),
            dismissed = setOf(minutesAgo(10)),
        )

        assertTrue(result.isEmpty)
    }

    @Test
    fun aRemovedPointLeavesTheOtherEntriesPairing() {
        val result = plan(
            entries = listOf(
                entry(id = 1L, timestamp = minutesAgo(10), mgdl = 120f),
                entry(id = 2L, timestamp = minutesAgo(40), mgdl = 130f),
            ),
            dismissed = setOf(minutesAgo(10)),
        )

        assertEquals(listOf(2L), result.inserts.map { it.journalEntryId })
    }

    @Test
    fun theDuplicateOfARemovedEntryDoesNotStepInForIt() {
        val result = plan(
            entries = listOf(
                entry(id = 1L, timestamp = minutesAgo(10), mgdl = 120f),
                entry(id = 2L, timestamp = minutesAgo(10) - 30_000L, mgdl = 121f),
            ),
            dismissed = setOf(minutesAgo(10)),
        )

        assertTrue(result.inserts.isEmpty())
    }















    @Test
    fun aPointOlderThanTheCheckedPeriodIsKept() {
        // A retired sensor's tail is still inside the lookback, but this
        // point's entry predates it and was never loaded. Deleting the point
        // would rewrite that stretch of historical values.
        val dayMs = 24L * 60L * 60_000L
        val derived = CalibrationEntity(
            id = 3,
            timestamp = now - 31 * dayMs,
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 112f,
            journalEntryId = 1L,
        )
        val result = plan(
            entries = emptyList(),
            existing = listOf(derived),
            checkedSinceMillis = now - 30 * dayMs,
        )

        assertTrue(result.isEmpty)
    }

    @Test
    fun aPointOutsideTheLoadedHistorySpanIsKept() {
        // The loaded history starts two hours ago; a point from before that
        // cannot be judged by this pass, even inside the checked period.
        val derived = CalibrationEntity(
            id = 3,
            timestamp = minutesAgo(24 * 60),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 112f,
            journalEntryId = 1L,
        )
        val result = plan(entries = emptyList(), existing = listOf(derived))

        assertTrue(result.isEmpty)
    }

    @Test
    fun deletingAFingerStickPastThirtyDaysRemovesItsPoint() {
        // The entry predates the lookback and the loaded history, but the
        // linked-entry lookup confirms it is gone, so the point goes too.
        val dayMs = 24L * 60L * 60_000L
        val derived = CalibrationEntity(
            id = 3,
            timestamp = now - 31 * dayMs,
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 112f,
            journalEntryId = 1L,
        )
        val result = plan(
            entries = emptyList(),
            existing = listOf(derived),
            checkedSinceMillis = now - 30 * dayMs,
            linkedEntries = emptyList(),
        )

        assertEquals(listOf(3), result.deleteIds)
    }


    @Test
    fun aStillValidOlderEntryKeepsItsPoint() {
        // The linked entry exists and stays eligible; it merely fell
        // outside the lookback, so its point is preserved, not deleted.
        val dayMs = 24L * 60L * 60_000L
        val derived = CalibrationEntity(
            id = 3,
            timestamp = now - 31 * dayMs,
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 112f,
            journalEntryId = 1L,
        )
        val result = plan(
            entries = emptyList(),
            existing = listOf(derived),
            history = emptyList(),
            checkedSinceMillis = now - 30 * dayMs,
            linkedEntries = listOf(
                entry(id = 1L, timestamp = now - 31 * dayMs, mgdl = 112f)
            ),
        )

        assertTrue(result.isEmpty)
    }

    @Test
    fun correctingAnOlderFingerStickDropsItsPointWithoutHistory() {
        // The entry is outside the lookback and no history covers the
        // corrected time, so no pairing at the new moment can be
        // established. Moving the point there with the old moment's
        // sensor lanes would fit the stick against readings from two
        // hours earlier; even a disabled row must not keep that
        // mismatched pair ready to re-enter the fit.
        val dayMs = 24L * 60L * 60_000L
        val derived = CalibrationEntity(
            id = 3,
            timestamp = now - 31 * dayMs,
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 112f,
            isEnabled = false,
            journalEntryId = 1L,
            valueUnit = 0,
        )
        val correctedAt = now - 31 * dayMs + 2 * 60 * 60_000L
        val result = plan(
            entries = emptyList(),
            existing = listOf(derived),
            history = emptyList(),
            checkedSinceMillis = now - 30 * dayMs,
            linkedEntries = listOf(entry(id = 1L, timestamp = correctedAt, mgdl = 145f)),
        )

        assertEquals(listOf(3), result.deleteIds)
        assertTrue(result.updates.isEmpty())
    }

    @Test
    fun retimingAnEnabledOlderFingerStickWithoutHistoryDropsThePoint() {
        // An enabled point whose stick is retimed by two hours with no
        // history at the corrected time must leave the fit instead of
        // staying active on the original sensor pairing, well outside
        // the ten-minute match window.
        val dayMs = 24L * 60L * 60_000L
        val derived = CalibrationEntity(
            id = 3,
            timestamp = now - 31 * dayMs,
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 112f,
            journalEntryId = 1L,
            valueUnit = 0,
        )
        val correctedAt = now - 31 * dayMs + 2 * 60 * 60_000L
        val result = plan(
            entries = emptyList(),
            existing = listOf(derived),
            history = emptyList(),
            checkedSinceMillis = now - 30 * dayMs,
            linkedEntries = listOf(entry(id = 1L, timestamp = correctedAt, mgdl = 112f)),
        )

        assertEquals(listOf(3), result.deleteIds)
        assertTrue(result.updates.isEmpty())
    }

    @Test
    fun retimingAnOlderFingerStickRePairsWhenHistoryExistsAtCorrectedTime() {
        // The corrected moment is covered by the loaded history, so the
        // point moves and takes the sensor lanes from the new moment
        // instead of keeping the pairing from forty minutes earlier.
        val derived = CalibrationEntity(
            id = 3,
            timestamp = minutesAgo(50),
            sensorId = sensor,
            sensorValue = 90f,
            sensorValueRaw = 86f,
            userValue = 112f,
            journalEntryId = 1L,
            valueUnit = 0,
        )
        val result = plan(
            entries = emptyList(),
            existing = listOf(derived),
            checkedSinceMillis = minutesAgo(5),
            linkedEntries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 112f)),
        )

        assertTrue(result.deleteIds.isEmpty())
        val updated = result.updates.single()
        assertEquals(minutesAgo(10), updated.timestamp)
        assertEquals(100f, updated.sensorValue, 0.001f)
        assertEquals(96f, updated.sensorValueRaw, 0.001f)
        assertEquals(112f, updated.userValue, 0.001f)
    }

    @Test
    fun editingOnlyTheValueOfAnOlderFingerStickKeepsItsPairing() {
        // A value-only edit at the original time needs no new pairing:
        // the stored sensor lanes were read at that moment, so the point
        // follows the corrected value and stays in the fit even with no
        // history loaded.
        val dayMs = 24L * 60L * 60_000L
        val derived = CalibrationEntity(
            id = 3,
            timestamp = now - 31 * dayMs,
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 112f,
            journalEntryId = 1L,
            valueUnit = 0,
        )
        val result = plan(
            entries = emptyList(),
            existing = listOf(derived),
            history = emptyList(),
            checkedSinceMillis = now - 30 * dayMs,
            linkedEntries = listOf(
                entry(id = 1L, timestamp = now - 31 * dayMs, mgdl = 145f)
            ),
        )

        assertTrue(result.deleteIds.isEmpty())
        val updated = result.updates.single()
        assertEquals(now - 31 * dayMs, updated.timestamp)
        assertEquals(145f, updated.userValue, 0.001f)
        assertEquals(100f, updated.sensorValue, 0.001f)
        assertEquals(96f, updated.sensorValueRaw, 0.001f)
    }

    @Test
    fun correctingAnOlderFingerStickKeepsTheStoredUnit() {
        val dayMs = 24L * 60L * 60_000L
        val derived = CalibrationEntity(
            id = 3,
            timestamp = now - 31 * dayMs,
            sensorId = sensor,
            sensorValue = 5.6f,
            sensorValueRaw = 5.3f,
            userValue = 6.2f,
            journalEntryId = 1L,
            valueUnit = 1,
        )
        val result = plan(
            entries = emptyList(),
            existing = listOf(derived),
            history = emptyList(),
            isMmol = false,
            checkedSinceMillis = now - 30 * dayMs,
            linkedEntries = listOf(
                entry(id = 1L, timestamp = now - 31 * dayMs, mgdl = 180f)
            ),
        )

        val updated = result.updates.single()
        assertEquals(9.99f, updated.userValue, 0.01f)
        assertEquals(1, updated.valueUnit)
        assertEquals(5.6f, updated.sensorValue, 0.001f)
    }

    @Test
    fun correctingAnOlderFingerStickRePairsWhenHistoryCoversIt() {
        // Just before the checked period, but the loaded pre-cutoff
        // history covers the corrected moment, so the sensor lanes move
        // with the entry instead of staying at the old pairing.
        val derived = CalibrationEntity(
            id = 3,
            timestamp = minutesAgo(20),
            sensorId = sensor,
            sensorValue = 90f,
            sensorValueRaw = 86f,
            userValue = 112f,
            journalEntryId = 1L,
            valueUnit = 0,
        )
        val result = plan(
            entries = emptyList(),
            existing = listOf(derived),
            checkedSinceMillis = minutesAgo(5),
            linkedEntries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 145f)),
        )

        val updated = result.updates.single()
        assertEquals(minutesAgo(10), updated.timestamp)
        assertEquals(100f, updated.sensorValue, 0.001f)
        assertEquals(96f, updated.sensorValueRaw, 0.001f)
        assertEquals(145f, updated.userValue, 0.001f)
    }





    @Test
    fun movingARecentFingerStickOutsideTheHistoryDropsItsPoint() {
        // The entry was corrected to before the sensor's loaded history
        // starts. No reading pairs at the new time, so the point must go
        // instead of moving there with the old moment's sensor lanes.
        val derived = CalibrationEntity(
            id = 3,
            timestamp = minutesAgo(10),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 112f,
            journalEntryId = 1L,
            valueUnit = 0,
        )
        val moved = entry(id = 1L, timestamp = minutesAgo(24 * 60), mgdl = 112f)
        val result = plan(
            entries = listOf(moved),
            existing = listOf(derived),
            checkedSinceMillis = minutesAgo(30 * 24 * 60),
            linkedEntries = listOf(moved),
        )

        assertEquals(listOf(3), result.deleteIds)
        assertTrue(result.updates.isEmpty())
    }

    @Test
    fun correctingAnOlderEntryIntoAnotherOlderPointsWindowKeepsOnePoint() {
        // Both points predate the checked period. Correcting one entry's
        // time to within a minute of the other must not leave both
        // calibrations weighting the same measurement twice. With no
        // history at the corrected time the retimed entry cannot pair
        // there, so its point leaves the fit and the still-valid point
        // beside it is the one that stays.
        val dayMs = 24L * 60L * 60_000L
        val corrected = CalibrationEntity(
            id = 3,
            timestamp = now - 32 * dayMs,
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 112f,
            journalEntryId = 1L,
            valueUnit = 0,
        )
        val other = CalibrationEntity(
            id = 4,
            timestamp = now - 31 * dayMs,
            sensorId = sensor,
            sensorValue = 101f,
            sensorValueRaw = 97f,
            userValue = 113f,
            journalEntryId = 2L,
            valueUnit = 0,
        )
        // Corrected to 30 seconds after the other entry. It is the newer
        // of the pair, but without a pairing at the corrected time it
        // must not knock out the other point before leaving the fit.
        val correctedAt = now - 31 * dayMs + 30_000L
        val result = plan(
            entries = emptyList(),
            existing = listOf(corrected, other),
            history = emptyList(),
            checkedSinceMillis = now - 30 * dayMs,
            linkedEntries = listOf(
                entry(id = 1L, timestamp = correctedAt, mgdl = 145f),
                entry(id = 2L, timestamp = now - 31 * dayMs, mgdl = 113f),
            ),
        )

        assertEquals(listOf(3), result.deleteIds)
        assertTrue(result.updates.isEmpty())
    }

    @Test
    fun correctingAnOlderEntryToJustBeforeAnotherOlderPointDropsTheCorrectedOne() {
        // Same pair, but the correction lands 30 seconds before the other
        // entry, making the other the duplicate winner: the corrected
        // point is removed and the winner is left untouched.
        val dayMs = 24L * 60L * 60_000L
        val corrected = CalibrationEntity(
            id = 3,
            timestamp = now - 32 * dayMs,
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 112f,
            journalEntryId = 1L,
            valueUnit = 0,
        )
        val other = CalibrationEntity(
            id = 4,
            timestamp = now - 31 * dayMs,
            sensorId = sensor,
            sensorValue = 101f,
            sensorValueRaw = 97f,
            userValue = 113f,
            journalEntryId = 2L,
            valueUnit = 0,
        )
        val result = plan(
            entries = emptyList(),
            existing = listOf(corrected, other),
            history = emptyList(),
            checkedSinceMillis = now - 30 * dayMs,
            linkedEntries = listOf(
                entry(id = 1L, timestamp = now - 31 * dayMs - 30_000L, mgdl = 145f),
                entry(id = 2L, timestamp = now - 31 * dayMs, mgdl = 113f),
            ),
        )

        assertEquals(listOf(3), result.deleteIds)
        assertTrue(result.updates.isEmpty())
    }



    @Test
    fun advancingTheCutoffToJustBeforeAnAcceptedStickRetainsItsPoint() {
        // The stick sits five minutes inside the checked period; the sync
        // loads history from one match window before the cutoff, so the
        // stick still pairs and the already
        // accepted point is retained instead of dropping out of desired.
        val stick = minutesAgo(10)
        val derived = CalibrationEntity(
            id = 3,
            timestamp = stick,
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 112f,
            journalEntryId = 1L,
        )
        val stickEntry = entry(id = 1L, timestamp = stick, mgdl = 112f)
        val result = plan(
            entries = listOf(stickEntry),
            existing = listOf(derived),
            checkedSinceMillis = stick - 5 * 60_000L,
            linkedEntries = listOf(stickEntry),
        )

        assertTrue(result.isEmpty)
    }

    @Test
    fun recordsSharingCalibrationsGroupTogether() {
        val shares: (String, String) -> Boolean = { a, b ->
            a == b || setOf(a, b) == setOf("LEGACY", "CURRENT")
        }
        val groups = JournalCalibrationPolicy.groupSharingSensorIds(
            listOf("CURRENT", "OTHER", "LEGACY"),
            shares,
        )

        assertEquals(listOf(listOf("CURRENT", "LEGACY"), listOf("OTHER")), groups)
    }

    @Test
    fun mergedHistoryKeepsTheEarlierListedRecordAtASharedMoment() {
        val current = listOf(
            JournalCalibrationPolicy.SensorLanes(minutesAgo(10), 100f, 96f),
        )
        val legacy = listOf(
            JournalCalibrationPolicy.SensorLanes(minutesAgo(60), 90f, 86f),
            JournalCalibrationPolicy.SensorLanes(minutesAgo(10), 130f, 126f),
        )
        val merged = JournalCalibrationPolicy.mergeHistories(listOf(current, legacy))

        assertEquals(listOf(minutesAgo(60), minutesAgo(10)), merged.map { it.timestamp })
        assertEquals(100f, merged.last().autoValue, 0.001f)
    }

    @Test
    fun aHandoverReconcilesAgainstTheCombinedHistory() {
        // Legacy record ran until an hour ago, current record since. The
        // legacy point and a stick taken after the handover both survive one
        // combined pass; the legacy pass alone would have deleted the new
        // point it cannot pair.
        val shares: (String, String) -> Boolean = { a, b ->
            a == b || setOf(a, b) == setOf("LEGACY", "CURRENT")
        }
        val legacyHistory = (12..24).map { step ->
            JournalCalibrationPolicy.SensorLanes(minutesAgo(step * 5L), 90f, 86f)
        }
        val currentHistory = (0..11).map { step ->
            JournalCalibrationPolicy.SensorLanes(minutesAgo(step * 5L), 100f, 96f)
        }
        val legacyPoint = CalibrationEntity(
            id = 3,
            timestamp = minutesAgo(90),
            sensorId = "LEGACY",
            sensorValue = 90f,
            sensorValueRaw = 86f,
            userValue = 95f,
            journalEntryId = 1L,
        )
        val result = plan(
            entries = listOf(
                entry(id = 1L, timestamp = minutesAgo(90), mgdl = 95f),
                entry(id = 2L, timestamp = minutesAgo(10), mgdl = 112f),
            ),
            existing = listOf(legacyPoint),
            history = JournalCalibrationPolicy.mergeHistories(
                listOf(currentHistory, legacyHistory)
            ),
            matchesSensor = shares,
            sensorId = "CURRENT",
        )

        assertTrue(result.deleteIds.isEmpty())
        assertTrue(result.updates.isEmpty())
        assertEquals(listOf(2L), result.inserts.map { it.journalEntryId })
    }

    @Test
    fun aRetiredSensorGroupMaintainsLinksWithoutCreatingNewPoints() {
        // The retired sensor is visited only because it holds an existing
        // link. A new stick in the overlap must not create a point there,
        // while deleting the linked stick still removes its point.
        val derived = CalibrationEntity(
            id = 3,
            timestamp = minutesAgo(60),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 112f,
            journalEntryId = 1L,
        )
        val created = plan(
            entries = listOf(
                entry(id = 1L, timestamp = minutesAgo(60), mgdl = 112f),
                entry(id = 2L, timestamp = minutesAgo(10), mgdl = 118f),
            ),
            existing = listOf(derived),
            linkedEntries = listOf(entry(id = 1L, timestamp = minutesAgo(60), mgdl = 112f)),
            createNewPoints = false,
        )
        assertTrue(created.inserts.isEmpty())
        assertTrue(created.deleteIds.isEmpty())

        val deleted = plan(
            entries = listOf(entry(id = 2L, timestamp = minutesAgo(10), mgdl = 118f)),
            existing = listOf(derived),
            linkedEntries = emptyList(),
            createNewPoints = false,
        )
        assertTrue(deleted.inserts.isEmpty())
        assertEquals(listOf(3), deleted.deleteIds)
    }

    @Test
    fun anUnpersistedDuplicateReplacementKeepsTheRetiredSensorsPoint() {
        // A stick imported within a minute after the linked stick wins
        // duplicate eligibility, but on a retired sensor its point is
        // never inserted. The existing point must not be deleted as
        // superseded by a replacement that is not saved — neither when
        // the linked stick is inside the loaded period nor when it
        // predates it.
        val derived = CalibrationEntity(
            id = 3,
            timestamp = minutesAgo(60),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 112f,
            journalEntryId = 1L,
        )
        val imported = entry(id = 2L, timestamp = minutesAgo(60) + 30_000L, mgdl = 118f)
        val loaded = plan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(60), mgdl = 112f), imported),
            existing = listOf(derived),
            linkedEntries = listOf(entry(id = 1L, timestamp = minutesAgo(60), mgdl = 112f)),
            createNewPoints = false,
        )
        assertTrue(loaded.isEmpty)

        val preCutoff = plan(
            entries = listOf(imported),
            existing = listOf(derived),
            checkedSinceMillis = minutesAgo(30),
            linkedEntries = listOf(entry(id = 1L, timestamp = minutesAgo(60), mgdl = 112f)),
            createNewPoints = false,
        )
        assertTrue(preCutoff.isEmpty)
    }

    @Test
    fun anUnpairableDuplicateBeyondTheMatchWindowKeepsTheRetiredSensorsPoint() {
        // Boundary case: the final reading is at T, the linked stick at
        // T+9:45 still pairs inside the ten-minute match window, and an
        // unrelated entry 30 seconds later sits at T+10:15, outside it.
        // The newer entry must not win duplicate selection and then fail
        // to pair, deleting the accepted point with no replacement.
        val finalReading = minutesAgo(30)
        val linkedAt = finalReading + 9 * 60_000L + 45_000L
        val derived = CalibrationEntity(
            id = 3,
            timestamp = linkedAt,
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 112f,
            journalEntryId = 1L,
        )
        val tailHistory = listOf(
            JournalCalibrationPolicy.SensorLanes(finalReading, 100f, 96f),
        )
        val unrelated = entry(id = 2L, timestamp = linkedAt + 30_000L, mgdl = 118f)

        val kept = plan(
            entries = listOf(entry(id = 1L, timestamp = linkedAt, mgdl = 112f), unrelated),
            existing = listOf(derived),
            history = tailHistory,
            linkedEntries = listOf(entry(id = 1L, timestamp = linkedAt, mgdl = 112f)),
            createNewPoints = false,
        )
        assertTrue(kept.isEmpty)

        // Actually deleting the linked stick still removes its point.
        val deleted = plan(
            entries = listOf(unrelated),
            existing = listOf(derived),
            history = tailHistory,
            linkedEntries = emptyList(),
            createNewPoints = false,
        )
        assertEquals(listOf(3), deleted.deleteIds)
        assertTrue(deleted.inserts.isEmpty())
    }

    @Test
    fun aFailedHistoryLoadDefersARetimeInsteadOfDroppingThePoint() {
        // The history load failed, so no pairing at the corrected time
        // could be checked. The point stays exactly as it is until a
        // pass with history judges the retime; a genuinely empty
        // history still drops it (covered above). A value-only edit at
        // the original time needs no history and still applies.
        val dayMs = 24L * 60L * 60_000L
        val derived = CalibrationEntity(
            id = 3,
            timestamp = now - 31 * dayMs,
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 112f,
            journalEntryId = 1L,
            valueUnit = 0,
        )
        val correctedAt = now - 31 * dayMs + 2 * 60 * 60_000L
        val retimed = plan(
            entries = emptyList(),
            existing = listOf(derived),
            history = emptyList(),
            checkedSinceMillis = now - 30 * dayMs,
            linkedEntries = listOf(entry(id = 1L, timestamp = correctedAt, mgdl = 145f)),
            historyAvailable = false,
        )
        assertTrue(retimed.isEmpty)

        val valueOnly = plan(
            entries = emptyList(),
            existing = listOf(derived),
            history = emptyList(),
            checkedSinceMillis = now - 30 * dayMs,
            linkedEntries = listOf(entry(id = 1L, timestamp = now - 31 * dayMs, mgdl = 145f)),
            historyAvailable = false,
        )
        assertTrue(valueOnly.deleteIds.isEmpty())
        assertEquals(145f, valueOnly.updates.single().userValue, 0.001f)
    }

    @Test
    fun duplicateResolutionIncludesALoadedPointOutsideHistoryCoverage() {
        // History ends twenty minutes ago, so coverage ends ten minutes
        // ago. A pre-cutoff stick retimed to just inside coverage pairs
        // and would move its point beside a loaded point just beyond
        // coverage, which the later pass preserves. Both must not
        // survive weighting one measurement twice: the newer loaded
        // point wins and the retimed point is removed.
        val tailHistory = (4..24).map { step ->
            JournalCalibrationPolicy.SensorLanes(minutesAgo(step * 5L), 100f, 96f)
        }
        val retimed = CalibrationEntity(
            id = 3,
            timestamp = minutesAgo(50),
            sensorId = sensor,
            sensorValue = 90f,
            sensorValueRaw = 86f,
            userValue = 112f,
            journalEntryId = 1L,
            valueUnit = 0,
        )
        val loaded = CalibrationEntity(
            id = 4,
            timestamp = minutesAgo(10) + 15_000L,
            sensorId = sensor,
            sensorValue = 101f,
            sensorValueRaw = 97f,
            userValue = 113f,
            journalEntryId = 2L,
            valueUnit = 0,
        )
        val loadedEntry = entry(id = 2L, timestamp = minutesAgo(10) + 15_000L, mgdl = 113f)
        val result = plan(
            entries = listOf(loadedEntry),
            existing = listOf(retimed, loaded),
            history = tailHistory,
            checkedSinceMillis = minutesAgo(10),
            linkedEntries = listOf(
                entry(id = 1L, timestamp = minutesAgo(10) - 30_000L, mgdl = 112f),
                loadedEntry,
            ),
        )

        assertEquals(listOf(3), result.deleteIds)
        assertTrue(result.inserts.isEmpty())
        assertTrue(result.updates.isEmpty())
    }

    @Test
    fun anUnpersistedDuplicateKeepsThePointWhenItsNearestLaneIsInvalid() {
        // Dense history: the imported stick pairs with the valid lane
        // after it, while the linked stick's nearest lane reads invalid.
        // The replacement is not inserted on the retired sensor, so the
        // existing point keeps its stored pairing instead of being
        // deleted for the invalid lane.
        val derived = CalibrationEntity(
            id = 3,
            timestamp = minutesAgo(60),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 112f,
            journalEntryId = 1L,
        )
        val denseHistory = listOf(
            JournalCalibrationPolicy.SensorLanes(minutesAgo(60) - 40_000L, 0f, 0f),
            JournalCalibrationPolicy.SensorLanes(minutesAgo(60) + 80_000L, 100f, 96f),
        )
        val result = plan(
            entries = listOf(
                entry(id = 1L, timestamp = minutesAgo(60), mgdl = 145f),
                entry(id = 2L, timestamp = minutesAgo(60) + 50_000L, mgdl = 118f),
            ),
            existing = listOf(derived),
            history = denseHistory,
            linkedEntries = listOf(entry(id = 1L, timestamp = minutesAgo(60), mgdl = 145f)),
            createNewPoints = false,
        )

        assertTrue(result.inserts.isEmpty())
        assertTrue(result.deleteIds.isEmpty())
        val updated = result.updates.single()
        assertEquals(145f, updated.userValue, 0.001f)
        assertEquals(100f, updated.sensorValue, 0.001f)
    }

    @Test
    fun anOlderBackupRestoresItsJournalModeNotTheCurrentMeterMode() {
        // A backup from before the auto-meter mode existed carries only
        // calibrateFromJournal. Restoring it onto a meter-only device
        // must not keep the current meter mode on: both modes on would
        // resolve to meter-only and reconciliation could purge the
        // restored journal points that fail the meter guards.
        assertEquals(
            true to false,
            ExportPackageExporter.restoredJournalCalibrationModes(
                JSONObject().put("calibrateFromJournal", true),
                currentCalibrateFromJournal = false,
                currentAutoMeterCalibration = true,
            ),
        )
        // The same older backup with the journal mode off restores to
        // both modes off, not to the device's current meter mode.
        assertEquals(
            false to false,
            ExportPackageExporter.restoredJournalCalibrationModes(
                JSONObject().put("calibrateFromJournal", false),
                currentCalibrateFromJournal = false,
                currentAutoMeterCalibration = true,
            ),
        )
        // A current backup carries both modes and restores them as-is.
        assertEquals(
            false to true,
            ExportPackageExporter.restoredJournalCalibrationModes(
                JSONObject()
                    .put("calibrateFromJournal", false)
                    .put("autoMeterCalibration", true),
                currentCalibrateFromJournal = true,
                currentAutoMeterCalibration = false,
            ),
        )
        // A section older than both modes leaves the current modes alone.
        assertEquals(
            false to true,
            ExportPackageExporter.restoredJournalCalibrationModes(
                JSONObject(),
                currentCalibrateFromJournal = false,
                currentAutoMeterCalibration = true,
            ),
        )
    }

    @Test
    fun autoMeterAcceptsTheDeviationBoundary() {
        // 30% of 100 mg/dL is the cap; exactly at it still calibrates. Both
        // lanes sit at 100, so both are exactly at their own boundary.
        val result = autoPlan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 130f, fromMeter = true)),
            history = history(autoValue = 100f, rawValue = 100f),
        )

        assertEquals(1, result.inserts.size)
    }

    @Test
    fun autoMeterCalibratesAMeterReadingWhileStable() {
        val result = autoPlan(listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 112f, fromMeter = true)))

        assertEquals(1, result.inserts.size)
        assertEquals(112f, result.inserts.single().userValue, 0.001f)
    }

    @Test
    fun autoMeterCalibratesAgainstRawOnlyHistory() {
        // Pairing already falls back to the raw lane, so the stability guard
        // must judge that lane instead of dropping every meter reading.
        val rawOnly = (0..24).map { step ->
            JournalCalibrationPolicy.SensorLanes(
                timestamp = minutesAgo(step * 5L),
                autoValue = 0f,
                rawValue = 100f,
            )
        }
        val result = autoPlan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 112f, fromMeter = true)),
            history = rawOnly,
        )

        assertEquals(1, result.inserts.size)
        assertEquals(100f, result.inserts.single().sensorValue, 0.001f)
    }

    @Test
    fun autoMeterIgnoresTypedEntries() {
        val result = autoPlan(listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 112f)))

        assertTrue(result.isEmpty)
    }

    @Test
    fun autoMeterIsNotShadowedByATypedCopyOfTheSameStick() {
        // A typed copy logged seconds after the meter reading cannot calibrate
        // in this mode, so it must not win the duplicate window either.
        val result = autoPlan(
            listOf(
                entry(id = 1L, timestamp = minutesAgo(10), mgdl = 112f, fromMeter = true),
                entry(id = 2L, timestamp = minutesAgo(10) + 15_000L, mgdl = 112f),
            )
        )

        assertEquals(1, result.inserts.size)
        assertEquals(1L, result.inserts.single().journalEntryId)
    }

    @Test
    fun autoMeterNeedsEnoughHistoryToCallItStable() {
        val sparse = listOf(
            JournalCalibrationPolicy.SensorLanes(minutesAgo(10), 100f, 96f),
            JournalCalibrationPolicy.SensorLanes(minutesAgo(5), 100f, 96f),
        )
        val result = autoPlan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 112f, fromMeter = true)),
            history = sparse,
        )

        assertTrue(result.isEmpty)
    }

    @Test
    fun autoMeterPairsAgainstTheReadingBeforeTheStickNotAfterIt() {
        // The nearest sample sits a minute after the stick at a different
        // value; the guard only judged the curve before the stick, so the
        // point must pair against the last pre-stick reading instead.
        val history = listOf(
            JournalCalibrationPolicy.SensorLanes(minutesAgo(25), 100f, 96f),
            JournalCalibrationPolicy.SensorLanes(minutesAgo(20), 100f, 96f),
            JournalCalibrationPolicy.SensorLanes(minutesAgo(14), 100f, 96f),
            JournalCalibrationPolicy.SensorLanes(minutesAgo(9), 130f, 126f),
        )
        val result = autoPlan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 112f, fromMeter = true)),
            history = history,
        )

        assertEquals(1, result.inserts.size)
        assertEquals(100f, result.inserts.single().sensorValue, 0.001f)
    }

    @Test
    fun autoMeterQualifyingSecondReadingReplacesTheAcceptedFirstPoint() {
        // The newest qualifying candidate still wins the duplicate window:
        // a second stick inside the deviation guard replaces the first
        // point instead of weighting the same moment twice.
        val accepted = CalibrationEntity(
            id = 7,
            timestamp = minutesAgo(10),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 100f,
            userValue = 105f,
            journalEntryId = 1L,
        )
        val result = autoPlan(
            entries = listOf(
                entry(id = 1L, timestamp = minutesAgo(10), mgdl = 105f, fromMeter = true),
                entry(id = 2L, timestamp = minutesAgo(10) + 30_000L, mgdl = 112f, fromMeter = true),
            ),
            existing = listOf(accepted),
            history = history(autoValue = 100f, rawValue = 100f),
        )

        assertEquals(listOf(7), result.deleteIds)
        assertEquals(2L, result.inserts.single().journalEntryId)
        assertEquals(112f, result.inserts.single().userValue, 0.001f)
    }

    @Test
    fun autoMeterRejectedSecondReadingKeepsTheAcceptedFirstPoint() {
        // Both lanes are flat at 100. The first stick (105) was accepted;
        // a second meter stick 30 seconds later (180) fails the deviation
        // guard. Choosing the duplicate winner before the guards would
        // delete the accepted point and replace it with nothing.
        val accepted = CalibrationEntity(
            id = 7,
            timestamp = minutesAgo(10),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 100f,
            userValue = 105f,
            journalEntryId = 1L,
        )
        val result = autoPlan(
            entries = listOf(
                entry(id = 1L, timestamp = minutesAgo(10), mgdl = 105f, fromMeter = true),
                entry(id = 2L, timestamp = minutesAgo(10) + 30_000L, mgdl = 180f, fromMeter = true),
            ),
            existing = listOf(accepted),
            history = history(autoValue = 100f, rawValue = 100f),
        )

        assertTrue(result.isEmpty)
    }

    @Test
    fun autoMeterRejectsAStableRawLaneTooFarFromTheMeter() {
        // Raw is flat but at 160 against a meter value of 105: stability
        // passes, deviation fails, so the point must not calibrate raw.
        val result = autoPlan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 105f, fromMeter = true)),
            history = history(autoValue = 100f, rawValue = 160f),
        )

        assertTrue(result.isEmpty)
    }

    @Test
    fun autoMeterRejectsAnImplausibleDeviation() {
        // Sensor flat at 100; a meter value of 160 is 60% away.
        val result = autoPlan(listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 160f, fromMeter = true)))

        assertTrue(result.isEmpty)
    }

    @Test
    fun autoMeterRejectsDivergentRawHistoryAndDropsThePointAfterModeSwitch() {
        // Auto is steady at 100, raw rises 120 to 160 over the stability
        // window, meter reads 105. The auto guards pass, the raw guards
        // fail both ways, so no point may be created for the raw lane to
        // consume after the user switches display mode — and a point
        // derived before this check is removed on the next pass.
        val divergent = listOf(25L, 20L, 15L, 10L).zip(listOf(120f, 133f, 147f, 160f))
            .map { (minutes, raw) ->
                JournalCalibrationPolicy.SensorLanes(minutesAgo(minutes), 100f, raw)
            }
        val meter = entry(id = 1L, timestamp = minutesAgo(10), mgdl = 105f, fromMeter = true)

        val created = autoPlan(entries = listOf(meter), history = divergent)
        assertTrue(created.isEmpty)

        val derived = CalibrationEntity(
            id = 3,
            timestamp = minutesAgo(10),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 160f,
            userValue = 105f,
            journalEntryId = 1L,
        )
        val reconciled = autoPlan(
            entries = listOf(meter),
            existing = listOf(derived),
            history = divergent,
        )
        assertEquals(listOf(3), reconciled.deleteIds)
    }

    @Test
    fun autoMeterWaitsOutARecentRiseAfterAFlatStretch() {
        // Flat at 100 for ten minutes, then rising 2 mg/dL/min for five: the
        // whole-window slope and range pass, but the stick lands on the rise.
        val history = (0..15).map { minute ->
            val value = if (minute <= 10) 100f else 100f + (minute - 10) * 2f
            JournalCalibrationPolicy.SensorLanes(
                timestamp = minutesAgo(25L - minute),
                autoValue = value,
                rawValue = value - 4f,
            )
        }
        val result = autoPlan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 112f, fromMeter = true)),
            history = history,
        )

        assertTrue(result.isEmpty)
    }

    @Test
    fun autoMeterWaitsOutARisingCurve() {
        // 10 mg/dL per five minutes is 2 mg/dL/min, twice the stable limit.
        val result = autoPlan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 125f, fromMeter = true)),
            history = risingHistory(perStep = 10f),
        )

        assertTrue(result.isEmpty)
    }

    @Test
    fun autoMeterWaitsOutAnExcursionThatReturnsToItsStart() {
        // 100 -> 119 -> 100 -> 100 across the window: endpoint slope is zero
        // and the range is inside its cap, but the curve plainly moved.
        val excursion = listOf(
            JournalCalibrationPolicy.SensorLanes(minutesAgo(25), 100f, 96f),
            JournalCalibrationPolicy.SensorLanes(minutesAgo(20), 119f, 115f),
            JournalCalibrationPolicy.SensorLanes(minutesAgo(15), 100f, 96f),
            JournalCalibrationPolicy.SensorLanes(minutesAgo(10), 100f, 96f),
        )
        val result = autoPlan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 112f, fromMeter = true)),
            history = excursion,
        )

        assertTrue(result.isEmpty)
    }

    @Test
    fun autoMeterWorksInMmol() {
        val mmolHistory = (0..24).map { step ->
            JournalCalibrationPolicy.SensorLanes(
                timestamp = minutesAgo(step * 5L),
                autoValue = 5.6f,
                rawValue = 5.3f,
            )
        }
        val result = autoPlan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 112f, fromMeter = true)),
            history = mmolHistory,
            isMmol = true,
        )

        assertEquals(1, result.inserts.size)
    }

    @Test
    fun bothModesOffRemovesDerivedPoints() {
        val derived = CalibrationEntity(
            id = 3,
            timestamp = minutesAgo(10),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 112f,
            journalEntryId = 1L,
        )
        val result = plan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 112f, fromMeter = true)),
            existing = listOf(derived),
            calibrateAllEntries = false,
            autoMeterWhenStable = false,
        )

        assertEquals(listOf(3), result.deleteIds)
    }

    @Test
    fun switchingToMeterOnlyRemovesTypedLinksOnARetiredSensorWithoutCreatingPoints() {
        // Integration with journal reconciliation: sensor B is current, so
        // retired sensor A is visited with createNewPoints = false.
        // Switching from journal-wide to meter-only must remove A's
        // excluded typed link even though it predates the checked period,
        // keep A's meter link, and create nothing there from a recent
        // meter stick.
        val typed = CalibrationEntity(
            id = 3,
            timestamp = minutesAgo(60),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 100f,
            userValue = 112f,
            journalEntryId = 1L,
        )
        val meter = CalibrationEntity(
            id = 4,
            timestamp = minutesAgo(50),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 100f,
            userValue = 105f,
            journalEntryId = 2L,
        )
        val result = autoPlan(
            entries = listOf(entry(id = 3L, timestamp = minutesAgo(10), mgdl = 105f, fromMeter = true)),
            existing = listOf(typed, meter),
            history = history(autoValue = 100f, rawValue = 100f),
            checkedSinceMillis = minutesAgo(30),
            linkedEntries = listOf(
                entry(id = 1L, timestamp = minutesAgo(60), mgdl = 112f),
                entry(id = 2L, timestamp = minutesAgo(50), mgdl = 105f, fromMeter = true),
            ),
            createNewPoints = false,
        )

        assertEquals(listOf(3), result.deleteIds)
        assertTrue(result.inserts.isEmpty())
        assertTrue(result.updates.isEmpty())
    }

    @Test
    fun aGuardRejectedPointIsNotProtectedByAnUnpersistedReplacementOnARetiredSensor() {
        // Meter-only mode on a retired sensor: the existing 180 mg/dL point
        // fails the deviation guard against flat 100 mg/dL history, and the
        // passing 110 mg/dL stick 30 seconds later will not be inserted
        // there. The rejected point must not survive merely because its
        // replacement will not be saved.
        val rejected = CalibrationEntity(
            id = 3,
            timestamp = minutesAgo(10),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 100f,
            userValue = 180f,
            journalEntryId = 1L,
        )
        val result = autoPlan(
            entries = listOf(
                entry(id = 2L, timestamp = minutesAgo(10) + 30_000L, mgdl = 110f, fromMeter = true)
            ),
            existing = listOf(rejected),
            history = history(autoValue = 100f, rawValue = 100f),
            checkedSinceMillis = minutesAgo(30),
            linkedEntries = listOf(
                entry(id = 1L, timestamp = minutesAgo(10), mgdl = 180f, fromMeter = true)
            ),
            createNewPoints = false,
        )

        assertEquals(listOf(3), result.deleteIds)
        assertTrue(result.inserts.isEmpty())
        assertTrue(result.updates.isEmpty())
    }
}
