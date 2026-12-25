package tk.glucodata.ui

import tk.glucodata.ui.util.readableOn
import tk.glucodata.ui.util.semanticReadableOn
import tk.glucodata.ui.util.DashboardMutedContrastFloor
import android.view.HapticFeedbackConstants
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Box
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.togetherWith
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import tk.glucodata.ui.theme.displayLargeExpressive
import tk.glucodata.ui.theme.labelSmallPrim
import tk.glucodata.ui.theme.labelLargeExpressive
import tk.glucodata.ui.components.CompactSheetDragHandle
import tk.glucodata.ui.components.StableModalBottomSheet
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.animation.core.Animatable
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tk.glucodata.ui.theme.displayLargeExpressive
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import tk.glucodata.ui.util.ExpressiveMotion
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.material3.LocalContentColor
import androidx.compose.ui.draw.scale
import androidx.compose.foundation.clickable
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.expandVertically
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.draw.rotate as modifierRotate
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.lerp
import kotlin.math.cos
import kotlin.math.sin
import tk.glucodata.R
import tk.glucodata.SensorIdentity
import tk.glucodata.Applic
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.DisplayDataState
import androidx.compose.ui.graphics.toArgb
import tk.glucodata.GlucoseRangeColors
import tk.glucodata.TrendProjection
import tk.glucodata.Notify
import tk.glucodata.UiRefreshBus
import tk.glucodata.logic.TrendEngine
import tk.glucodata.ui.util.AdaptiveContentWidthClass
import tk.glucodata.ui.util.adaptiveContentWidthClass
import tk.glucodata.ui.util.rememberAdaptiveWindowMetrics
import tk.glucodata.ui.symbols.Symbols

private data class TrendCornerWeights(
    val topStart: Float,
    val topEnd: Float,
    val bottomEnd: Float,
    val bottomStart: Float
)

private data class GlucoseHeroTone(
    val tint: Color,
    val blendFraction: Float
)

private fun lerpFloat(start: Float, end: Float, fraction: Float): Float =
    start + (end - start) * fraction.coerceIn(0f, 1f)

private fun fallbackLowThreshold(isMmol: Boolean): Float = GlucoseRangeColors.defaultLow(isMmol)

private fun fallbackHighThreshold(isMmol: Boolean): Float = GlucoseRangeColors.defaultHigh(isMmol)

private fun fallbackVeryLowThreshold(isMmol: Boolean): Float = GlucoseRangeColors.defaultVeryLow(isMmol)

private fun fallbackVeryHighThreshold(isMmol: Boolean): Float = GlucoseRangeColors.defaultVeryHigh(isMmol)

// The band/severity maths lives in tk.glucodata.GlucoseValueTone so the watch
// paints from the same computation instead of its own approximation.
private fun glucoseHeroTone(
    value: Float?,
    isFreshData: Boolean,
    isDark: Boolean,
    isMmol: Boolean,
    targetLow: Float,
    targetHigh: Float,
    veryLowThreshold: Float,
    veryHighThreshold: Float
): GlucoseHeroTone? = tk.glucodata.GlucoseValueTone.heroTone(
    value = value,
    isDark = isDark,
    isMmol = isMmol,
    targetLow = targetLow,
    targetHigh = targetHigh,
    veryLowThreshold = veryLowThreshold,
    veryHighThreshold = veryHighThreshold,
    isFreshData = isFreshData
)?.let { tone ->
    GlucoseHeroTone(tint = Color(tone.tintArgb), blendFraction = tone.blendFraction)
}

private fun trendCornerWeightsFromVelocity(velocity: Float): TrendCornerWeights {
    val angleDeg = (-velocity * 25f).coerceIn(-90f, 90f)
    val angleRad = Math.toRadians(angleDeg.toDouble())
    val dirX = cos(angleRad).toFloat()
    val dirY = sin(angleRad).toFloat()

    fun cornerRoundWeight(cornerX: Float, cornerY: Float): Float {
        val dot = ((dirX * cornerX + dirY * cornerY) * 0.70710677f).coerceIn(-1f, 1f)
        return if (dot >= 0f) {
            // Toward direction: sharper as dot increases.
            lerpFloat(0.88f, 0.08f, dot)
        } else {
            // Opposite side: extra rounded.
            lerpFloat(0.88f, 1f, -dot)
        }
    }

    return TrendCornerWeights(
        topStart = cornerRoundWeight(-1f, -1f),
        topEnd = cornerRoundWeight(1f, -1f),
        bottomEnd = cornerRoundWeight(1f, 1f),
        bottomStart = cornerRoundWeight(-1f, 1f)
    )
}

private fun directionalRadius(weight: Float, min: Dp, max: Dp): Dp = lerp(min, max, weight.coerceIn(0f, 1f))

/** How much of each corner a pressed header card gives up: the trend shape stays, tighter. */
private const val HeaderPressSqueeze = 0.4f

private fun Dp.squeezed(squeeze: Float): Dp = (this * (1f - HeaderPressSqueeze * squeeze)).coerceAtLeast(0.dp)

/**
 * 0 at rest, 1 while pressed. In on the fast spatial spring, which overshoots a little, as a
 * button's press does; out on the default one, so the card settles back rather than snaps.
 */
@Composable
private fun rememberPressSqueeze(interactionSource: MutableInteractionSource): androidx.compose.runtime.State<Float> {
    val pressed by interactionSource.collectIsPressedAsState()
    return animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = if (pressed) ExpressiveMotion.fastSpatial() else ExpressiveMotion.defaultSpatial(),
        label = "HeaderPressSqueeze"
    )
}

private const val CalibrationDeleteSwipeThresholdFraction = 0.4f

