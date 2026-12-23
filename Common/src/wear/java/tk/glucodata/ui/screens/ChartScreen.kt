package tk.glucodata.ui.screens

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.unit.sp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.horizontalScrollAxisRange
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.touchTargetAwareSize
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import java.util.Date
import kotlin.math.abs
import kotlin.math.ceil
import kotlinx.coroutines.launch
import tk.glucodata.Applic
import tk.glucodata.CalibrationAccess
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.GlucosePoint
import tk.glucodata.GlucoseChartGap
import tk.glucodata.chart.PredictionBand
import tk.glucodata.chart.UncertaintyBands
import tk.glucodata.data.prediction.GlucosePredictionPoint
import tk.glucodata.data.prediction.WearForecastAnchor
import tk.glucodata.GlucoseRangeColors
import tk.glucodata.ui.WearTracePalette
import tk.glucodata.ui.wearTracePalette
import tk.glucodata.ui.chartCursorTraceColor
import tk.glucodata.ui.chartCursorFace
import tk.glucodata.ui.drawChartCursorGlyph
import tk.glucodata.GlucoseValuePlausibility
import tk.glucodata.Natives
import tk.glucodata.R
import tk.glucodata.SensorOwnershipRuntime
import tk.glucodata.UiRefreshBus
import tk.glucodata.WearJournalSync
import tk.glucodata.ui.WearGlucoseStore
import tk.glucodata.ui.WearPhoneForecast
import tk.glucodata.ui.WearPrediction
import tk.glucodata.ui.symbols.Symbols

internal val CHART_RANGES = intArrayOf(1, 3, 6, 12, 24, 72)
internal const val DEFAULT_DASHBOARD_RANGE_INDEX = 1

private const val HOUR_MS = 3_600_000L
// Matches the WearSync2 backfill horizon so panning can reach the
// oldest synced reading instead of stopping a day back.
private const val MAX_HISTORY_HOURS = 14 * 24
private const val RIGHT_GAP_FRACTION = 0.09f

/**
 * The most of the visible window the forecast may occupy. The horizon is set on
 * the phone and can be hours; without a cap a 3h view spent nearly half its
 * width on the future.
 */
private const val PREDICTION_MAX_FRACTION = 0.22f
private const val MIN_VIEWPORT_MS = 45 * 60_000L

private fun plausibleRawValue(point: GlucosePoint, isMmol: Boolean): Float? =
    point.rawValue.takeIf {
        GlucoseValuePlausibility.isPlausibleDisplayValue(it, isMmol)
    }

internal data class ChartThresholds(val low: Float, val high: Float, val veryLow: Float, val veryHigh: Float)
internal data class CalibrationMark(val timestamp: Long, val value: Float)

/**
 * A second sensor's trace, drawn under the primary in its own colour as the
 * phone draws its peers. Only the lane the peer's view mode shows first is
 * drawn; the watch has no room for two lanes per sensor.
 */
internal data class WearPeerSeries(
    val sensorId: String,
    val points: List<GlucosePoint>,
    val useRaw: Boolean,
    val color: Color,
    val prediction: List<GlucosePredictionPoint> = emptyList(),
)

internal data class WearChartData(
    val points: List<GlucosePoint>,
    val calibrations: List<CalibrationMark>,
    val thresholds: ChartThresholds,
    val start: Long,
    val end: Long,
    val historyStart: Long,
    val isMmol: Boolean,
    /** Forward simulation of the auto lane; empty when switched off. */
    val prediction: List<GlucosePredictionPoint> = emptyList(),
    /** Forward simulation of the raw lane, for the modes that show it. */
    val predictionRaw: List<GlucosePredictionPoint> = emptyList(),
    /** The other selected sensors, in the phone's order. */
    val peers: List<WearPeerSeries> = emptyList(),
)

private fun thresholds(isMmol: Boolean): ChartThresholds {
    fun nativeOrDefault(value: () -> Float, fallback: Float) =
        runCatching(value).getOrNull()?.takeIf { it.isFinite() && it > 0f } ?: fallback
    return ChartThresholds(
        nativeOrDefault(Natives::targetlow, GlucoseRangeColors.defaultLow(isMmol)),
        nativeOrDefault(Natives::targethigh, GlucoseRangeColors.defaultHigh(isMmol)),
        nativeOrDefault(Natives::alarmverylow, GlucoseRangeColors.defaultVeryLow(isMmol)),
        nativeOrDefault(Natives::alarmveryhigh, GlucoseRangeColors.defaultVeryHigh(isMmol)),
    )
}

/**
 * Projects the shared snapshot onto a viewport. Pure: the reading of native and
 * Room happens once in [WearGlucoseStore], off the main thread, instead of here
 * on every range change, refresh and minute tick.
 */
internal fun chartDataFrom(
    snapshot: WearGlucoseStore.Snapshot,
    hours: Int,
    phoneForecasts: Map<String, WearPhoneForecast.Delivery>,
    journal: WearJournalSync.Journal,
): WearChartData {
    val now = System.currentTimeMillis()
    val duration = hours * HOUR_MS
    val start = now - duration
    val isMmol = snapshot.isMmol
    val historyStart = if (snapshot.isLoaded) snapshot.horizonStartMs else start
    val conversion = if (isMmol) 18.0182f else 1f
    val anchors = snapshot.anchors
    val marks = anchors.indices.step(3).mapNotNull { offset ->
        if (offset + 2 >= anchors.size) return@mapNotNull null
        CalibrationMark(anchors[offset + 2].toLong(), anchors[offset + 1].toFloat() / conversion)
            .takeIf { it.timestamp in historyStart..now && it.value.isFinite() && it.value > 0f }
    }
    val enabled = WearPrediction.isEnabled()
    fun projectLane(sensor: String?, points: List<GlucosePoint>, anchor: WearForecastAnchor?, raw: Boolean): List<GlucosePredictionPoint> {
        val latestTimestamp = points.lastOrNull()?.timestamp ?: 0L
        val delivery = sensor?.let(phoneForecasts::get)
        val readsLocally = runCatching { SensorOwnershipRuntime.readsLocally(sensor) }.getOrDefault(false)
        return WearPhoneForecast.projectLane(enabled, latestTimestamp, anchor, journal, delivery, now, readsLocally, raw) {
            runCatching {
                WearPrediction.forecast(points, isMmol, useRaw = raw)
                    .takeIf { it.firstOrNull()?.timestamp == latestTimestamp }.orEmpty()
            }.getOrDefault(emptyList())
        }
    }
    fun project(raw: Boolean) = projectLane(snapshot.sensorId, snapshot.points, snapshot.forecastAnchor, raw)
    val prediction = if (snapshot.viewMode == 1) emptyList() else project(false)
    val predictionRaw = if (snapshot.viewMode == 0) emptyList() else project(true)
    val peers = snapshot.peers.map { peer ->
        val projected = if (peer.points.size >= 2 && now - (peer.points.lastOrNull()?.timestamp ?: 0L)
            in 0..GlucoseChartGap.THRESHOLD_MS) {
            projectLane(peer.sensorId, peer.points, peer.forecastAnchor, peer.isRawMode)
        } else emptyList()
        WearPeerSeries(peer.sensorId, peer.points, peer.isRawMode, Color(peer.colorArgb), projected)
    }
    // The window reaches far enough forward to show the forecast, but no more
    // than PREDICTION_MAX_FRACTION of it: a two-hour horizon on a three-hour
    // view was giving the future 40% of the screen and squeezing the readings
    // that actually happened into the left half.
    val forecastEnd = maxOf(
        prediction.lastOrNull()?.timestamp ?: 0L,
        predictionRaw.lastOrNull()?.timestamp ?: 0L,
        peers.maxOfOrNull { it.prediction.lastOrNull()?.timestamp ?: 0L } ?: 0L,
    )
    val forecastRoom = (duration * PREDICTION_MAX_FRACTION).toLong()
    val end = maxOf(
        now + (duration * RIGHT_GAP_FRACTION).toLong(),
        minOf(forecastEnd, now + forecastRoom),
    )
    return WearChartData(
        snapshot.points, marks, thresholds(isMmol), start, end, historyStart, isMmol,
        prediction, predictionRaw, peers,
    )
}

