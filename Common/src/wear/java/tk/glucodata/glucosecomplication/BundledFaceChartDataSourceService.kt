package tk.glucodata.glucosecomplication

import android.graphics.Bitmap
import androidx.compose.ui.graphics.toArgb
import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.PhotoImageComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.TimeRange
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import androidx.wear.watchface.complications.datasource.ComplicationDataTimeline
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingTimelineComplicationDataSourceService
import androidx.wear.watchface.complications.datasource.TimeInterval
import androidx.wear.watchface.complications.datasource.TimelineEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import tk.glucodata.Applic
import tk.glucodata.CalibrationAccess
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.DataSmoothing
import tk.glucodata.GlucosePoint
import tk.glucodata.NotificationHistorySource
import tk.glucodata.Notify
import tk.glucodata.R
import tk.glucodata.SensorIdentity
import tk.glucodata.SensorOwnershipRuntime
import tk.glucodata.SensorVisuals
import tk.glucodata.WearJournalSync
import tk.glucodata.data.prediction.GlucosePredictionPoint
import tk.glucodata.data.prediction.WearForecastAnchor
import tk.glucodata.data.prediction.WearForecastTransport
import tk.glucodata.ui.WearGlucoseStore
import tk.glucodata.ui.WearPhoneForecast
import tk.glucodata.ui.WearPrediction
import tk.glucodata.ui.WearSensorSelection
import java.time.Instant

internal const val BUNDLED_CHART_WIDTH = 450
internal const val BUNDLED_CHART_WINDOW_MS = 180L * 60L * 1000L
// The chart slot starts at y=204 on the 450px round dial. Its actual
// endpoint dots need a little more than the 3px stroke's 4.05px radius.
internal const val BUNDLED_CHART_FACE_TOP = 204f
internal const val BUNDLED_CHART_PLOT_INSET_TOP = 4f
internal const val BUNDLED_CHART_ENDPOINT_CLEARANCE = 5f
// Lower metadata slots start at absolute y=334, overlapping only the
// chart background. Padding keeps actual/forecast strokes above those slots.
internal const val BUNDLED_CHART_PLOT_INSET_BOTTOM = 12f
internal const val BUNDLED_CHART_HEIGHT = 144

/** Forecasts are only overlays on confirmed, recent plotted data, never readings. */
internal fun matchingBundledForecast(
    latest: GlucosePoint,
    prediction: List<GlucosePredictionPoint>,
    now: Long,
    timeout: Long,
    isMmol: Boolean,
): List<GlucosePredictionPoint> {
    val first = prediction.firstOrNull() ?: return emptyList()
    val shown = WearForecastAnchor.tenthsMgdl(latest.value, isMmol)
    val projected = WearForecastAnchor.tenthsMgdl(first.value, isMmol)
    return prediction.takeIf {
        latest.timestamp > 0 && now - latest.timestamp in 0..timeout &&
            it.size >= 2 && first.timestamp / 1000 == latest.timestamp / 1000 &&
            shown > 0 && projected > 0 && kotlin.math.abs(shown - projected) <= 10 &&
            it.all { point -> point.value.isFinite() && point.value > 0f } &&
            it.zipWithNext().all { (a, b) -> a.timestamp < b.timestamp }
    }.orEmpty()
}

private data class ChartLane(
    val sensor: String,
    val viewMode: Int,
    val series: ComplicationRenderer.SparkSeries,
    val expiresAt: Long?,
    val readsLocally: Boolean,
)

/** Dedicated compact WFF chart; other complication providers keep their sizing and behavior. */
class BundledFaceChartDataSourceService : SuspendingTimelineComplicationDataSourceService() {
    private fun data(bitmap: Bitmap, range: TimeRange = TimeRange.ALWAYS): ComplicationData =
        PhotoImageComplicationData.Builder(Icon.createWithBitmap(bitmap),
            PlainComplicationText.Builder(Applic.app.getString(R.string.wear_chart_complication)).build())
            .setTapAction(GlucoseComplicationData.tapAction()).setValidTimeRange(range).build()