@Composable
internal fun DashboardCombinedHeader(

    currentGlucose: String,
    currentRate: Float,
    viewMode: Int,
    latestPoint: GlucosePoint?,
    sensorName: String,
    daysRemaining: String,
    sensorStatus: String,
    activeSensors: List<String> = emptyList(),
    selectedSensorIds: List<String> = activeSensors,
    sensorProgress: Float = 0f,
    sensorHoursRemaining: Long = 999L,
    currentDay: Int = 0,
    history: List<GlucosePoint> = emptyList(),
    calibratedValue: Float? = null,
    currentSnapshot: CurrentDisplaySource.Snapshot? = null,
    dataState: DisplayDataState.Status? = null,
    isMmol: Boolean,
    targetLow: Float = fallbackLowThreshold(isMmol),
    targetHigh: Float = fallbackHighThreshold(isMmol),
    veryLowThreshold: Float = fallbackVeryLowThreshold(isMmol),
    veryHighThreshold: Float = fallbackVeryHighThreshold(isMmol),
    valueRangeColorsEnabled: Boolean = false,
    arrowForecastColorsEnabled: Boolean = false,
    showDelta: Boolean = false,
    showReadingAge: Boolean = false,
    deltaIntervalMinutes: Int = tk.glucodata.GlucoseDelta.DEFAULT_INTERVAL_MINUTES,
    peerReadings: List<PeerCurrentReading> = emptyList(),
    lastReadingsBySensor: Map<String, Long> = emptyMap(),
    onPeerReadingClick: (String) -> Unit = {},
    onHeroClick: () -> Unit = {},
    onAddSensorClick: () -> Unit = {},
    onSensorCardClick: () -> Unit = {},
    // The alarm quiet window: 0 = none, and then nothing is drawn. A running one
    // shows as a chip with its end time; tapping it opens the quiet-window screen.
    quietWindowUntilMs: Long = 0L,
    onQuietWindowClick: () -> Unit = {},
    sensorControlsExpanded: Boolean? = null,
    sensorControlsExpansion: State<Float>? = null,
    onSensorControlsAnchor: ((DashboardSensorControlsAnchor) -> Unit)? = null
) {
    // Determine Colors based on logic
    // Glucose: primary tonal surface with a very light range tint when fresh data is out of range.
    val glucoseBaseContainerColor = MaterialTheme.colorScheme.primaryContainer
    val glucoseContentColor = MaterialTheme.colorScheme.onPrimaryContainer

    // Sensor: Surface Variant (Tonal) vs Tertiary Container (Expiring)
    // FIX: Replaced fragile string matching (failed in Dutch, false positive in English for "1 days in use")
    // with robust progress-based logic. >90% progress (approx <1.4 days left) triggers Expiring state.
    val isExpiring = sensorProgress > 0.90f
    // FIX: User reported "Silly" contrast in Dark Mode with surfaceVariant (too bright/green).
    // Switched to primaryContainer to match the Glucose Card (Left) for a cohesive dark look.
    // The darker variant is the 40% tone over the screen background, flattened: see-through,
    // it let the chart's grid show through the card once the chart runs behind the header.
    val sensorContainerColor = if (isExpiring) {
        MaterialTheme.colorScheme.tertiaryContainer
    } else {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
            .compositeOver(MaterialTheme.colorScheme.background)
    }
    val sensorContentColor = (if (isExpiring) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onPrimaryContainer)
        .readableOn(sensorContainerColor, MaterialTheme.colorScheme.onSurface)

    // The arrow and Δ describe the shown value, so they end at its reading. With Fewer
    // readings on the current value, that is the last completed interval's reading, older
    // than the newest stored one; readings after it must not move the arrow or the Δ.
    val movementHistory = remember(history, currentSnapshot?.timeMillis) {
        val shownAt = currentSnapshot?.timeMillis
        if (shownAt == null || (history.lastOrNull()?.timestamp ?: Long.MIN_VALUE) <= shownAt) {
            history
        } else {
            history.filter { it.timestamp <= shownAt }
        }
    }
    // Advanced Trend
    val trendResult = remember(movementHistory, latestPoint, currentSnapshot) {
        if (movementHistory.isNotEmpty()) {
             // Map Kotlin UI points to Native Java points for shared TrendEngine
             val nativeList = movementHistory.map { tk.glucodata.GlucosePoint(it.timestamp, it.value, it.rawValue) }
             // The canonical trend list (live-augmented, newest-anchored window) —
             // the same points the notification and broadcast arrows regress over.
             val trendPoints = tk.glucodata.DisplayTrendSource.resolveTrendPoints(nativeList, currentSnapshot, null)
             tk.glucodata.logic.TrendEngine.calculateTrend(trendPoints, useRaw = (viewMode == 1 || viewMode == 3), isMmol = isMmol)
        } else if (latestPoint != null) {
            // Fallback
             val nativeList = listOf(tk.glucodata.GlucosePoint(latestPoint.timestamp, latestPoint.value, latestPoint.rawValue))
             tk.glucodata.logic.TrendEngine.calculateTrend(nativeList, useRaw = (viewMode == 1 || viewMode == 3), isMmol = isMmol)
        } else {
            tk.glucodata.logic.TrendEngine.TrendResult(tk.glucodata.logic.TrendEngine.TrendState.Unknown, 0f, 0f, 0f, 0f)
        }
    }
    val adaptiveMetrics = rememberAdaptiveWindowMetrics()
    val isLandscape = adaptiveMetrics.isLandscape
    val cornerWeights = remember(trendResult.velocity) { trendCornerWeightsFromVelocity(trendResult.velocity) }
    // The trend shape moves on the slow spatial spring: a new reading settles the corners
    // with a little give rather than snapping them.
    val cornerAnimSpec = ExpressiveMotion.slowSpatial<Dp>()

    val heroTopStart by animateDpAsState(
        targetValue = directionalRadius(cornerWeights.topStart, 22.dp, 52.dp),
        animationSpec = cornerAnimSpec,
        label = "HeroTopStartRadius"
    )
    val heroTopEnd by animateDpAsState(
        targetValue = directionalRadius(cornerWeights.topEnd, 8.dp, 24.dp),
        animationSpec = cornerAnimSpec,
        label = "HeroTopEndRadius"
    )
    val heroBottomEnd by animateDpAsState(
        targetValue = directionalRadius(cornerWeights.bottomEnd, 8.dp, 24.dp),
        animationSpec = cornerAnimSpec,
        label = "HeroBottomEndRadius"
    )
    val heroBottomStart by animateDpAsState(
        targetValue = directionalRadius(cornerWeights.bottomStart, 22.dp, 46.dp),
        animationSpec = cornerAnimSpec,
        label = "HeroBottomStartRadius"
    )

    val sensorTopStart by animateDpAsState(
        targetValue = directionalRadius(cornerWeights.topStart, 8.dp, 24.dp),
        animationSpec = cornerAnimSpec,
        label = "SensorTopStartRadius"
    )
    val sensorTopEnd by animateDpAsState(
        targetValue = directionalRadius(cornerWeights.topEnd, 20.dp, 46.dp),
        animationSpec = cornerAnimSpec,
        label = "SensorTopEndRadius"
    )
    val sensorBottomEnd by animateDpAsState(
        targetValue = directionalRadius(cornerWeights.bottomEnd, 22.dp, 52.dp),
        animationSpec = cornerAnimSpec,
        label = "SensorBottomEndRadius"
    )
    val sensorBottomStart by animateDpAsState(
        targetValue = directionalRadius(cornerWeights.bottomStart, 8.dp, 24.dp),
        animationSpec = cornerAnimSpec,
        label = "SensorBottomStartRadius"
    )

    // Both cards are buttons, and like the app's buttons they squeeze while pressed: every
    // corner tightens by the same share, so the trend shape stays readable under the finger.
    val heroInteraction = remember { MutableInteractionSource() }
    val sensorInteraction = remember { MutableInteractionSource() }
    val heroSqueeze by rememberPressSqueeze(heroInteraction)
    val sensorSqueeze by rememberPressSqueeze(sensorInteraction)

    // 1. Resolve Values using shared logic (with calibration if active)
    val refreshRevision by UiRefreshBus.revision.collectAsStateWithLifecycle(initialValue = 0L)
    val resolvedCurrentSnapshot = currentSnapshot ?: remember(refreshRevision, sensorName, currentGlucose, currentRate, latestPoint?.timestamp, viewMode) {
        CurrentDisplaySource.resolveCurrent(
            maxAgeMillis = Notify.glucosetimeout,
            preferredSensorId = sensorName.ifBlank { null }
        )
    }
    val sensorPresent = sensorName.isNotBlank() || activeSensors.isNotEmpty()
    val sensorDisplayName = remember(refreshRevision, sensorName) {
        tk.glucodata.drivers.icanhealth.ICanHealthRegistry.boxSerialFor(tk.glucodata.Applic.app, sensorName)
            ?: tk.glucodata.drivers.ManagedSensorRuntime.resolveUiSnapshot(sensorName, sensorName)
                ?.displayName?.takeIf { it.isNotBlank() }
            ?: sensorName
    }
    val cloneTransport = remember(refreshRevision, sensorName) {
        tk.glucodata.CloneTransportPresentation.sensorTransport(
            tk.glucodata.CloneSensorRegistry.liveTransportForSensor(sensorName),
        )
    }
    val isCloneSource = remember(refreshRevision, sensorName) {
        tk.glucodata.CloneSensorRegistry.isCloneSensor(sensorName)
    }
    val resolvedDataState = dataState ?: remember(
        resolvedCurrentSnapshot?.timeMillis,
        latestPoint?.timestamp,
        sensorPresent
    ) {
        DisplayDataState.resolve(
            sensorPresent = sensorPresent,
            currentTimestampMillis = resolvedCurrentSnapshot?.timeMillis ?: 0L,
            latestHistoryTimestampMillis = latestPoint?.timestamp ?: 0L
        )
    }
    val statusCopy = rememberDashboardDataStatusText(
        dataState = resolvedDataState,
        sensorStatus = sensorStatus
    )
    val isFreshData = resolvedDataState.isFresh
    val dvs = remember(resolvedCurrentSnapshot, latestPoint, viewMode, calibratedValue, isFreshData) {
        if (!isFreshData) {
            null
        } else {
            resolvedCurrentSnapshot?.displayValues ?: latestPoint?.let {
                getDisplayValues(it, viewMode, "", calibratedValue)
            }
        }
    }

    val heroDeltaText = if (showDelta && dvs != null) {
        val revision by tk.glucodata.data.calibration.CalibrationManager.revision.collectAsStateWithLifecycle()
        val shownAt = resolvedCurrentSnapshot?.timeMillis ?: latestPoint?.timestamp
        remember(history, shownAt, dvs.primaryValue, sensorName, revision, isMmol, deltaIntervalMinutes, viewMode) {
            shownAt?.let {
                readingDeltas(
                    listOf(it), history, isMmol, deltaIntervalMinutes,
                    useRaw = viewMode == 1 || viewMode == 3, sensorId = sensorName,
                    shownPrimary = dvs.primaryValue
                ).single()?.text
            }
        }
    } else null

    // Only while the reading is fresh: past the display timeout the counter would
    // grow unbounded ("143m") in a card that is ~90dp of content, and the row
    // below already names the state in bigger type by then.
    val primaryReadingMillis = if (isFreshData) {
        resolvedCurrentSnapshot?.timeMillis?.takeIf { it > 0L }
            ?: latestPoint?.timestamp?.takeIf { it > 0L }
    } else {
        null
    }

    val primaryText = dvs?.primaryStr ?: currentGlucose
    // The newest point's credible interval, when the active estimator reports
    // one. Rendered as a quiet second line under the value rather than a badge:
    // it is context for the number above it, not a separate fact.
    val uncertaintyEnabled = rememberUncertaintyRibbonEnabled()
    val currentRangeText = remember(history, latestPoint, sensorName, resolvedCurrentSnapshot, isMmol, viewMode, isFreshData, uncertaintyEnabled) {
        heroUncertaintyText(
            history, latestPoint, sensorName, resolvedCurrentSnapshot?.sensorId,
            resolvedCurrentSnapshot?.timeMillis ?: latestPoint?.timestamp ?: 0L,
            viewMode, isMmol, isFreshData, uncertaintyEnabled
        )
    }
    val observedMain = dvs?.takeIf {
        val owner = resolvedCurrentSnapshot?.sensorId ?: latestPoint?.sensorSerial
        owner != null && tk.glucodata.SensorIdentity.matches(owner, sensorName)
    }?.let { values ->
        primaryReadingMillis?.let { at ->
            PeerCurrentReading(sensorName, values.primaryStr, values.secondaryStr,
                resolvedCurrentSnapshot?.rate ?: currentRate, at)
        }
    }
    val heroPeerReadings = rememberHeroPeerReadings(observedMain, peerReadings, isMmol)
    val selectedPeerReadings = selectedSensorIds
        .filterNot { sensorName.isNotBlank() && tk.glucodata.SensorIdentity.matches(it, sensorName) }
        .map { id ->
            val reading = heroPeerReadings.firstOrNull { tk.glucodata.SensorIdentity.matches(it.sensorId, id) }
            when {
                reading == null -> PeerCurrentReading(
                    id, "—", null, Float.NaN, lastReadingsBySensor[id] ?: 0L, available = false
                )
                reading.available && DisplayDataState.resolve(true, reading.timeMillis, 0L).isFresh -> reading
                else -> reading.copy(
                    timeMillis = maxOf(reading.timeMillis, lastReadingsBySensor[id] ?: 0L),
                    available = false,
                )
            }
        }
    val secondaryPeer = selectedPeerReadings.firstOrNull()
    val remainingPeers = selectedPeerReadings.drop(1)
    val showPeerSlots = secondaryPeer != null &&
        (resolvedDataState.hasData || selectedPeerReadings.any { it.available || it.timeMillis > 0L })
    val primaryUnavailable = statusCopy?.let {
        if (resolvedDataState.hasData) {
            tk.glucodata.ui.util.rememberSensorReadingAgeText(resolvedDataState.latestTimestampMillis)
        } else {
            tk.glucodata.drivers.ManagedSensorStatusPolicy.collapseSummaryStatus(sensorStatus)
        }
    }
    val secondaryText = dvs?.secondaryStr
    val tertiaryText = dvs?.tertiaryStr
    val hasSecondary = secondaryText != null
    val hasTertiary = tertiaryText != null
    val hasThreeValues = hasSecondary && hasTertiary
    val isDark = tk.glucodata.ui.isAppInDarkTheme()
    val glucoseTone = remember(
        dvs?.primaryValue,
        isFreshData,
        isDark,
        isMmol,
        targetLow,
        targetHigh,
        veryLowThreshold,
        veryHighThreshold,
        // Recompose the band tint when the user switches palette / edits a band.
        GlucosePaletteState.revision
    ) {
        glucoseHeroTone(
            value = dvs?.primaryValue,
            isFreshData = isFreshData,
            isDark = isDark,
            isMmol = isMmol,
            targetLow = targetLow,
            targetHigh = targetHigh,
            veryLowThreshold = veryLowThreshold,
            veryHighThreshold = veryHighThreshold
        )
    }
    val sensorColorRevision by tk.glucodata.SensorVisuals.colorRevision.collectAsStateWithLifecycle()
    val heroIdentityColor = remember(glucoseContentColor, sensorName, selectedSensorIds, sensorColorRevision, isFreshData) {
        if (isFreshData) Color(
            tk.glucodata.SensorVisuals.primaryValueColor(glucoseContentColor.toArgb(), sensorName, selectedSensorIds)
        ) else glucoseContentColor
    }
    // Explicit range coloring takes priority over the default sensor tint.
    val heroValueColor = if (valueRangeColorsEnabled && isFreshData) {
        val fallbackArgb = glucoseContentColor.toArgb()
        remember(dvs?.primaryValue, isDark, isMmol, targetLow, targetHigh, veryLowThreshold, veryHighThreshold, fallbackArgb) {
            Color(
                GlucoseRangeColors.trafficColorForValue(
                    dvs?.primaryValue ?: Float.NaN,
                    targetLow,
                    targetHigh,
                    veryLowThreshold,
                    veryHighThreshold,
                    isDark,
                    isMmol,
                    fallbackArgb
                )
            )
        }
    } else {
        heroIdentityColor
    }
    // Arrow: optionally colored by the 30-minute linear forecast (the value
    // says where you are, the arrow where you're heading). isFreshData uses
    // the display timeout, which is too lenient for a forecast: after a
    // reconnect gap the trend only describes the pre-gap drop, so the
    // classifier additionally caps the data age.
    val heroArrowColor = if (arrowForecastColorsEnabled && isFreshData) {
        val forecastRisk = remember(
            dvs?.primaryValue, trendResult, isMmol, resolvedDataState,
            targetLow, targetHigh, veryLowThreshold, veryHighThreshold
        ) {
            val toMgdl = if (isMmol) 18.016f else 1f
            TrendProjection.classify(
                (dvs?.primaryValue ?: Float.NaN) * toMgdl,
                trendResult.velocity,
                resolvedDataState.ageMillis,
                TrendProjection.DEFAULT_HORIZON_MINUTES,
                targetLow * toMgdl,
                targetHigh * toMgdl,
                veryLowThreshold * toMgdl,
                veryHighThreshold * toMgdl
            )
        }
        when (forecastRisk) {
            TrendProjection.OUT -> Color(GlucoseRangeColors.valueOut(isDark))
            TrendProjection.BORDERLINE -> Color(GlucoseRangeColors.valueBorderline(isDark))
            else -> heroValueColor
        }
    } else {
        heroValueColor
    }
    val targetGlucoseContainerColor = glucoseTone?.let { tone ->
        lerpColor(glucoseBaseContainerColor, tone.tint, tone.blendFraction)
    } ?: glucoseBaseContainerColor
    val glucoseContainerColor by animateColorAsState(
        targetValue = targetGlucoseContainerColor,
        animationSpec = spring(stiffness = Spring.StiffnessLow),
        label = "HeroRangeContainerColor"
    )

    val heroReading = HeroReading(
        primaryText = primaryText,
        primaryUnavailable = primaryUnavailable,
        secondaryText = secondaryText,
        tertiaryText = tertiaryText,
        deltaText = heroDeltaText,
        rangeText = currentRangeText,
        trend = trendResult,
        valueColor = heroValueColor.semanticReadableOn(glucoseContainerColor, minRatio = 3f),
        arrowColor = heroArrowColor.semanticReadableOn(glucoseContainerColor, minRatio = 3f),
        contentColor = glucoseContentColor.readableOn(glucoseContainerColor, MaterialTheme.colorScheme.onSurface),
        backgroundColor = glucoseContainerColor
    )
    val heroPeers = HeroPeers(
        mainSensorId = sensorName,
        paired = secondaryPeer,
        others = remainingPeers,
        selectedSensorIds = selectedSensorIds,
        uncertaintyEnabled = uncertaintyEnabled,
        onPeerClick = onPeerReadingClick
    )

    // With no sensor there is no sensor card, so nothing can name or count down a removed
    // one, and the reading card takes the sensor card's outer corners too.
    val showSensorCard = statusCopy?.isNoSensor != true
    val heroShape = RoundedCornerShape(
        topStart = heroTopStart.squeezed(heroSqueeze),
        topEnd = (if (showSensorCard) heroTopEnd else sensorTopEnd).squeezed(heroSqueeze),
        bottomEnd = (if (showSensorCard) heroBottomEnd else sensorBottomEnd).squeezed(heroSqueeze),
        bottomStart = heroBottomStart.squeezed(heroSqueeze)
    )
    val sensorShape = RoundedCornerShape(
        topStart = sensorTopStart.squeezed(sensorSqueeze),
        topEnd = sensorTopEnd.squeezed(sensorSqueeze),
        bottomEnd = sensorBottomEnd.squeezed(sensorSqueeze),
        bottomStart = sensorBottomStart.squeezed(sensorSqueeze)
    )

    // Priority: the status when it matters, else the lifetime ("1 / 14").
    val lifecycleShown = sensorHoursRemaining in 0L..24L || daysRemaining.isNotEmpty()
    val heroOwnsAwaitingStatus = resolvedDataState.isAwaitingData && statusCopy != null && lifecycleShown
    val sensorPanelStatus = sensorStatus.takeIf {
        shouldShowDashboardSensorStatus(
            isCloneSource = isCloneSource,
            isFreshData = isFreshData,
            sensorStatus = sensorStatus,
            heroOwnsAwaitingStatus = heroOwnsAwaitingStatus,
        )
    }

    // The header knows its width before it composes: every size-dependent choice below is
    // made for the width the cards really get, in the same pass, not a frame later.
    var sensorPanelCrowded by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val rowWidthPx = constraints.maxWidth
        val stacked = isLandscape
        val heroShareWidthPx = if (stacked || !showSensorCard) {
            rowWidthPx
        } else {
            heroSensorBaseSplit(rowWidthPx - with(LocalDensity.current) { HeroSensorGap.roundToPx() }).first
        }
        val heroLayout = resolveHeroLayout(
            widthPx = heroShareWidthPx,
            isCompactWindow = adaptiveMetrics.isCompact,
            isLandscape = isLandscape,
            reading = heroReading,
            peers = heroPeers,
            hasStatus = statusCopy != null && !showPeerSlots,
            sensorPanelCrowded = sensorPanelCrowded
        )

        val heroCard: @Composable (Modifier) -> Unit = { modifier ->
            DashboardHeroCard(
                layout = heroLayout,
                reading = heroReading,
                peers = heroPeers,
                statusCopy = statusCopy,
                showPeerSlots = showPeerSlots,
                isLandscape = isLandscape,
                widthPx = heroShareWidthPx,
                containerColor = glucoseContainerColor,
                shape = heroShape,
                interactionSource = heroInteraction,
                onClick = onHeroClick,
                onAddSensorClick = onAddSensorClick,
                modifier = modifier
            )
        }
        val sensorPanel: @Composable (Modifier) -> Unit = { modifier ->
            DashboardSensorPanel(
                displayName = sensorDisplayName,
                isCloneSource = isCloneSource,
                cloneTransport = cloneTransport,
                activeSensors = activeSensors,
                statusText = sensorPanelStatus,
                daysText = daysRemaining,
                hoursRemaining = sensorHoursRemaining,
                currentDay = currentDay,
                progress = sensorProgress,
                noiseLevel = if (isFreshData) trendResult.noiseLevel else 0f,
                readingMillis = if (showReadingAge) primaryReadingMillis else null,
                quietWindowUntilMs = quietWindowUntilMs,
                containerColor = sensorContainerColor,
                contentColor = sensorContentColor,
                shape = sensorShape,
                interactionSource = sensorInteraction,
                onClick = onSensorCardClick,
                onQuietWindowClick = onQuietWindowClick,
                controlsExpanded = sensorControlsExpanded,
                controlsExpansion = sensorControlsExpansion,
                controlsTowardEnd = stacked,
                onControlsAnchor = onSensorControlsAnchor,
                modifier = modifier
            )
        }

        if (stacked) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                heroCard(Modifier.fillMaxWidth())
                if (showSensorCard) {
                    sensorPanel(Modifier.fillMaxWidth())
                }
            }
        } else {
            HeroSensorSplit(
                heroNeedPx = heroLayout.contentNeedPx,
                heroRoomyNeedPx = heroLayout.roomyContentNeedPx,
                onPanelCrowded = { sensorPanelCrowded = it },
                modifier = Modifier.fillMaxWidth(),
                pressBias = { sensorSqueeze - heroSqueeze }
            ) {
                heroCard(Modifier)
                if (showSensorCard) {
                    sensorPanel(Modifier)
                }
            }
        }
    }
}

