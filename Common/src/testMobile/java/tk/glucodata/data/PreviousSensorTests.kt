package tk.glucodata.data

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.HistoryRepositoryBridge
import tk.glucodata.NotificationChartDrawer
import tk.glucodata.NotificationChartModelSource
import tk.glucodata.chart.ChartLaneKind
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
import tk.glucodata.ui.coversTooltipValues
import tk.glucodata.ui.getDisplayValues
import tk.glucodata.ui.historySensorIdentity
import tk.glucodata.ui.sensorLabels
import tk.glucodata.ui.visibleMainIndicators
import tk.glucodata.drivers.sibionics.SibionicsRegistry
import tk.glucodata.drivers.sibionics.SibionicsConstants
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

    @Test fun browsingOneSensorKeepsItsOwnRecordsAndNeverFallsBackToOtherSensors() = runBlocking {
        val points = repository.previousSensorHistory(retired).first()
        assertEquals(listOf(retired, retired), points.map { it.sensorSerial })
        assertNull(points.first().sealedDisplayValue)
        assertNotNull(points.first().uncertainty)
        assertEquals(90f, points.last().sealedDisplayValue)
        assertTrue(repository.previousSensorHistory("missing").first().isEmpty())
    }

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
        assertTrue(chart.excluding(listOf(retired)).series.isEmpty())
        val overlay = MultiSensorDisplayData.EMPTY.copy(previousSeries = chart.series)
        assertEquals(rows, overlay.previousSeries.single().points)
        assertTrue(overlay.series.isEmpty())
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
        val indicators = model.visibleMainIndicators(time, time + 60_000)
        assertEquals(listOf(active, retired), indicators.map { it.sensorId })
        assertEquals(listOf(150f, 90f), indicators.map { it.value })
        assertTrue(model.presentedMainValues(time, time + 60_000).isEmpty())
    }

    @Test fun aliasWinnersAreStableAcrossViewportEdgesAndKeepSimultaneousSensors() = runBlocking {
        val full = "8760080A00070000"
        val short = checkNotNull(tk.glucodata.drivers.icanhealth.ICanHealthConstants.nativeShortSensorAlias(full))
        assertTrue(SensorIdentity.matches(short, full))
        db.historyDao().insertAll(listOf(
            row(full), row(short, time + 12_345).copy(rawValue = 0f, value = 195f),
            row(short, time + 60_000).copy(rawValue = 0f), row(full, time + 75_000),
        ))
        val points = repository.previousChartPoints(time, time + 60_000, listOf(active)).first()
        assertEquals(2, points.count { it.timestamp == time })
        assertEquals(listOf(time), points.filter { SensorIdentity.matches(it.sensorSerial, full) }.map { it.timestamp })
        val clipped = repository.previousChartPoints(time + 1, Long.MAX_VALUE, listOf(active, retired)).first()
        assertEquals(listOf(time + 75_000), clipped.map { it.timestamp })
    }

    @Test fun partialOverlapDrawsEachRealEdgeOnceWithoutAShortcut() = runBlocking {
        val seed = repository.previousChartPoints(time, time, listOf(active)).first().single()
        val points = (0..6).map { seed.copy(timestamp = time + it * 60_000L, value = if (it == 3) 190f else 110f) }
        val display = MultiSensorDisplayData.EMPTY.copy(previousSeries = previousSeries(points, listOf(active)))
        val model = resolveDashboardChart(ChartResolutionInputs(
            points.subList(1, 6), display, 0, 0, MainSensorOwnership.NONE, CalibrationManager.revision.value,
            0, false, false, active, 0, isMmol = false,
        )).chartModel
        assertEquals(190f, model.primary!!.valueAt(points[3].timestamp))
        val edges = model.series.flatMap { it.runs }.flatMap { run -> run.points.map { it.timestamp }.zipWithNext() }
        assertEquals(points.map { it.timestamp }.zipWithNext(), edges.sortedBy { it.first })
        assertEquals(listOf(2, 2), model.peers.single().runs.map { it.points.size })
        assertEquals(listOf(points.first().timestamp, points.last().timestamp),
            sensorLabels(model).map { it.point.timestamp })
    }

    @Test fun overlapOnlyRemovesPreviewsWithTheSameSignalAndValues() = runBlocking {
        val seed = repository.previousChartPoints(time, time, listOf(active)).first().single()
        val points = (0..3).map {
            seed.copy(timestamp = time + it * 60_000L, value = 110f, rawValue = 120f, sealedDisplayValue = 90f)
        }

        fun previews(mode: Int, count: Int, changeAuto: Boolean = false): List<Float> {
            val archive = previousSeries(points, listOf(active)).single().copy(viewMode = mode)
            val display = MultiSensorDisplayData.EMPTY.copy(previousSeries = listOf(archive))
            val primary = points.take(count).mapIndexed { i, point ->
                if (changeAuto && i == 1) point.copy(value = 130f) else point
            }
            val model = resolveDashboardChart(ChartResolutionInputs(
                primary, display, 0, 0, MainSensorOwnership.NONE, CalibrationManager.revision.value,
                0, false, false, active, 0, isMmol = false,
            )).chartModel
            if (mode == 0 && count == points.size && !changeAuto) assertTrue(model.peers.isEmpty())
            return model.peers.flatMap { it.secondaryLanes }.filter { it.kind == ChartLaneKind.CALIBRATION_PREVIEW }
                .flatMap { it.runs }.flatMap { it.points }.map { it.value }
        }

        assertEquals(List(4) { 120f }, previews(mode = 1, count = 3))
        assertEquals(List(4) { 120f }, previews(mode = 1, count = 4))
        assertEquals(List(4) { 110f }, previews(mode = 0, count = 3, changeAuto = true))
        assertEquals(listOf(110f, 110f), previews(mode = 0, count = 3))
        assertTrue(previews(mode = 0, count = 4).isEmpty())
    }

    @Test fun mixedSourceSerialOnlySuppliesSensorRowsToSupplementalCharts() = runBlocking {
        db.historyDao().insert(row(retired, time + 120_000).copy(source = GlucoseReadingSource.CLONE))
        val rows = repository.previousChartPoints(time, Long.MAX_VALUE, listOf(active)).first()
        assertEquals(listOf(time, time + 60_000), rows.map { it.timestamp })
        assertEquals(3, repository.getHistoryForSensor(retired, time).size)
    }

    @Test fun previousBadgesOnlyUseRetainedIdentityMetadata() {
        val id = "SIBI:P223456TEST"
        val app = Applic.app
        assertEquals("", historySensorIdentity(id).badge.model)
        SibionicsRegistry.saveVariant(app, id, SibionicsConstants.Variant.CHINESE)
        assertEquals("SIBI CN", historySensorIdentity(id).badge.inlineText)
        assertEquals("AIDEX", historySensorIdentity(retired).badge.inlineText)
        app.getSharedPreferences("AiDexNativePrefs", 0).edit().putString("advertisedBrand_$retired", "LUMI").apply()
        assertEquals("LUMI", historySensorIdentity(retired).badge.inlineText)
    }

    @Test fun headerAvailabilityTracksStoredLocalSensors() = runBlocking {
        assertTrue(repository.hasPreviousSensors().first())
        db.historyDao().deleteForSensor(active)
        db.historyDao().deleteForSensor(retired)
        // The unknown and imported rows left behind have no Previous sensors card.
        assertFalse(repository.hasPreviousSensors().first())
    }

    @Test fun previousOverlayDoesNotTriggerLiveTintOrHideDistinctTooltipValues() = runBlocking {
        val points = repository.previousChartPoints(time, time, listOf(active)).first()
        val previous = previousSeries(points, listOf(active))
        val display = MultiSensorDisplayData.EMPTY.copy(previousSeries = previous)
        assertFalse(display.hasLivePeers)
        assertTrue(display.copy(series = previous).hasLivePeers)
        for (mmol in listOf(false, true)) {
            val point = points.inDisplayUnit(mmol).single()
            val unit = if (mmol) "mmol/L" else "mg/dL"
            val auto = getDisplayValues(point, 0, unit)
            val raw = getDisplayValues(point, 1, unit)
            val both = getDisplayValues(point, 2, unit)
            assertFalse(auto.coversTooltipValues(raw))
            assertFalse(auto.coversTooltipValues(both))
            assertTrue(both.coversTooltipValues(raw))
            assertTrue(auto.coversTooltipValues(auto))
        }
    }

    @Test fun notificationRestartsCompletedCollectorWithoutBlankingOverlappingMinutes() = runBlocking {
        val fiveMinutes = 5 * ReadingDisplay.MINUTE_MS
        db.historyDao().insert(row(retired, time + fiveMinutes))
        val points = repository.previousChartPoints(time, Long.MAX_VALUE, listOf(active)).first()
        val starts = mutableListOf<Long>()
        val cache = PreviousNotificationHistory(this, { start, _ ->
            starts.add(start)
            kotlinx.coroutines.flow.flowOf(points.filter { it.timestamp >= start })
        }, {})
        try {
            assertTrue(cache.read(time, setOf(active)).isEmpty())
            kotlinx.coroutines.yield()
            assertEquals(points, cache.read(time, setOf(active)))
            kotlinx.coroutines.yield()
            assertEquals(listOf(points.last()), cache.read(time + fiveMinutes, setOf(active)))
            kotlinx.coroutines.yield()
            assertEquals(listOf(time, time, time + fiveMinutes), starts)
            assertTrue(cache.read(time + fiveMinutes, setOf(active, retired)).isEmpty())
        } finally {
            cache.invalidate()
        }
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

    @Test fun openDashboardReevaluatesRecordedValuesWithoutAnotherReading() = runBlocking {
        val originalFreeze = CalibrationManager.shouldFreezeDisplayedValues()
        val updates = repository.previousChartPoints(time, time + 60_000, listOf(active)).produceIn(this)
        try {
            withTimeout(5000) {
                assertEquals(90f, updates.receive().last().sealedDisplayValue)
                CalibrationManager.setFreezeDisplayedValues(false)
                assertNull(updates.receive().last().sealedDisplayValue)
                CalibrationManager.setFreezeDisplayedValues(true)
                assertEquals(90f, updates.receive().last().sealedDisplayValue)
            }
        } finally {
            updates.cancel()
            CalibrationManager.setFreezeDisplayedValues(originalFreeze)
        }
    }

    @Test fun notificationRechecksDisplayPolicyWithoutARoomWrite() = runBlocking {
        val start = ReadingDisplay.minuteOf(System.currentTimeMillis()) - 2 * 3_600_000L
        db.historyDao().insert(row(retired, start))
        db.readingDisplayDao().sealAll(listOf(ReadingDisplay(start, retired, 90f, 0, 0, start)))
        val changes = Channel<Unit>(Channel.CONFLATED)
        val cache = PreviousNotificationHistory(this, { from, excluded ->
            repository.previousChartPoints(from, Long.MAX_VALUE, excluded)
        }, { changes.trySend(Unit) })
        val originalHours = CalibrationManager.displaySealGraceHours.value
        val originalFreeze = CalibrationManager.shouldFreezeDisplayedValues()
        suspend fun checkDisplay(expected: Float?) {
            // Even the first synchronous redraw must not reuse rows under the old policy.
            var rows = cache.read(start, setOf(active))
            withTimeout(5000) {
                while (rows.isEmpty()) {
                    changes.receive()
                    rows = cache.read(start, setOf(active))
                }
            }
            assertEquals(expected, rows.single().sealedDisplayValue)
        }
        try {
            CalibrationManager.setDisplaySealGraceHours(1)
            CalibrationManager.setFreezeDisplayedValues(true)
            checkDisplay(90f)
            CalibrationManager.setFreezeDisplayedValues(false)
            checkDisplay(null)
            CalibrationManager.setFreezeDisplayedValues(true)
            checkDisplay(90f)
            CalibrationManager.setDisplaySealGraceHours(3)
            checkDisplay(null)
            CalibrationManager.setDisplaySealGraceHours(1)
            checkDisplay(90f)
        } finally {
            cache.invalidate()
            CalibrationManager.setDisplaySealGraceHours(originalHours)
            CalibrationManager.setFreezeDisplayedValues(originalFreeze)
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
