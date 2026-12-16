package tk.glucodata.data

import kotlinx.coroutines.flow.first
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
        assertEquals(rows, repository.previousNotificationPoints(time, listOf(active)))
        assertTrue(repository.previousNotificationPoints(time, listOf(active, retired)).isEmpty())
        assertTrue(repository.previousChartPoints(time, Long.MAX_VALUE, listOf(active, retired)).first().isEmpty())
        val chart = PreviousChart(previousSeries(rows, listOf(active)))
        val live = MultiSensorDisplayData.EMPTY
        assertTrue(chart.supplement(rows, live).isEmpty)
        assertTrue(chart.excluding(listOf(retired)).supplement(emptyList(), live).isEmpty)
        val overlay = chart.supplement(emptyList(), live)
        assertEquals(rows, overlay.series.single().points)
        assertTrue(overlay.peersAt(time).isEmpty())
        assertNull(overlay.primarySeries)
        assertTrue(chart.copy(hidden = listOf(retired)).visible(rows).isEmpty())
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

    @Test fun csvKeepsOwnershipAndOmitsReleasedValues() = runBlocking {
        val out = StringWriter()
        repository.exportPreviousSensor(previous(), out)
        val csv = out.toString().trim().lines()
        assertEquals(3, csv.size)
        assertFalse(out.toString().contains(active))
        assertTrue(csv[1].contains("110.0,108.0,,,"))
        assertTrue(csv[2].contains("110.0,108.0,90.0,1,"))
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
        assertEquals(active, db.readingDisplayDao().getAllSince(0).single().sensorSerial)
        assertEquals(active, db.readingUncertaintyDao().getBetween(0, Long.MAX_VALUE).single().sensorSerial)
    }

    @Test fun arrivalAfterConfirmationWasOpenedCancelsRemoval() = runBlocking {
        val sensor = previous()
        db.historyDao().insert(row(retired, time + 120_000))
        assertTrue(runCatching { repository.removePreviousSensor(sensor) { emptyList() } }.isFailure)
        assertEquals(3, db.historyDao().getCountForSensor(retired))
    }
}