/** What the reading card says, resolved once by the header. */
private class HeroReading(
    val primaryText: String,
    val primaryUnavailable: String?,
    val secondaryText: String?,
    val tertiaryText: String?,
    val deltaText: String?,
    val rangeText: String?,
    val trend: TrendEngine.TrendResult,
    val valueColor: Color,
    val arrowColor: Color,
    val contentColor: Color,
    val backgroundColor: Color
) {
    val hasThreeValues: Boolean get() = secondaryText != null && tertiaryText != null
    val isSingleValue: Boolean get() = secondaryText == null && tertiaryText == null
    val pairedSupportText: String?
        get() = listOfNotNull(secondaryText, tertiaryText).joinToString(" · ").ifEmpty { null }
}

/** The other selected sensors' readings shown inside the reading card. */
private class HeroPeers(
    val mainSensorId: String,
    /** The peer drawn beside the main reading at nearly its size. */
    val paired: PeerCurrentReading?,
    /** The rest, as a strip of chips under the reading. */
    val others: List<PeerCurrentReading>,
    val selectedSensorIds: List<String>,
    val uncertaintyEnabled: Boolean,
    val onPeerClick: (String) -> Unit
) {
    val any: Boolean get() = paired != null || others.isNotEmpty()
}

/**
 * Every size the reading card's content uses, chosen for one card width: paddings, type
 * styles, the arrow, where the delta goes — and [contentNeedPx], what all of it adds up to.
 */
private class HeroLayout(
    val startPadding: Dp,
    val endPadding: Dp,
    val verticalPadding: Dp,
    /** The single-reading card height, which every other arrangement is pinned to. */
    val contentMinHeight: Dp,
    val trendIconSize: Dp,
    val clusterGap: Dp,
    val primaryStyle: TextStyle,
    val secondaryInlineStyle: TextStyle,
    val secondaryStackStyle: TextStyle,
    val tertiaryStackStyle: TextStyle,
    val statusTitleStyle: TextStyle,
    /**
     * A lone value with room beside it carries the delta there; otherwise, or when the
     * sensor panel needs that room, the delta sits under the arrow.
     */
    val deltaBesideValue: Boolean,
    /**
     * The width we reserve for the reading card, or null when it has none to spare.
     * A paired reading can use its existing fitted layout to make room for the panel.
     */
    val contentNeedPx: Int?,
    /** [contentNeedPx] with the delta beside the value, when the card would put it there. */
    val roomyContentNeedPx: Int?,
    val inlinePairMinWidthPx: Int?
) {
    val contentPadding: PaddingValues
        get() = PaddingValues(start = startPadding, top = verticalPadding, end = endPadding, bottom = verticalPadding)
}

@Composable
private fun resolveHeroLayout(
    widthPx: Int,
    isCompactWindow: Boolean,
    isLandscape: Boolean,
    reading: HeroReading,
    peers: HeroPeers,
    hasStatus: Boolean,
    sensorPanelCrowded: Boolean
): HeroLayout {
    val density = LocalDensity.current
    val typography = MaterialTheme.typography
    val textMeasurer = rememberTextMeasurer()
    val widthClass = if (isCompactWindow && !isLandscape) {
        // A short window can still be wide. Width alone would select the largest
        // display type and make the header dominate the viewport.
        AdaptiveContentWidthClass.Compact
    } else {
        adaptiveContentWidthClass(
            width = with(density) { widthPx.toDp() },
            compactMax = 180.dp,
            mediumMax = 260.dp
        )
    }
    val compact = widthClass == AdaptiveContentWidthClass.Compact
    val startPadding = when {
        isLandscape -> 20.dp
        compact -> 16.dp
        widthClass == AdaptiveContentWidthClass.Medium -> 20.dp
        else -> 28.dp
    }
    val endPadding = if (compact) 12.dp else 16.dp
    // Peers without a paired one shrink the main reading to leave the chip strip its row.
    val peerScale = if (peers.paired == null && peers.any) 0.74f else 1f
    // Single-sensor padding defines the card height. With peers the inner padding is
    // smaller, so the scaled value + chip cluster fills the SAME pinned height.
    val singleVerticalPadding = if (compact) 8.dp else 12.dp
    val verticalPadding = if (peers.any) 4.dp else singleVerticalPadding
    val fullPrimaryStyle = (if (compact) typography.displayMedium else typography.displayLargeExpressive)
        .copy(fontFeatureSettings = "tnum")
    // Pinned to the MEASURED height of the full style (incl. font padding) + padding, not
    // the lineHeight estimate, which understated it and made the peer layout smaller.
    val contentMinHeight = remember(fullPrimaryStyle, density, singleVerticalPadding) {
        with(density) {
            textMeasurer.measure("0,0", style = fullPrimaryStyle, maxLines = 1).size.height.toDp()
        } + singleVerticalPadding * 2
    }
    val trendIconSize = when (widthClass) {
        AdaptiveContentWidthClass.Compact -> 30.dp
        AdaptiveContentWidthClass.Medium -> 38.dp
        AdaptiveContentWidthClass.Expanded -> 42.dp
    } * peerScale
    val clusterGap = if (compact) 8.dp else 12.dp
    val primaryStyle = fullPrimaryStyle.scaleForHero(peerScale)
    val secondaryInlineStyle = when (widthClass) {
        AdaptiveContentWidthClass.Compact -> typography.headlineSmall
        AdaptiveContentWidthClass.Medium -> typography.headlineMedium
        AdaptiveContentWidthClass.Expanded -> typography.headlineLarge
    }.copy(fontFeatureSettings = "tnum").scaleForHero(peerScale)
    val secondaryStackStyle = when (widthClass) {
        AdaptiveContentWidthClass.Compact -> typography.titleLarge.copy(letterSpacing = 0.18.sp, lineHeight = 24.sp)
        AdaptiveContentWidthClass.Medium -> typography.headlineMedium.copy(letterSpacing = 0.10.sp, lineHeight = 34.sp)
        AdaptiveContentWidthClass.Expanded -> typography.headlineLarge.copy(letterSpacing = 0.06.sp, lineHeight = 40.sp)
    }.copy(fontFeatureSettings = "tnum").scaleForHero(peerScale)
    val tertiaryStackStyle = when (widthClass) {
        AdaptiveContentWidthClass.Compact -> typography.titleSmall.copy(letterSpacing = 0.22.sp, lineHeight = 18.sp)
        AdaptiveContentWidthClass.Medium -> typography.titleMedium.copy(letterSpacing = 0.16.sp, lineHeight = 24.sp)
        AdaptiveContentWidthClass.Expanded -> typography.titleLarge.copy(letterSpacing = 0.10.sp, lineHeight = 30.sp)
    }.copy(fontFeatureSettings = "tnum").scaleForHero(peerScale)
    val statusTitleStyle = when (widthClass) {
        AdaptiveContentWidthClass.Compact -> typography.titleMedium
        AdaptiveContentWidthClass.Medium -> typography.titleLarge
        AdaptiveContentWidthClass.Expanded -> typography.headlineSmall
    }.copy(fontFeatureSettings = "tnum")

    val besideValueDeltaStyle = typography.bodyLarge.copy(fontFeatureSettings = "tnum")
    val underArrowDeltaStyle = typography.bodySmall.copy(fontFeatureSettings = "tnum")
    // Only the single-value layout places the delta beside the value, and only when the
    // whole line fits. Two and three values keep it beneath the trend arrow.
    val deltaFitsBesideValue = reading.isSingleValue && reading.deltaText?.let { delta ->
        val primaryWidth = textMeasurer.measure(reading.primaryText, style = primaryStyle, maxLines = 1).size.width
        val deltaWidth = textMeasurer.measure(delta, style = besideValueDeltaStyle, maxLines = 1).size.width
        val chromeWidth = with(density) {
            (startPadding + endPadding + clusterGap + trendIconSize + HeroDeltaBesideValueGap).roundToPx()
        }
        primaryWidth + deltaWidth + chromeWidth <= widthPx
    } == true

    val pairDotGap = HeroSeparatorDot.gap(secondaryInlineStyle)
    val pairDotDiameter = HeroSeparatorDot.diameter(secondaryInlineStyle)
    val stackDotGap = HeroSeparatorDot.gap(secondaryStackStyle)
    val stackDotDiameter = HeroSeparatorDot.diameter(secondaryStackStyle)
    val givesWidth = !hasStatus && !isLandscape && !peers.any
    fun pairContentWidthPx(peer: PeerCurrentReading, minimumPrimaryStyle: TextStyle): Int {
        val measured = measureHeroSensorPair(
            textMeasurer = textMeasurer,
            primaryText = reading.primaryText,
            primaryStyle = primaryStyle,
            primarySecondaryText = reading.pairedSupportText,
            primarySecondaryStyle = secondaryInlineStyle,
            peer = peer,
            peerStyle = secondaryInlineStyle,
            delta = reading.deltaText,
            deltaStyle = underArrowDeltaStyle,
            range = reading.rangeText.takeIf { peers.uncertaintyEnabled },
            rangeStyle = typography.labelMedium.copy(fontFeatureSettings = "tnum")
        )
        val minimumScale = maxOf(
            minimumPrimaryStyle.fontSize.value / primaryStyle.fontSize.value,
            typography.labelLarge.fontSize.value / secondaryInlineStyle.fontSize.value
        ).coerceAtMost(1f)
        return with(density) {
            val clusterWidth = maxOf(
                (measured.valueWidth + HeroPairChrome.toPx()) * minimumScale,
                measured.rangeWidth + (measured.peerWidth + HeroPairPeerChrome.toPx()) * minimumScale
            )
            kotlin.math.ceil(clusterWidth + measured.deltaWidth).toInt() +
                HeroPairInsets.roundToPx() + 1.dp.roundToPx()
        }
    }
    val pairedNeedPx = peers.paired?.takeIf { !hasStatus && !isLandscape && peers.others.isEmpty() }?.let { peer ->
        val padding = with(density) { startPadding.roundToPx() + endPadding.roundToPx() }
        (pairContentWidthPx(peer, typography.headlineSmall) + padding).takeIf { it <= widthPx }
    }
    val inlinePairMinWidthPx = peers.paired?.takeIf { !hasStatus && peers.others.isNotEmpty() }?.let {
        pairContentWidthPx(it, typography.headlineMedium)
    }
    fun contentNeedPx(deltaBeside: Boolean): Int? = with(density) {
        val delta = reading.deltaText.takeUnless { it.isNullOrEmpty() }
        val clusterWidth = heroValueClusterWidthPx(
            textMeasurer = textMeasurer,
            density = density,
            primaryText = reading.primaryText,
            secondaryText = reading.secondaryText,
            tertiaryText = reading.tertiaryText,
            primaryStyle = primaryStyle,
            secondaryInlineStyle = secondaryInlineStyle,
            secondaryStackStyle = secondaryStackStyle,
            tertiaryStackStyle = tertiaryStackStyle,
            pairDotGap = pairDotGap,
            pairDotDiameter = pairDotDiameter,
            stackDotGap = stackDotGap,
            stackDotDiameter = stackDotDiameter,
            deltaText = delta.takeIf { deltaBeside },
            pairDeltaStyle = underArrowDeltaStyle,
            loneDeltaStyle = besideValueDeltaStyle
        )
        val underArrowDeltaWidth = if (delta != null && !deltaBeside) {
            textMeasurer.measure(delta, style = underArrowDeltaStyle, maxLines = 1).size.width
        } else {
            0
        }
        // One dp over the sum: the pieces round to whole pixels one by one.
        val need = startPadding.roundToPx() + clusterWidth + clusterGap.roundToPx() +
            maxOf(trendIconSize.roundToPx(), underArrowDeltaWidth) + endPadding.roundToPx() + 1.dp.roundToPx()
        need.takeIf { it <= widthPx }
    }
    val deltaBesideValue = deltaFitsBesideValue && !(givesWidth && sensorPanelCrowded)

    return HeroLayout(
        startPadding = startPadding,
        endPadding = endPadding,
        verticalPadding = verticalPadding,
        contentMinHeight = contentMinHeight,
        trendIconSize = trendIconSize,
        clusterGap = clusterGap,
        primaryStyle = primaryStyle,
        secondaryInlineStyle = secondaryInlineStyle,
        secondaryStackStyle = secondaryStackStyle,
        tertiaryStackStyle = tertiaryStackStyle,
        statusTitleStyle = statusTitleStyle,
        deltaBesideValue = deltaBesideValue,
        contentNeedPx = if (givesWidth) contentNeedPx(deltaBesideValue) else pairedNeedPx,
        roomyContentNeedPx = if (givesWidth && deltaFitsBesideValue) contentNeedPx(deltaBeside = true) else null,
        inlinePairMinWidthPx = inlinePairMinWidthPx
    )
}

