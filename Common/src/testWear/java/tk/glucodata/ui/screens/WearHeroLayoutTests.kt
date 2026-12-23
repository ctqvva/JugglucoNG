package tk.glucodata.ui.screens

import org.junit.Assert.*
import org.junit.Test

class WearHeroLayoutTests {
    @Test fun journalUsesActualSpareSideSpaceWithoutCrowdingHero() {
        assertTrue(heroJournalFitsSides(203, 91, 56, 32, 29, 45, 21, 15, 3))
        assertFalse(heroJournalFitsSides(203, 150, 40, 32, 29, 45, 21, 15, 3))
        assertFalse(heroJournalFitsSides(203, 91, 56, 40, 29, 45, 21, 15, 3))
        assertFalse(heroJournalFitsSides(203, 91, 40, 32, 29, 45, 21, 15, 3))
    }

    @Test fun ordinaryTwoSensorWatchFitsBothReadingsInline() {
        assertTrue(heroFitsInline(192, 1f, 1, false))
    }
    @Test fun constrainedOrMultiLaneReadingsRemainStacked() {
        assertFalse(heroFitsInline(192, 1.3f, 1, false))
        assertFalse(heroFitsInline(160, 1f, 1, false))
        assertFalse(heroFitsInline(192, 1f, 2, false))
        assertFalse(heroFitsInline(192, 1f, 1, true))
    }
}
