package tk.glucodata.car

import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.SessionInfo
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.validation.HostValidator
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.Notify
import tk.glucodata.R
import tk.glucodata.logic.TrendEngine

/**
 * Direct Android Auto surface for the current glucose reading.
 *
 * This deliberately reads the same [CurrentDisplaySource] snapshot as the phone dashboard and
 * widgets. It does not consume an inter-app broadcast and therefore does not need
 * GlucoDataHandler (or any other intermediary) to be installed or configured.
 *
 * Google has no health/CGM category for Android Auto. The manifest declares the closest
 * supported category, IoT (a connected sensor exchanging data), so this is an experimental
 * surface: it can be exercised with the Desktop Head Unit and, in a real car, only when the
 * app reaches the phone through a trusted source such as Google Play. Android Auto's
 * "unknown sources" developer option does not apply to Car App Library apps.
 */
class AndroidAutoGlucoseService : CarAppService() {
    override fun createHostValidator(): HostValidator =
        HostValidator.Builder(this)
            .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
            .build()

    override fun onCreateSession(sessionInfo: SessionInfo): Session =
        object : Session() {
            override fun onCreateScreen(intent: Intent): Screen =
                AndroidAutoGlucoseScreen(carContext)
        }
}

private class AndroidAutoGlucoseScreen(carContext: CarContext) : Screen(carContext) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val loader = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "AndroidAutoGlucose").apply { isDaemon = true }
    }
    private val loading = AtomicBoolean(false)

    @Volatile
    private var snapshot: CurrentDisplaySource.Snapshot? = null

    @Volatile
    private var loaded = false

    private val refreshRunnable = object : Runnable {
        override fun run() {
            refresh()
            mainHandler.postDelayed(this, REFRESH_INTERVAL_MS)
        }
    }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                mainHandler.removeCallbacks(refreshRunnable)
                mainHandler.post(refreshRunnable)
            }

            override fun onStop(owner: LifecycleOwner) {
                mainHandler.removeCallbacks(refreshRunnable)
            }

            override fun onDestroy(owner: LifecycleOwner) {
                mainHandler.removeCallbacks(refreshRunnable)
                loader.shutdownNow()
            }
        })
    }

    private fun refresh() {
        if (!loading.compareAndSet(false, true)) return
        loader.execute {
            val resolved = runCatching {
                CurrentDisplaySource.resolveCurrent(Notify.glucosetimeout)
            }.getOrNull()
            mainHandler.post {
                snapshot = resolved
                loaded = true
                loading.set(false)
                invalidate()
            }
        }
    }

    override fun onGetTemplate(): Template {
        val context = carContext
        val current = snapshot
        val pane = Pane.Builder()
        when {
            !loaded -> pane.addRow(
                Row.Builder()
                    .setTitle(context.getString(R.string.android_auto_loading))
                    .build()
            )

            current == null -> pane.addRow(
                Row.Builder()
                    .setTitle(context.getString(R.string.android_auto_no_current_reading))
                    .addText(context.getString(R.string.android_auto_open_phone))
                    .build()
            )

            else -> {
                val locale = context.resources.configuration.locales[0] ?: Locale.getDefault()
                val measuredAt = DateFormat.getTimeInstance(DateFormat.SHORT, locale)
                    .format(Date(current.timeMillis))
                val ageMinutes = AndroidAutoGlucoseFormatter.ageMinutes(
                    measuredAtMillis = current.timeMillis,
                    nowMillis = System.currentTimeMillis()
                )
                val age = if (ageMinutes <= 0L) {
                    context.getString(R.string.android_auto_just_now)
                } else {
                    context.getString(R.string.android_auto_minutes_ago, ageMinutes)
                }
                pane.addRow(
                    Row.Builder()
                        .setTitle(
                            "${current.fullFormatted} " +
                                AndroidAutoGlucoseFormatter.arrowForRate(current.rate)
                        )
                        .addText(
                            context.getString(
                                R.string.android_auto_trend,
                                AndroidAutoGlucoseFormatter.formatRate(
                                    rateMgdlPerMinute = current.rate,
                                    isMmol = current.isMmol,
                                    unitLabel = context.getString(
                                        if (current.isMmol) R.string.mmolL else R.string.mgdL
                                    ),
                                    locale = locale
                                )
                            )
                        )
                        .addText(
                            context.getString(
                                R.string.android_auto_measured_at,
                                measuredAt,
                                age
                            )
                        )
                        .build()
                )
            }
        }
        pane.addAction(
            Action.Builder()
                .setTitle(context.getString(R.string.android_auto_refresh))
                .setOnClickListener { refresh() }
                .build()
        )
        return PaneTemplate.Builder(pane.build())
            .setHeader(
                Header.Builder()
                    .setTitle(context.getString(R.string.android_auto_glucose_title))
                    .setStartHeaderAction(Action.APP_ICON)
                    .build()
            )
            .build()
    }

    private companion object {
        const val REFRESH_INTERVAL_MS = 30_000L
    }
}

internal object AndroidAutoGlucoseFormatter {
    private const val MGDL_PER_MMOLL = 18.0182f

    /** Same rate boundaries as the phone trend arrow; [rateMgdlPerMinute] is mg/dL per minute. */
    fun arrowForRate(rateMgdlPerMinute: Float): String {
        if (!rateMgdlPerMinute.isFinite()) return "→"
        return when (TrendEngine.stateFor(rateMgdlPerMinute)) {
            TrendEngine.TrendState.DoubleUp -> "⇈"
            TrendEngine.TrendState.SingleUp -> "↑"
            TrendEngine.TrendState.FortyFiveUp -> "↗"
            TrendEngine.TrendState.Flat -> "→"
            TrendEngine.TrendState.FortyFiveDown -> "↘"
            TrendEngine.TrendState.SingleDown -> "↓"
            TrendEngine.TrendState.DoubleDown -> "⇊"
            TrendEngine.TrendState.Unknown -> "→"
        }
    }

    fun ageMinutes(measuredAtMillis: Long, nowMillis: Long): Long =
        ((nowMillis - measuredAtMillis).coerceAtLeast(0L)) / 60_000L

    fun formatRate(
        rateMgdlPerMinute: Float,
        isMmol: Boolean,
        unitLabel: String,
        locale: Locale
    ): String {
        if (!rateMgdlPerMinute.isFinite()) return "— $unitLabel/min"
        val displayRate = if (isMmol) rateMgdlPerMinute / MGDL_PER_MMOLL else rateMgdlPerMinute
        val decimals = if (isMmol) 2 else 1
        return String.format(locale, "%+." + decimals + "f %s/min", displayRate, unitLabel)
    }
}
