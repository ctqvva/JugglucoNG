package tk.glucodata.data

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.GlucoseReadingSource

class HistorySyncCoalescerTests {
    private companion object {
        const val MINUTE_MS = 60_000L
        const val SERIAL = "X-22222G3B78"
        const val OTHER_SERIAL = "X-99999OTHER"

        val STORED = ExportOutcome.Success(parsedCount = 5, storedAny = true)
        val NO_OP = ExportOutcome.Success(parsedCount = 5, storedAny = false)
    }

    /** Matches native `getGlucoseHistoryForSensor`: strictly `timeSec > startSec`. */
    private fun exportStrictlyAfter(allSamples: List<Pair<Long, Int>>, startSec: Long): LongArray {
        val filtered = allSamples.filter { (timeSec, _) -> timeSec > startSec }
        return LongArray(filtered.size * 3).also { out ->
            filtered.forEachIndexed { idx, (timeSec, mgdlTenths) ->
                out[idx * 3] = timeSec
                out[idx * 3 + 1] = mgdlTenths.toLong()
                out[idx * 3 + 2] = mgdlTenths.toLong()
            }
        }
    }

    private suspend fun writeSamples(
        allSamples: List<Pair<Long, Int>>?,
        startMs: Long,
        source: String = GlucoseReadingSource.CLONE_LOCAL_ICE,
        chunkSize: Int = 2,
        historyTimestamps: Set<Long> = emptySet(),
        storeChunk: suspend (List<HistoryReading>) -> HistoryRepository.BucketReplaceOutcome,
    ): ExportOutcome = NativeWindowSyncRunner.writeNativeHistoryWindow(
        roomSerial = SERIAL,
        readingSource = source,
        rawHistory = allSamples?.let { exportStrictlyAfter(it, startMs / 1000L) },
        startSec = startMs / 1000L,
        historyTimestamps = historyTimestamps,
        chunkSize = chunkSize,
        storeChunk = storeChunk,
    )

    @Test
    fun liveTicksCoalesceConcurrentBurstsToLatestBucketWithoutDropping() {
        val coalescer = SensorSyncCoalescer()

        val first = coalescer.enqueueLive(SERIAL, 10 * MINUTE_MS)
        assertEquals(SensorSyncCoalescer.SyncRun(5 * MINUTE_MS, 10 * MINUTE_MS), first)

        assertNull(coalescer.enqueueLive(SERIAL, 11 * MINUTE_MS))
        assertNull(coalescer.enqueueLive(SERIAL, 13 * MINUTE_MS))
        assertNull(coalescer.enqueueLive(SERIAL, 12 * MINUTE_MS))

        val followUp = coalescer.complete(SERIAL, first!!, STORED)
        assertEquals(SensorSyncCoalescer.SyncRun(8 * MINUTE_MS, 13 * MINUTE_MS), followUp)

        assertNull(coalescer.complete(SERIAL, followUp!!, STORED))
        assertNull(coalescer.enqueueLive(SERIAL, 13 * MINUTE_MS))
        assertNull(coalescer.enqueueLive(SERIAL, 12 * MINUTE_MS))
    }

    @Test
    fun mixedLiveAndExplicitBackfillConcurrencyMergesIntoSingleFollowUp() {
        val coalescer = SensorSyncCoalescer()

        val live = coalescer.enqueueLive(SERIAL, 60 * MINUTE_MS)
        assertEquals(SensorSyncCoalescer.SyncRun(55 * MINUTE_MS, 60 * MINUTE_MS), live)

        // While live 60m is running, an explicit catch-up (10m) and newer live tick (62m) arrive.
        assertNull(coalescer.enqueueWindow(SERIAL, 10 * MINUTE_MS))
        assertNull(coalescer.enqueueLive(SERIAL, 62 * MINUTE_MS))
        assertNull(coalescer.enqueueWindow(SERIAL, 25 * MINUTE_MS))

        // Single merged follow-up covers earliest start (10m) and newest live bucket (62m).
        val merged = coalescer.complete(SERIAL, live!!, STORED)
        assertEquals(SensorSyncCoalescer.SyncRun(10 * MINUTE_MS, 62 * MINUTE_MS), merged)
        assertNull(coalescer.complete(SERIAL, merged!!, STORED))
        assertNull(coalescer.enqueueLive(SERIAL, 62 * MINUTE_MS))
    }

