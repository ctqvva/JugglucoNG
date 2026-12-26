package tk.glucodata.drivers.sibionics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SibionicsHandoffLivePriorityTest {
    @Test fun boundedAttemptDoesNotRestartOnRepeatedCheckpointOrReconnect() {
        val gate = SibionicsHandoffLivePriority(135_000L)
        gate.begin(15, 1_000L)
        gate.begin(16, 61_000L)
        assertEquals(75_000L, gate.remainingMs(61_000L))
        gate.begin(17, 137_000L)
        assertEquals(0L, gate.remainingMs(137_000L))
        gate.reset() // real new acquisition (ownership release or reset)
        gate.begin(18, 137_000L)
        assertEquals(135_000L, gate.remainingMs(137_000L))
    }

    @Test fun oldIndexOrStaleTimestampCannotCompleteActualLiveReservation() {
        val gate = SibionicsHandoffLivePriority(135_000L)
        val now = 1_800_000_000_000L
        gate.begin(15, 1_000L)
        gate.acceptedLive(14, now, now) // old terminal replay
        gate.acceptedLive(15, now - 121_000L, now)
        gate.acceptedLive(15, now + 16_000L, now)
        assertTrue(gate.remainingMs(61_000L) > 0L)
        gate.acceptedLive(15, now - 1_000L, now)
        assertEquals(0L, gate.remainingMs(61_000L))
        gate.begin(16, 61_001L)
        assertEquals(0L, gate.remainingMs(61_001L))
    }

    @Test fun noKnownCursorMeansEssentialReplayIsNeverDelayed() {
        val gate = SibionicsHandoffLivePriority(135_000L)
        gate.begin(1, 1_000L)
        assertEquals(0L, gate.remainingMs(1_000L))
    }
}