/** Space between a lone value and the delta beside it. */
private val HeroDeltaBesideValueGap = 16.dp

/** The reading card: the value with its arrow, or the state there is no value for. */
@Composable
private fun DashboardHeroCard(
    layout: HeroLayout,
    reading: HeroReading,
    peers: HeroPeers,
    statusCopy: DashboardDataStatusText?,
    showPeerSlots: Boolean,
    isLandscape: Boolean,
    widthPx: Int,
    containerColor: Color,
    shape: androidx.compose.ui.graphics.Shape,
    interactionSource: MutableInteractionSource,
    onClick: () -> Unit,
    onAddSensorClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = CardDefaults.cardColors(containerColor = containerColor, contentColor = reading.contentColor)
    val contentModifier = Modifier.fillMaxSize()
    when {
        peers.paired != null && (statusCopy == null || showPeerSlots && !statusCopy.isNoSensor) -> Card(
            onClick = onClick,
            enabled = statusCopy == null,
            modifier = modifier.heightIn(min = layout.contentMinHeight),
            colors = CardDefaults.cardColors(
                containerColor = containerColor,
                contentColor = reading.contentColor,
                disabledContainerColor = containerColor,
                disabledContentColor = reading.contentColor,
            ),
            shape = shape,
            interactionSource = interactionSource,
        ) {
            HeroPairedContent(layout, reading, peers, peers.paired, contentModifier)
        }

        // A state is not a reading: nothing to calibrate, so the card is not a button.
        statusCopy != null -> Card(
            modifier = modifier.heightIn(min = if (statusCopy.isNoSensor) 96.dp else layout.contentMinHeight),
            colors = colors,
            shape = shape
        ) {
            if (statusCopy.isNoSensor) {
                HeroNoSensorContent(statusCopy.title, layout, reading.contentColor, isLandscape, widthPx, onAddSensorClick, contentModifier)
            } else {
                HeroStatusContent(
                    statusCopy, layout, reading.contentColor,
                    contentModifier.padding(layout.contentPadding)
                )
            }
        }

        else -> Card(
            onClick = onClick,
            modifier = modifier,
            colors = colors,
            shape = shape,
            interactionSource = interactionSource
        ) {
            AnimatedContent(
                targetState = Triple(layout, reading, peers),
                contentKey = { (_, _, displayed) -> displayed.mainSensorId },
                modifier = contentModifier,
                transitionSpec = {
                    (fadeIn(ExpressiveMotion.defaultEffects()) +
                        androidx.compose.animation.slideInVertically(ExpressiveMotion.defaultSpatial()) { it / 12 })
                        .togetherWith(fadeOut(ExpressiveMotion.fastEffects()))
                        .using(null)
                },
                label = "HeroReadingLayout"
            ) { (currentLayout, currentReading, currentPeers) ->
                when {
                    isLandscape -> HeroStackedReadingContent(currentLayout, currentReading, currentPeers, contentModifier)
                    else -> HeroReadingContent(currentLayout, currentReading, currentPeers, contentModifier)
                }
            }
        }
    }
}

@Composable
private fun HeroNoSensorContent(
    title: String,
    layout: HeroLayout,
    contentColor: Color,
    isLandscape: Boolean,
    widthPx: Int,
    onAddSensorClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    // Beside the button only while the title still fits in its two lines: a long
    // translation at a large font size would otherwise be cut off mid-word.
    val addSensorLabel = stringResource(R.string.add_sensor)
    val buttonLabelStyle = MaterialTheme.typography.labelLarge
    val titleBesideButtonFits = !isLandscape && with(density) {
        val buttonWidth = textMeasurer.measure(addSensorLabel, style = buttonLabelStyle, maxLines = 1)
            .size.width + ButtonDefaults.ContentPadding.calculateStartPadding(LayoutDirection.Ltr).roundToPx() * 2
        val chromeWidth = (layout.startPadding + layout.endPadding + 12.dp).roundToPx()
        val titleWidth = widthPx - buttonWidth - chromeWidth
        titleWidth > 0 && !textMeasurer.measure(
            title,
            style = layout.statusTitleStyle,
            maxLines = 2,
            constraints = Constraints(maxWidth = titleWidth)
        ).hasVisualOverflow
    }
    NoSensorHeroContent(
        title = title,
        titleStyle = layout.statusTitleStyle,
        contentColor = contentColor,
        stacked = !titleBesideButtonFits,
        onAddSensorClick = onAddSensorClick,
        modifier = modifier.padding(layout.contentPadding)
    )
}

/** Stale or awaiting data across the selected sensors. */
@Composable
private fun HeroStatusContent(
    statusCopy: DashboardDataStatusText,
    layout: HeroLayout,
    contentColor: Color,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier, contentAlignment = Alignment.CenterStart) {
        Text(
            text = statusCopy.title,
            style = layout.statusTitleStyle,
            color = contentColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun HeroUnavailableValue(
    detail: String?,
    color: Color,
    modifier: Modifier = Modifier,
    alignment: Alignment.Horizontal = Alignment.Start
) {
    Column(modifier, horizontalAlignment = alignment) {
        val dashStyle = MaterialTheme.typography.titleLarge.copy(fontSize = MaterialTheme.typography.headlineSmall.fontSize)
        Text("—", style = dashStyle, color = color)
        if (!detail.isNullOrBlank()) {
            Text(
                detail, style = MaterialTheme.typography.bodySmall,
                color = color.copy(alpha = color.alpha * tk.glucodata.SensorVisuals.UNAVAILABLE_AGE_ALPHA),
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** Fit the extra peers beside the pair when their full chips and readable values fit. */
@Composable
private fun HeroPairedContent(
    layout: HeroLayout,
    reading: HeroReading,
    peers: HeroPeers,
    paired: PeerCurrentReading,
    modifier: Modifier = Modifier
) {
    Layout(
        modifier = modifier.heightIn(min = layout.contentMinHeight).padding(layout.contentPadding),
        content = {
            DashboardHeroSensorPair(
                primarySensorId = peers.mainSensorId,
                uncertaintyEnabled = peers.uncertaintyEnabled,
                contentHeight = layout.contentMinHeight - layout.verticalPadding * 2,
                primaryText = reading.primaryText,
                primaryUnavailable = reading.primaryUnavailable,
                primaryStyle = layout.primaryStyle,
                primarySecondaryText = reading.pairedSupportText,
                primarySecondaryStyle = layout.secondaryInlineStyle,
                primaryColor = reading.valueColor,
                primaryRangeText = reading.rangeText,
                primaryTrend = reading.trend,
                primaryArrowColor = reading.arrowColor,
                primaryDeltaText = reading.deltaText,
                peer = paired,
                peerStyle = layout.secondaryInlineStyle,
                selectedSensorIds = peers.selectedSensorIds,
                contentColor = reading.contentColor,
                backgroundColor = reading.backgroundColor,
                onPeerClick = peers.onPeerClick
            )
            HeroOtherPeers(peers, reading.contentColor, reading.backgroundColor, Modifier)
        }
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val strip = measurables.getOrNull(1)
        val stripWidth = strip?.maxIntrinsicWidth(Constraints.Infinity) ?: 0
        val inlineGap = 8.dp.roundToPx()
        val minPairWidth = layout.inlinePairMinWidthPx ?: width
        val inline = strip != null && stripWidth <= width - inlineGap - minPairWidth
        val pairWidth = if (inline) width - stripWidth - inlineGap else width
        val pair = measurables[0].measure(Constraints(minWidth = pairWidth, maxWidth = pairWidth, maxHeight = constraints.maxHeight))
        val belowGap = if (strip != null && !inline) 4.dp.roundToPx() else 0
        val stripMaxHeight = if (inline || !constraints.hasBoundedHeight) constraints.maxHeight
        else (constraints.maxHeight - pair.height - belowGap).coerceAtLeast(0)
        val extra = strip?.measure(
            Constraints(maxWidth = if (inline) stripWidth else width, maxHeight = stripMaxHeight)
        )
        val extraHeight = extra?.height ?: 0
        val contentHeight = if (inline) maxOf(pair.height, extraHeight) else pair.height + belowGap + extraHeight
        val height = constraints.constrainHeight(contentHeight)
        layout(width, height) {
            val top = ((height - contentHeight) / 2).coerceAtLeast(0)
            pair.placeRelative(0, top + if (inline) (contentHeight - pair.height) / 2 else 0)
            extra?.let {
                if (inline) it.placeRelative(pairWidth + inlineGap, top + (contentHeight - it.height) / 2)
                else it.placeRelative(0, top + pair.height + belowGap)
            }
        }
    }
}

/** The reading in the narrow side pane: values on the first line, supporting ones below. */
@Composable
private fun HeroStackedReadingContent(
    layout: HeroLayout,
    reading: HeroReading,
    peers: HeroPeers,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.padding(layout.contentPadding),
        verticalArrangement = Arrangement.Center
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.Start
            ) {
                if (reading.isSingleValue || reading.hasThreeValues) {
                    DashboardHeroPrimaryText(
                        value = reading.primaryText,
                        style = layout.primaryStyle,
                        color = reading.valueColor,
                        deltaText = reading.deltaText.takeIf { layout.deltaBesideValue },
                        deltaColor = reading.contentColor
                    )
                } else {
                    HeroValueCluster(layout, reading, deltaText = null)
                }
                // Only when the estimator actually reports a range, and deliberately
                // quiet: low contrast, label type, no label word. The number above
                // stays the thing you read.
                reading.rangeText?.let { range ->
                    Text(
                        text = range,
                        style = MaterialTheme.typography.labelMedium
                            .copy(fontFeatureSettings = "tnum"),
                        color = reading.valueColor.copy(alpha = 0.55f),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            HeroTrendWithDelta(
                trendResult = reading.trend,
                arrowColor = reading.arrowColor,
                deltaText = reading.deltaText.takeUnless { layout.deltaBesideValue },
                contentColor = reading.contentColor,
                iconSize = layout.trendIconSize
            )
        }

        if (reading.hasThreeValues) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = reading.secondaryText ?: "",
                    style = layout.secondaryStackStyle,
                    color = reading.contentColor.copy(alpha = 0.90f),
                    softWrap = false,
                    maxLines = 1
                )
                Text(
                    text = "·",
                    style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                    color = reading.contentColor.copy(alpha = 0.40f),
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
                Text(
                    text = reading.tertiaryText ?: "",
                    style = layout.tertiaryStackStyle,
                    color = reading.contentColor.copy(alpha = 0.66f),
                    softWrap = false,
                    maxLines = 1
                )
            }
        }

        HeroOtherPeers(peers, reading.contentColor, reading.backgroundColor)
    }
}

/** The reading beside the sensor panel: the value cluster, then the arrow. */
@Composable
private fun HeroReadingContent(
    layout: HeroLayout,
    reading: HeroReading,
    peers: HeroPeers,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .heightIn(min = layout.contentMinHeight)
            .padding(layout.contentPadding),
        verticalArrangement = Arrangement.Center
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HeroValueCluster(
                layout = layout,
                reading = reading,
                deltaText = reading.deltaText.takeIf { layout.deltaBesideValue },
                modifier = Modifier.weight(1f)
            )

            Spacer(modifier = Modifier.width(layout.clusterGap))

            HeroTrendWithDelta(
                trendResult = reading.trend,
                arrowColor = reading.arrowColor,
                deltaText = reading.deltaText.takeUnless { layout.deltaBesideValue },
                contentColor = reading.contentColor,
                iconSize = layout.trendIconSize
            )
        }

        HeroOtherPeers(peers, reading.contentColor, reading.backgroundColor)
    }
}

@Composable
private fun HeroValueCluster(
    layout: HeroLayout,
    reading: HeroReading,
    deltaText: String?,
    modifier: Modifier = Modifier
) {
    DashboardHeroValueCluster(
        modifier = modifier,
        primaryText = reading.primaryText,
        secondaryText = reading.secondaryText,
        tertiaryText = reading.tertiaryText,
        primaryStyle = layout.primaryStyle,
        secondaryInlineStyle = layout.secondaryInlineStyle,
        secondaryStackStyle = layout.secondaryStackStyle,
        tertiaryStackStyle = layout.tertiaryStackStyle,
        contentColor = reading.contentColor,
        primaryColor = reading.valueColor,
        deltaText = deltaText
    )
}

@Composable
private fun HeroOtherPeers(peers: HeroPeers, contentColor: Color, backgroundColor: Color, modifier: Modifier = Modifier.padding(top = 4.dp)) {
    if (peers.others.isNotEmpty()) {
        DashboardHeroPeerStrip(
            peerReadings = peers.others,
            selectedSensorIds = peers.selectedSensorIds,
            contentColor = contentColor,
            backgroundColor = backgroundColor,
            onPeerClick = peers.onPeerClick,
            modifier = modifier
        )
    }
}

/** What the reading card holds with nothing connected: the state, and the way out of it. */
@Composable
private fun NoSensorHeroContent(
    title: String,
    titleStyle: TextStyle,
    contentColor: Color,
    stacked: Boolean,
    onAddSensorClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val titleText: @Composable (Modifier) -> Unit = { textModifier ->
        Text(
            text = title,
            style = titleStyle,
            color = contentColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = textModifier,
            textAlign = TextAlign.Start
        )
    }
    val addButton: @Composable () -> Unit = {
        Button(onClick = onAddSensorClick, shapes = ButtonDefaults.shapes()) {
            Text(stringResource(R.string.add_sensor), maxLines = 1)
        }
    }
    if (stacked) {
        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically)
        ) {
            titleText(Modifier)
            addButton()
        }
    } else {
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            titleText(Modifier.weight(1f))
            addButton()
        }
    }
}

@Composable
private fun HeroTrendWithDelta(
    trendResult: tk.glucodata.logic.TrendEngine.TrendResult,
    arrowColor: Color,
    deltaText: String?,
    contentColor: Color,
    iconSize: androidx.compose.ui.unit.Dp
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        tk.glucodata.ui.components.TrendIndicator(
            trendResult = trendResult,
            modifier = Modifier.size(iconSize),
            color = arrowColor
        )
        if (!deltaText.isNullOrEmpty()) {
            HeroDeltaText(deltaText, contentColor)
        }
    }
}

