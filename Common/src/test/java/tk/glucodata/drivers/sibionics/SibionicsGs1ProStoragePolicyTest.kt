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
        val decisions = policy.evaluate((1..3).map { rec(it, dstate = 2) })
        assertTrue(decisions.isEmpty())
        assertEquals(3, policy.watermark)
    }

    @Test
    fun normalStateRecordsBeforeFirstDisplayAreRawNotDeferred() {
        // dstate==1 is the firmware normal-state signal: minutes before the
        // first five-minute display tick carry a legitimate Raw (decrypted
        // current) value, stored decided — never indefinitely deferred.
        val policy = SibionicsGs1ProStoragePolicy()
        val decisions = policy.evaluate(listOf(rec(1), rec(2)))
        assertEquals(listOf(1, 2), decisions.map { it.index })
        assertNull(decisions[0].autoMgdl)
        assertEquals(118 / 10f * 18f, decisions[0].rawMgdl!!, 0.001f)
        policy.commitStored(listOf(1, 2))
        assertEquals(2, policy.watermark)
    }

    @Test
    fun arrivalOrderDoesNotRejectLegitimateBackfill() {
        val policy = SibionicsGs1ProStoragePolicy()
        // Live page arrives first (idx 60 with valid display): Auto carries
        // the display value, Raw the decrypted current.
        val live = policy.evaluate(listOf(rec(60, currentPlain = 120, displayPlain = 115)))
        assertEquals(1, live.size)
        assertEquals(115 / 10f * 18f, live[0].autoMgdl!!, 0.001f)
        assertEquals(120 / 10f * 18f, live[0].rawMgdl!!, 0.001f)
        // Earlier backfill minutes evaluate identically regardless of order.
        // No floor anchor at 55 yet (the idx60 anchor is in its future and
        // must never be applied retrospectively): Auto absent, Raw present.
        val mid = policy.evaluate(listOf(rec(55, currentPlain = 121)))
        assertEquals(1, mid.size)
        assertNull(mid[0].autoMgdl)
        assertEquals(121 / 10f * 18f, mid[0].rawMgdl!!, 0.001f)
        val early = policy.evaluate(listOf(rec(20, currentPlain = 119, displayPlain = 114)))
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
        )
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
        )
        assertNull(decisions[0].autoMgdl)
        assertEquals(90 / 10f * 18f, decisions[1].autoMgdl!!, 0.001f)
        assertEquals(105 / 10f * 18f, decisions[2].autoMgdl!!, 0.001f)
    }

    @Test
    fun persistedAnchorSeedsResumeWithinAgeBoundOnly() {
        // Seeded anchor (index 75, delta -7): record 80 is within the
        // 15-record correction age -> carried; record 91 is beyond it ->
        // Auto absent (Raw still stored), never extrapolated indefinitely.
        val policy = SibionicsGs1ProStoragePolicy(initialAnchorIndex = 75, initialDelta10 = -7)
        val fresh = policy.evaluate(listOf(rec(80, currentPlain = 120)))
        assertEquals(113 / 10f * 18f, fresh[0].autoMgdl!!, 0.001f)
        val stale = policy.evaluate(listOf(rec(91, currentPlain = 120)))
        assertNull(stale[0].autoMgdl)
        assertEquals(120 / 10f * 18f, stale[0].rawMgdl!!, 0.001f)
    }

    @Test
    fun anchorAgeBoundStopsDeltaCarry() {
        val policy = SibionicsGs1ProStoragePolicy()
        policy.evaluate(listOf(rec(60, currentPlain = 110, displayPlain = 100))) // delta -10
        val atBound = policy.evaluate(listOf(rec(75, currentPlain = 112)))
        assertEquals(102 / 10f * 18f, atBound[0].autoMgdl!!, 0.001f)
        val beyond = policy.evaluate(listOf(rec(76, currentPlain = 112)))
        assertNull(beyond[0].autoMgdl)
        assertEquals(112 / 10f * 18f, beyond[0].rawMgdl!!, 0.001f)
    }

    @Test
    fun olderBackfillAnchorDoesNotBecomeNewest() {
        val policy = SibionicsGs1ProStoragePolicy(initialAnchorIndex = 100, initialDelta10 = -3)
        policy.evaluate(listOf(rec(50, currentPlain = 100, displayPlain = 90)))
        assertEquals(100, policy.newestAnchorIndex)
        assertEquals(-3, policy.deltaAtNewestAnchor())
        assertFalse(policy.anchorUpdated)
    }

    @Test
    fun glucoseRangeIsPlausibleNotJustSentinelExclusion() {
        val policy = SibionicsGs1ProStoragePolicy()
        // 30.0 mmol/L (300) is the plausible ceiling; 30.1+ is rejected in
        // both lanes even though far below the 0xFF00 sentinel space.
        val atCeiling = policy.evaluate(listOf(rec(1, currentPlain = 300, displayPlain = 300)))
        assertEquals(1, atCeiling.size)
        assertEquals(300 / 10f * 18f, atCeiling[0].autoMgdl!!, 0.001f)
        val aboveCeiling = policy.evaluate(listOf(rec(2, currentPlain = 301, displayPlain = 301)))
        assertTrue(aboveCeiling.isEmpty())
        // Invalid 2 is decided but blocked behind uncommitted 1.
        assertEquals(0, policy.watermark)
        policy.commitStored(listOf(1))
        assertEquals(2, policy.watermark)
    }

    @Test
    fun presentCstateGatesBothLanes() {
        val policy = SibionicsGs1ProStoragePolicy()
        val decisions = policy.evaluate(
            listOf(rec(1, currentPlain = 120, displayPlain = 115, presentCstate = 1)),
        )
        assertTrue(decisions.isEmpty())
        assertEquals(1, policy.watermark)
    }

    @Test
    fun dstateBlocksRawButDisplayStillForwards() {
        val policy = SibionicsGs1ProStoragePolicy()
        val decisions = policy.evaluate(
            listOf(rec(1, currentPlain = 120, displayPlain = 115, dstate = 2)),
        )
        assertEquals(1, decisions.size)
        assertNull(decisions[0].rawMgdl)
        assertEquals(115 / 10f * 18f, decisions[0].autoMgdl!!, 0.001f)
        // Storable decisions do not advance the watermark until committed.
        assertEquals(0, policy.watermark)
        policy.commitStored(listOf(1))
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
        )
        assertEquals(listOf(2), decisions.map { it.index })
        // Invalid record 1 decided immediately; storable 2 awaits commit.
        assertEquals(1, policy.watermark)
        policy.commitStored(listOf(2))
        assertEquals(2, policy.watermark)
    }

    @Test
    fun gapBlocksWatermarkUntilFilled() {
        val policy = SibionicsGs1ProStoragePolicy()
        policy.evaluate(listOf(rec(2, currentPlain = 120, displayPlain = 115)))
        policy.commitStored(listOf(2))
        assertEquals(0, policy.watermark)
        policy.evaluate(listOf(rec(1, currentPlain = 119, displayPlain = 115)))
        policy.commitStored(listOf(1))
        assertEquals(2, policy.watermark)
    }

    @Test
    fun missingLaneIsNeverPopulatedWithTheOtherLane() {
        val policy = SibionicsGs1ProStoragePolicy()
        // Raw-only minute (display sentinel): stored Auto lane stays absent.
        val rawOnly = policy.evaluate(listOf(rec(1, currentPlain = 120)))[0]
        assertEquals(0f, rawOnly.storedAutoMgdl, 0f)
        // Auto-only minute (dstate blocks Raw): stored Raw lane stays absent,
        // never populated with the Auto (display) value.
        val autoOnly = policy.evaluate(listOf(rec(2, displayPlain = 115, dstate = 2)))[0]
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
        )
        assertEquals(listOf(5, 6, 7), decisions.map { it.index })
        assertEquals(4, policy.watermark)
        policy.commitStored(listOf(5, 6, 7))
        assertEquals(7, policy.watermark)
    }

}
