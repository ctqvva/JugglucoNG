package tk.glucodata

import android.view.Display
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.accessibility.AodDozeWindowReattacher
import tk.glucodata.accessibility.AodDozeWindowReattacher.Outcome

class AodDozeWindowReattacherTests {

    private class FakeView(
        var attached: Boolean = true,
        var parented: Boolean = true,
        var displayState: Int? = Display.STATE_DOZE_SUSPEND,
    )

    private data class FakeParams(val x: Int, val y: Int)

    private class FakeHost : AodDozeWindowReattacher.WindowHost<FakeView, FakeParams> {
        val ops = mutableListOf<String>()
        var lastAddedParams: FakeParams? = null
        var lastUpdatedParams: FakeParams? = null
        var failRemoveWith: Throwable? = null
        var removeDetachesEvenOnThrow: Boolean = false
        var failAddWith: Throwable? = null
        var failUpdateWith: Throwable? = null

        override fun isAttachedToWindow(view: FakeView): Boolean = view.attached

        override fun hasParent(view: FakeView): Boolean = view.parented

        override fun displayState(view: FakeView): Int? = view.displayState

        override fun removeViewImmediate(view: FakeView) {
            ops += "remove"
            failRemoveWith?.let { err ->
                if (removeDetachesEvenOnThrow) {
                    view.attached = false
                    view.parented = false
                }
                throw err
            }
            view.attached = false
            view.parented = false
        }

        override fun addView(view: FakeView, params: FakeParams) {
            ops += "add(${params.x},${params.y})"
            failAddWith?.let { throw it }
            lastAddedParams = params
            view.parented = true
            view.attached = true
        }

        override fun updateViewLayout(view: FakeView, params: FakeParams) {
            ops += "update(${params.x},${params.y})"
            failUpdateWith?.let { throw it }
            lastUpdatedParams = params
        }
    }

    private fun samsungReattacher(
        onReattach: () -> Unit = {},
        onRecovery: () -> Unit = {},
    ): AodDozeWindowReattacher<FakeView, FakeParams> = AodDozeWindowReattacher(
        appliesToDevice = true,
        minIntervalMs = AodDozeWindowReattacher.MIN_INTERVAL_MS,
        onReattach = onReattach,
        onRecovery = onRecovery,
        onWarn = {},
        onError = { _, _ -> },
    )

    @Test
    fun appliesOnlyToNonWearSamsungDevices() {
        assertTrue(AodDozeWindowReattacher.appliesToDevice("samsung", isWearable = false))
        assertTrue(AodDozeWindowReattacher.appliesToDevice("SAMSUNG", isWearable = false))
        assertTrue(AodDozeWindowReattacher.appliesToDevice("Samsung", isWearable = false))
        assertFalse(AodDozeWindowReattacher.appliesToDevice("samsung", isWearable = true))
        assertFalse(AodDozeWindowReattacher.appliesToDevice("Google", isWearable = false))
        assertFalse(AodDozeWindowReattacher.appliesToDevice("Xiaomi", isWearable = false))
        assertFalse(AodDozeWindowReattacher.appliesToDevice("", isWearable = false))
        assertFalse(AodDozeWindowReattacher.appliesToDevice(null, isWearable = false))
    }

    @Test
    fun onlyDozeAndDozeSuspendAreEligibleDisplayStates() {
        assertTrue(AodDozeWindowReattacher.isDozingDisplayState(Display.STATE_DOZE))
        assertTrue(AodDozeWindowReattacher.isDozingDisplayState(Display.STATE_DOZE_SUSPEND))
        assertFalse(AodDozeWindowReattacher.isDozingDisplayState(Display.STATE_ON))
        assertFalse(AodDozeWindowReattacher.isDozingDisplayState(Display.STATE_OFF))
        assertFalse(AodDozeWindowReattacher.isDozingDisplayState(Display.STATE_UNKNOWN))
        assertFalse(AodDozeWindowReattacher.isDozingDisplayState(Display.STATE_VR))
        assertFalse(AodDozeWindowReattacher.isDozingDisplayState(Display.STATE_ON_SUSPEND))
    }

