package tk.glucodata.drivers.anytime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gap repair for CT-14, which pushes one record per cadence slot.
 *
 * The 2026-10-27 trace: the app process sat frozen for 30 minutes, the
 * transmitter kept producing, and the next live id arrived as 1956 while the
 * newest stored one was 1946. Reconnect backfill asked from 1958 onwards and the
 * transmitter answered "caught up" — ids 1947..1955 were never requested.
 */
class AnytimeCt2GapRepairTests {

    private val threeHourCap = 60

    @Test
    fun theJumpAfterAFreezeBecomesTheMissingRange() {
        val gap = anytimeReconnectGap(
            highestKnownId = 1946,
            liveId = 1956,
            maxRecords = threeHourCap,
        )

        assertEquals(1947, gap?.fromId)
        assertEquals(1956, gap?.stopBeforeId)
        assertEquals(9, gap?.count)
    }

    @Test
    fun theExpectedNextIdIsNotAGap() {
        assertNull(
            anytimeReconnectGap(
                highestKnownId = 1955,
                liveId = 1956,
                maxRecords = threeHourCap,
            )
        )
    }

    @Test
    fun aRepeatedOrOlderLiveIdIsNotAGap() {
        assertNull(anytimeReconnectGap(highestKnownId = 1956, liveId = 1956, maxRecords = threeHourCap))
        assertNull(anytimeReconnectGap(highestKnownId = 1956, liveId = 1950, maxRecords = threeHourCap))
    }

    @Test
    fun nothingIsKnownBeforeTheFirstLiveId() {
        assertNull(anytimeReconnectGap(highestKnownId = -1, liveId = 1956, maxRecords = threeHourCap))
        assertNull(anytimeReconnectGap(highestKnownId = 1946, liveId = 0, maxRecords = threeHourCap))
    }

    @Test
    fun aVeryLongOutageRepairsTheNewestTailOnly() {
        // Two days of silence: the transmitter has long dropped that history, so
        // asking for it would cost a GATT session per range for nothing.
        val gap = anytimeReconnectGap(
            highestKnownId = 100,
            liveId = 1100,
            maxRecords = threeHourCap,
        )

        assertEquals(1040, gap?.fromId)
        assertEquals(1100, gap?.stopBeforeId)
        assertEquals(threeHourCap, gap?.count)
    }

    @Test
    fun ct5KeepsTheSameAnswerThroughItsOwnSpelling() {
        val viaCt5 = ct5ReconnectGap(highestKnownId = 288, liveId = 291, maxRecords = 480)
        val viaFamilyNeutral = anytimeReconnectGap(highestKnownId = 288, liveId = 291, maxRecords = 480)

        assertEquals(viaFamilyNeutral, viaCt5)
        assertEquals(289, viaCt5?.fromId)
        assertEquals(291, viaCt5?.stopBeforeId)
    }

    @Test
    fun aJumpDuringTheRepairKeepsTheIdsThePassNeverAskedFor() {
        // 100 -> 103 starts a pass that stops before 103. A 103 -> 105 jump widens
        // the envelope mid-pass; 104 was never requested, so finishing the pass
        // must leave it outstanding instead of clearing the whole envelope.
        val remainder = gapRemainder(
            runStopBeforeId = 103,
            reachedId = 103,
            pendingFromId = 100,
            pendingStopBeforeId = 105,
        )

        assertEquals(AnytimeIdRange(103, 105), remainder)
    }

    @Test
    fun aPassThatCoveredEverythingOwesNothing() {
        assertNull(
            gapRemainder(
                runStopBeforeId = 1956,
                reachedId = 1956,
                pendingFromId = 1947,
                pendingStopBeforeId = 1956,
            )
        )
    }

    @Test
    fun anUnservablePassStillOwesTheWiderJump() {
        // The transmitter stopped answering inside the range, but the ids beyond it
        // came from a live push, so they exist and are still worth asking for.
        val remainder = gapRemainder(
            runStopBeforeId = 103,
            reachedId = 101,
            pendingFromId = 100,
            pendingStopBeforeId = 105,
        )

        assertEquals(AnytimeIdRange(103, 105), remainder)
    }

    @Test
    fun aRunningPassCoversTheGapOnlyWhenItStartsEarlyEnoughAndReachesFarEnough() {
        // Older-prefix pass over 0..∞ contains the live gap 100..103.
        assertTrue(backfillCoversRange(nextRequestId = 0, stopBeforeId = Int.MAX_VALUE, fromId = 100, gapStopBeforeId = 103))
        // Forward pass from 103 asks for the gap end, not the gap.
        assertFalse(backfillCoversRange(nextRequestId = 103, stopBeforeId = Int.MAX_VALUE, fromId = 100, gapStopBeforeId = 103))
        // A finite pass that ends inside the gap cannot cover it.
        assertFalse(backfillCoversRange(nextRequestId = 90, stopBeforeId = 102, fromId = 100, gapStopBeforeId = 103))
    }

