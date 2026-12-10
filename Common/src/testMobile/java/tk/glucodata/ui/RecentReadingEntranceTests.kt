package tk.glucodata.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentReadingEntranceTests {
    @Test
    fun firstSnapshotIsStaticAndOnlyAnAdvancingHeadAnimates() {
        val entrance = RecentReadingEntrance()
        assertFalse(entrance.shouldAnimate(200L, 200L, 100L))
        entrance.recordHead(200L)

        assertFalse(entrance.shouldAnimate(200L, 200L, 100L)) // Same reading re-rendered.
        assertFalse(entrance.shouldAnimate(150L, 150L, 100L)) // History changed below the head.
        assertTrue(entrance.shouldAnimate(300L, 300L, 100L))
        entrance.recordHead(300L)
        assertFalse(entrance.shouldAnimate(300L, 300L, 100L))
    }

    @Test
    fun readingsCollectedWhileHiddenDoNotReplayOnResume() {
        val entrance = RecentReadingEntrance()
        entrance.recordHead(100L)

        assertFalse(entrance.shouldAnimate(200L, 200L, null))
        assertFalse(entrance.shouldAnimate(200L, 200L, 250L))
        entrance.recordHead(200L)
        assertTrue(entrance.shouldAnimate(300L, 300L, 250L))
    }

    @Test
    fun foregroundReceiptAnimatesAnEarlierMeasurementButRecoveryDoesNot() {
        val entrance = RecentReadingEntrance()
        entrance.recordHead(100L)
        assertTrue(entrance.shouldAnimate(200L, 400L, 300L))
        assertFalse(entrance.shouldAnimate(350L, null, 300L))
        entrance.recordHead(350L)
        assertTrue(entrance.shouldAnimate(450L, 455L, 300L))
    }

    @Test
    fun aTemporaryEmptyOrOlderSnapshotDoesNotResetTheWatermark() {
        val entrance = RecentReadingEntrance()
        entrance.recordHead(300L)
        entrance.recordHead(null)
        entrance.recordHead(200L)

        assertFalse(entrance.shouldAnimate(300L, 300L, 100L))
        assertTrue(entrance.shouldAnimate(400L, 400L, 100L))
    }
}
