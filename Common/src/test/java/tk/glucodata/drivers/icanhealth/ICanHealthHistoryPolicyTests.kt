package tk.glucodata.drivers.icanhealth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ICanHealthHistoryPolicyTests {
    @Test
    fun watchNativeHistoryCanKeepItsOriginPastThePhoneMirrorWindow() {
        val origin = 1_798_000_000L
        val day16 = origin + 16 * 86_400L
        assertTrue(ICanHealthHistoryPolicy.nativeSlotFits(origin, day16, 28 * 1440))
        assertFalse(ICanHealthHistoryPolicy.nativeSlotFits(origin, day16, 15 * 1440))
        assertTrue(ICanHealthHistoryPolicy.nativeSlotFits(origin, origin + 28 * 86_400L - 60, 28 * 1440))
        assertFalse(ICanHealthHistoryPolicy.nativeSlotFits(origin, origin + 28 * 86_400L, 28 * 1440))
        assertFalse(ICanHealthHistoryPolicy.nativeSlotFits(origin, day16, 0))
    }


    @Test
    fun liveGap_tracksThreeMissingI3ReadingsWithoutIncludingTheNewLiveEdge() {
        val gap = ICanHealthHistoryPolicy.liveGapBetween(300, 312, 3)!!

        assertEquals(303, gap.startSequence)
        assertEquals(312, gap.endSequenceExclusive)
        assertTrue(gap.contains(303))
        assertTrue(gap.contains(306))
        assertTrue(gap.contains(309))
        assertFalse(gap.contains(304))
        assertFalse(gap.contains(312))
    }

    @Test
    fun automaticStart_prefersInteriorGapAfterLiveTailHasAlreadyAdvanced() {
        val gap = ICanHealthHistoryPolicy.liveGapBetween(300, 312, 3)

        assertEquals(
            303,
            ICanHealthHistoryPolicy.automaticGlucoseHistoryStartSequence(
                readingIntervalMinutes = 3,
                currentSequence = 312,
                latestKnownSequence = 312,
                firstMissingSequence = gap?.startSequence,
            )
        )
    }

    @Test
    fun automaticStart_withoutGapStillSkipsAnAlreadyCoveredTail() {
        assertNull(
            ICanHealthHistoryPolicy.automaticGlucoseHistoryStartSequence(
                readingIntervalMinutes = 3,
                currentSequence = 312,
                latestKnownSequence = 312,
                firstMissingSequence = null,
            )
        )
    }

    @Test
    fun storedHistoryIdentifiesSeparateGapsAndRespectsDeletedMinutes() {
        val anchor = 1_700_000_060_000L
        fun time(sequence: Int) = anchor - (330 - sequence) * 60_000L
        val stored = longArrayOf(time(300), time(306), time(312), time(330))
        val deleted = longArrayOf(time(318) + 10_000L, time(321))
        assertEquals(
            mapOf(303 to time(303), 309 to time(309), 315 to time(315), 324 to time(324), 327 to time(327)),
            ICanHealthHistoryPolicy.missingStoredReadings(
                ICanHealthHistoryPolicy.storedSequencesOnCadence(stored, 330, anchor, 3, 330),
                stored, deleted, 330, anchor, 3,
            ),
        )
    }

    @Test
    fun timestampsOutsideTheCadenceDoNotInventAGap() {
        val anchor = 1_700_000_060_000L
        val stored = longArrayOf(anchor - 20 * 60_000L, anchor)
        assertEquals(listOf(330), ICanHealthHistoryPolicy.storedSequencesOnCadence(stored, 330, anchor, 3, 330))
    }

    @Test
    fun batchOfAlreadyStoredRecords_stillDecoded() {
        // #742: the sensor answered with readings the live lane had already stored. They decoded
        // fine, so the next live gap must still be repaired from history.
        assertFalse(ICanHealthHistoryPolicy.glucoseBatchShowsUnsupportedHistory(0, 0, 3))
        assertFalse(ICanHealthHistoryPolicy.glucoseBatchShowsUnsupportedHistory(0, 2, 0))
        assertFalse(ICanHealthHistoryPolicy.glucoseBatchShowsUnsupportedHistory(1, 0, 0))
    }

    @Test
    fun batchWithNothingUsable_isUnsupported() {
        // Every record failed to decode to a valid reading (wrong key, garbage fields).
        assertTrue(ICanHealthHistoryPolicy.glucoseBatchShowsUnsupportedHistory(0, 0, 0))
    }

    private fun slots(slots: Iterable<Int>, intervalMs: Long) = slots.map { 1_000_000L + it * intervalMs }.toLongArray()

    @Test
    fun timezoneRepair_coversOneContiguousBatchExactly() {
        for (intervalMs in listOf(60_000L, 180_000L)) {
            val batch = slots(0..99, intervalMs)
            assertEquals(
                listOf(batch.first()..batch.last()),
                ICanHealthHistoryPolicy.timezoneRepairIntervals(batch, intervalMs),
            )
        }
    }

    @Test
    fun timezoneRepair_leavesOutReadingsTheBatchSkipped() {
        val batch = slots((0..39).filter { it !in listOf(10, 20, 21) }, 180_000L)
        assertEquals(
            listOf(0..9, 11..19, 22..39).map { (1_000_000L + it.first * 180_000L)..(1_000_000L + it.last * 180_000L) },
            ICanHealthHistoryPolicy.timezoneRepairIntervals(batch, 180_000L),
        )
    }

    @Test
    fun timezoneRepair_toleratesAnchorJitter() {
        val batch = slots(0..39, 180_000L).mapIndexed { i, t -> if (i % 2 == 0) t else t + 45_000L }.toLongArray()
        assertEquals(1, ICanHealthHistoryPolicy.timezoneRepairIntervals(batch, 180_000L).size)
    }

    @Test
    fun timezoneRepair_needsASessionSizedBatch() {
        assertTrue(ICanHealthHistoryPolicy.timezoneRepairIntervals(LongArray(0), 180_000L).isEmpty())
        assertTrue(ICanHealthHistoryPolicy.timezoneRepairIntervals(slots(0..18, 360_000L), 360_000L).isEmpty())
        assertTrue(ICanHealthHistoryPolicy.timezoneRepairIntervals(slots(0..58, 60_000L), 60_000L).isEmpty())
    }

    @Test
    fun dueRecentGapIsIndependentOfAnOldSlotsDeadline() {
        val candidates = sequenceOf(3, 480, 483, 486)
        assertEquals(483, ICanHealthHistoryPolicy.dueRecoveryStart(candidates, 3, 489) {
            it !in setOf(3, 480)
        })
        assertEquals(480, ICanHealthHistoryPolicy.dueRecoveryStart(candidates, 3, 489) { true })
        assertEquals(3, ICanHealthHistoryPolicy.dueRecoveryStart(candidates, 3, 489) { it == 3 })
        assertNull(ICanHealthHistoryPolicy.dueRecoveryStart(candidates, 3, 489) { false })
    }

    @Test
    fun recentAndOldSlotsHaveSeparateBoundedRetryBudgets() {
        val recent = (1..9).map { ICanHealthHistoryPolicy.slotRetryDelayMs(483, 489, it, false) }
        val old = (1..9).map { ICanHealthHistoryPolicy.slotRetryDelayMs(3, 489, it, false) }
        assertEquals(listOf(60_000L, 120_000L, 240_000L, 300_000L), recent.take(4))
        assertEquals(300_000L, recent.last())
        assertEquals(listOf(30 * 60_000L, 60 * 60_000L, 120 * 60_000L), old.take(3))
        assertEquals(24 * 60 * 60_000L, old.last())
    }

    @Test
    fun transientUnanchoredSlotsGetTwoShortChancesEvenWhenOld() {
        val recent = (1..4).map { ICanHealthHistoryPolicy.slotRetryDelayMs(483, 489, it, true) }
        val old = (1..4).map { ICanHealthHistoryPolicy.slotRetryDelayMs(3, 489, it, true) }
        assertEquals(listOf(60_000L, 300_000L, 300_000L, 300_000L), recent)
        assertEquals(listOf(60_000L, 300_000L, 120 * 60_000L, 240 * 60_000L), old)
    }

    @Test
    fun earlyLivePhaseSurvivesHistoryAndRestart() {
        // Synthetic epoch: a three-minute sensor reports 33 seconds before
        // its session-derived timestamp, across a wall-clock minute boundary.
        val start = 1_800_000_030_000L
        fun session(sequence: Int) = start + sequence * 60_000L
        val firstSequence = 300
        val firstLive = session(firstSequence) - 33_000L
        val next = ICanHealthHistoryPolicy.preferCoveredTimeline(
            session(303), 303, firstSequence, firstLive, 3,
        )
        assertEquals(firstLive + 180_000L, next)
        // The persisted pair is sufficient after process death. Both an old
        // backfill sequence and the next live sequence use that same phase.
        assertEquals(firstLive, ICanHealthHistoryPolicy.preferCoveredTimeline(
            session(300), 300, 303, next, 3,
        ))
        assertEquals(next + 180_000L, ICanHealthHistoryPolicy.preferCoveredTimeline(
            session(306), 306, 303, next, 3,
        ))
        assertEquals(session(306), ICanHealthHistoryPolicy.preferCoveredTimeline(
            session(306), 306, 303, next - 3_600_000L, 3,
        ))
        assertEquals(session(306), ICanHealthHistoryPolicy.preferCoveredTimeline(
            session(306), 306, -1, 0, 3,
        ))
    }

    @Test
    fun oldPhaseDoesNotLookLikeMissingThreeMinuteSamples() {
        val anchor = 1_800_000_000_000L
        fun time(sequence: Int) = anchor - (330 - sequence) * 60_000L
        val stored = longArrayOf(time(300), time(303) + 33_000L, time(309) + 33_000L, time(330))
        val sequences = ICanHealthHistoryPolicy.storedSequencesOnCadence(stored, 330, anchor, 3, 330)
        assertEquals(listOf(300, 303, 309, 330), sequences)
        val missing = ICanHealthHistoryPolicy.missingStoredReadings(
            sequences, stored, longArrayOf(time(306) + 33_000L), 330, anchor, 3,
        )
        assertFalse(missing.containsKey(303))
        assertFalse(missing.containsKey(306))
        assertTrue(missing.containsKey(312))
        // Do not widen the tolerance for a one-minute device: an adjacent
        // physical measurement could otherwise be mistaken for this slot.
        assertEquals(emptyList<Int>(), ICanHealthHistoryPolicy.storedSequencesOnCadence(
            longArrayOf(time(330) - 30_000L), 330, anchor, 1, 330,
        ))
    }

    @Test
    fun oneMinuteSensorRetainsSessionPhase() {
        val sessionCandidate = 1_800_000_030_000L
        val covered = sessionCandidate - 60_000L - 33_000L
        assertEquals(sessionCandidate, ICanHealthHistoryPolicy.preferCoveredTimeline(
            sessionCandidate, 301, 300, covered, 1,
        ))
        assertEquals(sessionCandidate - 33_000L, ICanHealthHistoryPolicy.preferCoveredTimeline(
            sessionCandidate, 301, 300, covered, 3,
        ))
    }

    @Test
    fun alternatePhaseDeletionNewerThanAnchorIsNotRecovered() {
        val anchor = 1_800_000_000_000L
        fun time(sequence: Int) = anchor + (sequence - 300) * 60_000L
        val stored = longArrayOf(time(300), time(309))
        val deleted = longArrayOf(time(303) - 33_000L)
        val sequences = ICanHealthHistoryPolicy.storedSequencesOnCadence(stored, 300, anchor, 3, 309)
        assertEquals(listOf(300, 309), sequences)
        assertEquals(mapOf(306 to time(306)), ICanHealthHistoryPolicy.missingStoredReadings(
            sequences, stored, deleted, 300, anchor, 3,
        ))
    }

    private fun recovered(sequence: Int, timestampMs: Long, glucose: Float = 58f) =
        ICanHealthHistoryReading(sequence, timestampMs, glucose)

    @Test
    fun theNewestRecoveredReadingReplacesAnOlderLiveOne() {
        val now = 1_800_000_000_000L
        val picked = ICanHealthHistoryPolicy.newerCurrentReading(
            listOf(recovered(69, now - 60_000L), recovered(66, now - 240_000L)), now - 300_000L, now, 330_000L)
        org.junit.Assert.assertEquals(69, picked?.sequenceNumber)
    }

    @Test
    fun recoveredReadingsNeverReplaceANewerOrEqualLiveOne() {
        val now = 1_800_000_000_000L
        val batch = listOf(recovered(66, now - 120_000L))
        org.junit.Assert.assertNull(ICanHealthHistoryPolicy.newerCurrentReading(batch, now - 60_000L, now, 330_000L))
        org.junit.Assert.assertNull(ICanHealthHistoryPolicy.newerCurrentReading(batch, now - 120_000L, now, 330_000L))
    }

    @Test
    fun staleFutureAndInvalidRecoveredReadingsAreNotCurrent() {
        val now = 1_800_000_000_000L
        fun pick(reading: ICanHealthHistoryReading) =
            ICanHealthHistoryPolicy.newerCurrentReading(listOf(reading), 0L, now, 330_000L)
        org.junit.Assert.assertNotNull(pick(recovered(3, now - 330_000L)))
        org.junit.Assert.assertNull(pick(recovered(3, now - 330_001L)))
        org.junit.Assert.assertNull(pick(recovered(3, now + 1L)))
        org.junit.Assert.assertNull(pick(recovered(3, now, Float.NaN)))
        org.junit.Assert.assertNull(pick(recovered(3, now, 0f)))
    }
}