    @Test
    fun boundedCt2PullsAdvancePastEndOfHistorySentinel() {
        assertTrue(shouldAdvancePastCt2EndOfHistory(isCt2 = true, stopBeforeId = 1430))
        assertTrue(shouldAdvancePastCt2EndOfHistory(isCt2 = true, stopBeforeId = 1394))
        assertFalse(shouldAdvancePastCt2EndOfHistory(isCt2 = true, stopBeforeId = Int.MAX_VALUE))
        assertFalse(shouldAdvancePastCt2EndOfHistory(isCt2 = false, stopBeforeId = 1430))
    }

    @Test
    fun ct2ManualBackfillChecksNewestMissingRunsBeforeOldHole() {
        // Layout mirrors #1217: early hole at id 5 plus two later outage gaps.
        val cached = (0 until 1430).toMutableSet()
        cached.remove(5)
        cached.removeAll(1359..1361)
        cached.removeAll(1386..1393)

        assertEquals(12, countMissingIds(0, 1430, cached))

        val first = nextCt2ManualBackfillChunk(stopBeforeId = 1430, cachedIds = cached, maxRecords = threeHourCap)
        assertEquals(AnytimeIdRange(1386, 1394), first)

        val second = nextCt2ManualBackfillChunk(stopBeforeId = first!!.fromId, cachedIds = cached, maxRecords = threeHourCap)
        assertEquals(AnytimeIdRange(1359, 1362), second)

        val third = nextCt2ManualBackfillChunk(stopBeforeId = second!!.fromId, cachedIds = cached, maxRecords = threeHourCap)
        assertEquals(AnytimeIdRange(5, 6), third)

        assertNull(nextCt2ManualBackfillChunk(stopBeforeId = third!!.fromId, cachedIds = cached, maxRecords = threeHourCap))
    }

    @Test
    fun ct2ManualBackfillCapsLargeMissingSpanToNewestChunk() {
        val cached = ((0..4) + (1001..1429)).toSet()

        assertEquals(
            AnytimeIdRange(941, 1001),
            nextCt2ManualBackfillChunk(stopBeforeId = 1430, cachedIds = cached, maxRecords = threeHourCap),
        )
    }

    @Test
    fun countMissingIdsHandlesBoundaries() {
        assertEquals(0, countMissingIds(-1, 10, emptySet()))
        assertEquals(0, countMissingIds(10, 10, emptySet()))
        assertEquals(0, countMissingIds(10, 5, emptySet()))
        assertEquals(0, countMissingIds(0, 4, setOf(0, 1, 2, 3)))
        assertEquals(2, countMissingIds(0, 4, setOf(0, 2)))
    }

    @Test
    fun ct2EndOfHistoryPausesAfterAmbiguousTimeoutInsteadOfSkippingNextId() {
        assertEquals(
            Ct2EndOfHistoryAction.ADVANCE,
            ct2EndOfHistoryAction(
                isCt2 = true,
                push = false,
                backfillActive = true,
                pullInFlight = true,
                pullStartId = 1386,
                stopBeforeId = 1394,
                sentinelAnswerAmbiguous = false,
            ),
        )
        assertEquals(
            Ct2EndOfHistoryAction.PAUSE_AMBIGUOUS,
            ct2EndOfHistoryAction(
                isCt2 = true,
                push = false,
                backfillActive = true,
                pullInFlight = true,
                pullStartId = 1387,
                stopBeforeId = 1394,
                sentinelAnswerAmbiguous = true,
            ),
        )
        assertEquals(
            Ct2EndOfHistoryAction.IGNORE_LATE,
            ct2EndOfHistoryAction(
                isCt2 = true,
                push = false,
                backfillActive = true,
                pullInFlight = false,
                pullStartId = -1,
                stopBeforeId = 1394,
                sentinelAnswerAmbiguous = true,
            ),
        )
        assertEquals(
            Ct2EndOfHistoryAction.FALL_THROUGH_EMPTY,
            ct2EndOfHistoryAction(
                isCt2 = true,
                push = false,
                backfillActive = true,
                pullInFlight = true,
                pullStartId = 1386,
                stopBeforeId = Int.MAX_VALUE,
                sentinelAnswerAmbiguous = true,
            ),
        )
        assertEquals(
            Ct2EndOfHistoryAction.FALL_THROUGH_EMPTY,
            ct2EndOfHistoryAction(
                isCt2 = false,
                push = false,
                backfillActive = true,
                pullInFlight = true,
                pullStartId = 1386,
                stopBeforeId = 1394,
                sentinelAnswerAmbiguous = false,
            ),
        )
    }

