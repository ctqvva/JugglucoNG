package tk.glucodata.drivers.sibionics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the GS1 Pro manager's storage decisions (extracted
 * into [SibionicsGs1ProStoragePolicy]): warm-up gating, arrival-order
 * independence, decided progress, and lane substitution rules.
 * Fixtures use the hardware capture's scales: glucose fields are mmol/L x10,
 * `current` is AES-layered (keystream FC 2C), display sentinel is 0xFF01.
 */
class SibionicsGs1ProStoragePolicyTest {
    private fun enc(plainMMOLx10: Int): Int = plainMMOLx10 xor 0x2CFC

    private fun rec(
        index: Int,
        currentPlain: Int = 118,
        displayPlain: Int = 0xFF01,
        dstate: Int = 1,
        presentCstate: Int = 0,
    ) = SibionicsV3Protocol.Message.GsRecord(
        index = index,
        reindex = 0,
        temp = 350,
        dump = 10073,
        current = enc(currentPlain),
        displayGlucose = displayPlain,
        algorithmGlucose = 0x2CFC,
        trend = 2,
        presentCstate = presentCstate,
        algorithmCstate = 0,
        tstate = 0,
        dstate = dstate,
        algorithmReserved = 1,
        ceVoltage = 10990,
        reVoltage = 11106,
    )

    @Test
    fun warmupStateRecordsAreDecidedInvalidAndAdvanceWatermark() {
        // Capture shape: warm-up segment carries dstate=2, display sentinel,
        // plausible-looking currentDecoded. Those records must not stall the
        // watermark forever: they are intentionally invalid, decided now.
        val policy = SibionicsGs1ProStoragePolicy()
        val decisions = policy.evaluate((1..3).map { rec(it, dstate = 2) }).decisions
        assertTrue(decisions.isEmpty())
        assertEquals(3, policy.watermark)
    }

    @Test
    fun normalStateRecordsBeforeFirstDisplayAreRawNotDeferred() {
        // dstate==1 is the firmware normal-state signal: minutes before the
        // first five-minute display tick carry a legitimate Raw (decrypted
        // current) value, stored decided — never indefinitely deferred.
        val policy = SibionicsGs1ProStoragePolicy()
        val decisions = policy.evaluate(listOf(rec(1), rec(2))).decisions
        assertEquals(listOf(1, 2), decisions.map { it.index })
        assertNull(decisions[0].autoMgdl)
        assertEquals(118 / 10f * 18f, decisions[0].rawMgdl!!, 0.001f)
        policy.commitStored(decisions)
        assertEquals(2, policy.watermark)
    }

    @Test
    fun arrivalOrderDoesNotRejectLegitimateBackfill() {
        val policy = SibionicsGs1ProStoragePolicy()
        // Live page arrives first (idx 60 with valid display): Auto carries
        // the display value, Raw the decrypted current.
        val live = policy.evaluate(listOf(rec(60, currentPlain = 120, displayPlain = 115))).decisions
        assertEquals(1, live.size)
        assertEquals(115 / 10f * 18f, live[0].autoMgdl!!, 0.001f)
        assertEquals(120 / 10f * 18f, live[0].rawMgdl!!, 0.001f)
        // Earlier backfill minutes evaluate identically regardless of order.
        // No floor anchor at 55 yet (the idx60 anchor is in its future and
        // must never be applied retrospectively): Auto absent, Raw present.
        val mid = policy.evaluate(listOf(rec(55, currentPlain = 121))).decisions
        assertEquals(1, mid.size)
        assertNull(mid[0].autoMgdl)
        assertEquals(121 / 10f * 18f, mid[0].rawMgdl!!, 0.001f)
        val early = policy.evaluate(listOf(rec(20, currentPlain = 119, displayPlain = 114))).decisions
        assertEquals(1, early.size)
        assertEquals(114 / 10f * 18f, early[0].autoMgdl!!, 0.001f)
        assertEquals(119 / 10f * 18f, early[0].rawMgdl!!, 0.001f)
    }

