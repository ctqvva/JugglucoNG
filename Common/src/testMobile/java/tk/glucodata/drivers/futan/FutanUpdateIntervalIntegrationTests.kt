package tk.glucodata.drivers.futan

import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanResult
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.Applic
import tk.glucodata.CloneRecoveryDirection
import tk.glucodata.CloneRecoveryMode
import tk.glucodata.CloneRecoveryPackageIO
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.CurrentGlucoseSource
import tk.glucodata.GlucoseReadingSource
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.HistoryRepositoryBridge
import tk.glucodata.HistorySyncAccess
import tk.glucodata.LiveReadingLanes
import tk.glucodata.Natives
import tk.glucodata.SensorIdentity
import tk.glucodata.UiRefreshBus
import tk.glucodata.WearEstimateHistoryStore
import tk.glucodata.WearPrefsSync
import tk.glucodata.WearSync2
import tk.glucodata.chart.HistoryChartModelBuilder
import tk.glucodata.chart.MainSensorOwnership
import tk.glucodata.data.CloneGlucoseRecoveryRecords
import tk.glucodata.data.CloneGlucoseRecoveryStore
import tk.glucodata.data.DeletedHistoryReading
import tk.glucodata.data.ExportCompression
import tk.glucodata.data.ExportPackageExporter
import tk.glucodata.data.HistoryDatabase
import tk.glucodata.data.HistoryExporter
import tk.glucodata.data.HistoryReading
import tk.glucodata.data.HistoryRepository
import tk.glucodata.data.MobileHistoryRepositoryBridge
import tk.glucodata.data.ReadingDisplay
import tk.glucodata.data.SettingsExporter
import tk.glucodata.data.calibration.CalibrationDatabase
import tk.glucodata.data.calibration.CalibrationEntity
import tk.glucodata.data.calibration.CalibrationManager
import tk.glucodata.data.journal.JournalEntryEntity
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.settings.KEY_SENSOR_UPDATE_INTERVAL
import tk.glucodata.settings.SettingsRegistry
import tk.glucodata.ui.buildSmoothedConsumerHistory
import tk.glucodata.ui.stats.StatsAnalytics
import tk.glucodata.ui.stats.StatsDateRange
import tk.glucodata.ui.util.toSharedGlucosePoint
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = FutanUpdateIntervalIntegrationTests.TestApplication::class,
    shadows = [
        FutanUpdateIntervalIntegrationTests.NoRefresh::class,
        FutanUpdateIntervalIntegrationTests.NoNatives::class,
    ],
)
@ConscryptMode(ConscryptMode.Mode.OFF)
class FutanUpdateIntervalIntegrationTests {

    class TestApplication : Applic() {
        override fun onCreate() = Unit
    }

    @Implements(UiRefreshBus::class)
    class NoRefresh {
        companion object {
            @JvmStatic @Implementation fun requestDataRefresh() = Unit
            @JvmStatic @Implementation fun requestSyncedDataRefresh() = Unit
            @JvmStatic @Implementation fun requestStatusRefresh() = Unit
        }
    }