    @Test
    fun ct2ManualBackfillResumesRemainingCursorAfterChunkCompletesBeforeDisconnect() {
        assertTrue(shouldResumeCt2ManualBackfill(isCt2 = true, interruptedFromId = -1, manualNextStopBefore = 1386))
        assertFalse(shouldResumeCt2ManualBackfill(isCt2 = true, interruptedFromId = 1389, manualNextStopBefore = 1386))
        assertFalse(shouldResumeCt2ManualBackfill(isCt2 = true, interruptedFromId = -1, manualNextStopBefore = -1))
        assertFalse(shouldResumeCt2ManualBackfill(isCt2 = true, interruptedFromId = -1, manualNextStopBefore = 0))
        assertFalse(shouldResumeCt2ManualBackfill(isCt2 = false, interruptedFromId = -1, manualNextStopBefore = 1386))
    }

    @Test
    fun duplicateValidReplyFromPreviousChunkDoesNotMatchActiveCt2Request() {
        // Chunk 1386..1393 completed on the first 1393; chunk 1359..1361 is now pulling 1359.
        assertFalse(
            isCt2PullRecordForActiveRequest(
                isCt2 = true,
                backfillActive = true,
                pullInFlight = true,
                pullStartId = 1359,
                recordId = 1393,
            ),
        )
        assertFalse(
            isCt2PullRecordForActiveRequest(
                isCt2 = true,
                backfillActive = true,
                pullInFlight = false,
                pullStartId = -1,
                recordId = 1393,
            ),
        )
        assertTrue(
            isCt2PullRecordForActiveRequest(
                isCt2 = true,
                backfillActive = true,
                pullInFlight = true,
                pullStartId = 1359,
                recordId = 1359,
            ),
        )
        assertTrue(
            isCt2PullRecordForActiveRequest(
                isCt2 = true,
                backfillActive = false,
                pullInFlight = false,
                pullStartId = -1,
                recordId = 1393,
            ),
        )
        assertTrue(
            isCt2PullRecordForActiveRequest(
                isCt2 = false,
                backfillActive = true,
                pullInFlight = true,
                pullStartId = 1359,
                recordId = 1393,
            ),
        )
    }

    @Test
    fun rejectedFramesPreserveUnfinishedChunkInsteadOfJumpingToOlderHole() {
        assertEquals(
            Ct2ManualBackfillContinuation.PRESERVE_AND_STOP,
            ct2ManualBackfillContinuation(
                stopped = false,
                streaming = true,
                rangeCompleted = false,
                hitSentinelCap = false,
            ),
        )
        assertEquals(
            Ct2ManualBackfillContinuation.PRESERVE_AND_STOP,
            ct2ManualBackfillContinuation(
                stopped = false,
                streaming = false,
                rangeCompleted = true,
                hitSentinelCap = false,
            ),
        )
        assertEquals(
            Ct2ManualBackfillContinuation.CLEAR_AND_STOP,
            ct2ManualBackfillContinuation(
                stopped = false,
                streaming = true,
                rangeCompleted = false,
                hitSentinelCap = true,
            ),
        )
        assertEquals(
            Ct2ManualBackfillContinuation.CLEAR_AND_STOP,
            ct2ManualBackfillContinuation(
                stopped = true,
                streaming = false,
                rangeCompleted = true,
                hitSentinelCap = false,
            ),
        )
        assertEquals(
            Ct2ManualBackfillContinuation.START_NEXT_CHUNK,
            ct2ManualBackfillContinuation(
                stopped = false,
                streaming = true,
                rangeCompleted = true,
                hitSentinelCap = false,
            ),
        )
    }

    @Test
    fun pausedCt2GapDoesNotRestartOnLivePushesUntilNextSession() {
        assertFalse(
            shouldStartCt2GapRepair(
                isCt2 = true,
                streaming = true,
                pausedForSession = true,
                fromId = 1386,
                stopBeforeId = 1394,
            ),
        )
        assertTrue(
            shouldStartCt2GapRepair(
                isCt2 = true,
                streaming = true,
                pausedForSession = false,
                fromId = 1386,
                stopBeforeId = 1394,
            ),
        )
        assertFalse(
            shouldStartCt2GapRepair(
                isCt2 = true,
                streaming = false,
                pausedForSession = false,
                fromId = 1386,
                stopBeforeId = 1394,
            ),
        )
    }
}
