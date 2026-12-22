package tk.glucodata.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import tk.glucodata.DataSmoothing
import tk.glucodata.MultiSensorSelection
import tk.glucodata.drivers.ManagedSensorViewModeStore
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
import tk.glucodata.ui.PresentedMinuteRecorder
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
        database.historyDao().deleteAllReadings()
        display.deleteAll()
    }

    @Test
    fun aLateIdenticalCopyDoesNotChangeTheWeightOfAnOldCalibration() = runBlocking {
        CalibrationManager.setDisplaySealGraceHours(3)
        CalibrationManager.setApplyToPast(true)
        CalibrationManager.setLockPastHistory(false)
        val oldMinute = now - 7 * HOUR
        val dao = CalibrationDatabase.getInstance(Applic.app).calibrationDao()
        val original = CalibrationEntity(
            timestamp = now - 12 * HOUR, sensorId = OTTAI,
            sensorValue = 100f, sensorValueRaw = 90f, userValue = 138f,
        )
        dao.insert(original)
        dao.insert(original.copy(timestamp = now - 10 * HOUR, userValue = 106f))
        // These are legacy points that already existed when the app started.
        CalibrationManager.resetLoadedStateForTests()
        CalibrationManager.loadCalibrations()
        fun calibrator() = checkNotNull(CalibrationManager.seriesCalibrator(false, OTTAI, 3 * HOUR))
        val before = calibrator().calibrateHistorical(100f, oldMinute)
        val liveBefore = calibrator().calibrate(100f, oldMinute)
        dao.insert(original)
        CalibrationManager.loadCalibrations()
        CalibrationManager.resetLoadedStateForTests()
        CalibrationManager.loadCalibrations()
        assertEquals(before, calibrator().calibrateHistorical(100f, oldMinute), 0f)
        assertTrue(calibrator().calibrate(100f, oldMinute) != liveBefore)
    }

    @Test
    fun aLateEnabledCopyDoesNotInheritAnOlderDisabledCopysArrival() = runBlocking {
        CalibrationManager.setDisplaySealGraceHours(3)
        CalibrationManager.setApplyToPast(true)
        CalibrationManager.setLockPastHistory(false)
        val oldMinute = now - 7 * HOUR
        val dao = CalibrationDatabase.getInstance(Applic.app).calibrationDao()
        val twin = CalibrationEntity(
            timestamp = now - 12 * HOUR, sensorId = OTTAI,
            sensorValue = 100f, sensorValueRaw = 90f, userValue = 138f,
        )
        dao.insert(twin.copy(isEnabled = false))
        dao.insert(twin.copy(timestamp = now - 10 * HOUR, userValue = 106f))
        CalibrationManager.resetLoadedStateForTests()
        CalibrationManager.loadCalibrations()
        fun calibrator() = checkNotNull(CalibrationManager.seriesCalibrator(false, OTTAI, 3 * HOUR))
        val historicalBefore = calibrator().calibrateHistorical(100f, oldMinute)
        val liveBefore = calibrator().calibrate(100f, oldMinute)

        dao.insert(twin)
        CalibrationManager.loadCalibrations()
        assertTrue(calibrator().calibrate(100f, oldMinute) != liveBefore)
        assertEquals(historicalBefore, calibrator().calibrateHistorical(100f, oldMinute), 0f)
        repeat(2) {
            CalibrationManager.resetLoadedStateForTests()
            CalibrationManager.loadCalibrations()
            assertEquals(historicalBefore, calibrator().calibrateHistorical(100f, oldMinute), 0f)
            assertTrue(calibrator().calibrate(100f, oldMinute) != liveBefore)
        }
    }

    /** A later calibration must not add steps at the edges of a previously viewed range. */
    @Test
    fun newCalibrationKeepsSeenAndUnseenOldHistoryConsistent() = runBlocking {
        CalibrationManager.setDisplaySealGraceHours(3)
        CalibrationManager.setApplyToPast(true)
        CalibrationManager.setLockPastHistory(false)
        val start = now - 12 * HOUR
        val samples = (0 until 30).map { start + it * 3 * MINUTE }
        val middle = samples.subList(10, 20)
        val recent = now - MINUTE
        database.historyDao().insertAll((samples + recent).map {
            HistoryReading(timestamp = it, sensorSerial = OTTAI, value = 100f, rawValue = 90f, rate = null)
        })
        PresentedMinuteRecorder.reset()
        suspend fun chart() = resolveDashboardChart(ChartResolutionInputs(
            repository.getHistoryForSensor(OTTAI, start), MultiSensorDisplayData.EMPTY,
            0, 0, repository.mainSensorOwnership(startTime = start), CalibrationManager.revision.value,
            0, CalibrationManager.hasActiveCalibration(false, OTTAI), false, OTTAI, 0, isMmol = false,
            selectionRevision = MultiSensorSelection.revision.value,
            historyCalibrationGraceMs = CalibrationManager.displaySealGraceMs(),
        ))
        suspend fun present(from: Long, to: Long): Int {
            val drawn = chart()
            val visible = drawn.chartModel.presentedMainValues(from, to).map {
                HistoryRepository.PresentedMinute(it.minuteMs, it.value, it.sensorId, it.viewMode)
            }
            return PresentedMinuteRecorder.recordVisible(repository, visible, checkNotNull(drawn.inputs))
        }
        assertEquals(10, present(middle.first(), middle.last()))
        assertEquals(middle.associateWith { 100f }, recorded())
        addPastCalibration(now)
        // The cutoff must survive a process reload, not merely a chart's in-memory cache.
        CalibrationManager.resetLoadedStateForTests()
        CalibrationManager.loadCalibrations()
        val series = chart().chartModel.series.single()
        val values = series.runs.flatMap { it.points }.associate { it.timestamp to it.value }
        assertEquals(samples.associateWith { 100f }, values - recent)
        assertTrue(values.getValue(recent) > 125f)
        val preview = series.secondaryLanes.single { it.kind == ChartLaneKind.CALIBRATION_PREVIEW }
        assertTrue(preview.runs.flatMap { it.points }.any {
            it.timestamp == samples[9] && it.value > 125f
        })
        assertEquals(20, present(samples.first(), samples.last()))
        assertEquals(samples.associateWith { 100f }, recorded())
    }

    @Test
    fun browsingSeventyOldSamplesWithCalibrationOffDoesNotLockThePreview() = runBlocking {
        CalibrationManager.setDisplaySealGraceHours(3)
        val start = now - 9 * HOUR
        val samples = (0 until 70).map { start + it * 3 * MINUTE }
        val before = start - 3 * MINUTE
        val after = samples.last() + 3 * MINUTE
        val times = listOf(before) + samples + after
        database.historyDao().insertAll(times.map {
            HistoryReading(timestamp = it, sensorSerial = OTTAI, value = 100f, rawValue = 90f, rate = null)
        })
        // This scenario compares a calibration that already existed when
        // these readings were taken, not one newly applied to past readings.
        CalibrationManager.resetLoadedStateForTests()
        CalibrationDatabase.getInstance(Applic.app).calibrationDao().insert(CalibrationEntity(
            timestamp = now - 12 * HOUR, sensorId = OTTAI,
            sensorValue = 100f, sensorValueRaw = 90f, userValue = 138f,
        ))
        CalibrationManager.loadCalibrations()
        display.sealAll(listOf(record(before, 131f, now - HOUR), record(after, 132f, now - HOUR)))
        PresentedMinuteRecorder.reset()
        suspend fun chart() = resolveDashboardChart(ChartResolutionInputs(
            repository.getHistoryForSensor(OTTAI, before), MultiSensorDisplayData.EMPTY,
            0, 0, repository.mainSensorOwnership(startTime = before), CalibrationManager.revision.value,
            0, CalibrationManager.hasActiveCalibration(false, OTTAI), false, OTTAI, 0, isMmol = false,
            selectionRevision = MultiSensorSelection.revision.value,
            historyCalibrationGraceMs = CalibrationManager.displaySealGraceMs(),
        ))
        CalibrationManager.setEnabledForMode(false, false, OTTAI)
        val preview = chart()
        val visible = preview.chartModel.presentedMainValues(before, after).map {
            HistoryRepository.PresentedMinute(it.minuteMs, it.value, it.sensorId, it.viewMode)
        }
        assertEquals(samples, visible.map { it.minuteMs })
        assertTrue(visible.all { it.displayMgdl == 100f })
        PresentedMinuteRecorder.recordVisible(repository, visible, checkNotNull(preview.inputs))
        CalibrationManager.setEnabledForMode(false, true, OTTAI)
        val restored = chart()
        val redrawn = restored.chartModel.presentedMainValues(before, after).map {
            HistoryRepository.PresentedMinute(it.minuteMs, it.value, it.sensorId, it.viewMode)
        }
        assertEquals(samples, redrawn.map { it.minuteMs })
        val series = checkNotNull(CalibrationManager.seriesCalibrator(false, OTTAI))
        assertEquals(samples.map { series.calibrate(100f, it) }, redrawn.map { it.displayMgdl })
        assertTrue(redrawn.all { it.displayMgdl > 100f })
        assertEquals(70, PresentedMinuteRecorder.recordVisible(repository, redrawn, checkNotNull(restored.inputs)))
        val locked = recorded()
        assertEquals(131f, locked[before])
        assertEquals(132f, locked[after])
        assertEquals(redrawn.map { it.displayMgdl }, samples.map { locked[it] })
        assertTrue(chart().chartModel.presentedMainValues(before, after).isEmpty())
    }

    @Test
    fun comparisonKeepsOwnershipAcrossRestartAndIsScopedToTheDisabledLaneAndOldMinutes() = runBlocking {
        CalibrationManager.setDisplaySealGraceHours(3)
        addPastCalibration(raw = true)
        CalibrationManager.setEnabledForMode(true, false, OTTAI)
        // A disabled sensor without any points still records ordinary history.
        CalibrationManager.setEnabledForMode(true, false, AIDEX)
        CalibrationManager.init(Applic.app)
        val old = now - 5 * HOUR
        val recent = now - 2 * HOUR
        val preview = HistoryRepository.PresentedMinute(old, 90f, OTTAI, 3)
        val auto = preview.copy(minuteMs = old + MINUTE, viewMode = 2, displayMgdl = 100f)
        val peer = preview.copy(minuteMs = old + 2 * MINUTE, sensorSerial = AIDEX)
        val early = preview.copy(minuteMs = now - 10 * HOUR)
        val editable = preview.copy(minuteMs = recent)
        val disabledRevision = CalibrationManager.revision.value
        val regular = listOf(auto, peer, early, editable)
        repository.recordPresentedMinutes(regular + preview, disabledRevision)
        assertEquals(regular.associate { it.minuteMs to it.displayMgdl }, recorded())
        val owner = display.getBetween(old, old).single()
        assertTrue(owner.isOwnershipOnly)
        assertEquals(OTTAI, owner.sensorSerial)
        assertEquals(CalibrationManager.getIntegratedCalibrationFingerprint(OTTAI, false),
            display.getBetween(auto.minuteMs, auto.minuteMs).single().calibrationFingerprint)
        assertEquals(0, repository.recordPresentedMinutes(listOf(preview)))
        assertEquals(0, repository.recordPresentedMinutes(listOf(preview.copy(sensorSerial = AIDEX))))
        assertEquals(owner, display.getBetween(old, old).single())
        CalibrationManager.setEnabledForMode(true, true, OTTAI)
        assertNull(repository.recordPresentedMinutes(listOf(preview), disabledRevision))
        assertEquals(1, repository.recordPresentedMinutes(listOf(preview.copy(displayMgdl = 125f))))
        assertEquals(125f, recorded()[old])
    }

    @Test
    fun calibrationPreviewSurvivesLearningTheManagedSensorIdAndReloading() = runBlocking {
        val short = AIDEX.removePrefix("X-")
        val registry = Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        val previous = registry.getStringSet("aidex_sensors", null)
        try {
            assertEquals(short, SensorIdentity.resolveAppSensorId(short))
            CalibrationManager.setDisplaySealGraceHours(3)
            addPastCalibration(serial = short)
            CalibrationManager.setEnabledForMode(false, false, short)
            val original = CalibrationManager.disabledHistoryPreview(false, short)
            val minute = now - 5 * HOUR
            assertTrue(minute in original)

            registry.edit().putStringSet("aidex_sensors", setOf(AIDEX)).apply()
            SensorIdentity.invalidateCaches()
            assertEquals(AIDEX, SensorIdentity.resolveAppSensorId(short))
            CalibrationManager.init(Applic.app)
            assertTrue(!CalibrationManager.isEnabledForMode(false, AIDEX))
            assertEquals(original, CalibrationManager.disabledHistoryPreview(false, AIDEX))

            // Replaying the same switch through the new name must not move its cutoff.
            CalibrationManager.setDisplaySealGraceHours(1)
            CalibrationManager.setEnabledForMode(false, false, AIDEX)
            assertEquals(original, CalibrationManager.disabledHistoryPreview(false, short))
            val shown = HistoryRepository.PresentedMinute(minute, 100f, AIDEX, 0)
            assertEquals(1, repository.recordPresentedMinutes(listOf(shown)))
            assertTrue(display.getBetween(minute, minute).single().isOwnershipOnly)
            CalibrationManager.setEnabledForMode(false, true, AIDEX)
            CalibrationManager.init(Applic.app)
            assertTrue(CalibrationManager.isEnabledForMode(false, short))
            assertTrue(CalibrationManager.disabledHistoryPreview(false, short).isEmpty())
            assertEquals(1, repository.recordPresentedMinutes(listOf(shown.copy(displayMgdl = 128f))))
            assertEquals(128f, recorded()[minute])
        } finally {
            registry.edit().putStringSet("aidex_sensors", previous).apply()
            SensorIdentity.invalidateCaches()
        }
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
    fun twentyThreeOffscreenMinutesFollowTheNewCalibrationBeforeTheyLock() = runBlocking {
        val start = now - 178 * MINUTE
        val samples = (0..22).map { start + it * MINUTE }
        val locked = now - 3 * HOUR
        val unseen = start + 23 * MINUTE
        val raw = unseen + MINUTE
        val peer = raw + MINUTE
        fun reading(t: Long, serial: String) = HistoryReading(
            timestamp = t + 5_000L, sensorSerial = serial, value = 100f, rawValue = 90f, rate = null,
        )
        database.historyDao().insertAll((samples + listOf(locked, unseen, raw, peer)).flatMap {
            listOf(reading(it, OTTAI), reading(it, AIDEX))
        })
        addPastCalibration()
        val initial = CalibrationManager.seriesCalibrator(false, OTTAI)!!.calibrate(100f, start + 5_000L)
        repository.recordPresentedMinutes((samples + locked).map {
            HistoryRepository.PresentedMinute(it, initial, OTTAI, 0)
        } + listOf(HistoryRepository.PresentedMinute(raw, 91f, OTTAI, 1),
            HistoryRepository.PresentedMinute(peer, 120f, AIDEX, 0)))
        val before = display.getAllSince(0L).associateBy { it.timestamp }
        // No more chart calls. The new point is entered while those minutes
        // are editable, then the app is backgrounded past their lock times.
        CalibrationManager.addCalibration(start - MINUTE, 100f, 90f, 108f, sensorId = OTTAI)
        val current = CalibrationManager.seriesCalibrator(false, OTTAI)!!
        val expected = samples.map { current.calibrate(100f, it + 5_000L) }
        assertTrue(expected.all { it != initial })
        val after = display.getAllSince(0L).associateBy { it.timestamp }
        assertEquals(before.keys, after.keys)
        assertNull(after[unseen])
        for (t in listOf(locked, raw, peer)) assertEquals(before[t], after[t])
        assertEquals(expected, samples.map { after.getValue(it).displayMgdl })
        assertTrue(samples.all { after.getValue(it).sensorSerial == OTTAI })
        assertTrue(samples.all { after.getValue(it).isSealedAt(now + HOUR, 3 * HOUR) })
    }

    @Test
    fun offscreenRawCalibrationAndLaneToggleUseSmoothedSensorValuesInMmol() = runBlocking {
        Applic.unit = 1
        val start = now - HOUR
        val sample = start + MINUTE
        DataSmoothing.setMinutes(Applic.app, 3)
        database.historyDao().insertAll(listOf(90f, 144f, 90f).mapIndexed { i, raw ->
            HistoryReading(timestamp = start + i * MINUTE, sensorSerial = OTTAI, value = 180f, rawValue = raw, rate = null)
        })
        repository.recordPresentedMinutes(listOf(HistoryRepository.PresentedMinute(sample, 108f, OTTAI, 3)))
        CalibrationManager.addCalibration(start, 10f, 6f, 7f, sensorId = OTTAI, isRawMode = true)
        val calibrated = display.getAllSince(start).single()
        assertTrue(calibrated.displayMgdl > 110f)
        assertEquals(3, calibrated.viewMode)
        CalibrationManager.setEnabledForMode(true, false, OTTAI)
        withTimeout(5_000) {
            display.getFlow(start).first { kotlin.math.abs(it.single().displayMgdl - 108f) < 0.01f }
        }
        CalibrationManager.setEnabledForMode(true, true, OTTAI)
        withTimeout(5_000) {
            display.getFlow(start).first { it.single().displayMgdl == calibrated.displayMgdl }
        }
        removeCalibration()
        assertEquals(108f, display.getAllSince(start).single().displayMgdl, 0.01f)
    }

    @Test
    fun backfillDuringRecalculationInvalidatesEvenAnUnrecordedSmoothingNeighbour() = runBlocking {
        val start = now - HOUR
        val sample = start + MINUTE
        DataSmoothing.setMinutes(Applic.app, 3)
        fun reading(offset: Int, value: Float) = HistoryReading(
            timestamp = start + offset * MINUTE, sensorSerial = OTTAI, value = value, rawValue = value, rate = null,
        )
        database.historyDao().insertAll(listOf(reading(0, 100f), reading(1, 100f)))
        display.sealAll(listOf(record(sample, 80f, now)))
        var attempts = 0
        EditableDisplayHistory(database) {
            if (attempts++ == 0) database.historyDao().insertAll(listOf(reading(2, 160f)))
        }.recalibrate { _, _ -> true }
        assertEquals(120f, recorded().getValue(sample), 0.01f)
        assertEquals(setOf(sample), recorded().keys)
        assertEquals(2, attempts)
    }

    @Test fun aSupersededPrimaryProjectionIsRecomputedForTheReturnedSelection() = runBlocking {
        val sample = now - HOUR
        val locked = now - 4 * HOUR
        val old = record(sample, 90f, now, AIDEX)
        val immutable = record(locked, 95f, now, AIDEX)
        display.sealAll(listOf(old, immutable))
        database.historyDao().insertAll(listOf(sample, locked).map {
            HistoryReading(timestamp = it + 5_000L, sensorSerial = OTTAI,
                value = 180f, rawValue = 126f, rate = null)
        })
        ManagedSensorViewModeStore.write(Applic.app, OTTAI, 0)
        MultiSensorSelection.setSelectedOrder(listOf(OTTAI, AIDEX))
        var attempts = 0
        EditableDisplayHistory(database) {
            if (attempts++ == 0) {
                MultiSensorSelection.moveToFront(AIDEX)
                ManagedSensorViewModeStore.write(Applic.app, OTTAI, 1)
                MultiSensorSelection.moveToFront(OTTAI)
            }
        }.changePrimary(OTTAI)
        assertEquals(2, attempts)
        val after = display.getAllSince(0).associateBy { it.timestamp }
        assertEquals(immutable, after[locked])
        val revised = requireNotNull(after[sample])
        assertEquals(OTTAI, revised.sensorSerial)
        assertEquals(1, revised.viewMode)
        assertEquals(126f, revised.displayMgdl, 0.01f)
    }

    @Test fun supersededPrimaryCannotReviseTheCurrentSensorsPresentation() = runBlocking {
        val sample = now - HOUR
        val old = record(sample, 90f, now, AIDEX)
        display.sealAll(listOf(old))
        database.historyDao().insertAll(listOf(HistoryReading(
            timestamp = sample + 5_000L, sensorSerial = OTTAI, value = 180f, rawValue = 126f, rate = null,
        )))
        MultiSensorSelection.setSelectedOrder(listOf(OTTAI, AIDEX))
        var attempts = 0
        EditableDisplayHistory(database) {
            attempts++
            MultiSensorSelection.moveToFront(AIDEX)
        }.changePrimary(OTTAI)
        assertEquals(1, attempts)
        assertEquals(listOf(old), display.getAllSince(0))
    }

    @Test fun stoppedPrimaryRoundTripKeepsThePeerTailAndRestoresDenseCoverage() = runBlocking {
        val start = now - HOUR
        val locked = now - 4 * HOUR
        val dense = (0..6).map { start + it * MINUTE }
        val sparse = (0..12 step 3).map { start + it * MINUTE }
        fun reading(time: Long, sensor: String, value: Float) = HistoryReading(
            timestamp = time + 5_000L, sensorSerial = sensor, value = value, rawValue = value, rate = null,
        )
        DataSmoothing.setMinutes(Applic.app, 0)
        ManagedSensorViewModeStore.write(Applic.app, OTTAI, 0)
        ManagedSensorViewModeStore.write(Applic.app, AIDEX, 0)
        database.historyDao().insertAll(dense.map { reading(it, AIDEX, 100f) } +
            sparse.map { reading(it, OTTAI, 140f) })
        val original = listOf(record(locked, 95f, now, AIDEX)) +
            dense.map { record(it, 100f, now, AIDEX) } +
            sparse.filter { it > dense.last() }.map { record(it, 140f, now, OTTAI) }
        display.sealAll(original)
        MultiSensorSelection.setSelectedOrder(listOf(OTTAI, AIDEX))
        HistoryRepository.primaryChanged(OTTAI)
        assertEquals(listOf(locked) + sparse, display.getAllSince(0).map { it.timestamp })
        MultiSensorSelection.moveToFront(AIDEX)
        HistoryRepository.primaryChanged(AIDEX)
        val restored = display.getAllSince(0)
        // Revisions may change write metadata, but never the sealed sample
        // or the recovered value and provenance of the editable samples.
        assertEquals(original.first(), restored.first())
        assertEquals(original.map { Triple(it.timestamp, it.sensorSerial, it.displayMgdl) },
            restored.map { Triple(it.timestamp, it.sensorSerial, it.displayMgdl) })
    }

    @Test fun explicitSelectionUsesTheLastLockWithoutChangingIt() = runBlocking {
        val left = now - 3 * HOUR
        val locked = record(left, 137f, now)
        display.sealAll(listOf(locked) + (1..5).map { record(left + it * MINUTE, 90f, now, AIDEX) })
        database.historyDao().insertAll(listOf(HistoryReading(
            timestamp = left + 5 * MINUTE, sensorSerial = OTTAI, value = 110f, rawValue = 110f, rate = null,
        )))
        MultiSensorSelection.setSelectedOrder(listOf(OTTAI, AIDEX))
        // Same phone bridge used for an explicit watch selection.
        MobileHistorySyncBridge.primaryChanged(OTTAI)
        val active = withTimeout(5_000) { display.getFlow(left).first { it.size == 2 } }
        assertEquals(0, display.markCovered(listOf(left), left))
        assertEquals(locked, active.first())
        assertEquals(110f, active.last().displayMgdl, 0f)
        assertEquals(active, display.getRecoveryPage(0, 100))
        assertEquals(active, display.getPageAfter(0, 100))
        assertEquals(6, display.presentationSlots(left, now).size)
        val ownership = repository.mainSensorOwnership(left, now + HOUR)
        assertTrue((0..5).all { ownership.mainSensorAt(left + it * MINUTE) == OTTAI })
    }

    @Test fun integratedReplayChangesOnlyAnUnrecordedSmoothingNeighbour() = runBlocking {
        val start = now - HOUR
        DataSmoothing.setMinutes(Applic.app, 3)
        val rows = (0..2).map { HistoryReading(
            timestamp = start + it * MINUTE, sensorSerial = AIDEX, value = 100f, rawValue = 90f, rate = null,
        ) }
        database.historyDao().insertAll(rows)
        display.sealAll(listOf(record(start + MINUTE, 100f, now, AIDEX)))
        assertTrue(repository.storeReadingsReplacingSensorBuckets(
            AIDEX, listOf(rows.last().copy(value = 160f)), MINUTE, invalidateAutoDisplayRecords = true,
        ))
        assertEquals(mapOf(start + MINUTE to 120f), recorded())
    }

    @Test fun threeMinuteRoundTripOffScreen() = roundTrip(3, 0)
    @Test fun fiveMinuteRoundTripOffScreen() = roundTrip(5, 0)
    @Test fun offsetRoundTripOffScreen() = roundTrip(5, 2)
    @Test fun offsetRoundTripWithAnIntermediateChartVisit() = roundTrip(5, 2, revisit = true)

    private fun roundTrip(interval: Int, phase: Int, revisit: Boolean = false) = runBlocking {
        val start = now - 2 * HOUR
        val minutes = (0 until 60).map { start + it * MINUTE }
        val slow = (phase until 60 step interval).map { minutes[it] }
        fun reading(t: Long, sensor: String, value: Float) = HistoryReading(
            timestamp = t, sensorSerial = sensor, value = value, rawValue = value, rate = null,
        )
        // Source data also exists just outside the presentation.
        database.historyDao().insertAll((minutes + (start + HOUR)).map { reading(it + 5_000, OTTAI, 100f) } +
            slow.map { reading(it + 47_000, AIDEX, 150f) })
        MultiSensorSelection.setSelectedOrder(listOf(OTTAI, AIDEX))
        repository.recordPresentedMinutes(minutes.map { HistoryRepository.PresentedMinute(it, 100f, OTTAI, 0) })
        MultiSensorSelection.moveToFront(AIDEX)
        if (revisit) {
            repository.recordPresentedMinutes(slow.map { HistoryRepository.PresentedMinute(it, 150f, AIDEX, 0) })
        } else {
            HistoryRepository.primaryChanged(AIDEX)
        }
        val sparse = display.getAllSince(start)
        assertEquals(slow, sparse.filter { it.sensorSerial == AIDEX }.map { it.timestamp })
        assertEquals(slow, sparse.filter { it.timestamp in slow.first()..slow.last() }.map { it.timestamp })
        if (phase != 0) {
            // Editing the displaced sensor cannot reactivate covered minutes.
            addPastCalibration()
            assertEquals(sparse.map { it.timestamp }, recorded().keys.toList())
            removeCalibration()
            assertEquals(sparse.map { it.timestamp }, recorded().keys.toList())
        }
        MultiSensorSelection.moveToFront(OTTAI)
        HistoryRepository.primaryChanged(OTTAI)
        assertEquals(60, recorded().size)
        assertEquals(minutes, recorded().keys.toList())
        addPastCalibration()
        val corrected = recorded()
        assertTrue(corrected.values.all { it > 100f })
        // No viewport passes. Move all sixty minutes past the lock, reopen
        // and change the calibration again while the other sensor is primary.
        CalibrationManager.setDisplaySealGraceHours(1)
        MultiSensorSelection.moveToFront(AIDEX)
        HistoryRepository.primaryChanged(AIDEX)
        CalibrationManager.addCalibration(start - MINUTE, 100f, 90f, 108f, sensorId = OTTAI)
        val reopened = HistoryRepository(database)
        assertEquals(corrected, recorded())
        val stats = reopened.getDisplayHistoryForStats(AIDEX, start).filter { it.timestamp < start + HOUR }
        assertEquals(minutes.map { it + 5_000 }, stats.map { it.timestamp })
        assertEquals(corrected.values.toList(), stats.map { it.sealedDisplayValue })
        val chart = reopened.getHistoryForSensor(OTTAI, start)
        assertEquals(corrected.values.toList() + listOf(null), chart.map { it.sealedDisplayValue })
    }

    @Test
    fun explicitPriorityChangeRevisesOnlyPresentedCoverageAndSkipsMissingHistory() = runBlocking {
        val start = now - HOUR
        val locked = now - 4 * HOUR
        val slow = listOf(0, 3, 6, 15, 18)
        val samples = slow.map { start + it * MINUTE } + locked
        database.historyDao().insertAll(samples.map {
            HistoryReading(timestamp = it + 20_000, sensorSerial = OTTAI, value = 180f, rawValue = 126f, rate = null)
        })
        val existing = (0..15).map { start + it * MINUTE } + locked
        repository.recordPresentedMinutes(existing.map { HistoryRepository.PresentedMinute(it, 100f, AIDEX, 0) })
        ManagedSensorViewModeStore.write(Applic.app, OTTAI, 1)
        MultiSensorSelection.setSelectedOrder(listOf(AIDEX, OTTAI))
        HistoryRepository.primaryChanged(OTTAI)
        assertTrue(display.getAllSince(0).all { it.sensorSerial == AIDEX })
        val oldChart = resolveDashboardChart(ChartResolutionInputs(
            listOf(tk.glucodata.ui.GlucosePoint(100f, "", start, sensorSerial = AIDEX)),
            MultiSensorDisplayData.EMPTY, 0, 0, repository.mainSensorOwnership(startTime = start),
            CalibrationManager.revision.value, 0, false, false, AIDEX, 0, isMmol = false,
            selectionRevision = MultiSensorSelection.revision.value,
        ))
        MultiSensorSelection.moveToFront(OTTAI)
        HistoryRepository.primaryChanged(OTTAI)
        // Reopening a retained chart starts a fresh recording effect after the
        // change. It must still submit the revision that produced its points.
        PresentedMinuteRecorder.reset()
        val visible = oldChart.chartModel.presentedMainValues(start, start + MINUTE).map {
            HistoryRepository.PresentedMinute(it.minuteMs, it.value, it.sensorId, it.viewMode)
        }
        assertEquals(1, visible.size)
        val inputs = checkNotNull(oldChart.inputs)
        assertEquals(0, PresentedMinuteRecorder.recordVisible(repository, visible, inputs))
        assertNull(repository.recordPresentedMinutes(visible, inputs.calibrationRevision, inputs.selectionRevision))
        val after = display.getAllSince(0).associateBy { it.timestamp }
        assertEquals(AIDEX, after.getValue(locked).sensorSerial)
        assertNull(after[start + 18 * MINUTE])
        for (i in 0..15) {
            val row = after[start + i * MINUTE]
            when {
                i in slow -> {
                    assertEquals(OTTAI, row?.sensorSerial)
                    assertEquals(126f, row!!.displayMgdl, 0f)
                    assertEquals(1, row.viewMode)
                }
                i < 6 -> assertNull(row)
                else -> assertEquals(AIDEX, row?.sensorSerial)
            }
        }
        val ownership = repository.mainSensorOwnership(startTime = start, nowMs = now + 4 * HOUR)
        assertEquals(OTTAI, ownership.mainSensorAt(start + 2 * MINUTE))
        assertEquals(AIDEX, ownership.mainSensorAt(start + 9 * MINUTE))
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
