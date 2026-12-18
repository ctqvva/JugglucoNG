package tk.glucodata.data.calibration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JournalCalibrationPolicyTests {
    private val now = 1_700_000_000_000L
    private val sensor = "SENSOR-A"
    private val exactMatch: (String, String) -> Boolean = { a, b -> a == b }

    private fun minutesAgo(minutes: Long) = now - minutes * 60_000L

    private fun entry(id: Long, timestamp: Long, mgdl: Float) =
        JournalCalibrationPolicy.JournalBloodGlucose(id, timestamp, mgdl)

    /** A reading every five minutes for the last two hours, flat at [autoValue]. */
    private fun history(autoValue: Float = 100f, rawValue: Float = 96f) =
        (0..24).map { step ->
            JournalCalibrationPolicy.SensorLanes(
                timestamp = minutesAgo(step * 5L),
                autoValue = autoValue,
                rawValue = rawValue,
            )
        }

    /** History rising [riseMgdlPerMin] mg/dL/min, a reading every 5 minutes for 60 min. */
    private fun risingHistory(riseMgdlPerMin: Float) =
        (0..12).map { step ->
            val minutes = step * 5L
            JournalCalibrationPolicy.SensorLanes(
                timestamp = minutesAgo(minutes),
                autoValue = 100f + riseMgdlPerMin * (60f - minutes),
                rawValue = 96f + riseMgdlPerMin * (60f - minutes),
            )
        }

    private fun plan(
        entries: List<JournalCalibrationPolicy.JournalBloodGlucose>,
        existing: List<CalibrationEntity> = emptyList(),
        history: List<JournalCalibrationPolicy.SensorLanes> = history(),
        isMmol: Boolean = false,
        dismissed: Set<Long> = emptySet(),
    ) = JournalCalibrationPolicy.plan(
        entries = entries,
        history = history,
        existing = existing,
        sensorId = sensor,
        isMmol = isMmol,
        nowMillis = now,
        matchesSensor = exactMatch,
        dismissedTimestamps = dismissed,
    )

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
        assertTrue(point.isEnabled)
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
    fun gatesAJournalPointTakenOnAFastRise() {
        val result = plan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 150f)),
            history = risingHistory(2f),
        )
        assertEquals(1, result.inserts.size)
        assertFalse(result.inserts.single().isEnabled)
    }

    @Test
    fun gatesAJournalPointTakenOnAFastFall() {
        val result = plan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(30), mgdl = 80f)),
            history = risingHistory(-2f),
        )
        assertEquals(1, result.inserts.size)
        assertFalse(result.inserts.single().isEnabled)
    }

    @Test
    fun keepsAJournalPointTakenOnFlatGlucose() {
        val result = plan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 120f)),
            history = risingHistory(0.3f),
        )
        assertEquals(1, result.inserts.size)
        assertTrue(result.inserts.single().isEnabled)
    }

    @Test
    fun gatesOnFastRiseMeasuredInMmolHistory() {
        // A 2 mg/dL/min rise expressed in mmol/L: divide the values, not the rate.
        val mmolHistory = risingHistory(2f).map {
            it.copy(autoValue = it.autoValue / 18.0182f, rawValue = it.rawValue / 18.0182f)
        }
        val result = plan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 150f)),
            history = mmolHistory,
            isMmol = true,
        )
        assertEquals(1, result.inserts.size)
        assertFalse(result.inserts.single().isEnabled)
    }

    @Test
    fun allowsAPointWhenTheSlopeWindowHasTooFewReadings() {
        val sparse = listOf(
            JournalCalibrationPolicy.SensorLanes(minutesAgo(10), 100f, 96f),
            JournalCalibrationPolicy.SensorLanes(minutesAgo(40), 100f, 96f),
        )
        val result = plan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 120f)),
            history = sparse,
        )
        assertEquals(1, result.inserts.size)
        assertTrue(result.inserts.single().isEnabled)
    }

    @Test
    fun gatesOnAFastRiseInTheRawLaneWhenAutoIsUnavailable() {
        val rawOnly = risingHistory(2f).map {
            it.copy(autoValue = Float.NaN, rawValue = it.rawValue)
        }
        val result = plan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 150f)),
            history = rawOnly,
        )
        assertEquals(1, result.inserts.size)
        assertFalse(result.inserts.single().isEnabled)
    }

    @Test
    fun anEnabledRowKeepsItsUsersToggleWhenARePairWouldGateIt() {
        val enabled = CalibrationEntity(
            id = 7,
            timestamp = minutesAgo(10),
            sensorId = sensor,
            sensorValue = 100f,
            sensorValueRaw = 96f,
            userValue = 120f,
            isEnabled = true,
            journalEntryId = 1L,
        )
        val result = plan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 150f)),
            existing = listOf(enabled),
            history = risingHistory(2f),
        )
        assertEquals(1, result.updates.size)
        assertTrue(result.updates.single().isEnabled)
    }

    @Test
    fun gatesWhenTheWindowHasReadingsOnlyBeforeTheEntry() {
        val oneSided = (0..5).map { step ->
            val minutes = 10L + step * 5L   // readings at t-35..t-10, nothing after the entry
            JournalCalibrationPolicy.SensorLanes(
                timestamp = minutesAgo(minutes),
                autoValue = 100f + 2f * (35f - minutes),
                rawValue = 96f + 2f * (35f - minutes),
            )
        }
        val result = plan(
            entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 150f)),
            history = oneSided,
        )
        assertEquals(1, result.inserts.size)
        assertFalse(result.inserts.single().isEnabled)
    }

    @Test
    fun pinsTheGateConstants() {
        assertEquals(15L * 60_000L, JournalCalibrationPolicy.ROC_WINDOW_MS)
        assertEquals(1.0f, JournalCalibrationPolicy.ROC_GATE_THRESHOLD_MGDL_PER_MIN)
    }
}
