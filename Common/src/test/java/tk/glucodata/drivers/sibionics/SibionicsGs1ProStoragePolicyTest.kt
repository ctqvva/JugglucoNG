package tk.glucodata.drivers.sibionics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the GS1 Pro manager's storage decisions (extracted
 * into [SibionicsGs1ProStoragePolicy]): warm-up gating, arrival-order
 * independence, decided-vs-deferred progress, and lane substitution rules.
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
        assertFalse(policy.hasDeferred)
    }

    @Test
    fun thresholdBlockedRecordsAreDeferredNotDecided() {
        // Normal state (dstate=1) with plausible current but no valid display
        // observed yet: warm-up not yet signalled over -> defer, do not decide.
        val policy = SibionicsGs1ProStoragePolicy()
        val decisions = policy.evaluate(listOf(rec(1), rec(2)))
        assertTrue(decisions.isEmpty())
        assertEquals(0, policy.watermark)
        assertEquals(setOf(1, 2), policy.deferredIndexes)
    }

    @Test
    fun liveFirstBoundaryLowersWhenBackfillArrives() {
        val policy = SibionicsGs1ProStoragePolicy()
        // Live page arrives first and learns boundary 60.
        val live = policy.evaluate(listOf(rec(60, currentPlain = 120, displayPlain = 115)))
        assertEquals(60, policy.firstDisplayIndex)
        assertEquals(1, live.size)
        assertEquals(120 / 10f * 18f, live[0].autoMgdl!!, 0.001f)
        // A post-warm-up minute below the live-learned boundary defers.
        val deferred = policy.evaluate(listOf(rec(55, currentPlain = 121)))
        assertTrue(deferred.isEmpty())
        assertTrue(policy.deferredIndexes.contains(55))
        // Backfill then shows display was already valid at 20: boundary drops.
        val backfill = policy.evaluate(listOf(rec(20, currentPlain = 119, displayPlain = 114)))
        assertTrue(policy.thresholdLowered)
        assertEquals(20, policy.firstDisplayIndex)
        assertEquals(1, backfill.size)
        // Re-evaluating the deferred record under the lowered boundary stores it.
        val reevaluated = policy.evaluate(listOf(rec(55, currentPlain = 121)))
        assertEquals(1, reevaluated.size)
        assertEquals(121 / 10f * 18f, reevaluated[0].autoMgdl!!, 0.001f)
    }

    @Test
    fun presentCstateGatesBothLanes() {
        val policy = SibionicsGs1ProStoragePolicy(initialFirstDisplayIndex = 0)
        val decisions = policy.evaluate(
            listOf(rec(1, currentPlain = 120, displayPlain = 115, presentCstate = 1)),
        )
        assertTrue(decisions.isEmpty())
        assertEquals(1, policy.watermark)
    }

    @Test
    fun dstateBlocksAutoButDisplayStillForwards() {
        val policy = SibionicsGs1ProStoragePolicy(initialFirstDisplayIndex = 0)
        val decisions = policy.evaluate(
            listOf(rec(1, currentPlain = 120, displayPlain = 115, dstate = 2)),
        )
        assertEquals(1, decisions.size)
        assertNull(decisions[0].autoMgdl)
        assertEquals(115 / 10f * 18f, decisions[0].displayMgdl!!, 0.001f)
        // Storable decisions do not advance the watermark until committed.
        assertEquals(0, policy.watermark)
        policy.commitStored(listOf(1))
        assertEquals(1, policy.watermark)
    }

    @Test
    fun storageFailureLeavesWatermarkBehindForRetry() {
        val policy = SibionicsGs1ProStoragePolicy(initialFirstDisplayIndex = 0)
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
        val policy = SibionicsGs1ProStoragePolicy(initialFirstDisplayIndex = 0)
        policy.evaluate(listOf(rec(2, currentPlain = 120, displayPlain = 115)))
        policy.commitStored(listOf(2))
        assertEquals(0, policy.watermark)
        policy.evaluate(listOf(rec(1, currentPlain = 119, displayPlain = 115)))
        policy.commitStored(listOf(1))
        assertEquals(2, policy.watermark)
    }

    @Test
    fun missingSecondaryLaneIsNeverPopulatedWithAuto() {
        val policy = SibionicsGs1ProStoragePolicy(initialFirstDisplayIndex = 0)
        val autoOnly = policy.evaluate(listOf(rec(1, currentPlain = 120)))[0]
        assertEquals(0f, autoOnly.storedDisplayMgdl, 0f)
        val displayOnly = policy.evaluate(listOf(rec(2, displayPlain = 115, dstate = 2)))[0]
        assertEquals(0f, displayOnly.storedAutoMgdl, 0f)
    }

    @Test
    fun backfillBatchLearnsWarmupEndInIndexOrder() {
        // One backfill batch spanning warm-up: 1-4 warm-up state (decided),
        // 5 plausible current but pre-signal (deferred), 6 first display
        // (stores + learns), 7 normal minute (stores).
        val policy = SibionicsGs1ProStoragePolicy()
        val decisions = policy.evaluate(
            listOf(
                rec(1, dstate = 2), rec(2, dstate = 2), rec(3, dstate = 2), rec(4, dstate = 2),
                rec(5),
                rec(6, currentPlain = 119, displayPlain = 114),
                rec(7, currentPlain = 120),
            ),
        )
        assertEquals(listOf(6, 7), decisions.map { it.index })
        assertEquals(6, policy.firstDisplayIndex)
        // Watermark stops at deferred 5 even after 6-7 commit.
        policy.commitStored(listOf(6, 7))
        assertEquals(4, policy.watermark)
        assertTrue(policy.deferredIndexes.contains(5))
    }
}