    @Test
    fun emptyExportDoesNotAdvanceLiveBucketOrBusySpin() = runBlocking {
        val coalescer = SensorSyncCoalescer()

        val first = coalescer.enqueueLive(SERIAL, 10 * MINUTE_MS)!!
        assertNull(coalescer.enqueueLive(SERIAL, 10 * MINUTE_MS))

        val retry = coalescer.complete(SERIAL, first, ExportOutcome.Empty())
        assertEquals(SensorSyncCoalescer.SyncRun(5 * MINUTE_MS, 10 * MINUTE_MS), retry)
        assertNull(coalescer.complete(SERIAL, retry!!, STORED))
        assertNull(coalescer.enqueueLive(SERIAL, 10 * MINUTE_MS))

        // Without concurrent traffic, Empty finishes in one run with zero delay.
        var runs = 0
        val emptyRun = coalescer.enqueueLive(SERIAL, 11 * MINUTE_MS)!!
        NativeWindowSyncRunner.drainSync(
            serial = SERIAL,
            initialRun = emptyRun,
            coalescer = coalescer,
            syncWindow = { runs++; ExportOutcome.Empty() },
            delayMs = { throw AssertionError("Empty export must not delay or retry") },
        )
        assertEquals(1, runs)
        assertNotNull(coalescer.enqueueLive(SERIAL, 11 * MINUTE_MS))
    }

    @Test
    fun firstCallNullExportRetainsExplicitCatchUpForLaterLiveTickWithBoundedRetry() = runBlocking {
        val coalescer = SensorSyncCoalescer()
        val twoHoursBack = 10 * MINUTE_MS
        val liveTick = 130 * MINUTE_MS
        val allSamples = listOf(
            (11 * 60L) to 1140,
            (12 * 60L) to 1150,
            (130 * 60L) to 1260,
        )

        // Fresh coalescer, zero prior failures: native lookup temporarily returns null.
        val windowStarts = mutableListOf<Long>()
        val delays = mutableListOf<Long>()
        val initialWindow = coalescer.enqueueWindow(SERIAL, twoHoursBack)!!
        assertEquals(SensorSyncCoalescer.SyncRun(twoHoursBack, null), initialWindow)
        NativeWindowSyncRunner.drainSync(
            serial = SERIAL,
            initialRun = initialWindow,
            coalescer = coalescer,
            syncWindow = { startMs ->
                windowStarts.add(startMs)
                writeSamples(allSamples = null, startMs = startMs) {
                    HistoryRepository.BucketReplaceOutcome.STORED
                }
            },
            delayMs = { delays.add(it) },
        )

        // Initial attempt + 1 bounded delayed retry (1_000ms), then stopped cleanly.
        assertEquals(listOf(twoHoursBack, twoHoursBack), windowStarts)
        assertEquals(listOf(1_000L), delays)

        // Subsequent ordinary live-only tick 2 hours later sees the retained repair floor
        // and recovers the entire catch-up window.
        val recoveredTimestamps = mutableListOf<Long>()
        val liveStarts = mutableListOf<Long>()
        val liveRun = coalescer.enqueueLive(SERIAL, liveTick)
        assertEquals(SensorSyncCoalescer.SyncRun(twoHoursBack, liveTick), liveRun)
        NativeWindowSyncRunner.drainSync(
            serial = SERIAL,
            initialRun = liveRun!!,
            coalescer = coalescer,
            syncWindow = { startMs ->
                liveStarts.add(startMs)
                writeSamples(allSamples, startMs) { chunk ->
                    recoveredTimestamps.addAll(chunk.map { it.timestamp })
                    HistoryRepository.BucketReplaceOutcome.STORED
                }
            },
            delayMs = { throw AssertionError("Successful recovery must not delay") },
        )
        assertEquals(listOf(twoHoursBack), liveStarts)
        assertEquals(listOf(11 * MINUTE_MS, 12 * MINUTE_MS, 130 * MINUTE_MS), recoveredTimestamps)
        assertNull(coalescer.enqueueLive(SERIAL, liveTick))
    }

