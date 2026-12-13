package tk.glucodata

import android.os.SystemClock
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object UiRefreshBus {
    sealed interface Event {
        data object DataChanged : Event
        data object StatusOnly : Event
    }

    private val _events = MutableSharedFlow<Event>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private val _revision = MutableStateFlow(0L)

    val events = _events.asSharedFlow()
    val revision = _revision.asStateFlow()

    private fun bumpRevision() {
        _revision.update { it + 1L }
    }

    @JvmStatic
    fun requestScreenRedraw() = bumpRevision()

    @JvmStatic
    fun requestDataRefresh() = requestDataRefresh(WearRefresh.DATA)

    /** Keep a trailing refresh for a received chunk even if no more chunks follow. */
    internal fun requestSyncedDataRefresh() = requestDataRefresh(WearRefresh.SYNC)

    /** Publish live readings and sensor removal without waiting for a history burst. */
    @JvmStatic
    fun requestImmediateDataRefresh() = requestDataRefresh(WearRefresh.IMMEDIATE)

    private enum class WearRefresh { DATA, SYNC, IMMEDIATE }

    private fun requestDataRefresh(wearRefresh: WearRefresh) {
        bumpRevision()
        _events.tryEmit(Event.DataChanged)
        Notify.scheduleDataChangedRefresh()
        // Phone widgets need the broadcast. On Wear the AOD receiver already observes revision.
        if (!Applic.isWearable) GlucoseUpdateBroadcaster.send(Applic.app)
        if (Applic.isWearable) refreshWearSurfaces(wearRefresh)
    }

    // Keep the existing spacing for bursts of history chunks and settings changes.
    // Retain a trailing redraw so a chunk carrying the latest phone reading is never lost.
    private const val WEAR_REFRESH_INTERVAL_MS = 20_000L
    private val wearRefreshLock = Any()
    private var lastWearRefreshAt = -WEAR_REFRESH_INTERVAL_MS
    private var wearRefreshPending = false
    private val pendingWearRefresh = Runnable {
        synchronized(wearRefreshLock) {
            if (!wearRefreshPending) return@Runnable
            val now = SystemClock.elapsedRealtime()
            // A live refresh may have canceled this callback while it was dequeued.
            // A later data event can already have posted the same runnable again.
            if (now < lastWearRefreshAt + WEAR_REFRESH_INTERVAL_MS) return@Runnable
            wearRefreshPending = false
            lastWearRefreshAt = now
        }
        dispatchWearRefresh()
    }

    private fun refreshWearSurfaces(refresh: WearRefresh) {
        if (GlucoseValueRefreshAccess.get() == null) return
        synchronized(wearRefreshLock) {
            val now = SystemClock.elapsedRealtime()
            val next = lastWearRefreshAt + WEAR_REFRESH_INTERVAL_MS
            if (refresh != WearRefresh.IMMEDIATE && now < next) {
                if (refresh == WearRefresh.SYNC && !wearRefreshPending) {
                    wearRefreshPending = Applic.getHandler().postDelayed(pendingWearRefresh, next - now)
                }
                return
            }
            if (wearRefreshPending) {
                wearRefreshPending = false
                Applic.getHandler().removeCallbacks(pendingWearRefresh)
            }
            lastWearRefreshAt = now
        }
        dispatchWearRefresh()
    }

    private fun dispatchWearRefresh() {
        runCatching { GlucoseValueRefreshAccess.get()?.updateAll() }
    }

    @JvmStatic
    fun requestStatusRefresh() {
        _events.tryEmit(Event.StatusOnly)
        runCatching { Floating.invalidatefloat() }
        // The phone ongoing notification reconciles through the same coalesced visual
        // path as data changes (bounded debounce in Notify); status-only work never
        // broadcasts, alarms, or retriggers alertwatch delivery.
        runCatching { Notify.scheduleStatusChangedRefresh() }
    }
}