    @Test
    fun deltaCarriesBetweenDisplayAnchors() {
        // Established GS1-classic live mechanism: Auto between five-minute
        // firmware displays = decrypted current + last anchor delta
        // (display - current at the anchor), refreshed at each anchor.
        val policy = SibionicsGs1ProStoragePolicy()
        val decisions = policy.evaluate(
            listOf(
                rec(60, currentPlain = 110, displayPlain = 100), // anchor delta -10
                rec(61, currentPlain = 112), // sentinel display -> 102
                rec(62, currentPlain = 108), // -> 98
                rec(65, currentPlain = 120, displayPlain = 105), // anchor delta -15
                rec(66, currentPlain = 118), // -> 103
            ),
        ).decisions
        assertEquals(listOf(60, 61, 62, 65, 66), decisions.map { it.index })
        assertEquals(100 / 10f * 18f, decisions[0].autoMgdl!!, 0.001f)
        assertEquals(102 / 10f * 18f, decisions[1].autoMgdl!!, 0.001f)
        assertEquals(98 / 10f * 18f, decisions[2].autoMgdl!!, 0.001f)
        assertEquals(105 / 10f * 18f, decisions[3].autoMgdl!!, 0.001f)
        assertEquals(103 / 10f * 18f, decisions[4].autoMgdl!!, 0.001f)
        // Raw lane always carries the untouched decrypted current.
        assertEquals(112 / 10f * 18f, decisions[1].rawMgdl!!, 0.001f)
    }

    @Test
    fun backfillUsesFloorAnchorNotFutureAnchor() {
        // Ascending backfill: minutes before the first anchor have no Auto;
        // minutes after it inherit ITS delta (not a later live anchor's).
        val policy = SibionicsGs1ProStoragePolicy()
        val decisions = policy.evaluate(
            listOf(
                rec(47, currentPlain = 120),
                rec(48, currentPlain = 100, displayPlain = 90), // delta -10
                rec(49, currentPlain = 115),
            ),
        ).decisions
        assertNull(decisions[0].autoMgdl)
        assertEquals(90 / 10f * 18f, decisions[1].autoMgdl!!, 0.001f)
        assertEquals(105 / 10f * 18f, decisions[2].autoMgdl!!, 0.001f)
    }

    @Test
    fun persistedAnchorSeedsResumeWithinAgeBoundOnly() {
        // Seeded anchor (index 75, delta -7): record 80 is within the
        // 15-record correction age -> carried; record 91 is beyond it ->
        // Auto absent (Raw still stored), never extrapolated indefinitely.
        val policy = SibionicsGs1ProStoragePolicy(seededAnchors = mapOf(75 to -7))
        val fresh = policy.evaluate(listOf(rec(80, currentPlain = 120))).decisions
        assertEquals(113 / 10f * 18f, fresh[0].autoMgdl!!, 0.001f)
        val stale = policy.evaluate(listOf(rec(91, currentPlain = 120))).decisions
        assertNull(stale[0].autoMgdl)
        assertEquals(120 / 10f * 18f, stale[0].rawMgdl!!, 0.001f)
    }

    @Test
    fun anchorAgeBoundStopsDeltaCarry() {
        val policy = SibionicsGs1ProStoragePolicy()
        policy.evaluate(listOf(rec(60, currentPlain = 110, displayPlain = 100))).decisions // delta -10
        val atBound = policy.evaluate(listOf(rec(75, currentPlain = 112))).decisions
        assertEquals(102 / 10f * 18f, atBound[0].autoMgdl!!, 0.001f)
        val beyond = policy.evaluate(listOf(rec(76, currentPlain = 112))).decisions
        assertNull(beyond[0].autoMgdl)
        assertEquals(112 / 10f * 18f, beyond[0].rawMgdl!!, 0.001f)
    }

    @Test
    fun olderBackfillAnchorDoesNotBecomeNewest() {
        val policy = SibionicsGs1ProStoragePolicy(seededAnchors = mapOf(100 to -3))
        policy.evaluate(listOf(rec(50, currentPlain = 100, displayPlain = 90))).decisions
        assertEquals(100, policy.newestAnchorIndex)
        assertEquals(-3, policy.deltaAtNewestAnchor())
        // The backfill anchor registered (map changed) but is not the
        // persistable floor anchor while the watermark sits below both.
        assertTrue(policy.anchorsChanged)
        assertNull(policy.persistableAnchor())
    }

