package tk.glucodata.data

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.HistoryRepositoryBridge
import tk.glucodata.NotificationChartDrawer
import tk.glucodata.NotificationChartModelSource
import tk.glucodata.chart.MainSensorOwnership
import tk.glucodata.ui.util.toSharedGlucosePoint
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.Applic
import tk.glucodata.GlucoseReadingSource
import tk.glucodata.SensorIdentity
import tk.glucodata.data.calibration.CalibrationArchiveTestApplication
import tk.glucodata.data.calibration.CalibrationManager
import tk.glucodata.data.calibration.MirrorCalibrationTransferNatives
import tk.glucodata.ui.ChartResolutionInputs
import tk.glucodata.ui.resolveDashboardChart
import tk.glucodata.ui.MultiSensorDisplayData
import tk.glucodata.ui.PreviousChart
import tk.glucodata.ui.util.inDisplayUnit
import java.io.StringWriter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = CalibrationArchiveTestApplication::class,
    shadows = [MirrorCalibrationTransferNatives::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class PreviousSensorTests {
    private val retired = "X-222227TEST"
    private val active = "70D07EDCB416"
    private val time = ReadingDisplay.minuteOf(System.currentTimeMillis()) - 86_400_000
    private lateinit var db: HistoryDatabase
    private lateinit var repository: HistoryRepository

    private fun row(id: String, at: Long = time) =
        HistoryReading(timestamp = at, sensorSerial = id, value = 110f, rawValue = 108f, rate = null)

    @Before fun setup() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as Applic
        Applic.app = app
        SensorIdentity.invalidateCaches()
        CalibrationManager.init(app)
        db = HistoryDatabase.getInstance(app)
        repository = HistoryRepository(db)
        db.historyDao().deleteAllReadings()
        db.historyDao().deleteAllDeletedReadings()
        db.readingDisplayDao().deleteAll()
        db.readingUncertaintyDao().deleteAll()
        db.historyDao().insertAll(listOf(
            row(active), row(retired), row(retired, time + 60_000),
            row("unknown"), row("remote").copy(source = GlucoseReadingSource.NIGHTSCOUT),
        ))
        db.readingDisplayDao().sealAll(listOf(
            ReadingDisplay(time, active, 150f, 0, 0, time),
            ReadingDisplay(time + 60_000, retired, 90f, 1, 0, time),
        ))
        db.readingUncertaintyDao().insertAll(listOf(active, retired).map {
            ReadingUncertainty(it, time, 90f, 130f, 0.9f, null, null)
        })
    }

    private suspend fun previous() = PreviousSensors.list(db.historyDao().sensorSummaries().first(), listOf(active)).single()

    @Test fun previousLineKeepsOnlyItsOwnSealedValueAndNeverBecomesACurrentPeer() = runBlocking {
        assertEquals(retired, previous().id)
        val rows = repository.previousChartPoints(time, time + 60_000, listOf(active)).first()
        assertEquals(listOf(retired, retired), rows.map { it.sensorSerial })
        assertNull(rows.first().sealedDisplayValue)
        assertEquals(90f, rows.last().sealedDisplayValue)
        assertEquals(5f, rows.inDisplayUnit(true).last().sealedDisplayValue!!, 0.01f)
        assertNotNull(rows.first().uncertainty)
        assertTrue(repository.previousChartPoints(time, Long.MAX_VALUE, listOf(active, retired)).first().isEmpty())
        val chart = PreviousChart(previousSeries(rows, listOf(active)))
        val live = MultiSensorDisplayData.EMPTY
        assertTrue(chart.supplement(rows, live).isEmpty)
        assertTrue(chart.excluding(listOf(retired)).supplement(emptyList(), live).isEmpty)
        val overlay = chart.supplement(emptyList(), live)
        assertEquals(rows, overlay.series.single().points)
        assertTrue(overlay.peersAt(time).isEmpty())
        assertNull(overlay.primarySeries)
        val hidden = chart.copy(hidden = listOf(retired))
        val unknown = listOf(null, "", "  ").map { rows.first().copy(sensorSerial = it) }
        assertEquals(unknown, hidden.visible(unknown + rows))
        assertTrue(hidden.excluding(listOf(retired)).visible(rows).isNotEmpty())
    }

    @Test fun dashboardUsesArchivedOwnerWithoutBorrowingItsValueForTheLiveLine() = runBlocking {
        val points = repository.previousChartPoints(time, Long.MAX_VALUE, listOf(active)).first()
        val primary = repository.getHistoryForSensor(active, time)
        val ownership = repository.mainSensorOwnership(startTime = time)
        val display = MultiSensorDisplayData.EMPTY.copy(previousSeries = previousSeries(points, listOf(active)))
        val model = resolveDashboardChart(ChartResolutionInputs(
            primary, display, 0, 0, ownership, CalibrationManager.revision.value,
            0, false, false, active, 0, isMmol = false,
        )).chartModel
        assertEquals(150f, model.primary!!.valueAt(time))
        assertEquals(90f, model.peers.single().valueAt(time + 60_000))
        assertTrue(model.presentedMainValues(time, time + 60_000).isEmpty())
    }

    @Test fun mixedSourceSerialOnlySuppliesSensorRowsToSupplementalCharts() = runBlocking {
        db.historyDao().insert(row(retired, time + 120_000).copy(source = GlucoseReadingSource.CLONE))
        val rows = repository.previousChartPoints(time, Long.MAX_VALUE, listOf(active)).first()
        assertEquals(listOf(time, time + 60_000), rows.map { it.timestamp })
        assertEquals(3, repository.getHistoryForSensor(retired, time).size)
    }

    @Test fun notificationDoesNotBlockOrReuseHistoryAfterSelectionChanges() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val changes = Channel<Unit>(Channel.UNLIMITED)
        val cache = PreviousNotificationHistory(this, { start, excluded ->
            flow {
                gate.await()
                repository.previousChartPoints(start, Long.MAX_VALUE, excluded).collect { emit(it) }
            }
        }, { changes.trySend(Unit) })
        try {
            assertTrue(cache.read(time, setOf(active)).isEmpty())
            gate.complete(Unit)
            withTimeout(5000) { changes.receive() }
            assertEquals(2, cache.read(time, setOf(active)).size)
            assertEquals(1, cache.read(time + 2000, setOf(active)).size)
            assertTrue(cache.read(time, setOf(active, retired)).isEmpty())
        } finally {
            cache.invalidate()
        }
    }

    @Test fun emptyLiveWindowStillShowsPreviousNotificationSeries() = runBlocking {
        val rows = repository.previousChartPoints(time, Long.MAX_VALUE, listOf(active)).first()
        val field = HistoryRepositoryAccess::class.java.getDeclaredField("bridge").apply { isAccessible = true }
        val original = field.get(HistoryRepositoryAccess)
        try {
            HistoryRepositoryAccess.register(object : HistoryRepositoryBridge by MobileHistoryRepositoryBridge {
                override fun getMainSensorOwnershipForNotification(startTimeMs: Long) = MainSensorOwnership.NONE
                override fun previousChartSeries(startTimeMs: Long, isMmol: Boolean, excluded: List<String>) =
                    listOf(NotificationChartDrawer.PeerSeries(retired, 0, 0, rows.map { it.toSharedGlucosePoint() }, false))
            })
            fun model(include: Boolean) = NotificationChartModelSource.build(
                Applic.app, emptyList(), active, 0, false, emptyList(), time,
                allowCalibration = false, includePrevious = include,
            )
            assertNull(model(false))
            val chart = checkNotNull(model(true))
            assertTrue(chart.primary!!.isEmpty)
            assertEquals(retired, chart.peers.single().sensorId)
        } finally {
            field.set(HistoryRepositoryAccess, original)
        }
    }

    @Test fun csvKeepsOwnershipAndOmitsReleasedValues() = runBlocking {
        val out = StringWriter()
        repository.exportPreviousSensor(previous(), out)
        val csv = out.toString().trim().lines()
        assertEquals(3, csv.size)
        assertFalse(out.toString().contains(active))
        assertTrue(csv[1].contains("110.0,108.0,,,"))
        assertTrue(csv[2].contains("110.0,108.0,90.0,1,"))
        val offset = StringWriter()
        writeSensorHistory(offset, listOf(row(retired, time + 17_654)),
            listOf(ReadingDisplay(time + 123, retired, 99f, 1, 0, time)))
        assertTrue(offset.toString().contains("99.0,1,"))
        val released = StringWriter()
        writeSensorHistory(released, listOf(row(retired)), listOf(ReadingDisplay(time, retired, -1f, 0, 0, time)))
        assertFalse(released.toString().contains("-1.0"))
    }

    @Test fun removalRechecksActivityAndClearsOnlyConfirmedSensor() = runBlocking {
        val sensor = previous()
        val rejected = runCatching { repository.removePreviousSensor(sensor) { listOf(retired) } }
        assertTrue(rejected.exceptionOrNull() is IllegalStateException)
        assertEquals(2, db.historyDao().getCountForSensor(retired))
        repository.removePreviousSensor(sensor) { listOf(active) }
        assertEquals(0, db.historyDao().getCountForSensor(retired))
        assertEquals(1, db.historyDao().getCountForSensor(active))
        assertEquals(0, db.historyDao().isReadingDeleted(active, time))
        assertEquals(1, db.historyDao().isReadingDeleted(retired, time))
        assertEquals(HistoryRepository.BucketReplaceOutcome.NOTHING_TO_STORE,
            repository.replaceSensorBuckets(retired, listOf(row(retired)), 60_000))
        assertEquals(0, db.historyDao().getCountForSensor(retired))
        assertEquals(active, db.readingDisplayDao().getAllSince(0).single().sensorSerial)
        assertEquals(active, db.readingUncertaintyDao().getBetween(0, Long.MAX_VALUE).single().sensorSerial)
    }

    @Test fun wholeSecondNativeReplayCannotRestoreAMillisecondReading() = runBlocking {
        val nativeTime = time + 123_000
        db.historyDao().insert(row(retired, nativeTime + 456))
        repository.removePreviousSensor(previous()) { listOf(active) }
        assertEquals(HistoryRepository.BucketReplaceOutcome.NOTHING_TO_STORE,
            repository.replaceSensorBuckets(retired, listOf(row(retired, nativeTime)), 60_000))
        assertEquals(1, db.historyDao().isReadingDeleted(retired, nativeTime + 456))
        assertEquals(0, db.historyDao().isReadingDeleted(retired, nativeTime + 1000))
        assertEquals(0, db.historyDao().isReadingDeleted(active, nativeTime))
    }

    @Test fun arrivalAfterConfirmationWasOpenedCancelsRemoval() = runBlocking {
        val sensor = previous()
        db.historyDao().insert(row(retired, time + 120_000))
        assertTrue(runCatching { repository.removePreviousSensor(sensor) { emptyList() } }.isFailure)
        assertEquals(3, db.historyDao().getCountForSensor(retired))
    }
}