private data class HeroPairTextMetrics(
    val valueWidth: Int,
    val mainHeight: Int,
    val peerWidth: Int,
    val peerHeight: Int,
    val deltaWidth: Int,
    val rangeWidth: Int,
    val rangeHeight: Int
)

private val HeroPairChrome = (32 + 24 + 8 + 8 + 4).dp
private val HeroPairPeerChrome = (24 + 8 + 4).dp
private val HeroPairInsets = 16.dp

private fun measureHeroSensorPair(
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
    primaryText: String,
    primaryStyle: TextStyle,
    primarySecondaryText: String?,
    primarySecondaryStyle: TextStyle,
    peer: PeerCurrentReading,
    peerStyle: TextStyle,
    delta: String?,
    deltaStyle: TextStyle,
    range: String?,
    rangeStyle: TextStyle
): HeroPairTextMetrics {
    fun measure(text: String?, style: TextStyle) = text?.let {
        textMeasurer.measure(it, style = style, maxLines = 1).size
    } ?: androidx.compose.ui.unit.IntSize.Zero
    val main = measure(primaryText, primaryStyle)
    val extra = measure(primarySecondaryText?.let { " · $it" }, primarySecondaryStyle)
    val peerValue = measure(peer.primaryStr, peerStyle)
    val peerExtra = measure(peer.secondaryStr?.let { " · $it" }, peerStyle.scaleForHero(0.72f))
    val rangeSize = measure(range, rangeStyle)
    return HeroPairTextMetrics(
        valueWidth = main.width + extra.width + peerValue.width + peerExtra.width,
        mainHeight = main.height,
        peerWidth = peerValue.width + peerExtra.width,
        peerHeight = peerValue.height,
        deltaWidth = measure(delta, deltaStyle).width,
        rangeWidth = rangeSize.width,
        rangeHeight = rangeSize.height
    )
}

private data class HeroSensorPairFrame(
    val sensorId: String,
    val primary: String,
    val secondary: String?,
    val range: String?,
    val trend: tk.glucodata.logic.TrendEngine.TrendResult,
    val delta: String?,
    val primaryColor: Color,
    val arrowColor: Color,
    val peer: PeerCurrentReading,
    val primaryUnavailable: String?
)

/** Fit both sensor groups into the single-reading card footprint, including its range. */
@Composable
internal fun DashboardHeroSensorPair(
    primaryText: String,
    primaryStyle: TextStyle,
    primarySecondaryText: String? = null,
    primarySecondaryStyle: TextStyle = primaryStyle,
    primaryColor: Color,
    primaryRangeText: String?,
    primaryTrend: tk.glucodata.logic.TrendEngine.TrendResult,
    primaryArrowColor: Color,
    primaryDeltaText: String?,
    peer: PeerCurrentReading,
    peerStyle: TextStyle,
    selectedSensorIds: List<String>,
    contentColor: Color,
    onPeerClick: (String) -> Unit,
    primarySensorId: String = "main",
    contentHeight: Dp = 72.dp,
    uncertaintyEnabled: Boolean = true,
    primaryUnavailable: String? = null,
    backgroundColor: Color = MaterialTheme.colorScheme.primaryContainer
) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    var availableWidthPx by remember { mutableStateOf(0) }
    val showUncertainty by rememberUpdatedState(uncertaintyEnabled)
    val frame = HeroSensorPairFrame(primarySensorId, primaryText, primarySecondaryText, primaryRangeText,
        primaryTrend, primaryDeltaText, primaryColor, primaryArrowColor, peer, primaryUnavailable)
    // A regular, bounded layout supports the portrait header's intrinsic query.
    // Sensor changes animate one immutable frame, including its own uncertainty.
    androidx.compose.animation.AnimatedContent(
        targetState = frame,
        contentKey = { it.sensorId to it.peer.sensorId },
        modifier = Modifier.fillMaxWidth().height(contentHeight).onSizeChanged { availableWidthPx = it.width },
        transitionSpec = {
            (fadeIn(ExpressiveMotion.defaultEffects()) +
                androidx.compose.animation.slideInHorizontally(ExpressiveMotion.defaultSpatial()) { it / 20 })
                .togetherWith(fadeOut(androidx.compose.animation.core.snap()))
                .using(null)
        },
        label = "HeroSensorSelection"
    ) { shown ->
        val range = shown.range.takeIf { showUncertainty }
        val rangeStyle = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum")
        val support = shown.secondary?.let { " · $it" }
        val peerSupport = shown.peer.secondaryStr?.let { " · $it" }
        val peerSupportStyle = peerStyle.scaleForHero(0.72f)
        // Corner and value animations must not repeatedly measure unchanged glyphs.
        val deltaStyle = MaterialTheme.typography.bodySmall
        val measured = remember(shown.primary, shown.secondary, shown.peer.primaryStr, peerSupport, shown.delta,
            range, primaryStyle, primarySecondaryStyle, peerStyle, rangeStyle, deltaStyle, textMeasurer) {
            measureHeroSensorPair(textMeasurer, shown.primary, primaryStyle, shown.secondary,
                primarySecondaryStyle, shown.peer, peerStyle, shown.delta, deltaStyle, range, rangeStyle)
        }
        val chromeWidth = with(density) { HeroPairChrome.toPx() }
        val insets = with(density) { HeroPairInsets.toPx() }
        val rangeHeight = if (range == null) 0f else measured.rangeHeight + with(density) { 4.dp.toPx() }
        // Keep breathing room around the group while preserving a 48dp peer target.
        val verticalInset = if (contentHeight >= 64.dp) 8.dp else 4.dp
        val availableHeight = with(density) { (contentHeight - verticalInset * 2).toPx() }
        val widthScale = if (availableWidthPx > 0) {
            ((availableWidthPx - insets - measured.deltaWidth).coerceAtLeast(0f) /
                (measured.valueWidth + chromeWidth).coerceAtLeast(1f))
        } else 1f
        // Scaled font padding is rounded independently by Text; leave one grid
        // unit of slack so large-font glyphs cannot clip inside the fixed slot.
        val glyphSlack = with(density) { 4.dp.toPx() }
        val heightScale = minOf(
            (availableHeight - rangeHeight - glyphSlack) / measured.mainHeight.coerceAtLeast(1),
            (availableHeight - with(density) { 8.dp.toPx() } - glyphSlack) / measured.peerHeight.coerceAtLeast(1)
        )
        val scale = minOf(widthScale, heightScale, 1f).coerceAtLeast(0.1f)
        val colorRevision by tk.glucodata.SensorVisuals.colorRevision.collectAsStateWithLifecycle()
        val identityColor by animateColorAsState(
            targetValue = remember(selectedSensorIds, shown.peer.sensorId, colorRevision) {
                Color(tk.glucodata.SensorVisuals.colorArgbForSelected(shown.peer.sensorId, selectedSensorIds))
            },
            animationSpec = ExpressiveMotion.defaultEffects(),
            label = "HeroPeerTint"
        )
        val peerBackground = identityColor.copy(alpha = 0.14f).compositeOver(backgroundColor)
        val peerColor = lerpColor(contentColor, identityColor, tk.glucodata.SensorVisuals.PEER_TEXT_BLEND)
            .semanticReadableOn(peerBackground, minRatio = 3f)
        val peerTrend = tk.glucodata.logic.TrendEngine.TrendResult(
            tk.glucodata.logic.TrendEngine.TrendState.Unknown,
            shown.peer.rate.takeIf { it.isFinite() } ?: 0f, 0f, 1f)
        Row(Modifier.fillMaxSize().padding(vertical = verticalInset), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                if (shown.primaryUnavailable != null) {
                    HeroUnavailableValue(shown.primaryUnavailable, contentColor)
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            DashboardHeroPrimaryText(shown.primary, primaryStyle.scaleForHero(scale), shown.primaryColor)
                            support?.let {
                                Text(it, style = primarySecondaryStyle.scaleForHero(scale), color = contentColor.copy(alpha = 0.72f), maxLines = 1, softWrap = false)
                            }
                        }
                        // Optical scaling follows the reading cluster; touch padding stays fixed.
                        Spacer(Modifier.width(8.dp * scale))
                        HeroTrendWithDelta(shown.trend, shown.arrowColor, shown.delta, contentColor, 32.dp * scale)
                    }
                    range?.let {
                        Text(it, style = rangeStyle, color = shown.primaryColor.copy(alpha = 0.65f),
                            modifier = Modifier.padding(top = 4.dp), maxLines = 1, softWrap = false)
                    }
                }
            }
            Spacer(Modifier.width(8.dp * scale))
            Row(
                Modifier.clip(RoundedCornerShape(50)).background(identityColor.copy(alpha = 0.14f))
                    .clickable(role = Role.Button) { onPeerClick(shown.peer.sensorId) }
                    .semantics { contentDescription = shown.peer.sensorId }
                    .heightIn(min = 48.dp).padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!shown.peer.available) {
                    val age = shown.peer.timeMillis.takeIf { it > 0L }?.let {
                        tk.glucodata.ui.util.rememberSensorReadingAgeText(it)
                    }
                    val width = with(density) { (measured.peerWidth * scale).toDp() } + 28.dp * scale
                    HeroUnavailableValue(age, peerColor, Modifier.width(width), Alignment.CenterHorizontally)
                } else {
                    androidx.compose.animation.AnimatedContent(targetState = shown.peer.primaryStr,
                        transitionSpec = { (fadeIn(tween(180)) + androidx.compose.animation.slideInVertically { -it / 3 })
                            .togetherWith(fadeOut(tween(120)) + androidx.compose.animation.slideOutVertically { it / 3 }) },
                        label = "HeroPeerValue") { value ->
                        Text(value, style = peerStyle.scaleForHero(scale), color = peerColor, maxLines = 1, softWrap = false)
                    }
                    peerSupport?.let {
                        Text(it, style = peerSupportStyle.scaleForHero(scale), color = peerColor.copy(alpha = 0.72f).semanticReadableOn(peerBackground, minRatio = DashboardMutedContrastFloor), maxLines = 1, softWrap = false)
                    }
                    Spacer(Modifier.width(4.dp * scale))
                    tk.glucodata.ui.components.TrendIndicator(peerTrend, Modifier.size(24.dp * scale), peerColor)
                }
            }
        }
    }
}

/**
 * Compact per-peer value chips inside the hero card. Each chip shows the
 * peer sensor's current value (and secondary lane when present) with its
 * subtle identity tint plus a small trend arrow; tapping promotes the peer
 * to the primary display sensor.
 */
@Composable
private fun DashboardHeroPeerStrip(
    peerReadings: List<PeerCurrentReading>,
    selectedSensorIds: List<String>,
    contentColor: Color,
    backgroundColor: Color,
    onPeerClick: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        val colorRevision by tk.glucodata.SensorVisuals.colorRevision.collectAsStateWithLifecycle()
        val selectedColors = remember(selectedSensorIds, peerReadings, colorRevision) {
            tk.glucodata.SensorVisuals.distinctColorArgbMap(
                selectedSensorIds.ifEmpty { peerReadings.map { it.sensorId } }
            )
        }
        peerReadings.forEach { peer ->
            val identityColor = Color(
                selectedColors.entries.firstOrNull { (selected, _) ->
                    tk.glucodata.SensorIdentity.matches(selected, peer.sensorId)
                }?.value ?: tk.glucodata.SensorVisuals.colorArgb(peer.sensorId)
            )
            val peerBackground = identityColor.copy(alpha = 0.14f).compositeOver(backgroundColor)
            val textColor = lerpColor(contentColor, identityColor, tk.glucodata.SensorVisuals.PEER_TEXT_BLEND)
                .semanticReadableOn(peerBackground, minRatio = DashboardMutedContrastFloor)
            val velocity = if (peer.rate.isFinite()) peer.rate else 0f
            val peerTrend = remember(peer.sensorId, velocity) {
                tk.glucodata.logic.TrendEngine.TrendResult(
                    state = tk.glucodata.logic.TrendEngine.TrendState.Unknown,
                    velocity = velocity,
                    acceleration = 0f,
                    confidence = 1f
                )
            }
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(identityColor.copy(alpha = 0.14f))
                    .clickable(role = Role.Button) { onPeerClick(peer.sensorId) }
                    .semantics { contentDescription = peer.sensorId }
                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (peer.available) peer.primaryStr else "—",
                    style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                    color = textColor,
                    softWrap = false,
                    maxLines = 1
                )
                peer.secondaryStr.takeIf { peer.available }?.let { secondary ->
                    Text(
                        text = " · $secondary",
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = textColor.copy(alpha = 0.72f).semanticReadableOn(peerBackground, minRatio = DashboardMutedContrastFloor),
                        softWrap = false,
                        maxLines = 1
                    )
                }
                Spacer(modifier = Modifier.width(4.dp))
                tk.glucodata.ui.components.TrendIndicator(
                    trendResult = peerTrend,
                    color = textColor,
                    modifier = Modifier.size(12.dp).alpha(if (peer.available) 1f else 0f)
                )
            }
        }
    }
}

private enum class DashboardHeroValueLayoutMode {
    PrimaryOnly,
    InlinePair,
    InlineStack
}

private fun TextStyle.scaleForHero(factor: Float): TextStyle = copy(
    fontSize = if (fontSize != TextUnit.Unspecified) fontSize * factor else fontSize,
    lineHeight = if (lineHeight != TextUnit.Unspecified) lineHeight * factor else lineHeight
)

private fun fitHeroScale(availableWidthPx: Int, requiredWidthPx: Int, minScale: Float = 0.72f): Float {
    if (availableWidthPx <= 0 || requiredWidthPx <= 0 || requiredWidthPx <= availableWidthPx) return 1f
    return (availableWidthPx.toFloat() / requiredWidthPx.toFloat()).coerceIn(minScale, 1f)
}