    @Test
    fun reattachesSamsungOverlayInDozeSuspendWithUpdatedParamsAndThrottles() {
        var reattachCount = 0
        val reattacher = samsungReattacher(onReattach = { reattachCount++ })
        val host = FakeHost()
        val view = FakeView(displayState = Display.STATE_DOZE_SUSPEND)
        val t0 = 1_000_000L

        // First doze commit reattaches directly with updated burn-in params (no redundant updateViewLayout).
        assertEquals(
            Outcome.REATTACHED,
            reattacher.commit(host, view, FakeParams(3, -2), isInteractive = false, allowDozeReattach = true, nowElapsed = t0),
        )
        assertEquals(listOf("remove", "add(3,-2)"), host.ops)
        assertEquals(1, reattachCount)

        // Within MIN_INTERVAL_MS (e.g. second sensor / Room write / late tick), only updates layout.
        host.ops.clear()
        assertEquals(
            Outcome.UPDATED_LAYOUT,
            reattacher.commit(
                host,
                view,
                FakeParams(4, 0),
                isInteractive = false,
                allowDozeReattach = true,
                nowElapsed = t0 + AodDozeWindowReattacher.MIN_INTERVAL_MS - 1L,
            ),
        )
        assertEquals(listOf("update(4,0)"), host.ops)
        assertEquals(1, reattachCount)

        // At MIN_INTERVAL_MS, reattaches again with the new params.
        host.ops.clear()
        assertEquals(
            Outcome.REATTACHED,
            reattacher.commit(
                host,
                view,
                FakeParams(3, 2),
                isInteractive = false,
                allowDozeReattach = true,
                nowElapsed = t0 + AodDozeWindowReattacher.MIN_INTERVAL_MS,
            ),
        )
        assertEquals(listOf("remove", "add(3,2)"), host.ops)
        assertEquals(2, reattachCount)
    }

    @Test
    fun reattachesInStateDozeAsWellAsDozeSuspend() {
        val reattacher = samsungReattacher()
        val host = FakeHost()
        val view = FakeView(displayState = Display.STATE_DOZE)

        assertEquals(
            Outcome.REATTACHED,
            reattacher.commit(host, view, FakeParams(0, 3), isInteractive = false, allowDozeReattach = true, nowElapsed = 5_000L),
        )
        assertEquals(listOf("remove", "add(0,3)"), host.ops)
    }

    @Test
    fun neverReattachesOnNonSamsungInteractiveOrNonDozingStates() {
        val host = FakeHost()
        val view = FakeView(displayState = Display.STATE_DOZE_SUSPEND)

        // Non-Samsung device in DOZE_SUSPEND only updates layout.
        val pixelReattacher = AodDozeWindowReattacher<FakeView, FakeParams>(
            appliesToDevice = false,
            onWarn = {},
            onError = { _, _ -> },
        )
        assertEquals(
            Outcome.UPDATED_LAYOUT,
            pixelReattacher.commit(host, view, FakeParams(1, 1), isInteractive = false, allowDozeReattach = true, nowElapsed = 10_000L),
        )
        assertEquals(listOf("update(1,1)"), host.ops)

        // Samsung device while interactive (even if display still transiently reports STATE_DOZE).
        val samsung = samsungReattacher()
        host.ops.clear()
        view.displayState = Display.STATE_DOZE
        assertEquals(
            Outcome.UPDATED_LAYOUT,
            samsung.commit(host, view, FakeParams(2, 2), isInteractive = true, allowDozeReattach = true, nowElapsed = 20_000L),
        )
        assertEquals(listOf("update(2,2)"), host.ops)

        // Samsung device with STATE_OFF or STATE_ON or null display.
        for (state in listOf(Display.STATE_OFF, Display.STATE_ON, null)) {
            host.ops.clear()
            view.displayState = state
            assertEquals(
                Outcome.UPDATED_LAYOUT,
                samsung.commit(host, view, FakeParams(3, 3), isInteractive = false, allowDozeReattach = true, nowElapsed = 100_000L),
            )
            assertEquals(listOf("update(3,3)"), host.ops)
        }
    }

    @Test
    fun initialCreationCommitUpdatesLayoutBeforeFirstTraversalAndDoesNotConsumeThrottle() {
        val reattacher = samsungReattacher()
        val host = FakeHost()
        // Immediately after WindowManager.addView(), parent is set but isAttachedToWindow is false.
        val newlyAddedView = FakeView(attached = false, parented = true, displayState = null)

        assertEquals(
            Outcome.UPDATED_LAYOUT,
            reattacher.commit(
                host,
                newlyAddedView,
                FakeParams(0, 100),
                isInteractive = false,
                allowDozeReattach = false,
                nowElapsed = 1_000L,
            ),
        )
        assertEquals(listOf("update(0,100)"), host.ops)

        // Once traversal attaches the view and a real reading update arrives 10s later in DOZE_SUSPEND,
        // reattach is immediately available because initial creation did not consume the throttle.
        host.ops.clear()
        newlyAddedView.attached = true
        newlyAddedView.displayState = Display.STATE_DOZE_SUSPEND
        assertEquals(
            Outcome.REATTACHED,
            reattacher.commit(
                host,
                newlyAddedView,
                FakeParams(3, 98),
                isInteractive = false,
                allowDozeReattach = true,
                nowElapsed = 11_000L,
            ),
        )
        assertEquals(listOf("remove", "add(3,98)"), host.ops)
    }

