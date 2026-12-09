package tk.glucodata.accessibility

import android.os.Build
import android.view.Display
import android.view.View
import android.view.WindowManager
import tk.glucodata.Applic
import tk.glucodata.BatteryTrace
import tk.glucodata.Log

/**
 * Samsung always-on display refresh workaround for [AODOverlayService].
 *
 * Adapted from `ModAodWindow` in `lbarmen/JugglucoNGmod` (commit `3833f1e4e`, 2026-11-27),
 * which observed on Samsung One UI 6.1 that the AOD panel remains in [Display.STATE_DOZE_SUSPEND]
 * and does not reliably push redraws or layout updates of an existing overlay window until the
 * system periodically wakes the display, whereas removing and re-adding the window makes the
 * updated frame visible (consistent with xDrip+'s `AlwaysOnDisplayService` window replacement).
 *
 * Behavior:
 * - Restricted to non-Wear Samsung devices (`Build.MANUFACTURER` equals `"samsung"`, case-insensitive).
 * - Only reattaches when [allowDozeReattach] is true, the view is attached, the device is not
 *   interactive, the view's display is in [Display.STATE_DOZE] or [Display.STATE_DOZE_SUSPEND],
 *   and at least [minIntervalMs] has elapsed since the previous reattachment attempt.
 * - Reattaches using the already-updated [WindowManager.LayoutParams], avoiding a redundant
 *   `updateViewLayout` IPC before teardown and applying updated burn-in offsets immediately.
 * - If `removeViewImmediate` succeeds and `addView` fails, tracks the detached view for recovery
 *   so the next refresh or screen transition re-adds it without waiting for [minIntervalMs], even
 *   if the screen has since become interactive.
 * - [reset] clears recovery and throttle state when the overlay is hidden or the service shuts
 *   down so a detached view is never re-added afterward.
 *
 * Main thread only; the caller owns the service lifecycle and monotonic clock.
 */