/**
 * The width the hero's values take on one line at full size: the lone value with the delta
 * beside it, the value and its supporting one, or the value and the stacked pair. The
 * cluster scales to fit against this, and the header counts the card's spare width from it.
 */
private fun heroValueClusterWidthPx(
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
    density: androidx.compose.ui.unit.Density,
    primaryText: String,
    secondaryText: String?,
    tertiaryText: String?,
    primaryStyle: TextStyle,
    secondaryInlineStyle: TextStyle,
    secondaryStackStyle: TextStyle,
    tertiaryStackStyle: TextStyle,
    pairDotGap: Dp,
    pairDotDiameter: Dp,
    stackDotGap: Dp,
    stackDotDiameter: Dp,
    deltaText: String?,
    pairDeltaStyle: TextStyle,
    loneDeltaStyle: TextStyle
): Int = with(density) {
    fun width(text: String, style: TextStyle) = textMeasurer.measure(text, style = style, maxLines = 1).size.width
    val primaryWidth = width(primaryText, primaryStyle)
    val pairText = secondaryText ?: tertiaryText
    val hasDelta = !deltaText.isNullOrEmpty()
    when {
        secondaryText != null && tertiaryText != null ->
            primaryWidth + (stackDotGap + stackDotDiameter + stackDotGap).roundToPx() +
                maxOf(width(secondaryText, secondaryStackStyle), width(tertiaryText, tertiaryStackStyle))

        pairText != null -> {
            // The dot gaps are independent of the delta inset; the two lines share
            // width, not spacing.
            val supportWidth = (pairDotDiameter + pairDotGap).roundToPx() + width(pairText, secondaryInlineStyle)
            primaryWidth + maxOf(
                supportWidth + pairDotGap.roundToPx(),
                if (hasDelta) width(deltaText.orEmpty(), pairDeltaStyle) + 16.dp.roundToPx() else 0
            )
        }

        hasDelta -> primaryWidth + HeroDeltaBesideValueGap.roundToPx() + width(deltaText.orEmpty(), loneDeltaStyle)
        else -> primaryWidth
    }
}

@Composable
private fun DashboardHeroValueCluster(
    primaryText: String,
    secondaryText: String?,
    tertiaryText: String?,
    primaryStyle: TextStyle,
    secondaryInlineStyle: TextStyle,
    secondaryStackStyle: TextStyle,
    tertiaryStackStyle: TextStyle,
    contentColor: Color,
    modifier: Modifier = Modifier,
    primaryColor: Color = contentColor,
    deltaText: String? = null
) {
    val hasSecondary = secondaryText != null
    val hasTertiary = tertiaryText != null
    val hasThreeValues = hasSecondary && hasTertiary
    val pairText = secondaryText ?: tertiaryText
    val inlinePairColor = if (hasSecondary) {
        contentColor.copy(alpha = 0.80f)
    } else {
        contentColor.copy(alpha = 0.60f)
    }
    val pairDotGap = HeroSeparatorDot.gap(secondaryInlineStyle)
    val stackDotGap = HeroSeparatorDot.gap(secondaryStackStyle)
    val pairDotDiameter = HeroSeparatorDot.diameter(secondaryInlineStyle)
    val stackDotDiameter = HeroSeparatorDot.diameter(secondaryStackStyle)
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val pairDeltaStyle = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")
    val loneDeltaStyle = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum")
    var availableWidthPx by remember { mutableStateOf(0) }

    Box(
        modifier = modifier.onSizeChanged { availableWidthPx = it.width },
        contentAlignment = Alignment.CenterStart
    ) {
        val layoutMode = when {
            hasThreeValues -> DashboardHeroValueLayoutMode.InlineStack
            pairText != null -> DashboardHeroValueLayoutMode.InlinePair
            else -> DashboardHeroValueLayoutMode.PrimaryOnly
        }
        // Two and three values shrink together to stay on the line; a lone value never
        // shrinks, its delta moves under the arrow instead.
        val fitScale = if (layoutMode == DashboardHeroValueLayoutMode.PrimaryOnly) {
            1f
        } else {
            fitHeroScale(
                availableWidthPx,
                heroValueClusterWidthPx(
                    textMeasurer = textMeasurer,
                    density = density,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    tertiaryText = tertiaryText,
                    primaryStyle = primaryStyle,
                    secondaryInlineStyle = secondaryInlineStyle,
                    secondaryStackStyle = secondaryStackStyle,
                    tertiaryStackStyle = tertiaryStackStyle,
                    pairDotGap = pairDotGap,
                    pairDotDiameter = pairDotDiameter,
                    stackDotGap = stackDotGap,
                    stackDotDiameter = stackDotDiameter,
                    deltaText = deltaText,
                    pairDeltaStyle = pairDeltaStyle,
                    loneDeltaStyle = loneDeltaStyle
                )
            )
        }
        val pairScale = fitScale
        val stackScale = fitScale

        when (layoutMode) {
            DashboardHeroValueLayoutMode.PrimaryOnly -> {
                DashboardHeroPrimaryText(
                    value = primaryText,
                    style = primaryStyle,
                    color = primaryColor,
                    deltaText = deltaText,
                    deltaColor = contentColor
                )
            }

            DashboardHeroValueLayoutMode.InlinePair -> {
                val scaledPrimaryStyle = primaryStyle.scaleForHero(pairScale)
                val scaledPairStyle = secondaryInlineStyle.scaleForHero(pairScale)
                DashboardHeroPairText(
                    primary = primaryText,
                    secondary = pairText.orEmpty(),
                    primaryStyle = scaledPrimaryStyle,
                    secondaryStyle = scaledPairStyle,
                    primaryColor = primaryColor,
                    secondaryColor = inlinePairColor,
                    contentColor = contentColor,
                    deltaText = deltaText,
                    deltaStyle = MaterialTheme.typography.bodySmall.scaleForHero(pairScale),
                    beforeDot = pairDotGap * pairScale,
                    afterDot = pairDotGap * pairScale,
                    beforeDelta = 16.dp * pairScale
                )
            }

            DashboardHeroValueLayoutMode.InlineStack -> {
                val scaledPrimaryStyle = primaryStyle.scaleForHero(stackScale)
                val scaledSecondaryStyle = secondaryStackStyle.scaleForHero(stackScale)
                val scaledTertiaryStyle = tertiaryStackStyle.scaleForHero(stackScale)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    DashboardHeroPrimaryText(
                        value = primaryText,
                        style = scaledPrimaryStyle,
                        color = primaryColor
                    )

                    Spacer(modifier = Modifier.width(stackDotGap * stackScale))

                    HeroSeparatorDot.Dot(stackDotDiameter * stackScale, contentColor.copy(alpha = 0.72f))

                    Spacer(modifier = Modifier.width(stackDotGap * stackScale))

                    Column(
                        modifier = Modifier.weight(1f, fill = false),
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text(
                            text = secondaryText.orEmpty(),
                            style = scaledSecondaryStyle,
                            color = contentColor.copy(alpha = 0.90f),
                            textAlign = TextAlign.Start,
                            softWrap = false,
                            maxLines = 1
                        )
                        Text(
                            text = tertiaryText.orEmpty(),
                            style = scaledTertiaryStyle,
                            color = contentColor.copy(alpha = 0.70f),
                            textAlign = TextAlign.Start,
                            softWrap = false,
                            overflow = TextOverflow.Clip,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun CustomCalendarIcon(
    color: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
    currentDay: Int = 0
) {
    // 1. Subtle Idle "Breathing" Flip (0 -> -6 -> 0)
    val infiniteTransition = rememberInfiniteTransition(label = "CalendarFlip")
    val subtleFlip = infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = androidx.compose.animation.core.keyframes {
                durationMillis = 8000 // Occasional flip
                0f at 0
                -8f at 200 using androidx.compose.animation.core.EaseOut // Flip up
                0f at 500 using androidx.compose.animation.core.EaseIn   // Settle
                0f at 8000
            }
        ),
        label = "CalendarPageFlip"
    )

    // 2. Prominent "Day Change" Flip (Triggered by currentDay or hero scroll-back reveal)
    // 0 -> -25 -> 0 (Big Nod)
    val revealGeneration = tk.glucodata.ui.components.LocalHeroRevealGeneration.current
    val prominentFlip = remember { androidx.compose.animation.core.Animatable(0f) }
    
    androidx.compose.runtime.LaunchedEffect(currentDay, revealGeneration) {
        if (currentDay > 0) { // Don't animate on initial 0
             prominentFlip.animateTo(
                 targetValue = -25f,
                 animationSpec = tween(300, easing = androidx.compose.animation.core.EaseOutBack)
             )
             prominentFlip.animateTo(
                 targetValue = 0f,
                 animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow)
             )
        }
    }

    androidx.compose.foundation.Canvas(modifier = modifier) {
        // Read while drawing: a flip redraws the glyph and recomposes nothing.
        val totalRotation = subtleFlip.value + prominentFlip.value
        val w = size.width
        val h = size.height
        // Refine stroke: 1.5dp might be too thick for 13dp size. Let's try 1.25dp visual weight equivalence.
        // Actually, user said minimalist style. 1.2dp is fine.
        
        // 1. Body
        val cornerRadius = 2.dp.toPx()
        
        drawRoundRect(
            color = color,
            topLeft = androidx.compose.ui.geometry.Offset(0f, h * 0.25f),
            size = androidx.compose.ui.geometry.Size(w, h * 0.75f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(cornerRadius, cornerRadius),
            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.2.dp.toPx())
        )
        
        // "Substance in the middle": Draw 2 small horizontal lines (rows)
        // Positioned in the center of the body area.
        val bodyTop = h * 0.25f
        val bodyHeight = h * 0.75f
        val row1Y = bodyTop + (bodyHeight * 0.4f)
        val row2Y = bodyTop + (bodyHeight * 0.7f)
        val margin = w * 0.25f
        val lineWidth = w * 0.5f // Centered line
        
        drawLine(
            color = color.copy(alpha = 0.5f), // Fainter lines
            start = androidx.compose.ui.geometry.Offset(margin, row1Y),
            end = androidx.compose.ui.geometry.Offset(margin + lineWidth, row1Y),
            strokeWidth = 1.dp.toPx()
        )
        drawLine(
             color = color.copy(alpha = 0.5f),
             start = androidx.compose.ui.geometry.Offset(margin, row2Y),
             end = androidx.compose.ui.geometry.Offset(margin + lineWidth, row2Y),
             strokeWidth = 1.dp.toPx()
        )

        // 2. Header (Top Binding Bar) with "Page Flip" Rotation
        rotate(degrees = totalRotation, pivot = androidx.compose.ui.geometry.Offset(w / 2, 0f)) {
            // Filled Header
            drawRoundRect(
                color = color,
                topLeft = androidx.compose.ui.geometry.Offset(0f, 0f),
                size = androidx.compose.ui.geometry.Size(w, h * 0.25f),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(cornerRadius, cornerRadius),
                style = androidx.compose.ui.graphics.drawscope.Fill
            )
            
            // Rings (Cutouts)
            val ringX1 = w * 0.25f
            val ringX2 = w * 0.75f
            val ringH = h * 0.3f
            
            drawLine(
                color = androidx.compose.ui.graphics.Color.Transparent,
                start = androidx.compose.ui.geometry.Offset(ringX1, 0f),
                end = androidx.compose.ui.geometry.Offset(ringX1, ringH),
                strokeWidth = 1.dp.toPx(),
                blendMode = androidx.compose.ui.graphics.BlendMode.Clear 
            )
             drawLine(
                color = androidx.compose.ui.graphics.Color.Transparent, 
                start = androidx.compose.ui.geometry.Offset(ringX2, 0f),
                end = androidx.compose.ui.geometry.Offset(ringX2, ringH),
                strokeWidth = 1.dp.toPx(),
                blendMode = androidx.compose.ui.graphics.BlendMode.Clear
            )
        }
    }
}

@Composable
internal fun AnimatedHourglassIcon(
    color: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
    cycleDuration: Int = 10000
) {
    val infiniteTransition = rememberInfiniteTransition(label = "HourglassFlip")
    val rotation by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 180f,
        animationSpec = infiniteRepeatable(
            animation = androidx.compose.animation.core.keyframes {
                durationMillis = cycleDuration
                0f at 0
                180f at (cycleDuration * 0.4f).toInt() using androidx.compose.animation.core.EaseInOut
                180f at cycleDuration
            }
        ),
        label = "HourglassRotation"
    )

    Icon(
        imageVector = Symbols.HourglassEmptyFilled,
        contentDescription = null,
        tint = color,
        modifier = modifier.modifierRotate(rotation)
    )
}




@Composable
internal fun rememberRecentReadingAnimateHead(
    recentReadings: List<GlucosePoint>,
    readingScope: List<String>,
    viewMode: Int,
    readingArrivalMs: (GlucosePoint) -> Long? = ::recentReadingArrivalMs
): Boolean {
    var resumedAtMs by remember { mutableStateOf<Long?>(null) }
    LifecycleResumeEffect(Unit) {
        resumedAtMs = System.currentTimeMillis()
        onPauseOrDispose { resumedAtMs = null }
    }

    val entrance = remember(readingScope, viewMode) { RecentReadingEntrance() }
    val head = recentReadings.firstOrNull()
    val headTime = head?.timestamp
    val animateHead = entrance.shouldAnimate(headTime, head?.let(readingArrivalMs), resumedAtMs)
    SideEffect { entrance.recordHead(headTime) }
    return animateHead
}

@Composable
internal fun RecentReadingEntranceSlot(
    shouldAnimateInitially: Boolean,
    content: @Composable () -> Unit
) {
    // Latch the entrance at insertion. A later recomposition must not
    // replace the row subtree or interrupt its movement or shading.
    // Rows that start already visible skip AnimatedVisibility's Transition
    // machinery altogether, keeping scroll-in composition fast with identical visuals.
    val shouldAnimate = remember { shouldAnimateInitially }
    if (shouldAnimate) {
        val visibility = remember {
            MutableTransitionState(false).apply { targetState = true }
        }
        AnimatedVisibility(
            visibleState = visibility,
            enter = expandVertically(
                animationSpec = ExpressiveMotion.fastSpatial(),
                expandFrom = Alignment.Top
            ) + fadeIn(animationSpec = ExpressiveMotion.defaultEffects())
        ) {
            content()
        }
    } else {
        content()
    }
}

@Composable
internal fun RecentReadingsFooter(
    footerLabel: String,
    onViewHistory: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxWidth()) {
        HorizontalDivider(
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onViewHistory() }
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Symbols.MoreHorizFilled,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = footerLabel,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
fun RecentReadingsCard(
    recentReadings: List<GlucosePoint>,
    unit: String,
    viewMode: Int,
    readingScope: List<String>,
    footerLabel: String,
    onViewHistory: (() -> Unit)? = null,
    // Rows above the readings, in the same card. With no readings they are the whole list.
    leadingRows: (@Composable () -> Unit)? = null,
    readingArrivalMs: (GlucosePoint) -> Long? = ::recentReadingArrivalMs,
    content: @Composable (Int, GlucosePoint) -> Unit // Rendering the row with Index
) {
    val animateHead = rememberRecentReadingAnimateHead(
        recentReadings = recentReadings,
        readingScope = readingScope,
        viewMode = viewMode,
        readingArrivalMs = readingArrivalMs
    )

    if (recentReadings.isNotEmpty() || leadingRows != null) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            // User Request: "readings row card 2 bottom edges 4dp radius"
            // Top: 16dp (Standard), Bottom: 4dp (Continuity)
            shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomStart = 4.dp, bottomEnd = 4.dp),
            // User Request: "kill it" (shadows)
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
        ) {
            Column {
                leadingRows?.invoke()
                recentReadings.forEachIndexed { index, item ->
                    key(item.sensorSerial, item.timestamp) {
                        RecentReadingEntranceSlot(shouldAnimateInitially = index == 0 && animateHead) {
                            content(index, item)
                        }
                    }
                }
                if (onViewHistory != null) {
                    RecentReadingsFooter(
                        footerLabel = footerLabel,
                        onViewHistory = onViewHistory
                    )
                }
            }
        }
    }
}