/** Display geometry only: clip a forecast's line segments to the viewport.
 * Do not discard the final partially visible segment or extend past the model's
 * last calculated point. Both chart bounds and dashed paths use these points. */
internal data class ForecastPlotPoint(val timestamp: Long, val value: Float, val confidence: Float = Float.NaN)

internal fun visibleForecastPoints(
    series: List<GlucosePredictionPoint>, start: Long, end: Long,
): List<ForecastPlotPoint> {
    if (series.size < 2 || end <= start ||
        series.any { !it.value.isFinite() || it.value <= 0f } ||
        series.zipWithNext().any { (first, last) -> last.timestamp <= first.timestamp }
    ) return emptyList()
    return buildList {
        series.zipWithNext().forEach { (first, last) ->
            if (first.timestamp >= end || last.timestamp <= start) return@forEach
            val left = maxOf(start, first.timestamp)
            val right = minOf(end, last.timestamp)
            fun at(timestamp: Long): ForecastPlotPoint {
                val fraction = (timestamp - first.timestamp).toFloat() / (last.timestamp - first.timestamp)
                val confidence = when {
                    timestamp == first.timestamp -> first.confidence
                    timestamp == last.timestamp -> last.confidence
                    first.confidence in 0f..1f && last.confidence in 0f..1f ->
                        first.confidence + (last.confidence - first.confidence) * fraction
                    else -> Float.NaN
                }
                return ForecastPlotPoint(timestamp, first.value + (last.value - first.value) * fraction, confidence)
            }
            if (lastOrNull()?.timestamp != left) add(at(left))
            add(at(right))
        }
    }
}

/** Display the existing model confidence only when every plotted point has it.
 * The mirrored v1 reply intentionally carries NaN; never invent an envelope. */
internal fun forecastEnvelope(points: List<ForecastPlotPoint>, isMmol: Boolean): List<tk.glucodata.GlucoseUncertainty> {
    if (points.size < 2 || points.any { it.confidence !in 0f..1f }) return emptyList()
    val first = points.first()
    val band = PredictionBand(first.value, first.confidence, null, first.timestamp)
    return points.map { band.bounds(it.value, it.confidence, isMmol) }
}

/** Match the phone's one-hour distance from the live center. For a short
 * viewport, half its span is enough to mean the user has left the live view.
 * This gates the button only: a slight pan must not snap back to live. */
internal fun showWearBackToNow(followNow: Boolean, liveEnd: Long, start: Long, end: Long): Boolean {
    val span = (end - start).coerceAtLeast(MIN_VIEWPORT_MS)
    val threshold = minOf(HOUR_MS, span / 2)
    return !followNow && liveEnd - end >= threshold
}

/** Returning to live translates the viewport; it does not discard a manual zoom. */
internal fun liveViewportBounds(historyStart: Long, liveEnd: Long, duration: Long): Pair<Long, Long> {
    val available = (liveEnd - historyStart).coerceAtLeast(0L)
    val span = duration.coerceAtLeast(MIN_VIEWPORT_MS).coerceAtMost(available)
    return (liveEnd - span) to liveEnd
}

private fun clampedViewport(data: WearChartData, start: Long, end: Long): Pair<Long, Long> {
    val availableDuration = (data.end - data.historyStart).coerceAtLeast(MIN_VIEWPORT_MS)
    val duration = (end - start).coerceIn(MIN_VIEWPORT_MS, availableDuration)
    val clampedStart = start.coerceIn(data.historyStart, data.end - duration)
    return clampedStart to (clampedStart + duration)
}

