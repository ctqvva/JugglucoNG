package tk.glucodata.ui

import tk.glucodata.chart.ChartLaneKind
import tk.glucodata.chart.ChartSeriesModel
import tk.glucodata.ui.components.IconButtonTooltip
import tk.glucodata.ui.util.toSharedGlucosePoint
import androidx.compose.material3.ButtonDefaults
import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.view.HapticFeedbackConstants
import android.os.Vibrator
import android.os.VibrationEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Surface
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.Badge
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.Stable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.GlucoseRangeColors
import tk.glucodata.SensorIdentity
import tk.glucodata.R
import tk.glucodata.DataSmoothing
import tk.glucodata.data.journal.JournalActiveInsulinSummary
import tk.glucodata.data.journal.JournalChartMarker
import tk.glucodata.ui.journal.journalTypeColor
import tk.glucodata.data.journal.JournalCurveEvidence
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalIntensity
import tk.glucodata.data.prediction.GlucosePredictionPoint
import tk.glucodata.data.prediction.GlucosePredictionSeries
import tk.glucodata.data.prediction.GlucosePredictionSeriesKind
import tk.glucodata.data.prediction.StateDoseHint
import tk.glucodata.data.prediction.StateDoseHintKind
import tk.glucodata.ui.getDisplayValues
import tk.glucodata.ui.journal.JournalMealShape
import tk.glucodata.ui.journal.chartMealIcon
import tk.glucodata.ui.journal.journalMarkerAmountText
import tk.glucodata.ui.journal.journalMealMacroText
import tk.glucodata.ui.journal.labelRes
import tk.glucodata.ui.util.ExpressiveMotion
import tk.glucodata.ui.util.rememberDisplayDateFormat
import tk.glucodata.ui.util.GlucoseFormatter
import tk.glucodata.ui.util.formatUiPercent
import tk.glucodata.ui.viewmodel.SensorColors
import java.text.NumberFormat
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt
import tk.glucodata.ui.symbols.Symbols

private const val PREVIEW_WINDOW_MODE_EXPANDED_ONLY = 0
private const val PREVIEW_WINDOW_MODE_ALWAYS = 1
private const val PREVIEW_WINDOW_MODE_NEVER = 2
private const val PREVIEW_WINDOW_DURATION_MS = 24L * 60L * 60L * 1000L
private const val ACTIVE_INSULIN_MAX_WIDTH_FRACTION = 0.46f
private const val ACTIVE_INSULIN_EXPANDED_MAX_WIDTH_FRACTION = 0.58f
private val PreviewWindowHeight = 58.dp
// Band edges soften over this fraction of the preview strip's height.
private const val PREVIEW_BAND_FADE_FRACTION = 0.025f

// The insulin band's top edge is the main line. A dose's chip connector and each dose's own
// curve are secondary: thin and subdued like the chip's outline, so they never compete with it.
private const val INSULIN_EDGE_ALPHA = 0.6f
private const val INSULIN_EDGE_WIDTH_DP = 1.5f
private const val INSULIN_SECONDARY_LINE_ALPHA = 0.3f
private const val INSULIN_SECONDARY_LINE_WIDTH_DP = 1f
private val PreviewWindowOuterPadding = 12.dp

private data class ChartRangeThresholds(
    val veryLow: Float,
    val low: Float,
    val high: Float,
    val veryHigh: Float
)

private data class ChartRangePalette(
    val veryLow: Color,
    val low: Color,
    val inRange: Color,
    val high: Color,
    val veryHigh: Color
)

/**
 * Feeds the dashboard's inputs to the shared builder. The chart's points are in
 * display units with the recorded value already converted alongside; the
 * builder's point type is the shared one, so they are mapped once here, per
 * data change, and never per frame.
 */
private fun buildDashboardChartModel(
    renderData: List<GlucosePoint>,
    peers: List<PeerSensorChartSeries>,
    primarySerial: String?,
    primaryColorArgb: Int,
    viewMode: Int,
    ownership: tk.glucodata.chart.MainSensorOwnership,
    hasCalibration: Boolean,
    hideInitialWhenCalibrated: Boolean,
    isMmol: Boolean,
    historyCalibrationGraceMs: Long?,
): tk.glucodata.chart.HistoryChartModel {
    fun toShared(point: GlucosePoint) = point.toSharedGlucosePoint()
    val primary = primarySerial?.trim()?.takeIf { it.isNotEmpty() }
        ?: renderData.lastOrNull()?.sensorSerial
        ?: return tk.glucodata.chart.HistoryChartModel.EMPTY
    val inputs = ArrayList<tk.glucodata.chart.HistoryChartModelBuilder.SeriesInput>(peers.size + 1)
    inputs.add(
        tk.glucodata.chart.HistoryChartModelBuilder.SeriesInput(
            sensorId = primary,
            isPrimary = true,
            viewMode = viewMode,
            colorArgb = primaryColorArgb,
            points = renderData.map(::toShared),
        )
    )
    peers.forEach { peer ->
        val peerIsRaw = peer.viewMode == 1 || peer.viewMode == 3
        inputs.add(
            tk.glucodata.chart.HistoryChartModelBuilder.SeriesInput(
                sensorId = peer.sensorId,
                isPrimary = false,
                viewMode = peer.viewMode,
                colorArgb = peer.color.toArgb(),
                points = peer.points.map(::toShared),
                hasCalibration = tk.glucodata.data.calibration.CalibrationManager.hasActiveCalibration(peerIsRaw, peer.sensorId),
            )
        )
    }
    // One resolved calibration per (lane, sensor) for the whole build, not one
    // lookup per point: answering each from scratch made a rebuild cost
    // seconds once the store outgrew the per-value cache. Same numbers as
    // getCalibratedValue — see SeriesCalibrator.
    val manager = tk.glucodata.data.calibration.CalibrationManager
    val historicalCalibrators = historyCalibrationGraceMs?.let { graceMs ->
        tk.glucodata.chart.LookupOnce<Pair<Boolean, String>, tk.glucodata.data.calibration.SeriesCalibrator> { (isRaw, sensorId) ->
            if (manager.hasActiveCalibration(isRaw, sensorId)) {
                manager.seriesCalibrator(isRaw, sensorId, historyGraceMs = graceMs)
            } else null
        }
    }
    val calibrators = tk.glucodata.chart.LookupOnce<Pair<Boolean, String>, tk.glucodata.data.calibration.SeriesCalibrator> { (isRaw, sensorId) ->
        historicalCalibrators?.get(isRaw to sensorId)
            ?: if (manager.hasActiveCalibration(isRaw, sensorId)) manager.seriesCalibrator(isRaw, sensorId) else null
    }
    val calibration = tk.glucodata.chart.HistoryChartModelBuilder.Calibration { base, timestamp, isRaw, sensorId ->
        calibrators[isRaw to sensorId]?.calibrate(base, timestamp)
    }
    val historical = historicalCalibrators?.let { calibratorsWithArrival ->
        tk.glucodata.chart.HistoryChartModelBuilder.Calibration { base, timestamp, isRaw, sensorId ->
            calibratorsWithArrival[isRaw to sensorId]?.calibrateHistorical(base, timestamp)
        }
    }
    return tk.glucodata.chart.HistoryChartModelBuilder.build(
        inputs, ownership, calibration,
        unrecordedCalibration = historical,
        hasCalibration = hasCalibration,
        isMmol = isMmol,
        hideInitialWhenCalibrated = hideInitialWhenCalibrated,
    )
}

// Plain class (reference equality) so Compose never runs ArrayList.equals over thousands of points.
internal class PeerSensorChartSeries(
    val sensorId: String,
    val viewMode: Int,
    val color: Color,
    val points: List<GlucosePoint>
)

/** The whole data-to-model pipeline, in one place so it can run on any thread. */
internal fun resolveDashboardChart(inputs: ChartResolutionInputs): ChartResolution {
    fun smooth(points: List<GlucosePoint>) = buildSmoothedChartData(
        tk.glucodata.data.HistoryRepository.withoutReleasedSeals(points),
        inputs.graphSmoothingMinutes, inputs.graphCollapseMinutes,
    )
    val renderData = smooth(inputs.safeData)
    val display = inputs.multiSensorDisplay
    // Resolve even fully overlapping sensors before comparing their displayed signals.
    val peerChartSeries = (display.series + display.previousSeries).mapNotNull { series ->
        if (series.points.isEmpty()) return@mapNotNull null
        PeerSensorChartSeries(
            sensorId = series.sensorId,
            viewMode = series.viewMode,
            color = Color(series.colorArgb),
            points = smooth(series.points)
        )
    }
    val chartModel = buildDashboardChartModel(
        renderData = renderData,
        peers = peerChartSeries,
        primarySerial = inputs.primarySerial,
        primaryColorArgb = inputs.primaryColorArgb,
        viewMode = inputs.viewMode,
        ownership = inputs.mainSensorOwnership,
        hasCalibration = inputs.hasCalibration,
        hideInitialWhenCalibrated = inputs.hideInitialWhenCalibrated,
        isMmol = inputs.isMmol,
        historyCalibrationGraceMs = inputs.historyCalibrationGraceMs,
    ).withoutRepeatedSegments(display.previousSeries)
    chartModel.series.forEach { it.prepareLookups() }
    val visiblePeers = if (display.previousSeries.isEmpty()) peerChartSeries else {
        val visibleIds = chartModel.peers.mapTo(HashSet()) { it.sensorId }
        peerChartSeries.filter { it.sensorId in visibleIds }
    }
    return ChartResolution(renderData, visiblePeers, chartModel, inputs)
}

private fun chartRangeThresholds(
    isMmol: Boolean,
    targetLow: Float,
    targetHigh: Float,
    veryLowThreshold: Float,
    veryHighThreshold: Float
): ChartRangeThresholds {
    val low = targetLow.takeIf { it.isFinite() && it > 0f } ?: GlucoseRangeColors.defaultLow(isMmol)
    val highCandidate = targetHigh.takeIf { it.isFinite() && it > low } ?: GlucoseRangeColors.defaultHigh(isMmol)
    val high = highCandidate.coerceAtLeast(low + 0.1f)
    val veryLow = (veryLowThreshold.takeIf { it.isFinite() && it > 0f } ?: GlucoseRangeColors.defaultVeryLow(isMmol))
        .coerceAtMost(low - 0.1f)
    val veryHigh = (veryHighThreshold.takeIf { it.isFinite() && it > 0f } ?: GlucoseRangeColors.defaultVeryHigh(isMmol))
        .coerceAtLeast(high + 0.1f)
    return ChartRangeThresholds(
        veryLow = veryLow,
        low = low,
        high = high,
        veryHigh = veryHigh
    )
}

// The five band colors a glucose trace is stroked with. The dashboard resolves
// this once and hands it to the preview navigator, so the strip cannot drift
// from the trace above it.
//
// [lowTintBase] / [highTintBase] are the out-of-range tones used when the
// app-range-color setting is off. They are parameters rather than
// GlucoseRangeColors lookups because the caller owns them: today the dashboard
// happens to define them as exactly that, but retuning them there must move
// both surfaces, not silently split them.
private fun chartRangePalette(
    isDark: Boolean,
    appChartRangeColors: Boolean,
    primaryColor: Color,
    lowTintBase: Color,
    highTintBase: Color
): ChartRangePalette = ChartRangePalette(
    veryLow = Color(GlucoseRangeColors.veryLow(isDark)),
    low = if (appChartRangeColors) Color(GlucoseRangeColors.low(isDark)) else lowTintBase,
    inRange = if (appChartRangeColors) Color(GlucoseRangeColors.inRange(isDark)) else primaryColor,
    high = if (appChartRangeColors) Color(GlucoseRangeColors.high(isDark)) else highTintBase,
    veryHigh = Color(GlucoseRangeColors.veryHigh(isDark))
)

// The main trace's five band colours once its sensor's colour is applied.
// A picked colour is applied the way a peer trace is: the identity colour toned
// toward the neutral token, re-tinted at each band so a low still reads as a
// low, blended less than a peer because this is the main trace. Without one, the
// band palette is nudged toward the hash-assigned identity colour by
// [identityTintFraction] (zero for a lone sensor).
private fun primaryTracePalette(
    bandPalette: ChartRangePalette,
    isDark: Boolean,
    pickedColor: Color?,
    identityColor: Color,
    identityTintFraction: Float,
    neutralBase: Color,
    lowTintBase: Color,
    highTintBase: Color
): ChartRangePalette {
    if (pickedColor != null) {
        val base = androidx.compose.ui.graphics.lerp(
            pickedColor,
            neutralBase,
            tk.glucodata.SensorVisuals.PRIMARY_TEXT_BLEND,
        )
        return ChartRangePalette(
            veryLow = androidx.compose.ui.graphics.lerp(base, Color(GlucoseRangeColors.veryLow(isDark)), 0.58f),
            low = androidx.compose.ui.graphics.lerp(base, lowTintBase, 0.48f),
            inRange = base,
            high = androidx.compose.ui.graphics.lerp(base, highTintBase, 0.48f),
            veryHigh = androidx.compose.ui.graphics.lerp(base, Color(GlucoseRangeColors.veryHigh(isDark)), 0.58f),
        )
    }
    if (identityTintFraction <= 0f) return bandPalette
    fun tinted(color: Color): Color = androidx.compose.ui.graphics.lerp(color, identityColor, identityTintFraction)
    return ChartRangePalette(
        veryLow = tinted(bandPalette.veryLow),
        low = tinted(bandPalette.low),
        inRange = tinted(bandPalette.inRange),
        high = tinted(bandPalette.high),
        veryHigh = tinted(bandPalette.veryHigh),
    )
}

internal fun coerceChartYToDrawableRange(
    value: Float,
    chartHeight: Float,
    edgeInset: Float
): Float {
    val safeHeight = if (chartHeight.isFinite() && chartHeight > 0f) chartHeight else 0f
    val safeInset = if (edgeInset.isFinite() && edgeInset > 0f) edgeInset else 0f
    if (!value.isFinite()) return safeHeight / 2f

    val minY = safeInset
    val maxY = safeHeight - safeInset
    return if (maxY >= minY) {
        value.coerceIn(minY, maxY)
    } else {
        value.coerceIn(0f, safeHeight)
    }
}

/** First index whose timestamp is at or after [timestamp]; the points ascend in time. */
internal fun List<tk.glucodata.chart.ChartPointModel>.firstIndexAtOrAfter(timestamp: Long): Int {
    var low = 0
    var high = size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (this[mid].timestamp < timestamp) low = mid + 1 else high = mid
    }
    return low
}

/** First index whose timestamp is after [timestamp]; the points ascend in time. */
internal fun List<tk.glucodata.chart.ChartPointModel>.firstIndexAfter(timestamp: Long): Int {
    var low = 0
    var high = size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (this[mid].timestamp <= timestamp) low = mid + 1 else high = mid
    }
    return low
}

/** Preserve the guide's Raw/Auto source when it is drawn separately. Otherwise
 * the primary line may carry a recorded value or another sensor's calibration. */
internal fun ChartSeriesModel.indicatorValue(point: GlucosePoint): Float {
    val raw = viewMode == 1 || viewMode == 3
    val source = if (raw) ChartLaneKind.RAW else ChartLaneKind.AUTO
    if (secondaryLanes.any { it.kind == source }) return if (raw) point.rawValue else point.value
    return valueAt(point.timestamp) ?: Float.NaN
}

internal fun previewCenterTimeForWindowEnd(windowEndTime: Long): Long {
    return windowEndTime - PREVIEW_WINDOW_DURATION_MS / 2L
}

internal fun previewCenterTimeContainingViewport(
    previewCenterTime: Long,
    viewportCenterTime: Long,
    visibleDuration: Long
): Long {
    if (visibleDuration >= PREVIEW_WINDOW_DURATION_MS) {
        return viewportCenterTime
    }

    val previewHalfDuration = PREVIEW_WINDOW_DURATION_MS / 2L
    val previewStart = previewCenterTime - previewHalfDuration
    val previewEnd = previewCenterTime + previewHalfDuration
    val viewportStart = viewportCenterTime - visibleDuration / 2L
    val viewportEnd = viewportCenterTime + visibleDuration / 2L

    return when {
        viewportStart < previewStart -> viewportStart + previewHalfDuration
        viewportEnd > previewEnd -> viewportEnd - previewHalfDuration
        else -> previewCenterTime
    }
}

private fun buildSmoothedChartData(
    points: List<GlucosePoint>,
    smoothingMinutes: Int,
    collapseMinutes: Int
): List<GlucosePoint> = tk.glucodata.GlucoseSmoothing.smooth(
    points = points,
    smoothingMinutes = smoothingMinutes,
    collapseMinutes = collapseMinutes,
    timestamp = { it.timestamp },
    value = { it.value },
    rawValue = { it.rawValue },
    sensorSerial = { it.sensorSerial },
    // The band follows the value it describes; smoothing displaces the line but
    // does not make the sensor more certain, so the width is preserved.
    withValues = { point, auto, raw ->
        point.copy(
            value = auto,
            rawValue = raw,
            uncertainty = point.uncertainty?.shifted(auto - point.value),
        )
    }
)


private fun Path.addGlucoseSample(x: Float, y: Float, first: Boolean, dots: Boolean, diameter: Float) {
    if (dots) {
        addOval(androidx.compose.ui.geometry.Rect(Offset(x, y), diameter / 2f))
    } else if (first) {
        moveTo(x, y)
    } else {
        lineTo(x, y)
    }
}

private fun glucoseSampleStyle(dots: Boolean, width: Float) =
    if (dots) androidx.compose.ui.graphics.drawscope.Fill
    else Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round)

@Composable
private fun PreviewWindowNavigator(
    modifier: Modifier = Modifier,
    resolution: ChartResolution,
    previewCenterTimeState: State<Long>,
    viewMode: Int,
    rangeThresholds: ChartRangeThresholds,
    rangePalette: ChartRangePalette,
    isMmol: Boolean,
    currentCenterTimeState: State<Long>,
    currentVisibleDurationState: State<Long>
) {
    val previewDuration = PREVIEW_WINDOW_DURATION_MS
    val previewHalfDuration = previewDuration / 2
    val secondaryLineColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    val isDark = tk.glucodata.ui.isAppInDarkTheme()
    val paletteRevision = GlucosePaletteState.revision
    val targetBandColor = remember(isDark, paletteRevision) {
        Color(GlucoseRangeColors.targetBackground(isDark)).copy(alpha = 0.12f)
    }
    val windowFillColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.11f)
    val windowStrokeColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
    val surfaceColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f)
    val isRawMode = viewMode == 1 || viewMode == 3
    val dots = GlucoseChartDots.enabled
    val dotScale = if (dots) GlucoseChartDots.scale else 1f
    val renderData = resolution.renderData
    val chartModel = resolution.chartModel

    Surface(
        modifier = modifier.zIndex(2f),
        shape = RoundedCornerShape(16.dp),
        color = surfaceColor,
        tonalElevation = 2.dp,
        shadowElevation = 0.dp
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(PreviewWindowHeight)
        ) {
            // Static 24h trace layer: cache the decimated Path/Brush in drawWithCache inside its
            // own hardware graphicsLayer so panning within the 24h window replays without
            // rebuilding, and shifting previewCenterTime during zoom never allocates an ImageBitmap.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .graphicsLayer()
                    .drawWithCache {
                        if (renderData.isEmpty() || size.width <= 0f || size.height <= 0f) {
                            return@drawWithCache onDrawBehind {}
                        }
                        val previewCenterTime = previewCenterTimeState.value
                        val previewStart = previewCenterTime - previewHalfDuration
                        val previewEnd = previewCenterTime + previewHalfDuration
                        val primarySeries = chartModel.primary

                        val startIdx = (renderData.firstPointIndexAtOrAfter(previewStart) - 1)
                            .coerceIn(0, renderData.lastIndex)
                        val endExclusive = (renderData.firstPointIndexAfter(previewEnd) + 1)
                            .coerceIn(startIdx + 1, renderData.size)

                        val count = endExclusive - startIdx
                        val resolvedValues = FloatArray(count)
                        var minValue = rangeThresholds.low
                        var maxValue = rangeThresholds.high
                        for (offset in 0 until count) {
                            val renderPoint = renderData[startIdx + offset]
                            val value = primarySeries?.valueAt(renderPoint.timestamp)
                                ?: if (isRawMode) renderPoint.rawValue else renderPoint.value
                            resolvedValues[offset] = value
                            if (value.isFinite() && value > 0.1f) {
                                if (value < minValue) minValue = value
                                if (value > maxValue) maxValue = value
                            }
                        }
                        if (maxValue <= minValue) {
                            val fallbackMax = if (isMmol) 14f else 252f
                            minValue = 0f
                            maxValue = fallbackMax
                        } else {
                            val padding = maxOf((maxValue - minValue) * 0.18f, if (isMmol) 0.5f else 9f)
                            minValue = (minValue - padding).coerceAtLeast(0f)
                            maxValue += padding
                        }

                        val yRange = (maxValue - minValue).coerceAtLeast(0.1f)
                        val widthPx = size.width
                        val heightPx = size.height
                        val xScale = widthPx / previewDuration.toFloat()
                        val yScale = heightPx / yRange
                        fun valueToY(value: Float): Float = heightPx - ((value - minValue) * yScale)

                        val previewFadePx = (heightPx * PREVIEW_BAND_FADE_FRACTION)
                            .coerceIn(1f, GlucoseChartBands.DEFAULT_FADE_PX)
                        val rangeStops = GlucoseChartBands.verticalStops(
                            veryHigh = rangePalette.veryHigh,
                            high = rangePalette.high,
                            inRange = rangePalette.inRange,
                            low = rangePalette.low,
                            veryLow = rangePalette.veryLow,
                            yVeryHigh = valueToY(rangeThresholds.veryHigh),
                            yHigh = valueToY(rangeThresholds.high),
                            yLow = valueToY(rangeThresholds.low),
                            yVeryLow = valueToY(rangeThresholds.veryLow),
                            chartHeightPx = heightPx,
                            fadePx = previewFadePx
                        )
                        val rangeBrush = Brush.verticalGradient(
                            *rangeStops.toTypedArray(),
                            startY = 0f,
                            endY = heightPx
                        )

                        val bandTop = valueToY(rangeThresholds.high).coerceIn(0f, heightPx)
                        val bandBottom = valueToY(rangeThresholds.low).coerceIn(0f, heightPx)
                        val bandTopLeft = Offset(0f, minOf(bandTop, bandBottom))
                        val bandSize = Size(widthPx, kotlin.math.abs(bandBottom - bandTop))

                        val previewStroke = 2.5.dp.toPx()
                        val dotDiameter = previewStroke * dotScale
                        val sampleStyle = glucoseSampleStyle(dots, previewStroke)
                        val previewPath = Path()
                        var started = false
                        var lastTimestamp = 0L
                        var lastSensorSerial: String? = null
                        var lastX = -10000f
                        var lastY = -10000f
                        val gapThreshold = ChartGap.THRESHOLD_MS
                        val previewRun = ChartLineRun()
                        for (offset in 0 until count) {
                            val value = resolvedValues[offset]
                            if (!value.isFinite() || value < 0.1f) {
                                continue
                            }
                            val point = renderData[startIdx + offset]
                            val timestamp = point.timestamp
                            val sensorSerial = point.sensorSerial
                            val x = (timestamp - previewStart).toFloat() * xScale
                            val y = valueToY(value).coerceIn(-64f, heightPx + 64f)
                            val sensorChanged = started &&
                                lastSensorSerial != null &&
                                sensorSerial != null &&
                                sensorSerial != lastSensorSerial
                            val first = !started || (timestamp - lastTimestamp) > gapThreshold || sensorChanged
                            if (!first && kotlin.math.abs(x - lastX) < 0.8f && kotlin.math.abs(y - lastY) < 1.0f) {
                                lastTimestamp = timestamp
                                lastSensorSerial = sensorSerial
                                continue
                            }
                            previewPath.addGlucoseSample(x, y, first, dots, dotDiameter)
                            if (first) {
                                previewRun.begin(x, y)
                                started = true
                            } else {
                                previewRun.extend()
                            }
                            lastX = x
                            lastY = y
                            lastTimestamp = timestamp
                            lastSensorSerial = sensorSerial
                        }
                        previewRun.flush()
                        val isolated = if (!dots) previewRun.isolatedPoints else emptyList()

                        onDrawBehind {
                            drawRoundRect(
                                color = targetBandColor,
                                topLeft = bandTopLeft,
                                size = bandSize,
                                cornerRadius = CornerRadius(10f, 10f)
                            )
                            drawPath(
                                path = previewPath,
                                brush = rangeBrush,
                                style = sampleStyle
                            )
                            for (i in isolated.indices) {
                                drawCircle(brush = rangeBrush, radius = previewStroke / 2f, center = isolated[i])
                            }
                        }
                    }
            )

            // Dynamic viewport indicator overlay: draws only 2 rects + 2 handle lines on pan.
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                if (renderData.isEmpty()) return@Canvas
                val previewStart = previewCenterTimeState.value - previewHalfDuration
                val currentCenterTime = currentCenterTimeState.value
                val currentVisibleDuration = currentVisibleDurationState.value
                val widthPx = size.width
                val heightPx = size.height
                val xScale = widthPx / previewDuration.toFloat()

                val currentStart = currentCenterTime - currentVisibleDuration / 2
                val currentEnd = currentCenterTime + currentVisibleDuration / 2
                val windowStartX = ((currentStart - previewStart).toFloat() * xScale).coerceIn(0f, widthPx)
                val windowEndX = ((currentEnd - previewStart).toFloat() * xScale).coerceIn(0f, widthPx)
                val windowWidth = (windowEndX - windowStartX).coerceAtLeast(12.dp.toPx())

                drawRoundRect(
                    color = windowFillColor,
                    topLeft = Offset(windowStartX, 0f),
                    size = Size(windowWidth, heightPx),
                    cornerRadius = CornerRadius(12f, 12f)
                )
                drawRoundRect(
                    color = windowStrokeColor,
                    topLeft = Offset(windowStartX, 0f),
                    size = Size(windowWidth, heightPx),
                    cornerRadius = CornerRadius(12f, 12f),
                    style = Stroke(width = 2.dp.toPx())
                )

                val handleInset = 1.dp.toPx()
                val handlePadY = 10.dp.toPx()
                val leftHandleX = windowStartX + handleInset
                val rightHandleX = windowStartX + windowWidth - handleInset
                drawLine(
                    color = secondaryLineColor,
                    start = Offset(leftHandleX, handlePadY),
                    end = Offset(leftHandleX, heightPx - handlePadY),
                    strokeWidth = handleInset,
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = secondaryLineColor,
                    start = Offset(rightHandleX, handlePadY),
                    end = Offset(rightHandleX, heightPx - handlePadY),
                    strokeWidth = handleInset,
                    cap = StrokeCap.Round
                )
            }
        }
    }
}

/**
 * Above this posterior artifact probability the tooltip mentions the
 * possibility. Chosen so the notice appears when the artifact hypothesis is a
 * genuine competitor, not whenever it is merely non-zero.
 */
private const val ARTIFACT_NOTICE_PROBABILITY = 0.25f

/** Below this confidence the tooltip says so rather than leaving the wide band unexplained. */
private const val LOW_CONFIDENCE_NOTICE = 0.45f

/** The whole timeline's first and last reading, for a chart handed only a window of it. */
data class ChartDataBounds(val earliestMs: Long, val latestMs: Long)

data class ChartViewportSnapshot(
    val startMillis: Long,
    val endMillis: Long,
    val visiblePoints: List<GlucosePoint>,
    val selectedPoint: GlucosePoint?
)

/**
 * Where the chart draws the tapped time's dot, on screen, for the journal menu to grow from. It
 * follows the dot through scrolling and panning, and keeps its last place once the dot goes,
 * so the menu can close where it was.
 */
@Stable
class ChartActionAnchor {
    var dotOnScreen by mutableStateOf<Offset?>(null)
        internal set
    /** The plot's top. */
    var ceilingOnScreen by mutableStateOf(0f)
        internal set
    /** The top of the tapped time's chip at the plot's foot. */
    var floorOnScreen by mutableStateOf(0f)
        internal set
    /** Past the middle, where the newest readings are, the menu opens to the dot's left. */
    var opensLeft by mutableStateOf(false)
        internal set
    /**
     * The finger from the long press that opened the menu, on screen; null if its gesture was
     * cancelled. The menu takes the slide onto an item and the lift there as picking it, so a
     * lift stays, with where it happened, until the next long press.
     */
    var heldFinger by mutableStateOf<HeldFinger?>(null)
        internal set
}

/** Where the long-pressing finger is on screen, or where it [lifted]. */
@Immutable
data class HeldFinger(val onScreen: Offset, val lifted: Boolean)

data class ChartTimelineTapSuggestion(
    val timestamp: Long,
    val suggestedDisplayGlucose: Float? = null,
    val normalizedYFraction: Float? = null,
    val forceMenu: Boolean = false
)

private class TooltipPeerRow(val color: Color, val values: DisplayValues)

/** The merged line may use another mode or smoothing window for the very same reading. */
internal fun DisplayValues.coversTooltipValues(other: DisplayValues): Boolean {
    fun contains(value: String?) = value == null || value == primaryStr || value == secondaryStr || value == tertiaryStr
    return contains(other.primaryStr) && contains(other.secondaryStr) && contains(other.tertiaryStr)
}

private fun List<GlucosePoint>.sliceByTimestampRange(startMillis: Long, endMillis: Long): List<GlucosePoint> {
    if (isEmpty()) return emptyList()
    val startIndex = binarySearchBy(startMillis) { it.timestamp }
        .let { if (it >= 0) it else (-it - 1).coerceAtLeast(0) }
    val endInsertionPoint = binarySearchBy(endMillis) { it.timestamp }
        .let { if (it >= 0) it + 1 else (-it - 1) }
        .coerceAtMost(size)
    if (startIndex >= endInsertionPoint) return emptyList()
    return subList(startIndex, endInsertionPoint)
}

@Composable
fun DashboardChartSection(
    modifier: Modifier,
    glucoseHistory: List<GlucosePoint>,
    selectionRevision: Long,
    multiSensorDisplay: MultiSensorDisplayData = MultiSensorDisplayData.EMPTY,
    primarySensorId: String? = null,
    mainSensorOwnership: tk.glucodata.chart.MainSensorOwnership = tk.glucodata.chart.MainSensorOwnership.NONE,
    peerPredictionSeries: Map<String, List<GlucosePredictionSeries>> = emptyMap(),
    journalMarkers: List<JournalChartMarker> = emptyList(),
    healthConnectActivity: Boolean = false,
    heartRateView: HeartRateChartView = HeartRateChartView.OFF,
    restingHeartRateEnabled: Boolean = false,
    healthConnectExerciseEntries: List<JournalEntry> = emptyList(),
    activeInsulinSummary: JournalActiveInsulinSummary? = null,
    activeCarbsGrams: Float? = null,
    stateDoseHint: StateDoseHint? = null,
    activeInsulinFromRemote: Boolean = false,
    showEiob: Boolean = true,
    appChartRangeColors: Boolean = false,
    predictionPoints: List<GlucosePredictionPoint> = emptyList(),
    predictionSeries: List<GlucosePredictionSeries> = emptyList(),
    graphSmoothingMinutes: Int = 0,
    graphCollapseMinutes: Int = 0,
    previewWindowMode: Int = 0,
    graphLow: Float,
    graphHigh: Float,
    targetLow: Float,
    targetHigh: Float,
    unit: String,
    veryLowThreshold: Float = GlucoseRangeColors.defaultVeryLow(GlucoseFormatter.isMmol(unit)),
    veryHighThreshold: Float = GlucoseRangeColors.defaultVeryHigh(GlucoseFormatter.isMmol(unit)),
    viewMode: Int,
    onTimeRangeSelected: (TimeRange) -> Unit,
    selectedTimeRange: TimeRange,
    isExpanded: Boolean = false,
    expandedProgress: Float = if (isExpanded) 1f else 0f,
    expandedProgressState: State<Float>? = null,
    expandedUnderlayBottom: androidx.compose.ui.unit.Dp = 116.dp,
    onToggleExpanded: (() -> Unit)? = null,
    calibrations: List<tk.glucodata.data.calibration.CalibrationEntity> = emptyList(),
    onPointClick: ((GlucosePoint) -> Unit)? = null,
    onCalibrationClick: ((tk.glucodata.data.calibration.CalibrationEntity) -> Unit)? = null,
    onTimelineTap: ((ChartTimelineTapSuggestion) -> Unit)? = null,
    journalActionTimestamp: Long? = null,
    journalActionDisplayValue: Float? = null,
    journalActionAnchor: ChartActionAnchor? = null,
    onDismissJournalAction: (() -> Unit)? = null,
    onJournalMarkerClick: ((Long) -> Unit)? = null,
    chartBoostProgress: Float = 0f,
    chartBoostProgressState: State<Float>? = null,
    resetToLatestOnResume: Boolean = true,
    previousSensor: Boolean = false,
    onViewportSnapshotChanged: ((ChartViewportSnapshot) -> Unit)? = null,
    dataBounds: ChartDataBounds? = null,
    onVisibleRangeChanged: ((startMs: Long, endMs: Long) -> Unit)? = null,
    /**
     * How far the expanded chart's grid carries on above and below its own bounds, behind
     * whatever the host draws over it. The plot window does not move: no reading is ever
     * placed where a card could cover it. Zero keeps the chart inside its box.
     */
    backdropBleed: androidx.compose.ui.unit.Dp = 0.dp,
    /**
     * The host's side margin. With the backdrop showing, the chart has no visible edge of
     * its own, so its top-end date label lines up with the host's cards instead.
     */
    backdropContentInset: androidx.compose.ui.unit.Dp = 16.dp,
    /**
     * A control on the plot's header line, after the IOB pill (the voice readings switch).
     * Told to be compact when the IOB pill shares the line.
     */
    headerAccessory: (@Composable (compact: Boolean) -> Unit)? = null
) {
    val fallbackExpandedState = rememberUpdatedState(expandedProgress)
    val effectiveExpandedState = expandedProgressState ?: fallbackExpandedState
    val fallbackBoostState = rememberUpdatedState(chartBoostProgress)
    val effectiveBoostState = chartBoostProgressState ?: fallbackBoostState

    val bgColor = MaterialTheme.colorScheme.background
    val cardColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val contentColor = contentColorFor(bgColor)
    val density = LocalDensity.current
    val maxCornerPx = with(density) { 16.dp.toPx() }
    val backdropBleedPx = with(density) { backdropBleed.toPx() }

    // Clip and card container color are evaluated in graphicsLayer / drawBehind so scroll-driven
    // collapse springs never recompose DashboardChartSection or InteractiveGlucoseChart.
    CompositionLocalProvider(LocalContentColor provides contentColor) {
        Box(
            modifier = modifier
                .graphicsLayer {
                    val safeExpanded = effectiveExpandedState.value.coerceIn(0f, 1f)
                    val collapse = 1f - safeExpanded
                    clip = true
                    shape = ChartBleedClipShape(
                        cornerRadiusPx = (maxCornerPx * collapse).coerceAtLeast(0f),
                        bleedPx = backdropBleedPx * chartBackdropProgress(safeExpanded)
                    )
                }
                .drawBehind {
                    val safeExpanded = effectiveExpandedState.value.coerceIn(0f, 1f)
                    val collapse = 1f - safeExpanded
                    val containerColor = androidx.compose.ui.graphics.lerp(bgColor, cardColor, collapse)
                    val radiusPx = (maxCornerPx * collapse).coerceAtLeast(0f)
                    if (radiusPx <= 0f) {
                        drawRect(color = containerColor)
                    } else {
                        drawRoundRect(
                            color = containerColor,
                            cornerRadius = CornerRadius(radiusPx, radiusPx)
                        )
                    }
                }
        ) {
            Column(modifier = Modifier.padding(bottom = 0.dp)) {
                Box(modifier = Modifier.weight(1f)) {
                    // Always composed: the grid, the target band and the range picker do not depend on
                    // readings, so they stay up while history loads and with no sensor at all. The
                    // viewport moves to the live edge when the first data arrives.
                    InteractiveGlucoseChart(
                        fullData = glucoseHistory,
                        selectionRevision = selectionRevision,
                        primarySensorId = primarySensorId,
                        dataBounds = dataBounds,
                        onVisibleRangeChanged = onVisibleRangeChanged,
                        multiSensorDisplay = multiSensorDisplay,
                        mainSensorOwnership = mainSensorOwnership,
                        peerPredictionSeries = peerPredictionSeries,
                        journalMarkers = journalMarkers,
                        healthConnectActivity = healthConnectActivity,
                        heartRateView = heartRateView,
                        restingHeartRateEnabled = restingHeartRateEnabled,
                        healthConnectExerciseEntries = healthConnectExerciseEntries,
                        activeInsulinSummary = activeInsulinSummary,
                        activeCarbsGrams = activeCarbsGrams,
                        stateDoseHint = stateDoseHint,
                        activeInsulinFromRemote = activeInsulinFromRemote,
                        showEiob = showEiob,
                        appChartRangeColors = appChartRangeColors,
                        predictionPoints = predictionPoints,
                        predictionSeries = predictionSeries,
                        graphSmoothingMinutes = graphSmoothingMinutes,
                        graphCollapseMinutes = graphCollapseMinutes,
                        previewWindowMode = previewWindowMode,
                        graphLow = graphLow,
                        graphHigh = graphHigh,
                        targetLow = targetLow,
                        targetHigh = targetHigh,
                        veryLowThreshold = veryLowThreshold,
                        veryHighThreshold = veryHighThreshold,
                        unit = unit,
                        viewMode = viewMode,
                        calibrations = calibrations,
                        onTimeRangeSelected = onTimeRangeSelected,
                        selectedTimeRange = selectedTimeRange,
                        isExpanded = isExpanded,
                        expandedProgress = expandedProgress,
                        expandedProgressState = effectiveExpandedState,
                        expandedUnderlayBottom = expandedUnderlayBottom,
                        onToggleExpanded = onToggleExpanded,
                        onPointClick = onPointClick,
                        onCalibrationClick = onCalibrationClick,
                        onTimelineTap = onTimelineTap,
                        journalActionTimestamp = journalActionTimestamp,
                        journalActionDisplayValue = journalActionDisplayValue,
                        journalActionAnchor = journalActionAnchor,
                        onDismissJournalAction = onDismissJournalAction,
                        onJournalMarkerClick = onJournalMarkerClick,
                        chartBoostProgress = chartBoostProgress,
                        chartBoostProgressState = effectiveBoostState,
                        resetToLatestOnResume = resetToLatestOnResume,
                        previousSensor = previousSensor,
                        onViewportSnapshotChanged = onViewportSnapshotChanged,
                        backdropBleed = backdropBleed,
                        backdropContentInset = backdropContentInset,
                        headerAccessory = headerAccessory
                    )
                }
            }
        }
    }
}

/**
 * How much of the backdrop bleed shows at [expandedProgress]. Squared so the grid outside
 * the card is all but gone by the time the card has visibly formed, instead of hanging off
 * its edges for the whole collapse.
 */
internal fun chartBackdropProgress(expandedProgress: Float): Float {
    val progress = expandedProgress.coerceIn(0f, 1f)
    return progress * progress
}

/** The chart card's clip: its rounded bounds, stretched vertically by [bleedPx]. */
private data class ChartBleedClipShape(
    private val cornerRadiusPx: Float,
    private val bleedPx: Float
) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val bounds = Rect(0f, -bleedPx, size.width, size.height + bleedPx)
        return if (cornerRadiusPx <= 0f) {
            Outline.Rectangle(bounds)
        } else {
            Outline.Rounded(RoundRect(bounds, CornerRadius(cornerRadiusPx)))
        }
    }
}

/** Marks the chart's plot area, which is composed whether or not there are readings. */
internal const val GLUCOSE_CHART_PLOT_TAG = "glucose_chart_plot"

internal data class DashboardCursorMarker(
    val center: Offset,
    val radius: Float,
    val face: Color,
    val rim: Color,
)

/** Sample the same vertical gradient used for the main trace at the selected point. */
internal fun dashboardCursorTraceColor(
    stops: List<Pair<Float, Color>>,
    position: Float,
    fallback: Color,
): Color {
    if (!position.isFinite() || stops.isEmpty()) return fallback
    val p = position.coerceIn(0f, 1f)
    for (i in 1 until stops.size) {
        val (end, endColor) = stops[i]
        if (p < end) {
            val (start, startColor) = stops[i - 1]
            return androidx.compose.ui.graphics.lerp(startColor, endColor, (p - start) / (end - start))
        }
    }
    return stops.last().second
}

// Keep the pre-restyle marker footprints: the rim and aperture fit inside them.
internal val DashboardCursorRadius = 5.dp
internal val DashboardPeerRunCursorRadius = 3.75.dp
internal val DashboardPeerLaneCursorRadius = 3.5.dp

private const val PEER_RUN_ALPHA = 0.88f
private const val PEER_LANE_ALPHA = 0.68f

private data class DashboardPeerInk(
    val stops: List<Pair<Float, Color>>,
    val brush: Brush,
)

private class ChartTraceBrushCache {
    private var lastHeight = Float.NaN
    private var lastYMin = Float.NaN
    private var lastYMax = Float.NaN
    private var lastThresholds: ChartRangeThresholds? = null
    private var lastPalette: ChartRangePalette? = null
    private var lastResolution: ChartResolution? = null
    private var lastIsDark = false
    private var lastPaletteRevision = -1
    private var lastLowTint = Color.Unspecified
    private var lastHighTint = Color.Unspecified
    private var lastNeutral = Color.Unspecified

    var primaryGradientStops: List<Pair<Float, Color>> = emptyList()
        private set
    var gradientBrush: Brush = Brush.linearGradient(listOf(Color.Transparent, Color.Transparent))
        private set
    var peerInk: Map<String, DashboardPeerInk> = emptyMap()
        private set
    private var desaturatedNeutralBase = Color.Unspecified
    private val desaturatedCache = HashMap<ULong, Color>()

    /** Cached Oklab lerp(color, peerNeutralBase, 0.46f) — avoids per-frame Oklab conversion in DrawScope. */
    fun peerDesaturated(color: Color, peerNeutralBase: Color): Color {
        if (desaturatedNeutralBase != peerNeutralBase) {
            desaturatedNeutralBase = peerNeutralBase
            desaturatedCache.clear()
        }
        return desaturatedCache.getOrPut(color.value) {
            androidx.compose.ui.graphics.lerp(color, peerNeutralBase, 0.46f)
        }
    }

    fun updateIfNeeded(
        chartHeightPx: Float,
        yMin: Float,
        yMax: Float,
        rangeThresholds: ChartRangeThresholds,
        primaryTracePalette: ChartRangePalette,
        resolution: ChartResolution,
        isDark: Boolean,
        paletteRevision: Int,
        lowTintBase: Color,
        highTintBase: Color,
        peerNeutralBase: Color,
    ) {
        if (lastHeight == chartHeightPx &&
            lastYMin == yMin &&
            lastYMax == yMax &&
            lastThresholds == rangeThresholds &&
            lastPalette == primaryTracePalette &&
            lastResolution === resolution &&
            lastIsDark == isDark &&
            lastPaletteRevision == paletteRevision &&
            lastLowTint == lowTintBase &&
            lastHighTint == highTintBase &&
            lastNeutral == peerNeutralBase
        ) {
            return
        }
        lastHeight = chartHeightPx
        lastYMin = yMin
        lastYMax = yMax
        lastThresholds = rangeThresholds
        lastPalette = primaryTracePalette
        lastResolution = resolution
        lastIsDark = isDark
        lastPaletteRevision = paletteRevision
        lastLowTint = lowTintBase
        lastHighTint = highTintBase
        lastNeutral = peerNeutralBase

        val ySpan = yMax - yMin
        fun thresholdY(value: Float): Float =
            if (ySpan > 0.001f) {
                (chartHeightPx * (1f - (value - yMin) / ySpan)).coerceIn(-2000f, chartHeightPx + 2000f)
            } else {
                0f
            }

        val limitYVeryHigh = thresholdY(rangeThresholds.veryHigh)
        val limitYHigh = thresholdY(rangeThresholds.high)
        val limitYLow = thresholdY(rangeThresholds.low)
        val limitYVeryLow = thresholdY(rangeThresholds.veryLow)

        primaryGradientStops = GlucoseChartBands.verticalStops(
            veryHigh = primaryTracePalette.veryHigh,
            high = primaryTracePalette.high,
            inRange = primaryTracePalette.inRange,
            low = primaryTracePalette.low,
            veryLow = primaryTracePalette.veryLow,
            yVeryHigh = limitYVeryHigh,
            yHigh = limitYHigh,
            yLow = limitYLow,
            yVeryLow = limitYVeryLow,
            chartHeightPx = chartHeightPx
        )
        gradientBrush = if (primaryGradientStops.isEmpty()) {
            Brush.linearGradient(listOf(Color.Transparent, Color.Transparent))
        } else {
            Brush.verticalGradient(
                *primaryGradientStops.toTypedArray(),
                startY = 0f,
                endY = chartHeightPx
            )
        }
        val peers = resolution.peerChartSeries
        peerInk = if (chartHeightPx <= 0f || peers.isEmpty()) {
            emptyMap()
        } else {
            val veryHighTint = Color(GlucoseRangeColors.veryHigh(isDark))
            val veryLowTint = Color(GlucoseRangeColors.veryLow(isDark))
            val fadePx = 18f
            peers.associate { series ->
                val base = androidx.compose.ui.graphics.lerp(series.color, peerNeutralBase, 0.46f)
                val normal = base.copy(alpha = 0.76f)
                val high = androidx.compose.ui.graphics.lerp(base, highTintBase, 0.48f).copy(alpha = 0.72f)
                val veryHigh = androidx.compose.ui.graphics.lerp(base, veryHighTint, 0.58f).copy(alpha = 0.74f)
                val low = androidx.compose.ui.graphics.lerp(base, lowTintBase, 0.48f).copy(alpha = 0.72f)
                val veryLow = androidx.compose.ui.graphics.lerp(base, veryLowTint, 0.58f).copy(alpha = 0.74f)
                val stops = mutableListOf<Pair<Float, Color>>()
                fun addStop(y: Float, color: Color) {
                    stops += (y / chartHeightPx).coerceIn(0f, 1f) to color
                }
                addStop(0f, veryHigh)
                addStop(limitYVeryHigh, veryHigh)
                addStop(limitYHigh, high)
                addStop(limitYHigh + fadePx, normal)
                addStop(limitYLow - fadePx, normal)
                addStop(limitYLow, low)
                addStop(limitYVeryLow, veryLow)
                addStop(chartHeightPx, veryLow)
                val orderedStops = stops.sortedBy { it.first }
                series.sensorId to DashboardPeerInk(
                    orderedStops,
                    Brush.verticalGradient(*orderedStops.toTypedArray(), startY = 0f, endY = chartHeightPx)
                )
            }
        }
    }
}

internal fun dashboardCursorFace(stroke: Color, surface: Color, band: Color): Color =
    band.compositeOver(stroke.compositeOver(surface))

/** Resolve the crosshair ink against the bare plot, not the underlying trace. */
internal fun dashboardSecondaryCursorRim(crosshair: Color, surface: Color, band: Color): Color =
    crosshair.compositeOver(band.compositeOver(surface))

internal fun DrawScope.drawDashboardCursorMarkers(
    markers: List<DashboardCursorMarker>,
    surface: Color,
) {
    for ((center, radius, face, rim) in markers) {
        val inset = androidx.compose.ui.graphics.lerp(face, surface, 0.25f)
        // An opaque base keeps the crosshair and grid out of the marker.
        drawCircle(rim, radius, center)
        drawCircle(face, radius * 0.82f, center)
        drawCircle(inset, radius * 0.66f, center, style = Stroke(width = radius * 0.105f))
        drawCircle(surface, radius * 0.21f, center)
    }
}

@Composable
fun InteractiveGlucoseChart(
    fullData: List<GlucosePoint>,
    selectionRevision: Long,
    multiSensorDisplay: MultiSensorDisplayData = MultiSensorDisplayData.EMPTY,
    primarySensorId: String? = null,
    mainSensorOwnership: tk.glucodata.chart.MainSensorOwnership = tk.glucodata.chart.MainSensorOwnership.NONE,
    peerPredictionSeries: Map<String, List<GlucosePredictionSeries>> = emptyMap(),
    journalMarkers: List<JournalChartMarker> = emptyList(),
    healthConnectActivity: Boolean = false,
    heartRateView: HeartRateChartView = HeartRateChartView.OFF,
    restingHeartRateEnabled: Boolean = false,
    healthConnectExerciseEntries: List<JournalEntry> = emptyList(),
    activeInsulinSummary: JournalActiveInsulinSummary? = null,
    activeCarbsGrams: Float? = null,
    stateDoseHint: StateDoseHint? = null,
    activeInsulinFromRemote: Boolean = false,
    showEiob: Boolean = true,
    appChartRangeColors: Boolean = false,
    predictionPoints: List<GlucosePredictionPoint> = emptyList(),
    predictionSeries: List<GlucosePredictionSeries> = emptyList(),
    graphSmoothingMinutes: Int = 0,
    graphCollapseMinutes: Int = 0,
    previewWindowMode: Int = 0,
    graphLow: Float,
    graphHigh: Float,
    targetLow: Float,
    targetHigh: Float,
    unit: String,
    veryLowThreshold: Float = GlucoseRangeColors.defaultVeryLow(GlucoseFormatter.isMmol(unit)),
    veryHighThreshold: Float = GlucoseRangeColors.defaultVeryHigh(GlucoseFormatter.isMmol(unit)),
    viewMode: Int = 0,
    calibrations: List<tk.glucodata.data.calibration.CalibrationEntity> = emptyList(),
    onDateSelected: (Long) -> Unit = {},
    onTimeRangeSelected: ((TimeRange) -> Unit)? = null,
    selectedTimeRange: TimeRange? = null,
    isExpanded: Boolean = false,
    expandedProgress: Float = if (isExpanded) 1f else 0f,
    expandedProgressState: State<Float>? = null,
    expandedUnderlayBottom: androidx.compose.ui.unit.Dp = 116.dp,
    onToggleExpanded: (() -> Unit)? = null,
    onPointClick: ((GlucosePoint) -> Unit)? = null,
    onCalibrationClick: ((tk.glucodata.data.calibration.CalibrationEntity) -> Unit)? = null,
    onTimelineTap: ((ChartTimelineTapSuggestion) -> Unit)? = null,
    journalActionTimestamp: Long? = null,
    journalActionDisplayValue: Float? = null,
    journalActionAnchor: ChartActionAnchor? = null,
    onDismissJournalAction: (() -> Unit)? = null,
    onJournalMarkerClick: ((Long) -> Unit)? = null,
    chartBoostProgress: Float = 0f,
    chartBoostProgressState: State<Float>? = null,
    resetToLatestOnResume: Boolean = true,
    previousSensor: Boolean = false,
    onViewportSnapshotChanged: ((ChartViewportSnapshot) -> Unit)? = null,
    /**
     * Where the whole timeline begins and ends, when [fullData] is only the
     * stretch of it on screen. Without it the ends of the list are taken to be
     * the ends of the data, which is what every caller that still passes the
     * whole list gets.
     */
    dataBounds: ChartDataBounds? = null,
    /** Reports the viewport as it moves, so the owner of [fullData] can load around it. */
    onVisibleRangeChanged: ((startMs: Long, endMs: Long) -> Unit)? = null,
    /** See [DashboardChartSection]'s parameters of the same names. */
    backdropBleed: androidx.compose.ui.unit.Dp = 0.dp,
    backdropContentInset: androidx.compose.ui.unit.Dp = 16.dp,
    headerAccessory: (@Composable (compact: Boolean) -> Unit)? = null
) {
    // --- THEME & PAINTS ---
    val isDark = tk.glucodata.ui.isAppInDarkTheme()
    // Observe the glucose palette so target band / band tints recompute live
    // when the user switches presets or edits a band colour (no restart).
    val glucosePaletteRevision = GlucosePaletteState.revision
    // User requested stronger dark mode lines ("oddly pale").
    // Standard M3 dark primary is pastel. We use a more saturated blue for data.
    val primaryColor = MaterialTheme.colorScheme.primary
    val secondaryColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
    val tertiaryColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f) // Lighter shade for 3rd line
    val pointColor = MaterialTheme.colorScheme.onSurface
    val gridColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.125f)
    // A dedicated override may replace the in-range hue; without one, the band
    // follows IN_RANGE. The 0.12 alpha restores the original target-band weight.
    val targetBandColor =
        Color(GlucoseRangeColors.targetBackground(isDark)).copy(alpha = 0.12f)
//    val targetBandColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)
    val hoverLineColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
    val cursorMarkerSurface = MaterialTheme.colorScheme.surface
    val cursorMarkerRim = androidx.compose.ui.graphics.lerp(cursorMarkerSurface, pointColor, 0.85f)
    val minMaxLineColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
    // Axis labels were android.graphics.Color.GRAY and the min/max labels DKGRAY, which is
    // near-invisible on a dark surface. Theme roles instead: quiet for the axis, full
    // contrast for the min/max values that are actually being called out.
    val axisTextColorArgb = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
    val indicatorTextColorArgb = MaterialTheme.colorScheme.onSurface.toArgb()
    val fallbackExpandedState = rememberUpdatedState(expandedProgress)
    val effectiveExpandedState = expandedProgressState ?: fallbackExpandedState
    val fallbackBoostState = rememberUpdatedState(chartBoostProgress)
    val effectiveBoostState = chartBoostProgressState ?: fallbackBoostState
    val currentDensity = LocalDensity.current
    val bottomAxisHeightPx = with(currentDensity) { 32.dp.toPx() }
    val backdropBleedPx = with(currentDensity) { backdropBleed.toPx() }
    val surfaceContainerHighColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val backgroundColor = MaterialTheme.colorScheme.background

    // Helpers evaluated only inside Layout, Draw, Gesture, or isolated child scopes — never in
    // InteractiveGlucoseChart's top-level body, so scroll/boost animations skip recomposing it.
    fun readSafeExpandedProgress(): Float = effectiveExpandedState.value.coerceIn(0f, 1f)
    fun readChartBoostProgress(): Float = effectiveBoostState.value
    fun readPreviewRevealProgress(): Float = when (previewWindowMode) {
        PREVIEW_WINDOW_MODE_ALWAYS -> 1f
        PREVIEW_WINDOW_MODE_NEVER -> 0f
        else -> effectiveBoostState.value.coerceIn(0f, 1f)
    }
    fun readChartUnderlayBottomDp(): androidx.compose.ui.unit.Dp = expandedUnderlayBottom * readSafeExpandedProgress()
    fun readChartUnderlayBottomPx(): Float = with(currentDensity) { readChartUnderlayBottomDp().toPx() }
    fun readChartUnderlayBottomIntPx(): Int = with(currentDensity) { readChartUnderlayBottomDp().roundToPx() }
    fun readPreviewWindowReservedPx(): Float = with(currentDensity) { (72.dp * readPreviewRevealProgress()).toPx() }
    fun readPreviewWindowReservedIntPx(): Int = with(currentDensity) { (72.dp * readPreviewRevealProgress()).roundToPx() }
    fun readLabelsLiftPx(): Float = with(currentDensity) { (4.dp * readSafeExpandedProgress()).toPx() }
    fun readChartPlotBottomGapPx(): Float = with(currentDensity) { (4.dp * readSafeExpandedProgress()).toPx() }
    fun readBackdropAlpha(): Float = if (backdropBleedPx > 0f) chartBackdropProgress(readSafeExpandedProgress()) else 0f
    // How far the range picker reaches below the plot, written by the layout below and
    // read only while drawing, so a picker that changes height costs a redraw, not a
    // recomposition.
    val pickerOverhangPx = remember { mutableFloatStateOf(0f) }

    val TirLowColor = Color(GlucoseRangeColors.low(isDark))
    val TirHighColor = Color(GlucoseRangeColors.high(isDark))

    // Using the "High" color for the generic high tint base, and "Low" for low tint base
    // Adjusting alpha for visibility on graph background
    val lowOutOfRangeTintBase = TirLowColor
    val highOutOfRangeTintBase = TirHighColor
    // Resolved once for the trace and the preview strip below it.
    val chartBandPalette = remember(
        isDark,
        appChartRangeColors,
        primaryColor,
        lowOutOfRangeTintBase,
        highOutOfRangeTintBase,
        glucosePaletteRevision
    ) {
        chartRangePalette(
            isDark,
            appChartRangeColors,
            primaryColor,
            lowOutOfRangeTintBase,
            highOutOfRangeTintBase
        )
    }
    // Neutral target for desaturating peer (secondary sensor) traces — theme
    // token so it adapts to light/dark and dynamic color.
    val peerNeutralBase = MaterialTheme.colorScheme.onSurfaceVariant


    val context = LocalContext.current
    // 1. Get Vibrator & Check Capabilities ONCE (Performance)
    val hapticsConfig = remember(context) {
        val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            context.getSystemService(Vibrator::class.java)
        } else {
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }

        // Check if the device has an advanced haptic engine (Linear Resonant Actuator)
        // primitive_low_tick is the best proxy for "High Quality Motor"
        val hasCrispHaptics = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            vib?.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK) == true
        } else {
            false
        }

        Triple(vib, hasCrispHaptics, context)
    }

    val (vibrator, hasCrispHaptics, _) = hapticsConfig

    // 2. Throttling State
    // We store the last time we ACTUALLY vibrated to prevent "buzzing"
    var lastHapticExecutionTime by remember { mutableLongStateOf(0L) }


    val view = LocalView.current
    val density = context.resources.displayMetrics.density
    val dashboardPrefs = remember(context) {
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
    }
    var scrubValueLabelOffsetDp by rememberSaveable {
        mutableFloatStateOf(dashboardPrefs.getFloat("dashboard_scrub_value_label_offset_dp", 48f))
    }
    var scrubTimeLabelOffsetDp by rememberSaveable {
        mutableFloatStateOf(dashboardPrefs.getFloat("dashboard_scrub_time_label_offset_dp", 2f))
    }
    var isAdjustingScrubLabel by remember { mutableStateOf(false) }
    
    val graphFont = remember(context) {
        ResourcesCompat.getFont(context, R.font.ibm_plex_sans_var)
    }
    val graphFontBold = remember(graphFont) {
        if (graphFont != null) android.graphics.Typeface.create(graphFont, android.graphics.Typeface.BOLD) else android.graphics.Typeface.DEFAULT_BOLD
    }

    // Paints
    // In sp, so the axis follows the system font size like every other label (it was a fixed
    // 10dp); 11sp is the smallest step of the M3 type scale.
    val axisLabelTextPx = with(LocalDensity.current) { 11.sp.toPx() }
    val axisTextPaint = remember(graphFont, axisLabelTextPx) {
        android.graphics.Paint().apply {
            color = android.graphics.Color.GRAY
            textSize = axisLabelTextPx
            textAlign = android.graphics.Paint.Align.LEFT
            typeface = graphFont
        }
    }
    val xTextPaint = remember(graphFont, axisLabelTextPx) {
        android.graphics.Paint().apply {
            color = android.graphics.Color.GRAY
            textSize = axisLabelTextPx
            textAlign = android.graphics.Paint.Align.CENTER
            typeface = graphFont
        }
    }


    // --- ONE-TIME INIT ---
    // Ensure Fast Random Access for the drawing loop (critical for performance)
    val safeData = remember(fullData) {
        if (fullData is java.util.RandomAccess) fullData else ArrayList(fullData)
    }
    // The merged timeline can end in a peer during an outage, or in a
    // retired sensor while browsing history. Its tail is not the selected
    // primary: using it here makes the legitimate peer fail the coherence check.
    val inputPrimarySerial = chartPrimaryIdentity(primarySensorId, multiSensorDisplay, fullData)
    val sensorColorRevision by tk.glucodata.SensorVisuals.colorRevision.collectAsStateWithLifecycle()
    val inputPrimaryIdentityColor = remember(inputPrimarySerial, sensorColorRevision) {
        val logical = SensorIdentity.resolveAppSensorId(inputPrimarySerial) ?: inputPrimarySerial
        SensorColors.getColor(logical.orEmpty())
    }
    // A colour the user picked for a sensor replaces the range colouring of its own trace.
    // Automatic (hash-assigned) colours deliberately do not, or every trace would lose the
    // low/high banding by default.
    val calibrationRevision by tk.glucodata.data.calibration.CalibrationManager.revision.collectAsStateWithLifecycle()
    val presentationRevision by tk.glucodata.data.calibration.CalibrationManager.presentationRevision.collectAsStateWithLifecycle()
    val settlingDisplay = presentationRevision != calibrationRevision
    val freezeDisplayedValues by tk.glucodata.data.calibration.CalibrationManager.freezeDisplayedValues.collectAsStateWithLifecycle()
    val sealGraceHours by tk.glucodata.data.calibration.CalibrationManager.displaySealGraceHours.collectAsStateWithLifecycle()
    val historyCalibrationGraceMs = if (freezeDisplayedValues) sealGraceHours * 3_600_000L else null
    val isRawModeChart = viewMode == 1 || viewMode == 3
    // A fact, not a decision: whether a calibration applies to the primary lane.
    val inputHasCalibration = remember(calibrationRevision, isRawModeChart, inputPrimarySerial) {
        tk.glucodata.data.calibration.CalibrationManager.hasActiveCalibration(isRawModeChart, inputPrimarySerial)
    }
    // The preference applies to every calibrated series, including peers when
    // the current primary has no calibration of its own.
    val hideInitialWhenCalibrated =
        tk.glucodata.data.calibration.CalibrationManager.shouldHideInitialWhenCalibrated()

    // The resolved chart. Every decision — the value each point draws, who is
    // main at each minute, which lanes exist, where runs break — is made here,
    // once, by the same builder the notification uses. Everything below paints
    // what this says; nothing below decides.
    //
    // Resolved off the main thread once the chart is up: smoothing and the
    // builder are each a pass over the whole timeline, and the timeline is the
    // whole store. See rememberChartResolution.
    val isMmol = if (unit.isNotEmpty()) tk.glucodata.ui.util.GlucoseFormatter.isMmol(unit) else tk.glucodata.ui.util.GlucoseFormatter.isMmolApp()
    val resolutionInputs = remember(
        safeData, multiSensorDisplay, graphSmoothingMinutes, graphCollapseMinutes,
        mainSensorOwnership, calibrationRevision, selectionRevision, settlingDisplay, viewMode, inputHasCalibration,
        hideInitialWhenCalibrated, inputPrimarySerial, inputPrimaryIdentityColor, isMmol, historyCalibrationGraceMs,
    ) {
        ChartResolutionInputs(
            safeData = safeData,
            multiSensorDisplay = multiSensorDisplay,
            graphSmoothingMinutes = graphSmoothingMinutes,
            graphCollapseMinutes = graphCollapseMinutes,
            mainSensorOwnership = mainSensorOwnership,
            calibrationRevision = calibrationRevision,
            selectionRevision = selectionRevision,
            settlingDisplay = settlingDisplay,
            viewMode = viewMode,
            hasCalibration = inputHasCalibration,
            hideInitialWhenCalibrated = hideInitialWhenCalibrated,
            primarySerial = inputPrimarySerial,
            primaryColorArgb = inputPrimaryIdentityColor.toArgb(),
            isMmol = isMmol,
            historyCalibrationGraceMs = historyCalibrationGraceMs,
        )
    }
    val resolution = rememberChartResolution(resolutionInputs, ::resolveDashboardChart)
    val renderData = resolution.renderData
    val peerChartSeries = resolution.peerChartSeries
    val chartModel = resolution.chartModel
    val showSensorLabels = SensorLineLabels.enabled
    val renderedInputs = resolution.inputs ?: resolutionInputs
    val markers = remember(chartModel, showSensorLabels, renderedInputs, previousSensor, primarySensorId) {
        if (!showSensorLabels) emptyList() else {
            val live = if (previousSensor) emptyList() else {
                listOfNotNull(primarySensorId) + renderedInputs.multiSensorDisplay.series.map { it.sensorId }
            }
            sensorLabels(chartModel, live)
        }
    }
    val markerIds = remember(markers) { markers.mapNotNull { it.point.sensorId }.distinct() }
    val names by produceState<Map<String, String>>(emptyMap(), markerIds) {
        value = withContext(Dispatchers.IO) { markerIds.associateWith { historySensorIdentity(it).name } }
    }
    val labels = remember(markers, names) {
        markers.map { marker -> names[marker.point.sensorId]?.let { marker.copy(text = it) } ?: marker }
    }
    val labelInk = MaterialTheme.colorScheme.onSurfaceVariant
    val sensorLabelPaint = remember(graphFont, axisLabelTextPx, labelInk) {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            typeface = graphFont
            textSize = axisLabelTextPx
            color = labelInk.toArgb()
            textAlign = android.graphics.Paint.Align.CENTER
        }
    }
    // A previous trace can overlap today's readings without making this a live comparison.
    val hasLivePeers = renderedInputs.multiSensorDisplay.hasLivePeers
    val primarySerial = renderedInputs.primarySerial
    val primaryIdentityColor = Color(renderedInputs.primaryColorArgb)
    val primaryPickedColor = remember(primarySerial, sensorColorRevision) {
        tk.glucodata.SensorVisuals.colorOverrideArgb(primarySerial)?.let { Color(it) }
    }
    // The five colours the main trace is stroked with, after its sensor's colour
    // is applied. Resolved once so the preview strip under the chart paints the
    // same trace: it used to take the untinted band palette, so a picked colour
    // (or the multi-sensor identity tint) showed on the chart but not in the strip.
    val primaryTracePalette = remember(
        chartBandPalette,
        hasLivePeers,
        primaryIdentityColor,
        primaryPickedColor,
        peerNeutralBase,
        lowOutOfRangeTintBase,
        highOutOfRangeTintBase,
        isDark,
        glucosePaletteRevision
    ) {
        primaryTracePalette(
            bandPalette = chartBandPalette,
            isDark = isDark,
            pickedColor = primaryPickedColor,
            identityColor = primaryIdentityColor,
            // Multi-sensor: the primary trace carries a subtle identity tint so
            // it pairs with its (tinted) values, like the peer traces do.
            identityTintFraction = if (hasLivePeers) 0.22f else 0f,
            neutralBase = peerNeutralBase,
            lowTintBase = lowOutOfRangeTintBase,
            highTintBase = highOutOfRangeTintBase
        )
    }
    val hasCalibration = renderedInputs.hasCalibration
    val renderViewMode = renderedInputs.viewMode
    // Whether a calibration applies to each peer's own lane: the tooltip leads
    // with the calibrated number exactly as it does for the primary.
    // Keyed on `resolution` (reference equality) so Compose never walks ArrayList.equals over points.
    val peerHasCalibration = remember(resolution, renderedInputs.calibrationRevision) {
        peerChartSeries.associate { peer ->
            val peerIsRaw = peer.viewMode == 1 || peer.viewMode == 3
            peer.sensorId to tk.glucodata.data.calibration.CalibrationManager.hasActiveCalibration(peerIsRaw, peer.sensorId)
        }
    }
    val interactionData = remember(resolution) {
        if (renderedInputs.graphSmoothingMinutes > 0 || renderedInputs.graphCollapseMinutes > 0) renderData else renderedInputs.safeData
    }
    val calibrationIsRawMode = renderViewMode == 1 || renderViewMode == 3
    val visibleCalibrations = remember(calibrationRevision, calibrationIsRawMode, primarySerial) {
        tk.glucodata.data.calibration.CalibrationManager.getVisibleCalibrations(
            calibrationIsRawMode,
            primarySerial
        )
    }

    // --- FORMATTERS & TOOLS (Hoisted for Performance) ---
    val cal = remember { java.util.Calendar.getInstance() }
    val chartLocale = LocalConfiguration.current.locales[0] ?: java.util.Locale.getDefault()
    val formatDate = remember(chartLocale) {
        val pattern = android.text.format.DateFormat.getBestDateTimePattern(chartLocale, "EEEd")
        java.text.SimpleDateFormat(pattern, chartLocale)
    }

    // Reusable objects to avoid allocation on every frame
    // The ribbon is a display preference, and it is also gated on the data
    // actually carrying intervals: after switching away from Adaptive V2 the
    // stored bands are cleared, so a chart holding a stale list must not keep
    // drawing them. Observe the preference directly so a display-only toggle
    // does not need a data refresh to update the chart and its details.
    val uncertaintyRibbonEnabled = rememberUncertaintyRibbonEnabled()

    val uncertaintyRibbonPaths = remember { GlucoseUncertaintyRibbon.Paths() }
    val uncertaintyRuns = remember(resolution, uncertaintyRibbonEnabled) {
        if (!uncertaintyRibbonEnabled) emptyList() else chartModel.series.flatMap { series ->
            (series.runs + series.secondaryLanes
                .filter { it.kind == tk.glucodata.chart.ChartLaneKind.AUTO }.flatMap { it.runs })
                .map { run -> series to run }
        }
    }
    val reusablePath = remember { Path() }
    val reusableDemotedPath = remember { Path() }
    val reusablePeerPath = remember { Path() }
    val reusableRawPath = remember { Path() }
    val reusableAutoPath = remember { Path() }
    val reusablePredictionBandPath = remember { Path() }
    val reusablePredictionPath = remember { Path() }
    val reusableHeartRateBandPath = remember { Path() }
    val reusableHeartRateLinePath = remember { Path() }
    val reusableLineRun = remember { ChartLineRun() }
    val reusableDemotedLineRun = remember { ChartLineRun() }
    val reusableDate = remember { java.util.Date() }

    // Hoist intervals array to avoid allocation in Canvas loop
    val gridIntervals = remember {
        longArrayOf(
            5 * 60 * 1000L,      // 5m
            15 * 60 * 1000L,     // 15m
            30 * 60 * 1000L,     // 30m
            60 * 60 * 1000L,     // 1h
            2 * 60 * 60 * 1000L, // 2h
            4 * 60 * 60 * 1000L, // 4h
            8 * 60 * 60 * 1000L, // 8h
            12 * 60 * 60 * 1000L,// 12h
            24 * 60 * 60 * 1000L // 24h
        )
    }

    // Hoisted PathEffect for dashed lines (Zero-Allocation)
    val dashEffect = remember { androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(10f, 10f), 0f) }

    // Label caches to avoid SimpleDateFormat and JNI paint-measurement overhead during scroll/pan.
    val labelCache = remember(chartLocale) { mutableMapOf<Long, String>() }
    val xLabelHalfWidthCache = remember(xTextPaint) { HashMap<String, Float>() }
    val xBoldLabelHalfWidthCache = remember(xTextPaint, graphFontBold) { HashMap<String, Float>() }
    val yAxisLabelCache = remember(axisTextPaint) { HashMap<Int, CachedYAxisLabel>() }
    val axisLabelBounds = remember { android.graphics.Rect() }
    val indicatorLabelBounds = remember { android.graphics.Rect() }

    // --- VIEWPORT STATE ---
    val now = System.currentTimeMillis()
    // The whole timeline's ends. From the bounds when the list is a window of
    // it, from the list when the list is all of it — "latest" must be the store's
    // newest reading either way, or back-to-now and the auto-scroll follow a
    // stale edge.
    val latestDataTimestamp = dataBounds?.latestMs ?: safeData.lastOrNull()?.timestamp ?: 0L
    val earliestDataTimestamp = dataBounds?.earliestMs ?: safeData.firstOrNull()?.timestamp ?: 0L
    val autoFollow = remember { ChartAutoFollowState() }
    val allowAutomaticFollow = autoFollow.observe(primarySensorId ?: primarySerial, latestDataTimestamp)
    // With bounds, the list's size is a matter of what is loaded and must not
    // count as a new series — but its first arrival must, since the effects
    // keyed on this wait for data before they centre the viewport.
    val dataSeriesSignature = remember(earliestDataTimestamp, latestDataTimestamp, dataBounds, safeData.size) {
        if (dataBounds != null) {
            "$earliestDataTimestamp:$latestDataTimestamp:${safeData.isEmpty()}"
        } else {
            "$earliestDataTimestamp:$latestDataTimestamp:${safeData.size}"
        }
    }
    val resolvedPredictionSeries = remember(predictionPoints, predictionSeries) {
        when {
            predictionSeries.isNotEmpty() -> predictionSeries
            predictionPoints.isNotEmpty() -> listOf(
                GlucosePredictionSeries(
                    kind = GlucosePredictionSeriesKind.CALIBRATED,
                    points = predictionPoints
                )
            )
            else -> emptyList()
        }
    }
    val hasPredictionOverlay = resolvedPredictionSeries.any { it.points.size >= 2 }
    val predictionEndTimestamp = resolvedPredictionSeries
        .maxOfOrNull { series -> series.points.lastOrNull()?.timestamp ?: Long.MIN_VALUE }
        ?.takeIf { it != Long.MIN_VALUE }
        ?: 0L
    val latestJournalTimelineTimestamp = remember(journalMarkers) {
        journalMarkers.maxOfOrNull { marker ->
            maxOf(marker.timestamp, marker.activeEndMillis ?: marker.timestamp)
        } ?: 0L
    }
    fun predictionLeadMillis(durationMillis: Long): Long {
        return (durationMillis * 0.18f).toLong()
            .coerceIn(15L * 60L * 1000L, 35L * 60L * 1000L)
    }

    var lastAutoScrolledTimestamp by rememberSaveable { mutableLongStateOf(0L) }
    // Jitter fix: Track the auto-scroll job to cancel it on user interaction
    var autoScrollJob by remember { mutableStateOf<Job?>(null) }

    // FIX: Single source of truth for duration, initialized from range but independent thereafter.
    // Held as MutableLongState (not delegated with `by` here) so pan/zoom mutations never
    // recompose InteractiveGlucoseChart's outer body.
    val visibleDurationState = rememberSaveable {
        mutableLongStateOf((selectedTimeRange?.hours?.toLong() ?: 3L) * 60L * 60L * 1000L)
    }
    fun liveEndTimeFor(latestTimestamp: Long, durationMillis: Long): Long {
        // Leave a small margin past the final sample of a completed sensor.
        if (previousSensor) return latestTimestamp + durationMillis / 20
        if (!hasPredictionOverlay || latestTimestamp <= 0L || predictionEndTimestamp <= latestTimestamp) {
            return maxOf(latestTimestamp, System.currentTimeMillis())
        }
        val predictionLead = minOf(
            predictionLeadMillis(durationMillis),
            predictionEndTimestamp - latestTimestamp
        )
        return latestTimestamp + predictionLead
    }

    fun liveCenterTimeFor(latestTimestamp: Long, durationMillis: Long): Long {
        return liveEndTimeFor(latestTimestamp, durationMillis) - (durationMillis / 2L)
    }

    fun livePreviewCenterTimeFor(latestTimestamp: Long, durationMillis: Long): Long {
        return previewCenterTimeForWindowEnd(liveEndTimeFor(latestTimestamp, durationMillis))
    }

    val preZoomDurationState = rememberSaveable { mutableLongStateOf(0L) } // For toggle zoom
    val centerTimeState = rememberSaveable {
        val duration = visibleDurationState.longValue
        mutableLongStateOf(
            if (previousSensor) liveCenterTimeFor(latestDataTimestamp, duration)
            else now - duration / 2L
        )
    }
    val stepBuckets = rememberHealthConnectSteps(healthConnectActivity, centerTimeState, visibleDurationState)
    val observedExercises = rememberHealthConnectExercises(healthConnectActivity)
    // Heart rate renders on its own fixed scale (never the glucose range) whenever enabled.
    val effectiveHeartRateView = heartRateView
    val heartRateBuckets = rememberHealthConnectHeartRate(effectiveHeartRateView.showsTooltip, centerTimeState, visibleDurationState)
    val latestHeartRate = rememberLatestHeartRate(effectiveHeartRateView.showsTooltip)
    val restingHeartRateSamples = rememberHealthConnectRestingHeartRate(restingHeartRateEnabled)
    val heartRateLineRuns = remember(heartRateBuckets, effectiveHeartRateView) {
        if (effectiveHeartRateView.draws) heartRateRuns(heartRateBuckets) else emptyList()
    }
    // Not a red: the glucose range colours use red for lows, and a resting heart rate is drawn
    // low in the plot. Tertiary is not a range colour (final review I2).
    val heartRateColor = androidx.compose.ui.graphics.lerp(
        MaterialTheme.colorScheme.tertiary, MaterialTheme.colorScheme.onSurface, 0.15f,
    )
    val ribbonResources = androidx.compose.ui.platform.LocalResources.current
    val ribbonExercises = remember(healthConnectActivity, observedExercises, healthConnectExerciseEntries, ribbonResources) {
        if (healthConnectActivity) {
            mergeRibbonExercises(
                observedExercises, healthConnectExerciseEntries,
                ribbonResources.getString(R.string.activity_ribbon_workout),
            ) { ribbonResources.getString(R.string.minutes_short_format, it) }
        } else {
            emptyList()
        }
    }
    // Provider-only sessions still deserve labels. Give them chart-local IDs,
    // separate from positive journal IDs, so they can use the same chip placement.
    val exerciseByChipId = remember(ribbonExercises) {
        ribbonExercises.mapIndexed { index, exercise ->
            (exercise.entryId ?: Long.MIN_VALUE + index) to exercise
        }.toMap()
    }
    fun ribbonIntensity(marker: JournalChartMarker): JournalIntensity? =
        exerciseByChipId[marker.entryId]?.loggedIntensity ?: marker.loggedActivityIntensity
    val activityIntervals = remember(journalMarkers, ribbonExercises) {
        journalMarkers.mapNotNull { marker ->
            marker.activityEnd?.let { ActivityRibbonInterval(marker.timestamp, it, ribbonIntensity(marker)) }
        } + ribbonExercises.filter { it.entryId == null }.map { ActivityRibbonInterval(it.start, it.end) }
    }
    val activityStepRuns = remember(stepBuckets, healthConnectActivity) {
        if (healthConnectActivity) stepRibbonRuns(stepBuckets) else emptyList()
    }
    val activityColor = journalTypeColor(JournalEntryType.ACTIVITY)
    val overlayJournalMarkers = remember(journalMarkers, exerciseByChipId, activityColor) {
        journalMarkers + exerciseByChipId.mapNotNull { (id, exercise) ->
            if (exercise.entryId != null) null
            else JournalChartMarker(
                entryId = id,
                timestamp = exercise.start,
                type = JournalEntryType.ACTIVITY,
                title = exercise.title,
                accentColor = activityColor.toArgb(),
                badgeText = "",
                detailText = exercise.title,
                activeEndMillis = exercise.end,
            )
        }
    }
    val activityTraceColor = androidx.compose.ui.graphics.lerp(
        activityColor, MaterialTheme.colorScheme.onSurface, 0.30f,
    )
    val previewCenterTimeState = rememberSaveable {
        mutableLongStateOf(livePreviewCenterTimeFor(latestDataTimestamp.takeIf { it > 0L } ?: now, visibleDurationState.longValue))
    }

    // Date picker state — rememberDatePickerState is instantiated only while showDatePicker is true.
    var showDatePicker by remember { mutableStateOf(false) }

    // Auto-scroll logic: Only jump if we are explicitly RESUMED (Active)
    val lifecycleOwner = LocalLifecycleOwner.current
    var isResumed by remember { mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }

    var isUserInteracting by remember { mutableStateOf(false) }
    val insulinStyle = InsulinChartStyleState.style
    // Each insulin keeps its layer, and the band one scale, whatever part of the journal is on
    // screen, so nothing moves up or down as the chart is panned or zoomed: the band's height
    // is a typical day's peak, and a day that peaks higher stands taller than the band.
    val insulinLayers = remember(journalMarkers) { insulinLayersOf(journalMarkers) }
    val insulinDoses = remember(journalMarkers, insulinLayers) { insulinDosesOf(journalMarkers, insulinLayers) }
    val insulinBandScale by produceState(0f, insulinDoses) {
        value = withContext(Dispatchers.Default) {
            InsulinActivityStack.scaleFor(InsulinActivityStack.typicalDailyPeak(insulinDoses))
        }
    }
    var lastInteractionTimestamp by rememberSaveable { mutableLongStateOf(0L) }
    var suppressDoubleTapUntil by rememberSaveable { mutableLongStateOf(0L) }

    // Limits
    val minDuration = 10L * 60 * 1000
    val maxDuration = remember(earliestDataTimestamp, latestDataTimestamp) {
        val fullSpan = (latestDataTimestamp - earliestDataTimestamp).coerceAtLeast(0L)
        maxOf(72L * 60L * 60L * 1000L, fullSpan + (2L * 60L * 60L * 1000L))
    }
    fun maxAllowedCenterTime(durationMillis: Long): Long {
        if (previousSensor) return latestDataTimestamp
        val journalAwareEnd = maxOf(System.currentTimeMillis(), latestDataTimestamp, latestJournalTimelineTimestamp)
        return if (hasPredictionOverlay && predictionEndTimestamp > journalAwareEnd) {
            predictionEndTimestamp - durationMillis / 2L
        } else {
            journalAwareEnd + (2L * 60L * 1000L)
        }
    }

    fun isViewportAtLiveEdge(durationMillis: Long): Boolean {
        val latestOrNow = latestDataTimestamp.takeIf { it > 0L } ?: System.currentTimeMillis()
        val viewportEnd = centerTimeState.longValue + durationMillis / 2L
        val liveEnd = liveEndTimeFor(latestOrNow, durationMillis)
        return abs(viewportEnd - liveEnd) <= 10L * 60L * 1000L
    }

    fun applyTimeRangeDuration(durationMillis: Long) {
        val keepLiveEdge = isViewportAtLiveEdge(visibleDurationState.longValue)
        val latestOrNow = latestDataTimestamp.takeIf { it > 0L } ?: System.currentTimeMillis()
        val targetCenter = if (keepLiveEdge) {
            liveCenterTimeFor(latestOrNow, durationMillis)
        } else {
            centerTimeState.longValue
        }.coerceAtMost(maxAllowedCenterTime(durationMillis))

        visibleDurationState.longValue = durationMillis
        centerTimeState.longValue = targetCenter
        previewCenterTimeState.longValue = if (keepLiveEdge) {
            previewCenterTimeForWindowEnd(targetCenter + durationMillis / 2L)
        } else {
            previewCenterTimeContainingViewport(
                previewCenterTime = previewCenterTimeState.longValue,
                viewportCenterTime = targetCenter,
                visibleDuration = durationMillis
            )
        }
    }

    var lastActiveTime by rememberSaveable { mutableLongStateOf(System.currentTimeMillis()) }
    val currentLatestDataTimestamp by rememberUpdatedState(latestDataTimestamp)
    val currentSelectedTimeRange by rememberUpdatedState(selectedTimeRange)
    val currentResetToLatestOnResume by rememberUpdatedState(resetToLatestOnResume)
    val currentLiveCenter by rememberUpdatedState<(Long, Long) -> Long> { timestamp, duration ->
        liveCenterTimeFor(timestamp, duration)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isResumed = true
                val currentTime = System.currentTimeMillis()
                if (currentResetToLatestOnResume && currentTime - lastActiveTime > 5 * 60 * 1000L) {
                    val newDur = (currentSelectedTimeRange?.hours?.toLong() ?: 3L) * 60 * 60 * 1000
                    visibleDurationState.longValue = newDur
                    val latestTimestamp = currentLatestDataTimestamp
                    val targetCenter = if (latestTimestamp > 0L) {
                        liveCenterTimeFor(latestTimestamp, newDur)
                    } else {
                        currentTime - newDur / 2
                    }
                    centerTimeState.longValue = targetCenter
                    previewCenterTimeState.longValue = previewCenterTimeForWindowEnd(targetCenter + newDur / 2L)
                    lastAutoScrolledTimestamp = 0L
                }
            } else if (event == Lifecycle.Event.ON_PAUSE) {
                isResumed = false
                lastActiveTime = System.currentTimeMillis()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // React to parent range state only when it represents a new range button choice.
    // Range changes alter the visible duration inside the current frame; tapping the
    // already-active range button is the explicit "back to now" action.
    var lastAppliedRangeName by rememberSaveable { mutableStateOf(selectedTimeRange?.name) }

    LaunchedEffect(selectedTimeRange) {
        if (selectedTimeRange != null && selectedTimeRange.name != lastAppliedRangeName) {
            lastAppliedRangeName = selectedTimeRange.name
            val target = selectedTimeRange.hours * 60 * 60 * 1000L
            applyTimeRangeDuration(target)
        }
    }

    LaunchedEffect(dataSeriesSignature) {
        if (safeData.isEmpty() || latestDataTimestamp <= 0L) {
            return@LaunchedEffect
        }

        if (lastAutoScrolledTimestamp == 0L || (previousSensor && lastAutoScrolledTimestamp != latestDataTimestamp)) {
            val dur = visibleDurationState.longValue
            val targetCenter = liveCenterTimeFor(latestDataTimestamp, dur)
            centerTimeState.longValue = targetCenter
            previewCenterTimeState.longValue = previewCenterTimeForWindowEnd(targetCenter + dur / 2L)
            lastAutoScrolledTimestamp = latestDataTimestamp
        }
    }

    LaunchedEffect(predictionEndTimestamp, latestDataTimestamp, allowAutomaticFollow, hasPredictionOverlay) {
        snapshotFlow { visibleDurationState.longValue }.collect { dur ->
            if (!allowAutomaticFollow || safeData.isEmpty() || latestDataTimestamp <= 0L || !hasPredictionOverlay || isUserInteracting) {
                return@collect
            }
            val currentEnd = centerTimeState.longValue + dur / 2
            if (abs(currentEnd - latestDataTimestamp) < 75L * 60L * 1000L) {
                val targetCenter = liveCenterTimeFor(latestDataTimestamp, dur)
                val nextCenter = maxOf(centerTimeState.longValue, targetCenter)
                centerTimeState.longValue = nextCenter
                previewCenterTimeState.longValue = previewCenterTimeForWindowEnd(nextCenter + dur / 2L)
            }
        }
    }

    LaunchedEffect(previewWindowMode, latestDataTimestamp, predictionEndTimestamp) {
        if (previewWindowMode == PREVIEW_WINDOW_MODE_NEVER) return@LaunchedEffect
        snapshotFlow {
            Triple(centerTimeState.longValue, visibleDurationState.longValue, isUserInteracting)
        }.collect { (ct, dur, interacting) ->
            val viewportEnd = ct + dur / 2L
            val liveEnd = liveEndTimeFor(latestDataTimestamp.takeIf { it > 0L } ?: System.currentTimeMillis(), dur)
            val isLiveViewport = !interacting && abs(viewportEnd - liveEnd) <= 10L * 60L * 1000L

            previewCenterTimeState.longValue = if (isLiveViewport) {
                previewCenterTimeForWindowEnd(liveEnd)
            } else {
                previewCenterTimeContainingViewport(
                    previewCenterTime = previewCenterTimeState.longValue,
                    viewportCenterTime = ct,
                    visibleDuration = dur
                )
            }
        }
    }

    LaunchedEffect(latestDataTimestamp, isResumed, isUserInteracting, autoScrollJob, lastInteractionTimestamp, allowAutomaticFollow) {
        if (!allowAutomaticFollow) return@LaunchedEffect
        if (latestDataTimestamp > lastAutoScrolledTimestamp) {
            val dur = visibleDurationState.longValue
            val currentEnd = centerTimeState.longValue + dur / 2
            val dist = kotlin.math.abs(lastAutoScrolledTimestamp - currentEnd)
            val isMonitoring = lastAutoScrolledTimestamp == 0L || dist < 60 * 60 * 1000

            if (!isResumed) {
                if (isMonitoring) {
                    val targetCenter = liveCenterTimeFor(latestDataTimestamp, dur)
                    val nextCenter = maxOf(centerTimeState.longValue, targetCenter)
                    centerTimeState.longValue = nextCenter
                    previewCenterTimeState.longValue = previewCenterTimeForWindowEnd(nextCenter + dur / 2L)
                }
                lastAutoScrolledTimestamp = latestDataTimestamp
                return@LaunchedEffect
            }
            if (isUserInteracting || autoScrollJob != null || System.currentTimeMillis() - lastInteractionTimestamp < 1200L) {
                return@LaunchedEffect
            }

            // Keep monitoring users on live data, but preserve viewport when they were browsing history.
            if (isMonitoring) {
                val targetCenter = liveCenterTimeFor(latestDataTimestamp, dur)
                val nextCenter = maxOf(centerTimeState.longValue, targetCenter)
                centerTimeState.longValue = nextCenter
                previewCenterTimeState.longValue = previewCenterTimeForWindowEnd(nextCenter + dur / 2L)
            }
            lastAutoScrolledTimestamp = latestDataTimestamp
        }
    }

    // Heartbeat: while the chart is visible, keep the live edge anchored to real time
    // even when no new sample arrives. Without this the viewport silently drifts behind
    // System.currentTimeMillis() (especially with the prediction overlay, whose liveEnd
    // is anchored to latestDataTimestamp + lead, not to wall-clock time).
    // Only advances when the user appears to be monitoring; history browsing and active
    // gestures are preserved. Intentionally lightweight (30s tick).
    LaunchedEffect(isResumed, previousSensor) {
        if (!isResumed || previousSensor) return@LaunchedEffect
        while (true) {
            kotlinx.coroutines.delay(30_000L)
            if (!autoFollow.canFollow(currentLatestDataTimestamp) || isUserInteracting || autoScrollJob != null) continue
            if (System.currentTimeMillis() - lastInteractionTimestamp < 1200L) continue

            val dur = visibleDurationState.longValue
            val currentEnd = centerTimeState.longValue + dur / 2
            val dist = kotlin.math.abs(lastAutoScrolledTimestamp - currentEnd)
            val isMonitoring = lastAutoScrolledTimestamp == 0L || dist < 60 * 60 * 1000L
            if (!isMonitoring) continue

            val targetCenter = currentLiveCenter(currentLatestDataTimestamp, dur)
            // Only advance forward, never rewind (avoids fighting other effects).
            if (targetCenter > centerTimeState.longValue) {
                val nextCenter = maxOf(centerTimeState.longValue, targetCenter)
                centerTimeState.longValue = nextCenter
                previewCenterTimeState.longValue = previewCenterTimeForWindowEnd(nextCenter + dur / 2L)
            }
        }
    }

    // --- Y-AXIS STATE (Manual Scaling) ---
    val rangeThresholds = remember(isMmol, targetLow, targetHigh, veryLowThreshold, veryHighThreshold) {
        chartRangeThresholds(
            isMmol = isMmol,
            targetLow = targetLow,
            targetHigh = targetHigh,
            veryLowThreshold = veryLowThreshold,
            veryHighThreshold = veryHighThreshold
        )
    }
    val fallbackMin = 0f
    val fallbackMax = if (isMmol) 13f else 234f
    val graphRangeDefaults = resolveGraphRangeDefaults(
        requestedLow = graphLow,
        requestedHigh = graphHigh,
        fallbackLow = fallbackMin,
        fallbackHigh = fallbackMax
    )
    val minYAxisSpan = if (isMmol) 6f else 108f

    fun predictionBand(series: GlucosePredictionSeries): tk.glucodata.chart.PredictionBand {
        val first = series.points.first()
        val isRawLane = series.kind == GlucosePredictionSeriesKind.RAW ||
            (series.kind == GlucosePredictionSeriesKind.CALIBRATED && (renderViewMode == 1 || renderViewMode == 3))
        val sourceLane = series.kind == GlucosePredictionSeriesKind.AUTO &&
            (hasCalibration || renderViewMode == 3)
        val interval = if (uncertaintyRibbonEnabled) chartModel.primary
            ?.uncertaintyAt(first.timestamp, isRawLane, sourceLane) else null
        return tk.glucodata.chart.PredictionBand(first.value, first.confidence, interval, first.timestamp)
    }

    // Manual scaling establishes the baseline; visible outliers may temporarily expand it.
    val baselineYMinState = rememberSaveable { mutableFloatStateOf(graphRangeDefaults.first) }
    val baselineYMaxState = rememberSaveable { mutableFloatStateOf(graphRangeDefaults.second) }
    val isYAxisAdjustingState = remember { mutableStateOf(false) }

    LaunchedEffect(graphRangeDefaults) {
        baselineYMinState.floatValue = graphRangeDefaults.first
        baselineYMaxState.floatValue = graphRangeDefaults.second
    }

    val automaticYRangeState = remember(
        resolution,
        resolvedPredictionSeries,
        peerPredictionSeries,
        renderViewMode,
        hasCalibration,
        hideInitialWhenCalibrated,
        uncertaintyRibbonEnabled,
        isMmol
    ) {
        derivedStateOf {
            val baseMin = baselineYMinState.floatValue
            val baseMax = baselineYMaxState.floatValue
            if (isYAxisAdjustingState.value) {
                ChartYRange(min = baseMin, max = baseMax)
            } else {
                val ct = centerTimeState.longValue
                val dur = visibleDurationState.longValue
                val viewportStart = ct - dur / 2L
                val viewportEnd = ct + dur / 2L
                var visibleMin = Float.POSITIVE_INFINITY
                var visibleMax = Float.NEGATIVE_INFINITY

                fun include(value: Float) {
                    if (value.isFinite() && value > 0.1f) {
                        if (value < visibleMin) visibleMin = value
                        if (value > visibleMax) visibleMax = value
                    }
                }

                val (modelMin, modelMax) = chartModel.visibleValueRange(viewportStart, viewportEnd, uncertaintyRibbonEnabled)
                modelMin?.let(::include)
                modelMax?.let(::include)

                fun includePredictions(series: List<GlucosePredictionSeries>, drawBands: Boolean = true) {
                    for (sIdx in series.indices) {
                        val prediction = series[sIdx]
                        if (prediction.points.isEmpty()) continue
                        val band = predictionBand(prediction)
                        val main = prediction.kind == GlucosePredictionSeriesKind.CALIBRATED ||
                            (prediction.kind == GlucosePredictionSeriesKind.RAW && (renderViewMode == 1 || renderViewMode == 3)) ||
                            (prediction.kind == GlucosePredictionSeriesKind.AUTO && (renderViewMode == 0 || renderViewMode == 2))
                        val pts = prediction.points
                        for (pIdx in pts.indices) {
                            val point = pts[pIdx]
                            if (point.timestamp in viewportStart..viewportEnd) {
                                include(point.value)
                                if (drawBands && (main || band.isAnchored)) {
                                    val bounds = band.bounds(point.value, point.confidence, isMmol)
                                    include(bounds.lower); include(bounds.upper)
                                }
                            }
                        }
                    }
                }
                includePredictions(resolvedPredictionSeries)
                for (pIdx in peerChartSeries.indices) {
                    val peer = peerChartSeries[pIdx]
                    peerPredictionSeries[peer.sensorId]?.let { includePredictions(it, drawBands = false) }
                }

                autoExpandedChartYRange(
                    baselineMin = baseMin,
                    baselineMax = baseMax,
                    visibleMin = visibleMin.takeIf { it.isFinite() },
                    visibleMax = visibleMax.takeIf { it.isFinite() },
                    isMmol = isMmol
                )
            }
        }
    }

    val displayYMinState = rememberChartSpringState(
        targetProvider = { automaticYRangeState.value.min },
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessLow,
        snapImmediatelyProvider = { isYAxisAdjustingState.value },
    )
    val displayYMaxState = rememberChartSpringState(
        targetProvider = { automaticYRangeState.value.max },
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessLow,
        snapImmediatelyProvider = { isYAxisAdjustingState.value },
    )
    fun readRenderedYMin(): Float = if (isYAxisAdjustingState.value) baselineYMinState.floatValue else displayYMinState.value
    fun readRenderedYMax(): Float = if (isYAxisAdjustingState.value) baselineYMaxState.floatValue else displayYMaxState.value

    // Smooth zoom animation (same spring physics as animateFloatAsState, advancing continuously
    // across 120Hz/240Hz pinch/drag updates without resetting velocity or startTimeNanos).
    val animatedVisibleDurationState = rememberChartSpringState(
        targetProvider = { visibleDurationState.longValue.toFloat() },
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMedium,
    )

    // Record the main value for the minutes actually on screen.
    //
    // Keyed on the viewport rather than on the data, and gated on the chart being
    // resumed, because the record's claim is "this was presented" — see
    // PresentedMinuteRecorder for why a query, a prefetch or a point held
    // off-screen does not count. The settle delay is what separates a stretch the
    // user stopped to read from one a fling swept past.
    val presentedRecorderRepository = remember(context) { tk.glucodata.data.HistoryRepository(context) }
    val resolutionCurrent = renderedInputs.sameAs(resolutionInputs) && resolutionInputs.isCoherent()
    LaunchedEffect(
        isResumed,
        renderViewMode,
        chartModel,
        resolutionCurrent,
        // Separately from the model: a change that redraws nothing leaves an
        // equal model, and a write under the old revision is refused.
        renderedInputs.calibrationRevision,
        renderedInputs.selectionRevision,
        previousSensor,
    ) {
        // Browsing a previous sensor cannot claim or replace a main display minute.
        if (previousSensor) return@LaunchedEffect
        if (!isResumed || renderData.isEmpty()) return@LaunchedEffect
        if (!resolutionCurrent) return@LaunchedEffect
        snapshotFlow { centerTimeState.longValue to visibleDurationState.longValue }.collectLatest { (ct, dur) ->
            kotlinx.coroutines.delay(PresentedMinuteRecorder.SETTLE_MS)

            val viewportStart = ct - dur / 2L
            val viewportEnd = ct + dur / 2L
            val nowMs = System.currentTimeMillis()
            // A minute inside its grace window can still change, so let it be
            // resubmitted; the database decides whether the revision lands.
            PresentedMinuteRecorder.releaseUnsealed(
                nowMs - tk.glucodata.data.ReadingDisplay.sealGraceMs()
            )

            val visible = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                chartModel.presentedMainValues(viewportStart, viewportEnd).map { p ->
                    tk.glucodata.data.HistoryRepository.PresentedMinute(
                        minuteMs = p.minuteMs,
                        displayMgdl = if (renderedInputs.isMmol) GlucoseFormatter.mmolToMg(p.value) else p.value,
                        sensorSerial = p.sensorId,
                        viewMode = p.viewMode,
                        previousMainMinuteMs = p.previousMainMinuteMs,
                    )
                }
            }
            PresentedMinuteRecorder.recordVisible(
                presentedRecorderRepository, visible, renderedInputs
            )
        }
    }

    // --- INTERACTION STATE ---
    var selectedPoint by remember { mutableStateOf<GlucosePoint?>(null) }
    var selectedRestingHeartRate by remember { mutableStateOf<HeartRateSample?>(null) }
    var isScrubbing by remember { mutableStateOf(false) } // Touching the line?
    var lastScrubHapticTimestamp by remember { mutableLongStateOf(Long.MIN_VALUE) }
    var isActiveInsulinExpanded by rememberSaveable { mutableStateOf(false) }
    var pendingTimelineTapJob by remember { mutableStateOf<Job?>(null) }

    fun cancelPendingTimelineTap() {
        pendingTimelineTapJob?.cancel()
        pendingTimelineTapJob = null
    }


    // Auto-dismiss selection if off-screen (User Request)
    LaunchedEffect(Unit) {
        snapshotFlow {
            Triple(centerTimeState.longValue, visibleDurationState.longValue, selectedPoint)
        }.collect { (ct, dur, sel) ->
            sel?.let { p ->
                val start = ct - dur / 2
                val end = ct + dur / 2
                // Allow a small buffer so it doesn't flicker on edge
                if (p.timestamp < start || p.timestamp > end) {
                    selectedPoint = null
                }
            }
        }
    }
    LaunchedEffect(restingHeartRateEnabled) {
        if (!restingHeartRateEnabled) selectedRestingHeartRate = null
    }
    LaunchedEffect(restingHeartRateSamples) {
        val selected = selectedRestingHeartRate ?: return@LaunchedEffect
        selectedRestingHeartRate = restingHeartRateSamples.firstOrNull { it.time == selected.time }
    }
    LaunchedEffect(Unit) {
        snapshotFlow {
            Triple(centerTimeState.longValue, visibleDurationState.longValue, selectedRestingHeartRate)
        }.collect { (ct, dur, sel) ->
            sel?.let { s ->
                val start = ct - dur / 2
                val end = ct + dur / 2
                if (s.time < start || s.time > end) {
                    selectedRestingHeartRate = null
                }
            }
        }
    }

    // Physics / Animation
    val coroutineScope = rememberCoroutineScope()
    val velocityTracker = remember { VelocityTracker() }
    val inertiaAnim = remember { Animatable(0f) }

    fun cancelAutoScroll() {
        autoScrollJob?.cancel()
        autoScrollJob = null
    }

    fun startAutoScrollTo(targetTime: Long) {
        cancelAutoScroll()
        val maxScroll = 12 * 60 * 60 * 1000L
        val job = coroutineScope.launch {
            val diff = targetTime - centerTimeState.longValue
            var startScroll = centerTimeState.longValue
            if (abs(diff) > maxScroll) {
                startScroll = targetTime - (if (diff > 0) maxScroll else -maxScroll)
                centerTimeState.longValue = startScroll
            }
            animateChartTime(startScroll, targetTime) { centerTimeState.longValue = it }
        }
        autoScrollJob = job
        job.invokeOnCompletion {
            if (autoScrollJob === job) {
                autoScrollJob = null
            }
        }
    }

//    fun performSubtleTick(isFrequent: Boolean = false) {
//        val feedbackType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
//            if (isFrequent) HapticFeedbackConstants.SEGMENT_FREQUENT_TICK else HapticFeedbackConstants.CLOCK_TICK
//        } else {
//            if (isFrequent) HapticFeedbackConstants.NO_HAPTICS else HapticFeedbackConstants.KEYBOARD_TAP
//        }
//        view.performHapticFeedback(feedbackType)
//    }

    fun performSubtleTick(isFrequent: Boolean = false) {
        val now = System.currentTimeMillis()

        // --- SAFEGUARD: DYNAMIC RATE LIMITING ---
        // High-End: 15ms gap (allows ~60 ticks/sec). Feels like "texture".
        // Low-End: 70ms gap (allows ~14 ticks/sec). Ensures motor stops spinning between ticks.
        val minGap = if (hasCrispHaptics) 15L else 70L

        if (now - lastHapticExecutionTime < minGap) {
            return // Skip this tick to save the user's sanity
        }

        lastHapticExecutionTime = now

        // --- EXECUTION ---
        if (hasCrispHaptics && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                // High-End Path: Variable amplitude
                val amplitude = if (isFrequent) 0.2f else 0.5f
                vibrator?.vibrate(
                    VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, amplitude)
                        .compose()
                )
            } catch (e: Exception) {
                // Fallback safe
            }
        } else {
            // Low-End Path: Standard View Haptics
            // We use KEYBOARD_TAP or VIRTUAL_KEY as they are usually shorter than CLOCK_TICK
            // on older Android versions.
            val feedbackConstant = if (isFrequent) {
                // On old phones, TEXT_HANDLE_MOVE is often the quietest standard constant
                HapticFeedbackConstants.TEXT_HANDLE_MOVE
            } else {
                HapticFeedbackConstants.KEYBOARD_TAP
            }
            view.performHapticFeedback(feedbackConstant)
        }
    }

    fun markProgrammaticViewportChange(now: Long = System.currentTimeMillis()) {
        lastInteractionTimestamp = now
        suppressDoubleTapUntil = now + 450L
    }

    // Zooms in on a stretch of time, for a pile of journal chips too crowded to spread apart at
    // the current zoom: closer in, its chips have room.
    fun zoomChartOnto(startMillis: Long, endMillis: Long) {
        val duration = ((endMillis - startMillis) * 3L)
            .coerceIn(minDuration, (visibleDurationState.longValue / 2L).coerceAtLeast(minDuration))
        val center = ((startMillis + endMillis) / 2L).coerceAtMost(maxAllowedCenterTime(duration))
        preZoomDurationState.longValue = 0L
        visibleDurationState.longValue = duration
        centerTimeState.longValue = center
        previewCenterTimeState.longValue = previewCenterTimeContainingViewport(
            previewCenterTime = previewCenterTimeState.longValue,
            viewportCenterTime = center,
            visibleDuration = duration
        )
        markProgrammaticViewportChange()
    }

    // --- DATA CAPTURE FOR GESTURES ---
    // Use rememberUpdatedState to ensure the running gesture coroutine always sees the latest data
    val currentSafeData by rememberUpdatedState(safeData)
    val currentInteractionData by rememberUpdatedState(interactionData)
    val currentViewMode by rememberUpdatedState(renderViewMode)
    val currentChartModel by rememberUpdatedState(chartModel)
    val currentHasPredictionOverlay by rememberUpdatedState(hasPredictionOverlay)
    val currentMaxDuration by rememberUpdatedState(maxDuration)
    val currentMinYAxisSpan by rememberUpdatedState(minYAxisSpan)
    val currentOnDismissJournalAction by rememberUpdatedState(onDismissJournalAction)
    val currentOnTimelineTap by rememberUpdatedState(onTimelineTap)
    val currentJournalActionAnchor by rememberUpdatedState(journalActionAnchor)
    val currentMaxAllowedCenterForDuration by rememberUpdatedState<(Long) -> Long> { dur ->
        maxAllowedCenterTime(dur)
    }
    val currentPreviewRevealReader by rememberUpdatedState<() -> Float> {
        readPreviewRevealProgress()
    }
    val currentUnderlayBottomPxReader by rememberUpdatedState<() -> Float> {
        readChartUnderlayBottomPx()
    }
    val currentPreviewReservedPxReader by rememberUpdatedState<() -> Float> {
        readPreviewWindowReservedPx()
    }
    val currentPlotBottomGapPxReader by rememberUpdatedState<() -> Float> {
        readChartPlotBottomGapPx()
    }

    fun panViewportByPixels(deltaX: Float, widthPx: Float) {
        if (!deltaX.isFinite() || widthPx <= 0f) return
        val dur = visibleDurationState.longValue
        val timePerPixel = dur.toFloat() / widthPx
        val timeDelta = -(deltaX * timePerPixel).toLong()
        centerTimeState.longValue = (centerTimeState.longValue + timeDelta)
            .coerceAtMost(currentMaxAllowedCenterForDuration(dur))
    }

    // --- DATA HELPER (Fixed Interpolation) ---
    fun getPointAt(timeAtTapRaw: Double): GlucosePoint? {
        val data = currentInteractionData
        val minuteInMillis = 60000.0
        val snappedTime = (kotlin.math.round(timeAtTapRaw / minuteInMillis) * minuteInMillis).toLong()

        // Manual Binary Search (Zero-Allocation)
        var low = 0
        var high = data.size - 1
        var idx = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val midVal = data[mid].timestamp
            if (midVal < snappedTime) low = mid + 1
            else if (midVal > snappedTime) high = mid - 1
            else { idx = mid; break }
        }
        
        if (idx >= 0) return data[idx]

        // Find closest neighbor
        val insPoint = low

        if (insPoint >= data.size) return data.lastOrNull()
        if (insPoint <= 0) return data.firstOrNull()

        val p1 = data[insPoint - 1]
        val p2 = data[insPoint]
        return if (kotlin.math.abs(p1.timestamp - snappedTime) < kotlin.math.abs(p2.timestamp - snappedTime)) p1 else p2
    }

    fun getSourcePointAt(timestamp: Long): GlucosePoint? {
        val data = currentSafeData
        if (data.isEmpty()) return null
        var low = 0
        var high = data.size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val midTime = data[mid].timestamp
            if (midTime < timestamp) {
                low = mid + 1
            } else if (midTime > timestamp) {
                high = mid - 1
            } else {
                return data[mid]
            }
        }
        val insertionPoint = low
        if (insertionPoint >= data.size) return data.lastOrNull()
        if (insertionPoint <= 0) return data.firstOrNull()
        val before = data[insertionPoint - 1]
        val after = data[insertionPoint]
        return if (kotlin.math.abs(before.timestamp - timestamp) <= kotlin.math.abs(after.timestamp - timestamp)) {
            before
        } else {
            after
        }
    }

    // Cheap and unconditional: the owner of the data sizes what it loads by this.
    LaunchedEffect(onVisibleRangeChanged) {
        val callback = onVisibleRangeChanged ?: return@LaunchedEffect
        snapshotFlow { centerTimeState.longValue to visibleDurationState.longValue }.collect { (ct, dur) ->
            callback(ct - dur / 2, ct + dur / 2)
        }
    }

    ObserveChartViewportSnapshot(
        onViewportSnapshotChanged = onViewportSnapshotChanged,
        resolutionKey = resolution,
        centerTimeState = centerTimeState,
        visibleDurationState = visibleDurationState,
        selectedPointProvider = { selectedPoint },
        sourcePointAt = ::getSourcePointAt,
    )

    fun performScrubHaptic(point: GlucosePoint?) {
        if (point == null) return
        if (point.timestamp != lastScrubHapticTimestamp) {
            performSubtleTick(isFrequent = true)
            lastScrubHapticTimestamp = point.timestamp
        }
    }

    val activeJournalMarkerPointers = remember { mutableSetOf<PointerId>() }
    // A chip in the overlap group spread open by a tap; any touch on the chart outside the
    // chips settles it back.
    var expandedJournalChipId by remember { mutableStateOf<Long?>(null) }

    // Where the gesture surface sits on screen, to hand the held finger to the journal menu.
    // Stored in a plain holder (not mutableStateOf) because neither field is read during composition.
    val surfaceRef = remember { ChartSurfaceRef() }
    val brushCache = remember { ChartTraceBrushCache() }
    val laneIdentity = remember(primaryPickedColor, primaryIdentityColor, hasLivePeers) {
        primaryPickedColor ?: primaryIdentityColor.takeIf { hasLivePeers }
    }
    val rawLaneColor = remember(laneIdentity, secondaryColor, tertiaryColor, hasCalibration, renderViewMode) {
        val tertiary = hasCalibration && renderViewMode == 2
        val grey = if (tertiary) tertiaryColor else secondaryColor
        if (laneIdentity == null) grey else androidx.compose.ui.graphics.lerp(
            grey,
            laneIdentity,
            tk.glucodata.SensorVisuals.LANE_IDENTITY_TINT,
        ).copy(alpha = if (tertiary) 0.4f else 0.62f)
    }
    val autoLaneColor = remember(laneIdentity, secondaryColor, tertiaryColor, hasCalibration, renderViewMode) {
        val tertiary = hasCalibration && renderViewMode == 3
        val grey = if (tertiary) tertiaryColor else secondaryColor
        if (laneIdentity == null) grey else androidx.compose.ui.graphics.lerp(
            grey,
            laneIdentity,
            tk.glucodata.SensorVisuals.LANE_IDENTITY_TINT,
        ).copy(alpha = if (tertiary) 0.4f else 0.62f)
    }
    val demotedColor = remember(resolution, primaryIdentityColor, peerNeutralBase) {
        androidx.compose.ui.graphics.lerp(
            Color(chartModel.primary?.colorArgb ?: primaryIdentityColor.toArgb()),
            peerNeutralBase,
            0.46f
        ).copy(alpha = 0.44f)
    }
    val journalActionIndicatorAnim = remember { Animatable(0f) }
    LaunchedEffect(journalActionTimestamp, selectedPoint) {
        val target = if (journalActionTimestamp != null && selectedPoint == null) 1f else 0f
        journalActionIndicatorAnim.animateTo(
            targetValue = target,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioLowBouncy,
                stiffness = Spring.StiffnessLow
            )
        )
    }
    val currentRestingHeartRateEnabled by rememberUpdatedState(restingHeartRateEnabled)
    val currentRestingHeartRateSamples by rememberUpdatedState(restingHeartRateSamples)
    val currentEffectiveHeartRateView by rememberUpdatedState(effectiveHeartRateView)
    Layout(
        modifier = Modifier.fillMaxSize(),
        content = {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .testTag(GLUCOSE_CHART_PLOT_TAG)
                .onGloballyPositioned {
                    surfaceRef.coordinates = it
                    surfaceRef.onScreen = it.positionOnScreen()
                }
                .pointerInput(Unit) {
                    // Manual Gesture Handler for:
                    // 1. Pan / Inertia
                    // 2. Pinch Zoom
                    // 3. One-Finger Zoom (Double-Tap + Drag)
                    // 4. Tap to Select

                    var lastGestureWasTap = false
                    var lastTapTime = 0L
                    var lastTapPos = Offset.Zero

                    awaitEachGesture {
                        var dismissedJournalActionForGesture = false
                        fun dismissJournalActionIfNeeded() {
                            if (!dismissedJournalActionForGesture) {
                                currentOnDismissJournalAction?.invoke()
                                dismissedJournalActionForGesture = true
                            }
                        }
                        isUserInteracting = true
                        isYAxisAdjustingState.value = false
                        try {
                            // FIX: Use requireUnconsumed = true (default) to respect z-order.
                            // This prevents the chart from hijacking touches meant for the floating buttons.
                            val down = awaitFirstDown()
                            val startedOnJournalMarker = down.id in activeJournalMarkerPointers
                            if (!startedOnJournalMarker) expandedJournalChipId = null
                            val gestureStartTime = System.currentTimeMillis()
                            lastInteractionTimestamp = gestureStartTime
                            cancelAutoScroll()
                            val previewIsVisible = currentPreviewRevealReader() > 0.02f
                            val previewHorizontalPaddingPx = PreviewWindowOuterPadding.toPx()
                            val previewVerticalPaddingPx = PreviewWindowOuterPadding.toPx()
                            val previewHeightPx = PreviewWindowHeight.toPx()
                            val previewTop =
                                size.height.toFloat() - previewVerticalPaddingPx - previewHeightPx
                            val previewBottom = size.height.toFloat() - previewVerticalPaddingPx
                            val previewLeft = previewHorizontalPaddingPx
                            val previewRight =
                                size.width.toFloat() - previewHorizontalPaddingPx
                            val isPreviewTouch = previewIsVisible &&
                                down.position.x in previewLeft..previewRight &&
                                down.position.y in previewTop..previewBottom
                            if (isPreviewTouch) {
                                dismissJournalActionIfNeeded()
                                val previewSafeWidth =
                                    (previewRight - previewLeft).coerceAtLeast(1f)
                                val previewDuration = PREVIEW_WINDOW_DURATION_MS
                                val previewHalfDuration = previewDuration / 2
                                val gestureStartCenter = centerTimeState.longValue
                                val gestureStartPreviewCenter = previewCenterTimeState.longValue
                                val gesturePreviewStart = gestureStartPreviewCenter - previewHalfDuration
                                val downLocalX =
                                    (down.position.x - previewLeft).coerceIn(0f, previewSafeWidth)

                                fun adjustedPreviewCenter(
                                    targetCenter: Long,
                                    basePreviewCenter: Long
                                ): Long {
                                    val dur = visibleDurationState.longValue
                                    if (dur >= previewDuration) {
                                        return targetCenter
                                    }

                                    val basePreviewStart = basePreviewCenter - previewHalfDuration
                                    val basePreviewEnd = basePreviewCenter + previewHalfDuration
                                    val targetStart = targetCenter - dur / 2
                                    val targetEnd = targetCenter + dur / 2
                                    return when {
                                        targetStart < basePreviewStart -> targetStart + previewHalfDuration
                                        targetEnd > basePreviewEnd -> targetEnd - previewHalfDuration
                                        else -> basePreviewCenter
                                    }
                                }

                                fun updatePreviewViewport(localX: Float) {
                                    val fraction = (localX / previewSafeWidth).coerceIn(0f, 1f)
                                    val targetCenter =
                                        (gesturePreviewStart + (previewDuration * fraction)).toLong()
                                    val maxAllowed = currentMaxAllowedCenterForDuration(visibleDurationState.longValue)
                                    val clamped = targetCenter.coerceAtMost(maxAllowed)
                                    centerTimeState.longValue = clamped
                                    previewCenterTimeState.longValue = adjustedPreviewCenter(
                                        clamped,
                                        gestureStartPreviewCenter
                                    ).coerceAtMost(maxAllowed)
                                }

                                val currentDur = visibleDurationState.longValue
                                val windowStartTime = gestureStartCenter - currentDur / 2
                                val windowEndTime = gestureStartCenter + currentDur / 2
                                val windowLeft =
                                    (((windowStartTime - gesturePreviewStart).toFloat() / previewDuration.toFloat()) * previewSafeWidth)
                                        .coerceIn(0f, previewSafeWidth)
                                val windowRight =
                                    (((windowEndTime - gesturePreviewStart).toFloat() / previewDuration.toFloat()) * previewSafeWidth)
                                        .coerceIn(0f, previewSafeWidth)
                                val minimumWindowWidthPx = 12.dp.toPx()
                                val effectiveWindowRight = maxOf(windowRight, windowLeft + minimumWindowWidthPx)
                                val draggingWindow = downLocalX in windowLeft..effectiveWindowRight

                                down.consume()
                                markProgrammaticViewportChange()
                                performSubtleTick(isFrequent = true)

                                if (!draggingWindow) {
                                    updatePreviewViewport(downLocalX)
                                }

                                while (true) {
                                    val previewEvent = awaitPointerEvent()
                                    val previewChange = previewEvent.changes.firstOrNull() ?: break
                                    if (!previewChange.pressed) break
                                    val localX =
                                        (previewChange.position.x - previewLeft).coerceIn(
                                            0f,
                                            previewSafeWidth
                                        )
                                    if (draggingWindow) {
                                        val totalDeltaX = localX - downLocalX
                                        val totalDeltaMs =
                                            ((totalDeltaX / previewSafeWidth) * previewDuration.toFloat()).toLong()
                                        val maxAllowed = currentMaxAllowedCenterForDuration(visibleDurationState.longValue)
                                        val clamped = (gestureStartCenter + totalDeltaMs).coerceAtMost(maxAllowed)
                                        centerTimeState.longValue = clamped
                                        previewCenterTimeState.longValue = adjustedPreviewCenter(
                                            clamped,
                                            gestureStartPreviewCenter
                                        ).coerceAtMost(maxAllowed)
                                    } else {
                                        updatePreviewViewport(localX)
                                    }
                                    previewEvent.changes.forEach { it.consume() }
                                }
                                return@awaitEachGesture
                            }
                            if (isAdjustingScrubLabel) {
                                down.consume()
                                while (true) {
                                    val holdEvent = awaitPointerEvent()
                                    holdEvent.changes.forEach { it.consume() }
                                    if (holdEvent.changes.any { it.changedToUp() }) break
                                }
                                return@awaitEachGesture
                            }

                            // STRICT DOUBLE TAP DETECTION
                            // Only trigger if:
                            // 1. Previous gesture was a tap (not a scroll)
                            // 2. Short duration since then (<300ms)
                            // 3. Close spatial proximity (<100px)
                            val isDoubleTapStart = !startedOnJournalMarker &&
                                    gestureStartTime >= suppressDoubleTapUntil &&
                                    lastGestureWasTap &&
                                    (gestureStartTime - lastTapTime < 300) &&
                                    (down.position - lastTapPos).getDistance() < 100.dp.toPx()

                            if (isDoubleTapStart) {
                                cancelPendingTimelineTap()
                            }

                            var isOneFingerZoom = isDoubleTapStart

                            // Kill inertia
                            coroutineScope.launch { inertiaAnim.snapTo(0f) }
                            velocityTracker.resetTracking()

                            // --- HIT TEST (Hit Logic reused) ---
                            val width = size.width.toFloat()
                            val rightPaddingPx = if (currentHasPredictionOverlay) 0f else (16.dp.toPx() * readSafeExpandedProgress())
                            val usefulWidth = (width - rightPaddingPx).coerceAtLeast(1f)
                            val contentHeight =
                                (size.height.toFloat() - currentUnderlayBottomPxReader() - currentPreviewReservedPxReader()).coerceAtLeast(1f)
                            val chartHeight =
                                (contentHeight - 32.dp.toPx() - currentPlotBottomGapPxReader()).coerceAtLeast(
                                    1f
                                )
                            val downDuration = visibleDurationState.longValue
                            val downCenterTime = centerTimeState.longValue
                            val viewportStart = downCenterTime - downDuration / 2
                            val downX = down.position.x.coerceIn(0f, usefulWidth)
                            val timeAtTouch =
                                viewportStart + ((downX / usefulWidth).toDouble() * downDuration)
                            val pointAtTouch = getPointAt(timeAtTouch)
                            var touchThreshold = 32.dp.toPx()
                            fun buildTimelineTapSuggestion(position: Offset, forceMenu: Boolean): ChartTimelineTapSuggestion? {
                                if (position.y > chartHeight) return null
                                val clampedX = position.x.coerceIn(0f, usefulWidth)
                                val tapTime = viewportStart + ((clampedX / usefulWidth).toDouble() * downDuration)
                                val normalizedY = 1f - (position.y / chartHeight).coerceIn(0f, 1f)
                                val yMin = readRenderedYMin()
                                val yMax = readRenderedYMax()
                                val suggestedValue = if (yMax - yMin < 0.001f) {
                                    yMin
                                } else {
                                    (normalizedY * (yMax - yMin)) + yMin
                                }
                                return ChartTimelineTapSuggestion(
                                    timestamp = tapTime.toLong(),
                                    suggestedDisplayGlucose = suggestedValue,
                                    normalizedYFraction = normalizedY.coerceIn(0f, 1f),
                                    forceMenu = forceMenu
                                )
                            }

                            var latestTouchPosition = down.position
                            var longPressTriggered = false
                            var change = down
                            var totalDragDistance = 0f
                            var accumulatedPanX = 0f
                            var accumulatedPanY = 0f
                            var lockedPanAxis = 0 // 0 undecided, 1 horizontal, 2 vertical
                            var yGestureStartMin = 0f
                            var yGestureStartMax = 0f
                            var yGestureAdjustsMax = false
                            var lastPointerCount = 1
                            val longPressJob = if (
                                currentOnTimelineTap != null && !isDoubleTapStart && !startedOnJournalMarker
                            ) {
                                coroutineScope.launch {
                                    kotlinx.coroutines.delay(viewConfiguration.longPressTimeoutMillis.toLong())
                                    if (!longPressTriggered && totalDragDistance < viewConfiguration.touchSlop) {
                                        buildTimelineTapSuggestion(latestTouchPosition, forceMenu = true)?.let { suggestion ->
                                            dismissJournalActionIfNeeded()
                                            cancelPendingTimelineTap()
                                            selectedPoint = null
                                            selectedRestingHeartRate = null
                                            currentOnTimelineTap?.invoke(suggestion)
                                            longPressTriggered = true
                                            currentJournalActionAnchor?.heldFinger =
                                                HeldFinger(surfaceRef.onScreen + latestTouchPosition, lifted = false)
                                        }
                                    }
                                }
                            } else {
                                null
                            }

                            // Only allow scrubbing if purely single tap start (not double tap sequence)
                            isScrubbing = if (
                                !startedOnJournalMarker && pointAtTouch != null && !isOneFingerZoom
                            ) {
                                val timeDiff = timeAtTouch - pointAtTouch.timestamp
                                if (timeDiff > 15 * 60 * 1000) false else {
                                    // When calibration is on and is primary, use calibrated value for touch target
                                    val isRawMode = currentViewMode == 1 || currentViewMode == 3
                                    // The touch target is the main line, which is the model's.
                                    val v = currentChartModel.primary?.valueAt(pointAtTouch.timestamp)
                                        ?: if (isRawMode) pointAtTouch.rawValue else pointAtTouch.value
                                    val liveYMin = readRenderedYMin()
                                    val liveYMax = readRenderedYMax()
                                    val dataY =
                                        chartHeight - ((v - liveYMin) / (liveYMax - liveYMin)) * chartHeight
                                    abs(down.position.y - dataY) < touchThreshold
                                }
                            } else {
                                false
                            }

                            if (isScrubbing) {
                                dismissJournalActionIfNeeded()
                                selectedRestingHeartRate = null
                                selectedPoint = pointAtTouch
                                performScrubHaptic(pointAtTouch)
                            }

                            while (true) {
                                val event = awaitPointerEvent()
                                val pointerCount = event.changes.count { it.pressed }
                                val newChange = event.changes.firstOrNull { it.pressed }
                                    ?: event.changes.firstOrNull() ?: break
                                latestTouchPosition = newChange.position
                                if (longPressTriggered) {
                                    currentJournalActionAnchor?.heldFinger = HeldFinger(
                                        surfaceRef.onScreen + newChange.position,
                                        lifted = pointerCount == 0 || newChange.changedToUp()
                                    )
                                }
                                if (pointerCount == 0 || newChange.changedToUp()) break
                                if (pointerCount != lastPointerCount) {
                                    longPressJob?.cancel()
                                    lockedPanAxis = 0
                                    accumulatedPanX = 0f
                                    accumulatedPanY = 0f
                                    isYAxisAdjustingState.value = false
                                    totalDragDistance = maxOf(totalDragDistance, viewConfiguration.touchSlop)
                                    change = newChange
                                    lastPointerCount = pointerCount
                                    velocityTracker.resetTracking()
                                    continue
                                }
                                if (isAdjustingScrubLabel) {
                                    longPressJob?.cancel()
                                    event.changes.forEach { it.consume() }
                                    change = newChange
                                    continue
                                }
                                if (longPressTriggered) {
                                    event.changes.forEach { it.consume() }
                                    change = newChange
                                    continue
                                }

                                velocityTracker.addPointerInputChange(newChange)
                                if (pointerCount > 1) {
                                    longPressJob?.cancel()
                                    isOneFingerZoom = false
                                }

                                if (isOneFingerZoom && pointerCount == 1) {
                                    longPressJob?.cancel()
                                    // ONE FINGER ZOOM MODE (Double-Tap-Drag)
                                    val panY = newChange.position.y - change.position.y

                                    // Only apply zoom if there's meaningful vertical movement
                                    if (abs(panY) > 2f) {
                                        dismissJournalActionIfNeeded()
                                        // EXPONENTIAL ZOOM (Smoother feel)
                                        // panY > 0 (Down) -> Zoom IN (Duration shrinks)
                                        // Form: newDur = oldDur * exp(-panY * sensitivity)
                                        val zoomSensitivity =
                                            3f / contentHeight // Adjust constant for speed
                                        val zoomFactor = kotlin.math.exp(-panY * zoomSensitivity)

                                        val newDuration = (visibleDurationState.longValue * zoomFactor).toLong()
                                        visibleDurationState.longValue =
                                            newDuration.coerceIn(minDuration, currentMaxDuration)
                                        totalDragDistance += abs(panY) // Mark as dragged, not tap
                                    }
                                    newChange.consume()

                                } else if (pointerCount > 1) {
                                    longPressJob?.cancel()
                                    dismissJournalActionIfNeeded()
                                    // 2-FINGER ZOOM
                                    totalDragDistance += viewConfiguration.touchSlop
                                    val zoomChange = event.calculateZoom()
                                    if (zoomChange != 1f) {
                                        val effectiveZoom = 1f + (zoomChange - 1f) * 2.0f
                                        val newDuration = (visibleDurationState.longValue / effectiveZoom).toLong()
                                        visibleDurationState.longValue =
                                            newDuration.coerceIn(minDuration, currentMaxDuration)
                                    }
                                    event.changes.forEach { it.consume() }
                                } else {
                                    // 1-FINGER PAN / SCRUB
                                    if (isScrubbing) {
                                        val scrubDx = newChange.position.x - change.position.x
                                        val scrubDy = newChange.position.y - change.position.y
                                        totalDragDistance += kotlin.math.sqrt(scrubDx * scrubDx + scrubDy * scrubDy)
                                        if (totalDragDistance > viewConfiguration.touchSlop) {
                                            longPressJob?.cancel()
                                        }
                                        val clampedX =
                                            newChange.position.x.coerceIn(0f, usefulWidth)
                                        val currentFrac = (clampedX / usefulWidth).toDouble()
                                        val dur = visibleDurationState.longValue
                                        val currentViewportStart = centerTimeState.longValue - dur / 2
                                        val currentTime =
                                            currentViewportStart + (currentFrac * dur)
                                        val updatedPoint = getPointAt(currentTime)
                                        selectedPoint = updatedPoint
                                        performScrubHaptic(updatedPoint)
                                    } else {
                                        val panX = newChange.position.x - change.position.x
                                        val panY = newChange.position.y - change.position.y
                                        val dragDist = kotlin.math.sqrt(panX * panX + panY * panY)
                                        totalDragDistance += dragDist
                                        accumulatedPanX += panX
                                        accumulatedPanY += panY

                                        val displacement = kotlin.math.sqrt(
                                            accumulatedPanX * accumulatedPanX + accumulatedPanY * accumulatedPanY
                                        )
                                        if (displacement > viewConfiguration.touchSlop) {
                                            longPressJob?.cancel()
                                            dismissJournalActionIfNeeded()
                                            if (lockedPanAxis == 0) {
                                                lockedPanAxis = if (abs(accumulatedPanX) > abs(accumulatedPanY)) 1 else 2
                                                if (lockedPanAxis == 2) {
                                                    yGestureStartMin = readRenderedYMin()
                                                    yGestureStartMax = readRenderedYMax()
                                                    yGestureAdjustsMax = newChange.position.y < contentHeight / 2f
                                                    baselineYMinState.floatValue = yGestureStartMin
                                                    baselineYMaxState.floatValue = yGestureStartMax
                                                    isYAxisAdjustingState.value = true
                                                }
                                            }
                                        }

                                        if (lockedPanAxis == 1) {
                                            // Horizontal pan
                                            panViewportByPixels(panX, usefulWidth)
                                        } else if (lockedPanAxis == 2 && abs(accumulatedPanY) > 30f) {
                                            // Vertical scale
                                            val manualRange = manuallyAdjustedChartYRange(
                                                startMin = yGestureStartMin,
                                                startMax = yGestureStartMax,
                                                totalDragY = accumulatedPanY,
                                                chartHeight = contentHeight,
                                                adjustsMax = yGestureAdjustsMax,
                                                minimumSpan = currentMinYAxisSpan
                                            )
                                            baselineYMinState.floatValue = manualRange.min
                                            baselineYMaxState.floatValue = manualRange.max
                                        }
                                    }
                                    newChange.consume()
                                }
                                change = newChange
                                lastPointerCount = pointerCount
                            }

                            // ON UP
                            val wasTap = !startedOnJournalMarker &&
                                totalDragDistance < viewConfiguration.touchSlop
                            longPressJob?.cancel()
                            lastGestureWasTap = wasTap && !isOneFingerZoom && !isScrubbing && !longPressTriggered

                            if (wasTap) {
                                lastTapTime = System.currentTimeMillis()
                                lastTapPos = change.position
                            }

                            if (!isScrubbing) {
                                if (wasTap && !longPressTriggered) {
                                    // TAP DETECTED
                                    if (isOneFingerZoom) {
                                        cancelPendingTimelineTap()
                                        // DOUBLE TAP TOGGLE ZOOM
                                        if (preZoomDurationState.longValue > 0) {
                                            visibleDurationState.longValue = preZoomDurationState.longValue
                                            preZoomDurationState.longValue = 0L
                                        } else {
                                            val curDur = visibleDurationState.longValue
                                            preZoomDurationState.longValue = curDur
                                            visibleDurationState.longValue = (curDur / 2f).toLong()
                                                .coerceIn(minDuration, currentMaxDuration)
                                        }
                                    } else {
                                        // SINGLE TAP (Selection)
                                        val tappedResting = if (currentRestingHeartRateEnabled &&
                                            currentRestingHeartRateSamples.isNotEmpty()
                                        ) {
                                            val restingBounds = if (currentEffectiveHeartRateView == HeartRateChartView.STRIP) {
                                                heartRateStripBounds(chartHeight, density)
                                            } else {
                                                null
                                            }
                                            val rTop = restingBounds?.start ?: 0f
                                            val rHeight = restingBounds?.let { it.endInclusive - it.start } ?: chartHeight
                                            val renderedDuration = animatedVisibleDurationState.value.coerceAtLeast(minDuration.toFloat())
                                            val renderedDurationMillis = renderedDuration.toLong()
                                            val renderedStart = downCenterTime - renderedDurationMillis / 2
                                            val renderedEnd = downCenterTime + renderedDurationMillis / 2
                                            findTappedRestingHeartRate(
                                                samples = currentRestingHeartRateSamples,
                                                tapX = down.position.x,
                                                tapY = down.position.y,
                                                top = rTop,
                                                height = rHeight,
                                                viewportStart = renderedStart,
                                                viewportEnd = renderedEnd,
                                                hitRadiusPx = 24.dp.toPx(),
                                                timeToX = { ts ->
                                                    ((ts - renderedStart).toDouble() / renderedDuration * usefulWidth).toFloat()
                                                },
                                            )
                                        } else {
                                            null
                                        }

                                        val isFutureTap = pointAtTouch != null &&
                                                pointAtTouch.timestamp == currentSafeData.lastOrNull()?.timestamp &&
                                                timeAtTouch > pointAtTouch.timestamp

                                        if (tappedResting != null) {
                                            dismissJournalActionIfNeeded()
                                            cancelPendingTimelineTap()
                                            selectedPoint = null
                                            selectedRestingHeartRate = if (selectedRestingHeartRate == tappedResting) {
                                                null
                                            } else {
                                                tappedResting
                                            }
                                        } else if (selectedRestingHeartRate != null) {
                                            cancelPendingTimelineTap()
                                            selectedRestingHeartRate = null
                                        } else if (isFutureTap && currentOnTimelineTap != null) {
                                            buildTimelineTapSuggestion(down.position, forceMenu = false)?.let { suggestion ->
                                                cancelPendingTimelineTap()
                                                selectedPoint = null
                                                pendingTimelineTapJob = coroutineScope.launch {
                                                    kotlinx.coroutines.delay(280L)
                                                    currentOnTimelineTap?.invoke(
                                                        suggestion.copy(
                                                            timestamp = suggestion.timestamp.coerceAtMost(
                                                                System.currentTimeMillis()
                                                            )
                                                        )
                                                    )
                                                }
                                            }
                                        } else if (isFutureTap) {
                                            dismissJournalActionIfNeeded()
                                            selectedPoint = pointAtTouch
                                        } else {
                                            if (selectedPoint != null) {
                                                cancelPendingTimelineTap()
                                                selectedPoint = null
                                            } else {
                                                buildTimelineTapSuggestion(down.position, forceMenu = false)?.let { suggestion ->
                                                    cancelPendingTimelineTap()
                                                    pendingTimelineTapJob = coroutineScope.launch {
                                                        kotlinx.coroutines.delay(280L)
                                                        currentOnTimelineTap?.invoke(suggestion)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } else if (!isOneFingerZoom && lockedPanAxis != 2) {
                                    // FLING - simple defaults
                                    val velocity = velocityTracker.calculateVelocity()
                                    val vx = velocity.x
                                    if (abs(vx) > 1000f) { // High threshold - ignore small movements
                                        // Velocity-dependent boost: fast swipes get more acceleration
                                        val boost =
                                            if (abs(vx) > 3000f) 2f else if (abs(vx) > 2000f) 1.5f else 1f
                                        coroutineScope.launch {
                                            var lastVal = 0f
                                            inertiaAnim.snapTo(0f)
                                            inertiaAnim.animateDecay(
                                                initialVelocity = -vx * boost,
                                                animationSpec = exponentialDecay(frictionMultiplier = 2.0f) // Higher friction = stops faster
                                            ) {
                                                val delta = this.value - lastVal
                                                val rightPaddingPx =
                                                    if (currentHasPredictionOverlay) 0f else (16.dp.toPx() * readSafeExpandedProgress())
                                                val usefulWidth =
                                                    (size.width.toFloat() - rightPaddingPx).coerceAtLeast(
                                                        1f
                                                    )
                                                val dur = visibleDurationState.longValue
                                                val tPerPix = dur.toFloat() / usefulWidth
                                                centerTimeState.longValue =
                                                    (centerTimeState.longValue + (delta * tPerPix).toLong()).coerceAtMost(
                                                        currentMaxAllowedCenterForDuration(dur)
                                                    )
                                                lastVal = this.value
                                            }
                                        }
                                    }
                                }
                            }
                        } finally {
                            // A lift is kept for the menu to pick on; anything else is a cancel.
                            if (currentJournalActionAnchor?.heldFinger?.lifted == false) {
                                currentJournalActionAnchor?.heldFinger = null
                            }
                            isYAxisAdjustingState.value = false
                            isUserInteracting = false
                            lastInteractionTimestamp = System.currentTimeMillis()
                        }
                    }
                }
        ) {
            android.os.Trace.beginSection("DashboardPlot.compose")
            val overlayDirection = LocalLayoutDirection.current
            val insulinHeaderBoundsState = remember { mutableStateOf<JournalChipBox?>(null) }
            val dateHeaderBoundsState = remember { mutableStateOf<JournalChipBox?>(null) }
            val accessoryHeaderBoundsState = remember { mutableStateOf<JournalChipBox?>(null) }
            val heartRateHeaderBoundsState = remember { mutableStateOf<JournalChipBox?>(null) }
            val heartRateChipWidthPxState = remember { mutableIntStateOf(0) }
            val headerDateWidthPxState = remember { mutableIntStateOf(0) }
            val activeInsulinPillWidthPxState = remember { mutableIntStateOf(0) }
            fun headerBounds(coordinates: LayoutCoordinates): JournalChipBox? {
                val plot = surfaceRef.coordinates?.takeIf { it.isAttached } ?: return null
                val bounds = plot.localBoundingBoxOf(coordinates, clipBounds = false)
                if (bounds.isEmpty) return null
                return if (overlayDirection == LayoutDirection.Rtl) {
                    JournalChipBox(plot.size.width - bounds.right, bounds.top, plot.size.width - bounds.left, bounds.bottom)
                } else {
                    JournalChipBox(bounds.left, bounds.top, bounds.right, bounds.bottom)
                }
            }
            val currentClockMsState = rememberChartClockMillis(lifecycleOwner)
            val headerDayState = remember(currentClockMsState) {
                derivedStateOf {
                    currentClockMsState.longValue
                    localDayIndex(centerTimeState.longValue)
                }
            }
            val isTodayState = remember(currentClockMsState) {
                derivedStateOf {
                    isChartHeaderToday(centerTimeState.longValue, currentClockMsState.longValue)
                }
            }
            val showHeaderDateState = remember(currentClockMsState) {
                derivedStateOf {
                    shouldShowChartHeaderDate(centerTimeState.longValue, currentClockMsState.longValue)
                }
            }
            val headerDateFormatter = rememberDisplayDateFormat("EEEEMMMMd", includeTime = false)
            val headerDateState = remember(headerDateFormatter) {
                derivedStateOf {
                    // Re-evaluate only when the local calendar day changes.
                    headerDayState.value
                    val sampleMs = androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                        centerTimeState.longValue
                    }
                    headerDateFormatter.format(java.util.Date(sampleMs))
                }
            }

            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        compositingStrategy =
                            androidx.compose.ui.graphics.CompositingStrategy.ModulateAlpha
                    }
            ) {
                android.os.Trace.beginSection("DashboardPlot.draw")
                try {
                val safeExpandedProgress = readSafeExpandedProgress()
                val chartUnderlayBottomPx = readChartUnderlayBottomPx()
                val previewWindowReservedPx = readPreviewWindowReservedPx()
                val labelsLiftPx = readLabelsLiftPx()
                val chartPlotBottomGapPx = readChartPlotBottomGapPx()
                val backdropAlpha = readBackdropAlpha()
                val axisLabelBackgroundColor = androidx.compose.ui.graphics.lerp(
                    surfaceContainerHighColor.copy(alpha = 0.96f),
                    backgroundColor.copy(alpha = 0.96f),
                    safeExpandedProgress
                )
                val width = size.width
                val rightPaddingPx = if (hasPredictionOverlay) 0f else (16.dp.toPx() * safeExpandedProgress)
                val dataWidth = (width - rightPaddingPx).coerceAtLeast(1f)
                val contentHeight = (size.height - chartUnderlayBottomPx - previewWindowReservedPx).coerceAtLeast(1f)
                val bottomAxisHeight = 32.dp.toPx()
                val chartHeight = (contentHeight - bottomAxisHeight - chartPlotBottomGapPx).coerceAtLeast(1f)
                if (labelCache.size > 200) labelCache.clear()

                val cYMin = readRenderedYMin()
                val cYMax = readRenderedYMax()
                val cYRange = cYMax - cYMin
                brushCache.updateIfNeeded(
                    chartHeightPx = chartHeight,
                    yMin = cYMin,
                    yMax = cYMax,
                    rangeThresholds = rangeThresholds,
                    primaryTracePalette = primaryTracePalette,
                    resolution = resolution,
                    isDark = isDark,
                    paletteRevision = glucosePaletteRevision,
                    lowTintBase = lowOutOfRangeTintBase,
                    highTintBase = highOutOfRangeTintBase,
                    peerNeutralBase = peerNeutralBase,
                )
                val primaryGradientStops = brushCache.primaryGradientStops
                val gradientBrush = brushCache.gradientBrush
                val peerInk = brushCache.peerInk
                val chartHeightPx = chartHeight
                val centerTime = centerTimeState.longValue
                val animatedVisibleDuration = animatedVisibleDurationState.value
                val journalActionIndicatorProgress = journalActionIndicatorAnim.value

                // Viewport Logic (STABLE)
                // Use animated duration for smooth zoom, but ensure logic matches
                val animDur = animatedVisibleDuration.coerceAtLeast(minDuration.toFloat())
                val currentDur = animDur.toLong()
                
                // Calculate Viewport
                val viewportStart = centerTime - currentDur / 2
                val viewportEnd = centerTime + currentDur / 2
                
                // Data Access (Strict Guards)
                // 2. SEARCH RANGE (With ample padding to prevent popping)
                val padding = currentDur / 2 // 50% padding on each side
                val searchStart = viewportStart - padding
                val searchEnd = viewportEnd + padding

                // 3. ZERO-BOXING BINARY SEARCH
                // startIdx: Include point just BEFORE viewport start
                val startIdx = (renderData.firstPointIndexAtOrAfter(searchStart) - 1)
                    .coerceIn(0, renderData.size)

                // endIdx: Include point just AFTER viewport end (for exclusive loop)
                val endIdx = (renderData.firstPointIndexAfter(searchEnd) + 1)
                    .coerceIn(startIdx, renderData.size)

                // 4. COORDINATE MAPPING (Inline for performance)
                // Maps timestamp to X relative to CURRENT viewport
                fun timeToX(t: Long): Float {
                    return ((t - viewportStart).toFloat() / animDur) * width
                }
                fun timeToDataX(t: Long): Float {
                    return ((t - viewportStart).toFloat() / animDur) * dataWidth
                }

                // Maps Value to Y (Inverted: High value = Low Y)
                fun valToY(v: Float): Float {
                    if (cYRange < 0.001f) return chartHeight / 2 // Prevent div/0
                    val y = chartHeight - ((v - cYMin) / cYRange) * chartHeight
                    return y.coerceIn(-2000f, chartHeight + 2000f) // Clamp for safety against huge values
                }
                fun yToVal(y: Float): Float {
                    if (cYRange < 0.001f) return cYMin
                    val normalized = 1f - (y / chartHeight).coerceIn(0f, 1f)
                    return (normalized * cYRange) + cYMin
                }

                fun peerFallback(color: Color, alpha: Float): Color =
                    brushCache.peerDesaturated(color, peerNeutralBase).copy(alpha = 0.5f * alpha)

                val selection = selectedPoint
                val cursorX = selection?.let { timeToDataX(it.timestamp) }?.takeIf { it in 0f..width }
                val cursorMarkers = if (selection != null && cursorX != null) buildList {
                    val radius = DashboardCursorRadius.toPx()
                    fun addMarker(
                        value: Float,
                        stroke: Color,
                        stops: List<Pair<Float, Color>>? = null,
                        opacity: Float = 1f,
                        markerRadius: Float = radius,
                        isMainTrace: Boolean = false,
                    ) {
                        if (!value.isFinite() || value <= 0.1f) return
                        val y = valToY(value)
                        if (!y.isFinite()) return
                        val paint = if (stops == null) stroke else {
                            val sampled = dashboardCursorTraceColor(stops, y / chartHeightPx, stroke)
                            sampled.copy(alpha = sampled.alpha * opacity)
                        }
                        val band = if (value in targetLow..targetHigh) targetBandColor else Color.Transparent
                        val rim = if (isMainTrace) cursorMarkerRim
                            else dashboardSecondaryCursorRim(hoverLineColor, cursorMarkerSurface, band)
                        add(
                            DashboardCursorMarker(
                                Offset(cursorX, y), markerRadius,
                                dashboardCursorFace(paint, cursorMarkerSurface, band), rim,
                            )
                        )
                    }
                    // Use the plot's paint order so the primary stays on top at crossings.
                    for (series in chartModel.peers) {
                        val cursor = series.cursorAt(selection.timestamp) ?: continue
                        val color = Color(series.colorArgb)
                        val stops = peerInk[series.sensorId]?.stops
                        cursor.lanes.forEach { lane ->
                            addMarker(
                                lane.value, peerFallback(color, PEER_LANE_ALPHA), stops, PEER_LANE_ALPHA,
                                markerRadius = DashboardPeerLaneCursorRadius.toPx(),
                            )
                        }
                        cursor.line?.let { line ->
                            if (line.look == tk.glucodata.chart.ChartLook.MAIN) {
                                addMarker(line.value, primaryColor, primaryGradientStops, isMainTrace = true)
                            } else {
                                addMarker(
                                    line.value, peerFallback(color, PEER_RUN_ALPHA), stops, PEER_RUN_ALPHA,
                                    markerRadius = DashboardPeerRunCursorRadius.toPx(),
                                )
                            }
                        }
                    }
                    chartModel.primary?.cursorAt(selection.timestamp)?.let { cursor ->
                        cursor.lanes.forEach { lane ->
                            val color = if (lane.kind == tk.glucodata.chart.ChartLaneKind.RAW) rawLaneColor else autoLaneColor
                            addMarker(lane.value, color)
                        }
                        cursor.line?.let { line ->
                            if (line.look == tk.glucodata.chart.ChartLook.MAIN) {
                                addMarker(line.value, primaryColor, primaryGradientStops, isMainTrace = true)
                            } else {
                                addMarker(line.value, demotedColor)
                            }
                        }
                    }
                } else emptyList()

                fun drawTargetBand() {
                    val yHigh = valToY(targetHigh)
                    val yLow = valToY(targetLow)
                    if (yHigh.isFinite() && yLow.isFinite()) {
                        drawRect(targetBandColor, topLeft = Offset(0f, yHigh), size = Size(width, yLow - yHigh))
                    }
                }

                // Min/max of the visible series, found before the axis is drawn: the min/max
                // labels sit in the axis label column, and an axis label at nearly the same
                // height ("3,8" over "4") has to step aside rather than print underneath.
                var minPoint: GlucosePoint? = null
                var maxPoint: GlucosePoint? = null
                var minVal = Float.MAX_VALUE
                var maxVal = Float.MIN_VALUE
                val primary = chartModel.primary
                if (primary != null && endIdx > startIdx) {
                    for (i in startIdx until endIdx) {
                        val p = renderData[i]
                        val v = primary.indicatorValue(p)
                        if (v.isNaN() || v < 0.1f) continue

                        if (v < minVal) { minVal = v; minPoint = p }
                        if (v > maxVal) { maxVal = v; maxPoint = p }
                    }
                }
                val hasMaxIndicator = maxPoint != null
                val hasMinIndicator = minPoint != null && minVal != maxVal
                val maxIndicatorY = if (hasMaxIndicator) valToY(maxVal) else Float.NaN
                val minIndicatorY = if (hasMinIndicator) valToY(minVal) else Float.NaN

                // --- 0. BACKDROP ---
                // Past the top and bottom edges the grid carries on, unlabelled, behind the
                // cards the dashboard lays over the chart. Nothing is added between the plot
                // and the bottom of the range picker: the axis labels and the picker own it.
                val drawBackdrop = backdropAlpha > 0f
                val backdropTop = -backdropBleedPx
                val backdropBottomStart = size.height + pickerOverhangPx.floatValue
                val backdropBottom = backdropBottomStart + backdropBleedPx
                val backdropGridColor = gridColor.copy(alpha = gridColor.alpha * backdropAlpha)
                val backdropDateLineColor = gridColor.copy(alpha = 0.8f * backdropAlpha)
                // A line that marks a moment runs the full height of the plot, and on into
                // the backdrop above it when that shows, so it comes out from behind the
                // hero like the grid does instead of starting in mid-air.
                fun drawMomentLine(
                    color: Color,
                    x: Float,
                    strokeWidth: Float,
                    pathEffect: androidx.compose.ui.graphics.PathEffect? = null
                ) {
                    drawLine(color, Offset(x, 0f), Offset(x, chartHeight), strokeWidth, pathEffect = pathEffect)
                    if (drawBackdrop) {
                        drawLine(
                            color.copy(alpha = color.alpha * backdropAlpha),
                            Offset(x, backdropTop),
                            Offset(x, 0f),
                            strokeWidth,
                            pathEffect = pathEffect
                        )
                    }
                }

                drawActivityRibbon(
                    activityStepRuns, activityIntervals, viewportStart, viewportEnd,
                    dataWidth, chartHeight, activityTraceColor, ::timeToDataX,
                )
                when (effectiveHeartRateView) {
                    HeartRateChartView.LINE -> drawHeartRate(
                        heartRateLineRuns, 0f, chartHeight, viewportStart, viewportEnd,
                        dataWidth, heartRateColor, ::timeToDataX, dashed = true,
                        reusableBandPath = reusableHeartRateBandPath,
                        reusableLinePath = reusableHeartRateLinePath,
                    )
                    HeartRateChartView.STRIP -> heartRateStripBounds(chartHeight, density)?.let { strip ->
                        drawHeartRate(
                            heartRateLineRuns, strip.start, strip.endInclusive - strip.start,
                            viewportStart, viewportEnd, dataWidth, heartRateColor, ::timeToDataX,
                            reusableBandPath = reusableHeartRateBandPath,
                            reusableLinePath = reusableHeartRateLinePath,
                        )
                    }
                    else -> Unit
                }
                if (restingHeartRateEnabled && restingHeartRateSamples.isNotEmpty()) {
                    val restingBounds = if (effectiveHeartRateView == HeartRateChartView.STRIP) {
                        heartRateStripBounds(chartHeight, density)
                    } else {
                        null
                    }
                    val rTop = restingBounds?.start ?: 0f
                    val rHeight = restingBounds?.let { it.endInclusive - it.start } ?: chartHeight
                    drawRestingHeartRateMarkers(
                        restingHeartRateSamples, rTop, rHeight, viewportStart, viewportEnd,
                        dataWidth, heartRateColor, ::timeToDataX,
                        reusableDiamondPath = reusableHeartRateLinePath,
                        selectedSample = selectedRestingHeartRate,
                    )
                }

                // --- 1. DRAW Y-AXIS GRID ---
                val yStep = if (cYRange < 25) 2f else 50f
                var yVal = (kotlin.math.ceil(cYMin / yStep) * yStep).toInt() // integer steps
                if (drawBackdrop && cYRange >= 0.001f) {
                    val stepPx = yStep * chartHeight / cYRange
                    // Unclamped on purpose: valToY pins far values, and these are all far.
                    val anchorY = chartHeight - ((yVal - cYMin) / cYRange) * chartHeight
                    // A grid denser than this is a scale being dragged, not one to extend.
                    // The loops end on comparisons, which a NaN would never satisfy.
                    if (stepPx >= 8f * density && anchorY.isFinite() && backdropBottom.isFinite()) {
                        var step = kotlin.math.ceil((backdropTop - anchorY) / stepPx)
                        while (true) {
                            val y = anchorY + step * stepPx
                            if (y >= 0f) break
                            drawLine(backdropGridColor, Offset(0f, y), Offset(width, y), 1f)
                            step += 1f
                        }
                        step = kotlin.math.floor((backdropBottomStart - anchorY) / stepPx) + 1f
                        while (true) {
                            val y = anchorY + step * stepPx
                            if (y > backdropBottom) break
                            drawLine(backdropGridColor, Offset(0f, y), Offset(width, y), 1f)
                            step += 1f
                        }
                    }
                }
                
                axisTextPaint.color = axisTextColorArgb
                val yStepInt = yStep.toInt()
                val labelPadding = 16f * density
                val backgroundPadH = 8f * density
                val backgroundPadV = 3f * density
                val labelCornerRadius = CornerRadius(8f * density, 8f * density)
                while (yVal < cYMax) {
                    val y = valToY(yVal.toFloat())
                    if (y in 0f..chartHeight) {
                        drawLine(gridColor, Offset(0f, y), Offset(width, y), 1f)
                        val cachedLabel = yAxisLabelCache.getOrPut(yVal) {
                            val text = yVal.toString()
                            axisTextPaint.getTextBounds(text, 0, text.length, axisLabelBounds)
                            CachedYAxisLabel(
                                text = text,
                                widthPx = axisTextPaint.measureText(text),
                                heightPx = axisLabelBounds.height(),
                            )
                        }
                        val labelClearance = cachedLabel.heightPx + 8f * density
                        if ((hasMaxIndicator && abs(maxIndicatorY - y) < labelClearance) ||
                            (hasMinIndicator && abs(minIndicatorY - y) < labelClearance)
                        ) {
                            yVal += yStepInt
                            continue
                        }
                        val centeredY = y + (cachedLabel.heightPx / 2f)
                        drawRoundRect(
                            color = axisLabelBackgroundColor,
                            topLeft = Offset(
                                x = labelPadding - backgroundPadH,
                                y = centeredY - cachedLabel.heightPx - backgroundPadV
                            ),
                            size = androidx.compose.ui.geometry.Size(
                                width = cachedLabel.widthPx + (backgroundPadH * 2f),
                                height = cachedLabel.heightPx.toFloat() + (backgroundPadV * 2f)
                            ),
                            cornerRadius = labelCornerRadius
                        )
                        drawContext.canvas.nativeCanvas.drawText(
                            cachedLabel.text, labelPadding, centeredY, axisTextPaint
                        )
                    }
                    yVal += yStepInt
                }

                // --- 2. DRAW X-AXIS GRID ---
                xTextPaint.color = axisTextColorArgb
                // Intervals: 5m, 15m, 30m, 1h, 2h, 4h, 8h, 12h, 24h
                // Pick interval keeping labels ~120px apart
                val pxPerMs = width / animDur
                val minMs = (120f / pxPerMs).toLong()
                val gridInterval = gridIntervals.firstOrNull { it >= minMs } ?: gridIntervals.last()

                // Align t to timezone day boundary
                val tzOffset = java.util.TimeZone.getDefault().getOffset(viewportStart).toLong()
                
                // Start drawing from just before viewport to cover edge
                var tGrid = ((viewportStart + tzOffset) / gridInterval) * gridInterval - tzOffset
                if (tGrid < viewportStart) tGrid += gridInterval

                // Limit loop to prevent freeze if interval is tiny (sanity check)
                val loopLimit = viewportEnd + gridInterval
                
                // Safety: Don't draw if interval is dangerously small 
                 if (gridInterval > 1000L) {
                    while (tGrid <= loopLimit) {
                        val x = timeToX(tGrid)
                        if (x > -50f && x < width + 50f) {
                            cal.timeInMillis = tGrid
                            val h = cal.get(java.util.Calendar.HOUR_OF_DAY)
                            val m = cal.get(java.util.Calendar.MINUTE)
                            val isMidnight = h == 0 && m == 0
                            
                            if (isMidnight) {
                                // Date Line
                                drawLine(gridColor.copy(alpha=0.8f), Offset(x, 0f), Offset(x, chartHeight), 3f)
                                if (drawBackdrop) {
                                    drawLine(backdropDateLineColor, Offset(x, backdropTop), Offset(x, 0f), 3f)
                                    drawLine(backdropDateLineColor, Offset(x, backdropBottomStart), Offset(x, backdropBottom), 3f)
                                }
                                val dateLabel = labelCache.getOrPut(tGrid) {
                                    reusableDate.time = tGrid
                                    formatDate.format(reusableDate)
                                }
                                xTextPaint.typeface = graphFontBold
                                val halfDateLabel = xBoldLabelHalfWidthCache.getOrPut(dateLabel) {
                                    if (xBoldLabelHalfWidthCache.size > 128) xBoldLabelHalfWidthCache.clear()
                                    xTextPaint.measureText(dateLabel) / 2f
                                }
                                if (x - halfDateLabel >= 0f && x + halfDateLabel <= width) {
                                    drawContext.canvas.nativeCanvas.drawText(
                                        dateLabel, x, contentHeight - labelsLiftPx - 25f, xTextPaint
                                    )
                                }
                                xTextPaint.typeface = graphFont
                            } else {
                                // Time Line
                                drawLine(gridColor, Offset(x, 0f), Offset(x, chartHeight), 1f)
                                if (drawBackdrop) {
                                    drawLine(backdropGridColor, Offset(x, backdropTop), Offset(x, 0f), 1f)
                                    drawLine(backdropGridColor, Offset(x, backdropBottomStart), Offset(x, backdropBottom), 1f)
                                }
                                val timeLabel = labelCache.getOrPut(tGrid) {
                                    val hh = if (h < 10) "0$h" else h.toString()
                                    val mm = if (m < 10) "0$m" else m.toString()
                                    "$hh:$mm"
                                }
                                // A label centred on a line near either edge would be cut in half
                                // (":15", "19:"); keep the line, drop the half-label.
                                val halfLabel = xLabelHalfWidthCache.getOrPut(timeLabel) {
                                    if (xLabelHalfWidthCache.size > 256) xLabelHalfWidthCache.clear()
                                    xTextPaint.measureText(timeLabel) / 2f
                                }
                                if (x - halfLabel >= 0f && x + halfLabel <= width) {
                                    drawContext.canvas.nativeCanvas.drawText(timeLabel, x, contentHeight - labelsLiftPx - 28f, xTextPaint)
                                }
                            }
                        }
                        tGrid += gridInterval
                    }
                }

                // Sensor intervals belong to Auto, including a secondary Auto
                // lane in Raw+Auto. The model has already shifted their bounds.
                if (uncertaintyRibbonEnabled) {
                    uncertaintyRuns.forEach { (series, run) ->
                        val color = if (series.isPrimary) primaryColor else Color(series.colorArgb)
                        val from = (run.points.firstIndexAtOrAfter(viewportStart) - 1).coerceAtLeast(0)
                        val to = (run.points.firstIndexAfter(viewportEnd) + 1).coerceAtMost(run.points.size)
                        with(GlucoseUncertaintyRibbon) {
                            drawUncertaintyRibbon(
                                renderData = run.points, startIndex = from, endIndex = to,
                                viewportStartMs = viewportStart, timeScale = dataWidth / animDur,
                                chartHeight = chartHeight, yMin = cYMin,
                                yScale = if (cYRange < 0.001f) 0f else chartHeight / cYRange,
                                gapThresholdMs = ChartGap.THRESHOLD_MS, color = color,
                                paths = uncertaintyRibbonPaths,
                            )
                        }
                    }
                }

                val dots = GlucoseChartDots.enabled
                val dotScale = if (dots) GlucoseChartDots.scale else 1f
                // --- PEER LINES (from the resolved model) ---
                if (chartModel.peers.isNotEmpty()) {
                    val peerStroke = 2.dp.toPx()
                    val mainStroke = 3.dp.toPx()
                    val cullMargin = ChartGap.THRESHOLD_MS
                    for (series in chartModel.peers) {
                        val color = Color(series.colorArgb)
                        val brush = peerInk[series.sensorId]?.brush
                        // The peer's other lane first, under its main run: the
                        // same subtle treatment, a touch fainter and thinner so
                        // the two lanes of one sensor still read as one sensor.
                        for (lane in series.secondaryLanes) {
                            val preview = lane.kind == tk.glucodata.chart.ChartLaneKind.CALIBRATION_PREVIEW
                            val laneWidth = if (preview) 1.dp.toPx() else peerStroke * 0.84f
                            for (run in lane.runs) {
                                reusablePeerPath.rewind()
                                var first = true
                                var hasPath = false
                                val points = run.points
                                val fromIndex = points.firstIndexAtOrAfter(searchStart - cullMargin)
                                val toIndex = points.firstIndexAfter(searchEnd + cullMargin)
                                for (index in fromIndex until toIndex) {
                                    val point = points[index]
                                    val px = timeToDataX(point.timestamp)
                                    val py = valToY(point.value)
                                    if (!px.isFinite() || !py.isFinite()) { first = true; continue }
                                    reusablePeerPath.addGlucoseSample(px, py, first, dots, laneWidth * dotScale)
                                    first = false
                                    hasPath = true
                                }
                                if (!hasPath) continue
                                val style = glucoseSampleStyle(dots, laneWidth)
                                if (preview) {
                                    val tint = color.copy(alpha = 0.45f)
                                    drawPath(path = reusablePeerPath, color = tint, style = style)
                                    if (!dots && points.size == 1) {
                                        val point = points.single()
                                        drawCircle(tint, laneWidth / 2f, Offset(timeToDataX(point.timestamp), valToY(point.value)))
                                    }
                                } else if (brush != null) {
                                    drawPath(path = reusablePeerPath, brush = brush, alpha = PEER_LANE_ALPHA, style = style)
                                } else {
                                    drawPath(
                                        path = reusablePeerPath,
                                        color = peerFallback(color, PEER_LANE_ALPHA),
                                        style = style
                                    )
                                }
                            }
                        }
                        for (run in series.runs) {
                            val width = if (run.look == tk.glucodata.chart.ChartLook.MAIN) mainStroke else peerStroke
                            val dotDiameter = width * dotScale
                            reusablePeerPath.rewind()
                            reusableLineRun.reset()
                            val peerRun = reusableLineRun
                            var hasPath = false
                            var first = true
                            val points = run.points
                            val fromIndex = points.firstIndexAtOrAfter(searchStart - cullMargin)
                            val toIndex = points.firstIndexAfter(searchEnd + cullMargin)
                            for (index in fromIndex until toIndex) {
                                val point = points[index]
                                val px = timeToDataX(point.timestamp)
                                val py = valToY(point.value)
                                if (!px.isFinite() || !py.isFinite()) { first = true; continue }
                                reusablePeerPath.addGlucoseSample(px, py, first, dots, dotDiameter)
                                if (first) { peerRun.begin(px, py); first = false } else peerRun.extend()
                                hasPath = true
                            }
                            if (!hasPath) continue
                            peerRun.flush()
                            if (run.look == tk.glucodata.chart.ChartLook.MAIN) {
                                // The main look, exactly as the primary line gets it.
                                val style = glucoseSampleStyle(dots, mainStroke)
                                drawPath(path = reusablePeerPath, brush = gradientBrush, style = style)
                                if (!dots) peerRun.isolatedPoints.forEach { dot -> drawCircle(color = primaryColor, radius = mainStroke / 2f, center = dot) }
                            } else {
                                val alpha = PEER_RUN_ALPHA
                                val style = glucoseSampleStyle(dots, peerStroke)
                                val dotColor = peerFallback(color, alpha)
                                if (!dots) peerRun.isolatedPoints.forEach { dot -> drawCircle(color = dotColor, radius = peerStroke / 2f, center = dot) }
                                if (brush != null) {
                                    drawPath(path = reusablePeerPath, brush = brush, alpha = alpha, style = style)
                                } else {
                                    drawPath(path = reusablePeerPath, color = dotColor, style = style)
                                }
                            }
                        }
                    }
                }

                // --- 3. DATA LINES (from the resolved model) ---
                //
                // Nothing here resolves a value or decides a look. The model's
                // runs already carry both; this maps them to pixels and strokes.
                run {
                    val primarySeries = chartModel.primary ?: return@run
                    if (primarySeries.isEmpty) return@run
                    val timeScale = dataWidth / animDur
                    val yScale = if (cYRange < 0.001f) 0f else chartHeight / cYRange
                    val cullMargin = ChartGap.THRESHOLD_MS

                    val mainStroke = 3.dp.toPx()
                    val laneStroke = 2.dp.toPx()
                    val doTintMain = true

                    fun addRun(path: Path, run: tk.glucodata.chart.ChartRun, lineRun: ChartLineRun, width: Float) {
                        var first = true
                        var lastX = -10000f
                        var lastY = -10000f
                        // A run covers the whole timeline; only the stretch under the
                        // viewport is walked. Points inside a run ascend in time, so
                        // the window is two binary searches rather than a test per
                        // point per frame over every reading ever stored.
                        val points = run.points
                        val cullStart = viewportStart - cullMargin
                        val cullEnd = viewportEnd + cullMargin
                        val fromIndex = points.firstIndexAtOrAfter(cullStart)
                        val toIndex = points.firstIndexAfter(cullEnd)
                        for (index in fromIndex until toIndex) {
                            val point = points[index]
                            val px = (point.timestamp - viewportStart) * timeScale
                            val py = (chartHeight - ((point.value - cYMin) * yScale)).coerceIn(-2000f, chartHeight + 2000f)
                            if (!px.isFinite() || !py.isFinite()) { first = true; continue }
                            // Decimation: nothing to see between two points that
                            // land on the same pixel.
                            if (!first && kotlin.math.abs(px - lastX) < 0.8f && kotlin.math.abs(py - lastY) < 1.0f) continue
                            path.addGlucoseSample(px, py, first, dots, width * dotScale)
                            if (first) {
                                lineRun.begin(px, py); first = false
                            } else {
                                lineRun.extend()
                            }
                            lastX = px; lastY = py
                        }
                    }
                    fun drawIsolated(run: ChartLineRun, color: Color, strokeWidth: Float) {
                        if (!dots) run.isolatedPoints.forEach { point -> drawCircle(color = color, radius = strokeWidth / 2f, center = point) }
                    }

                    // Secondary lanes first, under everything.
                    for (lane in primarySeries.secondaryLanes) {
                        val path = when (lane.kind) {
                            tk.glucodata.chart.ChartLaneKind.RAW -> reusableRawPath
                            tk.glucodata.chart.ChartLaneKind.AUTO -> reusableAutoPath
                            tk.glucodata.chart.ChartLaneKind.CALIBRATION_PREVIEW -> reusableDemotedPath
                        }
                        path.rewind()
                        reusableLineRun.reset()
                        val lineRun = reusableLineRun
                        val width = if (lane.kind == tk.glucodata.chart.ChartLaneKind.CALIBRATION_PREVIEW) 1.dp.toPx() else laneStroke
                        lane.runs.forEach { addRun(path, it, lineRun, width) }
                        lineRun.flush()
                        when (lane.kind) {
                            tk.glucodata.chart.ChartLaneKind.CALIBRATION_PREVIEW -> {
                                // A question, not a record: faint and thin, so
                                // it can never read as the value.
                                val previewColor = primaryColor.copy(alpha = 0.45f)
                                val previewStroke = 1.dp.toPx()
                                drawPath(path, previewColor, style = glucoseSampleStyle(dots, previewStroke))
                                drawIsolated(lineRun, previewColor, previewStroke)
                            }
                            else -> {
                                val color = if (lane.kind == tk.glucodata.chart.ChartLaneKind.RAW) rawLaneColor else autoLaneColor
                                drawPath(path, color, style = glucoseSampleStyle(dots, laneStroke))
                                drawIsolated(lineRun, color, laneStroke)
                            }
                        }
                    }

                    // Then the primary where it is not main, then where it is.
                    reusableDemotedPath.rewind()
                    reusablePath.rewind()
                    reusableDemotedLineRun.reset()
                    reusableLineRun.reset()
                    val demotedRun = reusableDemotedLineRun
                    val mainRun = reusableLineRun
                    for (run in primarySeries.runs) {
                        if (run.look == tk.glucodata.chart.ChartLook.MAIN) addRun(reusablePath, run, mainRun, mainStroke)
                        else addRun(reusableDemotedPath, run, demotedRun, laneStroke)
                    }
                    demotedRun.flush()
                    mainRun.flush()
                    drawPath(reusableDemotedPath, demotedColor, style = glucoseSampleStyle(dots, laneStroke))
                    drawIsolated(demotedRun, demotedColor, laneStroke)
                    if (doTintMain) {
                        drawPath(reusablePath, brush = gradientBrush, style = glucoseSampleStyle(dots, mainStroke))
                    } else {
                        drawPath(reusablePath, primaryColor, style = glucoseSampleStyle(dots, mainStroke))
                    }
                    drawIsolated(mainRun, primaryColor, mainStroke)
                }

                fun addSmoothedPredictionOffsets(path: Path, samples: List<Offset>, moveToFirst: Boolean) {
                    if (samples.isEmpty()) return
                    val first = samples.first()
                    if (moveToFirst) {
                        path.moveTo(first.x, first.y)
                    } else {
                        path.lineTo(first.x, first.y)
                    }
                    if (samples.size == 1) return
                    if (samples.size == 2) {
                        val last = samples.last()
                        path.lineTo(last.x, last.y)
                        return
                    }
                    for (index in 1 until samples.lastIndex) {
                        val current = samples[index]
                        val next = samples[index + 1]
                        val midX = (current.x + next.x) * 0.5f
                        val midY = (current.y + next.y) * 0.5f
                        path.quadraticTo(current.x, current.y, midX, midY)
                    }
                    val last = samples.last()
                    path.lineTo(last.x, last.y)
                }

                val predictionRawColor = when {
                    hasCalibration && renderViewMode == 2 -> tertiaryColor
                    hasCalibration || renderViewMode == 2 -> secondaryColor
                    else -> primaryColor
                }
                val predictionAutoColor = when {
                    hasCalibration && renderViewMode == 3 -> tertiaryColor
                    hasCalibration || renderViewMode == 3 -> secondaryColor
                    else -> primaryColor
                }

                resolvedPredictionSeries.forEach { series ->
                    val validPredictionPoints = series.points.filter { point ->
                            point.value.isFinite() &&
                            point.value > 0.1f
                    }
                    val firstVisiblePredictionIndex = validPredictionPoints.indexOfFirst { it.timestamp >= viewportStart }
                    val lastVisiblePredictionIndex = validPredictionPoints.indexOfLast { it.timestamp <= viewportEnd }
                    if (firstVisiblePredictionIndex == -1 || lastVisiblePredictionIndex == -1) return@forEach
                    val predictionStartIndex = (firstVisiblePredictionIndex - 1).coerceAtLeast(0)
                    val predictionEndIndex = (lastVisiblePredictionIndex + 1).coerceAtMost(validPredictionPoints.lastIndex)
                    val visiblePredictionPoints = validPredictionPoints.subList(
                        predictionStartIndex,
                        predictionEndIndex + 1
                    )
                    if (visiblePredictionPoints.size < 2) return@forEach

                    val predictionTint = when (series.kind) {
                        GlucosePredictionSeriesKind.RAW -> predictionRawColor
                        GlucosePredictionSeriesKind.AUTO -> predictionAutoColor
                        GlucosePredictionSeriesKind.CALIBRATED -> primaryColor
                    }
                    val isPrimaryPrediction = series.kind == GlucosePredictionSeriesKind.CALIBRATED ||
                        (series.kind == GlucosePredictionSeriesKind.RAW && (renderViewMode == 1 || renderViewMode == 3)) ||
                        (series.kind == GlucosePredictionSeriesKind.AUTO && (renderViewMode == 0 || renderViewMode == 2))

                    val lineSamples = visiblePredictionPoints.mapNotNull { point ->
                        val x = timeToDataX(point.timestamp)
                        val y = valToY(point.value)
                        if (x.isFinite() && y.isFinite()) Offset(x, y) else null
                    }
                    if (lineSamples.size < 2) return@forEach

                    val band = predictionBand(series)
                    val upperSamples = visiblePredictionPoints.mapNotNull { point ->
                        val x = timeToDataX(point.timestamp)
                        val y = valToY(band.bounds(point.value, point.confidence, isMmol).upper)
                        if (x.isFinite() && y.isFinite()) Offset(x, y) else null
                    }
                    val lowerSamples = visiblePredictionPoints.asReversed().mapNotNull { point ->
                        val x = timeToDataX(point.timestamp)
                        val y = valToY(band.bounds(point.value, point.confidence, isMmol).lower)
                        if (x.isFinite() && y.isFinite()) Offset(x, y) else null
                    }
                    if ((isPrimaryPrediction || band.isAnchored) && upperSamples.size >= 2 && lowerSamples.size >= 2) {
                        val bandPath = reusablePredictionBandPath.apply {
                            rewind()
                            addSmoothedPredictionOffsets(this, upperSamples, moveToFirst = true)
                            addSmoothedPredictionOffsets(this, lowerSamples, moveToFirst = false)
                            close()
                        }
                        if (band.isAnchored) {
                            drawPath(bandPath, Brush.horizontalGradient(
                                colors = listOf(predictionTint.copy(alpha = tk.glucodata.chart.UncertaintyBands.FILL_ALPHA),
                                    predictionTint.copy(alpha = tk.glucodata.chart.UncertaintyBands.FORECAST_ALPHA)),
                                startX = timeToDataX(series.points.first().timestamp),
                                endX = timeToDataX(series.points.first().timestamp + tk.glucodata.chart.UncertaintyBands.FORECAST_FADE_MS),
                            ))
                        } else drawPath(bandPath, predictionTint.copy(alpha = tk.glucodata.chart.UncertaintyBands.FORECAST_ALPHA))
                    }
                    val predictionPath = reusablePredictionPath.apply {
                        rewind()
                        addSmoothedPredictionOffsets(this, lineSamples, moveToFirst = true)
                    }
                    val startX = lineSamples.first().x
                    val endX = lineSamples.last().x.takeIf { abs(it - startX) > 1f } ?: (startX + 1f)
                    val startAlpha = if (isPrimaryPrediction) 0.58f else 0.34f
                    val midAlpha = if (isPrimaryPrediction) 0.38f else 0.24f
                    drawPath(
                        path = predictionPath,
                        brush = Brush.horizontalGradient(
                            colorStops = arrayOf(
                                0f to predictionTint.copy(alpha = startAlpha),
                                0.55f to predictionTint.copy(alpha = midAlpha),
                                1f to predictionTint.copy(alpha = 0.04f)
                            ),
                            startX = startX,
                            endX = endX
                        ),
                        style = Stroke(
                            width = if (isPrimaryPrediction) 2.dp.toPx() else 1.45f.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                            pathEffect = dashEffect
                        )
                    )
                }

                // --- 3b. PEER PREDICTION LINES ---
                // Extend the simulation to every peer line too (dashed, in the
                // peer's desaturated identity color, no uncertainty band).
                if (peerPredictionSeries.isNotEmpty() && peerChartSeries.isNotEmpty()) {
                    peerChartSeries.forEach { peer ->
                        val peerSeriesList = peerPredictionSeries[peer.sensorId] ?: return@forEach
                        val peerPredColor = brushCache.peerDesaturated(peer.color, peerNeutralBase)
                        peerSeriesList.forEach predict@{ series ->
                            val valid = series.points.filter { it.value.isFinite() && it.value > 0.1f }
                            val firstVis = valid.indexOfFirst { it.timestamp >= viewportStart }
                            val lastVis = valid.indexOfLast { it.timestamp <= viewportEnd }
                            if (firstVis == -1 || lastVis == -1) return@predict
                            val s = (firstVis - 1).coerceAtLeast(0)
                            val e = (lastVis + 1).coerceAtMost(valid.lastIndex)
                            val vis = valid.subList(s, e + 1)
                            if (vis.size < 2) return@predict
                            val samples = vis.mapNotNull { p ->
                                val x = timeToDataX(p.timestamp)
                                val y = valToY(p.value)
                                if (x.isFinite() && y.isFinite()) Offset(x, y) else null
                            }
                            if (samples.size < 2) return@predict
                            val predictionPath = reusablePredictionPath.apply {
                                rewind()
                                addSmoothedPredictionOffsets(this, samples, moveToFirst = true)
                            }
                            val startX = samples.first().x
                            val endX = samples.last().x.takeIf { abs(it - startX) > 1f } ?: (startX + 1f)
                            drawPath(
                                path = predictionPath,
                                brush = Brush.horizontalGradient(
                                    colorStops = arrayOf(
                                        0f to peerPredColor.copy(alpha = 0.30f),
                                        0.55f to peerPredColor.copy(alpha = 0.20f),
                                        1f to peerPredColor.copy(alpha = 0.04f)
                                    ),
                                    startX = startX,
                                    endX = endX
                                ),
                                style = Stroke(
                                    width = 1.5.dp.toPx(),
                                    cap = StrokeCap.Round,
                                    join = StrokeJoin.Round,
                                    pathEffect = dashEffect
                                )
                            )
                        }
                    }
                }

                // --- 4. MIN/MAX INDICATORS (Restored & Optimized) ---
                if (endIdx > startIdx) {
                    // Helper to draw
                    fun drawIndicator(point: GlucosePoint, valToDraw: Float) {
                        val y = valToY(valToDraw)
                        val x = timeToDataX(point.timestamp)

                        if (y.isFinite() && x.isFinite() && y in 0f..chartHeight && x in 0f..width) {
                            val label = tk.glucodata.ui.util.GlucoseFormatter.format(valToDraw, isMmol)

                            // Text - Vertically centered with guide line, 4dp left padding
                            axisTextPaint.getTextBounds(label, 0, label.length, indicatorLabelBounds)
                            val centeredY = y + (indicatorLabelBounds.height() / 2f)
                            val indicatorPadding = 16f * density
                            val textWidth = axisTextPaint.measureText(label)

                            drawContext.canvas.nativeCanvas.drawText(
                                label, indicatorPadding, centeredY,
                                axisTextPaint.apply { color = indicatorTextColorArgb }
                            )
                            // Guide line - starts after text
                            val lineStartX = indicatorPadding + textWidth + 8f * density
                            drawLine(
                                color = minMaxLineColor,
                                start = Offset(lineStartX, y),
                                end = Offset(x, y),
                                strokeWidth = 1f,
                                pathEffect = dashEffect
                            )
                            // Restore paint color (axisTextPaint is shared)
                            axisTextPaint.color = axisTextColorArgb
                        }
                    }

                    maxPoint?.let { drawIndicator(it, maxVal) }
                    if (hasMinIndicator) minPoint?.let { drawIndicator(it, minVal) }
                }

                // --- 5. TARGET RANGE ---
                drawTargetBand()

                // --- 6. CALIBRATION MARKERS ---
                // Draw permanent vertical lines for calibration points in visible range (respects mode)
                visibleCalibrations.forEach { cal ->
                    if (cal.timestamp !in viewportStart..viewportEnd) return@forEach
                    val calX = timeToDataX(cal.timestamp)
                    if (calX in 0f..width) {
                        // Draw vertical line with opacity
                        drawMomentLine(
                            color = primaryColor.copy(alpha = 0.4f),
                            x = calX,
                            strokeWidth = 1.5.dp.toPx()
                        )
                    }
                }

                // Drawn before the other journal marks, and whether or not a dose's entry is
                // in view: a curve's trail runs on past the end its entry reports.
                if (insulinStyle != InsulinChartStyle.SEPARATE) {
                    // Insulin as one stacked band along the bottom: how fast it is acting, in
                    // units an hour. Each insulin is its own layer in its own colour, the
                    // longest-acting at the bottom, so overlapping doses add up instead of
                    // drawing across each other and mixing their colours.
                    val doses = insulinDoses.filter { dose ->
                        dose.timestamp <= viewportStart + currentDur && dose.endMillis + dose.trailMillis >= viewportStart
                    }
                    if (doses.isNotEmpty()) {
                        val layerTints = insulinLayers.keys.map { Color(it.second) }
                        val bandHeight = insulinBandHeightFor(chartHeight)
                        val sampleTimes = InsulinActivityStack.sampleTimes(
                            doses,
                            viewportStart,
                            viewportStart + currentDur,
                            stepMillis = (2.dp.toPx() / dataWidth * animDur).toLong()
                        )
                        val sampleCount = sampleTimes.size
                        val sampleXs = FloatArray(sampleCount) { index ->
                            ((sampleTimes[index] - viewportStart).toFloat() / animDur * dataWidth).coerceIn(0f, dataWidth)
                        }
                        val fadePx = 24.dp.toPx()
                        val band = InsulinActivityStack.stack(doses, layerTints.size, sampleTimes)
                        val scale = insulinBandScale.takeIf { it > 0f }
                            ?: InsulinActivityStack.scaleFor(band.tops.last().maxOrNull() ?: 0f)
                        fun rateToY(rate: Float): Float = insulinRateToY(rate, scale, chartHeight, bandHeight)
                        fun timeToX(time: Long): Float = (time - viewportStart).toFloat() / animDur * dataWidth

                        // As the per-dose curves were: a light fill and a soft edge that fade
                        // in and out where an insulin starts and stops acting, but not at the
                        // chart's edges, where it carries on out of view.
                        fun fadingBrush(
                            tint: Color,
                            alpha: Float,
                            first: Int,
                            last: Int,
                            fadeOut: Boolean = last < sampleCount - 1
                        ): Brush {
                            val startX = sampleXs[first]
                            val endX = sampleXs[last].coerceAtLeast(startX + 1f)
                            val fade = (fadePx / (endX - startX)).coerceAtMost(0.3f)
                            val solid = tint.copy(alpha = tint.alpha * alpha)
                            val clear = tint.copy(alpha = 0f)
                            val stops = buildList {
                                if (first > 0) {
                                    add(0f to clear)
                                    add(fade to solid)
                                } else {
                                    add(0f to solid)
                                }
                                if (fadeOut) {
                                    add(1f - fade to solid)
                                    add(1f to clear)
                                } else {
                                    add(1f to solid)
                                }
                            }
                            return Brush.horizontalGradient(*stops.toTypedArray(), startX = startX, endX = endX)
                        }

                        // The runs of samples where [adds] holds, each widened by a sample
                        // so it rises from and falls back to the layer below.
                        fun runs(adds: (Int) -> Boolean): List<IntRange> = buildList {
                            var first = -1
                            for (i in 0..sampleCount) {
                                val on = i < sampleCount && adds(i)
                                if (on && first < 0) first = i
                                if (!on && first >= 0) {
                                    add((first - 1).coerceAtLeast(0)..i.coerceAtMost(sampleCount - 1))
                                    first = -1
                                }
                            }
                        }

                        fun Path.line(range: IntRange, value: (Int) -> Float) {
                            moveTo(sampleXs[range.first], rateToY(value(range.first)))
                            for (i in range.first + 1..range.last) lineTo(sampleXs[i], rateToY(value(i)))
                        }

                        fun Path.band(range: IntRange, top: (Int) -> Float, bottom: (Int) -> Float) {
                            line(range, top)
                            for (i in range.last downTo range.first) lineTo(sampleXs[i], rateToY(bottom(i)))
                            close()
                        }

                        // Where a curve's source stopped observing while it still acted, the
                        // fill carries on as a trail that eases out and fades, behind the fills
                        // and without an edge: the data ends there, the insulin needn't. Not
                        // part of any total or the scale.
                        layerTints.forEachIndexed { layer, tint ->
                            val upper = band.tops[layer]
                            val trailing = band.trailing[layer]
                            runs { trailing[it] > 0.0001f }.forEach { range ->
                                // The fade spans the trails themselves, on screen or not, so a
                                // trail keeps its strength as it pans and doesn't seem to end at
                                // the chart's edge.
                                val from = sampleTimes[range.first]
                                val to = sampleTimes[range.last]
                                val trails = doses.filter { dose ->
                                    dose.layer == layer && dose.trailMillis > 0L &&
                                        dose.endMillis <= to && dose.endMillis + dose.trailMillis >= from
                                }
                                val startX = timeToX(trails.minOfOrNull { it.endMillis } ?: from)
                                val endX = timeToX(trails.maxOfOrNull { it.endMillis + it.trailMillis } ?: to)
                                drawPath(
                                    Path().apply { band(range, { upper[it] + trailing[it] }, { upper[it] }) },
                                    Brush.horizontalGradient(
                                        0f to tint.copy(alpha = tint.alpha * 0.18f),
                                        1f to tint.copy(alpha = 0f),
                                        startX = startX,
                                        endX = endX.coerceAtLeast(startX + 1f)
                                    )
                                )
                            }
                        }
                        val edges = ArrayList<Pair<Path, Brush>>()
                        layerTints.forEachIndexed { layer, tint ->
                            val upper = band.tops[layer]
                            val lower = band.tops.getOrNull(layer - 1)
                            val trailing = band.trailing[layer]
                            fun below(i: Int): Float = lower?.get(i) ?: 0f
                            fun adds(i: Int): Boolean = upper[i] - below(i) > 0.0001f
                            runs(::adds).forEach { range ->
                                // A fill whose data stops into a trail runs straight on into it.
                                val intoTrail = trailing[range.last] > 0.0001f
                                drawPath(
                                    Path().apply { band(range, { upper[it] }, ::below) },
                                    fadingBrush(tint, 0.18f, range.first, range.last, fadeOut = range.last < sampleCount - 1 && !intoTrail)
                                )
                                // The edge only where this insulin adds activity, so it never
                                // lies on another insulin's edge in this colour. It fades where
                                // the data stops, trail or not.
                                edges += Path().apply { line(range) { upper[it] } } to fadingBrush(tint, INSULIN_EDGE_ALPHA, range.first, range.last)
                            }
                        }
                        // Edges over every fill, so each insulin's top stays crisp under the
                        // one stacked on it.
                        val edgeStroke = Stroke(width = INSULIN_EDGE_WIDTH_DP.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                        edges.forEach { (edge, brush) -> drawPath(edge, brush, style = edgeStroke) }
                        // Each dose on its own, as a light line from zero, over the band it
                        // adds to.
                        if (insulinStyle == InsulinChartStyle.STACKED_WITH_DOSES) {
                            val doseStroke = Stroke(width = INSULIN_SECONDARY_LINE_WIDTH_DP.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                            fun firstSampleFrom(time: Long): Int {
                                var low = 0
                                var high = sampleCount
                                while (low < high) {
                                    val middle = (low + high) ushr 1
                                    if (sampleTimes[middle] < time) low = middle + 1 else high = middle
                                }
                                return low
                            }
                            doses.forEach { dose ->
                                val until = InsulinActivityStack.countsUntil(dose, doses)
                                // From the sample before it starts to the one after it stops, so
                                // the line rises from zero and falls back to it.
                                val first = (firstSampleFrom(dose.timestamp) - 1).coerceAtLeast(0)
                                val last = firstSampleFrom(until + 1).coerceAtMost(sampleCount - 1)
                                if (last <= first) return@forEach
                                fun own(i: Int): Float =
                                    if (sampleTimes[i] in dose.timestamp..until) InsulinActivityStack.rate(dose, sampleTimes[i]) else 0f
                                drawPath(
                                    Path().apply { line(first..last, ::own) },
                                    fadingBrush(layerTints[dose.layer], INSULIN_SECONDARY_LINE_ALPHA, first, last),
                                    style = doseStroke
                                )
                            }
                        }
                    }
                }

                var hasVisibleJournalMarker = false
                for (i in journalMarkers.indices) {
                    val marker = journalMarkers[i]
                    val bandStart = marker.activeStartMillis ?: marker.timestamp
                    val bandEnd = marker.activeEndMillis ?: marker.timestamp
                    if (bandEnd >= viewportStart && bandStart <= viewportEnd) {
                        hasVisibleJournalMarker = true
                        break
                    }
                }
                val visibleJournalMarkers = if (hasVisibleJournalMarker) {
                    journalMarkers.filter { marker ->
                        val bandStart = marker.activeStartMillis ?: marker.timestamp
                        val bandEnd = marker.activeEndMillis ?: marker.timestamp
                        bandEnd >= viewportStart && bandStart <= viewportEnd
                    }
                } else {
                    emptyList()
                }
                if (visibleJournalMarkers.isNotEmpty()) {
                    val visibleInsulinMarkers = visibleJournalMarkers.filter { it.type == JournalEntryType.INSULIN }
                    val visibleTempBasalMarkers = visibleJournalMarkers.filter { it.type == JournalEntryType.TEMP_BASAL }
                    val visibleEventMarkers = visibleJournalMarkers.filter {
                        it.type != JournalEntryType.INSULIN && it.type != JournalEntryType.TEMP_BASAL
                    }

                    if (visibleTempBasalMarkers.isNotEmpty()) {
                        // AAPS temp basal as "icicles": bars hung from the top edge, length
                        // proportional to the delivered rate in U/h; a 0 U/h segment draws nothing.
                        val maxRate = visibleTempBasalMarkers
                            .mapNotNull { it.amount }
                            .filter { it > 0f }
                            .maxOrNull()
                            ?.coerceAtLeast(1f)
                            ?: 1f
                        val maxBarHeight = chartHeight * 0.32f
                        val minBarWidth = 1.5.dp.toPx()
                        // xDrip style: a see-through fill so the curve stays readable under
                        // it, edged by a solid step line along the bar's sides and bottom.
                        val edgeWidth = 1.5.dp.toPx()
                        // activeEndMillis is already cut at the replacing temp basal's start
                        // (tempBasalEndsMillis), so the window filter above never resurrects
                        // a replaced segment.
                        visibleTempBasalMarkers.forEach { marker ->
                            val rate = marker.amount ?: 0f
                            if (rate <= 0f) return@forEach
                            val start = marker.activeStartMillis ?: marker.timestamp
                            val end = marker.activeEndMillis ?: return@forEach
                            if (end <= start) return@forEach
                            val startX = timeToDataX(start).coerceIn(0f, dataWidth)
                            val endX = timeToDataX(end).coerceIn(0f, dataWidth)
                            if (endX <= 0f || startX >= dataWidth) return@forEach
                            val left = minOf(startX, endX)
                            val right = maxOf(startX, endX)
                            val barHit = (rate / maxRate).coerceIn(0f, 1f)
                            val barHeight = (barHit * maxBarHeight).coerceAtLeast(2.dp.toPx())
                            val barRight = left + (right - left).coerceAtLeast(minBarWidth)
                            val tint = Color(marker.accentColor)
                            drawRect(
                                color = tint.copy(alpha = 0.22f),
                                topLeft = Offset(left, 0f),
                                size = Size(barRight - left, barHeight)
                            )
                            val edge = tint.copy(alpha = 0.9f)
                            drawLine(edge, Offset(left, 0f), Offset(left, barHeight), edgeWidth)
                            drawLine(edge, Offset(left, barHeight), Offset(barRight, barHeight), edgeWidth)
                            drawLine(edge, Offset(barRight, barHeight), Offset(barRight, 0f), edgeWidth)
                        }
                    }

                    if (insulinStyle == InsulinChartStyle.SEPARATE && visibleInsulinMarkers.isNotEmpty()) {
                        // Each dose's own curve, sized by its dose, as before the band.
                        val strokeWidth = 1.8.dp.toPx()
                        val offscreenPaddingPx = 32.dp.toPx()
                        val curveBottomInset = 0.5.dp.toPx()
                        val curveReferenceY = chartHeight - curveBottomInset

                        visibleInsulinMarkers.forEach { marker ->
                            val tint = Color(marker.accentColor)
                            val startTime = marker.timestamp
                            val endTime = marker.activeEndMillis ?: marker.timestamp
                            val curveHeight = insulinSeparateCurveHeight(marker.amount, chartHeight)
                            val curveBaseY = curveReferenceY.coerceAtLeast(curveHeight + 1.dp.toPx())
                            val markerX = timeToDataX(marker.timestamp)

                            if (marker.curvePoints.isNotEmpty() && endTime > startTime) {
                                val fillPath = Path()
                                val curveStartX = timeToDataX(startTime).coerceIn(-offscreenPaddingPx, dataWidth + offscreenPaddingPx)
                                val curveEndX = timeToDataX(endTime).coerceIn(-offscreenPaddingPx, dataWidth + offscreenPaddingPx)
                                val resolvedCurveEndX = if (abs(curveEndX - curveStartX) < 1f) {
                                    curveStartX + 1f
                                } else {
                                    curveEndX
                                }
                                val fillBrush = Brush.horizontalGradient(
                                    colorStops = arrayOf(
                                        0f to tint.copy(alpha = 0f),
                                        0.18f to tint.copy(alpha = tint.alpha * 0.18f),
                                        0.82f to tint.copy(alpha = tint.alpha * 0.15f),
                                        1f to tint.copy(alpha = 0f)
                                    ),
                                    startX = curveStartX,
                                    endX = resolvedCurveEndX
                                )
                                val curveSamples = buildList {
                                    add(Triple(curveStartX, curveBaseY, 0f))
                                    marker.curvePoints.forEach { point ->
                                        val pointTime = marker.timestamp + (point.minute * 60_000L)
                                        val x = timeToDataX(pointTime).coerceIn(-offscreenPaddingPx, dataWidth + offscreenPaddingPx)
                                        val activity = point.activity.coerceIn(0f, 1f)
                                        val y = curveBaseY - (activity * curveHeight)
                                        add(Triple(x, y, activity))
                                    }
                                    add(Triple(resolvedCurveEndX, curveBaseY, 0f))
                                }.sortedBy { it.first }

                                fun Path.addSmoothedCurve(
                                    samples: List<Triple<Float, Float, Float>>,
                                    moveToFirst: Boolean
                                ) {
                                    if (samples.isEmpty()) return
                                    val first = samples.first()
                                    if (moveToFirst) {
                                        moveTo(first.first, first.second)
                                    } else {
                                        lineTo(first.first, first.second)
                                    }
                                    if (samples.size == 1) return
                                    if (samples.size == 2) {
                                        val last = samples.last()
                                        lineTo(last.first, last.second)
                                        return
                                    }
                                    for (index in 1 until samples.lastIndex) {
                                        val current = samples[index]
                                        val next = samples[index + 1]
                                        val midX = (current.first + next.first) * 0.5f
                                        val midY = (current.second + next.second) * 0.5f
                                        quadraticTo(current.first, current.second, midX, midY)
                                    }
                                    val last = samples.last()
                                    lineTo(last.first, last.second)
                                }

                                fillPath.moveTo(curveSamples.first().first, curveBaseY)
                                fillPath.addSmoothedCurve(curveSamples, moveToFirst = false)
                                fillPath.lineTo(resolvedCurveEndX, curveBaseY)
                                fillPath.close()
                                val strokePath = Path().apply {
                                    addSmoothedCurve(curveSamples, moveToFirst = true)
                                }
                                val strokeBrush = Brush.horizontalGradient(
                                    colorStops = arrayOf(
                                        0f to tint.copy(alpha = 0f),
                                        0.16f to tint.copy(alpha = tint.alpha * 0.34f),
                                        0.5f to tint.copy(alpha = tint.alpha * 0.62f),
                                        0.84f to tint.copy(alpha = tint.alpha * 0.28f),
                                        1f to tint.copy(alpha = 0f)
                                    ),
                                    startX = curveStartX,
                                    endX = resolvedCurveEndX
                                )
                                drawLine(
                                    color = tint.copy(alpha = tint.alpha * 0.08f),
                                    start = Offset(curveStartX, curveBaseY),
                                    end = Offset(resolvedCurveEndX, curveBaseY),
                                    strokeWidth = 0.8.dp.toPx()
                                )
                                drawPath(fillPath, fillBrush)
                                drawPath(
                                    path = strokePath,
                                    brush = strokeBrush,
                                    style = Stroke(
                                        width = strokeWidth,
                                        cap = StrokeCap.Round,
                                        join = StrokeJoin.Round
                                    )
                                )
                            } else if (markerX in 0f..dataWidth) {
                                drawCircle(
                                    color = tint.copy(alpha = tint.alpha * 0.72f),
                                    radius = 3.5.dp.toPx(),
                                    center = Offset(markerX, curveBaseY)
                                )
                            }
                        }
                    }

                    if (insulinStyle != InsulinChartStyle.SEPARATE) {
                        // A dose without a curve still shows where it was given.
                        visibleInsulinMarkers.forEach { marker ->
                            if (marker.curvePoints.size >= 2) return@forEach
                            val markerX = timeToDataX(marker.timestamp)
                            if (markerX !in 0f..dataWidth) return@forEach
                            val tint = Color(marker.accentColor)
                            drawCircle(
                                color = tint.copy(alpha = tint.alpha * 0.72f),
                                radius = 3.5.dp.toPx(),
                                center = Offset(markerX, chartHeight - 4.dp.toPx())
                            )
                        }
                    }

                    if (visibleEventMarkers.isNotEmpty()) {
                        val eventRailY = coerceChartYToDrawableRange(
                            chartHeight - 10.dp.toPx(),
                            chartHeight,
                            8.dp.toPx()
                        )
                        val markerEdgeInset = 6.dp.toPx()
                        visibleEventMarkers.forEach { marker ->
                            if (activityMarkerRibbonY(marker, chartHeight) != null) return@forEach
                            val markerX = timeToDataX(marker.timestamp)
                            if (markerX !in 0f..dataWidth) return@forEach
                            val tint = Color(marker.accentColor)
                            val markerY = marker.chartGlucoseValue
                                ?.let(::valToY)
                                ?.takeIf { it.isFinite() }
                                ?.let { coerceChartYToDrawableRange(it, chartHeight, markerEdgeInset) }
                                ?: marker.chartYFraction
                                    ?.let { fraction -> chartHeight - (fraction.coerceIn(0f, 1f) * chartHeight) }
                                    ?.takeIf { it.isFinite() }
                                    ?.let { coerceChartYToDrawableRange(it, chartHeight, markerEdgeInset) }
                                ?: eventRailY
                            marker.activityEnd?.let { end ->
                                val endX = timeToDataX(end).coerceIn(0f, dataWidth)
                                clipRect(right = dataWidth) {
                                    drawActivityDuration(markerX, endX, markerY, tint, ribbonIntensity(marker))
                                }
                                return@forEach
                            }
                            if (marker.type == JournalEntryType.FINGERSTICK) {
                                drawCircle(
                                    color = tint.copy(alpha = 0.18f),
                                    radius = 6.dp.toPx(),
                                    center = Offset(markerX, markerY)
                                )
                                drawCircle(
                                    color = tint,
                                    radius = 3.25.dp.toPx(),
                                    center = Offset(markerX, markerY)
                                )
                            } else {
                                drawCircle(
                                    color = tint,
                                    radius = 4.5.dp.toPx(),
                                    center = Offset(markerX, markerY)
                                )
                            }
                        }
                    }
                }

                if (journalActionTimestamp != null && selectedPoint == null && journalActionTimestamp in viewportStart..viewportEnd) {
                    val actionX = timeToDataX(journalActionTimestamp)
                    if (actionX in 0f..width) {
                        val actionEdgeInset = 12.dp.toPx()
                        val actionMarkerY = journalActionDisplayValue
                            ?.let(::valToY)
                            ?.takeIf { it.isFinite() }
                            ?.let { coerceChartYToDrawableRange(it, chartHeight, actionEdgeInset) }
                            ?: coerceChartYToDrawableRange(chartHeight - actionEdgeInset, chartHeight, actionEdgeInset)
                        drawMomentLine(
                            color = primaryColor.copy(alpha = 0.22f + (0.14f * journalActionIndicatorProgress)),
                            x = actionX,
                            strokeWidth = 1.5.dp.toPx(),
                            pathEffect = dashEffect
                        )
                        drawCircle(
                            color = primaryColor.copy(alpha = 0.18f * journalActionIndicatorProgress),
                            radius = (10.dp.toPx() * (0.72f + (0.28f * journalActionIndicatorProgress))),
                            center = Offset(actionX, actionMarkerY)
                        )
                        drawCircle(
                            color = primaryColor.copy(alpha = 0.96f),
                            radius = 4.5.dp.toPx(),
                            center = Offset(actionX, actionMarkerY)
                        )
                    }
                }

                // --- 7. CURSOR ---
                if (cursorX != null) {
                    drawMomentLine(hoverLineColor, cursorX, 1.5.dp.toPx())
                    drawDashboardCursorMarkers(cursorMarkers, cursorMarkerSurface)
                }
                } finally { android.os.Trace.endSection() }
            }

            // --- JOURNAL MARKERS AND SENSOR LABELS OVERLAY ---
            if (overlayJournalMarkers.isNotEmpty() || labels.isNotEmpty()) {
                ChartPlotOverlayScope {
                    // The zoom the journal's marks are laid out for. It follows the chart's own 350 ms
                    // after a zoom settles, so a pinch doesn't relayout them on every frame.
                    var journalChipLayoutZoom by remember { mutableLongStateOf(visibleDurationState.longValue) }
                    LaunchedEffect(Unit) {
                        snapshotFlow { visibleDurationState.longValue }.collectLatest { target ->
                            kotlinx.coroutines.delay(350L)
                            journalChipLayoutZoom = target
                        }
                    }
                    val safeExpandedProgress = readSafeExpandedProgress()
                    val overlayDensity = LocalDensity.current
                    val density = overlayDensity.density
                    val chartHeightPx = (
                        constraints.maxHeight.toFloat() -
                            readChartUnderlayBottomPx() -
                            readPreviewWindowReservedPx() -
                            bottomAxisHeightPx -
                            readChartPlotBottomGapPx()
                        ).coerceAtLeast(1f)
                    val centerTime = centerTimeState.longValue
                    val visibleDuration = visibleDurationState.longValue
                    val animatedVisibleDuration = animatedVisibleDurationState.value
                    val overlayRightPaddingPx = if (hasPredictionOverlay) {
                        0f
                    } else {
                        16f * density * safeExpandedProgress
                    }
                    val overlayDataWidthPx = (constraints.maxWidth.toFloat() - overlayRightPaddingPx).coerceAtLeast(1f)
                    val overlayDuration = animatedVisibleDuration.coerceAtLeast(minDuration.toFloat())
                    val overlayDurationMillis = overlayDuration.toLong()
                    val overlayViewportStart = centerTime - overlayDurationMillis / 2
                    val overlayViewportEnd = centerTime + overlayDurationMillis / 2
                    val journalChipMinTopPx = with(overlayDensity) { 8.dp.toPx() }
            val activityRibbonY = with(overlayDensity) { activityRibbonCenter.toPx() }
            val activityRibbonFits = chartHeightPx >= with(LocalDensity.current) { activityRibbonBottom.toPx() }
            val activityChipTop = with(LocalDensity.current) { activityRibbonChipTop.toPx() }
            val fingerstickLiftPx = with(LocalDensity.current) { 48.dp.toPx() }
            val journalChipSideOffsetPx = with(LocalDensity.current) { 10.dp.toPx() }
            val eventBaseTopPx = (chartHeightPx - with(LocalDensity.current) { 44.dp.toPx() }).coerceAtLeast(journalChipMinTopPx)
            val eventRailOverlayY = (chartHeightPx - with(LocalDensity.current) { 10.dp.toPx() })
                .coerceAtLeast(with(LocalDensity.current) { 8.dp.toPx() })
            val insulinLabelGapPx = with(LocalDensity.current) { 34.dp.toPx() }
            val insulinBandHeightPx = with(LocalDensity.current) { insulinBandHeightFor(chartHeightPx) }
            val journalCurveDensity = LocalDensity.current
            fun insulinCurveHeightFor(amount: Float?): Float =
                with(journalCurveDensity) { insulinSeparateCurveHeight(amount, chartHeightPx) }
            val connectorStrokePx = with(LocalDensity.current) { INSULIN_SECONDARY_LINE_WIDTH_DP.dp.toPx() }
            val connectorUnderlapPx = with(LocalDensity.current) { 8.dp.toPx() }
            val insulinConnectorY = chartHeightPx - with(LocalDensity.current) { 1.dp.toPx() }

            // Chip geometry, measured rather than assumed: the label pill, and the touch-sized
            // box it is centred in.
            val journalChipTextStyle = MaterialTheme.typography.labelMedium
            val journalChipMacroStyle = MaterialTheme.typography.labelSmall
            val hasMealMacros = remember(journalMarkers) { journalMarkers.any { it.mealMacros != null } }
            val journalChipTextMeasurer = rememberTextMeasurer()
            val journalChipContext = LocalContext.current
            val journalChipDensity = LocalDensity.current
            val journalChipWidthCache = remember(journalChipTextStyle, journalChipMacroStyle, journalChipDensity) {
                HashMap<Pair<String, Boolean>, Float>()
            }
            fun journalChipTextWidth(text: String, macro: Boolean = false): Float = journalChipWidthCache.getOrPut(text to macro) {
                if (journalChipWidthCache.size > 256) journalChipWidthCache.clear()
                val style = if (macro) journalChipMacroStyle else journalChipTextStyle
                journalChipTextMeasurer.measure(text, style = style, maxLines = 1).size.width.toFloat()
            }
            val journalChipPillHeightPx = remember(journalChipTextStyle, journalChipDensity) {
                journalChipTextMeasurer.measure("0", style = journalChipTextStyle, maxLines = 1).size.height +
                    with(journalChipDensity) { 10.dp.toPx() }
            }
            val journalChipMacroHeightPx = remember(journalChipMacroStyle, journalChipDensity) {
                journalChipTextMeasurer.measure("0", style = journalChipMacroStyle, maxLines = 1).size.height.toFloat()
            }
            val journalChipTouchPx = with(journalChipDensity) { 48.dp.toPx() }
            fun journalChipInsetY(height: Float) = ((journalChipTouchPx - height) / 2f).coerceAtLeast(0f)
            val journalChipPillInsetYPx = journalChipInsetY(journalChipPillHeightPx)
            val journalChipChromePx = with(journalChipDensity) { (8.dp + 14.dp + 6.dp + 8.dp).toPx() }
            val journalChipMaxTextPx = with(journalChipDensity) { 88.dp.toPx() }
            val journalChipMaxMacroPx = with(journalChipDensity) { 104.dp.toPx() }
            val widestJournalChipPx = journalChipChromePx + maxOf(
                journalChipMaxTextPx,
                journalChipMaxMacroPx
            )
            val journalChipMaxTopPx = (chartHeightPx - with(journalChipDensity) { 34.dp.toPx() })
                .coerceAtLeast(journalChipMinTopPx)
            fun journalChipWidth(label: String, macros: String?): Float {
                val labelWidth = journalChipTextWidth(label).coerceAtMost(journalChipMaxTextPx)
                val macroWidth = macros?.let {
                    journalChipTextWidth(it, macro = true).coerceAtMost(journalChipMaxMacroPx)
                } ?: 0f
                return journalChipChromePx + maxOf(labelWidth, macroWidth) + 1f
            }
            // Only meal slots can grow to show a macro line, including on a collapsed pile.
            fun journalChipReservedHeight(marker: JournalChartMarker) =
                if (hasMealMacros && marker.type == JournalEntryType.CARBS) {
                    journalChipPillHeightPx + journalChipMacroHeightPx
                } else journalChipPillHeightPx
            val journalChipGapPx = with(LocalDensity.current) { 4.dp.toPx() }
            val journalChipNudgePx = with(LocalDensity.current) { 12.dp.toPx() }
            val journalChipDotClearPx = with(LocalDensity.current) { 5.dp.toPx() }
            val journalChipLayoutSpec = JournalChipLayout.Spec(
                chipHeight = journalChipPillHeightPx,
                sideOffset = journalChipSideOffsetPx,
                rowStep = journalChipPillHeightPx + journalChipGapPx,
                nudgeStep = journalChipNudgePx,
                gap = journalChipGapPx,
                minX = 0f,
                maxX = overlayDataWidthPx,
                minTop = journalChipMinTopPx + journalChipPillInsetYPx,
                maxTop = journalChipMaxTopPx + journalChipPillInsetYPx,
                peek = with(LocalDensity.current) { 12.dp.toPx() },
                repeatReach = widestJournalChipPx
            )

            // Entries just past either edge keep their chips, so a chip glides off the screen
            // with the chart instead of vanishing the moment its entry's time leaves the view.
            val journalChipReachPx = journalChipSideOffsetPx + widestJournalChipPx +
                journalChipLayoutSpec.maxNudge * journalChipNudgePx
            val journalChipReachMillis = (journalChipReachPx * overlayDuration / overlayDataWidthPx).toLong()
            // Pre-filter and pre-sort once per marker list change instead of on every pan pixel.
            val sortedOverlayMarkers = remember(overlayJournalMarkers) {
                overlayJournalMarkers
                    .filter { it.type != JournalEntryType.TEMP_BASAL }
                    .sortedWith(compareBy({ it.timestamp }, { it.entryId }))
            }
            val chipMotion = remember { HashMap<Long, ChartLabelMotion<JournalChipSpot>>() }
            val chipShownLastFrame = remember { HashSet<Long>() }
            // Temp basal is drawn only as its icicle: AAPS sets one every few minutes, and a
            // chip for each would bury the curve.
            val anchoredChips = ArrayList<Pair<JournalChartMarker, Long>>()
            for (i in sortedOverlayMarkers.indices) {
                val marker = sortedOverlayMarkers[i]
                val anchorTime = marker.chipAnchorTime(overlayViewportStart, overlayViewportEnd, journalChipReachMillis)
                if (anchorTime != null) {
                    anchoredChips.add(marker to anchorTime)
                }
            }
            if (anchoredChips.isEmpty()) {
                chipShownLastFrame.clear()
                chipMotion.clear()
                if (labels.isEmpty()) return@ChartPlotOverlayScope
            }
            val renderedYMin = readRenderedYMin()
            val renderedYMax = readRenderedYMax()
            fun overlayTraceValueToY(value: Float): Float {
                val range = (renderedYMax - renderedYMin).takeIf { it > 0.001f } ?: 1f
                return chartHeightPx - ((value - renderedYMin) / range) * chartHeightPx
            }
            val overlayValueToY: (Float) -> Float = { value ->
                overlayTraceValueToY(value).coerceIn(0f, chartHeightPx)
            }
            val headerObstacles = listOfNotNull(
                insulinHeaderBoundsState.value,
                dateHeaderBoundsState.value,
                accessoryHeaderBoundsState.value,
                heartRateHeaderBoundsState.value,
            )
            fun markerOverlayY(marker: JournalChartMarker): Float? {
                overlayDensity.activityMarkerRibbonY(marker, chartHeightPx)?.let { return it }
                return marker.chartGlucoseValue
                    ?.let(overlayValueToY)
                    ?.takeIf { it.isFinite() }
                    ?: marker.chartYFraction
                        ?.let { fraction -> chartHeightPx - (fraction.coerceIn(0f, 1f) * chartHeightPx) }
                        ?.takeIf { it.isFinite() }
                        ?.coerceIn(0f, chartHeightPx)
            }
            val chipMarkers = anchoredChips.map { it.first }
            val chipAnchorXs = anchoredChips.map { (_, anchorTime) ->
                overlayDataWidthPx * ((anchorTime - overlayViewportStart).toFloat() / overlayDuration)
            }
            fun journalChipBaseTop(marker: JournalChartMarker): Float = when (marker.type) {
                JournalEntryType.FINGERSTICK ->
                    ((marker.chartGlucoseValue?.let(overlayValueToY) ?: eventBaseTopPx) - fingerstickLiftPx)
                        .coerceIn(journalChipMinTopPx, journalChipMaxTopPx)
                JournalEntryType.INSULIN ->
                    (chartHeightPx - insulinLabelGapPx - if (insulinStyle == InsulinChartStyle.SEPARATE) {
                        insulinCurveHeightFor(marker.amount)
                    } else {
                        insulinBandHeightPx
                    }).coerceAtLeast(journalChipMinTopPx)
                else -> if (overlayDensity.activityMarkerRibbonY(marker, chartHeightPx) != null) {
                    activityChipTop.coerceIn(journalChipMinTopPx, journalChipMaxTopPx)
                } else {
                    ((markerOverlayY(marker) ?: eventBaseTopPx) - fingerstickLiftPx)
                        .coerceIn(journalChipMinTopPx, journalChipMaxTopPx)
                }
            }

            // Each chip takes the cheapest free spot near its entry: its own height to the right
            // first, then the other side, a row up or down, or nudged further out. A chip keeps
            // last frame's spot while it stays free, so panning never reshuffles them. Those
            // spots are forgotten once a zoom settles, so the layout then tidies up for the
            // new scale in one animated step.
            val journalChipLastSlots = remember(journalChipLayoutZoom) { HashMap<Long, JournalChipSlot>() }
            // Which chip's pile each chip joined, so fronts and layers hold still from frame to frame.
            val journalChipLastTucks = remember(journalChipLayoutZoom) { HashMap<Long, Long>() }
            // How wide each pile front's total was last frame, so it is laid out with room for it.
            val journalChipLastTotalWidths = remember(journalChipLayoutZoom) { HashMap<Long, Float>() }
            fun chipLabel(marker: JournalChartMarker): String {
                val localized = when (marker.type) {
                    JournalEntryType.ACTIVITY -> marker.durationMinutes?.let {
                        journalChipContext.getString(R.string.minutes_short_format, it)
                    }
                    else -> marker.amount?.let { journalMarkerAmountText(marker.type, it, journalChipContext) }
                }
                return localized ?: marker.detailText.ifBlank { marker.title.take(10) }
            }
            val chipLabels = remember(chipMarkers, chartLocale, journalChipContext) {
                chipMarkers.map(::chipLabel)
            }
            val chipMacros = remember(chipMarkers, chartLocale, journalChipContext) {
                chipMarkers.map { journalMealMacroText(it.mealMacros, compact = true, context = journalChipContext) }
            }
            val chipWidths = chipLabels.mapIndexed { index, label ->
                journalChipWidth(label, chipMacros[index])
            }
            // Compact overlapping preferred label rectangles before the solver spreads them
            // across the curve. Keep the ordinary icon chips and their existing totals,
            // counts and tap-to-spread interaction; there is no separate rail or dot legend.
            val densityPileOfEntry = remember(
                sortedOverlayMarkers, journalChipLayoutZoom, overlayDataWidthPx, chartHeightPx,
                journalChipTextStyle, journalChipMacroStyle, journalChipDensity, renderedYMin, renderedYMax, insulinStyle,
                chartLocale
            ) {
                val entries = sortedOverlayMarkers
                val leaders = JournalChipDensity.leaders(
                    entries.map { marker ->
                        val label = chipLabel(marker)
                        val macros = journalMealMacroText(marker.mealMacros, compact = true, context = journalChipContext)
                        val mergeKey = when {
                            marker.amount == null || !marker.amount.isFinite() -> null
                            marker.type == JournalEntryType.CARBS || marker.type == JournalEntryType.INSULIN -> journalChipKind(marker)
                            else -> null
                        }
                        JournalChipDensity.Entry(
                            marker.timestamp,
                            journalChipWidth(label, macros),
                            mergeKey,
                            journalChipBaseTop(marker) + journalChipPillInsetYPx,
                            height = journalChipReservedHeight(marker),
                            isMeal = marker.type == JournalEntryType.CARBS
                        )
                    },
                    journalChipLayoutZoom, overlayDataWidthPx, journalChipPillHeightPx, journalChipGapPx
                )
                entries.indices.associate { entries[it].entryId to entries[leaders[it]].entryId }
            }
            // Entries showing the same thing closer together than a few dp can't be told apart on
            // screen, as with a loop's equal doses on a wide zoom; the later ones fold behind the
            // first instead of each claiming a spot. Different values fold only in the dense
            // additive piles above. The steps are fixed in time, so panning never regroups them,
            // except that an entry still on screen never folds into one that has left it.
            val journalChipFoldMillis = (with(LocalDensity.current) { 4.dp.toPx() } * journalChipLayoutZoom / overlayDataWidthPx.coerceAtLeast(1f))
                .toLong()
                .coerceAtLeast(1L)
            val chipFoldInto = arrayOfNulls<Int>(chipMarkers.size)
            run {
                val firstInStep = HashMap<Triple<Any, String, Long>, Int>()
                chipMarkers.forEachIndexed { index, marker ->
                    val step = Triple(journalChipKind(marker), chipLabels[index], Math.floorDiv(marker.timestamp, journalChipFoldMillis))
                    val first = firstInStep[step]
                    if (first == null || (chipAnchorXs[first] < 0f && chipAnchorXs[index] >= 0f)) {
                        firstInStep[step] = index
                    } else {
                        chipFoldInto[index] = first
                    }
                }
            }
            // Rebase a pile onto its first on-screen member when its original leader leaves
            // the viewport, so visible totals never hide behind an off-screen chip.
            JournalChipDensity.foldInViewport(
                chipMarkers.map { densityPileOfEntry[it.entryId] ?: it.entryId }, chipAnchorXs, chipFoldInto
            )
            val chipIndexOfEntry = HashMap<Long, Int>(chipMarkers.size * 2)
            chipMarkers.forEachIndexed { index, marker -> chipIndexOfEntry[marker.entryId] = index }
            val activityRibbonObstacles = if (activityRibbonFits && (
                activityIntervals.any { (start, end) -> start < overlayViewportEnd && end > overlayViewportStart } ||
                    activityStepRuns.any { it.first().start < overlayViewportEnd && it.last().end > overlayViewportStart }
                )
            ) {
                val halfTrace = with(journalChipDensity) { 8.dp.toPx() }
                listOf(JournalChipBox(0f, activityRibbonY - halfTrace, overlayDataWidthPx, activityRibbonY + halfTrace))
            } else {
                emptyList()
            }
            val chartObstacles = headerObstacles + activityRibbonObstacles
            val chipPlacements = JournalChipLayout.place(
                chipMarkers.mapIndexed { index, marker ->
                    JournalChipRequest(
                        anchorX = chipAnchorXs[index],
                        baseTop = journalChipBaseTop(marker) + journalChipPillInsetYPx,
                        width = maxOf(chipWidths[index], journalChipLastTotalWidths[marker.entryId] ?: 0f),
                        previous = journalChipLastSlots[marker.entryId],
                        // Chips showing the same thing may tuck behind one another.
                        stackKey = journalChipKind(marker) to chipLabels[index],
                        foldInto = chipFoldInto[index],
                        previousTuck = journalChipLastTucks[marker.entryId]
                            ?.let(chipIndexOfEntry::get)
                            ?.let(::JournalChipTuck),
                        // Keep each insulin, carbs and notes in separate piles.
                        kind = journalChipKind(marker),
                        height = journalChipReservedHeight(marker)
                    )
                },
                journalChipLayoutSpec,
                // Chips keep off the entries' own dots, so none hides a marker.
                obstacles = chipMarkers.indices.mapNotNull { index ->
                    val marker = chipMarkers[index]
                    if (marker.type == JournalEntryType.INSULIN) return@mapNotNull null
                    val dotY = markerOverlayY(marker) ?: eventRailOverlayY
                    val x = chipAnchorXs[index]
                    JournalChipBox(x - journalChipDotClearPx, dotY - journalChipDotClearPx, x + journalChipDotClearPx, dotY + journalChipDotClearPx)
                } + chartObstacles
            )
            if (journalChipLastSlots.size + journalChipLastTucks.size > chipMarkers.size * 2 + 64) {
                journalChipLastSlots.clear()
                journalChipLastTucks.clear()
            }
            chipMarkers.forEachIndexed { index, marker ->
                val placement = chipPlacements[index]
                val tuck = placement.tuck
                when {
                    placement.folded -> Unit
                    tuck != null -> {
                        journalChipLastTucks[marker.entryId] = chipMarkers[tuck.front].entryId
                        journalChipLastSlots.remove(marker.entryId)
                    }
                    else -> {
                        journalChipLastSlots[marker.entryId] = placement.slot
                        journalChipLastTucks.remove(marker.entryId)
                    }
                }
            }
            val chipBoxes = chipPlacements.map { it.box }
            val spreadObstacles = chipBoxes + chartObstacles

            // Where chips pile up, a repeat behind its twin or a chip with no free spot, the
            // pile's front shows how many chips it holds. The pile spreads apart while tapped or
            // hovered, each chip the way it already peeks out.
            val chipGroups = JournalChipLayout.piles(
                chipPlacements,
                minOverlapX = with(LocalDensity.current) { 12.dp.toPx() },
                minOverlapY = with(LocalDensity.current) { 8.dp.toPx() }
            )
            val chipGroupOf = HashMap<Long, IntArray>()
            chipGroups.forEach { group -> group.forEach { chipGroupOf[chipMarkers[it].entryId] = group } }

            // Hover opens a group like a tap does; a short grace keeps it open while the
            // pointer crosses from one chip to the next.
            var hoveredJournalChipId by remember { mutableStateOf<Long?>(null) }
            var hoverOpenJournalChipId by remember { mutableStateOf<Long?>(null) }
            LaunchedEffect(hoveredJournalChipId) {
                val hovered = hoveredJournalChipId
                if (hovered != null) {
                    hoverOpenJournalChipId = hovered
                } else {
                    kotlinx.coroutines.delay(160L)
                    hoverOpenJournalChipId = null
                }
            }
            // A hovered pile opens even while another is open from a tap; leaving it falls back
            // to the tapped one.
            val openChipPile = (hoverOpenJournalChipId?.let(chipGroupOf::get) ?: expandedJournalChipId?.let(chipGroupOf::get))
            // Only the top of a huge pile spreads; the rest stay counted on its front.
            val journalChipMaxSpread = 24
            fun spreadablePart(group: IntArray) = if (group.size > journalChipMaxSpread) group.copyOf(journalChipMaxSpread) else group
            val openChipGroup = openChipPile?.let(::spreadablePart)
            // The closed front reserves the total's width, but open labels show individual values.
            val openChipBoxes = if (openChipGroup == null) chipBoxes else chipBoxes.toMutableList().apply {
                openChipGroup.forEach { index ->
                    this[index] = this[index].withLabelWidth(
                        chipWidths[index], alignRight = chipPlacements[index].slot.side < 0
                    )
                }
            }
            val openSpreadObstacles = if (openChipGroup == null) spreadObstacles else openChipBoxes + chartObstacles
            val journalChipSpreadRadiusPx = with(LocalDensity.current) { 160.dp.toPx() }
            // A peek only shows the way a chip will go, so it looks for room close by and more
            // coarsely: it is worked out for every pile on every frame, and a full chart has
            // none to find.
            val journalChipPeekRadiusPx = with(LocalDensity.current) { 96.dp.toPx() }
            val journalChipPeekStepPx = with(LocalDensity.current) { 8.dp.toPx() }
            // Where each chip went the last time its pile spread, peeking or open, so a pile
            // spreads the same way from frame to frame while that room stays clear.
            val journalChipLastShifts = remember(journalChipLayoutZoom) { HashMap<Long, FloatArray>() }
            if (journalChipLastShifts.size > chipMarkers.size * 2 + 64) journalChipLastShifts.clear()
            fun spreadOf(group: IntArray, keep: Boolean = false, peeking: Boolean = false): JournalChipSpread {
                val members = spreadablePart(group)
                // A pile whose entries have all left the screen keeps peeking as it rides off.
                val offScreen = peeking && members.all { chipAnchorXs[it] !in 0f..overlayDataWidthPx }
                val spread = JournalChipLayout.spread(
                    boxes = if (peeking) spreadObstacles else openSpreadObstacles,
                    members = members,
                    minX = if (offScreen) -overlayDataWidthPx else 0f,
                    maxX = if (offScreen) overlayDataWidthPx * 2f else overlayDataWidthPx,
                    minTop = journalChipLayoutSpec.minTop,
                    maxTop = journalChipLayoutSpec.maxTop,
                    gapPx = journalChipGapPx,
                    ringStepPx = if (peeking) journalChipPeekStepPx else journalChipGapPx,
                    maxRadiusPx = if (peeking) journalChipPeekRadiusPx else journalChipSpreadRadiusPx,
                    maxBottom = chartHeightPx,
                    preferred = Array(members.size) { journalChipLastShifts[chipMarkers[members[it]].entryId] }
                )
                if (keep) {
                    members.forEachIndexed { slot, index ->
                        val id = chipMarkers[index].entryId
                        if (spread.stuck[slot]) journalChipLastShifts.remove(id) else journalChipLastShifts[id] = spread.shifts[slot]
                    }
                }
                return spread
            }
            // A pile too crowded to spread out here zooms in on its entries instead, while the
            // chart can still zoom; there they have room.
            val canZoomOntoChips = visibleDuration > minDuration
            fun zoomOntoPile(group: IntArray) {
                zoomChartOnto(
                    group.minOf { chipMarkers[it].timestamp },
                    group.maxOf { chipMarkers[it].timestamp }
                )
            }
            val chipSpreads = Array(chipMarkers.size) { Offset.Zero }
            // How many chips of the open pile found no clear spot, or were past the top of it,
            // so its front still counts them.
            var openChipGroupStuck = 0
            if (openChipPile != null && openChipGroup != null) {
                val spread = spreadOf(openChipPile, keep = true)
                openChipGroupStuck = spread.stuckCount + (openChipPile.size - openChipGroup.size)
                openChipGroup.forEachIndexed { slot, index ->
                    chipSpreads[index] = Offset(spread.shifts[slot][0], spread.shifts[slot][1])
                }
            }

            // While a pile is closed, the chips behind its front peek out dimmed, part of the way
            // toward where they go when it opens, so the pile shows which way it will spread.
            // A folded chip can't be told apart from its front, so it stays wholly behind.
            val compactChipFronts = chipGroups.filter { group -> group.any { chipPlacements[it].folded } }
                .mapTo(HashSet()) { it[0] }
            val chipPeeks = JournalChipLayout.peeks(
                chipBoxes,
                chipGroups.filter { openChipGroup == null || it[0] != openChipGroup[0] },
                journalChipLayoutSpec.visibleLayers,
                journalChipLayoutSpec.peek,
                // A compact total is one label. Do not rebuild a fan of dose labels behind it.
                mayPeek = { index ->
                    !chipPlacements[index].folded && chipPlacements[index].front !in compactChipFronts
                }
            ) { spreadOf(it, keep = true, peeking = true) }
            val chipPilePosition = IntArray(chipMarkers.size)
            chipGroups.forEach { group -> group.forEachIndexed { position, index -> chipPilePosition[index] = position } }

            // A closed pile of one insulin's doses, or of carbs, shows their total on its front
            // beside the count, so 2 U and 2 U read "4 U ×2". The front is laid out at last
            // frame's total width; a total wider than that, new this frame, grows away from the
            // entry, staying on the chart, until the next frame makes room for it.
            val chipShownLabels = chipLabels.toTypedArray()
            val chipShownMacros = chipMacros.toTypedArray()
            val chipShownDurations = Array(chipMarkers.size) { chipMarkers[it].durationMinutes }
            val chipShownWidths = FloatArray(chipMarkers.size) { openChipBoxes[it].right - openChipBoxes[it].left }
            val chipShownLefts = FloatArray(chipMarkers.size) { openChipBoxes[it].left }
            val chipTotalWidths = HashMap<Long, Float>()
            chipGroups.forEach { group ->
                val front = group[0]
                val summary = journalChipTotal(group.map { chipMarkers[it] }) ?: return@forEach
                val total = journalMarkerAmountText(chipMarkers[front].type, summary.amount, journalChipContext) ?: return@forEach
                val macros = journalMealMacroText(summary.mealMacros, compact = true, context = journalChipContext)
                val width = journalChipWidth(total, macros)
                chipTotalWidths[chipMarkers[front].entryId] = width
                // Open, the front also uses its own label width.
                if (openChipGroup?.contains(front) == true) return@forEach
                val laidOut = chipShownWidths[front]
                var left = chipShownLefts[front]
                if (width > laidOut && chipPlacements[front].slot.side < 0) left -= width - laidOut
                val shown = maxOf(width, laidOut)
                if (chipAnchorXs[front] in 0f..overlayDataWidthPx) left = left.coerceIn(0f, (overlayDataWidthPx - shown).coerceAtLeast(0f))
                chipShownLabels[front] = total
                chipShownMacros[front] = macros
                chipShownDurations[front] = summary.mealDuration
                chipShownWidths[front] = shown
                chipShownLefts[front] = left
            }
            journalChipLastTotalWidths.clear()
            journalChipLastTotalWidths.putAll(chipTotalWidths)

            // Every chip rests in the chart's own frame: x relative to its entry, so panning
            // moves it with the chart at once.
            val chipShownHeights = chipShownMacros.map {
                journalChipPillHeightPx + if (it != null) journalChipMacroHeightPx else 0f
            }
            val chipTargets = chipMarkers.indices.map { index ->
                val peek = chipPeeks[index]?.takeIf { openChipGroup?.contains(index) != true }
                Offset(chipShownLefts[index] - chipAnchorXs[index], chipBoxes[index].top) + chipSpreads[index] +
                    (peek?.let { Offset(it[0], it[1]) } ?: Offset.Zero)
            }
            // A chip springs only when it is given a new spot: another slot or layer, or another
            // way to peek or spread. The chart rescaling under it, or a pan's rounding, moves
            // the spot itself, and the chip follows that exactly instead of chasing it.
            val chipSpots = chipMarkers.indices.map { index ->
                val placement = chipPlacements[index]
                val shift = chipTargets[index] - Offset(chipShownLefts[index] - chipAnchorXs[index], chipBoxes[index].top)
                JournalChipSpot(placement.slot, chipMarkers[placement.front].entryId, placement.depth, shift.x.roundToInt(), shift.y.roundToInt())
            }
            // A chip that was not on the chart last frame starts at its resting spot rather than
            // flying in from wherever it was when it left.
            val chipMotions = chipMarkers.mapIndexed { index, marker ->
                if (marker.entryId !in chipShownLastFrame) chipMotion.remove(marker.entryId)
                chipMotion.getOrPut(marker.entryId) { ChartLabelMotion(chipSpots[index], chipTargets[index]) }
                    .also { it.moveTo(chipSpots[index], chipTargets[index]) }
            }
            chipShownLastFrame.clear()
            chipMarkers.mapTo(chipShownLastFrame) { it.entryId }
            chipMotion.keys.retainAll(chipShownLastFrame)
            // A chip wholly hidden behind its pile's front shows only as the front's
            // count, so it is left out until its pile opens; one still springing back after its
            // pile closes stays until it lands. Any chip that still shows is always there.
            val chipComposed = BooleanArray(chipMarkers.size) { index ->
                chipPilePosition[index] == 0 || chipPeeks[index] != null ||
                    openChipGroup?.contains(index) == true ||
                    !chipMotions[index].isSettled
            }

            if (labels.isNotEmpty()) {
                SensorLabelsOverlay(
                    labels, chartModel, overlayDataWidthPx, chartHeightPx,
                    timeX = { (it - overlayViewportStart).toFloat() / overlayDuration * overlayDataWidthPx },
                    valueY = ::overlayTraceValueToY,
                    paint = sensorLabelPaint,
                    foreground = labelInk,
                    obstacles = chartObstacles + chipMarkers.indices.mapNotNull { i ->
                        if (!chipComposed[i]) return@mapNotNull null
                        val left = chipAnchorXs[i] + chipTargets[i].x
                        val top = chipTargets[i].y
                        JournalChipBox(left, top, left + chipShownWidths[i], top + chipShownHeights[i])
                    },
                )
            }

            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(1.35f)
            ) {
                // The insulin band's outline at each insulin chip's dose, so its line can stop
                // there and drop straight down through the band to where the dose starts.
                val bandTopAt = HashMap<Long, Float>()
                if (insulinStyle != InsulinChartStyle.SEPARATE && insulinBandScale > 0f) {
                    val doseTimes = chipMarkers.filterIndexed { index, marker ->
                        marker.type == JournalEntryType.INSULIN &&
                            (chipComposed[index] || (chipComposed[chipPlacements[index].front] && chipAnchorXs[index] in 0f..overlayDataWidthPx))
                    }.map { it.timestamp }.distinct().sorted()
                    if (doseTimes.isNotEmpty()) {
                        val nearby = insulinDoses.filter { dose ->
                            dose.timestamp <= doseTimes.last() && dose.endMillis + dose.trailMillis >= doseTimes.first()
                        }
                        val outline = InsulinActivityStack.outline(nearby, insulinLayers.size, doseTimes.toLongArray())
                        doseTimes.forEachIndexed { i, time ->
                            bandTopAt[time] = insulinRateToY(outline[i], insulinBandScale, chartHeightPx, insulinBandHeightPx)
                        }
                    }
                }
                val connectorDedupePx = 4.dp.toPx()
                val drawnPileAnchors = HashMap<Int, MutableList<Offset>>()
                chipMarkers.forEachIndexed { index, marker ->
                    val targetIndex = if (chipComposed[index]) index else chipPlacements[index].front
                    if (!chipComposed[targetIndex]) return@forEachIndexed
                    val anchorX = chipAnchorXs[index]
                    if (targetIndex != index && anchorX !in 0f..overlayDataWidthPx) return@forEachIndexed
                    val position = chipMotions[targetIndex].position
                    val chipLeft = chipAnchorXs[targetIndex] + position.x
                    val chipRight = chipLeft + chipShownWidths[targetIndex]
                    val sourceY = when (marker.type) {
                        JournalEntryType.FINGERSTICK -> marker.chartGlucoseValue
                            ?.let(overlayValueToY)
                            ?.takeIf { it.isFinite() }
                            ?: eventRailOverlayY
                        JournalEntryType.INSULIN -> insulinConnectorY
                        else -> markerOverlayY(marker) ?: eventRailOverlayY
                    }
                    val anchorY = sourceY.coerceIn(0f, chartHeightPx)
                    val anchors = drawnPileAnchors.getOrPut(targetIndex) { ArrayList() }
                    if (targetIndex != index && anchors.any { kotlin.math.hypot(it.x - anchorX, it.y - anchorY) < connectorDedupePx }) {
                        return@forEachIndexed
                    }
                    anchors.add(Offset(anchorX, anchorY))
                    // The line tucks under the chip's near edge, whichever side of its entry
                    // the chip is on right now.
                    val edgeX = if (chipLeft + chipShownWidths[targetIndex] / 2f >= anchorX) {
                        chipLeft + connectorUnderlapPx
                    } else {
                        chipRight - connectorUnderlapPx
                    }
                    val connectorColor = Color(marker.accentColor).copy(alpha = INSULIN_SECONDARY_LINE_ALPHA)
                    val chipY = (position.y + chipShownHeights[targetIndex] / 2f).coerceIn(0f, chartHeightPx)
                    val activityEnd = marker.activityEnd
                    if (activityEnd != null) {
                        val endX = (activityEnd - overlayViewportStart).toFloat() / overlayDuration * overlayDataWidthPx
                        val (ribbonX, chipX) = activityConnectorX(
                            anchorX, endX, chipLeft, chipRight, connectorUnderlapPx,
                        )
                        val halfRibbonHeight = activityDurationHeight(ribbonIntensity(marker)).toPx() / 2f
                        val chipAbove = chipY < anchorY
                        val ribbonEdgeY = (anchorY + if (chipAbove) -halfRibbonHeight else halfRibbonHeight)
                            .coerceIn(0f, chartHeightPx)
                        val chipEdgeY = (chipY + (journalChipPillHeightPx / 2f - connectorUnderlapPx) *
                            if (chipAbove) 1f else -1f).coerceIn(0f, chartHeightPx)
                        drawLine(
                            color = connectorColor,
                            start = Offset(ribbonX, ribbonEdgeY),
                            end = Offset(chipX, chipEdgeY),
                            strokeWidth = connectorStrokePx,
                            cap = StrokeCap.Round
                        )
                        return@forEachIndexed
                    }
                    val bandTop = bandTopAt[marker.timestamp]?.takeIf { marker.type == JournalEntryType.INSULIN }
                    if (bandTop != null && bandTop < anchorY - connectorStrokePx && chipY < bandTop) {
                        // To the band's top at the dose's time, then straight down through the
                        // band, so the line marks where in the insulin the dose starts.
                        drawLine(
                            color = connectorColor,
                            start = Offset(anchorX, bandTop),
                            end = Offset(edgeX, chipY),
                            strokeWidth = connectorStrokePx,
                            cap = StrokeCap.Round
                        )
                        drawLine(
                            color = connectorColor,
                            start = Offset(anchorX, bandTop),
                            end = Offset(anchorX, anchorY),
                            strokeWidth = connectorStrokePx,
                            cap = StrokeCap.Round
                        )
                    } else {
                        drawLine(
                            color = connectorColor,
                            start = Offset(anchorX, anchorY),
                            end = Offset(edgeX, chipY),
                            strokeWidth = connectorStrokePx,
                            cap = StrokeCap.Round
                        )
                    }
                }
            }

            chipMarkers.forEachIndexed { index, marker ->
                if (!chipComposed[index]) return@forEachIndexed
                val anchorX = chipAnchorXs[index]
                val motion = chipMotions[index]
                val spot = chipSpots[index]
                val inOpenGroup = openChipGroup?.contains(index) == true
                val group = chipGroupOf[marker.entryId]
                val placement = chipPlacements[index]
                // The front of a closed pile counts the chips it hides, itself included; those
                // it hides are left to it for screen readers until the pile opens. Open, it
                // still counts any that found no room to spread into.
                val isPileFront = group != null && group[0] == index
                val stackCount = when {
                    !isPileFront -> 0
                    !inOpenGroup -> group!!.size
                    openChipGroupStuck > 0 -> openChipGroupStuck + 1
                    else -> 0
                }
                val hiddenInPile = group != null && group[0] != index && !inOpenGroup
                val widthPx = chipShownWidths[index]
                val exercise = exerciseByChipId[marker.entryId]
                val providerOnly = exercise != null && exercise.entryId == null
                val hasChipAction = !providerOnly || group != null && !inOpenGroup
                val touchInsetX = if (hasChipAction) ((journalChipTouchPx - widthPx) / 2f).coerceAtLeast(0f) else 0f
                val activityDescription = exercise?.label ?: ribbonIntensity(marker)?.let {
                    "${marker.title} · ${stringResource(it.labelRes())}"
                }
                key(marker.entryId) {
                    LaunchedEffect(spot) { motion.settle() }
                    JournalMarkerChip(
                        marker = marker,
                        label = chipShownLabels[index],
                        macros = chipShownMacros[index],
                        mealDuration = chipShownDurations[index],
                        activePointerIds = activeJournalMarkerPointers,
                        widthPx = widthPx,
                        stackCount = stackCount,
                        dimmed = hiddenInPile,
                        hiddenFromAccessibility = hiddenInPile,
                        icon = if (marker.type == JournalEntryType.ACTIVITY) {
                            activityChipIcon(exercise?.exerciseType, ribbonIntensity(marker))
                        } else {
                            null
                        },
                        modifier = Modifier
                            .then(if (activityDescription != null) Modifier.semantics { contentDescription = activityDescription } else Modifier)
                            .align(Alignment.TopStart)
                            // Each layer of a pile sits under the one above it, and a front with
                            // a count over its neighbours so the count stays clear. An open
                            // group, and any chip on its way to a new spot of its own, rides
                            // above the rest; a chip springing back into its pile stays under.
                            .zIndex(
                                if (inOpenGroup || (!hiddenInPile && !motion.isSettled)) {
                                    1.7f
                                } else {
                                    1.6f - placement.depth.coerceAtMost(50) * 0.001f + if (stackCount > 0) 0.0005f else 0f
                                }
                            )
                            .offset {
                                val position = motion.position
                                androidx.compose.ui.unit.IntOffset(
                                    x = (anchorX + position.x - touchInsetX).roundToInt(),
                                    y = (position.y - if (hasChipAction) journalChipInsetY(chipShownHeights[index]) else 0f).roundToInt()
                                )
                            },
                        onHoverChange = { hovering ->
                            if (hovering) {
                                hoveredJournalChipId = marker.entryId
                            } else if (hoveredJournalChipId == marker.entryId) {
                                hoveredJournalChipId = null
                            }
                        },
                        onClick = if (!hasChipAction) null else ({
                            val stuck = when {
                                group == null -> 0
                                inOpenGroup -> openChipGroupStuck
                                else -> spreadOf(group).stuckCount + (group.size - spreadablePart(group).size)
                            }
                            if (group != null && stuck > 0 && canZoomOntoChips && (!inOpenGroup || isPileFront)) {
                                expandedJournalChipId = marker.entryId
                                zoomOntoPile(group)
                            } else if (group != null && !inOpenGroup) {
                                expandedJournalChipId = marker.entryId
                            } else {
                                expandedJournalChipId = null
                                if (!providerOnly) onJournalMarkerClick?.invoke(marker.entryId)
                            }
                        })
                    )
                }
            }
                }
            }

            if (journalActionTimestamp != null && selectedPoint == null) {
                ChartPlotOverlayScope {
                    val safeExpandedProgress = readSafeExpandedProgress()
                    val overlayDensity = LocalDensity.current
                    val density = overlayDensity.density
                    val chartHeightPx = (
                        constraints.maxHeight.toFloat() -
                            readChartUnderlayBottomPx() -
                            readPreviewWindowReservedPx() -
                            bottomAxisHeightPx -
                            readChartPlotBottomGapPx()
                        ).coerceAtLeast(1f)
                    val renderedYMin = readRenderedYMin()
                    val renderedYMax = readRenderedYMax()
                    val centerTime = centerTimeState.longValue
                    val animatedVisibleDuration = animatedVisibleDurationState.value
                    val overlayRightPaddingPx = if (hasPredictionOverlay) 0f else 16f * density * safeExpandedProgress
                    val overlayDataWidthPx = (constraints.maxWidth.toFloat() - overlayRightPaddingPx).coerceAtLeast(1f)
                    val overlayDuration = animatedVisibleDuration.coerceAtLeast(minDuration.toFloat())
                    val overlayDurationMillis = overlayDuration.toLong()
                    val overlayViewportStart = centerTime - overlayDurationMillis / 2
                    val overlayViewportEnd = centerTime + overlayDurationMillis / 2
                    val journalActionChipYOffsetPx = with(overlayDensity) { (chartHeightPx - 34.dp.toPx()).coerceAtLeast(12.dp.toPx()) }
                    val journalActionDotInsetPx = with(overlayDensity) { 12.dp.toPx() }
                    val overlayValueToY: (Float) -> Float = { value ->
                        val range = (renderedYMax - renderedYMin).takeIf { it > 0.001f } ?: 1f
                        (chartHeightPx - ((value - renderedYMin) / range) * chartHeightPx).coerceIn(0f, chartHeightPx)
                    }
                    if (journalActionTimestamp in overlayViewportStart..overlayViewportEnd) {
                        val actionTimestamp = journalActionTimestamp
                    val xFraction = (actionTimestamp - overlayViewportStart).toFloat() / overlayDuration
                    val actionX = (overlayDataWidthPx * xFraction).coerceIn(0f, overlayDataWidthPx)
                    journalActionAnchor?.let { anchor ->
                        // Where the canvas draws the dot.
                        val actionY = journalActionDisplayValue
                            ?.let(overlayValueToY)
                            ?.takeIf { it.isFinite() }
                            ?.let { coerceChartYToDrawableRange(it, chartHeightPx, journalActionDotInsetPx) }
                            ?: coerceChartYToDrawableRange(chartHeightPx - journalActionDotInsetPx, chartHeightPx, journalActionDotInsetPx)
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .offset { androidx.compose.ui.unit.IntOffset(actionX.roundToInt(), actionY.roundToInt()) }
                                .size(0.dp)
                                .onGloballyPositioned { coordinates ->
                                    val dot = coordinates.positionOnScreen()
                                    anchor.dotOnScreen = dot
                                    anchor.ceilingOnScreen = dot.y - actionY
                                    anchor.floorOnScreen = dot.y + journalActionChipYOffsetPx - actionY
                                    anchor.opensLeft = xFraction > 0.56f
                                }
                        )
                    }
                    Surface(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .zIndex(1.45f)
                            .offset {
                                androidx.compose.ui.unit.IntOffset(
                                    x = actionX.toInt(),
                                    y = journalActionChipYOffsetPx.toInt()
                                )
                            }
                            .graphicsLayer { translationX = -size.width / 2f },
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.94f),
                        tonalElevation = 0.dp,
                        shadowElevation = 0.dp
                    ) {
                        // ui-guardrails: allow-begin offgrid_spacing - the journal time pill, sized with the journal chips beside it
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            // ui-guardrails: allow-end
                            Icon(
                                imageVector = Symbols.AccessTimeFilled,
                                contentDescription = null,
                                modifier = Modifier.size(12.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = rememberDisplayDateFormat(dateSkeleton = "")
                                    .format(java.util.Date(actionTimestamp)),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    }
                }
            }

            // --- DATE HEADER / IOB / ACCESSORY OVERLAY ---
            ChartPlotOverlayScope {
            val isToday = isTodayState.value
            val showHeaderDate = showHeaderDateState.value
            val headerDate = headerDateState.value
            val backdropAlpha = readBackdropAlpha()
            val now = System.currentTimeMillis()
            // The newest measured heart rate, where the date chip goes on past days: today's
            // chart only. Older than 15 minutes, it carries its age (Samsung Health syncs late).
            val currentHeartRateSample = if (effectiveHeartRateView.showsTooltip && isToday) {
                currentHeartRate(latestHeartRate, now)
            } else {
                null
            }

            val dateTextBaselinePx = chartHeaderTextBaseline(headerDate, backdropAlpha)
            val headerDateEndInset = androidx.compose.ui.unit.lerp(16.dp, backdropContentInset, backdropAlpha)

            val activeInsulinPillShown =
                activeInsulinSummary != null || activeCarbsGrams != null || stateDoseHint != null
            if (activeInsulinPillShown) {
                DisposableEffect(Unit) { onDispose { insulinHeaderBoundsState.value = null } }
                val summary = activeInsulinSummary
                val quantityLocale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0] ?: java.util.Locale.getDefault()
                val unitsLabel = { units: Float ->
                    if (units % 1f < 0.05f) {
                        String.format(quantityLocale, "%d", units.roundToInt())
                    } else {
                        String.format(quantityLocale, "%.1f", units)
                    }
                }
                val iobValue = summary?.let { stringResource(R.string.unit_insulin_value, unitsLabel(it.iobUnits)) }
                val eiobValue = summary?.let { stringResource(R.string.unit_insulin_value, unitsLabel(it.eiobUnits)) }
                val totalUnitsLabel = summary?.let { unitsLabel(it.totalUnits) }
                val remainingLabel = formatRemainingDuration(
                    LocalContext.current,
                    summary?.activeUntil?.minus(System.currentTimeMillis())
                )
                val doseHintAmount = remember(stateDoseHint?.kind, stateDoseHint?.amount, quantityLocale) {
                    stateDoseHint?.let { hint ->
                        NumberFormat.getNumberInstance(quantityLocale).apply {
                            minimumFractionDigits =
                                if (hint.kind == StateDoseHintKind.INSULIN) 1 else 0
                            maximumFractionDigits = minimumFractionDigits
                            isGroupingUsed = false
                        }.format(hint.amount)
                    }
                }
                val doseHintTargetLabel = stateDoseHint?.let { hint ->
                    if (isMmol) {
                        stringResource(
                            R.string.predictive_dose_target_value_mmol,
                            GlucoseFormatter.mgToMmol(hint.targetMgDl)
                        )
                    } else {
                        stringResource(R.string.predictive_dose_target_value_mgdl, hint.targetMgDl)
                    }
                }
                // Collapsed shows the bare amount and, where there is one, when the state it
                // is about arrives — a number with no time reads as "do this now", which is
                // only true of the insulin case. Expanded has room to name both.
                val doseHintLabel = if (stateDoseHint != null && doseHintAmount != null) {
                    val minutesAhead = stateDoseHint.minutesAhead?.takeIf { it > 0 }
                    when (stateDoseHint.kind) {
                        StateDoseHintKind.CARBS -> if (!isActiveInsulinExpanded) {
                            val amount = stringResource(R.string.unit_carbs_value, doseHintAmount)
                            if (minutesAhead != null) {
                                stringResource(R.string.dashboard_dose_hint_short_in, amount, minutesAhead)
                            } else {
                                stringResource(R.string.dashboard_dose_hint_short, amount)
                            }
                        } else if (minutesAhead != null && doseHintTargetLabel != null) {
                            stringResource(
                                R.string.dashboard_dose_hint_carbs_in,
                                doseHintAmount,
                                doseHintTargetLabel,
                                minutesAhead
                            )
                        } else if (doseHintTargetLabel != null) {
                            stringResource(
                                R.string.dashboard_dose_hint_carbs_below,
                                doseHintAmount,
                                doseHintTargetLabel
                            )
                        } else {
                            stringResource(R.string.dashboard_dose_hint_carbs, doseHintAmount)
                        }
                        StateDoseHintKind.INSULIN -> if (summary == null || isActiveInsulinExpanded) {
                            stringResource(R.string.dashboard_dose_hint_insulin, doseHintAmount)
                        } else {
                            stringResource(
                                R.string.dashboard_dose_hint_short,
                                stringResource(R.string.unit_insulin_value, doseHintAmount)
                            )
                        }
                    }
                } else null
                val activeInsulinCorner by animateDpAsState(
                    targetValue = if (isActiveInsulinExpanded) 24.dp else 16.dp,
                    animationSpec = activeInsulinMotionSpec(),
                    label = "activeInsulinCorner"
                )
                val activeInsulinShape = RoundedCornerShape(activeInsulinCorner)
                // Collapsed stays under half the chart so it never reaches the date chip;
                // expanded is allowed a little more room but still stops short of it.
                val activeInsulinMaxWidth = maxWidth * if (isActiveInsulinExpanded) {
                    ACTIVE_INSULIN_EXPANDED_MAX_WIDTH_FRACTION
                } else {
                    ACTIVE_INSULIN_MAX_WIDTH_FRACTION
                }
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(start = 12.dp)
                        .chartHeaderBaseline(dateTextBaselinePx.roundToInt())
                        .widthIn(max = activeInsulinMaxWidth)
                        .onSizeChanged { activeInsulinPillWidthPxState.intValue = it.width }
                        .zIndex(1.6f)
                        .clip(activeInsulinShape)
                        .clickable(enabled = summary != null || activeCarbsGrams != null) { isActiveInsulinExpanded = !isActiveInsulinExpanded },
                    shape = activeInsulinShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.96f),
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp
                ) {
                    Column(
                        modifier = Modifier
                            .onGloballyPositioned { insulinHeaderBoundsState.value = headerBounds(it) }
                            .animateContentSize(animationSpec = activeInsulinMotionSpec())
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        // Expanding spells the abbreviations out in place instead of
                        // repeating the same two numbers in a second block below.
                        if (iobValue != null) {
                            if (isActiveInsulinExpanded) {
                                Text(
                                    text = stringResource(R.string.dashboard_iob_full, iobValue),
                                    style = MaterialTheme.typography.labelLargeEmphasized
                                )
                                if (showEiob && eiobValue != null) {
                                    Text(
                                        text = stringResource(R.string.dashboard_eiob_full, eiobValue),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            } else {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.Bottom
                                ) {
                                    Text(
                                        text = stringResource(R.string.dashboard_iob_short, iobValue),
                                        style = MaterialTheme.typography.labelLargeEmphasized,
                                        maxLines = 1
                                    )
                                    if (showEiob && eiobValue != null) {
                                        Text(
                                            text = stringResource(R.string.dashboard_eiob_short, eiobValue),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                        activeCarbsGrams?.let { grams ->
                            val carbsValue = stringResource(R.string.unit_carbs_value, unitsLabel(grams))
                            Text(
                                text = if (isActiveInsulinExpanded) {
                                    stringResource(R.string.dashboard_cob_full, carbsValue)
                                } else {
                                    stringResource(R.string.journal_cob_value, carbsValue)
                                },
                                style = MaterialTheme.typography.labelLargeEmphasized
                            )
                        }
                        // The hint, or — collapsed and with nothing to suggest — how long the
                        // insulin still runs. Not both on one collapsed line: the hint already
                        // carries its own time, and the card is under half the chart wide.
                        // Expanded states the end time in full below either way.
                        if (doseHintLabel != null) {
                            Text(
                                text = doseHintLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = if (isActiveInsulinExpanded) 2 else 1
                            )
                        } else if (remainingLabel != null && !isActiveInsulinExpanded) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Symbols.AccessTimeFilled,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = remainingLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }
                        if (isActiveInsulinExpanded && summary != null && totalUnitsLabel != null) {
                            Text(
                                text = stringResource(
                                    R.string.journal_active_insulin_summary,
                                    summary.activeEntryCount,
                                    totalUnitsLabel,
                                    formatUiPercent(summary.weightedActivityPercent.toFloat())
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            summary.activeUntil?.let { activeUntil ->
                                Text(
                                    text = stringResource(
                                        R.string.journal_active_insulin_until,
                                        rememberDisplayDateFormat(dateSkeleton = "")
                                            .format(java.util.Date(activeUntil))
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (activeInsulinFromRemote) {
                                Text(
                                    text = stringResource(R.string.journal_iob_source_remote),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            // Header-line control (voice readings): after the IOB pill, on the date chip's
            // line and height, so it overlays the plot instead of pushing it down.
            headerAccessory?.let { accessory ->
                val headerDensity = LocalDensity.current
                val activeInsulinPillWidthPx = activeInsulinPillWidthPxState.intValue
                val headerDateWidthPx = headerDateWidthPxState.intValue
                val heartRateChipWidthPx = heartRateChipWidthPxState.intValue
                val afterPill = if (activeInsulinPillShown && activeInsulinPillWidthPx > 0) {
                    with(headerDensity) { activeInsulinPillWidthPx.toDp() } + 8.dp
                } else {
                    0.dp
                }
                val beforeDate = if (showHeaderDate) {
                    with(headerDensity) { headerDateWidthPx.toDp() } + headerDateEndInset + 8.dp
                } else if (currentHeartRateSample != null) {
                    // The heart rate chip takes the date chip's place on today's chart.
                    with(headerDensity) { heartRateChipWidthPx.toDp() } + headerDateEndInset + 8.dp
                } else {
                    0.dp
                }
                // Sharing the line, it shrinks to its glyph; it steps aside only when even
                // that would touch the date (a past day with an IOB pill on a narrow screen).
                val compact = activeInsulinPillShown || showHeaderDate || currentHeartRateSample != null
                if (maxWidth - 12.dp - afterPill - beforeDate >= 40.dp) Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(
                            start = 12.dp + afterPill,
                            top = androidx.compose.ui.unit.lerp(16.dp, 0.dp, backdropAlpha)
                        )
                        .zIndex(1.6f)
                ) {
                    DisposableEffect(Unit) { onDispose { accessoryHeaderBoundsState.value = null } }
                    Box(Modifier.onGloballyPositioned { accessoryHeaderBoundsState.value = headerBounds(it) }) {
                        accessory(compact)
                    }
                }
            }
            }

            selectedPoint?.let { point ->
                ChartPlotOverlayScope {
                val safeExpandedProgress = readSafeExpandedProgress()
                val density = LocalDensity.current.density
                val overlayRightPaddingPx = if (hasPredictionOverlay) 0f else 16f * density * safeExpandedProgress
                val overlayDataWidthPx = (constraints.maxWidth.toFloat() - overlayRightPaddingPx).coerceAtLeast(1f)
                val centerTime = centerTimeState.longValue
                val animatedVisibleDuration = animatedVisibleDurationState.value
                val overlayDuration = animatedVisibleDuration.coerceAtLeast(minDuration.toFloat())
                val overlayDurationMillis = overlayDuration.toLong()
                val overlayViewportStart = centerTime - overlayDurationMillis / 2
                val chartUnderlayBottomIntPx = readChartUnderlayBottomIntPx()
                val previewWindowReservedIntPx = readPreviewWindowReservedIntPx()
                val labelsLiftPx = readLabelsLiftPx()
                // Calculate X position to follow cursor
                val xFraction = (point.timestamp - overlayViewportStart).toFloat() / overlayDuration
                // Clamp horizontal position to keep card on screen (assuming approx card width ~120dp)
                // We use specific offsets in standard DP
                val cardXOffset = (overlayDataWidthPx * xFraction).coerceIn(0f, overlayDataWidthPx)

                // Resolve Colors matching Graph Lines

                // --- COLORS & STYLING ---
                // MATCH GRAPH COLORS EXACTLY
                val textPrimaryColor = MaterialTheme.colorScheme.primary
                val textSecondaryColor = MaterialTheme.colorScheme.onSurfaceVariant

                // Capture Theme Colors outside non-composable builder
                val onSurfaceVariantColor = MaterialTheme.colorScheme.onSurfaceVariant

                // User Feedback: "same color as graph bg" -> Use distinct colors.
                // Info Card: Standard SurfaceContainer (Distinct from base Surface)
                // --- COLORS & STYLING ---
                // MATCH "Current Status Card" (Top Card, lines 500-503) EXACTLY
                // Top Card uses: colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                // Default Card Shape is usually Medium (12.dp) in M3.

                val statusCardColor = MaterialTheme.colorScheme.primaryContainer
                val statusContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                val cardShape = RoundedCornerShape(12.dp) // M3 standard card corner radius

                // AXIS TEXT MATCHING
                val axisFontSize = 12.sp

                // Compute calibrated value for tooltip
                val isRawModeTT = renderViewMode == 1 || renderViewMode == 3
                val calibratedValueTT = chartModel.primary?.valueAt(point.timestamp)
                    ?.takeIf { it.isFinite() && it > 0.1f }
                    ?.takeIf { hasCalibration || it != (if (isRawModeTT) point.rawValue else point.value) }
                val dvs = getDisplayValues(point, renderViewMode, unit, calibratedValueTT)
                // Peer rows read what the peer's line drew — calibrated, smoothed,
                // recorded — not the sensor's own point from before any of that.
                val tooltipPeerRows = chartModel.peers.mapNotNull { series ->
                    val cursor = series.cursorAt(point.timestamp) ?: return@mapNotNull null
                    val source = peerChartSeries.firstOrNull { it.sensorId == series.sensorId }
                        ?.points
                        ?.let { tk.glucodata.chart.nearestInMinuteOf(it, point.timestamp) { p -> p.timestamp } }
                        ?: return@mapNotNull null
                    val peerIsRaw = series.viewMode == 1 || series.viewMode == 3
                    val calibrated = cursor.line?.value
                        ?.takeIf { it.isFinite() && it > 0.1f }
                        ?.takeIf {
                            peerHasCalibration[series.sensorId] == true ||
                                it != (if (peerIsRaw) source.rawValue else source.value)
                        }
                    val values = getDisplayValues(source, series.viewMode, unit, calibrated)
                    if (SensorIdentity.matches(point.sensorSerial, series.sensorId) && dvs.coversTooltipValues(values)) {
                        return@mapNotNull null
                    }
                    TooltipPeerRow(Color(series.colorArgb), values)
                }

                // --- 1. INFO CARD (Top) ---
                // "Current Status Card styling" -> primaryContainer
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .zIndex(2f) // Above calibration tooltips
                        // 1. Move to Cursor X, Fixed Y
                        .offset {
                            androidx.compose.ui.unit.IntOffset(
                                x = cardXOffset.toInt(),
                                y = scrubValueLabelOffsetDp.dp.roundToPx()
                            )
                        }
                        // 2. Center
                        .graphicsLayer { translationX = -size.width / 2f }
                        .widthIn(min = 48.dp)
                        .clip(cardShape) // Clip ripple to match rounded corners
                        .pointerInput(overlayDataWidthPx) {
                            detectDragGestures(
                                onDragStart = {
                                    cancelAutoScroll()
                                    isUserInteracting = true
                                    markProgrammaticViewportChange()
                                },
                                onDragEnd = {
                                    isUserInteracting = false
                                    lastInteractionTimestamp = System.currentTimeMillis()
                                },
                                onDragCancel = {
                                    isUserInteracting = false
                                    lastInteractionTimestamp = System.currentTimeMillis()
                                }
                            ) { change, dragAmount ->
                                if (abs(dragAmount.x) >= abs(dragAmount.y)) {
                                    change.consume()
                                    panViewportByPixels(dragAmount.x, overlayDataWidthPx)
                                }
                            }
                        }
                        .pointerInput(constraints.maxHeight) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = { isAdjustingScrubLabel = true },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    val minOffset = 8f
                                    val effectiveHeight =
                                        (constraints.maxHeight - chartUnderlayBottomIntPx - previewWindowReservedIntPx).coerceAtLeast(
                                            56.dp.roundToPx()
                                        )
                                    val maxOffset =
                                        ((effectiveHeight - 56.dp.roundToPx()) / density).coerceAtLeast(
                                            minOffset
                                        )
                                    scrubValueLabelOffsetDp =
                                        (scrubValueLabelOffsetDp + dragAmount.y / density).coerceIn(
                                            minOffset,
                                            maxOffset
                                        )
                                },
                                onDragEnd = {
                                    isAdjustingScrubLabel = false
                                    dashboardPrefs.edit()
                                        .putFloat(
                                            "dashboard_scrub_value_label_offset_dp",
                                            scrubValueLabelOffsetDp
                                        )
                                        .apply()
                                },
                                onDragCancel = { isAdjustingScrubLabel = false }
                            )
                        }
                        .clickable { onPointClick?.invoke(getSourcePointAt(point.timestamp) ?: point) },
                    shape = cardShape,
                    color = statusCardColor.copy(alpha = 1f),
                    contentColor = statusContentColor.copy(alpha = 1f),
                    shadowElevation = 0.dp,
                    tonalElevation = 0.dp
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        // Colored Text Logic (Keep matching graph lines for values)
                        // Multi-sensor: tint the primary value subtly with its
                        // sensor identity color so it pairs with peer rows below.
                        val primaryTooltipColor = if (hasLivePeers && tooltipPeerRows.isNotEmpty()) {
                            androidx.compose.ui.graphics.lerp(
                                statusContentColor,
                                primaryIdentityColor,
                                tk.glucodata.SensorVisuals.PRIMARY_TEXT_BLEND
                            )
                        } else {
                            statusContentColor
                        }
                        val tooltipValueWeight = MaterialTheme.typography.titleMediumEmphasized.fontWeight
                        val styledText = androidx.compose.ui.text.buildAnnotatedString {
                            // Primary Value
                            withStyle(SpanStyle(color = primaryTooltipColor, fontWeight = tooltipValueWeight)) {
                                append(dvs.primaryStr)
                            }

                            // Separator & Secondary
                            dvs.secondaryStr?.let { sec ->
                                withStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurfaceVariant)) {
                                    append(" · ")
                                }
                                withStyle(SpanStyle(color = LocalContentColor.current.copy(alpha = 0.6f), fontWeight = tooltipValueWeight)) {
                                    append(sec)
                                }
                            }

                            // Tertiary (when 3 values exist)
                            dvs.tertiaryStr?.let { ter ->
                                withStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurfaceVariant)) {
                                    append(" · ")
                                }
                                withStyle(SpanStyle(color = LocalContentColor.current.copy(alpha = 0.4f))) {
                                    append(ter)
                                }
                            }
                        }

                        Text(
                            text = styledText,
                            style = MaterialTheme.typography.titleMedium
                        )
                        // Uncertainty, when the estimator that produced this
                        // point actually reported it. The range is stated as a
                        // range; the artifact line is phrased as a possibility,
                        // because an elevated posterior probability is not the
                        // same as an artifact having occurred.
                        // Gated on the same preference as the ribbon, not just
                        // on the point carrying an interval. Stored bands outlive
                        // a switch away from Adaptive V2, so without this the
                        // range kept appearing here for a model that never
                        // produced one.
                        point.uncertainty
                            ?.takeIf { it.isUsable && uncertaintyRibbonEnabled }
                            ?.let { uncertainty ->
                            val isMmolTooltip = GlucoseFormatter.isMmol(unit)
                            Text(
                                text = stringResource(
                                    R.string.glucose_likely_range_value,
                                    GlucoseFormatter.format(uncertainty.lower, isMmolTooltip),
                                    GlucoseFormatter.format(uncertainty.upper, isMmolTooltip),
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                color = statusContentColor.copy(alpha = 0.72f),
                                modifier = Modifier.padding(top = 4.dp),
                            )
                            val statusRes = when {
                                (uncertainty.artifactProbability ?: 0f) >= ARTIFACT_NOTICE_PROBABILITY ->
                                    R.string.glucose_possible_artifact
                                (uncertainty.confidence ?: 1f) <= LOW_CONFIDENCE_NOTICE ->
                                    R.string.glucose_uncertainty_elevated
                                else -> null
                            }
                            statusRes?.let {
                                Text(
                                    text = stringResource(it),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = statusContentColor.copy(alpha = 0.58f),
                                )
                            }
                        }
                        tooltipPeerRows.forEach { peer ->
                            val peerTextColor = androidx.compose.ui.graphics.lerp(
                                statusContentColor,
                                peer.color,
                                tk.glucodata.SensorVisuals.PEER_TEXT_BLEND
                            )
                            Text(
                                modifier = Modifier.padding(top = 4.dp),
                                text = buildGlucoseString(
                                    peer.values,
                                    peerTextColor,
                                    statusContentColor.copy(alpha = 0.68f),
                                    statusContentColor.copy(alpha = 0.48f),
                                    false,
                                    "",
                                    statusContentColor.copy(alpha = 0.38f)
                                ),
                                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum")
                            )
                        }
                        if (effectiveHeartRateView.showsTooltip) {
                            heartRateTooltipValues(heartRateBuckets, point.timestamp)?.let { (avg, min, max) ->
                                Row(
                                    modifier = Modifier.padding(top = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        imageVector = tk.glucodata.ui.symbols.Symbols.FavoriteFilled,
                                        contentDescription = null,
                                        tint = heartRateColor,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.heart_rate_tooltip_value, avg, min, max),
                                        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                                        color = statusContentColor.copy(alpha = 0.68f),
                                        modifier = Modifier.padding(start = 4.dp),
                                    )
                                }
                            }
                        }
                        if (restingHeartRateEnabled) {
                            restingHeartRateAt(restingHeartRateSamples, point.timestamp)?.let { resting ->
                                Row(
                                    modifier = Modifier.padding(top = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        imageVector = tk.glucodata.ui.symbols.Symbols.FavoriteFilled,
                                        contentDescription = null,
                                        tint = heartRateColor,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.resting_heart_rate_tooltip_value, resting.bpm),
                                        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                                        color = statusContentColor.copy(alpha = 0.68f),
                                        modifier = Modifier.padding(start = 4.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                // --- 2. TIME CHIP (Bottom) - Text centered on same line as X-axis labels ---
                // Height: 32dp, Corner: 8dp, Padding: horizontal 8dp
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .zIndex(2f) // Above calibration tooltips
                        .offset {
                            androidx.compose.ui.unit.IntOffset(
                                x = cardXOffset.toInt(),
                                y = scrubTimeLabelOffsetDp.dp.roundToPx() - (chartUnderlayBottomIntPx + previewWindowReservedIntPx + labelsLiftPx.toInt()) // Keep chip aligned with visible x-axis band
                            )
                        }
                        .graphicsLayer { translationX = -size.width / 2f }
                        .pointerInput(overlayDataWidthPx) {
                            detectDragGestures(
                                onDragStart = {
                                    cancelAutoScroll()
                                    isUserInteracting = true
                                    markProgrammaticViewportChange()
                                },
                                onDragEnd = {
                                    isUserInteracting = false
                                    lastInteractionTimestamp = System.currentTimeMillis()
                                },
                                onDragCancel = {
                                    isUserInteracting = false
                                    lastInteractionTimestamp = System.currentTimeMillis()
                                }
                            ) { change, dragAmount ->
                                if (abs(dragAmount.x) >= abs(dragAmount.y)) {
                                    change.consume()
                                    panViewportByPixels(dragAmount.x, overlayDataWidthPx)
                                }
                            }
                        }
                        .pointerInput(constraints.maxHeight) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = { isAdjustingScrubLabel = true },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    val effectiveHeight =
                                        (constraints.maxHeight - chartUnderlayBottomIntPx - previewWindowReservedIntPx).coerceAtLeast(
                                            40.dp.roundToPx()
                                        )
                                    val minOffset =
                                        -((effectiveHeight - 40.dp.roundToPx()) / density)
                                    val maxOffset = 16f
                                    scrubTimeLabelOffsetDp =
                                        (scrubTimeLabelOffsetDp + dragAmount.y / density).coerceIn(
                                            minOffset,
                                            maxOffset
                                        )
                                },
                                onDragEnd = {
                                    isAdjustingScrubLabel = false
                                    dashboardPrefs.edit()
                                        .putFloat(
                                            "dashboard_scrub_time_label_offset_dp",
                                            scrubTimeLabelOffsetDp
                                        )
                                        .apply()
                                },
                                onDragCancel = { isAdjustingScrubLabel = false }
                            )
                        }
                        .height(32.dp)
                        .background(
                            MaterialTheme.colorScheme.surfaceContainerHigh,
                            RoundedCornerShape(8.dp)
                        )
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = point.time,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                }
            }
            if (restingHeartRateEnabled && restingHeartRateSamples.isNotEmpty()) {
                ChartPlotOverlayScope {
                    val safeExpandedProgress = readSafeExpandedProgress()
                    val overlayDensity = LocalDensity.current
                    val density = overlayDensity.density
                    val chartHeightPx = (
                        constraints.maxHeight.toFloat() -
                            readChartUnderlayBottomPx() -
                            readPreviewWindowReservedPx() -
                            bottomAxisHeightPx -
                            readChartPlotBottomGapPx()
                        ).coerceAtLeast(1f)
                    val overlayRightPaddingPx = if (hasPredictionOverlay) 0f else 16f * density * safeExpandedProgress
                    val overlayDataWidthPx = (constraints.maxWidth.toFloat() - overlayRightPaddingPx).coerceAtLeast(1f)
                    val centerTime = centerTimeState.longValue
                    val animatedVisibleDuration = animatedVisibleDurationState.value
                    val overlayDuration = animatedVisibleDuration.coerceAtLeast(minDuration.toFloat())
                    val overlayDurationMillis = overlayDuration.toLong()
                    val overlayViewportStart = centerTime - overlayDurationMillis / 2
                    val overlayViewportEnd = centerTime + overlayDurationMillis / 2
                    val restingBounds = if (effectiveHeartRateView == HeartRateChartView.STRIP) {
                        heartRateStripBounds(chartHeightPx, density)
                    } else {
                        null
                    }
                    val rTop = restingBounds?.start ?: 0f
                    val rHeight = restingBounds?.let { it.endInclusive - it.start } ?: chartHeightPx
                    val touchSizePx = with(overlayDensity) { 48.dp.toPx() }
                    val timeFormatter = rememberDisplayDateFormat(dateSkeleton = "")
                    val visibleResting = remember(restingHeartRateSamples, overlayViewportStart, overlayViewportEnd) {
                        restingHeartRateSamples.filter { it.time in overlayViewportStart..overlayViewportEnd }
                    }
                    visibleResting.forEach { sample ->
                        key(sample.time) {
                            val x = overlayDataWidthPx * ((sample.time - overlayViewportStart).toFloat() / overlayDuration)
                            val y = heartRateY(sample.bpm, rTop, rHeight)
                            val isSelected = selectedRestingHeartRate == sample
                            val bpmLabel = stringResource(R.string.resting_heart_rate_tooltip_value, sample.bpm)
                            val formattedTime = timeFormatter.format(java.util.Date(sample.time))
                            val markerDescription = "$bpmLabel, $formattedTime"
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .zIndex(1.5f)
                                    .offset {
                                        androidx.compose.ui.unit.IntOffset(
                                            x = (x - touchSizePx / 2f)
                                                .coerceIn(0f, (overlayDataWidthPx - touchSizePx).coerceAtLeast(0f))
                                                .roundToInt(),
                                            y = (y - touchSizePx / 2f)
                                                .coerceIn(0f, (chartHeightPx - touchSizePx).coerceAtLeast(0f))
                                                .roundToInt(),
                                        )
                                    }
                                    .size(48.dp)
                                    .semantics {
                                        role = Role.Button
                                        selected = isSelected
                                        contentDescription = markerDescription
                                        onClick(action = {
                                            currentOnDismissJournalAction?.invoke()
                                            cancelPendingTimelineTap()
                                            selectedPoint = null
                                            selectedRestingHeartRate = if (selectedRestingHeartRate == sample) {
                                                null
                                            } else {
                                                sample
                                            }
                                            true
                                        })
                                    }
                            )
                        }
                    }
                }
            }
            if (selectedPoint == null && restingHeartRateEnabled) {
                selectedRestingHeartRate?.let { resting ->
                    ChartPlotOverlayScope {
                        val safeExpandedProgress = readSafeExpandedProgress()
                        val density = LocalDensity.current.density
                        val overlayRightPaddingPx = if (hasPredictionOverlay) 0f else 16f * density * safeExpandedProgress
                        val overlayDataWidthPx = (constraints.maxWidth.toFloat() - overlayRightPaddingPx).coerceAtLeast(1f)
                        val centerTime = centerTimeState.longValue
                        val animatedVisibleDuration = animatedVisibleDurationState.value
                        val overlayDuration = animatedVisibleDuration.coerceAtLeast(minDuration.toFloat())
                        val overlayViewportStart = centerTime - overlayDuration.toLong() / 2
                        val xFraction = (resting.time - overlayViewportStart).toFloat() / overlayDuration
                        val desiredCenterX = overlayDataWidthPx * xFraction
                        val edgePadPx = 8.dp.value * density
                        val timeFormatter = rememberDisplayDateFormat(dateSkeleton = "")
                        val statusCardColor = MaterialTheme.colorScheme.primaryContainer
                        val statusContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        Surface(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .zIndex(2f)
                                .semantics(mergeDescendants = true) {}
                                .offset {
                                    androidx.compose.ui.unit.IntOffset(
                                        x = 0,
                                        y = scrubValueLabelOffsetDp.dp.roundToPx()
                                    )
                                }
                                .graphicsLayer {
                                    val maxLeft = (overlayDataWidthPx - size.width - edgePadPx).coerceAtLeast(edgePadPx)
                                    translationX = (desiredCenterX - size.width / 2f).coerceIn(edgePadPx, maxLeft)
                                }
                                .widthIn(min = 48.dp),
                            shape = RoundedCornerShape(12.dp),
                            color = statusCardColor,
                            contentColor = statusContentColor,
                            shadowElevation = 4.dp
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = tk.glucodata.ui.symbols.Symbols.FavoriteFilled,
                                        contentDescription = null,
                                        tint = heartRateColor,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.resting_heart_rate_tooltip_value, resting.bpm),
                                        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                                        color = statusContentColor,
                                        modifier = Modifier.padding(start = 4.dp),
                                    )
                                }
                                Text(
                                    text = timeFormatter.format(java.util.Date(resting.time)),
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                    color = statusContentColor.copy(alpha = 0.72f),
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                        }
                    }
                }
            }
            // Brace removed here to keep subsequent elements inside BoxWithConstraints

            // --- CALIBRATION TOOLTIPS ---
            // Show permanent tooltips for calibration points in visible range (respects mode)
            // Keep the timestamp glyph on the same baseline as the Canvas-drawn x-axis labels.
            // The old implementation positioned the whole chip from the bottom of the chart and
            // compensated with a guessed dp lift, so the chip's internal Text baseline drifted.
            if (visibleCalibrations.isNotEmpty()) {
                ChartPlotOverlayScope {
                    val centerTime = centerTimeState.longValue
                    val animatedVisibleDuration = animatedVisibleDurationState.value
                    val overlayDuration = animatedVisibleDuration.coerceAtLeast(minDuration.toFloat())
                    val overlayDurationMillis = overlayDuration.toLong()
                    val viewportStartTooltip = centerTime - overlayDurationMillis / 2
                    val viewportEndTooltip = centerTime + overlayDurationMillis / 2
                    var anyVisibleCal = false
                    for (i in visibleCalibrations.indices) {
                        if (visibleCalibrations[i].timestamp in viewportStartTooltip..viewportEndTooltip) {
                            anyVisibleCal = true
                            break
                        }
                    }
                    if (!anyVisibleCal) return@ChartPlotOverlayScope

                    val safeExpandedProgress = readSafeExpandedProgress()
                    val backdropAlpha = readBackdropAlpha()
                    val density = LocalDensity.current.density
                    val dateTextBaselinePx = chartHeaderTextBaseline(headerDateState.value, backdropAlpha)
                    val overlayRightPaddingPx = if (hasPredictionOverlay) 0f else 16f * density * safeExpandedProgress
                    val overlayDataWidthPx = (constraints.maxWidth.toFloat() - overlayRightPaddingPx).coerceAtLeast(1f)
                    val chartTimeLabelBaselinePx = (
                        constraints.maxHeight.toFloat() -
                            readChartUnderlayBottomPx() -
                            readPreviewWindowReservedPx() -
                            readLabelsLiftPx() -
                            28f
                        ).coerceAtLeast(0f)
                    val calibrationTimestampTextMeasurer = rememberTextMeasurer()
                    val calibrationTimestampTextStyle = MaterialTheme.typography.labelSmall
                    val calibrationValueTextStyle = MaterialTheme.typography.labelMediumEmphasized
                    val calibrationTimestampChipHeightPx = with(LocalDensity.current) { 24.dp.toPx() }
                    val visibleCalibrationsTooltip = visibleCalibrations.filter {
                        it.timestamp in viewportStartTooltip..viewportEndTooltip
                    }

                    val calibrationLabelLocale = java.util.Locale.getDefault()
                    val calibrationLabelTimeZone = java.util.TimeZone.getDefault()
                    visibleCalibrationsTooltip.forEach { cal ->
                        key(cal.id) {
                        val calXFraction = (cal.timestamp - viewportStartTooltip).toFloat() / overlayDuration
                        val calXOffset = (overlayDataWidthPx * calXFraction).coerceIn(0f, overlayDataWidthPx)
                        // Collapse/scroll changes pixel positions every frame, not these labels.
                        val calTimeStr = remember(cal.timestamp, calibrationLabelLocale, calibrationLabelTimeZone) {
                            java.text.SimpleDateFormat("HH:mm", calibrationLabelLocale).apply {
                                timeZone = calibrationLabelTimeZone
                            }.format(java.util.Date(cal.timestamp))
                        }
                        val calValueStr = remember(cal.userValue, unit, calibrationLabelLocale) {
                            String.format(calibrationLabelLocale, if (unit.contains("mmol", true)) "%.1f" else "%.0f", cal.userValue)
                        }
                        val calibrationTimestampTextLayout = remember(
                            calTimeStr,
                            calibrationTimestampTextStyle
                        ) {
                            calibrationTimestampTextMeasurer.measure(
                                text = calTimeStr,
                                style = calibrationTimestampTextStyle,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                        val calibrationTimestampTextBaselineOffsetPx =
                            (calibrationTimestampChipHeightPx - calibrationTimestampTextLayout.size.height) / 2f +
                                calibrationTimestampTextLayout.firstBaseline
                        val calibrationTimestampChipTopPx =
                            chartTimeLabelBaselinePx - calibrationTimestampTextBaselineOffsetPx

                        val valueTextLayout = remember(
                            calValueStr,
                            calibrationValueTextStyle
                        ) {
                            calibrationTimestampTextMeasurer.measure(
                                text = calValueStr,
                                style = calibrationValueTextStyle,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                val valueTextBaselineOffsetPx = with(LocalDensity.current) {
                    4.dp.roundToPx() +
                        (maxOf(12.dp.roundToPx(), valueTextLayout.size.height) - valueTextLayout.size.height) / 2
                } + valueTextLayout.firstBaseline

                // Top: Value chip with waterdrop icon (clickable to edit)
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .zIndex(1f) // Below scrubbing tooltip
                        .offset {
                            androidx.compose.ui.unit.IntOffset(
                                x = calXOffset.toInt(),
                                y = (dateTextBaselinePx - valueTextBaselineOffsetPx).roundToInt()
                            )
                        }
                        .graphicsLayer { translationX = -size.width / 2f }
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            // Open CalibrationBottomSheet to edit this calibration
                            onCalibrationClick?.invoke(cal)
                        },
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    shadowElevation = 0.dp
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Symbols.WaterDropFilled,
                            contentDescription = null,
                            modifier = Modifier.size(12.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = calValueStr,
                            style = MaterialTheme.typography.labelMediumEmphasized
                        )
                    }
                }

                // Bottom: Time chip
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .zIndex(1f) // Below scrubbing tooltip
                        .offset {
                            androidx.compose.ui.unit.IntOffset(
                                x = calXOffset.toInt(),
                                y = calibrationTimestampChipTopPx.roundToInt()
                            )
                        }
                        .graphicsLayer { translationX = -size.width / 2f }
                        .height(24.dp)
                        .background(
                            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f),
                            RoundedCornerShape(4.dp)
                        )
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = calTimeStr,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                        }
                    }
                }
            }

            ChartPlotOverlayScope {
            val headerDay = headerDayState.value
            val isToday = isTodayState.value
            val showHeaderDate = showHeaderDateState.value
            val headerDate = headerDateState.value
            val backdropAlpha = readBackdropAlpha()
            val headerDateEndInset = androidx.compose.ui.unit.lerp(16.dp, backdropContentInset, backdropAlpha)
            val now = System.currentTimeMillis()
            val currentHeartRateSample = if (effectiveHeartRateView.showsTooltip && isToday) {
                currentHeartRate(latestHeartRate, now)
            } else {
                null
            }

            currentHeartRateSample?.let { current ->
                DisposableEffect(Unit) {
                    onDispose {
                        heartRateHeaderBoundsState.value = null
                        heartRateChipWidthPxState.intValue = 0
                    }
                }
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(
                            top = androidx.compose.ui.unit.lerp(16.dp, 0.dp, backdropAlpha),
                            end = headerDateEndInset
                        )
                        .zIndex(1.6f)
                        .height(32.dp)
                        .onGloballyPositioned { heartRateHeaderBoundsState.value = headerBounds(it) }
                        .onSizeChanged { heartRateChipWidthPxState.intValue = it.width }
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = tk.glucodata.ui.symbols.Symbols.FavoriteFilled,
                        contentDescription = null,
                        tint = heartRateColor,
                        modifier = Modifier.size(16.dp),
                    )
                    val value = stringResource(R.string.heart_rate_current_value, current.bpm)
                    Text(
                        text = if (heartRateShowsAge(current, now)) {
                            stringResource(
                                R.string.heart_rate_current_value_age,
                                value,
                                tk.glucodata.ui.util.rememberSensorReadingAgeText(current.time),
                            )
                        } else {
                            value
                        },
                        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        modifier = Modifier.padding(start = 4.dp),
                        maxLines = 1,
                    )
                }
            }

            androidx.compose.animation.AnimatedVisibility(
                visible = showHeaderDate,
                // Grows out of its own top-right corner, where it is anchored, so it reads
                // as the chart putting the label up rather than a rectangle materialising.
                enter = fadeIn(ExpressiveMotion.defaultEffects()) + scaleIn(
                    animationSpec = ExpressiveMotion.defaultSpatial(),
                    initialScale = 0.85f,
                    transformOrigin = TransformOrigin(1f, 0f)
                ),
                exit = fadeOut(ExpressiveMotion.fastEffects()) + scaleOut(
                    animationSpec = ExpressiveMotion.fastSpatial(),
                    targetScale = 0.85f,
                    transformOrigin = TransformOrigin(1f, 0f)
                ),
                // Inside a card it keeps its 16 dp from the card's corner. Full-bleed there
                // is no corner to keep off: it sits at the top of the plot, the list's
                // spacing below the hero row, and ends on the same line as the cards.
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(
                        top = androidx.compose.ui.unit.lerp(16.dp, 0.dp, backdropAlpha),
                        end = headerDateEndInset
                    )
            ) {
                Box(
                    modifier = Modifier
                        .height(32.dp)
                        .onGloballyPositioned { dateHeaderBoundsState.value = headerBounds(it) }
                        .onSizeChanged { headerDateWidthPxState.intValue = it.width }
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    DisposableEffect(Unit) { onDispose { dateHeaderBoundsState.value = null } }
                    // Crossing midnight slides the new date in from the side the pan came
                    // from, so the label moves with the finger instead of blinking. The
                    // pill itself is outside this, so only the text travels; SizeTransform
                    // still morphs its width as the day names change length.
                    AnimatedContent(
                        targetState = headerDay to headerDate,
                        transitionSpec = {
                            val backwards = targetState.first < initialState.first
                            val entryEdge = if (backwards) -1 else 1
                            val enter = slideInHorizontally(ExpressiveMotion.defaultSpatial()) {
                                entryEdge * it / 2
                            } + fadeIn(ExpressiveMotion.defaultEffects())
                            val exit = slideOutHorizontally(ExpressiveMotion.defaultSpatial()) {
                                -entryEdge * it / 2
                            } + fadeOut(ExpressiveMotion.fastEffects())
                            enter togetherWith exit using SizeTransform(clip = false) { _, _ ->
                                ExpressiveMotion.defaultSpatial()
                            }
                        },
                        label = "chartDateHeader"
                    ) { (_, label) ->
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
            }

            ChartPlotOverlayScope {
                val showPreviewWindow by remember(previewWindowMode, effectiveBoostState) {
                    derivedStateOf {
                        previewWindowMode == PREVIEW_WINDOW_MODE_ALWAYS ||
                            (previewWindowMode == PREVIEW_WINDOW_MODE_EXPANDED_ONLY && effectiveBoostState.value > 0.02f)
                    }
                }
                androidx.compose.animation.AnimatedVisibility(
                    visible = showPreviewWindow,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 12.dp, vertical = 12.dp)
                        .graphicsLayer {
                            val previewRevealProgress = readPreviewRevealProgress()
                            alpha = previewRevealProgress
                            translationY = (1f - previewRevealProgress) * 18.dp.toPx()
                        }
                ) {
                    PreviewWindowNavigator(
                        modifier = Modifier.fillMaxWidth(),
                        resolution = resolution,
                        previewCenterTimeState = previewCenterTimeState,
                        viewMode = renderViewMode,
                        rangeThresholds = rangeThresholds,
                        rangePalette = primaryTracePalette,
                        isMmol = isMmol,
                        currentCenterTimeState = centerTimeState,
                        currentVisibleDurationState = visibleDurationState
                    )
                }
            }
            android.os.Trace.endSection()
        }

        // --- ZOOM BUTTONS (Expressive Connected Group) ---
        // --- ZOOM BUTTONS (M3 Expressive: Text + Pill Selection) ---
        // Refined based on user feedback:
        // 1. Alignment: Centered Horizontally (Arrangement) and Vertically.
        // 2. Spacing: Top 16dp, Bottom reduced to 4dp (tighter).
        ChartRecomposeScope {
        val density = LocalDensity.current
        val items = TimeRange.values()
        val selectedRangeByDuration by remember {
            derivedStateOf {
                val dur = visibleDurationState.longValue
                items.firstOrNull { abs(dur - it.hours * 60L * 60L * 1000L) < 1000L }
            }
        }
        val safeExpandedProgress = readSafeExpandedProgress()
        val targetTimeState = remember(latestDataTimestamp, predictionEndTimestamp, hasPredictionOverlay) {
            derivedStateOf {
                liveCenterTimeFor(
                    latestDataTimestamp.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    visibleDurationState.longValue
                )
            }
        }
        val showBackToNow by remember(targetTimeState) {
            derivedStateOf { abs(centerTimeState.longValue - targetTimeState.value) >= 60 * 60 * 1000L }
        }
        val isScrolledRight by remember(targetTimeState) {
            derivedStateOf { centerTimeState.longValue > targetTimeState.value }
        }

        // Responsive Breakpoints (Using user's original exact constraints)
        val baseInset = (12f * safeExpandedProgress).dp
        val baseInnerPadding = (8f * safeExpandedProgress).dp // Symmetrical now, more breathing room
        val baseVerticalPadding = (12f - (4f * safeExpandedProgress)).dp // Slightly taller container padding
        val baseOuterButtonWidth = 40.dp // Wider pill to match the taller 40dp height
        val baseOuterButtonHeight = 32.dp // Bumped up from 36dp
        val baseOuterIconSize = 22.dp // Bumped up from 20dp
        val baseBackIconSize = 26.dp
        val baseRangeHeight = 32.dp // Bumped up from 36dp
        val baseRangeHorizontalPadding = 12.dp // Looser horizontal padding around text, active one reduced down below
        val baseRangeClockGap = 4.dp // Comfortable gap between clock icon and text
        val baseRangeClockSize = 16.dp // Bumped up from 16dp
        val baseOuterButtonGap = 6.dp // Keep outer gap wide
        val baseInterItemSpacing = 2.dp // Consistent 1dp everywhere for ranges
        val baseLabelStyle = MaterialTheme.typography.labelLarge // Richer, chunkier font (16sp) to match bigger layout

        val outerButtonColors = IconButtonDefaults.filledTonalIconButtonColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        val rangeLabels = items.map { stringResource(it.labelResId, it.labelAmount) }
        val rangeTextMeasurer = rememberTextMeasurer()
        // Budget both weights before scaling the picker to the available width.
        val selectedLabelStyle = MaterialTheme.typography.labelLargeEmphasized
        val rangeLabelWidths = remember(rangeLabels, baseLabelStyle, selectedLabelStyle, rangeTextMeasurer, density) {
            with(density) {
                rangeLabels.map { label ->
                    fun widthOf(style: androidx.compose.ui.text.TextStyle) =
                        rangeTextMeasurer.measure(label, style, softWrap = false, maxLines = 1).size.width.toDp()
                    widthOf(baseLabelStyle) to widthOf(selectedLabelStyle)
                }
            }
        }
        val rangeLabelsWidth = rangeLabelWidths.sumOf { (regular, selected) ->
            maxOf(regular, selected).value.toDouble()
        }.dp

        // Two-phase dynamic shrink: measure the ideal pill width against the available
        // screen width. Phase 1 reduces inter-item spacing. Phase 2 scales everything.
        // Picker container with optional drag handle for chart expansion gesture
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .padding(bottom = 8.dp * safeExpandedProgress)
                    .width(32.dp)
                    .height(4.dp * safeExpandedProgress)
                    .graphicsLayer { alpha = readChartBoostProgress() }
                    .background(
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                        shape = CircleShape
                    )
            )

            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = baseInset),
                contentAlignment = Alignment.Center
            ) {
            // Measure translated labels at the current font scale before sizing the picker.
            val rangesWidth = baseRangeHorizontalPadding * 2 * items.size + rangeLabelsWidth +
                (baseRangeClockSize + baseRangeClockGap) // selected item's icon
            val rangeGapsWidth = baseInterItemSpacing * (items.size - 1)
            // Always reserve space for the Back-to-Now button so the entire UI doesn't visually resize/jump
            val fixedWidth = (baseInnerPadding * 2) + 
                baseOuterButtonWidth + baseOuterButtonGap + // date button + gap
                baseOuterButtonGap + baseOuterButtonWidth   // gap + back-to-now button
            val idealWidth = fixedWidth + rangesWidth + rangeGapsWidth + 16.dp
            val available = maxWidth
            val rangeSpacing = baseInterItemSpacing

            // Fully dynamic sizing: smoothly stretches between 0.75x (smallest screens) to 1.25x (largest screens)
            val uniformScale = if (idealWidth > 0.dp) {
                (available / idealWidth).coerceIn(0.55f, 1f)
            } else 1f

            val safeUniformScale = uniformScale.takeIf { it.isFinite() && it > 0f } ?: 1f

            fun scaled(dp: androidx.compose.ui.unit.Dp): androidx.compose.ui.unit.Dp {
                val scaled = dp * safeUniformScale
                return if (scaled.value.isFinite()) {
                    scaled.coerceAtLeast(0.dp)
                } else {
                    dp.coerceAtLeast(0.dp)
                }
            }


            // Button gaps: always consistent (never conditional on adjacent selection)
            val buttonGap = scaled(baseOuterButtonGap)

            // Connected group colors (inspired by segmented button group)
            val inactiveChipColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.45f)
            val activeChipColor = MaterialTheme.colorScheme.secondaryContainer

            Row(
                modifier = Modifier
                    .widthIn(max = maxWidth) // Hard cap: NEVER overflow the container
                    .wrapContentWidth()
                    .background(
                        // Opaque once it stands on its own, like every other card the chart's
                        // grid passes behind; the same tone the see-through version showed
                        // over the background. In the collapsed card it fades into the card.
                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.65f)
                            .compositeOver(MaterialTheme.colorScheme.background)
                            .copy(alpha = safeExpandedProgress),
                        shape = RoundedCornerShape(scaled(16.dp))
                    )
                    .padding(
                        horizontal = scaled(baseInnerPadding),
                        vertical = scaled(baseVerticalPadding)
                    ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val dateLabel = stringResource(R.string.chart_jump_to_date)
                IconButtonTooltip(dateLabel) {
                    FilledTonalIconButton(
                        onClick = { showDatePicker = true },
                        modifier = Modifier.requiredSize(scaled(baseOuterButtonWidth), scaled(baseOuterButtonHeight)),
                        shapes = IconButtonDefaults.shapes(),
                        colors = outerButtonColors,
                    ) {
                        Icon(Symbols.DateRangeFilled, dateLabel, Modifier.requiredSize(scaled(baseOuterIconSize)))
                    }
                }

                // Consistent gap after date picker
                Spacer(Modifier.width(buttonGap))

                // Time Ranges — connected group style
                items.forEachIndexed { index, range ->
                    // Collapsible gap between range chips (not before the first one)
                    if (index > 0) {
                        Spacer(Modifier.width(scaled(rangeSpacing)))
                    }

                    val rangeDur = range.hours * 60 * 60 * 1000L
                    val isSel = selectedRangeByDuration == range

                    val colorSpec = spring<Color>(stiffness = Spring.StiffnessMediumLow)

                    val containerColor by animateColorAsState(
                        targetValue = if (isSel) activeChipColor else inactiveChipColor,
                        animationSpec = colorSpec,
                        label = "ButtonContainerColor"
                    )
                    val contentColor by animateColorAsState(
                        targetValue = if (isSel) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        animationSpec = colorSpec,
                        label = "ButtonContentColor"
                    )

                    val iconRotation by animateFloatAsState(
                        targetValue = if (isSel) 360f else 0f,
                        animationSpec = spring<Float>(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessLow
                        ),
                        label = "IconRotation"
                    )

                    val (normalWidth, selectedWidth) = rangeLabelWidths[index]
                    val labelWidth = if (isSel) selectedWidth else normalWidth
                    val padding = if (isSel) 8.dp else baseRangeHorizontalPadding
                    val clockWidth = if (isSel) baseRangeClockSize + baseRangeClockGap else 0.dp
                    ToggleButton(
                        checked = isSel,
                        onCheckedChange = {
                            val now = System.currentTimeMillis()
                            performSubtleTick()
                            markProgrammaticViewportChange(now)
                            cancelAutoScroll()

                            if (isSel) {
                                startAutoScrollTo(
                                    liveCenterTimeFor(
                                        latestDataTimestamp.takeIf { it > 0L } ?: now,
                                        visibleDurationState.longValue
                                    )
                                )
                            } else {
                                applyTimeRangeDuration(rangeDur)
                                onTimeRangeSelected?.invoke(range)
                            }
                        },
                        modifier = Modifier
                            .width(scaled(labelWidth + padding * 2 + clockWidth))
                            .heightIn(max = scaled(baseRangeHeight)),
                        shapes = when (index) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            items.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        },
                        colors = ToggleButtonDefaults.colors(
                            containerColor = containerColor,
                            checkedContainerColor = containerColor,
                            contentColor = contentColor,
                            checkedContentColor = contentColor,
                        ),
                        elevation = null,
                        contentPadding = PaddingValues(0.dp),
                    ) {
                        if (isSel) {
                            Icon(
                                imageVector = Symbols.AccessTimeFilled,
                                contentDescription = null,
                                tint = contentColor,
                                modifier = Modifier
                                    .padding(end = scaled(baseRangeClockGap))
                                    .requiredSize(scaled(baseRangeClockSize))
                                    .graphicsLayer { rotationZ = iconRotation }
                            )
                        }

                        Text(
                            text = stringResource(range.labelResId, range.labelAmount),
                            style = if (isSel) selectedLabelStyle else baseLabelStyle,
                            // The picker changes scale throughout collapse. Keep glyph
                            // layout stable; scale the layer and its occupied bounds instead.
                            modifier = Modifier.layout { measurable, constraints ->
                                val label = measurable.measure(Constraints())
                                val width = (label.width * safeUniformScale).roundToInt()
                                    .coerceIn(constraints.minWidth, constraints.maxWidth)
                                val height = (label.height * safeUniformScale).roundToInt()
                                    .coerceIn(constraints.minHeight, constraints.maxHeight)
                                layout(width, height) {
                                    label.placeWithLayer(0, 0) {
                                        scaleX = safeUniformScale
                                        scaleY = safeUniformScale
                                        transformOrigin = TransformOrigin(0f, 0f)
                                    }
                                }
                            },
                            color = contentColor,
                            softWrap = false,
                            maxLines = 1
                        )
                    }
                }

                // Fixed Right: Back to Now Button (Slides in cleanly)
                AnimatedVisibility(
                    visible = showBackToNow,
                    enter = fadeIn() + expandHorizontally(expandFrom = Alignment.Start) + scaleIn(),
                    exit = fadeOut() + shrinkHorizontally(shrinkTowards = Alignment.Start) + scaleOut()
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // Consistent gap before back-to-now
                        Spacer(Modifier.width(buttonGap))

                        val backLabel = stringResource(if (previousSensor) R.string.debug_jump_to_latest else R.string.chart_back_to_now)
                        IconButtonTooltip(backLabel) {
                            FilledTonalIconButton(
                                onClick = {
                                    performSubtleTick()
                                    markProgrammaticViewportChange()
                                    startAutoScrollTo(
                                        liveCenterTimeFor(
                                            latestDataTimestamp.takeIf { it > 0L } ?: System.currentTimeMillis(),
                                            visibleDurationState.longValue
                                        )
                                    )
                                },
                                modifier = Modifier.requiredSize(scaled(baseOuterButtonWidth), scaled(baseOuterButtonHeight)),
                                shapes = IconButtonDefaults.shapes(),
                                colors = outerButtonColors,
                            ) {
                                Icon(
                                    imageVector = if (isScrolledRight) Symbols.FirstPageFilled else Symbols.LastPageFilled,
                                    contentDescription = backLabel,
                                    modifier = Modifier.requiredSize(scaled(baseBackIconSize)),
                                )
                            }
                        }
                    }
                }
            }
            }
        }
        }
        }
    ) { measurables, constraints ->
        val safeExpandedProgress = readSafeExpandedProgress()
        val previewRevealProgress = readPreviewRevealProgress()
        val previewOverHiddenHandle = previewRevealProgress * (1f - readChartBoostProgress().coerceIn(0f, 1f))
        val pickerLift = readChartUnderlayBottomDp() + (8.dp * safeExpandedProgress) +
            (4.dp * safeExpandedProgress * previewOverHiddenHandle)
        val picker = measurables[1].measure(constraints.copy(minHeight = 0))
        val liftPx = pickerLift.roundToPx()
        val height = if (constraints.hasBoundedHeight) constraints.maxHeight else picker.height
        val plotHeight = (height - picker.height + liftPx).coerceAtLeast(0)
        val plot = measurables[0].measure(constraints.copy(minHeight = plotHeight, maxHeight = plotHeight))
        pickerOverhangPx.floatValue = (picker.height - liftPx).toFloat()
        layout(constraints.maxWidth, height) {
            plot.place(0, 0)
            picker.place(0, plotHeight - liftPx, zIndex = 1f)
        }
    }

    // Date Picker Dialog
    if (showDatePicker) {
        val pickerNow = remember { System.currentTimeMillis() }
        val datePickerState = rememberDatePickerState(
            initialSelectedDateMillis = centerTimeState.longValue,
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long): Boolean {
                    // Only allow selecting dates we have data for
                    return utcTimeMillis >= earliestDataTimestamp && utcTimeMillis <= pickerNow
                }
            }
        )
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        datePickerState.selectedDateMillis?.let { selectedDate ->
                            // Jump to selected date
                            performSubtleTick()
                            markProgrammaticViewportChange()
                            cancelAutoScroll()
                            centerTimeState.longValue = selectedDate + (12 * 60 * 60 * 1000) // Center on noon of selected day
                        }
                        showDatePicker = false
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding
                ) {
                    Text(stringResource(R.string.go))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                    Text(stringResource(R.string.cancel))
                }
            }
        ) {
            DatePicker(state = datePickerState)
        }
    }
}

/** Which spot a journal chip rests in: its slot or pile layer, and how far it peeks or spreads from it. */
private data class JournalChipSpot(val slot: JournalChipSlot, val front: Long, val depth: Int, val shiftX: Int, val shiftY: Int)

/**
 * A journal chip or sensor label follows the plot during pan and zoom. Only a change of
 * slot animates its offset from the anchor.
 */
internal class ChartLabelMotion<Spot>(private var spot: Spot, private var target: Offset) {
    // How far the chip still is from its spot, springing to nothing.
    private val lag = Animatable(Offset.Zero, Offset.VectorConverter)
    // The jump a new spot made, until [settle] hands it to [lag].
    private var jump = Offset.Zero

    val position: Offset get() = target + lag.value + jump

    val isSettled: Boolean get() = jump == Offset.Zero && !lag.isRunning

    fun moveTo(spot: Spot, target: Offset) {
        if (spot != this.spot) {
            jump += this.target - target
            this.spot = spot
        }
        this.target = target
    }

    suspend fun settle() {
        if (jump != Offset.Zero) {
            val from = lag.value + jump
            jump = Offset.Zero
            lag.snapTo(from)
        }
        if (lag.value != Offset.Zero) lag.animateTo(Offset.Zero, ExpressiveMotion.defaultSpatial())
    }
}

private fun chartMealShape(marker: JournalChartMarker, duration: Int?): JournalMealShape? =
    if (marker.type == JournalEntryType.CARBS) {
        JournalMealShape.entries.firstOrNull { it != JournalMealShape.MIXED && it.durationMinutes == duration }
    } else null

@Composable
internal fun JournalMarkerChip(
    marker: JournalChartMarker,
    label: String,
    activePointerIds: MutableSet<PointerId>,
    widthPx: Float,
    modifier: Modifier = Modifier,
    stackCount: Int = 0,
    dimmed: Boolean = false,
    hiddenFromAccessibility: Boolean = false,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    onHoverChange: (Boolean) -> Unit = {},
    macros: String? = null,
    mealDuration: Int? = marker.durationMinutes,
    onClick: (() -> Unit)?
) {
    val tint = Color(marker.accentColor)
    // The input handler is keyed on this callback; a stable one keeps it from restarting
    // whenever the chip recomposes while a group moves.
    val currentOnClick by rememberUpdatedState(onClick)
    val activate = remember { { currentOnClick?.invoke() ?: Unit } }
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()
    val currentOnHoverChange by rememberUpdatedState(onHoverChange)
    LaunchedEffect(hovered) { currentOnHoverChange(hovered) }
    DisposableEffect(Unit) { onDispose { currentOnHoverChange(false) } }
    // The chart lays chips out at their measured width, so the chip takes exactly that width.
    val widthDp = with(LocalDensity.current) { widthPx.toDp() }
    val mealShape = chartMealShape(marker, mealDuration)
    val countDescription = if (stackCount > 1) {
        pluralStringResource(R.plurals.journal_chart_marker_count_description, stackCount, stackCount)
    } else {
        null
    }
    // A chip peeking out from behind its pile's front is toned down, so the front reads first.
    val dim by animateFloatAsState(if (dimmed) 1f else 0f, ExpressiveMotion.defaultEffects(), label = "JournalChipDim")
    Box(
        modifier = modifier
            .then(if (onClick != null) Modifier.journalMarkerInput(activePointerIds, activate) else Modifier)
            .hoverable(hoverSource)
            .then(if (hiddenFromAccessibility) Modifier.semantics { hideFromAccessibility() } else Modifier)
    ) {
        // ui-guardrails: allow-begin offgrid_spacing, offscale_radius - journal chip metrics as tuned in #572; the chart's chip layout measures them
        Surface(
            modifier = Modifier.width(widthDp),
            shape = RoundedCornerShape(14.dp),
            // Opaque, so where chips overlap the one behind shows as a clean edge rather than
            // bleeding its label through.
            color = androidx.compose.ui.graphics.lerp(
                MaterialTheme.colorScheme.surfaceContainerHigh,
                MaterialTheme.colorScheme.surfaceContainerLow,
                dim
            ),
            border = BorderStroke(1.dp, tint.copy(alpha = 0.18f * (1f - dim * 0.7f))),
            tonalElevation = 0.dp,
            shadowElevation = 0.dp
        ) {
            Row(
                modifier = Modifier
                    .padding(horizontal = 8.dp, vertical = 5.dp)
                    .graphicsLayer { alpha = 1f - dim * 0.6f },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = icon ?: when (marker.type) {
                        JournalEntryType.INSULIN -> Symbols.VaccinesFilled
                        JournalEntryType.CARBS -> chartMealIcon(mealShape)
                        JournalEntryType.FINGERSTICK -> Symbols.BloodtypeFilled
                        JournalEntryType.ACTIVITY -> Symbols.DirectionsRunFilled
                        JournalEntryType.BLOOD_PRESSURE -> Symbols.SpeedFilled
                        JournalEntryType.NOTE -> Symbols.LabelFilled
                        JournalEntryType.TEMP_BASAL -> Symbols.VaccinesFilled
                    },
                    contentDescription = mealShape?.let { stringResource(it.labelRes) },
                    tint = tint,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Column {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 88.dp)
                    )
                    // ui-guardrails: allow-end
                    if (macros != null) {
                        Text(
                            text = macros,
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 104.dp)
                        )
                    }
                }
            }
        }
        // Sits on the pill's corner rather than inside it, so a count coming and going never
        // changes the chip's width or moves its neighbours.
        if (countDescription != null) {
            Badge(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 6.dp, y = (-6).dp)
                    .clearAndSetSemantics { contentDescription = countDescription },
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
            ) {
                Text(text = stringResource(R.string.journal_chart_marker_count, stackCount))
            }
        }
    }
}

/** How much taller than the band a day that peaks above the typical one may stand. */
private const val INSULIN_BAND_OVERFLOW = 1.6f

/** Where [rate] units an hour sits on the chart, the band's height standing for [scale]. */
private fun insulinRateToY(rate: Float, scale: Float, chartHeight: Float, bandHeight: Float): Float =
    chartHeight - (rate / scale).coerceIn(0f, INSULIN_BAND_OVERFLOW) * bandHeight

/** Each insulin's layer in the band, by name and colour: the longest-acting at the bottom. */
private fun insulinLayersOf(markers: List<JournalChartMarker>): Map<Pair<String, Int>, Int> =
    markers.filter { it.type == JournalEntryType.INSULIN }
        .groupBy { it.title to it.accentColor }
        .entries
        .sortedByDescending { (_, doses) -> doses.maxOf { it.curvePoints.lastOrNull()?.minute ?: 0 } }
        .withIndex()
        .associate { (index, entry) -> entry.key to index }

/** Every insulin dose with a curve, in its layer. */
private fun insulinDosesOf(
    markers: List<JournalChartMarker>,
    layers: Map<Pair<String, Int>, Int>
): List<InsulinActivityStack.Dose> = markers.mapNotNull { marker ->
    if (marker.type != JournalEntryType.INSULIN || marker.curvePoints.size < 2) return@mapNotNull null
    InsulinActivityStack.Dose(
        timestamp = marker.timestamp,
        units = marker.amount ?: 0f,
        points = marker.curvePoints,
        layer = layers[marker.title to marker.accentColor] ?: return@mapNotNull null,
        steadyState = marker.curveEvidence == JournalCurveEvidence.SOURCE_STEADY_STATE
    )
}

/** The insulin band's full height: a fifth of the chart, kept between 40 and 88 dp. */
private fun androidx.compose.ui.unit.Density.insulinBandHeightFor(chartHeightPx: Float): Float =
    (chartHeightPx * 0.2f).coerceIn(40.dp.toPx(), 88.dp.toPx())

/** The separate dose curve's height, shared by its drawing and label anchor. */
internal fun Density.insulinSeparateCurveHeight(amount: Float?, chartHeight: Float): Float {
    val base = (chartHeight * 0.018f).coerceIn(5.dp.toPx(), 12.dp.toPx())
    val extra = (chartHeight * 0.20f).coerceIn(72.dp.toPx(), 156.dp.toPx())
    val doseUnits = (amount ?: 0.5f).coerceAtLeast(0.05f)
    val amountFactor = (ln(1f + doseUnits) / ln(1f + 18f)).coerceIn(0.08f, 1f)
    return base + extra * amountFactor
}

internal fun Modifier.journalMarkerInput(
    activePointerIds: MutableSet<PointerId>,
    activateMarker: () -> Unit
): Modifier = this
    .minimumInteractiveComponentSize()
    .semantics(mergeDescendants = true) {
        role = Role.Button
        onClick(action = {
            activateMarker()
            true
        })
    }
    .pointerInput(activePointerIds, activateMarker) {
        awaitEachGesture {
            val down = awaitFirstDown(
                requireUnconsumed = false,
                pass = PointerEventPass.Initial
            )
            val gate = JournalMarkerGestureGate(viewConfiguration.touchSlop)
            activePointerIds.add(down.id)
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change == null) {
                        gate.cancel()
                        break
                    }
                    gate.observe(
                        displacementX = change.position.x - down.position.x,
                        displacementY = change.position.y - down.position.y,
                        pointerCount = event.changes.size
                    )
                    if (!change.pressed) {
                        if (gate.shouldClick(change.changedToUp())) {
                            change.consume()
                            activateMarker()
                        }
                        break
                    }
                }
            } finally {
                activePointerIds.remove(down.id)
            }
        }
    }

/**
 * Countdown next to the clock glyph on the active-insulin chip. Rendered as "2 h 40 min"
 * rather than "02:40" so it cannot be mistaken for a wall-clock time.
 */
private fun formatRemainingDuration(context: android.content.Context, remainingMillis: Long?): String? {
    if (remainingMillis == null || remainingMillis <= 0L) return null
    val totalMinutes = (remainingMillis / 60_000L).toInt()
    val hours = totalMinutes / 60
    val minutes = totalMinutes % 60
    return when {
        hours == 0 -> context.getString(R.string.stats_duration_minutes, minutes)
        minutes == 0 -> context.getString(R.string.stats_duration_hours, hours)
        else -> context.getString(R.string.stats_duration_hours_minutes, hours, minutes)
    }
}

/** Shared spring for the active-insulin chip's size and corner morph, so they move as one. */
private fun <T> activeInsulinMotionSpec() = ExpressiveMotion.defaultSpatial<T>()

/**
 * Which local calendar day a timestamp falls in, as a day number.
 *
 * Cheap enough to call on every pan frame, unlike the `SimpleDateFormat` comparison it
 * replaced. The DST-shortened day is off by an hour at its boundary, which is invisible
 * for a header label.
 */
@Composable
internal fun rememberChartSpringState(
    targetProvider: () -> Float,
    dampingRatio: Float = Spring.DampingRatioNoBouncy,
    stiffness: Float = Spring.StiffnessMedium,
    visibilityThreshold: Float = Spring.DefaultDisplacementThreshold,
    snapImmediatelyProvider: (() -> Boolean)? = null,
): State<Float> {
    val state = remember {
        mutableFloatStateOf(androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation(targetProvider))
    }
    val currentTargetProvider by rememberUpdatedState(targetProvider)
    val currentSnapProvider by rememberUpdatedState(snapImmediatelyProvider)
    LaunchedEffect(dampingRatio, stiffness, visibilityThreshold) {
        val spec = androidx.compose.animation.core.FloatSpringSpec(
            dampingRatio = dampingRatio,
            stiffness = stiffness,
            visibilityThreshold = visibilityThreshold,
        )
        var velocity = 0f
        while (true) {
            val wakeTarget = snapshotFlow { currentTargetProvider() }.first { target ->
                target.isFinite() && target != state.floatValue
            }
            val durationScale = coroutineContext[androidx.compose.ui.MotionDurationScale]?.scaleFactor ?: 1f
            if (!durationScale.isFinite() || durationScale <= 0f || currentSnapProvider?.invoke() == true || !state.floatValue.isFinite()) {
                state.floatValue = wakeTarget
                velocity = 0f
                continue
            }
            var lastFrameNanos = Long.MIN_VALUE
            var segmentStartValue = state.floatValue
            var segmentStartVelocity = velocity
            var segmentTarget = wakeTarget
            var segmentElapsedNanos = 0L
            var segmentDurationNanos = spec.getDurationNanos(segmentStartValue, segmentTarget, segmentStartVelocity)
            while (true) {
                val frameNanos = androidx.compose.runtime.withFrameNanos { it }
                val target = androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                    currentTargetProvider()
                }
                if (!target.isFinite()) {
                    velocity = 0f
                    break
                }
                val scale = coroutineContext[androidx.compose.ui.MotionDurationScale]?.scaleFactor ?: 1f
                if (!scale.isFinite() || scale <= 0f || currentSnapProvider?.invoke() == true) {
                    state.floatValue = target
                    velocity = 0f
                    break
                }
                if (lastFrameNanos == Long.MIN_VALUE) {
                    lastFrameNanos = frameNanos
                    if (target != segmentTarget) {
                        segmentTarget = target
                        segmentDurationNanos = spec.getDurationNanos(segmentStartValue, segmentTarget, segmentStartVelocity)
                    }
                    continue
                }
                val rawDtNanos = (frameNanos - lastFrameNanos).coerceAtLeast(0L)
                lastFrameNanos = frameNanos
                if (target != segmentTarget) {
                    segmentStartValue = state.floatValue
                    segmentStartVelocity = velocity
                    segmentTarget = target
                    segmentElapsedNanos = 0L
                    segmentDurationNanos = spec.getDurationNanos(segmentStartValue, segmentTarget, segmentStartVelocity)
                }
                val scaledDt = rawDtNanos.toDouble() / scale.toDouble()
                val remainingNanos = (segmentDurationNanos - segmentElapsedNanos).coerceAtLeast(0L)
                if (!scaledDt.isFinite() || scaledDt >= remainingNanos.toDouble()) {
                    state.floatValue = segmentTarget
                    velocity = 0f
                    break
                }
                segmentElapsedNanos += scaledDt.toLong().coerceAtLeast(0L)
                val nextValue = spec.getValueFromNanos(segmentElapsedNanos, segmentStartValue, segmentTarget, segmentStartVelocity)
                val nextVelocity = spec.getVelocityFromNanos(segmentElapsedNanos, segmentStartValue, segmentTarget, segmentStartVelocity)
                if (!nextValue.isFinite() || !nextVelocity.isFinite()) {
                    state.floatValue = segmentTarget
                    velocity = 0f
                    break
                }
                state.floatValue = nextValue
                velocity = nextVelocity
            }
        }
    }
    return state
}

@Composable
internal fun ObserveChartViewportSnapshot(
    onViewportSnapshotChanged: ((ChartViewportSnapshot) -> Unit)?,
    resolutionKey: Any,
    centerTimeState: androidx.compose.runtime.LongState,
    visibleDurationState: androidx.compose.runtime.LongState,
    selectedPointProvider: () -> GlucosePoint?,
    sourcePointAt: (Long) -> GlucosePoint?,
) {
    LaunchedEffect(onViewportSnapshotChanged, resolutionKey) {
        val callback = onViewportSnapshotChanged ?: return@LaunchedEffect
        snapshotFlow {
            val ct = centerTimeState.longValue
            val dur = visibleDurationState.longValue
            val sel = selectedPointProvider()
            ChartViewportSnapshot(
                startMillis = ct - dur / 2,
                endMillis = ct + dur / 2,
                visiblePoints = emptyList(),
                selectedPoint = sel?.let { sourcePointAt(it.timestamp) ?: it }
            )
        }.collect { snapshot ->
            callback(snapshot)
        }
    }
}

@Composable
private fun rememberChartClockMillis(owner: androidx.lifecycle.LifecycleOwner): androidx.compose.runtime.LongState {
    val clockState = remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val now = System.currentTimeMillis()
                clockState.longValue = now
                val delayToNextMinuteMs = (60_000L - Math.floorMod(now, 60_000L)).coerceAtLeast(1_000L)
                kotlinx.coroutines.delay(delayToNextMinuteMs)
            }
        }
    }
    return clockState
}

internal fun isChartHeaderToday(
    centerTimeMs: Long,
    nowMs: Long,
    zone: java.util.TimeZone = java.util.TimeZone.getDefault(),
): Boolean = localDayIndex(centerTimeMs, zone) == localDayIndex(nowMs, zone)

internal fun shouldShowChartHeaderDate(
    centerTimeMs: Long,
    nowMs: Long,
    zone: java.util.TimeZone = java.util.TimeZone.getDefault(),
): Boolean {
    return localDayIndex(centerTimeMs, zone) != localDayIndex(nowMs, zone) &&
        abs(nowMs - centerTimeMs) >= 4L * 60L * 60L * 1000L
}

private fun localDayIndex(
    millis: Long,
    zone: java.util.TimeZone = java.util.TimeZone.getDefault(),
): Long {
    return Math.floorDiv(millis + zone.getOffset(millis), 86_400_000L)
}

private class CachedYAxisLabel(
    val text: String,
    val widthPx: Float,
    val heightPx: Int,
)

private fun List<GlucosePoint>.firstPointIndexAtOrAfter(timeMs: Long): Int {
    var lo = 0
    var hi = size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (this[mid].timestamp < timeMs) lo = mid + 1 else hi = mid
    }
    return lo
}

private fun List<GlucosePoint>.firstPointIndexAfter(timeMs: Long): Int {
    var lo = 0
    var hi = size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (this[mid].timestamp <= timeMs) lo = mid + 1 else hi = mid
    }
    return lo
}

private class ChartSurfaceRef(
    var coordinates: LayoutCoordinates? = null,
    var onScreen: Offset = Offset.Zero,
)

@Composable
private fun BoxWithConstraintsScope.ChartPlotOverlayScope(
    content: @Composable BoxWithConstraintsScope.() -> Unit,
) {
    content()
}

@Composable
private fun ChartRecomposeScope(
    content: @Composable () -> Unit,
) {
    content()
}

private fun resolveGraphRangeDefaults(
    requestedLow: Float,
    requestedHigh: Float,
    fallbackLow: Float,
    fallbackHigh: Float
): Pair<Float, Float> {
    val safeLow = requestedLow.takeIf { it.isFinite() && it >= 0f } ?: fallbackLow
    val safeHigh = requestedHigh.takeIf { it.isFinite() && it > safeLow + 0.1f } ?: fallbackHigh
    return if (safeHigh > safeLow + 0.1f) {
        safeLow to safeHigh
    } else {
        fallbackLow to fallbackHigh
    }
}