    @Test
    fun glucoseRangeIsPlausibleNotJustSentinelExclusion() {
        val policy = SibionicsGs1ProStoragePolicy()
        // 30.0 mmol/L (300) is the plausible ceiling; 30.1+ is rejected in
        // both lanes even though far below the 0xFF00 sentinel space.
        val atCeiling = policy.evaluate(listOf(rec(1, currentPlain = 300, displayPlain = 300))).decisions
        assertEquals(1, atCeiling.size)
        assertEquals(300 / 10f * 18f, atCeiling[0].autoMgdl!!, 0.001f)
        val aboveCeiling = policy.evaluate(listOf(rec(2, currentPlain = 301, displayPlain = 301))).decisions
        assertTrue(aboveCeiling.isEmpty())
        // Invalid 2 is decided but blocked behind uncommitted 1.
        assertEquals(0, policy.watermark)
        policy.commitStored(atCeiling)
        assertEquals(2, policy.watermark)
    }

    @Test
    fun presentCstateGatesBothLanes() {
        val policy = SibionicsGs1ProStoragePolicy()
        val decisions = policy.evaluate(
            listOf(rec(1, currentPlain = 120, displayPlain = 115, presentCstate = 1)),
        ).decisions
        assertTrue(decisions.isEmpty())
        assertEquals(1, policy.watermark)
    }

    @Test
    fun dstateBlocksRawButDisplayStillForwards() {
        val policy = SibionicsGs1ProStoragePolicy()
        val decisions = policy.evaluate(
            listOf(rec(1, currentPlain = 120, displayPlain = 115, dstate = 2)),
        ).decisions
        assertEquals(1, decisions.size)
        assertNull(decisions[0].rawMgdl)
        assertEquals(115 / 10f * 18f, decisions[0].autoMgdl!!, 0.001f)
        // Storable decisions do not advance the watermark until committed.
        assertEquals(0, policy.watermark)
        policy.commitStored(decisions)
        assertEquals(1, policy.watermark)
    }

    @Test
    fun storageFailureLeavesWatermarkBehindForRetry() {
        val policy = SibionicsGs1ProStoragePolicy()
        val decisions = policy.evaluate(
            listOf(
                rec(1, currentPlain = 0), // decoded 0: decided invalid
                rec(2, currentPlain = 120, displayPlain = 115), // storable
            ),
        ).decisions
        assertEquals(listOf(2), decisions.map { it.index })
        // Invalid record 1 decided immediately; storable 2 awaits commit.
        assertEquals(1, policy.watermark)
        policy.commitStored(decisions)
        assertEquals(2, policy.watermark)
    }

    @Test
    fun gapBlocksWatermarkUntilFilled() {
        val policy = SibionicsGs1ProStoragePolicy()
        val second = policy.evaluate(listOf(rec(2, currentPlain = 120, displayPlain = 115))).decisions
        policy.commitStored(second)
        assertEquals(0, policy.watermark)
        val first = policy.evaluate(listOf(rec(1, currentPlain = 119, displayPlain = 115))).decisions
        policy.commitStored(first)
        assertEquals(2, policy.watermark)
    }

    @Test
    fun missingLaneIsNeverPopulatedWithTheOtherLane() {
        val policy = SibionicsGs1ProStoragePolicy()
        // Raw-only minute (display sentinel): stored Auto lane stays absent.
        val rawOnly = policy.evaluate(listOf(rec(1, currentPlain = 120))).decisions[0]
        assertEquals(0f, rawOnly.storedAutoMgdl, 0f)
        // Auto-only minute (dstate blocks Raw): stored Raw lane stays absent,
        // never populated with the Auto (display) value.
        val autoOnly = policy.evaluate(listOf(rec(2, displayPlain = 115, dstate = 2))).decisions[0]
        assertEquals(0f, autoOnly.storedRawMgdl, 0f)
    }

    @Test
    fun backfillBatchWarmupSegmentDecidedNormalStateStored() {
        // One backfill batch spanning warm-up: 1-4 warm-up state (decided
        // invalid, watermark passes), 5 normal-state minute before the first
        // display tick (Auto stores), 6 first display, 7 normal minute.
        val policy = SibionicsGs1ProStoragePolicy()
        val decisions = policy.evaluate(
            listOf(
                rec(1, dstate = 2), rec(2, dstate = 2), rec(3, dstate = 2), rec(4, dstate = 2),
                rec(5),
                rec(6, currentPlain = 119, displayPlain = 114),
                rec(7, currentPlain = 120),
            ),
        ).decisions
        assertEquals(listOf(5, 6, 7), decisions.map { it.index })
        assertEquals(4, policy.watermark)
        policy.commitStored(decisions)
        assertEquals(7, policy.watermark)
    }