    @Test
    fun fullyFailedWritePerformsOneBoundedDelayedRetryThenAllowsSameBucketRetry() = runBlocking {
        val coalescer = SensorSyncCoalescer()
        val samples = listOf((6 * 60L) to 1200, (8 * 60L + 15L) to 1210, (10 * 60L + 15L) to 1220)
        val starts = mutableListOf<Long>()
        val delays = mutableListOf<Long>()
        var failWrites = true

        val initial = coalescer.enqueueLive(SERIAL, 10 * MINUTE_MS)!!
        NativeWindowSyncRunner.drainSync(
            serial = SERIAL,
            initialRun = initial,
            coalescer = coalescer,
            syncWindow = { startMs ->
                starts.add(startMs)
                writeSamples(samples, startMs) {
                    if (failWrites) HistoryRepository.BucketReplaceOutcome.FAILED
                    else HistoryRepository.BucketReplaceOutcome.STORED
                }
            },
            delayMs = { delays.add(it) },
        )
        assertEquals(listOf(5 * MINUTE_MS, 5 * MINUTE_MS), starts)
        assertEquals(listOf(1_000L), delays)

        failWrites = false
        val retry = coalescer.enqueueLive(SERIAL, 10 * MINUTE_MS)
        assertEquals(SensorSyncCoalescer.SyncRun(5 * MINUTE_MS, 10 * MINUTE_MS), retry)
        NativeWindowSyncRunner.drainSync(
            serial = SERIAL,
            initialRun = retry!!,
            coalescer = coalescer,
            syncWindow = { startMs ->
                starts.add(startMs)
                writeSamples(samples, startMs) { HistoryRepository.BucketReplaceOutcome.STORED }
            },
            delayMs = {},
        )
        assertEquals(listOf(5 * MINUTE_MS, 5 * MINUTE_MS, 5 * MINUTE_MS), starts)
        assertNull(coalescer.enqueueLive(SERIAL, 10 * MINUTE_MS))
    }

    @Test
    fun exclusiveBoundaryRetryRetrievesExactMinuteSampleUnderStrictTimeGreaterThanStart() = runBlocking {
        val coalescer = SensorSyncCoalescer()
        val samples = listOf((6 * 60L) to 1180, (8 * 60L) to 1220, (50 * 60L) to 1250)
        val storedTimestamps = mutableListOf<Long>()
        var failBoundaryChunk = true

        val windowRun = coalescer.enqueueWindow(SERIAL, 5 * MINUTE_MS)!!
        NativeWindowSyncRunner.drainSync(
            serial = SERIAL,
            initialRun = windowRun,
            coalescer = coalescer,
            syncWindow = { startMs ->
                writeSamples(samples, startMs, source = GlucoseReadingSource.CLONE_TURN, chunkSize = 1) { chunk ->
                    if (failBoundaryChunk && chunk.any { it.timestamp == 6 * MINUTE_MS }) {
                        HistoryRepository.BucketReplaceOutcome.FAILED
                    } else {
                        storedTimestamps.addAll(chunk.map { it.timestamp })
                        HistoryRepository.BucketReplaceOutcome.STORED
                    }
                }
            },
            delayMs = {},
        )

        // Later live tick (>30m later) pulls back to exclusive 6m - 1s without re-flooring.
        failBoundaryChunk = false
        val observedStarts = mutableListOf<Long>()
        val liveRun = coalescer.enqueueLive(SERIAL, 50 * MINUTE_MS)
        assertEquals(SensorSyncCoalescer.SyncRun(6 * MINUTE_MS - 1_000L, 50 * MINUTE_MS), liveRun)
        NativeWindowSyncRunner.drainSync(
            serial = SERIAL,
            initialRun = liveRun!!,
            coalescer = coalescer,
            syncWindow = { startMs ->
                observedStarts.add(startMs)
                writeSamples(samples, startMs, source = GlucoseReadingSource.CLONE_TURN, chunkSize = 1) { chunk ->
                    storedTimestamps.addAll(chunk.map { it.timestamp })
                    HistoryRepository.BucketReplaceOutcome.STORED
                }
            },
            delayMs = {},
        )

        assertEquals(listOf(6 * MINUTE_MS - 1_000L), observedStarts)
        assertTrue("exact boundary sample at 6m:00s must be recovered", 6 * MINUTE_MS in storedTimestamps)
        assertNull(coalescer.enqueueLive(SERIAL, 50 * MINUTE_MS))
    }

