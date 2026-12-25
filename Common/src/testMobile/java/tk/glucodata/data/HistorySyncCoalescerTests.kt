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

    private fun rawSamples(vararg minuteValues: Pair<Long, Int>): LongArray {
        val out = LongArray(minuteValues.size * 3)
        minuteValues.forEachIndexed { idx, (timeSec, mgdlTenths) ->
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
    fun fullyFailedWriteRetainsFailedWindowAndAllowsSameBucketRetry() = runBlocking {
        val coalescer = SensorSyncCoalescer()
        val raw = rawSamples(
            (6 * 60L + 15L) to 1200,
            (8 * 60L + 15L) to 1210,
            (10 * 60L + 15L) to 1220,
        )
        val starts = mutableListOf<Long>()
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
                    rawHistory = raw,
                    startSec = startMs / 1000L,
                    chunkSize = 2,
                    storeChunk = {
                        if (failWrites) HistoryRepository.BucketReplaceOutcome.FAILED
                        else HistoryRepository.BucketReplaceOutcome.STORED
                    },
                )
            },
            delayMs = {},
        )
        // Did not spin on its own after failure.
        assertEquals(listOf(5 * MINUTE_MS), starts)

        // Same-bucket retry MUST be accepted (not rejected despite parsedCount > 0)
        // and carries the earliest failed chunk minute bucket (minute 6).
        failWrites = false
        val retry = coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS)
        assertEquals(
            SensorSyncCoalescer.RecentRun(
                bucketMs = 10 * MINUTE_MS,
                previousBucketMs = null,
                retryFromMs = 6 * MINUTE_MS,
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
                    rawHistory = raw,
                    startSec = startMs / 1000L,
                    chunkSize = 2,
                    storeChunk = { HistoryRepository.BucketReplaceOutcome.STORED },
                )
            },
            delayMs = {},
        )
        assertEquals(listOf(5 * MINUTE_MS, 5 * MINUTE_MS), starts)
        // Once durably stored, identical same-bucket retry is suppressed.
        assertNull(coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS))
    }

    @Test
    fun partialMixedWriteRetainsEarliestFailedWindowAcrossSameBucketAndLaterRetries() = runBlocking {
        val coalescer = SensorSyncCoalescer()
        // 4 samples across 4 distinct minutes with chunkSize=2 -> 2 chunks:
        // chunk 1: minutes 6-7, chunk 2: minutes 8-10.
        val raw = rawSamples(
            (6 * 60L + 20L) to 1100,
            (7 * 60L + 20L) to 1110,
            (8 * 60L + 20L) to 1120,
            (10 * 60L + 20L) to 1130,
        )

        // Case A: Chunk 1 STORED, Chunk 2 FAILED -> earliest failed bucket is minute 8.
        val first = coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS)!!
        var chunkIndex = 0
        NativeWindowSyncRunner.drainRecentSync(
            serial = SERIAL,
            initialRequest = first,
            coalescer = coalescer,
            syncWindow = { startMs ->
                NativeWindowSyncRunner.writeNativeHistoryWindow(
                    roomSerial = SERIAL,
                    readingSource = GlucoseReadingSource.CLONE_LOCAL_ICE,
                    rawHistory = raw,
                    startSec = startMs / 1000L,
                    chunkSize = 2,
                    storeChunk = {
                        val outcome = if (chunkIndex == 0) {
                            HistoryRepository.BucketReplaceOutcome.STORED
                        } else {
                            HistoryRepository.BucketReplaceOutcome.FAILED
                        }
                        chunkIndex++
                        outcome
                    },
                )
            },
            delayMs = {},
        )

        // Same-bucket retry MUST be accepted and retain minute 8.
        val sameBucketRetry = coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS)
        assertEquals(
            SensorSyncCoalescer.RecentRun(
                bucketMs = 10 * MINUTE_MS,
                previousBucketMs = null,
                retryFromMs = 8 * MINUTE_MS,
            ),
            sameBucketRetry,
        )

        // Case B: Suppose on retry, Chunk 1 (min 6) FAILS and Chunk 2 (min 8-10) SUCCEEDS ->
        // earliest failed window must move back to minute 6 and NOT be lost.
        chunkIndex = 0
        NativeWindowSyncRunner.drainRecentSync(
            serial = SERIAL,
            initialRequest = sameBucketRetry!!,
            coalescer = coalescer,
            syncWindow = { startMs ->
                NativeWindowSyncRunner.writeNativeHistoryWindow(
                    roomSerial = SERIAL,
                    readingSource = GlucoseReadingSource.CLONE_LOCAL_ICE,
                    rawHistory = raw,
                    startSec = startMs / 1000L,
                    chunkSize = 2,
                    storeChunk = {
                        val outcome = if (chunkIndex == 0) {
                            HistoryRepository.BucketReplaceOutcome.FAILED
                        } else {
                            HistoryRepository.BucketReplaceOutcome.STORED
                        }
                        chunkIndex++
                        outcome
                    },
                )
            },
            delayMs = {},
        )

        // Even if the next trigger arrives 50 minutes later (beyond the 30-minute
        // normal lookback cap), the retained earliest failed window (minute 6)
        // is still preserved until a clean run succeeds.
        val laterTrigger = coalescer.enqueueRecent(SERIAL, 60 * MINUTE_MS)
        assertEquals(
            SensorSyncCoalescer.RecentRun(
                bucketMs = 60 * MINUTE_MS,
                previousBucketMs = null,
                retryFromMs = 6 * MINUTE_MS,
            ),
            laterTrigger,
        )
        val observedStarts = mutableListOf<Long>()
        NativeWindowSyncRunner.drainRecentSync(
            serial = SERIAL,
            initialRequest = laterTrigger!!,
            coalescer = coalescer,
            syncWindow = { startMs ->
                observedStarts.add(startMs)
                NativeWindowSyncRunner.writeNativeHistoryWindow(
                    roomSerial = SERIAL,
                    readingSource = GlucoseReadingSource.CLONE_LOCAL_ICE,
                    rawHistory = raw,
                    startSec = startMs / 1000L,
                    chunkSize = 2,
                    storeChunk = { HistoryRepository.BucketReplaceOutcome.STORED },
                )
            },
            delayMs = {},
        )
        assertEquals(listOf(6 * MINUTE_MS), observedStarts)
        // Clean completion clears retained failure and advances durable bucket to 60m.
        assertNull(coalescer.enqueueRecent(SERIAL, 60 * MINUTE_MS))
    }

    @Test
    fun successfulNoOpAcknowledgesBucketAndDoesNotBusySpin() = runBlocking {
        val coalescer = SensorSyncCoalescer()
        val raw = rawSamples(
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
                    rawHistory = raw,
                    startSec = startMs / 1000L,
                    storeChunk = { HistoryRepository.BucketReplaceOutcome.NOTHING_TO_STORE },
                )
            },
            delayMs = {},
        )
        assertEquals(1, runs)
        assertNull(coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS))

        // Clean empty native window also finishes in one pass without spinning,
        // while still allowing a later trigger for the same bucket once data arrives.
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
                // Simulate a storm of triggers arriving during each failed attempt.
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
        // Retained failed window is still available for the next external trigger.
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
    fun windowSyncCoalescesConcurrentRequestsAndRetainsFailedStart() {
        val coalescer = SensorSyncCoalescer()

        assertEquals(50 * MINUTE_MS, coalescer.enqueueWindow(SERIAL, 50 * MINUTE_MS))
        // Concurrent catch-up windows collapse to the earliest requested start.
        assertNull(coalescer.enqueueWindow(SERIAL, 40 * MINUTE_MS))
        assertNull(coalescer.enqueueWindow(SERIAL, 20 * MINUTE_MS))
        assertNull(coalescer.enqueueWindow(SERIAL, 35 * MINUTE_MS))

        assertEquals(20 * MINUTE_MS, coalescer.completeWindow(SERIAL, 50 * MINUTE_MS, STORED_RESULT))
        // Partial failure at minute 25 retains minute 25 for the next trigger.
        val partialFailure = WindowSyncResult(
            parsedCount = 10,
            storedAny = true,
            failedAny = true,
            earliestFailedStartMs = 25 * MINUTE_MS,
        )
        assertNull(coalescer.completeWindow(SERIAL, 20 * MINUTE_MS, partialFailure))

        // Next trigger asking for minute 60 is pulled back to the retained failed window (minute 25).
        assertEquals(25 * MINUTE_MS, coalescer.enqueueWindow(SERIAL, 60 * MINUTE_MS))
        assertNull(coalescer.completeWindow(SERIAL, 25 * MINUTE_MS, STORED_RESULT))

        // After clean completion, subsequent request uses its own start time.
        assertEquals(60 * MINUTE_MS, coalescer.enqueueWindow(SERIAL, 60 * MINUTE_MS))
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
                // On the final capped attempt, an older catch-up request (10m) arrives
                // while the newer failed range (50m) is running.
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
        // Next trigger must recover the earlier 10m pending request, not lose it to 50m.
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
        coalescer.abortRecent(SERIAL, failedStartMs = 4 * MINUTE_MS)
        assertEquals(
            SensorSyncCoalescer.RecentRun(10 * MINUTE_MS, null, retryFromMs = 4 * MINUTE_MS),
            coalescer.enqueueRecent(SERIAL, 10 * MINUTE_MS),
        )

        assertEquals(5 * MINUTE_MS, coalescer.enqueueWindow(SERIAL, 5 * MINUTE_MS))
        coalescer.abortWindow(SERIAL)
        assertEquals(5 * MINUTE_MS, coalescer.enqueueWindow(SERIAL, 5 * MINUTE_MS))
        coalescer.abortWindow(SERIAL, failedStartMs = 5 * MINUTE_MS)
        assertEquals(5 * MINUTE_MS, coalescer.enqueueWindow(SERIAL, 20 * MINUTE_MS))
    }

    @Test
    fun windowSyncResultFlagsDistinguishDurableProgressFailureAndUnloaded() {
        assertTrue(STORED_RESULT.durableProgress)
        assertTrue(STORED_RESULT.clean)

        assertTrue(NO_OP_RESULT.durableProgress)
        assertTrue(NO_OP_RESULT.clean)

        assertFalse(EMPTY_CLEAN_RESULT.durableProgress)
        assertTrue(EMPTY_CLEAN_RESULT.clean)

        val failed = WindowSyncResult(parsedCount = 4, storedAny = true, failedAny = true, earliestFailedStartMs = 60_000L)
        assertFalse(failed.durableProgress)
        assertFalse(failed.clean)

        val unloaded = WindowSyncResult(parsedCount = 0, storedAny = false, failedAny = false, nativeLoaded = false)
        assertFalse(unloaded.durableProgress)
        assertFalse(unloaded.clean)
    }
}