/**
 * Swipeable row using Material 3 SwipeToDismissBox
 * - Swipe LEFT to DELETE (red background, trash icon)
 * - Swipe RIGHT to DISABLE/ENABLE
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun SwipeableDeleteRow(
    onDelete: () -> Unit,
    onDisable: () -> Unit,
    isDisabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val view = LocalView.current
    val rowWidthPxRef = remember(isDisabled) { IntArray(1) }
    // confirmValueChange is asked again while the swiped row settles, so one swipe used to
    // delete (and announce it) several times. A row is deleted once.
    var deleteSent by remember { mutableStateOf(false) }

    // Key on isDisabled so state resets when toggled
    val dismissState = key(isDisabled) {
        androidx.compose.material3.rememberSwipeToDismissBoxState(
            // Require a more deliberate swipe before destructive actions fire.
            positionalThreshold = { it * CalibrationDeleteSwipeThresholdFraction },
            confirmValueChange = { dismissValue ->
                when (dismissValue) {
                    androidx.compose.material3.SwipeToDismissBoxValue.EndToStart -> {
                        if (!deleteSent) {
                            deleteSent = true
                            onDelete()
                        }
                        true
                    }
                    androidx.compose.material3.SwipeToDismissBoxValue.StartToEnd -> {
                        onDisable()
                        false
                    }
                    androidx.compose.material3.SwipeToDismissBoxValue.Settled -> false
                }
            }
        )
    }

    // Observe swipe offset inside snapshotFlow instead of composition so measuring rowWidthPx
    // and dragging the row never recompose SwipeableDeleteRow.
    LaunchedEffect(dismissState, isDisabled) {
        var deleteArmHapticSent = false
        androidx.compose.runtime.snapshotFlow {
            val width = rowWidthPxRef[0]
            val offset = runCatching { dismissState.requireOffset() }.getOrDefault(0f)
            width > 0 &&
                dismissState.dismissDirection == androidx.compose.material3.SwipeToDismissBoxValue.EndToStart &&
                -offset >= width * CalibrationDeleteSwipeThresholdFraction
        }.collect { deleteArmed ->
            if (deleteArmed) {
                if (!deleteArmHapticSent) {
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    deleteArmHapticSent = true
                }
            } else {
                deleteArmHapticSent = false
            }
        }
    }
    
    androidx.compose.material3.SwipeToDismissBox(
        state = dismissState,
        modifier = modifier.onSizeChanged { rowWidthPxRef[0] = it.width },
        enableDismissFromStartToEnd = true,
        enableDismissFromEndToStart = true,
        backgroundContent = {
            val direction = dismissState.dismissDirection
            val color = when (direction) {
                androidx.compose.material3.SwipeToDismissBoxValue.EndToStart -> MaterialTheme.colorScheme.error
                androidx.compose.material3.SwipeToDismissBoxValue.StartToEnd -> if (isDisabled) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.secondary
                else -> androidx.compose.ui.graphics.Color.Transparent
            }
            val alignment = when (direction) {
                androidx.compose.material3.SwipeToDismissBoxValue.EndToStart -> Alignment.CenterEnd
                androidx.compose.material3.SwipeToDismissBoxValue.StartToEnd -> Alignment.CenterStart
                else -> Alignment.Center
            }
            val icon = when (direction) {
                androidx.compose.material3.SwipeToDismissBoxValue.EndToStart -> Symbols.DeleteFilled
                androidx.compose.material3.SwipeToDismissBoxValue.StartToEnd -> if (isDisabled) Symbols.CheckFilled else Symbols.CloseFilled
                else -> Symbols.DeleteFilled
            }
            
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(color)
                    .padding(horizontal = 24.dp),
                contentAlignment = alignment
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = androidx.compose.ui.graphics.Color.White,
                    modifier = Modifier.size(24.dp)
                )
            }
        },
        content = {
            Box(modifier = Modifier.clickable(onClick = onClick)) {
                content()
            }
        }
    )
}

/**
 * Calibrations Card - Displays calibration list on dashboard with enable toggle and Calibrate button.
 * Only shown when calibrations exist. M3 Compliant: tap-to-edit, swipe-to-delete with undo.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun CalibrationsCard(
    viewMode: Int,
    isMmol: Boolean,
    sensorId: String,
    showEmptyAction: Boolean = true,
    onAddCalibration: () -> Unit,
    onEditCalibration: (tk.glucodata.data.calibration.CalibrationEntity) -> Unit,
    onViewHistory: () -> Unit
) {
    val isRawMode = viewMode == 1 || viewMode == 3
    
    // Collect calibrations and enable state
    val allCalibrations by tk.glucodata.data.calibration.CalibrationManager.getCalibrationsFlow()?.collectAsStateWithLifecycle(initialValue = tk.glucodata.data.calibration.CalibrationManager.getCachedCalibrations())
        ?: androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(tk.glucodata.data.calibration.CalibrationManager.getCachedCalibrations()) }
    val currentSensor = SensorIdentity.resolveAppSensorId(sensorId) ?: sensorId
    val calibrations = remember(allCalibrations, currentSensor, isRawMode) {
        if (currentSensor.isBlank()) {
            emptyList()
        } else {
            allCalibrations.filter {
                it.isRawMode == isRawMode &&
                    tk.glucodata.data.calibration.CalibrationManager.calibrationMatchesSensor(it.sensorId, currentSensor)
            }
        }
    }
    
    val calibrationRevision by tk.glucodata.data.calibration.CalibrationManager.revision.collectAsStateWithLifecycle()
    val isCalibrationEnabled = remember(isRawMode, currentSensor, calibrationRevision) {
        tk.glucodata.data.calibration.CalibrationManager.isEnabledForMode(isRawMode, currentSensor)
    }
    
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val currentLocale = java.util.Locale.getDefault()
    val currentTimeZoneId = java.util.TimeZone.getDefault().id
    val dateFormatter = androidx.compose.runtime.remember(currentLocale, currentTimeZoneId) {
        java.text.SimpleDateFormat("MMM d, HH:mm", currentLocale).apply {
            timeZone = java.util.TimeZone.getTimeZone(currentTimeZoneId)
        }
    }
    val format = if (isMmol) "%.1f" else "%.0f"
    
    // Pending delete for undo
    var pendingDelete by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<tk.glucodata.data.calibration.CalibrationEntity?>(null) }
    var showClearConfirmation by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    
    // Local disabled state (until DB field added) - tracks disabled calibration IDs
    // Track items being deleted for animation
    val animatingOutIds = remember { mutableStateListOf<Int>() }
    // Track items being restored for animation
    val animatingInIds = remember { mutableStateListOf<Int>() }
    
    // EMPTY STATE: No card shown at all - just the button floating (Full Width, Tonal)
    if (calibrations.isEmpty()) {
        if (!showEmptyAction || !isCalibrationEnabled) {
            return
        }
        androidx.compose.material3.FilledTonalButton(
            onClick = onAddCalibration,
            enabled = isCalibrationEnabled,
            modifier = Modifier.fillMaxWidth(),
            shapes = androidx.compose.material3.ButtonDefaults.shapes(shape = RoundedCornerShape(28.dp)),
            contentPadding = androidx.compose.material3.ButtonDefaults.ContentPadding,
//            elevation = androidx.compose.material3.ButtonDefaults.filledTonalButtonElevation(defaultElevation = 2.dp)
        ) {
            Icon(
                imageVector = Symbols.WaterDropFilled,
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.calibrate_action),
                style = MaterialTheme.typography.titleMedium
            )
        }
        return
    }
    
    // POPULATED STATE: Card with button at top, switch, list
    // Sensor card styling: primaryContainer with transparency
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
        ),
        shape = RoundedCornerShape(16.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column {
            DashboardCalibrationActions(
                isCalibrationEnabled = isCalibrationEnabled,
                onClear = { showClearConfirmation = true },
                onAddCalibration = onAddCalibration
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            
            // Compact Enable Switch Row - clickable entire row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { 
                        tk.glucodata.data.calibration.CalibrationManager.setEnabledForMode(isRawMode, !isCalibrationEnabled, currentSensor)
                    }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.enable_calibration),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        stringResource(R.string.adjust_sensor_readings),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                
                androidx.compose.material3.Switch(
                    checked = isCalibrationEnabled,
                    onCheckedChange = { enabled ->
                        tk.glucodata.data.calibration.CalibrationManager.setEnabledForMode(isRawMode, enabled, currentSensor)
                    },
                    thumbContent = if (isCalibrationEnabled) {
                        {
                            Icon(
                                imageVector = Symbols.CheckFilled,
                                contentDescription = null,
                                modifier = Modifier.size(androidx.compose.material3.SwitchDefaults.IconSize),
                            )
                        }
                    } else null
                )
            }
            
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            
            // Calibration List (Gmail-style swipe-to-delete)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer { alpha = if (isCalibrationEnabled) 1f else 0.38f }
                    .animateContentSize() // Animate height changes (e.g. deletion)
            ) {
                // Limit to 8 items for dashboard
                val visibleCalibrations = calibrations.take(8)
                
                visibleCalibrations.forEachIndexed { index: Int, cal: tk.glucodata.data.calibration.CalibrationEntity ->
                    key(cal.id) {
                        val visibleState = remember {
                            MutableTransitionState(!animatingInIds.contains(cal.id))
                        }
                        visibleState.targetState = cal.id !in animatingOutIds

                        AnimatedVisibility(
                            visibleState = visibleState,
                            exit = shrinkVertically() + fadeOut(),
                            enter = expandVertically() + fadeIn()
                        ) {
                            val sensorValue = if (isRawMode) cal.sensorValueRaw else cal.sensorValue
                        
                        Column {
                            // Track if this calibration is disabled (Persistent)
                            val isRowDisabled = !cal.isEnabled
                            
                            // Gmail-style swipeable row
                            SwipeableDeleteRow(
                                 onDelete = {
                                     if (cal.id !in animatingOutIds) {
                                         // Trigger animation first
                                         animatingOutIds.add(cal.id)

                                         scope.launch {
                                             delay(300) // Wait for animation
                                             tk.glucodata.data.calibration.CalibrationManager.deleteCalibration(cal)
                                             animatingOutIds.removeAll { it == cal.id } // Cleanup

                                             UndoSnackbar.show(Applic.app.getString(R.string.calibration_deleted)) {
                                                 animatingInIds.add(cal.id)
                                                 tk.glucodata.data.calibration.CalibrationManager.restoreCalibration(cal)
                                                 delay(300)
                                                 animatingInIds.removeAll { it == cal.id }
                                             }
                                         }
                                     }
                                 },
                                onDisable = {
                                    // Persistent Update: Toggle enabled state in DB
                                    scope.launch {
                                        tk.glucodata.data.calibration.CalibrationManager.updateCalibration(cal.copy(isEnabled = !cal.isEnabled))
                                    }
                                },
                                isDisabled = isRowDisabled,
                                onClick = {
                                    if (isCalibrationEnabled) {
                                        onEditCalibration(cal)
                                    }
                                }
                        ) {
                                val formattedTimestamp = remember(cal.timestamp, dateFormatter) {
                                    dateFormatter.format(java.util.Date(cal.timestamp))
                                }
                                val formattedValues = remember(sensorValue, cal.userValue, format, currentLocale) {
                                    "${String.format(currentLocale, format, sensorValue)} → ${String.format(currentLocale, format, cal.userValue)}"
                                }
                                DashboardCalibrationRowContent(
                                    timestamp = formattedTimestamp,
                                    values = formattedValues,
                                    isDisabled = isRowDisabled
                                )
                            }
                            
                            if (index < visibleCalibrations.size - 1) {
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                                )
                            }
                        }
                    }
                }
                }
                }

                // Footer: If more than 8 items, show "Previous calibrations" button
                if (calibrations.isNotEmpty()) {
                    androidx.compose.material3.FilledTonalButton(
                        onClick = onViewHistory,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        shapes = androidx.compose.material3.ButtonDefaults.shapes(shape = RoundedCornerShape(28.dp)),
                        contentPadding = androidx.compose.material3.ButtonDefaults.ContentPadding,
                        colors = androidx.compose.material3.ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    ) {
                        Icon(
                            imageVector = Symbols.HistoryFilled,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.previous_calibrations))
                    }
                }
            }
        }
    
    // Clear Options Bottom Sheet
    if (showClearConfirmation) {
        DashboardClearOptionsBottomSheet(
            onDismiss = { showClearConfirmation = false },
            onClearDisabled = {
                scope.launch {
                    val disabled = calibrations.filter { !it.isEnabled }
                    tk.glucodata.data.calibration.CalibrationManager.deleteCalibrations(disabled)
                    UndoSnackbar.notice(Applic.app.getString(R.string.disabled_calibrations_cleared, disabled.size))
                }
                showClearConfirmation = false
            },
            onClearAll = {
                scope.launch {
                    val backup = calibrations
                    tk.glucodata.data.calibration.CalibrationManager.deleteCalibrations(backup)
                    UndoSnackbar.show(Applic.app.getString(R.string.all_calibrations_cleared)) {
                        tk.glucodata.data.calibration.CalibrationManager.restoreAll(backup)
                    }
                }
                showClearConfirmation = false
            },
            disabledCount = calibrations.count { !it.isEnabled },
            totalCount = calibrations.size
        )
    }
}



/**
 * Animated Signal Quality Indicator using xDrip-style noise (Poly Fit Error Variance).
 * Shows actual noise value - calculated via 2nd-degree polynomial regression.
 */
