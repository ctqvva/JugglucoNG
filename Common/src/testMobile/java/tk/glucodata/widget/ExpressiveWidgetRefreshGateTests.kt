package tk.glucodata.widget

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpressiveWidgetRefreshGateTests {
    @Test
    fun screenOffReadingsCoalesceIntoOneLatestRefreshOnWake() {
        val gate = ExpressiveWidgetRefreshGate()

        repeat(375) { assertFalse(gate.onReadingUpdate(interactive = false, forced = false)) }
        assertTrue(gate.onScreenOn())
        assertFalse(gate.onScreenOn())
    }

    @Test
    fun interactiveReadingsStillRefreshImmediately() {
        val gate = ExpressiveWidgetRefreshGate()

        assertFalse(gate.onReadingUpdate(interactive = false, forced = false))
        assertTrue(gate.onReadingUpdate(interactive = true, forced = false))
        assertFalse(gate.onScreenOn())
        assertTrue(gate.onReadingUpdate(interactive = true, forced = false))
    }

    @Test
    fun forcedExpiryAndSelectionRefreshOffScreenWithoutDoubleWorkOnWake() {
        val gate = ExpressiveWidgetRefreshGate()

        assertFalse(gate.onReadingUpdate(interactive = false, forced = false))
        assertTrue(gate.onReadingUpdate(interactive = false, forced = true))
        assertFalse(gate.onScreenOn())
        assertFalse(gate.onReadingUpdate(interactive = false, forced = false))
        assertTrue(gate.onScreenOn())
    }
}
