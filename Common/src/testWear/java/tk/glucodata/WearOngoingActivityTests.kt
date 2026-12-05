package tk.glucodata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WearOngoingActivityTests {
    @Test
    fun unchangedStatusSkipsReposting() {
        val gate = OngoingActivityUpdateGate()
        gate.onAttached("6.2")

        assertNull(gate.planStatusUpdate(displayOff = false, notificationId = 1, currentText = "6.2"))
        assertFalse(gate.hasDeferred())
        assertNull(gate.consumeDeferredOnDisplayActive())
    }

    @Test
    fun changedStatusPublishesImmediatelyWhenDisplayIsOnOrDoze() {
        val gate = OngoingActivityUpdateGate()
        gate.onAttached("6.2")

        val planned = gate.planStatusUpdate(displayOff = false, notificationId = 1, currentText = "6.5")
        assertEquals("6.5", planned)
        gate.recordStatusPublished("6.5")
        assertNull(gate.planStatusUpdate(displayOff = false, notificationId = 1, currentText = "6.5"))
    }

    @Test
    fun changedStatusWhileDisplayOffDefersUntilDisplayWakes() {
        val gate = OngoingActivityUpdateGate()
        gate.onAttached("6.2")

        assertNull(gate.planStatusUpdate(displayOff = true, notificationId = 42, currentText = "6.4"))
        assertNull(gate.planStatusUpdate(displayOff = true, notificationId = 42, currentText = "6.7"))
        assertTrue(gate.hasDeferred())

        // Display wakes: single flush requested and cleared.
        assertEquals(42, gate.consumeDeferredOnDisplayActive())
        assertFalse(gate.hasDeferred())
        assertNull(gate.consumeDeferredOnDisplayActive())

        // The wake flush now publishes the latest value immediately.
        assertEquals("6.7", gate.planStatusUpdate(displayOff = false, notificationId = 42, currentText = "6.7"))
    }

    @Test
    fun valueReturningToShownWhileDisplayOffClearsDeferredFlush() {
        val gate = OngoingActivityUpdateGate()
        gate.onAttached("6.2")

        assertNull(gate.planStatusUpdate(displayOff = true, notificationId = 42, currentText = "6.5"))
        // Value returns to what the ongoing activity already displays before the screen wakes.
        assertNull(gate.planStatusUpdate(displayOff = true, notificationId = 42, currentText = "6.2"))
        assertFalse(gate.hasDeferred())
        assertNull(gate.consumeDeferredOnDisplayActive())
    }

    @Test
    fun explicitStatusTextOverridesShownStateAndClearsDeferredUpdate() {
        val gate = OngoingActivityUpdateGate()
        gate.onAttached("6.2")
        assertNull(gate.planStatusUpdate(displayOff = true, notificationId = 42, currentText = "6.5"))

        gate.onExplicitTextPublished("Signal loss")
        assertFalse(gate.hasDeferred())
        assertNull(gate.consumeDeferredOnDisplayActive())
        // Next normal reading replaces the explicit message even if it matches the old value.
        assertEquals("6.2", gate.planStatusUpdate(displayOff = false, notificationId = 42, currentText = "6.2"))
    }

    @Test
    fun failedPublishDoesNotAdvanceShownStatus() {
        val gate = OngoingActivityUpdateGate()
        gate.onAttached("6.2")

        assertEquals("6.5", gate.planStatusUpdate(displayOff = false, notificationId = 1, currentText = "6.5"))
        // Caller did not call recordStatusPublished (e.g. recoverOngoingActivity returned null).
        assertEquals("6.5", gate.planStatusUpdate(displayOff = false, notificationId = 1, currentText = "6.5"))
    }
}