@Composable
fun SignalQualityIndicator(
    noiseLevel: Float, // Error Variance from Poly Fit
    modifier: Modifier = Modifier,
    iconSize: Dp = SensorPanelIconSize,
    iconGap: Dp = SensorPanelIconGap,
    backgroundColor: Color? = null,
    otherBackground: Color? = backgroundColor
) {
    // Color thresholds (Standard xDrip 0-200+ scale)
    // <10: Clean (Green), 10-25: Light (Lt Green), 25-60: Medium (Amber), >60: Heavy (Red)
    val tone = when {
        noiseLevel < 10f -> StatusPalette.noiseClean
        noiseLevel < 25f -> StatusPalette.noiseLight
        noiseLevel < 60f -> StatusPalette.noiseMedium
        else -> StatusPalette.noiseHeavy
    }
    
    val color = backgroundColor?.let { tone.semanticReadableOn(it, minRatio = 3f, otherBackground = otherBackground ?: it) } ?: tone
    val textColor = backgroundColor?.let { tone.copy(alpha = 0.9f).semanticReadableOn(it, minRatio = DashboardMutedContrastFloor, otherBackground = otherBackground ?: it) }
        ?: tone.copy(alpha = 0.9f)

    // Pulse for medium noise and up, shake for heavy. Both are created only once their
    // threshold is crossed (a clean signal, the common case, runs no animation at all), and
    // both are read inside graphicsLayer so a frame redraws the glyph instead of recomposing.
    val pulses = noiseLevel >= 25f
    val shakes = noiseLevel >= 60f

    val pulseScale = if (pulses) {
        rememberInfiniteTransition(label = "signalPulse").animateFloat(
            initialValue = 1f,
            targetValue = 1.15f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 600, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "pulseScale"
        )
    } else {
        null
    }

    // Heavy noise shakes in short bursts — about half a second, then a few seconds of rest —
    // rather than continuously: enough to catch the eye, without a glyph that never stops
    // moving on the screen people look at most.
    val shakeRotation = remember { Animatable(0f) }
    LaunchedEffect(shakes) {
        if (!shakes) {
            shakeRotation.snapTo(0f)
            return@LaunchedEffect
        }
        while (true) {
            repeat(SIGNAL_SHAKE_SWINGS) { swing ->
                shakeRotation.animateTo(
                    targetValue = if (swing % 2 == 0) SIGNAL_SHAKE_DEGREES else -SIGNAL_SHAKE_DEGREES,
                    animationSpec = tween(durationMillis = SIGNAL_SHAKE_SWING_MS, easing = LinearEasing)
                )
            }
            shakeRotation.animateTo(0f, tween(durationMillis = SIGNAL_SHAKE_SWING_MS, easing = LinearEasing))
            delay(SIGNAL_SHAKE_REST_MS)
        }
    }

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start
    ) {
        // Animated Icon
        Icon(
            imageVector = Symbols.GraphicEqFilled,
            contentDescription = null,
            tint = color,
            modifier = Modifier
                .size(iconSize)
                .graphicsLayer {
                    val scale = pulseScale?.value ?: 1f
                    scaleX = scale
                    scaleY = scale
                    rotationZ = shakeRotation.value
                }
        )
        
        Spacer(modifier = Modifier.width(iconGap))
        
        // Raw noise value (xDrip-style, 1 decimal)
        Text(
            text = String.format(java.util.Locale.getDefault(), "%.1f", noiseLevel),
            style = MaterialTheme.typography.labelSmall,
            color = textColor
        )
    }
}


/**
 * The sensor panel's top row: [SignalQualityIndicator] at the start, the live reading-age
 * counter at the end.
 *
 * The two don't always fit side by side — a large font scale or a narrow card (small dpi,
 * a wide "308,0" noise value) runs them into each other, and a plain `Row` then clips the
 * counter to "1n". The counter is what the row is there to say, so it is measured first
 * and always placed whole. The indicator is never squeezed either (squeezing would wrap its
 * text); when there is no room it slides *under* the counter, fading out over
 * [SIGNAL_AGE_FADE_WIDTH] before the counter starts. When both fit, nothing is drawn extra.
 */
@Composable
internal fun SignalQualityAndReadingAgeRow(
    noiseLevel: Float,
    readingMillis: Long?,
    contentColor: Color,
    modifier: Modifier = Modifier,
    backgroundColor: Color? = null,
    otherBackground: Color? = backgroundColor
) {
    val density = LocalDensity.current
    val gapPx = with(density) { SIGNAL_AGE_GAP.roundToPx() }
    val fadeWidthPx = with(density) { SIGNAL_AGE_FADE_WIDTH.toPx() }
    // Pixels of the indicator covered by the counter. Let the usual gap compress
    // before fading any text. Read only during draw.
    var overlapPx by remember { mutableIntStateOf(0) }

    // The counter's widest everyday form, so the row asks its card for the same width at
    // "9s", "10s" and "1m" and the card's edge does not follow the clock.
    val counterStyle = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum")
    val textMeasurer = rememberTextMeasurer()
    val widestSeconds = stringResource(R.string.sensor_reading_age_seconds, 88)
    val widestMinutes = stringResource(R.string.sensor_reading_age_minutes, 88)
    val reservedCounterPx = remember(counterStyle, widestSeconds, widestMinutes, density) {
        maxOf(
            textMeasurer.measure(widestSeconds, style = counterStyle, maxLines = 1).size.width,
            textMeasurer.measure(widestMinutes, style = counterStyle, maxLines = 1).size.width
        ) + with(density) { SIGNAL_AGE_CLOCK_SIZE.roundToPx() + SIGNAL_AGE_CLOCK_GAP.roundToPx() }
    }
    val hasNoise = noiseLevel > 0f
    val hasCounter = readingMillis != null
    val policy = remember(gapPx, reservedCounterPx, hasNoise, hasCounter) {
        object : androidx.compose.ui.layout.MeasurePolicy {
            override fun androidx.compose.ui.layout.MeasureScope.measure(
                measurables: List<androidx.compose.ui.layout.Measurable>,
                constraints: Constraints
            ): androidx.compose.ui.layout.MeasureResult {
                val loose = constraints.copy(minWidth = 0, minHeight = 0)
                val counter = if (hasCounter) measurables.last().measure(loose) else null
                // Unbounded: the indicator keeps its natural width and overflows under the
                // counter rather than wrapping its text.
                val noise = if (hasNoise) measurables.first().measure(loose.copy(maxWidth = Constraints.Infinity)) else null
                val counterWidth = counter?.width ?: 0
                val noiseWidth = noise?.width ?: 0
                val width = if (constraints.hasBoundedWidth) {
                    constraints.maxWidth
                } else {
                    (noiseWidth + gapPx + counterWidth).coerceAtLeast(constraints.minWidth)
                }
                val height = maxOf(noise?.height ?: 0, counter?.height ?: 0, constraints.minHeight)
                val counterX = width - counterWidth
                overlapPx = if (noise != null && counter != null) {
                    (noiseWidth - counterX).coerceAtLeast(0)
                } else {
                    0
                }
                return layout(width, height) {
                    noise?.placeRelative(0, (height - noise.height) / 2)
                    counter?.placeRelative(counterX, (height - counter.height) / 2, zIndex = 1f)
                }
            }

            override fun androidx.compose.ui.layout.IntrinsicMeasureScope.maxIntrinsicWidth(
                measurables: List<androidx.compose.ui.layout.IntrinsicMeasurable>,
                height: Int
            ): Int {
                val noiseWidth = if (hasNoise) measurables.first().maxIntrinsicWidth(height) else 0
                val counterWidth = if (hasCounter) {
                    maxOf(measurables.last().maxIntrinsicWidth(height), reservedCounterPx)
                } else {
                    0
                }
                return noiseWidth + counterWidth + if (hasNoise && hasCounter) gapPx else 0
            }
        }
    }

    Layout(
        modifier = modifier,
        measurePolicy = policy,
        content = {
            if (noiseLevel > 0f) {
                SignalQualityIndicator(
                    noiseLevel = noiseLevel,
                    backgroundColor = backgroundColor,
                    otherBackground = otherBackground,
                    modifier = Modifier
                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                        .drawWithContent {
                            drawContent()
                            val overlap = overlapPx
                            if (overlap > 0) {
                                // Keep the indicator up to the fade, then let it dissolve
                                // under the counter instead of ending in text on text.
                                val (keepX, goneX) = if (layoutDirection == LayoutDirection.Rtl) {
                                    (overlap + fadeWidthPx) to overlap.toFloat()
                                } else {
                                    (size.width - overlap - fadeWidthPx) to (size.width - overlap)
                                }
                                drawRect(
                                    brush = Brush.horizontalGradient(
                                        colors = listOf(Color.Black, Color.Transparent),
                                        startX = keepX,
                                        endX = goneX
                                    ),
                                    blendMode = BlendMode.DstIn
                                )
                            }
                        }
                )
            }
            if (readingMillis != null) {
                tk.glucodata.ui.util.SensorReadingAgeLabel(
                    readingMillis = readingMillis,
                    // Match the lifetime calendar's tint.
                    iconTint = backgroundColor?.let { contentColor.copy(alpha = 0.6f).readableOn(it, contentColor, minRatio = 3f, otherBackground = otherBackground ?: it) } ?: contentColor.copy(alpha = 0.6f),
                    textColor = backgroundColor?.let { contentColor.copy(alpha = 0.75f).semanticReadableOn(it, minRatio = DashboardMutedContrastFloor, otherBackground = otherBackground ?: it) } ?: contentColor.copy(alpha = 0.75f),
                    iconSize = SIGNAL_AGE_CLOCK_SIZE,
                    iconGap = SIGNAL_AGE_CLOCK_GAP
                )
            }
        }
    )
}

private val SIGNAL_AGE_CLOCK_SIZE = 12.dp
private val SIGNAL_AGE_CLOCK_GAP = 4.dp

private const val SIGNAL_SHAKE_DEGREES = 8f
private const val SIGNAL_SHAKE_SWING_MS = 80
// Five swings and the return, 80ms each: a half-second burst, then the rest.
private const val SIGNAL_SHAKE_SWINGS = 5
private const val SIGNAL_SHAKE_REST_MS = 4_000L

/** Space the row asks for between the indicator and the clock. */
private val SIGNAL_AGE_GAP = 8.dp
private val SIGNAL_AGE_FADE_WIDTH = 16.dp
/**
 * Bottom sheet for clear options in Dashboard
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun DashboardClearOptionsBottomSheet(
    onDismiss: () -> Unit,
    onClearDisabled: () -> Unit,
    onClearAll: () -> Unit,
    disabledCount: Int,
    totalCount: Int
) {
    val sheetState = androidx.compose.material3.rememberModalBottomSheetState()
    
    StableModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = { CompactSheetDragHandle() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp) // Extra padding for nav bar
                .padding(bottom = 24.dp)
        ) {
            Text(stringResource(R.string.clear_calibrations_title), style = MaterialTheme.typography.headlineSmallEmphasized,)
            Spacer(modifier = Modifier.height(8.dp))
            Text(stringResource(R.string.choose_what_to_clear), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(modifier = Modifier.height(24.dp))
            
            if (disabledCount > 0) {
                androidx.compose.material3.Surface(onClick = onClearDisabled, shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
                    Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Symbols.CloseFilled, null, tint = MaterialTheme.colorScheme.secondary)
                        Spacer(modifier = Modifier.width(16.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.clear_disabled_only), style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(R.string.disabled_count, disabledCount), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }
            
            androidx.compose.material3.Surface(onClick = onClearAll, shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.3f), modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Symbols.DeleteFilled, null, tint = MaterialTheme.colorScheme.error)
                    Spacer(modifier = Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.clear), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
                        Text(stringResource(R.string.calibrations_count, totalCount), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            
            Spacer(modifier = Modifier.height(16.dp))
            androidx.compose.material3.TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth(), shapes = androidx.compose.material3.ButtonDefaults.shapes(), contentPadding = androidx.compose.material3.ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.cancel)) }
        }
    }
}

/**
 * The quiet-window chip in the dashboard header: the end time on a tertiary
 * pill, drawn only while a window runs. One tap opens the quiet-window screen.
 */
@Composable
internal fun QuietWindowHeaderChip(
    untilMs: Long,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.tertiaryContainer)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Symbols.DoNotDisturbOnFilled,
            contentDescription = stringResource(R.string.quiet_window_title),
            tint = MaterialTheme.colorScheme.onTertiaryContainer,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = stringResource(
                R.string.quiet_window_chip,
                android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(untilMs))
            ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
            maxLines = 1
        )
    }
}