    override fun getPreviewData(type: ComplicationType): ComplicationData? =
        if (type == ComplicationType.PHOTO_IMAGE) ComplicationRenderer.bundledChartFallbackBitmap(
            ComplicationRenderer.isMmol(), WearSensorSelection.selected(), allowSynthetic = true,
        )?.let { data(it) } else null

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationDataTimeline? = coroutineScope {
        if (request.complicationType != ComplicationType.PHOTO_IMAGE) return@coroutineScope null
        val now = System.currentTimeMillis()
        val isMmol = ComplicationRenderer.isMmol()
        val selected = WearSensorSelection.selected()
        val colors = SensorVisuals.distinctColorArgbMap(selected)
        val context = Applic.app ?: return@coroutineScope null
        val settings = WearForecastTransport.displaySettingsKey(context)
        val revision = CalibrationAccess.getRevision()
        val journal = WearJournalSync.cached()
        // The header can show three lanes; keep every selected history trace,
        // and forecast the visible header lanes without unbounded RPCs/bitmaps.
        val lanes = selected.mapIndexed { index, sensor -> async(Dispatchers.IO) {
            try {
                loadLane(sensor, index, colors, isMmol, now, selected.size > 1)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        } }.awaitAll().filterNotNull()
        val at = System.currentTimeMillis()
        if (selected != WearSensorSelection.selected() || isMmol != ComplicationRenderer.isMmol() ||
            lanes.any {
                CurrentDisplaySource.resolveViewModeForSensor(it.sensor) != it.viewMode ||
                    SensorOwnershipRuntime.readsLocally(it.sensor) != it.readsLocally
            } ||
            revision != CalibrationAccess.getRevision() ||
            settings != WearForecastTransport.displaySettingsKey(context)
        ) return@coroutineScope null
        val allowForecasts = journal == WearJournalSync.cached() && WearPrediction.isEnabled()
        val actual = lanes.map { it.copy(series = it.series.copy(forecast = emptyList())) }
        val actualBitmap = ComplicationRenderer.bundledChartBitmap(actual.map { it.series }, now, isMmol)
            ?: (if (selected.isEmpty()) ComplicationRenderer.bundledChartFallbackBitmap(isMmol, selected, now = now) else null) ?: return@coroutineScope null
        val default = data(actualBitmap)
        if (!allowForecasts) return@coroutineScope ComplicationDataTimeline(default, emptyList())
        val deadlines = lanes.mapNotNull { it.expiresAt }.filter { it > at }.distinct().sorted()
        val entries = (listOf(at) + deadlines).zipWithNext().mapNotNull { (start, end) ->
            val series = lanes.map { lane ->
                if (lane.expiresAt != null && lane.expiresAt > start) lane.series
                else lane.series.copy(forecast = emptyList())
            }
            val bitmap = ComplicationRenderer.bundledChartBitmap(series, now, isMmol)
                ?: return@mapNotNull null
            TimelineEntry(TimeInterval(Instant.ofEpochMilli(start), Instant.ofEpochMilli(end)),
                data(bitmap, TimeRange.before(Instant.ofEpochMilli(end))))
        }
        ComplicationDataTimeline(default, entries)
    }

    private suspend fun loadLane(sensor: String, index: Int, colors: Map<String, Int>, isMmol: Boolean, now: Long, multiSensor: Boolean): ChartLane? {
        val mode = CurrentDisplaySource.resolveViewModeForSensor(sensor)
        val raw = mode == 1 || mode == 3
        val history = NotificationHistorySource.getDisplayHistory(now - 3 * 3_600_000L, isMmol, sensor)
            .filter { it.timestamp <= now && it.value.isFinite() && it.value > 0f &&
                (it.sensorSerial == null || SensorIdentity.matches(it.sensorSerial, sensor)) }
        val context = Applic.app ?: return null
        val chart = WearGlucoseStore.applySealedValues(WearGlucoseStore.smooth(
            WearGlucoseStore.calibrate(history, sensor, raw, isMmol),
            DataSmoothing.graphSmoothingMinutes(context), DataSmoothing.graphCollapseMinutes(context),
        ), raw)
        val shown = chart.filter { it.timestamp >= now - BUNDLED_CHART_WINDOW_MS }.mapNotNull {
            val value = if (raw) it.rawValue else it.value
            if (value.isFinite() && value > 0f) GlucosePoint(it.timestamp, value, value) else null
        }
        if (shown.size < 2) return null
        val latest = shown.last()
        val picked = SensorVisuals.colorOverrideArgb(sensor)
        val identity = picked ?: WearSensorSelection.colorOf(sensor, colors)
            .takeIf { multiSensor || index > 0 }
        val palette = tk.glucodata.ui.wearTracePalette(
            androidx.compose.ui.graphics.Color(0xffe3e2de.toInt()),
            androidx.compose.ui.graphics.Color(0xffa9a9a9.toInt()),
            identity?.let { androidx.compose.ui.graphics.Color(it) }, picked != null, peer = index > 0,
        )
        val tint = if (index == 0) null else palette.inRange.toArgb()
        val eligible = index < BUNDLED_FACE_HEADER_MAX_LANES && WearPrediction.isEnabled() &&
            now - latest.timestamp in 0..Notify.glucosetimeout && chart.lastOrNull()?.timestamp == latest.timestamp
        val readsLocally = SensorOwnershipRuntime.readsLocally(sensor)
        val journal = WearJournalSync.cached()
        val anchor = if (eligible && !readsLocally) WearPhoneForecast.anchor(
            sensor, history.lastOrNull(), chart.lastOrNull(), mode, isMmol, now,
        ) else null
        val reply = anchor?.let { withTimeoutOrNull(6_000L) { WearPhoneForecast.requestForChart(context, it) } }
        val at = System.currentTimeMillis()
        val projection = WearPhoneForecast.projectLane(
            eligible, latest.timestamp, anchor, WearJournalSync.cached(),
            anchor?.let { WearPhoneForecast.Delivery(it, journal, reply) },
            at, readsLocally, raw,
        ) { WearPrediction.forecast(chart, isMmol, raw) }
        val forecast = matchingBundledForecast(latest, projection, at, Notify.glucosetimeout, isMmol)
        val expires = (latest.timestamp + Notify.glucosetimeout).takeIf { forecast.isNotEmpty() }
        return ChartLane(sensor, mode, ComplicationRenderer.SparkSeries(shown, tint, forecast, palette), expires, readsLocally)
    }

    companion object {
        private val requester by lazy {
            ComplicationDataSourceUpdateRequester.create(Applic.app,
                android.content.ComponentName(Applic.app, BundledFaceChartDataSourceService::class.java))
        }

        fun update() { runCatching { requester.requestUpdateAll() } }
    }
}
