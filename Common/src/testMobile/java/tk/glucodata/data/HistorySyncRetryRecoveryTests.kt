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
        val packed = LongArray(rows.size * 3)
        rows.forEachIndexed { idx, (timeSec, mgdlTenths) ->
            packed[idx * 3] = timeSec
            packed[idx * 3 + 1] = mgdlTenths.toLong()
            packed[idx * 3 + 2] = mgdlTenths.toLong()
        }
        return packed
    }

    @Test
    fun middleChunkRoomFailureRecoversExactBoundaryViaOrdinaryLiveTickWithPrefixAndTombstonesIntact() = runBlocking {
        val coalescer = SensorSyncCoalescer()

        // Seed an already-committed prefix (minute 1) and a tombstoned reading (minute 2).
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

        // Native history for SENSOR_A with chunkSize=2:
        // chunk 1: (2 tombstoned, 4), chunk 2: (5, 6),
        // chunk 3: (7 exact boundary, 8) [forced SQLite failure], chunk 4: (9, 10), plus live (60).
        val sensorANative = listOf(
            ((BASE_MS + 2 * MINUTE_MS) / 1000L) to 1090,
            ((BASE_MS + 4 * MINUTE_MS) / 1000L) to 1140,
            ((BASE_MS + 5 * MINUTE_MS) / 1000L) to 1150,
            ((BASE_MS + 6 * MINUTE_MS) / 1000L) to 1160,
            ((BASE_MS + 7 * MINUTE_MS) / 1000L) to 1170, // exact minute boundary in failed middle chunk
            ((BASE_MS + 8 * MINUTE_MS) / 1000L) to 1180,
            ((BASE_MS + 9 * MINUTE_MS) / 1000L) to 1190,
            ((BASE_MS + 10 * MINUTE_MS) / 1000L) to 1200,
            ((BASE_MS + 60 * MINUTE_MS) / 1000L) to 1300,
        )
        val sensorBNative = listOf(
            ((BASE_MS + 58 * MINUTE_MS) / 1000L) to 1400,
            ((BASE_MS + 60 * MINUTE_MS) / 1000L) to 1410,
        )

        // Force middle chunk (minutes 7..8) to fail inside SQLite while chunks 1 and 3 commit.
        val failLow = BASE_MS + 7 * MINUTE_MS
        val failHigh = BASE_MS + 8 * MINUTE_MS
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_middle_chunk BEFORE INSERT ON history_readings " +
                "WHEN NEW.sensorSerial = '$SENSOR_A' AND NEW.timestamp BETWEEN $failLow AND $failHigh " +
                "BEGIN SELECT RAISE(ABORT, 'forced middle chunk failure'); END"
        )

        // 1. Explicit historical catch-up window (>30m behind minute 60) with no concurrent traffic.
        val windowAttempts = mutableListOf<Long>()
        val windowDelays = mutableListOf<Long>()
        val windowInitial = coalescer.enqueueWindow(SENSOR_A, BASE_MS + 1 * MINUTE_MS)!!
        NativeWindowSyncRunner.drainWindowSync(
            serial = SENSOR_A,
            initialStartMs = windowInitial,
            coalescer = coalescer,
            syncWindow = { startMs ->
                windowAttempts.add(startMs)
                NativeWindowSyncRunner.writeNativeHistoryWindow(
                    roomSerial = SENSOR_A,
                    readingSource = GlucoseReadingSource.CLONE_TURN,
                    rawHistory = exportStrict(sensorANative.dropLast(1), startMs / 1000L),
                    startSec = startMs / 1000L,
                    chunkSize = 2,
                    storeChunk = { chunk ->
                        repository.replaceSensorBuckets(
                            sensorSerial = SENSOR_A,
                            readings = chunk,
                            bucketDurationMs = MINUTE_MS,
                        )
                    },
                )
            },
            delayMs = { windowDelays.add(it) },
        )

        // Bounded: initial attempt + 1 delayed retry (1_000ms), then stopped without busy-spin.
        assertEquals(2, windowAttempts.size)
        assertEquals(listOf(1_000L), windowDelays)
        // Chunks 1 (4), 2 (5, 6) and 4 (9, 10) committed; middle chunk 3 (7, 8) missing; tombstone (2) respected.
        val afterFailure = database.historyDao().getReadingsSinceForSensors(listOf(SENSOR_A), 0L)
        assertEquals(
            listOf(1, 4, 5, 6, 9, 10).map { BASE_MS + it * MINUTE_MS },
            afterFailure.map { it.timestamp },
        )

        // Lift the transient Room write failure.
        database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_middle_chunk")

        // 2. Unexplained empty export on a live tick must not spin and must not clear repair floor.
        var emptyRuns = 0
        val emptyLiveRun = coalescer.enqueueRecent(SENSOR_A, BASE_MS + 60 * MINUTE_MS)!!
        assertEquals(BASE_MS + 7 * MINUTE_MS - 1_000L, emptyLiveRun.retryFromMs)
        NativeWindowSyncRunner.drainRecentSync(
            serial = SENSOR_A,
            initialRequest = emptyLiveRun,
            coalescer = coalescer,
            syncWindow = {
                emptyRuns++
                NativeWindowSyncRunner.writeNativeHistoryWindow(
                    roomSerial = SENSOR_A,
                    readingSource = GlucoseReadingSource.CLONE_TURN,
                    rawHistory = LongArray(0),
                    startSec = it / 1000L,
                    storeChunk = { HistoryRepository.BucketReplaceOutcome.NOTHING_TO_STORE },
                )
            },
            delayMs = {},
        )
        assertEquals(1, emptyRuns)

        // 3. Independent second sensor syncs normally from its own 5-minute lookback.
        val sensorBStarts = mutableListOf<Long>()
        val sensorBRun = coalescer.enqueueRecent(SENSOR_B, BASE_MS + 60 * MINUTE_MS)!!
        assertNull(sensorBRun.retryFromMs)
        NativeWindowSyncRunner.drainRecentSync(
            serial = SENSOR_B,
            initialRequest = sensorBRun,
            coalescer = coalescer,
            syncWindow = { startMs ->
                sensorBStarts.add(startMs)
                NativeWindowSyncRunner.writeNativeHistoryWindow(
                    roomSerial = SENSOR_B,
                    readingSource = GlucoseReadingSource.CLONE_LOCAL_ICE,
                    rawHistory = exportStrict(sensorBNative, startMs / 1000L),
                    startSec = startMs / 1000L,
                    chunkSize = 2,
                    storeChunk = { chunk ->
                        repository.replaceSensorBuckets(
                            sensorSerial = SENSOR_B,
                            readings = chunk,
                            bucketDurationMs = MINUTE_MS,
                        )
                    },
                )
            },
            delayMs = {},
        )
        assertEquals(listOf(BASE_MS + 55 * MINUTE_MS), sensorBStarts)
        assertEquals(
            listOf(BASE_MS + 58 * MINUTE_MS, BASE_MS + 60 * MINUTE_MS),
            database.historyDao().getReadingsSinceForSensors(listOf(SENSOR_B), 0L).map { it.timestamp },
        )

        // 4. Ordinary live-only trigger for SENSOR_A at minute 60 pulls back to exclusive
        // `7m - 1s` and recovers the exact-boundary 7m:00s and 8m:00s rows with provenance.
        val recoveryStarts = mutableListOf<Long>()
        val recoveryRun = coalescer.enqueueRecent(SENSOR_A, BASE_MS + 60 * MINUTE_MS)!!
        assertEquals(BASE_MS + 7 * MINUTE_MS - 1_000L, recoveryRun.retryFromMs)
        NativeWindowSyncRunner.drainRecentSync(
            serial = SENSOR_A,
            initialRequest = recoveryRun,
            coalescer = coalescer,
            syncWindow = { startMs ->
                recoveryStarts.add(startMs)
                NativeWindowSyncRunner.writeNativeHistoryWindow(
                    roomSerial = SENSOR_A,
                    readingSource = GlucoseReadingSource.CLONE_TURN,
                    rawHistory = exportStrict(sensorANative, startMs / 1000L),
                    startSec = startMs / 1000L,
                    chunkSize = 2,
                    storeChunk = { chunk ->
                        repository.replaceSensorBuckets(
                            sensorSerial = SENSOR_A,
                            readings = chunk,
                            bucketDurationMs = MINUTE_MS,
                        )
                    },
                )
            },
            delayMs = {},
        )
        assertEquals(listOf(BASE_MS + 7 * MINUTE_MS - 1_000L), recoveryStarts)

        // Verify final Room state: prefix unchanged, tombstone untouched, exact-boundary
        // rows recovered with CLONE_TURN provenance, zero duplicates, and identical retry suppressed.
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
        assertNull(coalescer.enqueueRecent(SENSOR_A, BASE_MS + 60 * MINUTE_MS))
    }
}
