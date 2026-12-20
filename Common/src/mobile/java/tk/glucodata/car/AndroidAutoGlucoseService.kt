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
            }.getOrNull()?.takeIf { reading ->
                // resolveCurrent can fall back to stored history well past the glucose
                // timeout; an expired reading must not be shown as current in the car.
                AndroidAutoGlucoseFormatter.isFresh(
                    measuredAtMillis = reading.timeMillis,
                    nowMillis = System.currentTimeMillis(),
                    timeoutMillis = Notify.glucosetimeout
                )
            }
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
        // Re-check at display time too: a snapshot kept across a stalled refresh
        // must expire instead of staying on screen as a current value.
        val current = snapshot?.takeIf { reading ->
            AndroidAutoGlucoseFormatter.isFresh(
                measuredAtMillis = reading.timeMillis,
                nowMillis = System.currentTimeMillis(),
                timeoutMillis = Notify.glucosetimeout
            )
        }
        // PaneTemplate only counts an update as a refresh when the pane title,
        // the row count and the row titles stay the same. Keep exactly one row
        // with a stable title in every state and put the changing value, trend
        // arrow and loading/no-reading state in the row text, so live readings
        // do not exhaust the host's template quota.
        val rowTitle = context.getString(R.string.android_auto_glucose_title)
        val row = when {
            !loaded -> AndroidAutoGlucoseFormatter.loadingRow(
                title = rowTitle,
                loadingText = context.getString(R.string.android_auto_loading)
            )

            current == null -> AndroidAutoGlucoseFormatter.noReadingRow(
                title = rowTitle,
                noReadingText = context.getString(R.string.android_auto_no_current_reading),
                detailText = context.getString(R.string.android_auto_open_phone)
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
                val unitLabel = context.getString(
                    if (current.isMmol) R.string.mmolL else R.string.mgdL
                )
                val trendText = context.getString(
                    R.string.android_auto_trend,
                    AndroidAutoGlucoseFormatter.formatRate(
                        rateMgdlPerMinute = current.rate,
                        isMmol = current.isMmol,
                        unitLabel = unitLabel,
                        locale = locale
                    )
                )
                val measuredText = context.getString(
                    R.string.android_auto_measured_at,
                    measuredAt,
                    age
                )
                AndroidAutoGlucoseFormatter.readingRow(
                    title = rowTitle,
                    formattedValue = current.fullFormatted,
                    unitLabel = unitLabel,
                    rateMgdlPerMinute = current.rate,
                    detailText = "$trendText · $measuredText"
                )
            }
        }
        val pane = Pane.Builder()
        val rowBuilder = Row.Builder().setTitle(row.title)
        row.texts.forEach { rowBuilder.addText(it) }
        pane.addRow(rowBuilder.build())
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

    /**
     * Same freshness rule as the phone notification: a reading is current only
     * within [timeoutMillis] of its measurement time.
     */
    fun isFresh(measuredAtMillis: Long, nowMillis: Long, timeoutMillis: Long): Boolean =
        measuredAtMillis > 0L &&
            timeoutMillis > 0L &&
            (nowMillis <= measuredAtMillis || nowMillis - measuredAtMillis <= timeoutMillis)

    /**
     * Same rate boundaries as the phone trend arrow; [rateMgdlPerMinute] is mg/dL
     * per minute. An unavailable rate gets no arrow: a flat arrow would tell the
     * driver glucose is steady when the trend is simply unknown.
     */
    fun arrowForRate(rateMgdlPerMinute: Float): String {
        if (!rateMgdlPerMinute.isFinite()) return ""
        return when (TrendEngine.stateFor(rateMgdlPerMinute)) {
            TrendEngine.TrendState.DoubleUp -> "⇈"
            TrendEngine.TrendState.SingleUp -> "↑"
            TrendEngine.TrendState.FortyFiveUp -> "↗"
            TrendEngine.TrendState.Flat -> "→"
            TrendEngine.TrendState.FortyFiveDown -> "↘"
            TrendEngine.TrendState.SingleDown -> "↓"
            TrendEngine.TrendState.DoubleDown -> "⇊"
            TrendEngine.TrendState.Unknown -> ""
        }
    }

    /**
     * One pane row. [title] must stay identical across refreshes (see the
     * template-quota note in the screen); everything that changes between
     * readings belongs in [texts].
     */
    data class PaneRow(val title: String, val texts: List<String>)

    fun loadingRow(title: String, loadingText: String): PaneRow =
        PaneRow(title = title, texts = listOf(loadingText))

    fun noReadingRow(title: String, noReadingText: String, detailText: String): PaneRow =
        PaneRow(title = title, texts = listOf(noReadingText, detailText))

    fun readingRow(
        title: String,
        formattedValue: String,
        unitLabel: String,
        rateMgdlPerMinute: Float,
        detailText: String
    ): PaneRow = PaneRow(
        title = title,
        texts = listOf(valueText(formattedValue, unitLabel, rateMgdlPerMinute), detailText)
    )

    /**
     * Value with its unit, plus the trend arrow when one is known.
     * [CurrentDisplaySource] formats the value without a unit, so append
     * [unitLabel] unless it is already there.
     */
    fun valueText(formattedValue: String, unitLabel: String, rateMgdlPerMinute: Float): String {
        val valueWithUnit = if (unitLabel.isBlank() || formattedValue.endsWith(unitLabel)) {
            formattedValue
        } else {
            "$formattedValue $unitLabel"
        }
        val arrow = arrowForRate(rateMgdlPerMinute)
        return if (arrow.isEmpty()) valueWithUnit else "$valueWithUnit $arrow"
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
