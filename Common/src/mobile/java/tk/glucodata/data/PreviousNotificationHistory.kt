package tk.glucodata.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import tk.glucodata.Notify
import tk.glucodata.data.calibration.CalibrationManager
import tk.glucodata.ui.GlucosePoint

/**
 * One bounded Room subscription for the regular phone notification. A cold draw
 * proceeds immediately. Only changed history asks for another visual refresh.
 */
internal class PreviousNotificationHistory(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val observe: (Long, Collection<String>) -> Flow<List<GlucosePoint>> = { start, excluded ->
        HistoryRepository().previousChartPoints(start, Long.MAX_VALUE, excluded)
    },
    private val refresh: () -> Unit = { Notify.scheduleDataChangedRefresh() },
) {
    private class Window(val start: Long, val excluded: Set<String>, val graceHours: Int?) {
        var rows: List<GlucosePoint> = emptyList()
    }

    private var window: Window? = null
    private var collector: Job? = null

    @Synchronized
    fun invalidate() {
        window = null
        collector?.cancel()
        collector = null
    }

    @Synchronized
    fun read(startMs: Long, excluded: Set<String>): List<GlucosePoint> {
        val start = ReadingDisplay.minuteOf(startMs)
        // The redraw can beat the Room collector. Never serve a snapshot resolved
        // under another policy, even for the overlapping tail of a moving window.
        val graceHours = CalibrationManager.displaySealGraceHours.value.takeIf {
            CalibrationManager.freezeDisplayedValues.value
        }
        val current = window?.takeIf {
            it.excluded == excluded && it.graceHours == graceHours
        }
        if (current == null || current.start != start || collector?.isActive != true) {
            invalidate()
            val next = Window(start, excluded, graceHours)
            // The collector may time out between five-minute readings. Its overlapping
            // rows are still usable while the replacement subscription starts.
            if (current != null && start >= current.start) {
                next.rows = current.rows.dropWhile { it.timestamp < start }
            }
            window = next
            collector = scope.launch {
                try {
                    // Stop observing if the notification or chart is switched off.
                    withTimeoutOrNull(2 * ReadingDisplay.MINUTE_MS) {
                        observe(start, excluded).distinctUntilChanged().collect { rows ->
                            val changed = synchronized(this@PreviousNotificationHistory) {
                                if (window !== next || next.rows == rows) false else {
                                    next.rows = rows
                                    true
                                }
                            }
                            if (changed) refresh()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    tk.glucodata.Log.stack("PreviousHistory", "notification history", e)
                }
            }
        }
        return window!!.rows.dropWhile { it.timestamp < startMs }
    }
}
