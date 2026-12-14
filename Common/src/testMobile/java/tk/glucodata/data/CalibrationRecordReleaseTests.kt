package tk.glucodata.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.Applic
import tk.glucodata.SensorIdentity
import tk.glucodata.chart.ChartLaneKind
import tk.glucodata.ui.ChartResolutionInputs
import tk.glucodata.ui.MultiSensorDisplayData
import tk.glucodata.ui.PeerSensorSeries
import tk.glucodata.ui.resolveDashboardChart
import tk.glucodata.data.calibration.CalibrationArchiveTestApplication
import tk.glucodata.data.calibration.CalibrationDatabase
import tk.glucodata.data.calibration.CalibrationEntity
import tk.glucodata.data.calibration.CalibrationManager
import tk.glucodata.data.calibration.MirrorCalibrationTransferNatives

/**
 * The 2026-11-06 report, on real Room and the real manager: a calibration added
 * for the past was in force for 19 seconds, the chart presented 691 minutes in
 * that time, and 263 that had no record sealed with its offset. Removing it left
 * them there. The minutes with no AiDex row kept their true value, because a
 * rewrite had released only AiDex's minutes, so the line came out in teeth.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = CalibrationArchiveTestApplication::class,
    shadows = [MirrorCalibrationTransferNatives::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class CalibrationRecordReleaseTests {
    private companion object {
        const val OTTAI = "70D07EDCB416"
        const val AIDEX = "X-222227KUFY"
        const val MINUTE = ReadingDisplay.MINUTE_MS
        const val HOUR = 60L * MINUTE
    }

    private lateinit var database: HistoryDatabase
    private lateinit var repository: HistoryRepository
    private val display get() = database.readingDisplayDao()
    private val now = ReadingDisplay.minuteOf(System.currentTimeMillis())

    /** Written by hand, so [recordedAt] can say when: a real write stamps the clock. */
    private fun record(minute: Long, value: Float, recordedAt: Long, serial: String = OTTAI, viewMode: Int = 0) =
        ReadingDisplay(minute, serial, value, viewMode, 1L, recordedAt)

    private suspend fun recorded(): Map<Long, Float> =
        display.getAllSince(0L).filterNot { it.isOwnershipOnly }.associate { it.timestamp to it.displayMgdl }

    private suspend fun addPastCalibration(atMs: Long = now - 8 * HOUR, serial: String = OTTAI, raw: Boolean = false) {
        CalibrationManager.addCalibration(atMs, 100f, 90f, 138f, sensorId = serial, isRawMode = raw)
    }

    private suspend fun removeCalibration(serial: String = OTTAI) {
        CalibrationManager.deleteCalibration(CalibrationManager.calibrations.value.first { it.sensorId == serial })
    }

    @Before
    fun setUp() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Applic
        Applic.app = context
        Applic.unit = 0
        MirrorCalibrationTransferNatives.savedUnit = 0
        MirrorCalibrationTransferNatives.onStartThreads = null
        SensorIdentity.invalidateCaches()
        CalibrationManager.init(context)
        CalibrationManager.clearAll()
        context.getSharedPreferences("calibration_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        CalibrationManager.init(context)
        CalibrationManager.resetLoadedStateForTests(keepBoundaries = false)
        CalibrationManager.loadCalibrations()
        database = HistoryDatabase.getInstance(context)
        repository = HistoryRepository(context)
        display.deleteAll()
    }

    @Test
    fun removingACalibrationTakesBackWhatItSealedAfterTheFact() = runBlocking {
        val seenBefore = now - 7 * HOUR
        val hole = now - 6 * HOUR
        display.sealAll(listOf(record(seenBefore, 80f, recordedAt = now - HOUR)))

        addPastCalibration()
        repository.recordPresentedMinutes(listOf(
            HistoryRepository.PresentedMinute(seenBefore, 118f, OTTAI, 0),
            HistoryRepository.PresentedMinute(hole, 118f, OTTAI, 0),
        ))
        assertEquals(mapOf(seenBefore to 80f, hole to 118f), recorded())

        removeCalibration()

        assertEquals(mapOf(seenBefore to 80f), recorded())
    }

    @Test
    fun releaseKeepsTheOwnerOffScreenAndOnlyThatSensorCanRefillAfterASwap() = runBlocking {
        val start = now - 6 * HOUR
        val samples = listOf(start, start + 3 * MINUTE)
        val dense = (0..3).map { start + it * MINUTE }
        fun reading(t: Long, serial: String, mgdl: Float) =
            HistoryReading(timestamp = t, sensorSerial = serial, value = mgdl, rawValue = mgdl, rate = null)
        database.historyDao().insertAll(samples.map { reading(it, OTTAI, 100f) } +
            dense.map { reading(it, AIDEX, 140f) })
        addPastCalibration()
        val shown = samples.map { HistoryRepository.PresentedMinute(it, 138f, OTTAI, 0) }
        assertEquals(2, repository.recordPresentedMinutes(shown))
        // The dashboard can still hold this peer snapshot after Room commits.
        val oldPeer = repository.getHistoryForSensor(OTTAI, start)
        assertEquals(listOf(138f, 138f), oldPeer.map { it.sealedDisplayValue })
        removeCalibration()

        val reopened = HistoryRepository(database)
        val ownership = reopened.mainSensorOwnership(startTime = start)
        assertEquals(List(4) { OTTAI }, dense.map { ownership.mainSensorAt(it) })
        val stats = reopened.getDisplayHistoryForStats(AIDEX, start)
        assertEquals(samples, stats.map { it.timestamp })
        assertTrue(stats.all { it.sensorSerial == OTTAI && it.value == 100f && it.sealedDisplayValue == null })
        val primary = reopened.getHistoryForSensor(AIDEX, start)
        fun chart(peer: List<tk.glucodata.ui.GlucosePoint>) = resolveDashboardChart(ChartResolutionInputs(
            primary, MultiSensorDisplayData(listOf(PeerSensorSeries(OTTAI, 0, 0, peer)), emptyMap()),
            0, 0, ownership, CalibrationManager.revision.value, 0, false, false, AIDEX, 0, isMmol = false,
        )).chartModel
        val redrawn = chart(oldPeer)
        val owner = redrawn.series.single { it.sensorId == OTTAI }
        assertTrue(owner.secondaryLanes.none { it.kind == ChartLaneKind.CALIBRATION_PREVIEW })
        assertEquals(listOf(100f, 100f), redrawn.presentedMainValues(start, samples.last()).map { it.value })
        assertEquals(0, reopened.recordPresentedMinutes(dense.map {
            HistoryRepository.PresentedMinute(it, 140f, AIDEX, 0)
        }))
        assertEquals(emptyMap<Long, Float>(), recorded())
        assertEquals(2, reopened.recordPresentedMinutes(shown.map { it.copy(displayMgdl = 100f, viewMode = 1) }))
        assertEquals(0, reopened.recordPresentedMinutes(shown))
        assertEquals(samples.associateWith { 100f }, recorded())
        assertTrue(display.getAllSince(start).all { it.viewMode == 1 && it.sensorSerial == OTTAI })
        val refreshed = chart(reopened.getHistoryForSensor(OTTAI, start))
        assertTrue(refreshed.presentedMainValues(start, samples.last()).isEmpty())
    }

    @Test
    fun newRevisionCannotRecordUntilRemovalHasSettled() = runBlocking {
        val minute = now - 6 * HOUR
        addPastCalibration()
        val shown = HistoryRepository.PresentedMinute(minute, 138f, OTTAI, 0)
        repository.recordPresentedMinutes(listOf(shown))
        val reached = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        CalibrationManager.beforeSettlingForTests = {
            reached.countDown()
            resume.await(10, java.util.concurrent.TimeUnit.SECONDS)
        }
        try {
            val removing = async(Dispatchers.IO) { removeCalibration() }
            assertTrue(reached.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(CalibrationManager.calibrations.value.isEmpty())
            assertNull(CalibrationManager.presentationRevision.value)
            assertEquals(mapOf(minute to 138f), recorded())
            val next = shown.copy(minuteMs = minute + MINUTE, displayMgdl = 100f)
            assertNull(repository.recordPresentedMinutes(listOf(next), CalibrationManager.revision.value))
            resume.countDown()
            removing.await()
            assertEquals(1, repository.recordPresentedMinutes(listOf(next), CalibrationManager.revision.value))
        } finally {
            resume.countDown()
            CalibrationManager.beforeSettlingForTests = null
        }
    }

    @Test
    fun theLimitIsThePointsArrivalNotItsTimestamp() = runBlocking {
        // The report: the point sat in the past and its offset reached the
        // minutes after it, which are the ones that sealed.
        val afterThePoint = now - 6 * HOUR
        val beforeThePoint = now - 10 * HOUR
        addPastCalibration(atMs = now - 8 * HOUR)
        val later = System.currentTimeMillis() + MINUTE
        display.sealAll(listOf(record(afterThePoint, 118f, later), record(beforeThePoint, 118f, later)))

        removeCalibration()

        assertEquals(emptyMap<Long, Float>(), recorded())
    }

    @Test
    fun switchingAPointOffLeavesItsRecordsAndRemovingItLaterTakesThem() = runBlocking {
        val hole = now - 6 * HOUR
        addPastCalibration()
        display.sealAll(listOf(record(hole, 118f, recordedAt = System.currentTimeMillis() + MINUTE)))

        val point = CalibrationManager.calibrations.value.single()
        CalibrationManager.updateCalibration(point.copy(isEnabled = false))
        assertEquals(mapOf(hole to 118f), recorded())
        CalibrationManager.updateCalibration(point.copy(isEnabled = true))
        assertEquals(mapOf(hole to 118f), recorded())

        CalibrationManager.deleteCalibration(CalibrationManager.calibrations.value.single())
        assertEquals(emptyMap<Long, Float>(), recorded())
    }

    @Test
    fun removingAPointLeavesWhatWasRecordedWhileItWasOff() = runBlocking {
        val underThePoint = now - 6 * HOUR
        val whileOff = now - 5 * HOUR
        addPastCalibration()
        Thread.sleep(5)
        display.sealAll(listOf(record(underThePoint, 118f, recordedAt = System.currentTimeMillis())))
        Thread.sleep(5)

        val point = CalibrationManager.calibrations.value.single()
        CalibrationManager.updateCalibration(point.copy(isEnabled = false))
        Thread.sleep(5)
        display.sealAll(listOf(record(whileOff, 80f, recordedAt = System.currentTimeMillis())))
        Thread.sleep(5)

        CalibrationManager.deleteCalibration(CalibrationManager.calibrations.value.single())

        assertEquals(mapOf(whileOff to 80f), recorded())
    }

    @Test
    fun onlyThePartOfAPointsLifeItWasOnCounts() = runBlocking {
        val whileOff = now - 6 * HOUR
        val backOn = now - 5 * HOUR
        addPastCalibration()
        Thread.sleep(5)

        val point = CalibrationManager.calibrations.value.single()
        CalibrationManager.updateCalibration(point.copy(isEnabled = false))
        Thread.sleep(5)
        display.sealAll(listOf(record(whileOff, 80f, recordedAt = System.currentTimeMillis())))
        Thread.sleep(5)
        CalibrationManager.updateCalibration(point.copy(isEnabled = true))
        Thread.sleep(5)
        display.sealAll(listOf(record(backOn, 118f, recordedAt = System.currentTimeMillis())))
        Thread.sleep(5)

        CalibrationManager.deleteCalibration(CalibrationManager.calibrations.value.single())

        assertEquals(mapOf(whileOff to 80f), recorded())
    }

    @Test
    fun aPointThatArrivesSwitchedOffReleasesNothingWhenRemoved() = runBlocking {
        val whileOff = now - 6 * HOUR
        CalibrationManager.restoreAll(listOf(CalibrationEntity(
            timestamp = now - 8 * HOUR, sensorId = OTTAI, sensorValue = 100f,
            sensorValueRaw = 90f, userValue = 138f, isEnabled = false,
        )))
        Thread.sleep(5)
        display.sealAll(listOf(record(whileOff, 80f, recordedAt = System.currentTimeMillis())))
        Thread.sleep(5)

        CalibrationManager.deleteCalibration(CalibrationManager.calibrations.value.single())

        assertEquals(mapOf(whileOff to 80f), recorded())
    }

    @Test
    fun editingAPointThatIsOffLeavesWhatWasRecordedWhileItWasOff() = runBlocking {
        val whileOff = now - 6 * HOUR
        addPastCalibration()
        Thread.sleep(5)
        val point = CalibrationManager.calibrations.value.single()
        CalibrationManager.updateCalibration(point.copy(isEnabled = false))
        Thread.sleep(5)
        display.sealAll(listOf(record(whileOff, 80f, recordedAt = System.currentTimeMillis())))
        Thread.sleep(5)

        CalibrationManager.updateCalibration(point.copy(isEnabled = false, userValue = 150f))
        assertEquals(mapOf(whileOff to 80f), recorded())

        // The edited point arrived off, so it is off until someone turns it on.
        val later = now - 5 * HOUR
        Thread.sleep(5)
        display.sealAll(listOf(record(later, 80f, recordedAt = System.currentTimeMillis())))
        Thread.sleep(5)
        CalibrationManager.deleteCalibration(CalibrationManager.calibrations.value.single())
        assertEquals(mapOf(whileOff to 80f, later to 80f), recorded())
    }

    @Test
    fun twoFingersticksOnTheSameReadingEachKeepTheirOwnArrival() = runBlocking {
        // A calibration takes the timestamp of the reading it was made against,
        // so a second finger stick on the same reading shares sensor, moment and
        // lane with the first and differs only in its value.
        val underTheFirst = now - 6 * HOUR
        addPastCalibration()
        Thread.sleep(5)
        display.sealAll(listOf(record(underTheFirst, 118f, recordedAt = System.currentTimeMillis())))
        Thread.sleep(5)
        val first = CalibrationManager.calibrations.value.single()
        CalibrationManager.addCalibration(first.timestamp, 100f, 90f, 150f, sensorId = OTTAI)
        assertEquals(2, CalibrationManager.calibrations.value.size)

        CalibrationManager.deleteCalibration(CalibrationManager.calibrations.value.single { it.userValue == 138f })

        assertEquals(emptyMap<Long, Float>(), recorded())
    }

    @Test
    fun switchingTheDisplayUnitThereAndBackChangesNoPoint() = runBlocking {
        val hole = now - 6 * HOUR
        Applic.unit = 1
        CalibrationManager.loadCalibrations()
        // 5.5 and 7.0 mmol/L do not come back from mg/dL as the same floats.
        CalibrationManager.addCalibration(now - 8 * HOUR, 5.5f, 5.0f, 7.0f, sensorId = OTTAI)
        display.sealAll(listOf(record(hole, 118f, recordedAt = System.currentTimeMillis() + MINUTE)))

        Applic.unit = 0
        CalibrationManager.isCalibrationStateLoaded()
        Applic.unit = 1
        CalibrationManager.isCalibrationStateLoaded()
        CalibrationManager.loadCalibrations()

        assertEquals(mapOf(hole to 118f), recorded())
        // And the point kept its arrival: removing it still takes the record.
        CalibrationManager.deleteCalibration(CalibrationManager.calibrations.value.single())
        assertEquals(emptyMap<Long, Float>(), recorded())
    }

    @Test
    fun aLoadSettledOutOfTurnDoesNotLoseAnArrival() = runBlocking {
        // The add's load publishes and is held before it settles; the delete's
        // load publishes and settles meanwhile. Settled in that order, the
        // removal looked for an arrival not written yet, and the add then wrote
        // one for a point already gone.
        val hole = now - 6 * HOUR
        val held = java.util.concurrent.CountDownLatch(1)
        val reached = java.util.concurrent.CountDownLatch(1)
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        CalibrationManager.beforeSettlingForTests = {
            if (first.getAndSet(false)) {
                reached.countDown()
                held.await(10, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        try {
            val adding = async(Dispatchers.IO) { addPastCalibration() }
            assertTrue(reached.await(10, java.util.concurrent.TimeUnit.SECONDS))
            display.sealAll(listOf(record(hole, 118f, recordedAt = System.currentTimeMillis() + MINUTE)))
            // The delete settles in full while the add is still held, so the order
            // is the one that went wrong, not a sleep that hopes for it.
            kotlinx.coroutines.withTimeout(10_000) {
                CalibrationManager.deleteCalibration(CalibrationManager.calibrations.value.single())
            }
            held.countDown()
            adding.await()
        } finally {
            held.countDown()
            CalibrationManager.beforeSettlingForTests = null
        }

        assertEquals(emptyMap<Long, Float>(), recorded())
    }

    @Test
    fun loadsRunningTogetherLoseNoPoint() = runBlocking {
        val hole = now - 6 * HOUR
        val adds = (1..12).map { i ->
            async(Dispatchers.IO) {
                CalibrationManager.addCalibration(now - 8 * HOUR - i * MINUTE, 100f, 90f, 120f + i, sensorId = OTTAI)
            }
        }
        val loads = (1..12).map { async(Dispatchers.IO) { CalibrationManager.loadCalibrations() } }
        (adds + loads).awaitAll()
        assertEquals(12, CalibrationManager.calibrations.value.size)
        display.sealAll(listOf(record(hole, 118f, recordedAt = System.currentTimeMillis() + MINUTE)))
        assertEquals("nothing removed, nothing released", mapOf(hole to 118f), recorded())

        // Every point's arrival was noted: removing any one of them takes the record.
        CalibrationManager.deleteCalibration(CalibrationManager.calibrations.value.random())
        assertEquals(emptyMap<Long, Float>(), recorded())
    }

    @Test
    fun removingBothOfTwoIdenticalPointsReleasesFromTheFirstArrival() = runBlocking {
        val underTheFirst = now - 6 * HOUR
        val underBoth = now - 5 * HOUR
        addPastCalibration()
        Thread.sleep(5)
        display.sealAll(listOf(record(underTheFirst, 118f, recordedAt = System.currentTimeMillis())))
        Thread.sleep(5)
        addPastCalibration()
        display.sealAll(listOf(record(underBoth, 118f, recordedAt = System.currentTimeMillis() + MINUTE)))

        CalibrationManager.calibrations.value.toList().forEach { CalibrationManager.deleteCalibration(it) }

        assertEquals(emptyMap<Long, Float>(), recorded())
    }

    @Test
    fun removingOneOfTwoIdenticalPointsReleasesWhatTheyMadeTogether() = runBlocking {
        val hole = now - 6 * HOUR
        addPastCalibration()
        addPastCalibration()
        assertEquals(2, CalibrationManager.calibrations.value.size)
        display.sealAll(listOf(record(hole, 118f, recordedAt = System.currentTimeMillis() + MINUTE)))

        CalibrationManager.deleteCalibration(CalibrationManager.calibrations.value.first())

        assertEquals(emptyMap<Long, Float>(), recorded())
    }

    @Test
    fun twoSensorsSharingAPointEachKeepTheirOwnRecord() = runBlocking {
        val ottaiHole = now - 6 * HOUR
        val aidexHole = now - 5 * HOUR
        val at = now - 8 * HOUR
        addPastCalibration(atMs = at, serial = OTTAI)
        // Recorded before the second sensor got the point: each keeps its own arrival.
        val betweenTheArrivals = System.currentTimeMillis()
        Thread.sleep(5)
        addPastCalibration(atMs = at, serial = AIDEX)
        val later = System.currentTimeMillis() + MINUTE
        display.sealAll(listOf(
            record(ottaiHole, 118f, betweenTheArrivals, serial = OTTAI),
            record(aidexHole, 118f, later, serial = AIDEX),
        ))

        removeCalibration(OTTAI)
        assertEquals(mapOf(aidexHole to 118f), recorded())

        removeCalibration(AIDEX)
        assertEquals(emptyMap<Long, Float>(), recorded())
    }

    @Test
    fun twoPointsAtTheSameMomentDoNotLoseEachOthersArrival() = runBlocking {
        val hole = now - 6 * HOUR
        val at = now - 8 * HOUR
        CalibrationManager.addCalibration(at, 100f, 90f, 138f, sensorId = OTTAI)
        CalibrationManager.addCalibration(at, 100f, 90f, 150f, sensorId = OTTAI)
        val later = System.currentTimeMillis() + MINUTE

        CalibrationManager.deleteCalibration(CalibrationManager.calibrations.value.first { it.userValue == 138f })
        display.sealAll(listOf(record(hole, 118f, later)))

        CalibrationManager.deleteCalibration(CalibrationManager.calibrations.value.single())
        assertEquals(emptyMap<Long, Float>(), recorded())
    }

    @Test
    fun aMinuteLivedThroughUnderTheCalibrationStaysLocked() = runBlocking {
        addPastCalibration()
        val lived = now + 2 * MINUTE
        display.sealAll(listOf(record(lived, 118f, recordedAt = now + 3 * MINUTE)))

        removeCalibration()

        assertEquals(mapOf(lived to 118f), recorded())
    }

    @Test
    fun theOtherSensorsMinutesAreNotTheCalibrationsToTakeBack() = runBlocking {
        val hole = now - 6 * HOUR
        addPastCalibration()
        display.sealAll(listOf(record(hole, 90f, recordedAt = System.currentTimeMillis() + MINUTE, serial = AIDEX)))

        removeCalibration()

        assertEquals(mapOf(hole to 90f), recorded())
    }

    @Test
    fun aCalibrationOfOneLaneLeavesTheOtherLanesRecords() = runBlocking {
        val autoMinute = now - 6 * HOUR
        val rawMinute = now - 5 * HOUR
        addPastCalibration(raw = true)
        val later = System.currentTimeMillis() + MINUTE
        display.sealAll(listOf(
            record(autoMinute, 90f, recordedAt = later, viewMode = 0),
            record(rawMinute, 91f, recordedAt = later, viewMode = 1),
        ))

        removeCalibration()

        assertEquals(mapOf(autoMinute to 90f), recorded())
    }

    @Test
    fun editingACalibrationReleasesWhatItsOldValueWrote() = runBlocking {
        val hole = now - 6 * HOUR
        addPastCalibration()
        display.sealAll(listOf(record(hole, 118f, recordedAt = System.currentTimeMillis() + MINUTE)))

        val point = CalibrationManager.calibrations.value.single()
        CalibrationManager.updateCalibration(point.copy(userValue = 150f))

        assertEquals(emptyMap<Long, Float>(), recorded())
    }

    @Test
    fun aMirrorSyncRewritingThePointsReleasesNothingAndKeepsTheirAge() = runBlocking {
        val hole = now - 6 * HOUR
        addPastCalibration()
        display.sealAll(listOf(record(hole, 118f, recordedAt = System.currentTimeMillis() + MINUTE)))

        val dao = CalibrationDatabase.getInstance(Applic.app).calibrationDao()
        val point = dao.getAllSync().single()
        dao.deleteAll()
        dao.insert(point.copy(id = point.id + 100))
        CalibrationManager.loadCalibrations()
        assertEquals(mapOf(hole to 118f), recorded())

        removeCalibration()
        assertEquals(emptyMap<Long, Float>(), recorded())
    }

    @Test
    fun aPointFromBeforeThisWasTrackedReleasesNothing() = runBlocking {
        val hole = now - 6 * HOUR
        val dao = CalibrationDatabase.getInstance(Applic.app).calibrationDao()
        dao.insert(tk.glucodata.data.calibration.CalibrationEntity(timestamp = now - 8 * HOUR, sensorId = OTTAI,
            sensorValue = 100f, sensorValueRaw = 90f, userValue = 138f, valueUnit = 0))
        CalibrationManager.resetLoadedStateForTests(keepBoundaries = false)
        CalibrationManager.loadCalibrations()
        display.sealAll(listOf(record(hole, 118f, recordedAt = now)))

        removeCalibration()

        assertEquals(mapOf(hole to 118f), recorded())
    }

    @Test
    fun theAgeOfAPointSurvivesAProcessRestart() = runBlocking {
        val hole = now - 6 * HOUR
        addPastCalibration()
        display.sealAll(listOf(record(hole, 118f, recordedAt = System.currentTimeMillis() + MINUTE)))

        CalibrationManager.resetLoadedStateForTests(keepBoundaries = false)
        CalibrationManager.loadCalibrations()
        removeCalibration()

        assertEquals(emptyMap<Long, Float>(), recorded())
    }

    @Test
    fun aChartStillDrawingARemovedCalibrationCannotPutItBack() = runBlocking {
        val hole = now - 6 * HOUR
        addPastCalibration()
        val minute = HistoryRepository.PresentedMinute(hole, 118f, OTTAI, 0)
        val drawnUnder = CalibrationManager.revision.value
        assertEquals(1, repository.recordPresentedMinutes(listOf(minute), drawnUnder))

        removeCalibration()

        assertNull(repository.recordPresentedMinutes(listOf(minute), drawnUnder))
        assertEquals(emptyMap<Long, Float>(), recorded())

        val redrawn = minute.copy(displayMgdl = 80f)
        assertEquals(1, repository.recordPresentedMinutes(listOf(redrawn), CalibrationManager.revision.value))
        assertEquals(mapOf(hole to 80f), recorded())
    }
}