    @Implements(Natives::class, callThroughByDefault = false)
    class NoNatives {
        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() {}
            @JvmStatic @Implementation fun lastsensorname(): String? = null
            @JvmStatic @Implementation fun activeSensors(): Array<String> = emptyArray()
            @JvmStatic @Implementation fun getSensorUiSnapshot(serial: String?): LongArray? = null
            @JvmStatic @Implementation fun ensureSensorShell(sensorId: String?, startTimeSec: Long): Long = 1L
            @JvmStatic @Implementation fun addGlucoseStreamBatchWithRawTemp(
                times: LongArray?,
                glucoses: FloatArray?,
                raws: FloatArray?,
                temperatures: FloatArray?,
                sensorId: String?,
            ): Int = times?.size ?: 0
            @JvmStatic @Implementation fun importWearGlucoseStreamBatchWithRawTemp(
                times: LongArray?,
                glucoses: FloatArray?,
                raws: FloatArray?,
                temperatures: FloatArray?,
                sensorId: String?,
                localOwner: Boolean,
                sourceOrigin: Long,
                repair: Boolean,
            ): Int = times?.size ?: 0
            @JvmStatic @Implementation fun getWearStreamOrigin(sensorId: String?): Long = 0L
            @JvmStatic @Implementation fun getdataptr(serial: String?): Long = 0L
            @JvmStatic @Implementation fun getSensorStartmsec(ptr: Long): Long = 0L
            @JvmStatic @Implementation fun getDeviceAddress(ptr: Long, local: Boolean): String? = null
            @JvmStatic @Implementation fun finishSensorById(id: String?): Boolean = true
        }
    }

    private val sn = "CB123412750817"
    private lateinit var app: TestApplication
    private lateinit var database: HistoryDatabase
    private var previousApp: Applic? = null
    private var previousBridge: Any? = null
    private val bridgeField =
        HistoryRepositoryAccess::class.java.getDeclaredField("bridge").apply { isAccessible = true }

    @Before
    fun setUp() {
        previousApp = Applic.app
        app = ApplicationProvider.getApplicationContext<TestApplication>()
        Applic.app = app
        previousBridge = bridgeField.get(HistoryRepositoryAccess)
        HistoryRepositoryAccess.register(MobileHistoryRepositoryBridge)
        SensorIdentity.invalidateCaches()
        HistoryRepository.resetTimestampIndexForTests()
        database = HistoryDatabase.getInstance(app)
        runBlocking {
            database.historyDao().deleteAllReadings()
            database.historyDao().deleteAllDeletedReadings()
            database.readingDisplayDao().deleteAll()
            database.readingUncertaintyDao().deleteAll()
        }
    }

    @After
    fun tearDown() {
        try {
            // A Wear chunk writes its latest reading directly and queues its history batch.
            // Seeing the row does not mean the coalesced batch has finished. Drain it
            // against this test's app before the next test clears the shared database.
            runBlocking { HistoryRepository.batchWriter.flushPending() }
        } finally {
            bridgeField.set(HistoryRepositoryAccess, previousBridge as HistoryRepositoryBridge?)
            Applic.app = previousApp
            SensorIdentity.invalidateCaches()
            HistoryRepository.resetTimestampIndexForTests()
        }
    }

    private fun record(
        order: Int,
        timestampMs: Long,
        adcBase: Float,
        tempC: Float = 33.2f,
        isHistory: Boolean = false,
    ): FutanRawRecord =
        FutanRawRecord(
            record = FutanProtocol.FutanRecord(
                order = order,
                state = 3,
                battery = 85,
                temperatureC = tempC,
                adc = FloatArray(20) { adcBase + it * 0.005f },
                timestampMs = timestampMs,
            ),
            isHistory = isHistory,
        )

    @Test
    fun persistenceDefaultsToOneMinuteAndPersistsAllSupportedIntervals() {
        FutanPersistence.clear(app)
        FutanPersistence.setSerialNumber(app, sn)

        assertEquals(FutanUpdateInterval.MIN_1, FutanPersistence.getUpdateInterval(app))
        for (interval in FutanUpdateInterval.entries) {
            assertTrue(FutanPersistence.setUpdateIntervalForSensor(app, sn, interval))
            assertEquals(interval, FutanPersistence.getUpdateInterval(app))
        }
        // Wrong sensor ID cannot mutate active sensor interval
        assertFalse(FutanPersistence.setUpdateIntervalForSensor(app, "CB999999999999", FutanUpdateInterval.SEC_15))
        assertEquals(FutanUpdateInterval.MIN_5, FutanPersistence.getUpdateInterval(app))
    }

    @Test
    fun intermediateEstimatesPreserveAuthoritativeStateHistoryAndCalibrationAcrossIntervalChanges() {
        FutanPersistence.clear(app)
        FutanPersistence.setSerialNumber(app, sn)
        FutanPersistence.setCalibration(app, 0.681f, 0.468f)

        val livePublished = mutableListOf<Pair<Long, Float>>()
        val historyBatches = mutableListOf<Pair<Long, Float>>()
        val intermediateStored = mutableListOf<Pair<Long, Float>>()
        var nowMs = 1_750_000_000_000L

        val sink = FutanAppSink(
            context = app,
            serial = sn,
            family = ManagedSensorUiFamily.FUTAN,
            publishLive = { stock: LiveReadingLanes, ts: Long, _: Long ->
                livePublished += ts to stock.stockAuto
            },
            storeHistoryBatch = { _, timestamps, values, _ ->
                for (i in timestamps.indices) historyBatches += timestamps[i] to values[i]
                true
            },
            storeIntermediateReading = { ts, mgdl, _ ->
                intermediateStored += ts to mgdl
            },
            clockMs = { nowMs },
        )

        // Feed warm-up orders 0..11 plus first authoritative published order 12
        for (order in 0..12) {
            nowMs = 1_750_000_000_000L + order * 300_000L
            sink.onRecord(record(order, nowMs, adcBase = 4.2f))
        }
        val stateAfter12 = FutanPersistence.loadAlgorithmState(app, sn)
        assertNotNull(stateAfter12)
        assertEquals(12, stateAfter12!!.lastOrder)
        assertEquals(1, historyBatches.size)
        assertEquals(0, intermediateStored.size)
        assertEquals(1, livePublished.size)

        // 1. Default (1m): zero-ADC SUB_CURRENT response is never published or persisted
        assertFalse(
            sink.onCurrentSample(
                FutanProtocol.FutanCurrentSample(12, 3, 85, 3320, 0),
                nowMs = nowMs + 55_000L,
                phaseMs = 500L,
                phaseOffsetMs = 10_000L,
            ),
        )
        assertEquals(1, historyBatches.size)
        assertEquals(0, intermediateStored.size)
        assertEquals(1, livePublished.size)

        // Valid nonzero SUB_CURRENT sample persists intermediate reading + publishes live,
        // while keeping authoritative 5m batch writer and algorithm state untouched
        assertTrue(
            sink.onCurrentSample(
                FutanProtocol.FutanCurrentSample(12, 3, 85, 3320, 440),
                nowMs = nowMs + 60_000L,
                phaseMs = 10_000L,
                phaseOffsetMs = 10_000L,
            ),
        )
        assertEquals(1, historyBatches.size)
        assertEquals(1, intermediateStored.size)
        assertEquals(2, livePublished.size)
        assertEquals(
            FutanAlgorithmStateCodec.encode(stateAfter12),
            FutanAlgorithmStateCodec.encode(FutanPersistence.loadAlgorithmState(app, sn)!!),
        )
        assertEquals(12, sink.processedOrder())
        assertEquals(12, sink.persistedOrder())

        // 2. Switch dynamically to 15s without reconnecting or resetting state
        assertTrue(FutanPersistence.setUpdateIntervalForSensor(app, sn, FutanUpdateInterval.SEC_15))
        assertTrue(
            sink.onCurrentSample(
                FutanProtocol.FutanCurrentSample(12, 3, 85, 3315, 446),
                nowMs = nowMs + 75_000L,
            ),
        )
        assertEquals(1, historyBatches.size)
        assertEquals(2, intermediateStored.size)
        assertEquals(3, livePublished.size)
        assertTrue(livePublished[2].first > livePublished[1].first)

        // 3. Switch dynamically to 5m -> intermediate estimates immediately suppressed
        assertTrue(FutanPersistence.setUpdateIntervalForSensor(app, sn, FutanUpdateInterval.MIN_5))
        assertFalse(
            sink.onCurrentSample(
                FutanProtocol.FutanCurrentSample(12, 3, 85, 3310, 452),
                nowMs = nowMs + 120_000L,
            ),
        )
        assertEquals(1, historyBatches.size)
        assertEquals(2, intermediateStored.size)
        assertEquals(3, livePublished.size)

        // 4. Switch dynamically to 30s -> resumes without state reset
        assertTrue(FutanPersistence.setUpdateIntervalForSensor(app, sn, FutanUpdateInterval.SEC_30))
        assertTrue(
            sink.onCurrentSample(
                FutanProtocol.FutanCurrentSample(12, 3, 85, 3310, 458),
                nowMs = nowMs + 150_000L,
            ),
        )
        assertEquals(4, livePublished.size)
        assertEquals(3, intermediateStored.size)
        assertEquals(1, historyBatches.size)

        // 5. Next authoritative 5-minute record (order 13) produces bit-for-bit identical output to a clean 5m-only run
        val order13Ts = nowMs + 300_000L
        nowMs = order13Ts
        val rec13 = record(13, order13Ts, adcBase = 4.6f, tempC = 33.0f)
        assertTrue(sink.onRecord(rec13))
        assertEquals(2, historyBatches.size)
        assertEquals(13, sink.processedOrder())
        assertEquals(13, sink.persistedOrder())

        // Verify against fresh reference algorithm replayed strictly on 5-minute records 0..13
        val refAlg = FutanAlgorithm()
        var refMmol = 0f
        for (order in 0..12) {
            val r = record(order, 1_750_000_000_000L + order * 300_000L, adcBase = 4.2f)
            refMmol = refAlg.sequence(r.record.adc, r.record.temperatureC, 0.681f, 0.468f, order + 1, FutanAlgorithm.VENDOR_P)
        }
        refMmol = refAlg.sequence(rec13.record.adc, rec13.record.temperatureC, 0.681f, 0.468f, 14, FutanAlgorithm.VENDOR_P)
        assertEquals(refMmol * FutanPublish.MGDL_PER_MMOL, historyBatches.last().second, 1e-4f)
    }

    @Test
    fun intermediateEstimatesPersistToRoomAndFlowToChartStatsExportAndSurviveRestart(): Unit = runBlocking {
        FutanPersistence.clear(app)
        FutanPersistence.setSerialNumber(app, sn)
        FutanPersistence.setCalibration(app, 0.681f, 0.468f)
        FutanPersistence.setUpdateIntervalForSensor(app, sn, FutanUpdateInterval.SEC_15)

        // Start at an exact clock minute + 40s so authoritative records share a clock minute with
        // both following (+10s) and preceding (-30s, -15s, -2s) sub-minute estimates.
        val baseTs = 1_750_000_020_000L + 40_000L
        var nowMs = baseTs
        val repository = HistoryRepository(database)

        val sink = FutanAppSink(
            context = app,
            serial = sn,
            family = ManagedSensorUiFamily.FUTAN,
            publishLive = { _, _, _ -> },
            storeHistoryBatch = { sensorId, timestamps, values, raws ->
                HistorySyncAccess.storeSensorHistoryBatchBlocking(sensorId, timestamps, values, raws)
            },
            storeIntermediateReading = { ts, mgdl, sensorId ->
                runBlocking {
                    repository.storeSubMinuteReading(
                        timestamp = ts,
                        value = mgdl,
                        rawValue = 0f,
                        rate = 0f,
                        sensorSerial = sensorId,
                        source = GlucoseReadingSource.SENSOR_ESTIMATE,
                    )
                }
            },
            clockMs = { nowMs },
        )

        // Warm-up orders 0..11 + authoritative order 12 (live)
        for (order in 0..12) {
            nowMs = baseTs + order * 300_000L
            sink.onRecord(record(order, nowMs, adcBase = 4.2f))
        }
        val anchor12Ts = nowMs

        // Emit genuine 15s SUB_CURRENT polls on the 10s phase grid across the 5-minute window:
        // +10s (same minute as anchor12Ts!), +25s, +40s, +55s, ..., +280s, +295s, plus a near-boundary +298s
        val pollOffsetsSec = listOf(10, 25, 40, 55, 70, 85, 100, 115, 250, 265, 280, 298)
        for ((idx, offsetSec) in pollOffsetsSec.withIndex()) {
            assertTrue(
                "Expected accepted shadow estimate at +${offsetSec}s",
                sink.onCurrentSample(
                    FutanProtocol.FutanCurrentSample(12, 3, 88, 3320, 425 + idx * 2),
                    nowMs = anchor12Ts + offsetSec * 1_000L,
                ),
            )
        }

        // Duplicate poll within < 5s (at +27s, 2s after +25s) must deduplicate in Room without multiplying rows
        assertTrue(
            repository.storeSubMinuteReading(
                timestamp = anchor12Ts + 27_000L,
                value = 115f,
                rawValue = 0f,
                rate = 0f,
                sensorSerial = sn,
                source = GlucoseReadingSource.SENSOR_ESTIMATE,
            ),
        )

        // Attempt to write an estimate within < 5s of authoritative anchor12Ts must be rejected by Room
        assertFalse(
            repository.storeSubMinuteReading(
                timestamp = anchor12Ts + 3_000L,
                value = 99f,
                rawValue = 0f,
                rate = 0f,
                sensorSerial = sn,
                source = GlucoseReadingSource.SENSOR_ESTIMATE,
            ),
        )

        // Commit authoritative order 13 at anchor12Ts + 300s (same clock minute as +265s, +280s, +298s!).
        // +298s is within 2s (< 5s) -> superseded by authoritative order 13;
        // +265s (35s earlier) and +280s (20s earlier) -> preserved!
        val anchor13Ts = anchor12Ts + 300_000L
        nowMs = anchor13Ts
        assertTrue(sink.onRecord(record(13, anchor13Ts, adcBase = 4.5f)))

        // Backfill gap orders 14..15 as history (no SUB_CURRENT polls during disconnect) -> must NEVER invent
        // intermediate readings between order 13 and order 15.
        val anchor14Ts = anchor13Ts + 300_000L
        val anchor15Ts = anchor14Ts + 300_000L
        nowMs = anchor15Ts
        sink.onRecord(record(14, anchor14Ts, adcBase = 4.55f, isHistory = true))
        sink.onRecord(record(15, anchor15Ts, adcBase = 4.6f, isHistory = true))

        // 1. Verify normal dashboard chart consumer (`loadMergedWindow`) sees all distinct sub-minute
        // estimates + authoritative readings, with +298s superseded by anchor13Ts and +25s/+27s deduped.
        val chartWindow = repository.loadMergedWindow(sn, baseTs, anchor15Ts + 60_000L)
        val expectedTimestamps = listOf(
            anchor12Ts,
            anchor12Ts + 10_000L,
            anchor12Ts + 27_000L, // replaced +25s within <5s dedup window
            anchor12Ts + 40_000L,
            anchor12Ts + 55_000L,
            anchor12Ts + 70_000L,
            anchor12Ts + 85_000L,
            anchor12Ts + 100_000L,
            anchor12Ts + 115_000L,
            anchor12Ts + 250_000L,
            anchor12Ts + 265_000L,
            anchor12Ts + 280_000L,
            anchor13Ts, // superseded +298s
            anchor14Ts, // backfill only — zero invented intermediates
            anchor15Ts,
        )
        assertEquals(expectedTimestamps, chartWindow.map { it.timestamp })
        assertEquals(GlucoseReadingSource.SENSOR, chartWindow.first { it.timestamp == anchor12Ts }.source)
        assertEquals(GlucoseReadingSource.SENSOR_ESTIMATE, chartWindow.first { it.timestamp == anchor12Ts + 10_000L }.source)
        assertEquals(GlucoseReadingSource.SENSOR, chartWindow.first { it.timestamp == anchor13Ts }.source)

        // 2. Survives app restart: reset index and open a brand new HistoryRepository instance
        HistoryRepository.resetTimestampIndexForTests()
        val restartedRepo = HistoryRepository(database)
        val afterRestart = restartedRepo.loadMergedWindow(sn, baseTs, anchor15Ts + 60_000L)
        assertEquals(expectedTimestamps, afterRestart.map { it.timestamp })

        // 3. Statistics consumer (`getDisplayHistoryForStats` + `StatsAnalytics`) normalizes
        // sub-minute estimates to consistent 5-minute cadence so 15s polling cannot overweight
        // a fast-polled interval relative to 5m native backfill.
        val statsHistory = restartedRepo.getDisplayHistoryForStats(sn, baseTs)
        assertEquals(listOf(anchor12Ts, anchor13Ts, anchor14Ts, anchor15Ts), statsHistory.map { it.timestamp })
        assertEquals(300_000L, StatsAnalytics.estimateCadenceMillis(statsHistory))
        val coverage = StatsAnalytics.sensorCoverage(
            statsHistory,
            StatsDateRange(anchor12Ts, anchor15Ts + 300_000L),
        )
        assertEquals(100f, coverage.percent, 0.5f)
        // Meanwhile, an estimate-only slice (starting after anchor12Ts and ending before anchor13Ts)
        // still yields 1 representative estimate rather than being empty or 20x over-counted.
        val estimateOnlyStats = restartedRepo.getDisplayHistoryForStats(sn, anchor12Ts + 5_000L)
            .filter { it.timestamp < anchor13Ts }
        assertTrue("Estimate-only slice before next anchor should not over-count", estimateOnlyStats.size <= 1)

        // 4. CSV export consumer (`HistoryExporter.exportToCsv`) exports every authoritative + intermediate reading
        val csvFile = File(app.cacheDir, "futan-subminute-export-test.csv").apply { delete() }
        val exported = HistoryExporter.exportToCsv(
            context = app,
            uri = Uri.fromFile(csvFile),
            data = afterRestart,
            unit = "mg/dL",
            startMillis = baseTs,
            endMillis = anchor15Ts,
        )
        assertTrue("CSV export must succeed", exported)
        val csvLines = csvFile.readLines().filter { it.endsWith(",glucose") }
        assertEquals(expectedTimestamps.size, csvLines.size)
        assertEquals(expectedTimestamps, csvLines.map { it.substringBefore(',').toLong() })
        csvFile.delete()
    }

    private fun setFreezeDisplayedValues(enabled: Boolean) {
        app.getSharedPreferences("calibration_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("calibration_freeze_displayed_values", enabled)
            .commit()
        CalibrationManager.init(app)
    }

    @Test
    fun reactivePerSensorFlowsPreserveFifteenSecondEstimatesAndSourceProvenance(): Unit = runBlocking {
        setFreezeDisplayedValues(false)
        val repository = HistoryRepository(database)
        val minute0 = 1_750_000_020_000L
        val minute1 = minute0 + 60_000L

        assertTrue(
            repository.storeReadingsReplacingSensorBuckets(
                sn,
                listOf(
                    HistoryReading(
                        timestamp = minute0,
                        sensorSerial = sn,
                        value = 120f,
                        rawValue = 0f,
                        rate = 0f,
                        source = GlucoseReadingSource.SENSOR,
                    ),
                ),
                60_000L,
            ),
        )
        val estimatePoints = listOf(
            (minute0 + 15_000L) to 122f,
            (minute0 + 30_000L) to 124f,
            (minute0 + 45_000L) to 126f,
            (minute1) to 128f,
            (minute1 + 15_000L) to 130f,
            (minute1 + 30_000L) to 132f,
            (minute1 + 45_000L) to 134f,
        )
        estimatePoints.forEach { (ts, value) ->
            assertTrue(
                repository.storeSubMinuteReading(
                    timestamp = ts,
                    value = value,
                    rawValue = 0f,
                    rate = 0f,
                    sensorSerial = sn,
                    source = GlucoseReadingSource.SENSOR_ESTIMATE,
                ),
            )
        }

        val expectedTimestamps = listOf(minute0) + estimatePoints.map { it.first }
        val expectedSources = listOf(GlucoseReadingSource.SENSOR) +
            List(estimatePoints.size) { GlucoseReadingSource.SENSOR_ESTIMATE }

        val sensorFlow = repository.getHistoryFlowForSensor(sn, minute0 - 60_000L).first()
        val displaySensorFlow = repository.getHistoryFlowForDisplaySensor(sn, minute0 - 60_000L).first()

        assertEquals(expectedTimestamps, sensorFlow.map { it.timestamp })
        assertEquals(expectedSources, sensorFlow.map { it.source })
        assertEquals(expectedTimestamps, displaySensorFlow.map { it.timestamp })
        assertEquals(expectedSources, displaySensorFlow.map { it.source })
    }

    @Test
    fun displayFreezingPreservesDistinctSubMinuteEstimateValuesAndOnlySealsAuthoritativeReadings(): Unit = runBlocking {
        setFreezeDisplayedValues(true)
        try {
            val repository = HistoryRepository(database)
            val minute0 = ReadingDisplay.minuteOf(System.currentTimeMillis() - 4L * 60L * 60L * 1000L)
            val minute1 = minute0 + 60_000L

            // Authoritative reading + three sibling 15s estimates in minute0, plus sibling estimates in minute1.
            assertTrue(
                repository.storeReadingsReplacingSensorBuckets(
                    sn,
                    listOf(
                        HistoryReading(
                            timestamp = minute0 + 40_000L,
                            sensorSerial = sn,
                            value = 118f,
                            rawValue = 0f,
                            rate = 0f,
                            source = GlucoseReadingSource.SENSOR,
                        ),
                    ),
                    60_000L,
                ),
            )
            listOf(
                (minute0 + 10_000L) to 135f,
                (minute0 + 25_000L) to 138f,
                (minute0 + 55_000L) to 141f,
                (minute1 + 15_000L) to 144f,
                (minute1 + 30_000L) to 147f,
            ).forEach { (ts, value) ->
                assertTrue(
                    repository.storeSubMinuteReading(
                        timestamp = ts,
                        value = value,
                        rawValue = 0f,
                        rate = 0f,
                        sensorSerial = sn,
                        source = GlucoseReadingSource.SENSOR_ESTIMATE,
                    ),
                )
            }

            // Sealed ReadingDisplay exists for minute0 (well past seal grace window).
            database.readingDisplayDao().sealAll(
                listOf(
                    ReadingDisplay(
                        timestamp = minute0,
                        sensorSerial = sn,
                        displayMgdl = 124f,
                        viewMode = 0,
                        calibrationFingerprint = 1L,
                        recordedAt = minute0 + 60_000L,
                    ),
                ),
            )

            val queries = listOf(
                repository.getHistoryForDisplaySensor(sn, minute0 - 60_000L),
                repository.getHistoryFlowForDisplaySensor(sn, minute0 - 60_000L).first(),
                repository.getHistoryFlowForSensor(sn, minute0 - 60_000L).first(),
            )
            queries.forEach { points ->
                assertEquals(6, points.size)
                val auth = points.single { it.source == GlucoseReadingSource.SENSOR }
                assertEquals(124f, auth.sealedDisplayValue)
                val estimates = points.filter { it.source == GlucoseReadingSource.SENSOR_ESTIMATE }
                assertEquals(5, estimates.size)
                assertTrue(
                    "Minute-keyed ReadingDisplay must never attach to sibling SENSOR_ESTIMATE rows",
                    estimates.all { it.sealedDisplayValue == null },
                )

                val chartModel = HistoryChartModelBuilder.build(
                    inputs = listOf(
                        HistoryChartModelBuilder.SeriesInput(
                            sensorId = sn,
                            isPrimary = true,
                            viewMode = 0,
                            colorArgb = 0xFF00AAFF.toInt(),
                            points = points.map { it.toSharedGlucosePoint() },
                        ),
                    ),
                    ownership = MainSensorOwnership.NONE,
                    calibration = { _, _, _, _ -> null },
                )
                val drawn = chartModel.primary!!.runs.flatMap { it.points }
                assertEquals(listOf(135f, 138f, 124f, 141f, 144f, 147f), drawn.map { it.value })
                assertTrue(
                    "Estimates must not be reported as presentedMainValues to hijack minute-keyed ReadingDisplay",
                    chartModel.presentedMainValues(minute0, minute1 + 60_000L).isEmpty(),
                )
            }

            // Smoothing pipeline preserves source provenance.
            val smoothed = buildSmoothedConsumerHistory(
                queries.first(),
                evaluationSmoothingMinutes = 3,
                evaluationCollapseMinutes = 0,
            )
            assertEquals(
                queries.first().map { it.source },
                smoothed.map { it.source },
            )
        } finally {
            setFreezeDisplayedValues(false)
        }
    }

    @Test
    fun wearSync2RoundTripsWatchEstimatesToPhoneAndPreservesAuthoritativeOnHandoffEcho(): Unit = runBlocking {
        // The asynchronous Wear sink must not reuse another test's Room history key.
        val watchSerial = "CB000112750817"
        setFreezeDisplayedValues(false)
        val repository = HistoryRepository(database)
        val baseSec = (System.currentTimeMillis() / 60_000L - 10L) * 60L
        val baseMs = baseSec * 1000L

        // 1. Watch direct-connect chunk arrives on Phone: authoritative 5m row in main triples,
        //    three 15s sibling estimates in EST1 trailer.
        val watchChunk = WearSync2.encodeChunk(
            serial = watchSerial,
            triples = longArrayOf(baseSec, 1200L, 0L),
            offset = 0,
            count = 1,
            final = true,
            libre3Grid = 0L,
            includeSealedTrailer = false,
            freezeEnabled = false,
            sealedMgdl10 = null,
            sealedViewModes = null,
            estimates = listOf(
                WearSync2.EstimateWireEntry(baseSec + 15L, 1235, 0),
                WearSync2.EstimateWireEntry(baseSec + 30L, 1260, 0),
                WearSync2.EstimateWireEntry(baseSec + 45L, 1290, 0),
            ),
        )
        WearSync2.handleChunkNow(watchChunk, readsLocallyOverride = false, companionEnabledOverride = true)

        // Wait for async HistoryRepository writes to settle.
        var stored = emptyList<HistoryReading>()
        repeat(40) {
            stored = database.historyDao().getReadingsSinceForSensor(watchSerial, baseMs - 60_000L)
            if (stored.size >= 4) return@repeat
            delay(25L)
        }
        assertEquals(
            listOf(baseMs, baseMs + 15_000L, baseMs + 30_000L, baseMs + 45_000L),
            stored.map { it.timestamp },
        )
        assertEquals(GlucoseReadingSource.SENSOR, stored[0].source)
        assertEquals(120f, stored[0].value, 0.01f)
        assertEquals(
            listOf(
                GlucoseReadingSource.SENSOR_ESTIMATE,
                GlucoseReadingSource.SENSOR_ESTIMATE,
                GlucoseReadingSource.SENSOR_ESTIMATE,
            ),
            stored.drop(1).map { it.source },
        )

        // 2. Estimate-only watch chunk (count=0, EST1 only) also lands in Phone Room as SENSOR_ESTIMATE,
        //    while an estimate colliding within <5s of authoritative baseMs is rejected and never overwrites it.
        val echoChunk = WearSync2.encodeChunk(
            serial = watchSerial,
            triples = LongArray(0),
            offset = 0,
            count = 0,
            final = true,
            libre3Grid = 0L,
            includeSealedTrailer = false,
            freezeEnabled = false,
            sealedMgdl10 = null,
            sealedViewModes = null,
            estimates = listOf(
                WearSync2.EstimateWireEntry(baseSec + 2L, 880, 0), // collides within <5s of authoritative baseSec
                WearSync2.EstimateWireEntry(baseSec + 60L, 1320, 0), // valid new estimate
            ),
        )
        WearSync2.handleChunkNow(echoChunk, readsLocallyOverride = false, companionEnabledOverride = true)

        repeat(40) {
            stored = database.historyDao().getReadingsSinceForSensor(watchSerial, baseMs - 60_000L)
            if (stored.any { it.timestamp == baseMs + 60_000L }) return@repeat
            delay(25L)
        }
        assertEquals(
            listOf(baseMs, baseMs + 15_000L, baseMs + 30_000L, baseMs + 45_000L, baseMs + 60_000L),
            stored.map { it.timestamp },
        )
        assertEquals(GlucoseReadingSource.SENSOR, stored.first { it.timestamp == baseMs }.source)
        assertEquals(120f, stored.first { it.timestamp == baseMs }.value, 0.01f)
        assertEquals(GlucoseReadingSource.SENSOR_ESTIMATE, stored.last().source)

        // 3. Authoritative backfill arriving later supersedes <5s estimate while keeping sibling estimates.
        assertTrue(
            repository.storeReadingsReplacingSensorBuckets(
                watchSerial,
                listOf(
                    HistoryReading(
                        timestamp = baseMs + 62_000L,
                        sensorSerial = watchSerial,
                        value = 135f,
                        rawValue = 0f,
                        rate = 0f,
                        source = GlucoseReadingSource.SENSOR,
                    ),
                ),
                60_000L,
            ),
        )
        val afterBackfill = repository.getHistoryFlowForDisplaySensor(watchSerial, baseMs - 60_000L).first()
        assertEquals(
            listOf(baseMs, baseMs + 15_000L, baseMs + 30_000L, baseMs + 45_000L, baseMs + 62_000L),
            afterBackfill.map { it.timestamp },
        )
        assertEquals(GlucoseReadingSource.SENSOR, afterBackfill.last().source)
        assertEquals(135f, afterBackfill.last().value, 0.01f)
    }

    @Test
    fun cloneRecoveryOmitsEstimatesOnExportAndPreservesProvenanceOnImport(): Unit = runBlocking {
        val repository = HistoryRepository(database)
        val store = CloneGlucoseRecoveryStore(database)
        val baseMs = 1_750_000_020_000L

        assertTrue(
            repository.storeReadingsReplacingSensorBuckets(
                sn,
                listOf(
                    HistoryReading(
                        timestamp = baseMs,
                        sensorSerial = sn,
                        value = 120f,
                        rawValue = 0f,
                        rate = 0f,
                        source = GlucoseReadingSource.SENSOR,
                    ),
                ),
                60_000L,
            ),
        )
        assertTrue(
            repository.storeSubMinuteReading(
                timestamp = baseMs + 15_000L,
                value = 125f,
                rawValue = 0f,
                rate = 0f,
                sensorSerial = sn,
                source = GlucoseReadingSource.SENSOR_ESTIMATE,
            ),
        )

        // 1. Export omits SENSOR_ESTIMATE so older Clone peers cannot relabel estimates as authoritative.
        val exportedFile = File(app.cacheDir, "clone-recovery-export-test.bin").apply { delete() }
        try {
            val manifest = store.createGlucosePackage(
                file = exportedFile,
                direction = CloneRecoveryDirection.SEND_TO_RECEIVER,
                mode = CloneRecoveryMode.ONLY_MISSING,
            )
            assertEquals(1L, manifest.recordCounts[CloneGlucoseRecoveryRecords.READING])
        } finally {
            exportedFile.delete()
        }

        // 2. Defensively importing a package containing SENSOR_ESTIMATE rows preserves SENSOR_ESTIMATE
        //    and refuses to place an estimate within <5s of an existing authoritative reading.
        val craftedFile = File(app.cacheDir, "clone-recovery-import-test.bin").apply { delete() }
        try {
            val stats = CloneRecoveryPackageIO.write(
                file = craftedFile,
                declaredRecordTypes = CloneGlucoseRecoveryRecords.recordTypes,
            ) { sink ->
                sink.write(
                    CloneGlucoseRecoveryRecords.READING,
                    CloneGlucoseRecoveryRecords.encode(
                        HistoryReading(
                            timestamp = baseMs + 2_000L,
                            sensorSerial = sn,
                            value = 88f,
                            rawValue = 0f,
                            rate = 0f,
                            source = GlucoseReadingSource.SENSOR_ESTIMATE,
                        ),
                    ),
                )
                sink.write(
                    CloneGlucoseRecoveryRecords.READING,
                    CloneGlucoseRecoveryRecords.encode(
                        HistoryReading(
                            timestamp = baseMs + 45_000L,
                            sensorSerial = sn,
                            value = 133f,
                            rawValue = 0f,
                            rate = 0f,
                            source = GlucoseReadingSource.SENSOR_ESTIMATE,
                        ),
                    ),
                )
            }
            val manifest = tk.glucodata.CloneRecoveryManifest(
                protocolVersion = tk.glucodata.CloneHistoryRecoveryProtocol.PROTOCOL_VERSION,
                jobId = tk.glucodata.CloneHistoryRecoveryProtocol.newJobId(),
                direction = CloneRecoveryDirection.SEND_TO_RECEIVER,
                mode = CloneRecoveryMode.ONLY_MISSING,
                categories = tk.glucodata.CloneRecoveryCategories.GLUCOSE,
                compressedBytes = stats.compressedBytes,
                uncompressedBytes = stats.uncompressedBytes,
                recordCounts = stats.recordCounts,
                sha256 = stats.sha256,
            )
            store.importGlucosePackage(craftedFile, manifest, GlucoseReadingSource.CLONE_LOCAL_ICE)
            val afterImport = database.historyDao().getReadingsSinceForSensor(sn, baseMs - 60_000L)
            assertEquals(listOf(baseMs, baseMs + 15_000L, baseMs + 45_000L), afterImport.map { it.timestamp })
            assertEquals(GlucoseReadingSource.SENSOR, afterImport[0].source)
            assertEquals(120f, afterImport[0].value, 0.01f)
            assertEquals(GlucoseReadingSource.SENSOR_ESTIMATE, afterImport[1].source)
            assertEquals(GlucoseReadingSource.SENSOR_ESTIMATE, afterImport[2].source)
            assertEquals(133f, afterImport[2].value, 0.01f)
            assertNull(afterImport.firstOrNull { it.timestamp == baseMs + 2_000L })
        } finally {
            craftedFile.delete()
        }
    }

    @Test
    fun mirroredPhoneDisplaysWatchEstimateButMeasuresAndExchangesOnlyAuthoritativeReadings(): Unit = runBlocking {
        // The asynchronous Wear sink must not reuse another test's Room history key.
        val watchSerial = "CB000212750817"
        setFreezeDisplayedValues(false)
        val repository = HistoryRepository(database)
        val nowSec = System.currentTimeMillis() / 1000L
        val authSec = nowSec - 180L
        val estSec = nowSec - 20L
        val authMs = authSec * 1000L
        val estMs = estSec * 1000L

        // Watch syncs an authoritative 5m reading (3m ago) and a fresh EST1 estimate (20s ago) to Phone.
        val chunk = WearSync2.encodeChunk(
            serial = watchSerial,
            triples = longArrayOf(authSec, 1200L, 0L),
            offset = 0,
            count = 1,
            final = true,
            libre3Grid = 0L,
            includeSealedTrailer = false,
            freezeEnabled = false,
            sealedMgdl10 = null,
            sealedViewModes = null,
            estimates = listOf(WearSync2.EstimateWireEntry(estSec, 1380, 0)),
        )
        val exchanged = mutableListOf<Pair<Long, Float>>()
        WearSync2.handleChunkNow(chunk, readsLocallyOverride = false, companionEnabledOverride = true,
            emitAuthoritativeExchange = { _, time, value -> exchanged += time to value })
        assertEquals(listOf(authMs to 120f), exchanged)

        repeat(40) {
            val rows = database.historyDao().getReadingsSinceForSensor(watchSerial, authMs - 60_000L)
            if (rows.size >= 2) return@repeat
            delay(25L)
        }

        // A fresh cache lookup must not open Room; the display resolver already loads history.
        assertFalse(CurrentGlucoseSource.getFresh(15 * 60_000L, watchSerial)?.source ==
            GlucoseReadingSource.SENSOR_ESTIMATE)

        // Shared CurrentDisplaySource.resolveCurrent surfaces the fresh mirrored estimate.
        val resolved = CurrentDisplaySource.resolveCurrent(15 * 60_000L, watchSerial)
        assertNotNull(resolved)
        assertEquals(estMs, resolved!!.timeMillis)
        assertEquals(138.0f, resolved.primaryValue, 0.01f)
        assertEquals(GlucoseReadingSource.SENSOR_ESTIMATE, resolved.source)

        // Calibration anchoring (resolveCurrentMeasured) excludes estimates and stays on authoritative reading.
        val measured = CurrentDisplaySource.resolveCurrentMeasured(15 * 60_000L, watchSerial)
        assertNotNull(measured)
        assertEquals(authMs, measured!!.timeMillis)
        assertEquals(120.0f, measured.primaryValue, 0.01f)
        assertFalse(measured.source == GlucoseReadingSource.SENSOR_ESTIMATE)

        // A timer replay must never advance alerts or forward the presentation-only estimate.
        val alert = requireNotNull(CurrentDisplaySource.resolveCurrentForAlerts(15 * 60_000L, watchSerial))
        assertEquals(authMs, alert.timeMillis)
        assertEquals(120f, alert.primaryValue, 0.01f)
        assertFalse(alert.source == GlucoseReadingSource.SENSOR_ESTIMATE)

        val exchangeSnapshot = requireNotNull(CurrentDisplaySource.resolveCurrentForExchange(15 * 60_000L, watchSerial))
        assertEquals(authMs, exchangeSnapshot.timeMillis)
        val exchange = requireNotNull(CurrentDisplaySource.resolveExchangeReading(watchSerial))
        assertEquals(authMs, exchange.snapshot.timeMillis)
        assertEquals(120f, exchange.snapshot.primaryValue, 0.01f)
        assertTrue(exchange.measuredPoints.none { it.source == GlucoseReadingSource.SENSOR_ESTIMATE })
        assertTrue(exchange.points.none { it.source == GlucoseReadingSource.SENSOR_ESTIMATE })

        // Once a newer authoritative reading arrives, authoritative takes precedence over the estimate.
        val newerAuthMs = (nowSec - 5L) * 1000L
        assertTrue(
            repository.storeReadingsReplacingSensorBuckets(
                watchSerial,
                listOf(
                    HistoryReading(
                        timestamp = newerAuthMs,
                        sensorSerial = watchSerial,
                        value = 145f,
                        rawValue = 0f,
                        rate = 0f,
                        source = GlucoseReadingSource.SENSOR,
                    ),
                ),
                60_000L,
            ),
        )
        val afterNewerAuth = CurrentDisplaySource.resolveCurrent(15 * 60_000L, watchSerial)
        assertNotNull(afterNewerAuth)
        assertEquals(newerAuthMs, afterNewerAuth!!.timeMillis)
        assertEquals(145.0f, afterNewerAuth.primaryValue, 0.01f)
        assertFalse(afterNewerAuth.source == GlucoseReadingSource.SENSOR_ESTIMATE)
    }

    @Test
    fun wearEstimateOnlyChunkNeverEmitsAndNegativeCountsNeverIngest(): Unit = runBlocking {
        val serial = "CB001212750817"
        val timeSec = System.currentTimeMillis() / 1000L - 30L
        fun estimateChunk(at: Long) = WearSync2.encodeChunk(
            serial, LongArray(0), 0, 0, true, 0L,
            includeSealedTrailer = false, freezeEnabled = false,
            sealedMgdl10 = null, sealedViewModes = null,
            estimates = listOf(WearSync2.EstimateWireEntry(at, 1380, 0)),
        )
        val exchanged = mutableListOf<Long>()
        fun ingest(data: ByteArray) {
            WearSync2.handleChunkNow(data, readsLocallyOverride = false, companionEnabledOverride = true,
                emitAuthoritativeExchange = { _, time, _ -> exchanged += time })
        }
        // Count is the signed short after version + flags. Zero remains valid for EST1.
        val rejectedEstimate = estimateChunk(timeSec + 10L)
        val serialEnd = 5 + (rejectedEstimate[4].toInt() and 0xff)
        // Pad the packet so an unsigned interpretation would reach a valid EST1 trailer.
        val negativeCount = rejectedEstimate.copyOfRange(0, serialEnd) +
            ByteArray(32_768 * 16) + rejectedEstimate.copyOfRange(serialEnd, rejectedEstimate.size)
        java.nio.ByteBuffer.wrap(negativeCount).putShort(2, Short.MIN_VALUE)
        ingest(negativeCount)
        ingest(estimateChunk(timeSec))
        assertTrue(exchanged.isEmpty())
        val row = withTimeout(3_000L) {
            var stored = database.historyDao().getReadingsSinceForSensor(serial, timeSec * 1000L)
            while (stored.isEmpty()) {
                delay(25L)
                stored = database.historyDao().getReadingsSinceForSensor(serial, timeSec * 1000L)
            }
            stored.single()
        }
        assertEquals(timeSec * 1000L, row.timestamp)
        assertEquals(GlucoseReadingSource.SENSOR_ESTIMATE, row.source)
        assertNull(CurrentDisplaySource.resolveCurrentForAlerts(15 * 60_000L, serial))
        assertNull(CurrentDisplaySource.resolveCurrentForExchange(15 * 60_000L, serial))
        assertNull(CurrentDisplaySource.resolveExchangeReading(serial))
    }

    @Test
    fun nonFutanFreshResolutionDoesNotOpenRoomForEstimates(): Unit = runBlocking {
        val serial = "3MH0000ABC"
        val now = System.currentTimeMillis() / 1000L * 1000L
        database.historyDao().insertAll(listOf(
            HistoryReading(timestamp = now, sensorSerial = serial, value = 123f, rawValue = 120f, rate = 0f),
        ))
        var loads = 0
        HistoryRepositoryAccess.register(object : HistoryRepositoryBridge by MobileHistoryRepositoryBridge {
            override fun getHistoryForNotificationForSensor(
                sensorSerial: String,
                startTimeMs: Long,
                isMmol: Boolean,
            ): List<tk.glucodata.GlucosePoint> {
                loads++
                return MobileHistoryRepositoryBridge.getHistoryForNotificationForSensor(sensorSerial, startTimeMs, isMmol)
            }
        })
        CurrentGlucoseSource.getFresh(15 * 60_000L, serial)
        assertEquals(0, loads)
        val displayed = requireNotNull(CurrentDisplaySource.resolveCurrent(15 * 60_000L, serial))
        assertEquals(now, displayed.timeMillis)
        assertEquals(1, loads)
        assertFalse(displayed.source == GlucoseReadingSource.SENSOR_ESTIMATE)
    }

    @Test
    fun futanCredentialBearingSerialsAreConsistentlyAliasedAcrossExportsIncludingRetiredSensors(): Unit = runBlocking {
        val activeFutan = "26100AD6517F07"
        val retiredFutan = "CB123412750817"
        val ordinaryLibre = "3MH0000ABC"
        val activeAlias = FutanLogRedaction.exportAlias(activeFutan)
        val retiredAlias = FutanLogRedaction.exportAlias(retiredFutan)
        assertFalse(activeAlias == retiredAlias)

        // Only activeFutan is persisted in FutanPersistence; retiredFutan is already retired/absent.
        FutanPersistence.clear(app)
        FutanPersistence.setSerialNumber(app, activeFutan)
        CalibrationDatabase.getInstance(app).calibrationDao().deleteAll()
        database.journalDao().deleteAllEntries()

        val nowMs = System.currentTimeMillis()
        val graceMs = maxOf(ReadingDisplay.sealGraceMs(), 24L * 3_600_000L)
        val tRetired = (nowMs - graceMs - 3 * 3_600_000L) / 60_000L * 60_000L
        val tActive = (nowMs - graceMs - 2 * 3_600_000L) / 60_000L * 60_000L
        val tLibre = (nowMs - graceMs - 3_600_000L) / 60_000L * 60_000L

        database.historyDao().insertAll(
            listOf(
                HistoryReading(timestamp = tRetired, sensorSerial = retiredFutan, value = 112f, rawValue = 112f, rate = 0f),
                HistoryReading(timestamp = tActive, sensorSerial = activeFutan, value = 126f, rawValue = 126f, rate = 0f),
                HistoryReading(timestamp = tLibre, sensorSerial = ordinaryLibre, value = 134f, rawValue = 134f, rate = 0f),
            ),
        )
        database.readingDisplayDao().sealAll(
            listOf(
                ReadingDisplay(timestamp = tRetired, sensorSerial = retiredFutan, displayMgdl = 112f, viewMode = 0, calibrationFingerprint = 0L, recordedAt = tRetired),
                ReadingDisplay(timestamp = tActive, sensorSerial = activeFutan, displayMgdl = 126f, viewMode = 0, calibrationFingerprint = 0L, recordedAt = tActive),
                ReadingDisplay(timestamp = tLibre, sensorSerial = ordinaryLibre, displayMgdl = 134f, viewMode = 0, calibrationFingerprint = 0L, recordedAt = tLibre),
            ),
        )
        database.historyDao().insertDeletedReadings(
            listOf(
                DeletedHistoryReading(timestamp = tRetired - 300_000L, sensorSerial = retiredFutan, deletedAt = tRetired),
                DeletedHistoryReading(timestamp = tActive - 300_000L, sensorSerial = activeFutan, deletedAt = tActive),
            ),
        )
        database.journalDao().upsertEntries(
            listOf(
                JournalEntryEntity(
                    id = 1L,
                    timestamp = tRetired,
                    sensorSerial = retiredFutan,
                    entryType = "note",
                    title = "Retired Futan check",
                    note = null,
                    amount = null,
                    glucoseValueMgDl = null,
                    durationMinutes = null,
                    intensity = null,
                    insulinPresetId = null,
                    source = "manual",
                    sourceRecordId = null,
                    createdAt = tRetired,
                    updatedAt = tRetired,
                ),
                JournalEntryEntity(
                    id = 2L,
                    timestamp = tActive,
                    sensorSerial = activeFutan,
                    entryType = "note",
                    title = "Active Futan check",
                    note = null,
                    amount = null,
                    glucoseValueMgDl = null,
                    durationMinutes = null,
                    intensity = null,
                    insulinPresetId = null,
                    source = "manual",
                    sourceRecordId = null,
                    createdAt = tActive,
                    updatedAt = tActive,
                ),
                JournalEntryEntity(
                    id = 3L,
                    timestamp = tLibre,
                    sensorSerial = ordinaryLibre,
                    entryType = "note",
                    title = "Libre check",
                    note = null,
                    amount = null,
                    glucoseValueMgDl = null,
                    durationMinutes = null,
                    intensity = null,
                    insulinPresetId = null,
                    source = "manual",
                    sourceRecordId = null,
                    createdAt = tLibre,
                    updatedAt = tLibre,
                ),
            ),
        )
        CalibrationManager.init(app)
        CalibrationManager.setEnabledForMode(isRawMode = false, enabled = false, sensorIdOverride = retiredFutan)
        CalibrationManager.setEnabledForMode(isRawMode = false, enabled = true, sensorIdOverride = activeFutan)
        CalibrationDatabase.getInstance(app).calibrationDao().insertAll(
            listOf(
                CalibrationEntity(
                    timestamp = tRetired,
                    sensorId = retiredFutan,
                    sensorValue = 112f,
                    sensorValueRaw = 112f,
                    sensorValueStock = 112f,
                    valueUnit = 0,
                    userValue = 115f,
                    isEnabled = true,
                    isRawMode = false,
                ),
                CalibrationEntity(
                    timestamp = tActive,
                    sensorId = activeFutan,
                    sensorValue = 126f,
                    sensorValueRaw = 126f,
                    sensorValueStock = 126f,
                    valueUnit = 0,
                    userValue = 124f,
                    isEnabled = true,
                    isRawMode = false,
                ),
                CalibrationEntity(
                    timestamp = tLibre,
                    sensorId = ordinaryLibre,
                    sensorValue = 134f,
                    sensorValueRaw = 134f,
                    sensorValueStock = 134f,
                    valueUnit = 0,
                    userValue = 136f,
                    isEnabled = true,
                    isRawMode = false,
                ),
            ),
        )

        val points = listOf(
            tk.glucodata.ui.GlucosePoint(value = 112f, time = "10:00", timestamp = tRetired, rawValue = 112f, sensorSerial = retiredFutan),
            tk.glucodata.ui.GlucosePoint(value = 126f, time = "10:30", timestamp = tActive, rawValue = 126f, sensorSerial = activeFutan),
            tk.glucodata.ui.GlucosePoint(value = 134f, time = "10:45", timestamp = tLibre, rawValue = 134f, sensorSerial = ordinaryLibre),
        )

        // 1. CSV export
        val csvFile = File(app.cacheDir, "futan-export-alias.csv").apply { delete() }
        assertTrue(HistoryExporter.exportToCsv(app, Uri.fromFile(csvFile), points, "mg/dL"))
        val csvText = csvFile.readText()
        csvFile.delete()
        assertFalse("Active Futan serial must not leak into CSV", csvText.contains(activeFutan, ignoreCase = true))
        assertFalse("Active Futan key prefix must not leak into CSV", csvText.contains(activeFutan.take(10), ignoreCase = true))
        assertFalse("Retired Futan serial must not leak into CSV", csvText.contains(retiredFutan, ignoreCase = true))
        assertFalse("Retired Futan key prefix must not leak into CSV", csvText.contains(retiredFutan.take(10), ignoreCase = true))
        assertTrue("Active Futan alias must appear in CSV", csvText.contains(activeAlias))
        assertTrue("Retired Futan alias must appear in CSV", csvText.contains(retiredAlias))
        assertTrue("Non-Futan Libre serial must remain untouched in CSV", csvText.contains(ordinaryLibre))

        // 2. Readable text export
        val txtFile = File(app.cacheDir, "futan-export-alias.txt").apply { delete() }
        assertTrue(HistoryExporter.exportReadableToFile(app, txtFile, points, "mg/dL"))
        val txtText = txtFile.readText()
        txtFile.delete()
        assertFalse(txtText.contains(activeFutan, ignoreCase = true))
        assertFalse(txtText.contains(retiredFutan, ignoreCase = true))
        assertTrue(txtText.contains("[$activeAlias]"))
        assertTrue(txtText.contains("[$retiredAlias]"))
        assertTrue(txtText.contains("[$ordinaryLibre]"))

        // 3. JSON ExportPackage backup (history + display + deleted + journal + calibrations + enablement)
        val pkgFile = File(app.cacheDir, "futan-export-package.json").apply { delete() }
        val pkgResult = ExportPackageExporter.exportToUri(
            app,
            Uri.fromFile(pkgFile),
            ExportPackageExporter.ExportRequest(
                includeSettings = false,
                includeHistory = true,
                includeCalibrations = true,
                historyDays = null,
                compression = ExportCompression.NONE,
            ),
        )
        assertTrue("Export package should succeed: $pkgResult", pkgResult.isSuccess)
        val pkgText = pkgFile.readText()
        assertFalse("Active Futan serial must not leak into JSON backup", pkgText.contains(activeFutan, ignoreCase = true))
        assertFalse("Active Futan key prefix must not leak into JSON backup", pkgText.contains(activeFutan.take(10), ignoreCase = true))
        assertFalse("Retired Futan serial must not leak into JSON backup", pkgText.contains(retiredFutan, ignoreCase = true))
        assertFalse("Retired Futan key prefix must not leak into JSON backup", pkgText.contains(retiredFutan.take(10), ignoreCase = true))

        val pkgJson = JSONObject(pkgText)
        val historyObj = pkgJson.getJSONObject("history")
        val readingSerials = (0 until historyObj.getJSONArray("readings").length()).map {
            historyObj.getJSONArray("readings").getJSONObject(it).getString("sensorSerial")
        }.toSet()
        assertEquals(setOf(retiredAlias, activeAlias, ordinaryLibre), readingSerials)

        val sealedReadingSerials = (0 until historyObj.getJSONArray("readings").length()).map {
            historyObj.getJSONArray("readings").getJSONObject(it).getString("sealedSensorSerial")
        }.toSet()
        assertEquals(setOf(retiredAlias, activeAlias, ordinaryLibre), sealedReadingSerials)

        val displaySerials = historyObj.getJSONObject("readingDisplay").getJSONArray("sensorSerials").let { arr ->
            (0 until arr.length()).map { arr.getString(it) }.toSet()
        }
        assertEquals(setOf(retiredAlias, activeAlias, ordinaryLibre), displaySerials)

        val deletedSerials = historyObj.getJSONArray("deletedReadings").let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it).getString("sensorSerial") }.toSet()
        }
        assertEquals(setOf(retiredAlias, activeAlias), deletedSerials)

        val journalSerials = historyObj.getJSONArray("journalEntries").let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it).getString("sensorSerial") }.toSet()
        }
        assertEquals(setOf(retiredAlias, activeAlias, ordinaryLibre), journalSerials)

        val calObj = pkgJson.getJSONObject("calibrations")
        val calSensorIds = calObj.getJSONArray("calibrations").let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it).getString("sensorId") }.toSet()
        }
        assertEquals(setOf(retiredAlias, activeAlias, ordinaryLibre), calSensorIds)
        val enablementIds = calObj.getJSONArray("sensorEnablement").let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it).getString("sensorId") }.toSet()
        }
        assertTrue(retiredAlias in enablementIds)
        assertFalse(retiredFutan in enablementIds)
        assertFalse(activeFutan in enablementIds)

        // 4. Settings journal backup also aliases Futan serials
        val settingsPayload = SettingsExporter.buildExportPayload(app, includeJournalData = true)
        val settingsJournalStr = settingsPayload.getJSONObject("journalData").toString()
        assertFalse(settingsJournalStr.contains(activeFutan, ignoreCase = true))
        assertFalse(settingsJournalStr.contains(retiredFutan, ignoreCase = true))
        assertTrue(settingsJournalStr.contains(activeAlias))
        assertTrue(settingsJournalStr.contains(retiredAlias))
        assertTrue(settingsJournalStr.contains(ordinaryLibre))

        // Internal Room sensor identities must remain untouched.
        assertEquals(
            setOf(retiredFutan, activeFutan, ordinaryLibre),
            database.historyDao().getReadingsSince(0L).map { it.sensorSerial }.toSet(),
        )

        // 5. Restoring the credential-free backup onto a fresh device preserves history queries,
        //    deletion tombstones, calibration matching, and sensor enablement for the physical serial.
        database.historyDao().deleteAllReadings()
        database.historyDao().deleteAllDeletedReadings()
        CalibrationDatabase.getInstance(app).calibrationDao().deleteAll()
        CalibrationManager.setEnabledForMode(isRawMode = false, enabled = true, sensorIdOverride = retiredFutan)
        CalibrationManager.setEnabledForMode(isRawMode = false, enabled = true, sensorIdOverride = activeFutan)
        CalibrationManager.loadCalibrations()
        val importResult = ExportPackageExporter.importFromJson(app, Uri.fromFile(pkgFile))
        pkgFile.delete()
        assertTrue("Backup restore must succeed: $importResult", importResult.isSuccess)

        // Restored history readings stored under the export alias remain visible under the physical serial.
        val repo = HistoryRepository(database)
        val restoredHistory = repo.loadMergedWindow(activeFutan, tActive - 600_000L, tActive + 600_000L)
        assertEquals(listOf(tActive), restoredHistory.map { it.timestamp })
        assertEquals(126f, restoredHistory.single().value, 0.01f)

        // Restored deletion tombstones stored under the export alias block replay resurrection under the physical serial.
        val deletedActiveTs = tActive - 300_000L
        repo.storeReading(deletedActiveTs, 118f, 118f, 0f, activeFutan)
        repo.storeReadings(
            listOf(HistoryReading(timestamp = deletedActiveTs, sensorSerial = activeFutan, value = 118f, rawValue = 118f, rate = 0f)),
        )
        assertFalse(
            "storeReadingsReplacingSensorBuckets must skip tombstoned bucket under restored alias",
            repo.storeReadingsReplacingSensorBuckets(
                activeFutan,
                listOf(HistoryReading(timestamp = deletedActiveTs, sensorSerial = activeFutan, value = 118f, rawValue = 118f, rate = 0f)),
                60_000L,
            ),
        )
        val afterReplay = repo.loadMergedWindow(activeFutan, deletedActiveTs - 60_000L, tActive + 60_000L)
        assertFalse(
            "Deleted timestamp must never be resurrected by replay",
            afterReplay.any { it.timestamp == deletedActiveTs },
        )

        assertTrue(SensorIdentity.sharesCalibrations(activeAlias, activeFutan))
        assertTrue(SensorIdentity.sharesCalibrations(retiredAlias, retiredFutan))
        assertFalse(SensorIdentity.sharesCalibrations(activeAlias, retiredFutan))

        val restoredActiveCals = CalibrationManager.getVisibleCalibrations(
            isRawMode = false,
            sensorIdOverride = activeFutan,
        )
        assertEquals(1, restoredActiveCals.size)
        assertEquals(124f, restoredActiveCals.single().userValue, 0.01f)
        assertFalse(
            "Restored disabled state for retired Futan must still apply to the physical serial",
            CalibrationManager.isEnabledForMode(isRawMode = false, sensorIdOverride = retiredFutan),
        )
        assertTrue(
            "Restored enabled state for active Futan must still apply to the physical serial",
            CalibrationManager.isEnabledForMode(isRawMode = false, sensorIdOverride = activeFutan),
        )
        CalibrationManager.setEnabledForMode(isRawMode = false, enabled = true, sensorIdOverride = retiredFutan)
        assertTrue(
            "Re-enabling via physical serial must clear the restored aliased disabled entry",
            CalibrationManager.isEnabledForMode(isRawMode = false, sensorIdOverride = retiredFutan),
        )
    }

    @Test
    fun futanBleManagerRecoversAfterFiveSilentTimeoutsPreservesTerminalRejectionAndClearsAuthenticatingStatus() {
        val sensorId = "26100AD6517F07"
        val mac = "C0:51:D6:0A:10:26"
        FutanPersistence.clear(app)
        FutanPersistence.setSerialNumber(app, sensorId)
        FutanPersistence.setLastBtAddress(app, mac)

        var virtualNowMs = 1_000_000L
        val manager = FutanBleManager(sensorId, 0L)
        try {
            manager.clockMs = { virtualNowMs }
            manager.mActiveDeviceAddress = mac
            manager.mActiveBluetoothDevice = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(mac)

            val onTimeoutMethod = FutanBleManager::class.java.getDeclaredMethod("onConnectionAttemptTimeout").apply {
                isAccessible = true
            }
            val executeMethod = FutanBleManager::class.java.getDeclaredMethod("execute", List::class.java).apply {
                isAccessible = true
            }
            val statusField = FutanBleManager::class.java.getDeclaredField("connectionStatus").apply {
                isAccessible = true
            }

            // 1. Reproduce 5 consecutive silent connect timeouts (matching physical trace 358e727d).
            repeat(4) { attempt ->
                onTimeoutMethod.invoke(manager)
                assertTrue("Attempt ${attempt + 1} within burst must allow retry", manager.connectDevice(60_000L))
                manager.disconnect()
            }
            // 5th silent timeout exhausts burst #1 -> enters 30s cooldown (blocks tight-loop immediate retry).
            onTimeoutMethod.invoke(manager)
            assertFalse("Immediate retry inside cooldown must be held back", manager.connectDevice(60_000L))

            virtualNowMs += FutanBleManager.INITIAL_COOLDOWN_MS - 1L
            assertFalse("Still inside 30s cooldown", manager.connectDevice(60_000L))

            // Once cooldown expires, sensor availability recovers AUTOMATICALLY without manual softReconnect().
            virtualNowMs += 1L
            assertTrue("Must automatically start a fresh retry burst after cooldown", manager.connectDevice(60_000L))
            manager.disconnect()

            // 2. Second exhausted burst escalates cooldown to 60s; loss-of-signal reconnect() restarts burst cleanly.
            repeat(FutanBleManager.MAX_FAILED_ATTEMPTS) { onTimeoutMethod.invoke(manager) }
            virtualNowMs += FutanBleManager.INITIAL_COOLDOWN_MS + 1_000L
            assertFalse("Burst #2 cooldown is 60s, so 31s is still cooling down", manager.connectDevice(60_000L))

            // Loss-of-signal alarm recovery restarts burst immediately even while in 60s cooldown.
            val lossRecoveryNow = System.currentTimeMillis() + 300_000L
            assertTrue("Loss-of-signal reconnect must restart burst", manager.reconnect(lossRecoveryNow))
            manager.disconnect()

            // 3. BLE scan rediscovery also restarts a cooled-down burst immediately.
            repeat(FutanBleManager.MAX_FAILED_ATTEMPTS) { onTimeoutMethod.invoke(manager) }
            assertFalse(manager.connectDevice(60_000L))
            val scanResult = ScanResult(
                BluetoothAdapter.getDefaultAdapter().getRemoteDevice(mac),
                null,
                -68,
                0L,
            )
            manager.onScanResult(scanResult)
            assertTrue("BLE scan rediscovery must allow immediate reconnect", manager.connectDevice(60_000L))
            manager.disconnect()

            // 4. Pause/stop and terminal rejections MUST still block automatic reconnects and rediscovery.
            manager.setPause(true)
            assertFalse(manager.connectDevice(60_000L))
            manager.onScanResult(scanResult)
            assertFalse(manager.connectDevice(60_000L))
            manager.setPause(false)

            manager.softDisconnect()
            assertFalse(manager.connectDevice(60_000L))
            manager.onScanResult(scanResult)
            assertFalse(manager.connectDevice(60_000L))
            manager.softReconnect()
            manager.disconnect()

            executeMethod.invoke(manager, listOf(FutanSession.Action.AuthRejected))
            assertTrue(manager.isAuthRejected())
            assertFalse("authRejected must permanently block automatic reconnect", manager.connectDevice(60_000L))
            manager.onScanResult(scanResult)
            assertFalse("authRejected must stay blocked after scan rediscovery", manager.connectDevice(60_000L))

            // 5. Stale "Authenticating" status transitions back to "Connected" on Action.Authorized.
            statusField.set(manager, "Authenticating")
            assertEquals("Authenticating", manager.getConnectionStatus())
            executeMethod.invoke(manager, listOf(FutanSession.Action.Authorized))
            assertEquals(
                tk.glucodata.drivers.ManagedSensorStatusText.get(tk.glucodata.R.string.status_connected, "Connected"),
                manager.getConnectionStatus(),
            )
        } finally {
            manager.terminateManagedSensor(wipeData = false)
        }
    }

    @Test
    fun phoneFutanIntervalSelectionMirrorsCredentialFreeVersionedPayloadToWatch(): Unit {
        val sensorId = "26100AD6517F07"
        val alias = FutanLogRedaction.exportAlias(sensorId)
        FutanPersistence.clear(app)
        FutanPersistence.setSerialNumber(app, sensorId)
        app.getSharedPreferences(SettingsRegistry.FILE, Context.MODE_PRIVATE).edit().clear().commit()

        assertTrue(FutanRegistry.setUpdateInterval(app, sensorId, FutanUpdateInterval.SEC_15))
        val wire15s = WearPrefsSync.encode(app).toString(Charsets.UTF_8)
        assertFalse("Raw Futan serial must never appear in WearPrefsSync wire payload", wire15s.contains(sensorId, ignoreCase = true))
        assertFalse("Futan auth-key prefix must never appear in WearPrefsSync wire payload", wire15s.contains(sensorId.take(10), ignoreCase = true))
        assertTrue(wire15s.contains("s:$KEY_SENSOR_UPDATE_INTERVAL=$alias|15|"))

        assertTrue(FutanRegistry.setUpdateInterval(app, sensorId, FutanUpdateInterval.MIN_5))
        val wire5m = WearPrefsSync.encode(app).toString(Charsets.UTF_8)
        assertTrue(wire5m.contains("s:$KEY_SENSOR_UPDATE_INTERVAL=$alias|300|"))

        val parsed15 = WearPrefsSync.parseMirroredSensorInterval(
            wire15s.lines().first { it.startsWith("s:$KEY_SENSOR_UPDATE_INTERVAL=") }.substringAfter('='),
        )!!
        val parsed5 = WearPrefsSync.parseMirroredSensorInterval(
            wire5m.lines().first { it.startsWith("s:$KEY_SENSOR_UPDATE_INTERVAL=") }.substringAfter('='),
        )!!
        assertTrue("Later phone selection must carry strictly higher revision", parsed5.revision > parsed15.revision)

        // Applying 5m then out-of-order 15s on a simulated watch context keeps 5m intact.
        val watchPrefs = app.getSharedPreferences(SettingsRegistry.FILE, Context.MODE_PRIVATE)
        watchPrefs.edit().clear().commit()
        var intervalNotifications = 0
        WearPrefsSync.applyToPrefsWithCallbacks(app, wire5m.toByteArray(Charsets.UTF_8)) { _, _, _, intervalChanged ->
            if (intervalChanged) intervalNotifications++
        }
        assertEquals(1, intervalNotifications)
        assertEquals(
            300,
            WearPrefsSync.parseMirroredSensorInterval(watchPrefs.getString(KEY_SENSOR_UPDATE_INTERVAL, ""))?.intervalSeconds,
        )

        // Late out-of-order 15s message must be ignored.
        WearPrefsSync.applyToPrefsWithCallbacks(app, wire15s.toByteArray(Charsets.UTF_8)) { _, _, _, intervalChanged ->
            if (intervalChanged) intervalNotifications++
        }
        assertEquals(1, intervalNotifications)
        assertEquals(
            300,
            WearPrefsSync.parseMirroredSensorInterval(watchPrefs.getString(KEY_SENSOR_UPDATE_INTERVAL, ""))?.intervalSeconds,
        )
    }

    @Test
    fun retryableStorageFailuresNeverSkipValidFutanReadingsAcrossRepeatedRetries() {
        FutanPersistence.clear(app)
        FutanPersistence.setSerialNumber(app, sn)
        FutanPersistence.setCalibration(app, 0.681f, 0.468f)

        var allowStorage = true
        val storedOrders = mutableListOf<Long>()
        val baseTs = 1_750_000_000_000L
        var nowMs = baseTs

        val sink = FutanAppSink(
            context = app,
            serial = sn,
            family = ManagedSensorUiFamily.FUTAN,
            publishLive = { _, _, _ -> },
            storeHistoryBatch = { _, timestamps, _, _ ->
                if (!allowStorage) return@FutanAppSink false
                timestamps.forEach { storedOrders += it }
                true
            },
            clockMs = { nowMs },
        )

        // Feed warm-up orders 0..11 cleanly.
        for (order in 0..11) {
            nowMs = baseTs + order * 300_000L
            sink.onRecord(record(order, nowMs, adcBase = 4.2f))
        }
        assertEquals(11, sink.processedOrder())

        // Simulate temporarily full storage across 5 consecutive valid frames (> MAX_FAILURES = 3).
        allowStorage = false
        for (order in 12..16) {
            nowMs = baseTs + order * 300_000L
            assertFalse("Storage failure must not report order $order accepted", sink.onRecord(record(order, nowMs, adcBase = 4.3f)))
            assertEquals("Cursor must never advance past unsaved valid order 12", 11, sink.processedOrder())
        }
        assertTrue("No readings stored while disk is full", storedOrders.isEmpty())

        // Once storage recovers, order 12..17 all drain in exact chronological order without skipping 12.
        allowStorage = true
        nowMs = baseTs + 17 * 300_000L
        assertTrue(sink.onRecord(record(17, nowMs, adcBase = 4.4f)))
        assertEquals(17, sink.processedOrder())
        assertEquals((12..17).map { baseTs + it * 300_000L }, storedOrders)
    }
}