@Composable
fun ChartScreen() {
    ScreenScaffold(timeText = { TimeText() }) {
        Column(Modifier.fillMaxSize().padding(top = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            tk.glucodata.ui.WearBackButton()
            InteractiveWearChartPanel(modifier = Modifier.fillMaxWidth().weight(1f))
        }
    }
}

@Composable
internal fun InteractiveWearChartPanel(
    modifier: Modifier = Modifier,
    initialRangeIndex: Int = 2,
    requestInitialFocus: Boolean = true,
    rangeIndexOverride: Int? = null,
    showRangeOverlay: Boolean = true,
    onRangeIndexChange: ((Int) -> Unit)? = null,
    onGestureOwnership: ((Boolean) -> Unit)? = null,
    /** Tapping the scrub chip acts on the reading it is showing. */
    onSelectedReadingClick: ((GlucosePoint) -> Unit)? = null,
    headlineTopPadding: androidx.compose.ui.unit.Dp = 3.dp,
) {
    var rangeIndex by remember { mutableIntStateOf(initialRangeIndex.coerceIn(CHART_RANGES.indices)) }
    LaunchedEffect(Unit) { WearGlucoseStore.start() }
    val storeSnapshot by WearGlucoseStore.snapshot.collectAsState()
    val context = LocalContext.current
    val journalSettings = remember(context) { WearJournalChartSettings(context) }
    val showJournal by journalSettings.visible.collectAsStateWithLifecycle(journalSettings.current())
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val journal by WearJournalSync.journal.collectAsStateWithLifecycle()
    val phoneForecasts by produceState<Map<String, WearPhoneForecast.Delivery>>(emptyMap(), context, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                WearPhoneForecast.collect(context) { value = it }
            } finally {
                value = emptyMap()
            }
        }
    }
    val isMmol = storeSnapshot.isMmol
    // The full mode, not a raw/auto boolean: collapsing it here meant the
    // second trace of auto+raw / raw+auto could never be drawn.
    val viewMode = storeSnapshot.viewMode
    val data = remember(storeSnapshot, rangeIndex, phoneForecasts, journal) {
        chartDataFrom(storeSnapshot, CHART_RANGES[rangeIndex], phoneForecasts, journal)
    }
    var viewportStart by remember { mutableLongStateOf(data.start) }
    var viewportEnd by remember { mutableLongStateOf(data.end) }
    // Whether the viewport is parked at "now" and should follow new readings, or
    // the user has panned back and should be left where they put it.
    var followNow by remember { mutableStateOf(true) }
    var customZoom by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<GlucosePoint?>(null) }
    val requester = remember { FocusRequester() }
    val timeFormat = remember(context) { DateFormat.getTimeFormat(context) }

    fun resetViewport(nextData: WearChartData = data) {
        viewportStart = nextData.start
        viewportEnd = nextData.end
        followNow = true
        customZoom = false
        selected = null
    }

    fun returnToNow(nextData: WearChartData = data) {
        if (customZoom) {
            liveViewportBounds(nextData.historyStart, nextData.end, viewportEnd - viewportStart).let {
                viewportStart = it.first
                viewportEnd = it.second
            }
        } else {
            viewportStart = nextData.start
            viewportEnd = nextData.end
        }
        followNow = true
        selected = null
    }

    fun zoomViewport(zoomFactor: Float, focusFraction: Float = 0.5f) {
        val oldDuration = (viewportEnd - viewportStart).coerceAtLeast(1L)
        val maxDuration = data.end - data.historyStart
        val duration = (oldDuration / zoomFactor).toLong().coerceIn(MIN_VIEWPORT_MS, maxDuration)
        val focus = viewportStart + (oldDuration * focusFraction).toLong()
        val start = focus - (duration * focusFraction).toLong()
        clampedViewport(data, start, start + duration).let {
            viewportStart = it.first
            viewportEnd = it.second
        }
        if (viewportEnd - viewportStart != oldDuration) customZoom = true
        followNow = abs(viewportEnd - data.end) < 2 * 60_000L
        selected = null
    }

    // Picking a wider range needs history that deep; anything shorter draws from
    // what is already loaded.
    LaunchedEffect(rangeIndex) {
        WearGlucoseStore.ensureHorizon(CHART_RANGES[rangeIndex] * HOUR_MS * 2)
        resetViewport(data)
    }
    LaunchedEffect(rangeIndexOverride) {
        rangeIndexOverride?.let { rangeIndex = it.coerceIn(CHART_RANGES.indices) }
    }
    // New data shifts "now": follow it while parked at the right edge, otherwise
    // just keep the panned viewport inside the available range.
    LaunchedEffect(data.start, data.end) {
        if (followNow) {
            if (customZoom) {
                liveViewportBounds(data.historyStart, data.end, viewportEnd - viewportStart).let {
                    viewportStart = it.first
                    viewportEnd = it.second
                }
            } else {
                viewportStart = data.start
                viewportEnd = data.end
            }
        } else {
            clampedViewport(data, viewportStart, viewportEnd).let {
                viewportStart = it.first
                viewportEnd = it.second
            }
        }
    }
    LaunchedEffect(Unit) {
        if (requestInitialFocus) requester.requestFocus()
    }

    val primaryRaw = viewMode == 1 || viewMode == 3
    val showSecondary = viewMode == 2 || viewMode == 3
    val selectedSensors = tk.glucodata.ui.WearSensorSelection.selected()
    val pickedPrimary = tk.glucodata.SensorVisuals.colorOverrideArgb(storeSnapshot.sensorId)
    val identityPrimary = pickedPrimary ?: tk.glucodata.ui.WearSensorSelection
        .colorOf(storeSnapshot.sensorId).takeIf { selectedSensors.size > 1 }
    val tracePalette = wearTracePalette(
        MaterialTheme.colorScheme.onSurface, MaterialTheme.colorScheme.onSurfaceVariant,
        identityPrimary?.let { Color(it) }, pickedPrimary != null,
    )
    val neutralLineColor = tracePalette.inRange
    val lineColor = data.points.lastOrNull()?.let {
        rangeColor(
            if (primaryRaw) plausibleRawValue(it, isMmol) ?: it.value else it.value,
            isMmol,
            neutralLineColor,
        )
    } ?: neutralLineColor
    val gridColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.13f)
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val targetColor = Color(GlucoseRangeColors.inRange(true))
    val selectionColor = MaterialTheme.colorScheme.primary

    Box(
        modifier
            .onRotaryScrollEvent { event ->
                zoomViewport(if (event.verticalScrollPixels < 0f) 1.16f else 1f / 1.16f)
                true
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    requester.requestFocus()
                    var hasPressedPointers: Boolean
                    do {
                        hasPressedPointers = awaitPointerEvent().changes.any { it.pressed }
                    } while (hasPressedPointers)
                }
            }
            .focusRequester(requester)
            .focusable(),
    ) {
            WearChart(
                data = data,
                journalEntries = remember(journal, showJournal, viewportStart, viewportEnd) {
                    visibleJournalEntries(journal, showJournal, viewportStart, viewportEnd)
                },
                viewportStart = viewportStart,
                viewportEnd = viewportEnd,
                lineColor = lineColor,
                neutralColor = neutralLineColor,
                tracePalette = tracePalette,
                rawColor = labelColor.copy(alpha = 0.52f),
                primaryRaw = primaryRaw,
                showSecondary = showSecondary,
                peerNeutralColor = labelColor,
                targetColor = targetColor,
                gridColor = gridColor,
                labelColor = labelColor,
                selected = selected,
                selectionColor = selectionColor,
                formatTime = { timeFormat.format(Date(it)) },
                onSelect = { selected = it },
                // Tapping the selected reading again clears it, which is the way
                // out of scrubbing and what brings the range chip back.
                onToggleSelect = { picked ->
                    selected = picked?.takeIf { it.timestamp != selected?.timestamp }
                },
                onViewportChange = { start, end ->
                    val oldDuration = viewportEnd - viewportStart
                    clampedViewport(data, start, end).let {
                        viewportStart = it.first
                        viewportEnd = it.second
                    }
                    if (viewportEnd - viewportStart != oldDuration) customZoom = true
                    // Panning to the loaded edge pulls in more history, so the
                    // deep horizon is read only when someone goes looking for it.
                    followNow = abs(viewportEnd - data.end) < 2 * 60_000L
                    if (viewportStart <= data.historyStart + HOUR_MS) {
                        WearGlucoseStore.ensureHorizon(
                            (System.currentTimeMillis() - viewportStart) * 2,
                        )
                    }
                    selected = null
                },
                onReset = { resetViewport() },
                onGestureOwnership = onGestureOwnership,
                modifier = Modifier.fillMaxSize().padding(top = 24.dp, bottom = 8.dp),
            )
            // Only historical viewports need this action. Same icon and
            // localized label as the phone dashboard; the small tonal control
            // overlays the right edge, so neither the plot nor range chip moves.
            if (showWearBackToNow(followNow, data.end, viewportStart, viewportEnd)) {
                FilledTonalIconButton(
                    onClick = {
                        returnToNow()
                    },
                    modifier = Modifier.align(Alignment.CenterEnd)
                        .offset(x = 3.dp)
                        .touchTargetAwareSize(24.dp),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f),
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                ) {
                    Icon(
                        imageVector = Symbols.LastPageFilled,
                        contentDescription = stringResource(R.string.chart_back_to_now),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            // The selected reading's time takes the range chip's place: same
            // pill, same spot, so the swap costs no layout and the bottom is
            // never left holding two chips in the one gap between axis labels.
            val scrubbed = selected
            if (scrubbed != null) {
                WearChartChip(
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 2.dp),
                ) {
                    Text(
                        timeFormat.format(Date(scrubbed.timestamp)),
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontFeatureSettings = "tnum",
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            } else if (showRangeOverlay) {
                WearChartRangeChip(
                    rangeIndex = rangeIndex,
                    onChoose = { index ->
                        if (rangeIndex == index) resetViewport()
                        else {
                            rangeIndex = index
                            onRangeIndexChange?.invoke(index)
                        }
                    },
                    onGestureOwnership = onGestureOwnership ?: {},
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 2.dp),
                )
            }
            // The value butts straight against the bottom of the host's header,
            // so it sits in the band the hero already occupies rather than out
            // over the trace. It tracks the cursor horizontally; the selection
            // line is what actually ties it to a reading.
            scrubbed?.let { point ->
                val dvs = tk.glucodata.ui.DisplayValueResolver.resolve(
                    autoValue = point.value,
                    rawValue = point.rawValue,
                    viewMode = viewMode,
                    isMmol = isMmol,
                )
                val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
                val onSurface = MaterialTheme.colorScheme.onSurface
                WearChartChip(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(top = headlineTopPadding)
                        .then(
                            onSelectedReadingClick?.let { act ->
                                Modifier.pointerInput(point.timestamp) {
                                    detectTapGestures { act(point) }
                                }
                            } ?: Modifier,
                        )
                        .cursorAnchored(
                            fraction = (point.timestamp - viewportStart).toFloat() /
                                (viewportEnd - viewportStart).toFloat().coerceAtLeast(1f),
                            edgeInset = 16.dp,
                        ),
                ) {
                    Text(
                        tk.glucodata.ui.buildGlucoseString(
                            dvs = dvs,
                            primaryColor = onSurface,
                            secondaryColor = onSurfaceVariant.copy(alpha = 0.75f),
                            unitColor = onSurfaceVariant.copy(alpha = 0.6f),
                            tertiaryColor = onSurfaceVariant.copy(alpha = 0.5f),
                        ),
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = FontWeight.SemiBold,
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                    )
                }
            }
            if (data.points.isEmpty()) {
                Text(
                    stringResource(R.string.nodata),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
    }
}

/**
 * The chart's chip shell: the tonal pill the range control already used, reused
 * so the scrub readouts read as the same family rather than as loose text.
 */
@Composable
private fun WearChartChip(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(
        modifier
            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f), CircleShape)
            .padding(horizontal = 9.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

/**
 * Centres this element on [fraction] of the parent's width — the cursor's
 * position — and keeps it wholly on screen.
 *
 * The phone can let its scrub card hang off the plot and rely on the margins.
 * A round watch has no margins: a chip centred on a cursor near either end
 * disappears under the bezel, so it is clamped to [edgeInset] instead, which
 * leaves the selection line to say precisely which reading is meant.
 */
private fun Modifier.cursorAnchored(fraction: Float, edgeInset: Dp): Modifier =
    layout { measurable, constraints ->
        val placeable = measurable.measure(constraints.copy(minWidth = 0))
        if (!constraints.hasBoundedWidth) {
            return@layout layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
        }
        val parentWidth = constraints.maxWidth
        val inset = edgeInset.roundToPx()
        val centred = (parentWidth * fraction.coerceIn(0f, 1f)).toInt() - placeable.width / 2
        val minX = inset.coerceAtMost((parentWidth - placeable.width).coerceAtLeast(0))
        val maxX = (parentWidth - placeable.width - inset).coerceAtLeast(minX)
        // Span the full width so the chip's own bounds stay inside this node
        // rather than being drawn outside a narrow one.
        layout(parentWidth, placeable.height) {
            placeable.placeRelative(centred.coerceIn(minX, maxX), 0)
        }
    }

/** A deliberate short hold reveals/arms the shortcut. Honor a longer
 * system long-press timeout when the user has configured one. */
internal fun chartRangeHoldTimeout(systemTimeoutMillis: Long): Long =
    if (systemTimeoutMillis > 500L) systemTimeoutMillis else minOf(280L, systemTimeoutMillis)

/** Relative drag is deliberately bounded, never wraps at the shortest/longest range. */
internal fun draggedChartRange(start: Int, deltaPx: Float, stepPx: Float): Int =
    if (!deltaPx.isFinite() || stepPx <= 0f) start.coerceIn(CHART_RANGES.indices)
    else (start + (deltaPx / stepPx).toInt()).coerceIn(CHART_RANGES.indices)

@Composable
private fun chartRangeLabel(index: Int): String {
    val hours = CHART_RANGES[index.coerceIn(CHART_RANGES.indices)]
    return if (hours >= 48) stringResource(R.string.dashboard_range_days, hours / 24)
    else stringResource(R.string.dashboard_range_hours, hours)
}

/** The six direct choices appear over the chart, without resizing it. */
private object ChartRangePopupPosition : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset = IntOffset(
        ((windowSize.width - popupContentSize.width) / 2).coerceAtLeast(0),
        (anchorBounds.bottom - popupContentSize.height).coerceIn(
            0, (windowSize.height - popupContentSize.height).coerceAtLeast(0),
        ),
    )
}

@Composable
internal fun WearChartRangeChip(
    rangeIndex: Int,
    onChoose: (Int) -> Unit,
    onGestureOwnership: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    var adjusting by remember { mutableStateOf(false) }
    val currentRange by rememberUpdatedState(rangeIndex)
    val choose by rememberUpdatedState(onChoose)
    val ownership by rememberUpdatedState(onGestureOwnership)
    val haptic = LocalHapticFeedback.current
    val currentHaptic by rememberUpdatedState(haptic)
    val label = chartRangeLabel(rangeIndex)
    val description = stringResource(R.string.chart_limits_title)
    // Keep the familiar pill visually small, with an accessible target around it.
    // The delay allows vertical list scrolling to win before the hold; only
    // after a deliberate hold does this control own the drag.
    Box(
        modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = "$description, $label"
                onClick { expanded = true; true }
                onLongClick { expanded = true; true }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val startIndex = currentRange
                    val origin = down.position
                    down.consume()
                    val tap = withTimeoutOrNull(chartRangeHoldTimeout(viewConfiguration.longPressTimeoutMillis)) {
                        waitForUpOrCancellation()?.let { it.consume(); true } ?: false
                    }
                    if (tap == true) {
                        expanded = true
                    } else if (tap == null) {
                        var changed = false
                        var lastIndex = startIndex
                        adjusting = true
                        ownership(true)
                        currentHaptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    if (!changed) expanded = true
                                    break
                                }
                                val next = draggedChartRange(startIndex, change.position.x - origin.x, 23.dp.toPx())
                                if (next != lastIndex) {
                                    choose(next)
                                    lastIndex = next
                                    changed = true
                                    currentHaptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                change.consume()
                            }
                        } finally {
                            adjusting = false
                            ownership(false)
                        }
                    }
                }
            },
        contentAlignment = Alignment.BottomCenter,
    ) {
        // The hints are drawn beside the pill, outside its *measured* bounds.
        // They do not shift the chart or extend the pointer target. A finger
        // covers the current pill but not the neighboring range labels.
        val hasPrevious = adjusting && rangeIndex > CHART_RANGES.indices.first
        val hasNext = adjusting && rangeIndex < CHART_RANGES.indices.last
        Layout(
            content = {
                Text(
                    label,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (adjusting) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .background(
                            if (adjusting) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f),
                            CircleShape,
                        )
                        .padding(horizontal = 9.dp, vertical = 3.dp),
                )
                if (hasPrevious) ChartRangeDragHint("‹  " + chartRangeLabel(rangeIndex - 1))
                if (hasNext) ChartRangeDragHint(chartRangeLabel(rangeIndex + 1) + "  ›")
            },
        ) { measurables, constraints ->
            val pill = measurables.first().measure(constraints.copy(minWidth = 0, minHeight = 0))
            val hintConstraints = Constraints()
            val previous = if (hasPrevious) measurables[1].measure(hintConstraints) else null
            val next = if (hasNext) measurables[if (hasPrevious) 2 else 1].measure(hintConstraints) else null
            val gap = 4.dp.roundToPx()
            layout(pill.width, pill.height) {
                previous?.place(-previous.width - gap, (pill.height - previous.height) / 2)
                next?.place(pill.width + gap, (pill.height - next.height) / 2)
                pill.place(0, 0)
            }
        }
        if (expanded) {
            Popup(
                popupPositionProvider = ChartRangePopupPosition,
                onDismissRequest = { expanded = false },
                properties = PopupProperties(focusable = true, dismissOnBackPress = true, dismissOnClickOutside = true),
            ) {
                Column(
                    Modifier
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(24.dp))
                        .padding(4.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CHART_RANGES.indices.chunked(3).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            row.forEach { index ->
                                val active = index == rangeIndex
                                Button(
                                    onClick = { expanded = false; choose(index) },
                                    modifier = Modifier.size(48.dp).semantics { selected = active },
                                    colors = if (active) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
                                    contentPadding = PaddingValues(0.dp),
                                ) {
                                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                        Text(chartRangeLabel(index), style = MaterialTheme.typography.labelMedium, maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChartRangeDragHint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        modifier = Modifier
            .clearAndSetSemantics { }
            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.96f), CircleShape)
            .padding(horizontal = 7.dp, vertical = 3.dp),
    )
}

private fun currentWearViewMode(): Int {
    val sensor = tk.glucodata.ui.WearSensorSelection.resolve()
    return CurrentDisplaySource.resolveViewModeForSensor(sensor).coerceIn(0, 3)
}

private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.detectChartTransforms(
    onOwnership: (Boolean) -> Unit = {},
    onTransform: (centroid: Offset, pan: Offset, zoom: Float) -> Unit,
) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        var accumulatedPan = Offset.Zero
        var chartOwnsGesture = false
        // Ownership pauses the parent list's scrolling, so it must be released
        // on every exit from this loop: a missed release left the whole screen
        // unscrollable until the app was restarted.
        try {
            while (true) {
                val event = awaitPointerEvent()
                val pressedCount = event.changes.count { it.pressed }
                if (pressedCount == 0) break
                if (!chartOwnsGesture && event.changes.any { it.isConsumed }) break

                val pan = event.calculatePan()
                val zoom = event.calculateZoom()
                accumulatedPan += pan
                if (!chartOwnsGesture) {
                    // A thumb drag on a round screen is never purely horizontal,
                    // so the chart takes a mostly sideways drag; a clearly
                    // vertical one is left to the list.
                    val dx = abs(accumulatedPan.x)
                    val dy = abs(accumulatedPan.y)
                    val pastSlop = accumulatedPan.getDistance() > viewConfiguration.touchSlop * 0.5f
                    if (pastSlop && dy > dx * 1.2f) break
                    chartOwnsGesture = pressedCount >= 2 || (pastSlop && dx >= dy)
                    if (chartOwnsGesture) onOwnership(true)
                }
                if (chartOwnsGesture) {
                    onTransform(event.calculateCentroid(), pan, zoom)
                    event.changes.forEach { change ->
                        if (change.positionChanged()) change.consume()
                    }
                }
            }
        } finally {
            if (chartOwnsGesture) onOwnership(false)
        }
    }
}