internal class AodDozeWindowReattacher<V : Any, P : Any>(
    private val appliesToDevice: Boolean,
    private val minIntervalMs: Long = MIN_INTERVAL_MS,
    private val onReattach: () -> Unit = {},
    private val onRecovery: () -> Unit = {},
    private val onWarn: (String) -> Unit = { Log.w(TAG, it) },
    private val onError: (String, Throwable) -> Unit = { msg, t -> Log.stack(TAG, msg, t) },
) {
    interface WindowHost<V : Any, P : Any> {
        fun isAttachedToWindow(view: V): Boolean
        fun hasParent(view: V): Boolean
        fun displayState(view: V): Int?
        fun removeViewImmediate(view: V)
        fun addView(view: V, params: P)
        fun updateViewLayout(view: V, params: P)
    }

    enum class Outcome {
        UPDATED_LAYOUT,
        REATTACHED,
        RECOVERED,
        REATTACH_REMOVE_FAILED_UPDATED_LAYOUT,
        REATTACH_REMOVE_FAILED,
        REATTACH_ADD_FAILED,
        RECOVERY_ADD_FAILED,
        SKIPPED_DETACHED,
    }

    private var lastReattachElapsed: Long? = null
    private var pendingRecoveryView: V? = null

    fun isPendingRecovery(view: V?): Boolean = view != null && pendingRecoveryView === view

    /** Clear pending recovery and throttle state on overlay hide or service shutdown. */
    fun reset() {
        lastReattachElapsed = null
        pendingRecoveryView = null
    }

    /**
     * Commit updated content/layout [params] for [view].
     *
     * On non-applicable devices, interactive screens, non-dozing display states, or within
     * [minIntervalMs] of the last reattach attempt, this performs a standard `updateViewLayout`.
     */
    fun commit(
        host: WindowHost<V, P>,
        view: V,
        params: P,
        isInteractive: Boolean,
        allowDozeReattach: Boolean,
        nowElapsed: Long,
    ): Outcome {
        if (pendingRecoveryView != null && pendingRecoveryView !== view) {
            pendingRecoveryView = null
        }

        // Recover a view that we previously removed during a failed reattach attempt, even if
        // the screen has since become interactive or the throttle interval has not elapsed.
        if (pendingRecoveryView === view) {
            if (host.isAttachedToWindow(view)) {
                pendingRecoveryView = null
            } else if (!host.hasParent(view)) {
                return try {
                    host.addView(view, params)
                    pendingRecoveryView = null
                    lastReattachElapsed = nowElapsed
                    onRecovery()
                    Outcome.RECOVERED
                } catch (t: Throwable) {
                    onError("overlay reattach recovery failed", t)
                    Outcome.RECOVERY_ADD_FAILED
                }
            } else {
                // Still parented by a ViewRootImpl; calling addView would throw IllegalStateException.
                return Outcome.SKIPPED_DETACHED
            }
        }

        val attached = host.isAttachedToWindow(view)
        val parented = host.hasParent(view)
        val displayState = if (attached) host.displayState(view) else null

        if (allowDozeReattach &&
            appliesToDevice &&
            attached &&
            !isInteractive &&
            displayState != null &&
            isDue(displayState, nowElapsed, lastReattachElapsed, minIntervalMs)
        ) {
            lastReattachElapsed = nowElapsed
            try {
                host.removeViewImmediate(view)
            } catch (t: Throwable) {
                onWarn("overlay removeViewImmediate failed: ${t.javaClass.simpleName}")
                return if (host.isAttachedToWindow(view) || host.hasParent(view)) {
                    tryUpdateLayout(host, view, params, Outcome.REATTACH_REMOVE_FAILED_UPDATED_LAYOUT)
                } else {
                    Outcome.REATTACH_REMOVE_FAILED
                }
            }
            return try {
                host.addView(view, params)
                pendingRecoveryView = null
                onReattach()
                Outcome.REATTACHED
            } catch (t: Throwable) {
                pendingRecoveryView = view
                onError("overlay reattach addView failed", t)
                Outcome.REATTACH_ADD_FAILED
            }
        }

        // Standard layout update. Checks parented as well as attached because immediately after
        // initial WindowManager.addView() the view has a ViewRootImpl parent before the first
        // traversal dispatches onAttachedToWindow().
        if (!attached && !parented) {
            return Outcome.SKIPPED_DETACHED
        }
        return tryUpdateLayout(host, view, params, Outcome.UPDATED_LAYOUT)
    }

    private fun tryUpdateLayout(
        host: WindowHost<V, P>,
        view: V,
        params: P,
        successOutcome: Outcome,
    ): Outcome {
        return try {
            host.updateViewLayout(view, params)
            successOutcome
        } catch (t: Throwable) {
            onWarn("overlay updateViewLayout failed: ${t.javaClass.simpleName}")
            Outcome.SKIPPED_DETACHED
        }
    }

    companion object {
        private const val TAG = "AodDozeReattach"

        /**
         * Below a minute so a slightly late minute tick does not defer the next reattachment
         * by an entire extra minute, while still preventing burst reattachments.
         */
        internal const val MIN_INTERVAL_MS = 40_000L

        internal fun appliesToDevice(manufacturer: String?, isWearable: Boolean = false): Boolean =
            !isWearable && manufacturer.equals("samsung", ignoreCase = true)

        internal fun isDozingDisplayState(state: Int): Boolean =
            state == Display.STATE_DOZE || state == Display.STATE_DOZE_SUSPEND

        internal fun isDue(
            displayState: Int,
            nowElapsed: Long,
            lastReattachElapsed: Long?,
            minIntervalMs: Long = MIN_INTERVAL_MS,
        ): Boolean =
            isDozingDisplayState(displayState) &&
                (lastReattachElapsed == null || nowElapsed - lastReattachElapsed >= minIntervalMs)

        fun forService(): AodDozeWindowReattacher<View, WindowManager.LayoutParams> =
            AodDozeWindowReattacher(
                appliesToDevice = appliesToDevice(Build.MANUFACTURER, Applic.isWearable),
                minIntervalMs = MIN_INTERVAL_MS,
                onReattach = { BatteryTrace.bump("aod.overlay.reattach", logEvery = 20L) },
                onRecovery = { BatteryTrace.bump("aod.overlay.reattach.recovered", logEvery = 20L) },
            )

        fun androidHost(wm: WindowManager): WindowHost<View, WindowManager.LayoutParams> =
            object : WindowHost<View, WindowManager.LayoutParams> {
                override fun isAttachedToWindow(view: View): Boolean = view.isAttachedToWindow
                override fun hasParent(view: View): Boolean = view.parent != null
                override fun displayState(view: View): Int? = view.display?.state
                override fun removeViewImmediate(view: View) = wm.removeViewImmediate(view)
                override fun addView(view: View, params: WindowManager.LayoutParams) = wm.addView(view, params)
                override fun updateViewLayout(view: View, params: WindowManager.LayoutParams) =
                    wm.updateViewLayout(view, params)
            }
    }
}