    @Test
    fun sameRecordsInDifferentOrdersAndAcrossRestartConverge() {
        // Deterministic reconstruction: the same record set delivered
        // chronologically, live-first-then-backfill, and across a process
        // restart (seeded only with the persisted floor anchor + watermark)
        // must yield identical Auto values for every record, including
        // revision of previously Auto-missing minutes.
        fun currentPlain(i: Int) = 110 + ((i * 7) % 13) - (i / 10)
        fun deltaAt(i: Int) = -(5 + i / 10)
        fun record(i: Int): SibionicsV3Protocol.Message.GsRecord {
            val cur = currentPlain(i)
            val disp = if (i % 5 == 0) cur + deltaAt(i) else 0xFF01
            return rec(i, currentPlain = cur, displayPlain = disp)
        }
        fun applyAll(policy: SibionicsGs1ProStoragePolicy, batches: List<List<Int>>): Map<Int, Float?> {
            val finalAuto = mutableMapOf<Int, Float?>()
            for (batch in batches) {
                val result = policy.evaluate(batch.map { record(it) })
                policy.commitStored(result.decisions + result.revisions)
                for (d in result.decisions + result.revisions) finalAuto[d.index] = d.autoMgdl
            }
            return finalAuto
        }

        val chronological = applyAll(
            SibionicsGs1ProStoragePolicy(),
            listOf((1..10).toList(), (11..20).toList(), (21..30).toList()),
        )
        val shuffled = applyAll(
            SibionicsGs1ProStoragePolicy(),
            listOf((18..30).toList(), (1..17).toList()),
        )
        assertEquals(chronological, shuffled)

        val firstHalf = SibionicsGs1ProStoragePolicy()
        val firstMap = applyAll(firstHalf, listOf((1..10).toList(), (11..20).toList()))
        val restarted = SibionicsGs1ProStoragePolicy(
            initialWatermark = firstHalf.watermark,
            seededAnchors = firstHalf.persistableAnchor()?.let { mapOf(it) } ?: emptyMap(),
        )
        val secondMap = applyAll(restarted, listOf((21..30).toList()))
        assertEquals(chronological, firstMap + secondMap)

        // Pre-first-anchor minutes (1..4) are Auto-absent in every ordering;
        // post-anchor minutes carry floor-anchor deltas identically.
        assertNull(chronological.getValue(1))
        assertNull(shuffled.getValue(1))
        assertEquals((currentPlain(21) + deltaAt(20)) / 10f * 18f, chronological.getValue(21)!!, 0.001f)
        assertEquals((currentPlain(29) + deltaAt(25)) / 10f * 18f, shuffled.getValue(29)!!, 0.001f)
    }

    @Test
    fun failedRevisionStaysPendingAndRetriesAfterReconnectAndRestart() {
        // Records 51,52 evaluated raw-only (no anchor yet) and committed.
        val policy = SibionicsGs1ProStoragePolicy(initialWatermark = 49)
        val first = policy.evaluate(listOf(rec(51, currentPlain = 120), rec(52, currentPlain = 121)))
        policy.commitStored(first.decisions)
        // Watermark stays at 49: index 50 (the future anchor) is missing.
        assertEquals(49, policy.watermark)
        // Late anchor at 50 lands: revisions for 51,52 emitted and pending.
        val second = policy.evaluate(listOf(rec(50, currentPlain = 100, displayPlain = 90)))
        assertEquals(listOf(51, 52), second.revisions.map { it.index })
        assertEquals(setOf(51, 52), policy.pendingRevisions.keys)
        // Simulated failed revision store: nothing committed. Reconnect in
        // the same process re-offers the pending revisions for retry.
        assertEquals(listOf(51, 52), policy.pendingRevisionDecisions().map { it.index })
        // Process restart: seeded from persisted watermark/floor anchor/pending.
        val restarted = SibionicsGs1ProStoragePolicy(
            initialWatermark = policy.watermark,
            seededAnchors = policy.persistableAnchor()?.let { mapOf(it) } ?: emptyMap(),
            seededPendingRevisions = policy.pendingRevisions,
        )
        val retry = restarted.pendingRevisionDecisions()
        assertEquals(listOf(51, 52), retry.map { it.index })
        assertEquals(110 / 10f * 18f, retry[0].autoMgdl!!, 0.001f) // 120 + delta(-10)
        val redelivered = restarted.evaluate(listOf(rec(50, currentPlain = 100, displayPlain = 90)))
        restarted.commitStored(redelivered.decisions + restarted.pendingRevisionDecisions())
        assertTrue(restarted.pendingRevisionDecisions().isEmpty())
        assertEquals(52, restarted.watermark)
    }

