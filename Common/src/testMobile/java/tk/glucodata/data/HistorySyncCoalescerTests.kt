package tk.glucodata.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

        val STORED_RESULT = WindowSyncResult(
            parsedCount = 5,
            storedAny = true,
            failedAny = false,
        )
        val EMPTY_CLEAN_RESULT = WindowSyncResult(
            parsedCount = 0,
            storedAny = false,
            failedAny = false,
        )
        val NO_OP_RESULT = WindowSyncResult(
            parsedCount = 5,
            storedAny = false,
            failedAny = false,
        )
    }

    /** Matches native `getGlucoseHistoryForSensor`: strictly `timeSec > startSec`. */
    private fun exportStrictlyAfter(allSamples: List<Pair<Long, Int>>, startSec: Long): LongArray {
        val filtered = allSamples.filter { (timeSec, _) -> timeSec > startSec }
        val out = LongArray(filtered.size * 3)
        filtered.forEachIndexed { idx, (timeSec, mgdlTenths) ->
            out[idx * 3] = timeSec
            out[idx * 3 + 1] = mgdlTenths.toLong()
            out[idx * 3 + 2] = mgdlTenths.toLong()
        }
        return out
    }

    @Test
    fun recentSyncCoalescesConcurrentBurstsToLatestBucketWithoutDropping() {
        val coalescer = SensorSyncCoalescer()

        val first = coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS)
        assertEquals(SensorSyncCoalescer.RecentRun(10 * MINUTE_MS, null), first)

        // Newer ticks arriving while the first sync is in flight are queued, not dropped.
        assertNull(coalescer.enqueueRecent(SERIAL, 11 * MINUTE_MS))
        assertNull(coalescer.enqueueRecent(SERIAL, 13 * MINUTE_MS))
        assertNull(coalescer.enqueueRecent(SERIAL, 12 * MINUTE_MS))

        val followUp = coalescer.completeRecent(SERIAL, 5 * MINUTE_MS, 10 * MINUTE_MS, STORED_RESULT)
        assertEquals(SensorSyncCoalescer.RecentRun(13 * MINUTE_MS, 10 * MINUTE_MS), followUp)

        assertNull(coalescer.completeRecent(SERIAL, 8 * MINUTE_MS, 13 * MINUTE_MS, STORED_RESULT))
        // Already synced through minute 13; duplicate/older ticks are ignored.
        assertNull(coalescer.enqueueRecent(SERIAL, 13 * MINUTE_MS))
        assertNull(coalescer.enqueueRecent(SERIAL, 12 * MINUTE_MS))
    }

    @Test
    fun recentSyncDoesNotAdvanceBucketWhenNoReadingsWereSynced() {
        val coalescer = SensorSyncCoalescer()

        val first = coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS)
        assertEquals(SensorSyncCoalescer.RecentRun(10 * MINUTE_MS, null), first)
        assertNull(coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS))

        val retry = coalescer.completeRecent(SERIAL, 5 * MINUTE_MS, 10 * MINUTE_MS, EMPTY_CLEAN_RESULT)
        assertEquals(SensorSyncCoalescer.RecentRun(10 * MINUTE_MS, null), retry)
        assertNull(coalescer.completeRecent(SERIAL, 5 * MINUTE_MS, 10 * MINUTE_MS, STORED_RESULT))
        assertNull(coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS))
    }

    @Test
    fun fullyFailedWritePerformsOneBoundedDelayedRetryThenAllowsSameBucketRetry() = runBlocking {
        val coalescer = SensorSyncCoalescer()
        val allSamples = listOf(
            (6 * 60L) to 1200, // exact minute boundary
            (8 * 60L + 15L) to 1210,
            (10 * 60L + 15L) to 1220,
        )
        val starts = mutableListOf<Long>()
        val delays = mutableListOf<Long>()
        var failWrites = true

        val initial = coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS)
        assertNotNull(initial)
        NativeWindowSyncRunner.drainRecentSync(
            serial = SERIAL,
            initialRequest = initial!!,
            coalescer = coalescer,
            syncWindow = { startMs ->
                starts.add(startMs)
                NativeWindowSyncRunner.writeNativeHistoryWindow(
                    roomSerial = SERIAL,
                    readingSource = GlucoseReadingSource.CLONE_LOCAL_ICE,
                    rawHistory = exportStrictlyAfter(allSamples, startMs / 1000L),
                    startSec = startMs / 1000L,
                    chunkSize = 2,
                    storeChunk = {
                        if (failWrites) HistoryRepository.BucketReplaceOutcome.FAILED
                        else HistoryRepository.BucketReplaceOutcome.STORED
                    },
                )
            },
            delayMs = { delays.add(it) },
        )
        // Initial attempt + exactly 1 bounded delayed retry without concurrent traffic.
        assertEquals(listOf(5 * MINUTE_MS, 5 * MINUTE_MS), starts)
        assertEquals(listOf(1_000L), delays)

        // Same-bucket retry MUST be accepted and carry exclusive floorSec - 1 (6m - 1s).
        failWrites = false
        val retry = coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS)
        assertEquals(
            SensorSyncCoalescer.RecentRun(
                bucketMs = 10 * MINUTE_MS,
                previousBucketMs = null,
                retryFromMs = 6 * MINUTE_MS - 1_000L,
            ),
            retry,
        )
        NativeWindowSyncRunner.drainRecentSync(
            serial = SERIAL,
            initialRequest = retry!!,
            coalescer = coalescer,
            syncWindow = { startMs ->
                starts.add(startMs)
                NativeWindowSyncRunner.writeNativeHistoryWindow(
                    roomSerial = SERIAL,
                    readingSource = GlucoseReadingSource.CLONE_LOCAL_ICE,
                    rawHistory = exportStrictlyAfter(allSamples, startMs / 1000L),
                    startSec = startMs / 1000L,
                    chunkSize = 2,
                    storeChunk = { HistoryRepository.BucketReplaceOutcome.STORED },
                )
            },
            delayMs = { delays.add(it) },
        )
        assertEquals(listOf(5 * MINUTE_MS, 5 * MINUTE_MS, 5 * MINUTE_MS), starts)
        assertNull(coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS))
    }

    @Test
    fun exclusiveBoundaryRetryRetrievesExactMinuteSampleUnderStrictTimeGreaterThanStart() = runBlocking {
        val coalescer = SensorSyncCoalescer()
        // Exact minute boundary sample at 6m:00s (360s) in chunk 1, later sample at 8m:00s (480s) in chunk 2.
        val allSamples = listOf(
            (6 * 60L) to 1180,
            (8 * 60L) to 1220,
            (50 * 60L) to 1250,
        )
        val storedTimestamps = mutableListOf<Long>()
        var failBoundaryChunk = true

        // Explicit historical catch-up fails on the exact-minute sample at 6m:00s
        // while chunk 2 (8m:00s) commits.
        val windowStart = coalescer.enqueueWindow(SERIAL, 5 * MINUTE_MS)!!
        NativeWindowSyncRunner.drainWindowSync(
            serial = SERIAL,
            initialStartMs = windowStart,
            coalescer = coalescer,
            syncWindow = { startMs ->
                NativeWindowSyncRunner.writeNativeHistoryWindow(
                    roomSerial = SERIAL,
                    readingSource = GlucoseReadingSource.CLONE_TURN,
                    rawHistory = exportStrictlyAfter(allSamples, startMs / 1000L),
                    startSec = startMs / 1000L,
                    chunkSize = 1,
                    storeChunk = { chunk ->
                        if (failBoundaryChunk && chunk.any { it.timestamp == 6 * MINUTE_MS }) {
                            HistoryRepository.BucketReplaceOutcome.FAILED
                        } else {
                            storedTimestamps.addAll(chunk.map { it.timestamp })
                            HistoryRepository.BucketReplaceOutcome.STORED
                        }
                    },
                )
            },
            delayMs = {},
        )

        // Later ordinary live tick at minute 50 (>30m later) pulls back to 6m - 1s
        // without re-flooring, so `timeSec > 359` retrieves the exact 360s sample!
        failBoundaryChunk = false
        val observedStarts = mutableListOf<Long>()
        val liveRun = coalescer.enqueueRecent(SERIAL, 50 * MINUTE_MS)
        assertEquals(
            SensorSyncCoalescer.RecentRun(
                bucketMs = 50 * MINUTE_MS,
                previousBucketMs = null,
                retryFromMs = 6 * MINUTE_MS - 1_000L,
            ),
            liveRun,
        )
        NativeWindowSyncRunner.drainRecentSync(
            serial = SERIAL,
            initialRequest = liveRun!!,
            coalescer = coalescer,
            syncWindow = { startMs ->
                observedStarts.add(startMs)
                NativeWindowSyncRunner.writeNativeHistoryWindow(
                    roomSerial = SERIAL,
                    readingSource = GlucoseReadingSource.CLONE_TURN,
                    rawHistory = exportStrictlyAfter(allSamples, startMs / 1000L),
                    startSec = startMs / 1000L,
                    chunkSize = 1,
                    storeChunk = { chunk ->
                        storedTimestamps.addAll(chunk.map { it.timestamp })
                        HistoryRepository.BucketReplaceOutcome.STORED
                    },
                )
            },
            delayMs = {},
        )

        assertEquals(listOf(6 * MINUTE_MS - 1_000L), observedStarts)
        assertTrue("exact boundary sample at 6m:00s must be recovered", 6 * MINUTE_MS in storedTimestamps)
        assertNull(coalescer.enqueueRecent(SERIAL, 50 * MINUTE_MS))
    }

    @Test
    fun unexplainedEmptyOrNullExportDoesNotClearSharedRepairFloorAndDoesNotBusySpin() = runBlocking {
        val coalescer = SensorSyncCoalescer()
        // Explicit catch-up fails at 10m (stored as exclusive 10m - 1s).
        val failed = WindowSyncResult(
            parsedCount = 4,
            storedAny = true,
            failedAny = true,
            earliestFailedStartMs = 10 * MINUTE_MS - 1_000L,
        )
        assertEquals(10 * MINUTE_MS, coalescer.enqueueWindow(SERIAL, 10 * MINUTE_MS))
        assertNull(coalescer.completeWindow(SERIAL, 10 * MINUTE_MS, failed, allowAutoRetry = false))

        // Ordinary live tick receives an unexplained empty export: runs once, does NOT spin,
        // and MUST NOT clear the shared repair floor.
        var emptyRuns = 0
        val liveEmpty = coalescer.enqueueRecent(SERIAL, 60 * MINUTE_MS)!!
        assertEquals(10 * MINUTE_MS - 1_000L, liveEmpty.retryFromMs)
        NativeWindowSyncRunner.drainRecentSync(
            serial = SERIAL,
            initialRequest = liveEmpty,
            coalescer = coalescer,
            syncWindow = {
                emptyRuns++
                EMPTY_CLEAN_RESULT
            },
            delayMs = {},
        )
        assertEquals(1, emptyRuns)

        // Null export from full/incremental lane also must not clear the shared repair floor.
        assertEquals(10 * MINUTE_MS - 1_000L, coalescer.effectiveStartMs(SERIAL, 40 * MINUTE_MS))
        coalescer.recordExportOutcome(
            SERIAL,
            10 * MINUTE_MS - 1_000L,
            WindowSyncResult(parsedCount = 0, storedAny = false, failedAny = false, nativeLoaded = false),
        )
        assertEquals(10 * MINUTE_MS - 1_000L, coalescer.effectiveStartMs(SERIAL, 40 * MINUTE_MS))

        // Second sensor remains completely independent.
        assertEquals(40 * MINUTE_MS, coalescer.effectiveStartMs(OTHER_SERIAL, 40 * MINUTE_MS))
        assertEquals(
            SensorSyncCoalescer.RecentRun(60 * MINUTE_MS, null, retryFromMs = null),
            coalescer.enqueueRecent(OTHER_SERIAL, 60 * MINUTE_MS),
        )

        // Durable incremental export covering <= repair floor clears the shared floor.
        coalescer.recordExportOutcome(SERIAL, 10 * MINUTE_MS - 1_000L, STORED_RESULT)
        assertEquals(40 * MINUTE_MS, coalescer.effectiveStartMs(SERIAL, 40 * MINUTE_MS))
    }

    @Test
    fun libreFailedChunkRetainsOriginalExportStartWhenCleanupIsSkipped() = runBlocking {
        val allSamples = listOf(
            (10 * 60L) to 1100,
            (15 * 60L) to 1150,
            (20 * 60L) to 1200,
        )
        var chunkIndex = 0
        val result = NativeWindowSyncRunner.writeNativeHistoryWindow(
            roomSerial = SERIAL,
            readingSource = GlucoseReadingSource.SENSOR,
            rawHistory = exportStrictlyAfter(allSamples, 5 * 60L),
            startSec = 5 * 60L,
            historyTimestamps = setOf(10 * MINUTE_MS, 20 * MINUTE_MS),
            chunkSize = 1,
            storeChunk = {
                val outcome = if (chunkIndex == 2) {
                    HistoryRepository.BucketReplaceOutcome.FAILED
                } else {
                    HistoryRepository.BucketReplaceOutcome.STORED
                }
                chunkIndex++
                outcome
            },
        )
        assertTrue(result.failedAny)
        assertFalse(result.durableProgress)
        // Chunk 3 failed at minute 20, skipping Libre cleanup from 5m; must retain 5m!
        assertEquals(5 * MINUTE_MS, result.earliestFailedStartMs)
    }

    @Test
    fun successfulNoOpAcknowledgesBucketAndDoesNotBusySpin() = runBlocking {
        val coalescer = SensorSyncCoalescer()
        val samples = listOf(
            (8 * 60L) to 1150,
            (10 * 60L) to 1160,
        )
        var runs = 0

        val initial = coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS)!!
        NativeWindowSyncRunner.drainRecentSync(
            serial = SERIAL,
            initialRequest = initial,
            coalescer = coalescer,
            syncWindow = { startMs ->
                runs++
                NativeWindowSyncRunner.writeNativeHistoryWindow(
                    roomSerial = SERIAL,
                    readingSource = GlucoseReadingSource.CLONE_LOCAL_ICE,
                    rawHistory = exportStrictlyAfter(samples, startMs / 1000L),
                    startSec = startMs / 1000L,
                    storeChunk = { HistoryRepository.BucketReplaceOutcome.NOTHING_TO_STORE },
                )
            },
            delayMs = {},
        )
        assertEquals(1, runs)
        assertNull(coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS))

        // Clean empty native window finishes in one pass without spinning,
        // while allowing a later trigger for the same bucket once data arrives.
        var emptyRuns = 0
        val emptyRun = coalescer.enqueueRecent(SERIAL, 11 * MINUTE_MS)!!
        NativeWindowSyncRunner.drainRecentSync(
            serial = SERIAL,
            initialRequest = emptyRun,
            coalescer = coalescer,
            syncWindow = {
                emptyRuns++
                EMPTY_CLEAN_RESULT
            },
            delayMs = {},
        )
        assertEquals(1, emptyRuns)

        val retryNoOp = coalescer.enqueueRecent(SERIAL, 11 * MINUTE_MS)
        assertEquals(SensorSyncCoalescer.RecentRun(11 * MINUTE_MS, 10 * MINUTE_MS), retryNoOp)
        NativeWindowSyncRunner.drainRecentSync(
            serial = SERIAL,
            initialRequest = retryNoOp!!,
            coalescer = coalescer,
            syncWindow = { NO_OP_RESULT },
            delayMs = {},
        )
        assertNull(coalescer.enqueueRecent(SERIAL, 11 * MINUTE_MS))
    }

    @Test
    fun failedFollowUpsUseBoundedBackoffAndCapConsecutiveRetries() = runBlocking {
        val coalescer = SensorSyncCoalescer()
        val delays = mutableListOf<Long>()
        var attempts = 0

        val initial = coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS)!!
        NativeWindowSyncRunner.drainRecentSync(
            serial = SERIAL,
            initialRequest = initial,
            coalescer = coalescer,
            syncWindow = { startMs ->
                attempts++
                coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS)
                WindowSyncResult(
                    parsedCount = 3,
                    storedAny = false,
                    failedAny = true,
                    earliestFailedStartMs = startMs,
                )
            },
            delayMs = { delays.add(it) },
        )

        assertEquals(NativeWindowSyncRunner.MAX_CONSECUTIVE_FAILED_FOLLOWUPS, attempts)
        assertEquals(listOf(1_000L, 2_000L), delays)
        val nextTrigger = coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS)
        assertEquals(
            SensorSyncCoalescer.RecentRun(
                bucketMs = 10 * MINUTE_MS,
                previousBucketMs = null,
                retryFromMs = 5 * MINUTE_MS,
            ),
            nextTrigger,
        )
    }

    @Test
    fun windowSyncCappedFailuresRetainEarlierPendingCatchUpRequest() = runBlocking {
        val coalescer = SensorSyncCoalescer()
        val delays = mutableListOf<Long>()
        var attempts = 0

        val initial = coalescer.enqueueWindow(SERIAL, 50 * MINUTE_MS)!!
        NativeWindowSyncRunner.drainWindowSync(
            serial = SERIAL,
            initialStartMs = initial,
            coalescer = coalescer,
            syncWindow = { startMs ->
                attempts++
                val pendingRequest = if (attempts == NativeWindowSyncRunner.MAX_CONSECUTIVE_FAILED_FOLLOWUPS) {
                    10 * MINUTE_MS
                } else {
                    50 * MINUTE_MS
                }
                coalescer.enqueueWindow(SERIAL, pendingRequest)
                WindowSyncResult(
                    parsedCount = 3,
                    storedAny = false,
                    failedAny = true,
                    earliestFailedStartMs = startMs,
                )
            },
            delayMs = { delays.add(it) },
        )

        assertEquals(NativeWindowSyncRunner.MAX_CONSECUTIVE_FAILED_FOLLOWUPS, attempts)
        assertEquals(listOf(1_000L, 2_000L), delays)
        // Next trigger (window OR live tick) recovers the earlier 10m pending request.
        assertEquals(10 * MINUTE_MS, coalescer.enqueueWindow(SERIAL, 80 * MINUTE_MS))
    }

    @Test
    fun abortReleasesInProgressStateAndPreservesOptionalFailedStart() {
        val coalescer = SensorSyncCoalescer()

        assertEquals(
            SensorSyncCoalescer.RecentRun(10 * MINUTE_MS, null),
            coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS),
        )
        coalescer.abortRecent(SERIAL)
        assertEquals(
            SensorSyncCoalescer.RecentRun(10 * MINUTE_MS, null),
            coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS),
        )
        coalescer.abortRecent(SERIAL, failedStartMs = 4 * MINUTE_MS - 1_000L)
        assertEquals(
            SensorSyncCoalescer.RecentRun(10 * MINUTE_MS, null, retryFromMs = 4 * MINUTE_MS - 1_000L),
            coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS),
        )

        // Shared repair floor is visible across lanes; use a fresh coalescer for clean window abort.
        val windowCoalescer = SensorSyncCoalescer()
        assertEquals(5 * MINUTE_MS, windowCoalescer.enqueueWindow(SERIAL, 5 * MINUTE_MS))
        windowCoalescer.abortWindow(SERIAL)
        assertEquals(5 * MINUTE_MS, windowCoalescer.enqueueWindow(SERIAL, 5 * MINUTE_MS))
        windowCoalescer.abortWindow(SERIAL, failedStartMs = 5 * MINUTE_MS - 1_000L)
        assertEquals(5 * MINUTE_MS - 1_000L, windowCoalescer.enqueueWindow(SERIAL, 20 * MINUTE_MS))
    }

    @Test
    fun windowSyncResultFlagsDistinguishDurableProgressFailureAndUnloaded() {
        assertTrue(STORED_RESULT.durableProgress)
        assertTrue(STORED_RESULT.clean)

        assertTrue(NO_OP_RESULT.durableProgress)
        assertTrue(NO_OP_RESULT.clean)

        assertFalse(EMPTY_CLEAN_RESULT.durableProgress)
        assertTrue(EMPTY_CLEAN_RESULT.clean)

        val failed = WindowSyncResult(parsedCount = 4, storedAny = true, failedAny = true, earliestFailedStartMs = 59_000L)
        assertFalse(failed.durableProgress)
        assertFalse(failed.clean)

        val unloaded = WindowSyncResult(parsedCount = 0, storedAny = false, failedAny = false, nativeLoaded = false)
        assertFalse(unloaded.durableProgress)
        assertFalse(unloaded.clean)
    }
}