    @Test
    fun sharedRepairFloorSurvivesEmptyAndUnavailableAndKeepsSecondSensorIndependent() = runBlocking {
        val coalescer = SensorSyncCoalescer()
        val repairFloor = 10 * MINUTE_MS - 1_000L

        val win = coalescer.enqueueWindow(SERIAL, 10 * MINUTE_MS)!!
        assertNull(
            coalescer.complete(
                SERIAL,
                win,
                ExportOutcome.Failed(parsedCount = 4, storedAny = true, retryFromMs = repairFloor),
                allowAutoRetry = false,
            )
        )

        // Empty export on a live tick runs once and does not clear repairFloor.
        var emptyRuns = 0
        val liveEmpty = coalescer.enqueueLive(SERIAL, 60 * MINUTE_MS)!!
        assertEquals(repairFloor, liveEmpty.startMs)
        NativeWindowSyncRunner.drainSync(
            serial = SERIAL,
            initialRun = liveEmpty,
            coalescer = coalescer,
            syncWindow = { emptyRuns++; ExportOutcome.Empty() },
            delayMs = {},
        )
        assertEquals(1, emptyRuns)
        assertEquals(repairFloor, coalescer.effectiveStartMs(SERIAL, 40 * MINUTE_MS))

        // Unavailable from full/incremental lane preserves repairFloor.
        coalescer.recordExportOutcome(SERIAL, repairFloor, ExportOutcome.Unavailable)
        assertEquals(repairFloor, coalescer.effectiveStartMs(SERIAL, 40 * MINUTE_MS))

        // Second sensor stays completely independent.
        assertEquals(40 * MINUTE_MS, coalescer.effectiveStartMs(OTHER_SERIAL, 40 * MINUTE_MS))
        assertEquals(
            SensorSyncCoalescer.SyncRun(55 * MINUTE_MS, 60 * MINUTE_MS),
            coalescer.enqueueLive(OTHER_SERIAL, 60 * MINUTE_MS),
        )

        // Durable incremental export covering <= repairFloor clears it.
        coalescer.recordExportOutcome(SERIAL, repairFloor, STORED)
        assertEquals(40 * MINUTE_MS, coalescer.effectiveStartMs(SERIAL, 40 * MINUTE_MS))
    }

    @Test
    fun libreFailedChunkRetainsOriginalExportStartWhenCleanupIsSkipped() = runBlocking {
        val samples = listOf((10 * 60L) to 1100, (15 * 60L) to 1150, (20 * 60L) to 1200)
        var chunkIndex = 0
        val outcome = writeSamples(
            allSamples = samples,
            startMs = 5 * MINUTE_MS,
            source = GlucoseReadingSource.SENSOR,
            chunkSize = 1,
            historyTimestamps = setOf(10 * MINUTE_MS, 20 * MINUTE_MS),
        ) {
            if (chunkIndex++ == 2) HistoryRepository.BucketReplaceOutcome.FAILED
            else HistoryRepository.BucketReplaceOutcome.STORED
        }
        assertEquals(ExportOutcome.Failed(parsedCount = 3, storedAny = true, retryFromMs = 5 * MINUTE_MS), outcome)
    }

