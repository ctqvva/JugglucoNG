package tk.glucodata.ui.screens

import org.junit.Assert.*
import org.junit.Test

class WearHeroLayoutTests {
    @Test fun journalChecksTheRoundBezelAndMovesOnlyTheChips() {
        val screen = HeroJournalScreen(0f, 20f, 1f, 1f, 203, 203, true)
        assertFalse(screen.contains(21, 0, 32, 45, 4))
        val y = heroJournalSideY(screen, 21, 32, 45, 5, 28, 4)
        assertNotNull(y)
        assertTrue(y!! > 5)
        assertTrue(screen.contains(21, y, 32, 45, 4))
        assertNull(heroJournalSideY(screen, 2, 32, 45, 5, 28, 4))
        val scaled = HeroJournalScreen(0f, 40f, 2f, 2f, 406, 406, true)
        assertEquals(y, heroJournalSideY(scaled, 21, 32, 45, 5, 28, 4))
        val square = screen.copy(round = false)
        assertEquals(5, heroJournalSideY(square, 21, 32, 45, 5, 28, 4))
    }

    @Test fun compactHorizontalTotalsFitBelowWideHero() {
        val screen = HeroJournalScreen(0f, 20f, 1f, 1f, 203, 203, true)
        val width = 145
        val x = (203 - width) / 2
        val y = heroJournalSideY(screen, x, width, 15, 50, 62, 4)
        assertEquals(50, y)
        assertTrue(screen.contains(x, y!!, width, 15, 4))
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