    @Test
    fun watermarkDoesNotAdvancePastPendingRevision() {
        val policy = SibionicsGs1ProStoragePolicy(initialWatermark = 49)
        val first = policy.evaluate(listOf(rec(51, currentPlain = 120), rec(52, currentPlain = 121)))
        policy.commitStored(first.decisions)
        // Anchor 50 lands late; 51,52 become pending revisions.
        val second = policy.evaluate(listOf(rec(50, currentPlain = 100, displayPlain = 90)))
        assertEquals(listOf(51, 52), second.revisions.map { it.index })
        // New record 53 stores fine but watermark must stop at pending 51.
        val third = policy.evaluate(listOf(rec(53, currentPlain = 122)))
        policy.commitStored(second.decisions + third.decisions)
        assertEquals(50, policy.watermark)
        // Committing the revisions releases the watermark through 53.
        policy.commitStored(policy.pendingRevisionDecisions())
        assertEquals(53, policy.watermark)
    }

    @Test
    fun uncommittedRecordsReevaluateIdenticallyAfterRestart() {
        // Clock-rollback shape: records evaluated but never committed stay
        // undecided; a restarted policy re-evaluates them to the same values.
        val records = listOf(
            rec(60, currentPlain = 120, displayPlain = 115),
            rec(61, currentPlain = 121),
            rec(62, currentPlain = 119),
        )
        val first = SibionicsGs1ProStoragePolicy(initialWatermark = 59)
        val firstResult = first.evaluate(records)
        assertEquals(59, first.watermark)
        val restarted = SibionicsGs1ProStoragePolicy(initialWatermark = 59)
        val secondResult = restarted.evaluate(records)
        assertEquals(firstResult.decisions, secondResult.decisions)
    }

    @Test
    fun sameRecordsInDifferentOrdersAndAcrossRestartConvergeWithRevisions() {
        // Deterministic reconstruction: chronological, live-first-then-
        // backfill (with revision of previously Auto-missing minutes), and
        // restart-seeded delivery all converge to identical Auto values.
        fun currentPlain(i: Int) = 110 + ((i * 7) % 13) - (i / 10)
        fun deltaAt(i: Int) = -(5 + i / 10)
        fun record(i: Int): SibionicsV3Protocol.Message.GsRecord {
            val cur = currentPlain(i)
            val disp = if (i % 5 == 0) cur + deltaAt(i) else 0xFF01
            return rec(i, currentPlain = cur, displayPlain = disp)
        }
        fun applyAll(policy: SibionicsGs1ProStoragePolicy, batches: List<List<Int>>): Map<Int, Float?> {
            val finalAuto = mutableMapOf<Int, Float?>()
            for (batch in batches) {
                val result = policy.evaluate(batch.map { record(it) })
                policy.commitStored(result.decisions)
                policy.commitStored(result.revisions)
                for (d in result.decisions + result.revisions) finalAuto[d.index] = d.autoMgdl
            }
            return finalAuto
        }

        val chronological = applyAll(
            SibionicsGs1ProStoragePolicy(),
            listOf((1..10).toList(), (11..20).toList(), (21..30).toList()),
        )
        val shuffled = applyAll(
            SibionicsGs1ProStoragePolicy(),
            listOf((18..30).toList(), (1..17).toList()),
        )
        assertEquals(chronological, shuffled)

        val firstHalf = SibionicsGs1ProStoragePolicy()
        val firstMap = applyAll(firstHalf, listOf((1..10).toList(), (11..20).toList()))
        val restarted = SibionicsGs1ProStoragePolicy(
            initialWatermark = firstHalf.watermark,
            seededAnchors = firstHalf.persistableAnchor()?.let { mapOf(it) } ?: emptyMap(),
            seededPendingRevisions = firstHalf.pendingRevisions,
        )
        val secondMap = applyAll(restarted, listOf((21..30).toList()))
        assertEquals(chronological, firstMap + secondMap)
        assertNull(chronological.getValue(1))
        assertNull(shuffled.getValue(1))
        assertEquals((currentPlain(21) + deltaAt(20)) / 10f * 18f, chronological.getValue(21)!!, 0.001f)
        assertEquals((currentPlain(29) + deltaAt(25)) / 10f * 18f, shuffled.getValue(29)!!, 0.001f)
    }
}