    @Test
    fun libreCleanupOnlyEmptyExportSignalsRefreshWithoutClearingOutstandingRepair() = runBlocking {
        val coalescer = SensorSyncCoalescer()
        val repairFloor = 4 * MINUTE_MS - 1_000L
        coalescer.recordExportOutcome(
            SERIAL,
            4 * MINUTE_MS,
            ExportOutcome.Failed(parsedCount = 2, storedAny = false, retryFromMs = repairFloor),
        )

        val legacyRow = HistoryReading(
            timestamp = 10 * MINUTE_MS,
            sensorSerial = SERIAL,
            value = 0f,
            rawValue = 115f,
            rate = null,
            source = GlucoseReadingSource.SENSOR,
        )
        var removedCount = 0
        val outcome = NativeWindowSyncRunner.writeNativeHistoryWindow(
            roomSerial = SERIAL,
            readingSource = GlucoseReadingSource.SENSOR,
            rawHistory = LongArray(0),
            startSec = 5 * 60L,
            historyTimestamps = setOf(10 * MINUTE_MS),
            storeChunk = { throw AssertionError("no chunks expected for empty export") },
            loadStoredByMinute = { mapOf(ReadingDisplay.minuteOf(legacyRow.timestamp) to legacyRow) },
            removeLeftBehind = { rows ->
                removedCount = rows.size
                rows.size
            },
        )

        assertEquals(1, removedCount)
        assertEquals(ExportOutcome.Empty(storedAny = true), outcome)
        assertTrue("cleanup-only deletion must still request UI refresh", outcome.wroteAny)
        assertEquals(0, outcome.parsed)

        // Recording this Empty(storedAny = true) outcome must NOT clear the outstanding repair floor.
        coalescer.recordExportOutcome(SERIAL, 0L, outcome)
        assertEquals(repairFloor, coalescer.effectiveStartMs(SERIAL, 60 * MINUTE_MS))
    }

    @Test
    fun successfulNoOpAcknowledgesBucketWithoutBusySpin() = runBlocking {
        val coalescer = SensorSyncCoalescer()
        val samples = listOf((8 * 60L) to 1150, (10 * 60L) to 1160)
        var runs = 0

        val initial = coalescer.enqueueLive(SERIAL, 10 * MINUTE_MS)!!
        NativeWindowSyncRunner.drainSync(
            serial = SERIAL,
            initialRun = initial,
            coalescer = coalescer,
            syncWindow = { startMs ->
                runs++
                writeSamples(samples, startMs) { HistoryRepository.BucketReplaceOutcome.NOTHING_TO_STORE }
            },
            delayMs = { throw AssertionError("No-op must not delay") },
        )
        assertEquals(1, runs)
        assertNull(coalescer.enqueueLive(SERIAL, 10 * MINUTE_MS))
        assertEquals(NO_OP.parsed, 5)
    }

