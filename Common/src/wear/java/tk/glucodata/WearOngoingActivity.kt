package tk.glucodata

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status

object WearOngoingActivity : OngoingNotification {
    private const val LOG_ID = "WearOngoingActivity"

    private val publishLock = Any()
    private val gate = OngoingActivityUpdateGate()
    @Volatile private var displayListenerRegistered = false

    override fun attach(context: Context, notification: Notification, notificationId: Int): Notification {
        ensureDisplayListener(context)
        return try {
            synchronized(publishLock) {
                val text = statusText(context)
                val builder = NotificationCompat.Builder(context, notification)
                OngoingActivity.Builder(context, notificationId, builder)
                    .setStaticIcon(R.drawable.novalue)
                    .setStatus(status(text))
                    .setTouchIntent(mainPendingIntent(context))
                    .setOngoingActivityId(notificationId)
                    .setCategory(Notification.CATEGORY_SERVICE)
                    .setTitle(context.getString(R.string.app_name))
                    .build()
                    .apply(context)
                gate.onAttached(text)
                builder.build().also { it.flags = it.flags or Notification.FLAG_ONGOING_EVENT }
            }
        } catch (th: Throwable) {
            Log.stack(LOG_ID, "attach", th)
            notification
        }
    }

    override fun updateStatus(context: Context?, notificationId: Int) {
        context ?: return
        ensureDisplayListener(context)
        try {
            synchronized(publishLock) {
                updateStatusLocked(context, notificationId)
            }
        } catch (th: Throwable) {
            Log.stack(LOG_ID, "updateStatus", th)
        }
    }

    private fun updateStatusLocked(context: Context, notificationId: Int) {
        val text = statusText(context)
        val toPublish = gate.planStatusUpdate(
            displayOff = isDisplayOff(context),
            notificationId = notificationId,
            currentText = text,
        ) ?: return
        val activity = OngoingActivity.recoverOngoingActivity(context, notificationId) ?: return
        activity.update(context, status(toPublish))
        gate.recordStatusPublished(toPublish)
    }

    override fun updateStatusText(context: Context?, notificationId: Int, text: String): Boolean {
        context ?: return false
        if (text.isBlank()) return false
        ensureDisplayListener(context)
        return try {
            synchronized(publishLock) {
                val activity = OngoingActivity.recoverOngoingActivity(context, notificationId)
                    ?: return false
                activity.update(context, status(text))
                gate.onExplicitTextPublished(text)
                true
            }
        } catch (th: Throwable) {
            Log.stack(LOG_ID, "updateStatusText", th)
            false
        }
    }

    /**
     * True only when the default display is completely off (not AOD `STATE_DOZE` /
     * `STATE_DOZE_SUSPEND`). Fails open (`false`) if display state cannot be queried.
     */
    private fun isDisplayOff(context: Context): Boolean = runCatching {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            ?: return@runCatching false
        dm.getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_OFF
    }.getOrDefault(false)

    private fun ensureDisplayListener(context: Context) {
        if (displayListenerRegistered) return
        val appContext = context.applicationContext ?: context
        synchronized(this) {
            if (displayListenerRegistered) return
            val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = Unit
                override fun onDisplayRemoved(displayId: Int) = Unit
                override fun onDisplayChanged(displayId: Int) {
                    // Stay lock- and Binder-free on the main looper; check pending work under
                    // publishLock so a wake cannot race past an in-flight updateStatusLocked().
                    if (displayId != Display.DEFAULT_DISPLAY) return
                    Applic.scheduler.execute {
                        try {
                            synchronized(publishLock) {
                                if (!gate.hasDeferred()) return@synchronized
                                if (isDisplayOff(appContext)) return@synchronized
                                val pendingId = gate.consumeDeferredOnDisplayActive()
                                    ?: return@synchronized
                                updateStatusLocked(appContext, pendingId)
                            }
                        } catch (th: Throwable) {
                            Log.stack(LOG_ID, "flushDeferred", th)
                        }
                    }
                }
            }
            runCatching {
                dm.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
                displayListenerRegistered = true
            }.onFailure { Log.stack(LOG_ID, "registerDisplayListener", it) }
        }
    }

    private fun statusText(context: Context): String =
        runCatching { CurrentDisplaySource.resolveCurrent()?.primaryStr }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.novalue)

    private fun status(text: String): Status = Status.forPart(Status.TextPart(text))

    private fun mainPendingIntent(context: Context): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(context, 0, intent, flags)
    }
}

/**
 * Pure update gate for [WearOngoingActivity]: skips unchanged text, defers
 * routine updates while [Display.STATE_OFF] until wake, and lets explicit
 * messages clear deferred state.
 */
internal class OngoingActivityUpdateGate {
    private var shownStatus: String? = null
    @Volatile private var deferredNotificationId: Int? = null

    fun hasDeferred(): Boolean = deferredNotificationId != null

    fun onAttached(initialText: String) {
        shownStatus = initialText
        deferredNotificationId = null
    }

    fun planStatusUpdate(displayOff: Boolean, notificationId: Int, currentText: String): String? {
        if (currentText == shownStatus) {
            deferredNotificationId = null
            return null
        }
        if (displayOff) {
            deferredNotificationId = notificationId
            return null
        }
        deferredNotificationId = null
        return currentText
    }

    fun recordStatusPublished(text: String) {
        shownStatus = text
        deferredNotificationId = null
    }

    fun onExplicitTextPublished(text: String) {
        shownStatus = text
        deferredNotificationId = null
    }

    fun consumeDeferredOnDisplayActive(): Int? {
        val pending = deferredNotificationId
        deferredNotificationId = null
        return pending
    }
}