private fun pointAtLive(
    x: Float,
    width: Int,
    start: Long,
    end: Long,
    points: List<GlucosePoint>,
): GlucosePoint? {
    if (width <= 0) return null
    val timestamp = start + ((x / width) * (end - start)).toLong()
    return points.minByOrNull { abs(it.timestamp - timestamp) }
}

@Composable
internal fun WearChart(
    data: WearChartData,
    journalEntries: List<WearJournalSync.Entry> = emptyList(),
    onGestureOwnership: ((Boolean) -> Unit)? = null,
    viewportStart: Long = data.start,
    viewportEnd: Long = data.end,
    lineColor: Color,
    /** The in-range trace tone. Must not be range-derived, or the banding
     *  paints every in-range stretch with whatever the newest reading is. */
    neutralColor: Color = lineColor,
    tracePalette: WearTracePalette = wearTracePalette(neutralColor, neutralColor, null, false),
    rawColor: Color = Color.Transparent,
    primaryRaw: Boolean = false,
    showSecondary: Boolean = false,
    /** What peer colours are toned down toward, as the phone tones its peers. */
    peerNeutralColor: Color = Color.Gray,
    targetColor: Color,
    gridColor: Color,
    labelColor: Color,
    selected: GlucosePoint?,
    selectionColor: Color,
    formatTime: (Long) -> String,
    /** Drag scrubbing: follows the finger, always selects what is under it. */
    onSelect: (GlucosePoint?) -> Unit,
    /** Tap: selects, or clears when the tapped reading is already selected. */
    onToggleSelect: (GlucosePoint?) -> Unit,
    onViewportChange: ((Long, Long) -> Unit)? = null,
    onReset: (() -> Unit)? = null,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val journalChipSurface = MaterialTheme.colorScheme.surfaceContainerHigh
    val journalChipInk = MaterialTheme.colorScheme.onSurface
    val cursorSurface = MaterialTheme.colorScheme.background
    val cursorRim = lerp(cursorSurface, MaterialTheme.colorScheme.onSurface, 0.85f)
    val cursorGuide = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
    val markerLabels = remember(journalEntries, context, locale) {
        val number = java.text.NumberFormat.getNumberInstance(locale).apply {
            maximumFractionDigits = 3
            isGroupingUsed = false
        }
        journalEntries.map { entry ->
            val amount = entry.amount.takeIf { it.isFinite() && it > 0f }?.let { number.format(it.toDouble()) }
            when (entry.type) {
                WearJournalSync.TYPE_INSULIN -> amount?.let { context.getString(R.string.unit_insulin_value, it) }
                    ?: context.getString(R.string.journal_type_insulin)
                WearJournalSync.TYPE_CARBS -> amount?.let { context.getString(R.string.unit_carbs_value, it) }
                    ?: context.getString(R.string.journal_type_food)
                WearJournalSync.TYPE_FINGERSTICK -> context.getString(R.string.journal_type_fingerstick)
                WearJournalSync.TYPE_ACTIVITY -> context.getString(R.string.journal_type_activity)
                else -> context.getString(R.string.journal_type_note)
            }
        }
    }
    val selectedState = rememberUpdatedState(selected)
    val viewportPoints = remember(data.points, viewportStart, viewportEnd) {
        data.points.filter { it.timestamp in viewportStart..viewportEnd }
    }
    val viewportPeers = remember(data.peers, viewportStart, viewportEnd) {
        data.peers.map { peer ->
            peer.copy(points = peer.points.filter { it.timestamp in viewportStart..viewportEnd })
        }
    }
    fun pointAt(x: Float, width: Int): GlucosePoint? {
        if (width <= 0) return null
        val timestamp = viewportStart + ((x / width) * (viewportEnd - viewportStart)).toLong()
        return viewportPoints.minByOrNull { abs(it.timestamp - timestamp) }
    }
    // The pointerInput keys must not contain the viewport: it changes on every
    // frame of a pan, which tore down and restarted the gesture detector
    // mid-drag. Each touch then moved the chart once and waited for a fresh
    // touch slop, which is why panning crawled. The handlers read the live
    // viewport through state instead, so the detector survives the gesture.
    val liveStart = rememberUpdatedState(viewportStart)
    val liveEnd = rememberUpdatedState(viewportEnd)
    val livePoints = rememberUpdatedState(viewportPoints)
    val gestures = if (onViewportChange == null) {
        Modifier
    } else {
        Modifier
            // Reports horizontal scroll so the window's swipe-to-dismiss leaves sideways pans to the chart.
            .semantics {
                horizontalScrollAxisRange = ScrollAxisRange(value = { 0.5f }, maxValue = { 1f })
            }
            .pointerInput(Unit) {
                detectChartTransforms(onOwnership = onGestureOwnership ?: {}) { centroid, pan, zoom ->
                    val width = size.width.toFloat().coerceAtLeast(1f)
                    val start = liveStart.value
                    val oldDuration = (liveEnd.value - start).coerceAtLeast(1L)
                    val duration = (oldDuration / zoom).toLong().coerceAtLeast(1L)
                    val focusFraction = (centroid.x / width).coerceIn(0f, 1f)
                    val focus = start + (oldDuration * focusFraction).toLong()
                    val zoomedStart = focus - (duration * focusFraction).toLong()
                    val panMillis = (-(pan.x / width) * duration).toLong()
                    onViewportChange(zoomedStart + panMillis, zoomedStart + panMillis + duration)
                }
            }
            .pointerInput(Unit) {
                // Scrubbing holds gesture ownership for its whole duration, the
                // same lever panning uses. Without it the parent list kept its
                // scrolling live, so dragging the finger down off the curve
                // pushed the whole screen away mid-scrub.
                val ownership = onGestureOwnership ?: {}
                var owned = false
                fun release() {
                    if (owned) {
                        owned = false
                        ownership(false)
                    }
                }
                // Ownership must survive every exit, cancellation included: the
                // pan path carries the same guard because a leaked claim leaves
                // the screen unscrollable until the app is restarted.
                try {
                    detectDragGesturesAfterLongPress(
                        onDragStart = {
                            owned = true
                            ownership(true)
                            onSelect(pointAtLive(it.x, size.width, liveStart.value, liveEnd.value, livePoints.value))
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            onSelect(pointAtLive(change.position.x, size.width, liveStart.value, liveEnd.value, livePoints.value))
                        },
                        onDragEnd = { release() },
                        onDragCancel = { release() },
                    )
                } finally {
                    release()
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = { onReset?.invoke() },
                    // Only a tap toggles. Routing the drag through the same
                    // callback made scrubbing flicker: the nearest reading stays
                    // the same across many pixels of travel, and every repeat
                    // read as "tapped the selected one again" and cleared it.
                    onTap = { onToggleSelect(pointAt(it.x, size.width)) },
                )
            }
    }
    Box(
        modifier.then(gestures).drawWithCache {
            val floor = if (data.isMmol) 2.2f else 40f
            // Fit the value range to the visible data, not the alarm limits —
            // forcing veryLow..veryHigh into view squashed a flat curve into a
            // sliver. Threshold/target lines simply clip when out of range.
            fun primaryValue(point: GlucosePoint) =
                if (primaryRaw) plausibleRawValue(point, data.isMmol) ?: point.value else point.value
            var minValue = viewportPoints.minOfOrNull(::primaryValue) ?: data.thresholds.low
            var maxValue = viewportPoints.maxOfOrNull(::primaryValue) ?: data.thresholds.high
            val minSpan = if (data.isMmol) 3f else 54f
            if (maxValue - minValue < minSpan) {
                val mid = (maxValue + minValue) / 2f
                minValue = mid - minSpan / 2f
                maxValue = mid + minSpan / 2f
            }
            if (showSecondary) {
                viewportPoints.forEach { point ->
                    val value = if (primaryRaw) point.value else plausibleRawValue(point, data.isMmol)
                    if (value != null && value.isFinite() && value > 0f) {
                        minValue = minOf(minValue, value)
                        maxValue = maxOf(maxValue, value)
                    }
                }
            }
            // A peer that sits outside the primary's range is still on the
            // chart, so the range fits both — the phone fits every series.
            viewportPeers.forEach { peer ->
                peer.points.forEach { point ->
                    val value = if (peer.useRaw) plausibleRawValue(point, data.isMmol) else point.value
                    if (value != null && value.isFinite() && value > 0f) {
                        minValue = minOf(minValue, value)
                        maxValue = maxOf(maxValue, value)
                    }
                }
            }
            fun forecastFor(raw: Boolean) = if (raw) data.predictionRaw else data.prediction
            // Only the lanes actually drawn may stretch the range.
            val drawnForecasts = buildList {
                add(forecastFor(primaryRaw))
                if (showSecondary) add(forecastFor(!primaryRaw))
                data.peers.forEach { add(it.prediction) }
            }
            drawnForecasts.forEach { series ->
                visibleForecastPoints(series, viewportStart, viewportEnd).forEach { point ->
                    minValue = minOf(minValue, point.value)
                    maxValue = maxOf(maxValue, point.value)
                }
            }
            // The phone includes the actual model confidence envelope in the
            // primary lane's range; mirrored v1 replies have no such data.
            val primaryForecastPoints = visibleForecastPoints(forecastFor(primaryRaw), viewportStart, viewportEnd)
            val primaryEnvelope = forecastEnvelope(primaryForecastPoints, data.isMmol)
            primaryEnvelope.forEach {
                minValue = minOf(minValue, it.lower)
                maxValue = maxOf(maxValue, it.upper)
            }
            val padding = ((maxValue - minValue) * 0.12f).coerceAtLeast(if (data.isMmol) 0.4f else 8f)
            minValue = (minValue - padding).coerceAtLeast(floor)
            maxValue += padding
            val valueRange = (maxValue - minValue).coerceAtLeast(0.1f)
            val timeRange = (viewportEnd - viewportStart).toFloat().coerceAtLeast(1f)
            val plotTop = 8.dp.toPx()
            val markerPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 9.sp.toPx()
                textAlign = android.graphics.Paint.Align.CENTER
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            }
            // Journal labels overlay the plot: they never affect its geometry or the data range.
            val plotBottom = (size.height - 10.dp.toPx()).coerceAtLeast(plotTop + 1f)
            val plotHeight = plotBottom - plotTop
            fun x(time: Long) = ((time - viewportStart).toFloat() / timeRange) * size.width
            fun y(value: Float) = plotBottom - ((value - minValue) / valueRange) * plotHeight

            val markerHeight = (markerPaint.fontMetrics.descent - markerPaint.fontMetrics.ascent) + 3.dp.toPx()
            val markerEdge = 12.dp.toPx()
            val markerAnchors = journalEntries.map { entry ->
                Offset(x(entry.timestampMs), journalEventY(entry, plotTop, plotBottom, 4.dp.toPx()))
            }
            // Capture exactly the segments this chart draws, separately for
            // each measured lane and forecast. Missing raw points must break
            // the same segments as the path, not join independent traces.
            val traceObstacles = if (markerAnchors.isNotEmpty()) ArrayList<JournalTraceSegment>() else null

            fun buildCurve(raw: Boolean, series: List<GlucosePoint> = viewportPoints): Path {
                val curve = Path()
                var previous: Offset? = null
                series.forEach { point ->
                    val value = if (raw) plausibleRawValue(point, data.isMmol) else point.value
                    if (value == null || !value.isFinite() || value <= 0f) {
                        previous = null
                    } else {
                        val current = Offset(x(point.timestamp), y(value))
                        val last = previous
                        if (last == null) {
                            curve.moveTo(current.x, current.y)
                        } else {
                            val controlX = (last.x + current.x) / 2f
                            curve.cubicTo(controlX, last.y, controlX, current.y, current.x, current.y)
                        }
                        traceObstacles?.add(JournalTraceSegment(last ?: current, current, curved = true))
                        previous = current
                    }
                }
                return curve
            }

            val curve = buildCurve(primaryRaw)
            val secondaryCurve = if (showSecondary) buildCurve(!primaryRaw) else null
            // Peers are toned toward neutral and drawn thinner, under the
            // primary, the way the phone's chart keeps its peers legible
            // without competing with the main trace.
            fun peerPalette(peer: WearPeerSeries) = wearTracePalette(
                neutralColor, peerNeutralColor, peer.color, picked = false, peer = true,
            )
            fun peerTone(peer: WearPeerSeries): Color = peerPalette(peer).inRange
            fun bandStops(palette: WearTracePalette) = tk.glucodata.ui.GlucoseChartBands.verticalStops(
                veryHigh = palette.veryHigh,
                high = palette.high,
                inRange = palette.inRange,
                low = palette.low,
                veryLow = palette.veryLow,
                yVeryHigh = y(data.thresholds.veryHigh),
                yHigh = y(data.thresholds.high),
                yLow = y(data.thresholds.low),
                yVeryLow = y(data.thresholds.veryLow),
                chartHeightPx = size.height,
                fadePx = 6.dp.toPx(),
            )
            fun bandBrush(stops: List<Pair<Float, Color>>) = stops.takeIf { it.isNotEmpty() }?.let {
                Brush.verticalGradient(*it.toTypedArray(), startY = 0f, endY = size.height)
            }
            val peerCurves = viewportPeers.mapNotNull { peer ->
                if (peer.points.size < 2) return@mapNotNull null
                val palette = peerPalette(peer)
                Triple(buildCurve(peer.useRaw, peer.points), palette.inRange, bandBrush(bandStops(palette)))
            }
            val mainCursorStops = bandStops(tracePalette)
            val curveBrush = bandBrush(mainCursorStops)
            // Drawn dashed and dimmed, so it never reads as measured data. One
            // path per lane on show: the phone forecasts every series it draws,
            // and a raw trace with no forecast beside a projected auto one reads
            // as the raw lane having stopped.
            fun addForecastCurve(path: Path, points: List<Offset>, moveToFirst: Boolean, recordTrace: Boolean = false) {
                val first = points.firstOrNull() ?: return
                if (moveToFirst) path.moveTo(first.x, first.y) else path.lineTo(first.x, first.y)
                var last = first
                // Match the phone's display smoothing without changing any forecast sample.
                for (index in 1 until points.lastIndex) {
                    val current = points[index]
                    val next = points[index + 1]
                    val end = Offset((current.x + next.x) / 2f, (current.y + next.y) / 2f)
                    path.quadraticTo(current.x, current.y, end.x, end.y)
                    if (recordTrace) traceObstacles?.add(JournalTraceSegment(last, end, curved = false, quadraticControl = current))
                    last = end
                }
                if (points.size > 1) {
                    val end = points.last()
                    path.lineTo(end.x, end.y)
                    if (recordTrace) traceObstacles?.add(JournalTraceSegment(last, end, curved = false))
                }
            }
            data class ForecastDrawing(val path: Path, val startX: Float, val endX: Float)
            fun forecastPath(series: List<GlucosePredictionPoint>): ForecastDrawing? {
                val points = visibleForecastPoints(series, viewportStart, viewportEnd)
                if (points.size < 2) return null
                val offsets = points.map { Offset(x(it.timestamp), y(it.value)) }
                val path = Path().apply { addForecastCurve(this, offsets, true, recordTrace = true) }
                return ForecastDrawing(path, offsets.first().x, offsets.last().x)
            }
            val predictionPath = forecastPath(forecastFor(primaryRaw))
            val predictionSecondaryPath =
                if (showSecondary) forecastPath(forecastFor(!primaryRaw)) else null
            val peerPredictionPaths = data.peers.mapNotNull { peer ->
                forecastPath(peer.prediction)?.let { it to peerTone(peer) }
            }
            val envelopePath = if (primaryEnvelope.size >= 2) Path().apply {
                addForecastCurve(this, primaryForecastPoints.zip(primaryEnvelope).map { (point, band) ->
                    Offset(x(point.timestamp), y(band.upper))
                }, true)
                addForecastCurve(this, primaryForecastPoints.zip(primaryEnvelope).asReversed().map { (point, band) ->
                    Offset(x(point.timestamp), y(band.lower))
                }, false)
                close()
            } else null
            fun forecastBrush(drawing: ForecastDrawing, color: Color, primary: Boolean) = Brush.horizontalGradient(
                colorStops = arrayOf(
                    0f to color.copy(alpha = if (primary) 0.58f else 0.38f),
                    0.55f to color.copy(alpha = if (primary) 0.38f else 0.24f),
                    1f to color.copy(alpha = 0.10f),
                ),
                startX = drawing.startX, endX = maxOf(drawing.startX + 1f, drawing.endX),
            )
            val markerPlacements = layoutJournalMarkers(
                markerAnchors,
                markerLabels.map { markerPaint.measureText(it) + 9.dp.toPx() },
                markerHeight,
                Rect(markerEdge, plotTop, (size.width - markerEdge).coerceAtLeast(markerEdge), plotBottom),
                4.dp.toPx(),
                traceObstacles.orEmpty(),
            )
            val predictionDash = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 4.dp.toPx()))
            fun forecastStroke(width: Dp) = Stroke(
                width.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = predictionDash,
            )
            val calibrationDrops = data.calibrations.mapNotNull { mark ->
                if (mark.timestamp !in viewportStart..viewportEnd) return@mapNotNull null
                val center = Offset(x(mark.timestamp), y(mark.value))
                Path().apply {
                    moveTo(center.x, center.y - 6.dp.toPx())
                    cubicTo(center.x - 5.dp.toPx(), center.y, center.x - 4.dp.toPx(), center.y + 5.dp.toPx(), center.x, center.y + 5.dp.toPx())
                    cubicTo(center.x + 4.dp.toPx(), center.y + 5.dp.toPx(), center.x + 5.dp.toPx(), center.y, center.x, center.y - 6.dp.toPx())
                    close()
                }
            }
            val textPaint = android.graphics.Paint().apply {
                color = android.graphics.Color.argb((labelColor.alpha * 255).toInt(), (labelColor.red * 255).toInt(), (labelColor.green * 255).toInt(), (labelColor.blue * 255).toInt())
                textSize = 9.dp.toPx()
                textAlign = android.graphics.Paint.Align.CENTER
                isAntiAlias = true
            }
            val yStep = if (data.isMmol) 2f else 50f
            val yLabels = buildList {
                var value = ceil(minValue / yStep) * yStep
                while (value < maxValue) { add(value); value += yStep }
            }
            val yLabelTexts = yLabels.map { value -> value to formatWearGlucose(value, data.isMmol) }
            val bandColor = targetColor.copy(alpha = 0.06f)
            val quarterTimes = longArrayOf(
                viewportStart + (viewportEnd - viewportStart) / 4,
                viewportStart + (viewportEnd - viewportStart) * 3 / 4,
            )
            val quarterLabels = quarterTimes.map { timestamp -> timestamp to formatTime(timestamp) }
            onDrawBehind {
                val bandTop = y(data.thresholds.high)
                val bandBottom = y(data.thresholds.low)
                drawRect(bandColor, Offset(0f, bandTop), Size(size.width, bandBottom - bandTop))
                yLabelTexts.forEach { (value, text) ->
                    val lineY = y(value)
                    drawLine(gridColor, Offset(0f, lineY), Offset(size.width, lineY), 1f)
                    textPaint.textAlign = android.graphics.Paint.Align.LEFT
                    drawContext.canvas.nativeCanvas.drawText(text, 14.dp.toPx(), lineY - 2.dp.toPx(), textPaint)
                }
                quarterLabels.forEach { (timestamp, text) ->
                    val lineX = x(timestamp)
                    drawLine(gridColor, Offset(lineX, 0f), Offset(lineX, size.height), 1f)
                    textPaint.textAlign = android.graphics.Paint.Align.CENTER
                    drawContext.canvas.nativeCanvas.drawText(text, lineX, size.height - 2.dp.toPx(), textPaint)
                }
                envelopePath?.let {
                    drawPath(it, neutralColor.copy(alpha = UncertaintyBands.FORECAST_ALPHA))
                }
                peerPredictionPaths.forEach { (drawing, tone) ->
                    drawPath(drawing.path, forecastBrush(drawing, tone, false), style = forecastStroke(1.4.dp))
                }
                predictionSecondaryPath?.let {
                    drawPath(it.path, forecastBrush(it, rawColor, false), style = forecastStroke(1.2.dp))
                }
                predictionPath?.let {
                    drawPath(it.path, forecastBrush(it, peerNeutralColor, true), style = forecastStroke(1.8.dp))
                }
                secondaryCurve?.let { drawPath(it, rawColor, style = Stroke(1.35.dp.toPx())) }
                peerCurves.forEach { (path, tone, brush) ->
                    val stroke = Stroke(1.8.dp.toPx())
                    if (brush != null) drawPath(path, brush, style = stroke)
                    else drawPath(path, tone, style = stroke)
                }
                if (viewportPoints.size >= 2) {
                    val stroke = Stroke(2.6.dp.toPx())
                    if (curveBrush != null) drawPath(curve, curveBrush, style = stroke)
                    else drawPath(curve, lineColor, style = stroke)
                }
                // Phone-style event dots retain their exact recorded time;
                // a short stem connects a neutral label to the actual anchor.
                markerPlacements.forEachIndexed { index, placement ->
                    val tone = journalMarkerColor(journalEntries[index].type)
                    val anchor = placement.anchor
                    placement.chip?.let { chip ->
                        val end = journalStemEnd(anchor, chip, inset = 0.5.dp.toPx())
                        drawLine(tone.copy(alpha = 0.55f), anchor, end, strokeWidth = 0.8.dp.toPx())
                        val topLeft = Offset(chip.left, chip.top)
                        val chipSize = Size(chip.width, chip.height)
                        val corner = CornerRadius(chip.height / 2f)
                        drawRoundRect(journalChipSurface.copy(alpha = 0.9f), topLeft, chipSize, corner)
                        drawRoundRect(tone.copy(alpha = 0.35f), topLeft, chipSize, corner, style = Stroke(0.7.dp.toPx()))
                        markerPaint.color = journalChipInk.toArgb()
                        val metrics = markerPaint.fontMetrics
                        val baseline = chip.center.y - (metrics.ascent + metrics.descent) / 2f
                        drawContext.canvas.nativeCanvas.drawText(markerLabels[index], chip.center.x, baseline, markerPaint)
                    }
                    drawCircle(tone, 2.2.dp.toPx(), anchor)
                }
                calibrationDrops.forEach { drawPath(it, selectionColor) }
                selectedState.value?.takeIf { it.timestamp in viewportStart..viewportEnd }?.let {
                    val sx = x(it.timestamp)
                    val value = primaryValue(it)
                    val sy = y(value)
                    drawLine(cursorGuide, Offset(sx, 0f), Offset(sx, size.height), 1.dp.toPx())
                    if (value.isFinite() && value > 0f && sy.isFinite()) {
                        val paint = chartCursorTraceColor(mainCursorStops, sy / size.height, neutralColor)
                        val band = if (value in data.thresholds.low..data.thresholds.high) bandColor else Color.Transparent
                        drawChartCursorGlyph(Offset(sx, sy), 4.5.dp.toPx(),
                            chartCursorFace(paint, cursorSurface, band), cursorRim, cursorSurface)
                    }
                }
            }
        },
    )
}