    @Test
    fun cappedFailuresUseBoundedBackoffAndPreserveEarlierPendingWindow() = runBlocking {
        val coalescer = SensorSyncCoalescer()
        val delays = mutableListOf<Long>()
        var attempts = 0

        val initial = coalescer.enqueueWindow(SERIAL, 50 * MINUTE_MS)!!
        NativeWindowSyncRunner.drainSync(
            serial = SERIAL,
            initialRun = initial,
            coalescer = coalescer,
            syncWindow = { startMs ->
                attempts++
                val pending = if (attempts == NativeWindowSyncRunner.MAX_CONSECUTIVE_FAILED_FOLLOWUPS) {
                    10 * MINUTE_MS
                } else {
                    50 * MINUTE_MS
                }
                coalescer.enqueueWindow(SERIAL, pending)
                ExportOutcome.Failed(parsedCount = 3, storedAny = false, retryFromMs = startMs)
            },
            delayMs = { delays.add(it) },
        )

        assertEquals(NativeWindowSyncRunner.MAX_CONSECUTIVE_FAILED_FOLLOWUPS, attempts)
        assertEquals(listOf(1_000L, 2_000L), delays)
        // Both window and live triggers see the preserved earlier 10m pending start.
        assertEquals(SensorSyncCoalescer.SyncRun(10 * MINUTE_MS, 80 * MINUTE_MS), coalescer.enqueueLive(SERIAL, 80 * MINUTE_MS))
    }

    @Test
    fun abortReleasesRunningStateAndPreservesActiveOrPendingStart() {
        val coalescer = SensorSyncCoalescer()

        val first = coalescer.enqueueLive(SERIAL, 10 * MINUTE_MS)
        assertEquals(SensorSyncCoalescer.SyncRun(5 * MINUTE_MS, 10 * MINUTE_MS), first)
        coalescer.abort(SERIAL)
        assertEquals(SensorSyncCoalescer.SyncRun(5 * MINUTE_MS, 10 * MINUTE_MS), coalescer.enqueueLive(SERIAL, 10 * MINUTE_MS))

        assertNull(coalescer.enqueueWindow(SERIAL, 3 * MINUTE_MS))
        coalescer.abort(SERIAL, activeStartMs = 5 * MINUTE_MS)
        assertEquals(SensorSyncCoalescer.SyncRun(3 * MINUTE_MS, null), coalescer.enqueueWindow(SERIAL, 20 * MINUTE_MS))
    }

    @Test
    fun olderSuccessfulCatchUpCannotEraseNewerFullResyncFailure() = runBlocking {
        val coalescer = SensorSyncCoalescer()

        // 1. Direct generation guard: catch-up starts at 10m before any failure (gen 0).
        val catchUp = coalescer.enqueueWindow(SERIAL, 10 * MINUTE_MS)!!
        val catchUpGen = coalescer.repairGeneration(SERIAL)

        // Full resync fails later at 20m (advancing repairGeneration to 1).
        coalescer.recordExportOutcome(
            SERIAL,
            0L,
            ExportOutcome.Failed(parsedCount = 10, storedAny = true, retryFromMs = 20 * MINUTE_MS - 1_000L),
        )

        // Older catch-up completes with Success (start 10m <= 20m - 1s) but stale generation:
        // must NOT erase the newer failure's repair floor.
        assertNull(coalescer.complete(SERIAL, catchUp, STORED, observedRepairGeneration = catchUpGen))
        assertEquals(20 * MINUTE_MS - 1_000L, coalescer.effectiveStartMs(SERIAL, 400 * MINUTE_MS))

        // 2. drainSync also records completion inside withGate, while backoff runs outside withGate.
        val gate = Mutex()
        var gateHeldDuringDelay = false
        val run = coalescer.enqueueLive(SERIAL, 400 * MINUTE_MS)!!
        assertEquals(20 * MINUTE_MS - 1_000L, run.startMs)
        NativeWindowSyncRunner.drainSync(
            serial = SERIAL,
            initialRun = run,
            coalescer = coalescer,
            withGate = { block -> gate.withLock { block() } },
            syncWindow = { startMs ->
                assertTrue("gate must be held during export", gate.isLocked)
                ExportOutcome.Failed(parsedCount = 2, storedAny = false, retryFromMs = startMs)
            },
            delayMs = {
                gateHeldDuringDelay = gate.isLocked
            },
        )
        assertTrue("backoff delay must never hold syncGate", !gateHeldDuringDelay)
    }
}
