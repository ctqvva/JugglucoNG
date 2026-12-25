package tk.glucodata.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tk.glucodata.Applic
import tk.glucodata.GlucoseReadingSource

/**
 * End-to-end Room + NativeWindowSyncRunner + SensorSyncCoalescer regression:
 * forces a middle Room transaction failure, commits a later chunk, exercises an
 * unexplained empty export, verifies an independent second sensor, and then
 * recovers exact-minute-boundary rows via an ordinary live-only trigger using a
 * strict `time > start` native exporter.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Applic::class)
class HistorySyncRetryRecoveryTests {
    private companion object {
        const val MINUTE_MS = 60_000L
        const val BASE_MS = 1_760_000_040_000L // exact minute boundary (29,333,334 * 60_000)
        const val SENSOR_A = "X-22222G3B78"
        const val SENSOR_B = "X-99999OTHER"
    }

    private lateinit var database: HistoryDatabase
    private lateinit var repository: HistoryRepository

    @Before
    fun setUp() {
        Applic.app = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(Applic.app, HistoryDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = HistoryRepository(database)
    }

    @After
    fun tearDown() {
        database.close()
    }

    /** Strict native export contract (`g.cpp`): `timestamp > starttime`. */
    private fun exportStrict(samples: List<Pair<Long, Int>>, startSec: Long): LongArray {
        val rows = samples.filter { (timeSec, _) -> timeSec > startSec }
        return LongArray(rows.size * 3).also { packed ->
            rows.forEachIndexed { idx, (timeSec, mgdlTenths) ->
                packed[idx * 3] = timeSec
                packed[idx * 3 + 1] = mgdlTenths.toLong()
                packed[idx * 3 + 2] = mgdlTenths.toLong()
            }
        }
    }

    private suspend fun syncStrictIntoRoom(
        serial: String,
        source: String,
        samples: List<Pair<Long, Int>>?,
        startMs: Long,
    ): ExportOutcome = NativeWindowSyncRunner.writeNativeHistoryWindow(
        roomSerial = serial,
        readingSource = source,
        rawHistory = samples?.let { exportStrict(it, startMs / 1000L) },
        startSec = startMs / 1000L,
        chunkSize = 2,
        storeChunk = { chunk ->
            repository.replaceSensorBuckets(
                sensorSerial = serial,
                readings = chunk,
                bucketDurationMs = MINUTE_MS,
            )
        },
    )

    @Test
    fun middleChunkRoomFailureRecoversExactBoundaryViaOrdinaryLiveTickWithPrefixAndTombstonesIntact() = runBlocking {
        val coalescer = SensorSyncCoalescer()

        val prefixTs = BASE_MS + 1 * MINUTE_MS
        val tombstoneTs = BASE_MS + 2 * MINUTE_MS
        database.historyDao().insertAll(
            listOf(
                HistoryReading(
                    timestamp = prefixTs,
                    sensorSerial = SENSOR_A,
                    value = 105f,
                    rawValue = 104f,
                    rate = null,
                    source = GlucoseReadingSource.CLONE_LOCAL_ICE,
                )
            )
        )
        database.historyDao().insertDeletedReadings(
            listOf(DeletedHistoryReading(sensorSerial = SENSOR_A, timestamp = tombstoneTs, deletedAt = tombstoneTs))
        )

        // Chunk alignment (chunkSize=2): [2 tombstoned, 4], [5, 6], [7 exact boundary, 8] (fails), [9, 10], plus live 60.
        val sensorANative = listOf(
            ((BASE_MS + 2 * MINUTE_MS) / 1000L) to 1090,
            ((BASE_MS + 4 * MINUTE_MS) / 1000L) to 1140,
            ((BASE_MS + 5 * MINUTE_MS) / 1000L) to 1150,
            ((BASE_MS + 6 * MINUTE_MS) / 1000L) to 1160,
            ((BASE_MS + 7 * MINUTE_MS) / 1000L) to 1170,
            ((BASE_MS + 8 * MINUTE_MS) / 1000L) to 1180,
            ((BASE_MS + 9 * MINUTE_MS) / 1000L) to 1190,
            ((BASE_MS + 10 * MINUTE_MS) / 1000L) to 1200,
            ((BASE_MS + 60 * MINUTE_MS) / 1000L) to 1300,
        )
        val sensorBNative = listOf(
            ((BASE_MS + 58 * MINUTE_MS) / 1000L) to 1400,
            ((BASE_MS + 60 * MINUTE_MS) / 1000L) to 1410,
        )

        val failLow = BASE_MS + 7 * MINUTE_MS
        val failHigh = BASE_MS + 8 * MINUTE_MS
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_middle_chunk BEFORE INSERT ON history_readings " +
                "WHEN NEW.sensorSerial = '$SENSOR_A' AND NEW.timestamp BETWEEN $failLow AND $failHigh " +
                "BEGIN SELECT RAISE(ABORT, 'forced middle chunk failure'); END"
        )

        // 1. Explicit historical catch-up (>30m behind minute 60) with no concurrent traffic.
        val windowAttempts = mutableListOf<Long>()
        val windowDelays = mutableListOf<Long>()
        val windowInitial = coalescer.enqueueWindow(SENSOR_A, BASE_MS + 1 * MINUTE_MS)!!
        NativeWindowSyncRunner.drainSync(
            serial = SENSOR_A,
            initialRun = windowInitial,
            coalescer = coalescer,
            syncWindow = { startMs ->
                windowAttempts.add(startMs)
                syncStrictIntoRoom(SENSOR_A, GlucoseReadingSource.CLONE_TURN, sensorANative.dropLast(1), startMs)
            },
            delayMs = { windowDelays.add(it) },
        )

        assertEquals(2, windowAttempts.size)
        assertEquals(listOf(1_000L), windowDelays)
        val afterFailure = database.historyDao().getReadingsSinceForSensors(listOf(SENSOR_A), 0L)
        assertEquals(
            listOf(1, 4, 5, 6, 9, 10).map { BASE_MS + it * MINUTE_MS },
            afterFailure.map { it.timestamp },
        )

        database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_middle_chunk")

        // 2. Unexplained empty export on a live tick does not spin and does not clear repair floor.
        var emptyRuns = 0
        val emptyLiveRun = coalescer.enqueueLive(SENSOR_A, BASE_MS + 60 * MINUTE_MS)!!
        assertEquals(BASE_MS + 7 * MINUTE_MS - 1_000L, emptyLiveRun.startMs)
        NativeWindowSyncRunner.drainSync(
            serial = SENSOR_A,
            initialRun = emptyLiveRun,
            coalescer = coalescer,
            syncWindow = {
                emptyRuns++
                syncStrictIntoRoom(SENSOR_A, GlucoseReadingSource.CLONE_TURN, emptyList(), it)
            },
            delayMs = {},
        )
        assertEquals(1, emptyRuns)

        // 3. Independent second sensor syncs normally from its own 5-minute lookback.
        val sensorBStarts = mutableListOf<Long>()
        val sensorBRun = coalescer.enqueueLive(SENSOR_B, BASE_MS + 60 * MINUTE_MS)!!
        assertEquals(BASE_MS + 55 * MINUTE_MS, sensorBRun.startMs)
        NativeWindowSyncRunner.drainSync(
            serial = SENSOR_B,
            initialRun = sensorBRun,
            coalescer = coalescer,
            syncWindow = { startMs ->
                sensorBStarts.add(startMs)
                syncStrictIntoRoom(SENSOR_B, GlucoseReadingSource.CLONE_LOCAL_ICE, sensorBNative, startMs)
            },
            delayMs = {},
        )
        assertEquals(listOf(BASE_MS + 55 * MINUTE_MS), sensorBStarts)
        assertEquals(
            listOf(BASE_MS + 58 * MINUTE_MS, BASE_MS + 60 * MINUTE_MS),
            database.historyDao().getReadingsSinceForSensors(listOf(SENSOR_B), 0L).map { it.timestamp },
        )

        // 4. Ordinary live-only trigger for SENSOR_A pulls back to exclusive `7m - 1s`
        // and recovers the exact-boundary 7m:00s and 8m:00s rows with provenance.
        val recoveryStarts = mutableListOf<Long>()
        val recoveryRun = coalescer.enqueueLive(SENSOR_A, BASE_MS + 60 * MINUTE_MS)!!
        assertEquals(BASE_MS + 7 * MINUTE_MS - 1_000L, recoveryRun.startMs)
        NativeWindowSyncRunner.drainSync(
            serial = SENSOR_A,
            initialRun = recoveryRun,
            coalescer = coalescer,
            syncWindow = { startMs ->
                recoveryStarts.add(startMs)
                syncStrictIntoRoom(SENSOR_A, GlucoseReadingSource.CLONE_TURN, sensorANative, startMs)
            },
            delayMs = {},
        )
        assertEquals(listOf(BASE_MS + 7 * MINUTE_MS - 1_000L), recoveryStarts)

        val finalRows = database.historyDao().getReadingsSinceForSensors(listOf(SENSOR_A), 0L)
        assertEquals(
            listOf(1, 4, 5, 6, 7, 8, 9, 10, 60).map { BASE_MS + it * MINUTE_MS },
            finalRows.map { it.timestamp },
        )
        assertEquals("no duplicate rows", finalRows.size, finalRows.map { it.timestamp }.distinct().size)
        val byTs = finalRows.associateBy { it.timestamp }
        assertEquals(105f, byTs.getValue(prefixTs).value)
        assertEquals(GlucoseReadingSource.CLONE_LOCAL_ICE, byTs.getValue(prefixTs).source)
        assertEquals(117f, byTs.getValue(BASE_MS + 7 * MINUTE_MS).value)
        assertEquals(GlucoseReadingSource.CLONE_TURN, byTs.getValue(BASE_MS + 7 * MINUTE_MS).source)
        assertEquals(118f, byTs.getValue(BASE_MS + 8 * MINUTE_MS).value)
        assertEquals(GlucoseReadingSource.CLONE_TURN, byTs.getValue(BASE_MS + 8 * MINUTE_MS).source)
        assertTrue(database.historyDao().isReadingDeleted(SENSOR_A, tombstoneTs) > 0)
        assertNull(coalescer.enqueueLive(SENSOR_A, BASE_MS + 60 * MINUTE_MS))
    }
}