    @Test
    fun failedReattachAddRecoversImmediatelyEvenAfterScreenBecomesInteractive() {
        var recoveries = 0
        val reattacher = samsungReattacher(onRecovery = { recoveries++ })
        val host = FakeHost()
        val view = FakeView(displayState = Display.STATE_DOZE_SUSPEND)
        val t0 = 500_000L

        // removeViewImmediate succeeds, addView fails -> view is detached and marked for recovery.
        host.failAddWith = RuntimeException("transient WindowManager failure")
        assertEquals(
            Outcome.REATTACH_ADD_FAILED,
            reattacher.commit(host, view, FakeParams(3, -2), isInteractive = false, allowDozeReattach = true, nowElapsed = t0),
        )
        assertTrue(reattacher.isPendingRecovery(view))
        assertFalse(view.attached)
        assertFalse(view.parented)
        assertEquals(listOf("remove", "add(3,-2)"), host.ops)

        // A second attempt while still failing stays pending and does not call updateViewLayout.
        host.ops.clear()
        assertEquals(
            Outcome.RECOVERY_ADD_FAILED,
            reattacher.commit(host, view, FakeParams(3, -2), isInteractive = false, allowDozeReattach = false, nowElapsed = t0 + 1_000L),
        )
        assertTrue(reattacher.isPendingRecovery(view))
        assertEquals(listOf("add(3,-2)"), host.ops)

        // User wakes the screen to the interactive lock screen 2s later: recovery still puts the view back.
        host.failAddWith = null
        host.ops.clear()
        view.displayState = Display.STATE_ON
        assertEquals(
            Outcome.RECOVERED,
            reattacher.commit(host, view, FakeParams(0, 100), isInteractive = true, allowDozeReattach = false, nowElapsed = t0 + 2_000L),
        )
        assertFalse(reattacher.isPendingRecovery(view))
        assertTrue(view.attached)
        assertEquals(1, recoveries)
        assertEquals(listOf("add(0,100)"), host.ops)

        // Returning to DOZE_SUSPEND 5s after recovery does not immediately tear down the recovered window.
        host.ops.clear()
        view.displayState = Display.STATE_DOZE_SUSPEND
        assertEquals(
            Outcome.UPDATED_LAYOUT,
            reattacher.commit(host, view, FakeParams(3, 98), isInteractive = false, allowDozeReattach = true, nowElapsed = t0 + 7_000L),
        )
        assertEquals(listOf("update(3,98)"), host.ops)
    }

    @Test
    fun resetOnHideOrShutdownPreventsReaddingPreviouslyFailedView() {
        val reattacher = samsungReattacher()
        val host = FakeHost()
        val view = FakeView(displayState = Display.STATE_DOZE_SUSPEND)

        host.failAddWith = IllegalStateException("token unavailable")
        assertEquals(
            Outcome.REATTACH_ADD_FAILED,
            reattacher.commit(host, view, FakeParams(0, 0), isInteractive = false, allowDozeReattach = true, nowElapsed = 50_000L),
        )
        assertTrue(reattacher.isPendingRecovery(view))

        // Overlay hidden or service shutting down.
        reattacher.reset()
        assertFalse(reattacher.isPendingRecovery(view))

        host.failAddWith = null
        host.ops.clear()
        assertEquals(
            Outcome.SKIPPED_DETACHED,
            reattacher.commit(host, view, FakeParams(0, 0), isInteractive = false, allowDozeReattach = true, nowElapsed = 51_000L),
        )
        assertTrue("reset view must never be re-added", host.ops.isEmpty())
    }

    @Test
    fun failedRemoveFallsBackToLayoutUpdateWhenStillAttachedAndRespectsThrottle() {
        val reattacher = samsungReattacher()
        val host = FakeHost()
        val view = FakeView(displayState = Display.STATE_DOZE_SUSPEND)
        val t0 = 200_000L

        host.failRemoveWith = RuntimeException("remove blocked")
        assertEquals(
            Outcome.REATTACH_REMOVE_FAILED_UPDATED_LAYOUT,
            reattacher.commit(host, view, FakeParams(4, 0), isInteractive = false, allowDozeReattach = true, nowElapsed = t0),
        )
        assertFalse(reattacher.isPendingRecovery(view))
        assertEquals(listOf("remove", "update(4,0)"), host.ops)

        // Throttled: next update within MIN_INTERVAL_MS does not hammer removeViewImmediate again.
        host.ops.clear()
        assertEquals(
            Outcome.UPDATED_LAYOUT,
            reattacher.commit(host, view, FakeParams(4, 1), isInteractive = false, allowDozeReattach = true, nowElapsed = t0 + 1_000L),
        )
        assertEquals(listOf("update(4,1)"), host.ops)
    }

