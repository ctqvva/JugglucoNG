package tk.glucodata.widget

import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.BroadcastReceiver.PendingResult
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tk.glucodata.GlucoseUpdateBroadcaster
import tk.glucodata.Log

class ExpressiveWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = ExpressiveAppWidget()

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != GlucoseUpdateBroadcaster.ACTION_GLUCOSE_UPDATE) {
            // Launcher add/resize and system redraws keep their existing behavior.
            super.onReceive(context, intent)
            return
        }

        val app = context.applicationContext
        if (!hasWidgets(app)) return
        val watchesScreen = ensureScreenOnReceiver(app)
        val forced = intent.getBooleanExtra(GlucoseUpdateBroadcaster.EXTRA_REDRAW_NOW, false)
        val interactive = app.getSystemService(PowerManager::class.java)?.isInteractive ?: true
        if (!gate.onReadingUpdate(interactive || !watchesScreen, forced)) return

        // Once Glance is observing, update its content without scheduling another
        // SessionWorker. Force framework reconciliation for sparse expiry or
        // settings changes even if the current session is about to end.
        val hasSession = refreshState.subscriptionCount.value > 0
        refreshState.update { it + 1L }
        if (!forced && hasSession) return
        scheduleUpdate(app, goAsync())
    }

    companion object {
        private const val LOG_ID = "ExpressiveWidget"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val gate = ExpressiveWidgetRefreshGate()
        private val refreshState = MutableStateFlow(0L)
        internal val refreshes: StateFlow<Long> get() = refreshState
        private var watchingScreen = false

        private val screenOnReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != Intent.ACTION_SCREEN_ON || !gate.onScreenOn()) return
                val app = context.applicationContext
                if (!hasWidgets(app)) return
                refreshState.update { it + 1L }
                // Snapshot the latest values once, including readings skipped
                // while the screen was off. No periodic widget wakeups.
                scheduleUpdate(app, goAsync())
            }
        }

        @Synchronized
        private fun ensureScreenOnReceiver(app: Context): Boolean {
            if (watchingScreen) return true
            return try {
                ContextCompat.registerReceiver(
                    app, screenOnReceiver, IntentFilter(Intent.ACTION_SCREEN_ON),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                watchingScreen = true
                true
            } catch (th: Throwable) {
                Log.stack(LOG_ID, "register screen receiver", th)
                // Never defer an update unless we can catch up on screen-on.
                false
            }
        }

        private fun hasWidgets(context: Context): Boolean =
            AppWidgetManager.getInstance(context)
                .getAppWidgetIds(ComponentName(context, ExpressiveWidgetReceiver::class.java))
                .isNotEmpty()

        @JvmStatic
        fun updateAll(context: Context) {
            val app = context.applicationContext
            if (!hasWidgets(app)) return
            refreshState.update { it + 1L }
            scheduleUpdate(app, null)
        }

        private fun scheduleUpdate(context: Context, pending: PendingResult?) {
            scope.launch {
                try {
                    val manager = GlanceAppWidgetManager(context)
                    val widget = ExpressiveAppWidget()
                    manager.getGlanceIds(ExpressiveAppWidget::class.java).forEach { glanceId ->
                        try {
                            widget.update(context, glanceId)
                        } catch (th: Throwable) {
                            Log.stack(LOG_ID, "update $glanceId", th)
                        }
                    }
                } catch (th: Throwable) {
                    Log.stack(LOG_ID, "widget update", th)
                } finally {
                    pending?.finish()
                }
            }
        }
    }
}
