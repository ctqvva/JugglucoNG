package tk.glucodata.drivers.ziki

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ZikiStartPolicyTests {

    private val now = 1_800_000_000_000L
    private val hour = 3_600_000L
    private val day = 24L * hour

    @Test
    fun newPatchIgnoresImpossiblyOldFlashHistory() {
        // A patch registered now cannot have started 30 days ago: the flash count
        // includes factory/pre-activation samples, so keep the registration time.
        assertNull(ZikiStartPolicy.selectStartMs(0L, now - 30 * day, now))
    }

    @Test
    fun activePatchWithinItsLifetimeIsAccepted() {
        val candidate = now - 10 * day
        assertEquals(candidate, ZikiStartPolicy.selectStartMs(0L, candidate, now))
    }

    @Test
    fun liveIndexCorrectsAFactoryFlashStart() {
        val factoryStart = now - 20 * day
        val liveStart = now - 5 * hour
        assertEquals(liveStart, ZikiStartPolicy.selectStartMs(factoryStart, liveStart, now))
    }

    @Test
    fun aLiveEstimateOverridesAnInflatedStoredStart() {
        // The live index counts the active session: it is authoritative even when
        // an earlier (e.g. big-endian-era) estimate is already stored.
        val inflated = now - 4 * day
        val liveStart = now - 30 * hour
        assertEquals(liveStart, ZikiStartPolicy.selectStartMs(inflated, liveStart, now, fromLiveIndex = true))
    }

    @Test
    fun aLiveEstimateSurvivesTheRatedLifetimeWindow() {
        // A patch that outlives its rating keeps its real (old) start date; the
        // 15-day floor only guards flash-derived candidates.
        val liveStart = now - 16 * day
        assertEquals(liveStart, ZikiStartPolicy.selectStartMs(0L, liveStart, now, fromLiveIndex = true))
    }

    @Test
    fun anOlderEstimateDoesNotMoveTheStartBackwards() {
        val stored = now - 5 * day
        assertNull(ZikiStartPolicy.selectStartMs(stored, now - 10 * day, now))
    }

    @Test
    fun anEarlierFlashEstimateDoesNotReplaceAFreshLiveStart() {
        val stored = now - 2 * day
        assertNull(ZikiStartPolicy.selectStartMs(stored, now - 3 * day, now))
    }

    @Test
    fun aFlashCandidateOlderThanTheRatedLifetimeIsRejected() {
        assertNull(ZikiStartPolicy.selectStartMs(0L, now - 16 * day, now))
    }
}