    @Test
    fun failedRemoveThatLeavesViewDetachedDoesNotForceAddOrUpdate() {
        val reattacher = samsungReattacher()
        val host = FakeHost()
        val view = FakeView(displayState = Display.STATE_DOZE_SUSPEND)

        host.failRemoveWith = IllegalArgumentException("already detached")
        host.removeDetachesEvenOnThrow = true
        assertEquals(
            Outcome.REATTACH_REMOVE_FAILED,
            reattacher.commit(host, view, FakeParams(4, 0), isInteractive = false, allowDozeReattach = true, nowElapsed = 300_000L),
        )
        assertFalse(reattacher.isPendingRecovery(view))
        assertEquals(listOf("remove"), host.ops)
    }

    @Test
    fun externallyDetachedViewIsSkippedWithoutWindowCalls() {
        val reattacher = samsungReattacher()
        val host = FakeHost()
        val detachedView = FakeView(attached = false, parented = false, displayState = null)

        assertEquals(
            Outcome.SKIPPED_DETACHED,
            reattacher.commit(host, detachedView, FakeParams(0, 0), isInteractive = false, allowDozeReattach = true, nowElapsed = 10_000L),
        )
        assertTrue(host.ops.isEmpty())
    }

    @Test
    fun pendingRecoveryDoesNotCallAddViewWhenParentIsStillPresent() {
        val reattacher = samsungReattacher()
        val host = FakeHost()
        val view = FakeView(displayState = Display.STATE_DOZE_SUSPEND)

        host.failAddWith = RuntimeException("boom")
        assertEquals(
            Outcome.REATTACH_ADD_FAILED,
            reattacher.commit(host, view, FakeParams(0, 0), isInteractive = false, allowDozeReattach = true, nowElapsed = 10_000L),
        )
        // Simulate mid-transition state where parent is still non-null while not yet attached.
        host.failAddWith = null
        host.ops.clear()
        view.parented = true
        view.attached = false

        assertEquals(
            Outcome.SKIPPED_DETACHED,
            reattacher.commit(host, view, FakeParams(0, 0), isInteractive = false, allowDozeReattach = false, nowElapsed = 11_000L),
        )
        assertTrue(host.ops.isEmpty())
        assertTrue(reattacher.isPendingRecovery(view))
    }

    @Test
    fun replacingOverlayViewClearsStalePendingRecovery() {
        val reattacher = samsungReattacher()
        val host = FakeHost()
        val oldView = FakeView(displayState = Display.STATE_DOZE_SUSPEND)
        val newView = FakeView(displayState = Display.STATE_DOZE_SUSPEND)

        host.failAddWith = RuntimeException("boom")
        assertEquals(
            Outcome.REATTACH_ADD_FAILED,
            reattacher.commit(host, oldView, FakeParams(0, 0), isInteractive = false, allowDozeReattach = true, nowElapsed = 10_000L),
        )
        assertTrue(reattacher.isPendingRecovery(oldView))

        host.failAddWith = null
        host.ops.clear()
        assertEquals(
            Outcome.UPDATED_LAYOUT,
            reattacher.commit(host, newView, FakeParams(1, 2), isInteractive = false, allowDozeReattach = false, nowElapsed = 11_000L),
        )
        assertFalse(reattacher.isPendingRecovery(oldView))
        assertFalse(reattacher.isPendingRecovery(newView))
        assertEquals(listOf("update(1,2)"), host.ops)
    }

    @Test
    fun clockStepBackDoesNotTriggerEarlyReattach() {
        val reattacher = samsungReattacher()
        val host = FakeHost()
        val view = FakeView(displayState = Display.STATE_DOZE_SUSPEND)

        assertEquals(
            Outcome.REATTACHED,
            reattacher.commit(host, view, FakeParams(0, 0), isInteractive = false, allowDozeReattach = true, nowElapsed = 100_000L),
        )
        host.ops.clear()
        assertEquals(
            Outcome.UPDATED_LAYOUT,
            reattacher.commit(host, view, FakeParams(1, 1), isInteractive = false, allowDozeReattach = true, nowElapsed = 50_000L),
        )
        assertEquals(listOf("update(1,1)"), host.ops)
    }
}
