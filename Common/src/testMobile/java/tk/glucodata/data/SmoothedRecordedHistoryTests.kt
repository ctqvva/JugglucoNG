package tk.glucodata.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.Applic
import tk.glucodata.DataSmoothing
import tk.glucodata.SensorIdentity
import tk.glucodata.chart.HistoryChartModelBuilder
import tk.glucodata.chart.MainSensorOwnership
import tk.glucodata.chart.ChartLaneKind
import tk.glucodata.data.calibration.CalibrationManager
import tk.glucodata.drivers.ManagedSensorRuntime

/** Synthetic smoothed records: only the middle value equals its sensor source. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = SmoothedRecordedHistoryTests.TestApplication::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class SmoothedRecordedHistoryTests {
    class TestApplication : Applic() {
        override fun onCreate() = Unit
    }

    private lateinit var database: HistoryDatabase
    private lateinit var repository: HistoryRepository
    private var previousApp: Applic? = null
    private val serial = "X-000000TEST"
    private val base = 1_700_000_040_000L
    private lateinit var readings: List<HistoryReading>
    private lateinit var records: List<ReadingDisplay>

    @Before fun setUp() = runBlocking {
        previousApp = Applic.app
        Applic.app = ApplicationProvider.getApplicationContext<TestApplication>()
        keepDisplayedValues(true)
        Applic.app.getSharedPreferences("AiDexNativePrefs", Context.MODE_PRIVATE).edit()
            .putInt("algorithmAppliedMode_$serial", 9).commit()
        SensorIdentity.invalidateCaches()
        assertTrue(ManagedSensorRuntime.integratesUserCalibration(serial, false))
        database = Room.inMemoryDatabaseBuilder(Applic.app, HistoryDatabase::class.java)
            .allowMainThreadQueries().build()
        repository = HistoryRepository(database)
        val rows = javaClass.getResourceAsStream("/smoothed-recorded-history.tsv")!!.bufferedReader().useLines { lines ->
            lines.drop(1).map { it.split('\t').map(String::toFloat) }.toList()
        }
        readings = rows.mapIndexed { index, row ->
            HistoryReading(timestamp = base + index * 60_000L, sensorSerial = serial,
                value = row[0], rawValue = row[1], rate = null)
        }
        records = rows.mapIndexed { index, row ->
            ReadingDisplay(base + index * 60_000L, serial, row[2], 2, 1L, base)
        }
        database.historyDao().insertAll(readings)
        database.readingDisplayDao().sealAll(records)
        Unit
    }

    @After fun tearDown() {
        if (::database.isInitialized) database.close()
        Applic.app = previousApp
        SensorIdentity.invalidateCaches()
    }

    private fun keepDisplayedValues(enabled: Boolean) {
        Applic.app.getSharedPreferences("calibration_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("calibration_freeze_displayed_values", enabled).commit()
        // Bind the actual policy without invoking notification/native side
        // effects of the UI setter in this Room integration test.
        CalibrationManager.init(Applic.app)
    }

    @Test fun longMultiSensorStatisticsFlowPreservesPreferredValuesAndRecordedHistory() = runBlocking {
        val minute = 60_000L
        val count = 10_000
        // The long synthetic history finishes before the fixture's sealed rows.
        val start = base - (count + 60L) * minute
        val history = (0 until count).flatMap { index ->
            val timestamp = start + index * minute
            listOf(
                HistoryReading(timestamp = timestamp, sensorSerial = "older-sensor",
                    value = 170f, rawValue = 165f, rate = null),
                HistoryReading(timestamp = timestamp + 20_000L, sensorSerial = serial,
                    value = 110f, rawValue = 105f, rate = null),
            )
        }
        database.historyDao().insertAll(history)
        val stats = repository.getDisplayHistoryFlowForStats(serial, start).first()
        val historical = stats.filter { it.timestamp < base }
        assertEquals(count, historical.size)
        assertTrue(historical.all { it.sensorSerial == serial && it.value == 110f })
        assertEquals(start + 20_000L, historical.first().timestamp)
        assertEquals(start + (count - 1L) * minute + 20_000L, historical.last().timestamp)
        assertEquals(records.map { it.displayMgdl }, stats.filter { it.timestamp >= base }.map { it.sealedDisplayValue })
        assertEquals(repository.getDisplayHistoryForStats(serial, start), stats)
    }

    @Test fun boundedSensorHistoryKeepsRecordedValuesAndExcludesRowsOutsideWindow() = runBlocking {
        val start = base + 2 * 60_000L
        val end = base + 4 * 60_000L
        val actual = repository.getHistoryForSensor(serial, start, end)
        assertEquals(listOf(start, start + 60_000L, end), actual.map { it.timestamp })
        assertEquals(records.subList(2, 5).map { it.displayMgdl }, actual.map { it.sealedDisplayValue })
        assertTrue(repository.getHistoryForSensor(serial, end, start).isEmpty())
    }

    @Test fun sensorHistoryOrNullExcludesImportedRowsAndReportsFailure() = runBlocking {
        database.historyDao().insertAll(listOf(
            HistoryReading(timestamp = base + 60_000L, sensorSerial = HistoryRepository.IMPORTED_SENSOR_SERIAL,
                value = 200f, rawValue = 200f, rate = null),
            HistoryReading(timestamp = base + 2 * 60_000L, sensorSerial = "unknown",
                value = 210f, rawValue = 210f, rate = null),
        ))
        val own = repository.getHistoryForSensorOrNull(serial, base)
        assertNotNull(own)
        assertTrue(own!!.isNotEmpty())
        assertTrue(own.all { it.sensorSerial == serial })

        // A failed load is null, never a genuinely empty history: callers
        // judging calibrations against it must defer, not delete. (Closing
        // an in-memory database would not fail the query — Room reopens it
        // empty — so break the schema instead.)
        val broken = Room.inMemoryDatabaseBuilder(Applic.app, HistoryDatabase::class.java)
            .allowMainThreadQueries().build()
        val brokenRepository = HistoryRepository(broken)
        broken.openHelper.writableDatabase.execSQL("DROP TABLE history_readings")
        assertNull(brokenRepository.getHistoryForSensorOrNull(serial, base))
        assertTrue(brokenRepository.getHistoryForSensor(serial, base).isEmpty())
        broken.close()
    }

    @Test fun historicalSensorWindowKeepsBothSensorsAndOnlyItsOwnRecordedOwnership() = runBlocking {
        val peer = "X-000000PEER"
        val older = base + 2 * 60_000L
        val tail = base + 6 * 60_000L
        database.historyDao().insertAll(listOf(
            HistoryReading(timestamp = older, sensorSerial = peer, value = 130f, rawValue = 130f, rate = null),
            HistoryReading(timestamp = tail, sensorSerial = peer, value = 131f, rawValue = 131f, rate = null),
        ))

        val rows = repository.getHistoryFlowForDisplaySensors(listOf(serial, peer), older, older).first()
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.timestamp == older })
        assertEquals(setOf(serial, peer), rows.map { it.sensorSerial }.toSet())
        assertEquals(records[2].displayMgdl, rows.single { it.sensorSerial == serial }.sealedDisplayValue)
        assertNull(rows.single { it.sensorSerial == peer }.sealedDisplayValue)

        val owner = repository.mainSensorOwnership(startTime = tail, olderWindow = older..older)
        assertEquals(serial, owner.mainSensorAt(older))
        assertEquals(serial, owner.mainSensorAt(tail))
        assertNull(owner.mainSensorAt(older + 60_000L))
    }

    @Test fun boundedOwnershipUsesBothOffscreenAnchorsWithoutExposingTheGap() = runBlocking {
        val minute = ReadingDisplay.MINUTE_MS
        val dao = database.readingDisplayDao()
        dao.deleteAll()
        dao.sealAll(listOf(records.first(), records.first().copy(timestamp = base + 3 * minute)))
        val older = base + minute + 5_000L
        val ownership = repository.mainSensorOwnership(startTime = base + 60 * minute, olderWindow = older..older)
        assertEquals(serial, ownership.mainSensorAt(older))
        assertNull(ownership.mainSensorAt(base + 3 * minute))
    }

    @Test fun chartAndStatsQueriesKeepEveryRecordIncludingSmoothedValues() = runBlocking {
        val expected = records.map { it.displayMgdl }
        val histories = listOf(
            repository.getHistoryForDisplaySensor(serial, base),
            repository.getHistoryFlowForDisplaySensor(serial, base).first(),
            repository.getDisplayHistoryForStats(serial, base),
            repository.getDisplayHistoryFlowForStats(serial, base).first()
        )
        histories.forEach { history ->
            assertEquals(expected, history.map { it.sealedDisplayValue })
            val source = history.map { point ->
                tk.glucodata.GlucosePoint(point.timestamp, point.value, point.rawValue).also {
                    it.sensorSerial = serial
                    it.sealedDisplayValue = point.sealedDisplayValue ?: Float.NaN
                    it.sealedDisplayViewMode = point.sealedDisplayViewMode ?: -1
                }
            }
            val smoothed = DataSmoothing.smoothNativePoints(source, 3, false)
            for (mode in 0..3) {
                val model = HistoryChartModelBuilder.build(
                    listOf(HistoryChartModelBuilder.SeriesInput(serial, true, mode, 0, smoothed)),
                    MainSensorOwnership.NONE, HistoryChartModelBuilder.Calibration { _, _, _, _ -> null }
                )
                assertEquals(expected, model.primary!!.runs.flatMap { it.points }.map { it.value })
            }
        }
        assertEquals(readings.map { it.value }, database.historyDao().getReadingsSince(base).map { it.value })
    }

    @Test fun replayingUnchangedSensorNumbersMustKeepSmoothedRecords() = runBlocking {
        assertTrue(repository.storeReadingsReplacingSensorBuckets(serial, readings, 60_000L,
            invalidateAutoDisplayRecords = true))
        assertEquals(records, database.readingDisplayDao().getAllSince(base))
        assertEquals(records.map { it.displayMgdl },
            repository.getHistoryForDisplaySensor(serial, base).map { it.sealedDisplayValue })
    }

    @Test fun aRealRewriteInvalidatesOnlyTheChangedSourcesInTheSameTransaction() = runBlocking {
        keepDisplayedValues(false)
        val changed = readings.mapIndexed { index, row -> if (index == 2) row.copy(value = row.value + 12f) else row }
        assertTrue(repository.storeReadingsReplacingSensorBuckets(serial, changed, 60_000L,
            invalidateAutoDisplayRecords = true))
        assertEquals(records.filterIndexed { index, _ -> index != 2 }, database.readingDisplayDao().getAllSince(base))
        assertEquals(changed.map { it.value }, database.historyDao().getReadingsSince(base).map { it.value })
    }

    @Test fun failedReplacementCannotInvalidateRecords() = runBlocking {
        keepDisplayedValues(false)
        // Fail after the transaction has invalidated a record and deleted the
        // old source row, so this exercises rollback rather than input guards.
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_history_insert BEFORE INSERT ON history_readings " +
                "BEGIN SELECT RAISE(ABORT, 'forced replacement failure'); END"
        )
        val changed = readings.mapIndexed { index, row -> if (index == 2) row.copy(value = row.value + 12f) else row }
        assertFalse(repository.storeReadingsReplacingSensorBuckets(serial, changed, 60_000L,
            invalidateAutoDisplayRecords = true))
        assertEquals(records, database.readingDisplayDao().getAllSince(base))
        assertEquals(readings.map { it.value }, database.historyDao().getReadingsSince(base).map { it.value })
    }

    @Test fun keepingDisplayedValuesSurvivesChangedDriverSourcesAndRepeatedLaneAndCalibrationToggles() = runBlocking {
        // Mixed provenance must not select which minutes survive. The source
        // changes in both lanes, as an integrated calibration/algorithm replay
        // can do; the recorded main line is an independent presentation fact.
        records = records.mapIndexed { index, row -> row.copy(viewMode = index % 4) }
        database.readingDisplayDao().deleteAll()
        database.readingDisplayDao().sealAll(records)
        val changed = readings.map { it.copy(value = it.value + 40f, rawValue = it.rawValue + 100f) }
        assertTrue(repository.storeReadingsReplacingSensorBuckets(serial, changed, 60_000L,
            invalidateAutoDisplayRecords = true, invalidateRawDisplayRecords = true))
        assertEquals(records, database.readingDisplayDao().getAllSince(base))
        assertEquals(changed.map { it.value }, database.historyDao().getReadingsSince(base).map { it.value })

        val history = repository.getHistoryForDisplaySensor(serial, base)
        val points = history.map { point ->
            tk.glucodata.GlucosePoint(point.timestamp, point.value, point.rawValue).also {
                it.sensorSerial = serial
                it.sealedDisplayValue = point.sealedDisplayValue ?: Float.NaN
                it.sealedDisplayViewMode = point.sealedDisplayViewMode ?: -1
            }
        }
        for (scale in listOf(1f, 1f / 18f)) {
            val scaled = points.map { source ->
                tk.glucodata.GlucosePoint(source.timestamp, source.value * scale, source.rawValue * scale).also {
                    it.sensorSerial = serial
                    it.sealedDisplayValue = source.sealedDisplayValue * scale
                    it.sealedDisplayViewMode = source.sealedDisplayViewMode
                }
            }
            for (mode in listOf(1, 0, 3, 2, 1, 0)) {
                for (enabled in listOf(false, true, false)) {
                    val smoothed = DataSmoothing.smoothNativePoints(scaled, 3, false)
                    val model = HistoryChartModelBuilder.build(
                        listOf(HistoryChartModelBuilder.SeriesInput(serial, true, mode, 0, smoothed)),
                        MainSensorOwnership.NONE,
                        HistoryChartModelBuilder.Calibration { value, _, _, _ -> if (enabled) value + 30f * scale else null },
                        hasCalibration = enabled,
                    ).primary!!
                    assertEquals(records.map { it.displayMgdl * scale }, model.runs.flatMap { it.points }.map { it.value })
                    val preview = model.secondaryLanes.single { it.kind == ChartLaneKind.CALIBRATION_PREVIEW }
                    val raw = mode == 1 || mode == 3
                    assertEquals(smoothed.map { (if (raw) it.rawValue else it.value) + if (enabled) 30f * scale else 0f },
                        preview.runs.flatMap { it.points }.map { it.value })
                }
            }
        }
    }

    @Test fun aDriverRewriteRefreshesAlreadyPresentedMinutesInsideGraceWithoutAChart() = runBlocking {
        // Already migrated on a running phone. This fixture has no native current sensor.
        Applic.app.getSharedPreferences("calibration_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("calibration_sensor_enablement_migrated", true).commit()
        val start = ReadingDisplay.minuteOf(System.currentTimeMillis()) - 20 * 60_000L
        val recent = readings.mapIndexed { index, row -> row.copy(timestamp = start + index * 60_000L) }
        val recentRecords = records.mapIndexed { index, row -> row.copy(timestamp = recent[index].timestamp) }
        database.historyDao().insertAll(recent)
        database.readingDisplayDao().sealAll(recentRecords)
        val changed = recent.map { it.copy(value = it.value + 40f) }
        assertTrue(repository.storeReadingsReplacingSensorBuckets(serial, changed, 60_000L,
            invalidateAutoDisplayRecords = true))
        val refreshed = database.readingDisplayDao().getAllSince(start)
        assertEquals(changed.map { it.value }, refreshed.map { it.displayMgdl })
        assertTrue(refreshed.all { it.sensorSerial == serial })
        assertTrue(repository.getHistoryForDisplaySensor(serial, start).all { it.sealedDisplayValue == null })
        assertEquals(0, repository.recordPresentedMinutes(changed.map {
            HistoryRepository.PresentedMinute(it.timestamp, it.value, serial, 0)
        }))
        assertEquals(changed.map { it.value }, database.readingDisplayDao().getAllSince(start).map { it.displayMgdl })
    }

    @Test fun revisitingWithSlowerMainReplacesOnlyVisibleUnsealedCoverage() = runBlocking {
        val minute = 60_000L
        val start = ReadingDisplay.minuteOf(System.currentTimeMillis()) - 30 * minute
        val slow = "slow"
        fun shown(i: Int, id: String) = HistoryRepository.PresentedMinute(
            start + i * minute, if (id == slow) 150f else 100f, id, 0,
        )
        repository.recordPresentedMinutes((0..12).map { shown(it, serial) })
        repository.recordPresentedMinutes(listOf(2, 5, 8, 11).map { shown(it, slow) })
        val remaining = database.readingDisplayDao().getAllSince(start)
        assertEquals(listOf(0, 1, 2, 5, 8, 11, 12), remaining.map { ((it.timestamp - start) / minute).toInt() })
        assertEquals(listOf(serial, serial, slow, slow, slow, slow, serial), remaining.map { it.sensorSerial })
    }

    @Test fun slowSealedMainKeepsItsOwnSamplesAfterSwapAndReopen() = runBlocking {
        val minute = 60_000L
        val start = base + 100 * minute
        val slow = "slow"
        val dense = (0..16).map { i ->
            readings.first().copy(timestamp = start + i * minute + 45_000, value = 110f)
        }
        val sparse = listOf(0, 5, 11, 16).map { i ->
            readings.first().copy(timestamp = start + i * minute + 10_000, sensorSerial = slow, value = 140f)
        }
        database.historyDao().insertAll(dense + sparse)
        repository.recordPresentedMinutes(sparse.map { HistoryRepository.PresentedMinute(it.timestamp, 151f, slow, 1) })
        val reopened = HistoryRepository(database)
        for (preferred in listOf(slow, serial)) {
            val stats = reopened.getDisplayHistoryForStats(preferred, start)
            assertEquals(sparse.map { it.timestamp }, stats.map { it.timestamp })
            assertTrue(stats.all { it.sensorSerial == slow && it.value == 140f && it.sealedDisplayValue == 151f })
            assertEquals(stats, reopened.getDisplayHistoryFlowForStats(preferred, start).first())
        }
        assertEquals(sparse.drop(1).map { it.timestamp },
            reopened.getDisplayHistoryForStats(serial, start + minute).map { it.timestamp })
        assertEquals(sparse.drop(2).map { it.timestamp },
            reopened.getDisplayHistoryForStats(serial, start + 6 * minute).map { it.timestamp })
        // Even a model resolved before the ownership refresh must not fill those intervals.
        reopened.recordPresentedMinutes(dense.map { HistoryRepository.PresentedMinute(it.timestamp, 110f, serial, 0) })
        assertEquals(4, database.readingDisplayDao().getAllSince(start).size)
    }

    @Test fun exportRetainsMinuteProvenanceButProjectsOnlyTheMatchingSensor() {
        Applic.app.getSharedPreferences("calibration_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("calibration_sensor_enablement_migrated", true).commit()
        val record = records.first()
        for (mmol in listOf(false, true)) {
            fun export(id: String) = with(ExportPackageExporter) {
                readings.first().copy(sensorSerial = id).toJson(mmol, { 0 }, { record })
            }
            val other = export("another-sensor")
            assertEquals(record.sensorSerial, other.getString("sealedSensorSerial"))
            assertEquals(record.displayMgdl.toDouble(), other.getDouble("sealedMgDl"), 0.001)
            assertTrue(other.isNull("calibratedValueMgDl"))
            assertEquals(record.displayMgdl.toDouble(), export(serial).getDouble("calibratedValueMgDl"), 0.001)
            val released = with(ExportPackageExporter) {
                readings.first().toJson(mmol, { 0 }, { record.copy(displayMgdl = ReadingDisplay.RELEASED) })
            }
            assertEquals(serial, released.getString("sealedSensorSerial"))
            assertTrue(released.isNull("sealedMgDl"))
            assertTrue(released.isNull("sealedViewMode"))
            assertTrue(released.isNull("calibratedValueMgDl") || released.getDouble("calibratedValueMgDl") > 0)
        }
    }

    @Test fun alternatingLockedHourSurvivesBothSelectionsAndLatePresentation() = runBlocking {
        val start = base + 120 * 60_000L
        val dense = (0 until 60).map { i ->
            readings.first().copy(timestamp = start + i * 60_000L + 42_000, value = 110f)
        }
        val slow = dense.filterIndexed { i, _ -> i % 3 == 2 }.map {
            it.copy(timestamp = it.timestamp - 25_000, sensorSerial = "slow", value = 140f)
        }
        database.historyDao().insertAll(dense + slow)
        val mixed = dense.mapIndexed { i, row ->
            val owner = if (i % 3 == 2) "slow" else serial
            ReadingDisplay(ReadingDisplay.minuteOf(row.timestamp), owner, 120f + i, 0, 0, start)
        }
        database.readingDisplayDao().sealAll(mixed)
        for (preferred in listOf("slow", serial, null)) {
            val stats = repository.getDisplayHistoryForStats(preferred, start)
            assertEquals(mixed.map { it.sensorSerial }, stats.map { it.sensorSerial })
            assertEquals(mixed.map { it.displayMgdl }, stats.map { it.sealedDisplayValue })
        }
        repository.recordPresentedMinutes(slow.map { HistoryRepository.PresentedMinute(it.timestamp, it.value, "slow", 0) })
        assertEquals(mixed, database.readingDisplayDao().getAllSince(start))
        // A query starting seconds into a minute must still join its minute key.
        val firstSlow = slow.first()
        val point = repository.getDisplayHistory("slow", firstSlow.timestamp).first()
        assertEquals(mixed[2].displayMgdl, point.sealedDisplayValue)
    }

    @Test fun recoveredRecordCannotEraseTheSurvivingReplicaOrMoveItsValue() = runBlocking {
        val start = base + 100 * 60_000L
        val clone = readings.first().copy(
            timestamp = start, value = 110f, source = tk.glucodata.GlucoseReadingSource.CLONE_TURN, firstStoredAt = start,
        )
        val follower = clone.copy(sensorSerial = "NSF-TEST", source = tk.glucodata.GlucoseReadingSource.NIGHTSCOUT,
            firstStoredAt = start + 1_000L)
        database.historyDao().insertAll(listOf(clone, follower))
        // An unavailable/removed sensor named by a recovered display record must
        // neither erase the surviving replica nor attach its sealed value to it.
        database.readingDisplayDao().sealAll(listOf(ReadingDisplay(start, "NSF-ABSENT", 145f, 0, 0, start)))
        val point = repository.getDisplayHistoryForStats(serial, start).single()
        assertEquals(serial, point.sensorSerial)
        assertEquals(110f, point.value, 0f)
        assertNull(point.sealedDisplayValue)
    }

    @Test fun discardedReplicaBreaksCoverageBetweenTwoOtherSealedSamples() = runBlocking {
        val minute = 60_000L
        val start = base + 100 * minute
        val slow = readings.first().copy(timestamp = start, sensorSerial = "slow", value = 140f)
        val clone = slow.copy(timestamp = start + 2 * minute, sensorSerial = serial, value = 110f,
            source = tk.glucodata.GlucoseReadingSource.CLONE_TURN, firstStoredAt = start)
        val follower = clone.copy(sensorSerial = "NSF-TEST", source = tk.glucodata.GlucoseReadingSource.NIGHTSCOUT,
            firstStoredAt = start + 1_000L)
        val last = slow.copy(timestamp = start + 5 * minute)
        database.historyDao().insertAll(listOf(slow, clone, follower, last))
        database.readingDisplayDao().sealAll(listOf(
            ReadingDisplay(slow.timestamp, slow.sensorSerial, 145f, 0, 0, start),
            ReadingDisplay(clone.timestamp, "NSF-ABSENT", 145f, 0, 0, start),
            ReadingDisplay(last.timestamp, last.sensorSerial, 145f, 0, 0, start),
        ))
        for (preferred in listOf("slow", serial, null)) {
            val stats = repository.getDisplayHistoryForStats(preferred, start)
            assertEquals(listOf("slow", serial, "slow"), stats.map { it.sensorSerial })
            assertEquals(listOf(145f, null, 145f), stats.map { it.sealedDisplayValue })
            assertEquals(110f, stats[1].value, 0f)
            assertEquals(stats, repository.getDisplayHistoryFlowForStats(preferred, start).first())
        }
    }

    @Test fun nightscoutSelectedAndSealedAfterEarlierCloneSurvivesSwitchBackToClone() = runBlocking {
        val minute = 60_000L
        val start = base + 100 * minute
        val clone = readings.first().copy(
            timestamp = start,
            sensorSerial = serial,
            value = 110f,
            rawValue = 107f,
            source = tk.glucodata.GlucoseReadingSource.CLONE_TURN,
            firstStoredAt = start,
        )
        // Nightscout arrives 1s after Clone, is selected on the chart, and seals.
        val follower = clone.copy(
            sensorSerial = "NSF-TEST",
            value = 110f,
            rawValue = 110f,
            source = tk.glucodata.GlucoseReadingSource.NIGHTSCOUT,
            firstStoredAt = start + 1_000L,
        )
        database.historyDao().insertAll(listOf(clone, follower))
        database.readingDisplayDao().sealAll(listOf(ReadingDisplay(start, follower.sensorSerial, 145f, 0, 0, start)))

        for (preferred in listOf(serial, follower.sensorSerial, "other", null)) {
            val stats = repository.getDisplayHistoryForStats(preferred, start)
            val point = stats.single()
            assertEquals("preferred=$preferred", follower.sensorSerial, point.sensorSerial)
            assertEquals("preferred=$preferred", 145f, point.sealedDisplayValue)
            assertEquals("preferred=$preferred", stats, repository.getDisplayHistoryFlowForStats(preferred, start).first())
        }
    }

    @Test fun nightscoutSealedDuringCloneOutageKeepsSealedStatsValueAfterLateCloneCatchUp() = runBlocking {
        val minute = 60_000L
        val start = base + 100 * minute
        val follower = readings.first().copy(
            timestamp = start,
            sensorSerial = "NSF-TEST",
            value = 110f,
            source = tk.glucodata.GlucoseReadingSource.NIGHTSCOUT,
            firstStoredAt = start + 30_000L,
        )
        // Clone catches up hours later after the Nightscout minute has already sealed.
        val lateClone = follower.copy(
            sensorSerial = serial,
            value = 110f,
            rawValue = 107f,
            source = tk.glucodata.GlucoseReadingSource.CLONE_TURN,
            firstStoredAt = start + 4L * 60L * minute,
        )
        database.historyDao().insertAll(listOf(follower, lateClone))
        database.readingDisplayDao().sealAll(listOf(ReadingDisplay(start, follower.sensorSerial, 145f, 0, 0, start)))

        val point = repository.getDisplayHistoryForStats(serial, start).single()
        assertEquals(follower.sensorSerial, point.sensorSerial)
        assertEquals(145f, point.sealedDisplayValue)
        assertEquals(listOf(point), repository.getDisplayHistoryFlowForStats(serial, start).first())
    }

    @Test fun adjacentSealedReplicaMinutesAcrossMinuteBoundaryStayInvariantAcrossPreferences() = runBlocking {
        val minute = 60_000L
        val minuteZero = base + 120 * minute
        val minuteOne = minuteZero + minute
        // Nightscout sealed at 12:00:55 during outage; Clone caught up and sealed at 12:01:05
        // (10s apart with identical glucose, crossing the minute boundary).
        val follower = readings.first().copy(
            timestamp = minuteZero + 55_000L,
            sensorSerial = "NSF-TEST",
            value = 120f,
            rawValue = 120f,
            source = tk.glucodata.GlucoseReadingSource.NIGHTSCOUT,
            firstStoredAt = minuteZero + 56_000L,
        )
        val clone = follower.copy(
            timestamp = minuteOne + 5_000L,
            sensorSerial = serial,
            value = 120f,
            rawValue = 117f,
            source = tk.glucodata.GlucoseReadingSource.CLONE_TURN,
            firstStoredAt = minuteOne + 30_000L,
        )
        database.historyDao().insertAll(listOf(follower, clone))
        database.readingDisplayDao().sealAll(
            listOf(
                ReadingDisplay(minuteZero, follower.sensorSerial, 141f, 0, 0, minuteZero),
                ReadingDisplay(minuteOne, clone.sensorSerial, 152f, 0, 0, minuteOne),
            )
        )

        for (preferred in listOf(serial, follower.sensorSerial, "other", null)) {
            // Query covering both minutes keeps both distinct sealed samples.
            val both = repository.getDisplayHistoryForStats(preferred, minuteZero)
            assertEquals("both preferred=$preferred", listOf(follower.timestamp, clone.timestamp), both.map { it.timestamp })
            assertEquals("both preferred=$preferred", listOf(follower.sensorSerial, clone.sensorSerial), both.map { it.sensorSerial })
            assertEquals("both preferred=$preferred", listOf(141f, 152f), both.map { it.sealedDisplayValue })
            assertEquals("both flow preferred=$preferred", both, repository.getDisplayHistoryFlowForStats(preferred, minuteZero).first())

            // Query starting at the boundary (12:01:00) trims 12:00:55 and still keeps 12:01:05.
            val boundary = repository.getDisplayHistoryForStats(preferred, minuteOne)
            val point = boundary.single()
            assertEquals("boundary preferred=$preferred", clone.timestamp, point.timestamp)
            assertEquals("boundary preferred=$preferred", clone.sensorSerial, point.sensorSerial)
            assertEquals("boundary preferred=$preferred", 152f, point.sealedDisplayValue)
            assertEquals("boundary flow preferred=$preferred", boundary, repository.getDisplayHistoryFlowForStats(preferred, minuteOne).first())
        }
    }

    @Test fun visibleRecordedEndpointReconcilesOneRevisableSampleAcrossGrace() = runBlocking {
        val minute = 60_000L
        val start = ReadingDisplay.minuteOf(System.currentTimeMillis() - ReadingDisplay.sealGraceMs()) - minute
        val left = ReadingDisplay(start, "slow", 145f, 0, 0, start)
        val dao = database.readingDisplayDao()
        dao.sealAll(listOf(left))
        repository.recordPresentedMinutes((3..5).map { HistoryRepository.PresentedMinute(start + it * minute, 110f, serial, 0) })
        val points = listOf(0, 5).map { i ->
            tk.glucodata.GlucosePoint(start + i * minute, 140f).also {
                it.sensorSerial = "slow"
                if (i == 0) it.sealedDisplayValue = left.displayMgdl
            }
        }
        val model = HistoryChartModelBuilder.build(
            listOf(HistoryChartModelBuilder.SeriesInput("slow", true, 0, 0, points)),
            repository.mainSensorOwnership(start), HistoryChartModelBuilder.Calibration { _, _, _, _ -> null },
        )
        suspend fun show(from: Long) {
            val visible = model.presentedMainValues(from, start + 5 * minute)
            assertEquals(listOf(start + 5 * minute), visible.map { it.minuteMs })
            repository.recordPresentedMinutes(visible.map {
                HistoryRepository.PresentedMinute(it.minuteMs, it.value, it.sensorId, it.viewMode, it.previousMainMinuteMs)
            })
        }
        show(start + 4 * minute)
        assertEquals(4, dao.getAllSince(start).size)
        show(start)
        val remaining = dao.getAllSince(start)
        assertEquals(listOf(start, start + 5 * minute), remaining.map { it.timestamp })
        assertEquals(left, remaining.first())
    }

    @Test fun newlyPresentedOldEndpointReconcilesAcrossGraceButCannotCrossALockedSwitch() = runBlocking {
        val minute = 60_000L
        val start = ReadingDisplay.minuteOf(System.currentTimeMillis() - ReadingDisplay.sealGraceMs()) - 2 * minute
        val dao = database.readingDisplayDao()
        fun shown(i: Int, id: String) = HistoryRepository.PresentedMinute(start + i * minute, 120f, id, 0)
        val middle = shown(4, serial)
        val presentation = listOf(shown(0, "slow"), shown(5, "slow"))
        repository.recordPresentedMinutes(listOf(middle))
        repository.recordPresentedMinutes(presentation)
        assertEquals(listOf(start, start + 5 * minute), dao.getAllSince(start).map { it.timestamp })
        val switch = ReadingDisplay(start + minute, "other", 150f, 0, 0, start)
        dao.sealAll(listOf(switch))
        repository.recordPresentedMinutes(listOf(middle))
        repository.recordPresentedMinutes(presentation)
        assertEquals(listOf("slow", "other", serial, "slow"), dao.getAllSince(start).map { it.sensorSerial })
    }
}
