package tk.glucodata.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.LayoutDirection
import tk.glucodata.ui.util.ExpressiveMotion
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import tk.glucodata.CloneTransport
import tk.glucodata.SensorVisuals
import tk.glucodata.R

/** Space between the reading card and the sensor panel. */
internal val HeroSensorGap = 4.dp

private const val HERO_SHARE = 0.7f
private const val SENSOR_SHARE = 0.3f
/** However little the reading needs, the sensor panel never becomes the larger card. */
private const val SENSOR_MAX_SHARE = 0.5f
/** The panel grows in whole steps, so a counter gaining a digit rarely moves the split. */
private val SensorGrowthStep = 8.dp

/**
 * The two cards' default widths in [availablePx] (the row less its gap): 70 / 30, rounded
 * the way a weighted `Row` rounds them. `first` is the reading card, `second` the panel.
 */
internal fun heroSensorBaseSplit(availablePx: Int): Pair<Int, Int> {
    val available = availablePx.coerceAtLeast(0)
    val unit = available / (HERO_SHARE + SENSOR_SHARE)
    var hero = (unit * HERO_SHARE).roundToInt()
    val sensor = (unit * SENSOR_SHARE).roundToInt()
    hero += (available - hero - sensor).sign
    return hero to available - hero
}

/**
 * The resting panel trades some spare width for longer labels. A very long label has
 * diminishing influence on the split, so it cannot make either card dominate the row.
 *
 * @param preferredPx the width at which none of the panel's own lines is cut.
 * @param heroNeedPx the width reserved for the reading card, or null when it has no spare
 *   width to offer.
 */
internal fun sensorPanelWidth(availablePx: Int, preferredPx: Int, heroNeedPx: Int?, stepPx: Int): Int {
    val base = heroSensorBaseSplit(availablePx).second
    if (heroNeedPx == null || preferredPx <= base) return base
    val limit = minOf(availablePx - heroNeedPx, (availablePx * SENSOR_MAX_SHARE).roundToInt())
    if (limit <= base) return base
    val step = stepPx.coerceAtLeast(1)
    val requestedGrowth = preferredPx - base
    val restingRoom = maxOf(step, (limit - base) / 2).toFloat()
    val growth = requestedGrowth.toFloat() / (requestedGrowth + restingRoom) * restingRoom
    val steps = (growth / step).roundToInt().coerceAtLeast(1)
    return minOf(base + minOf(requestedGrowth, steps * step), limit)
}

/** Whether the panel's lines are cut even with all the width the reading card can spare. */
internal fun isSensorPanelCrowded(availablePx: Int, preferredPx: Int, heroRoomyNeedPx: Int?): Boolean =
    heroRoomyNeedPx != null &&
        preferredPx > heroSensorBaseSplit(availablePx).second &&
        preferredPx > availablePx - heroRoomyNeedPx

/**
 * The portrait header row: the reading card and, when there is a sensor, its panel, both
 * as tall as the taller of the two.
 *
 * A weighted `Row` gave the panel 30% whatever was in it, so on a narrow screen with a
 * large font its top line ran out of room while the reading card beside it stood half
 * empty. Here the panel asks for the width its lines need and the split moves into the
 * reading card's spare width — see [sensorPanelWidth]. With enough room for both, the
 * split is the same 70 / 30 as before.
 *
 * When the spare width is not enough and the reading card has a tighter arrangement to
 * fall back on, the row says so through [onPanelCrowded] and the card takes it.
 *
 * @param heroNeedPx see [sensorPanelWidth].
 * @param heroRoomyNeedPx what the reading card needs in the arrangement it would choose
 *   with the row to itself, or null when it has no tighter one. The answer to "is the
 *   panel crowded" is taken against this, never against the arrangement on screen, so
 *   it cannot flip back and forth.
 * @param pressBias Read during measurement. Positive while the sensor panel is pressed,
 *   negative while the reading card is pressed, and zero at rest.
 * @param content the reading card, then optionally the sensor panel.
 */
@Composable
internal fun HeroSensorSplit(
    heroNeedPx: Int?,
    heroRoomyNeedPx: Int?,
    onPanelCrowded: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    pressBias: () -> Float = { 0f },
    content: @Composable () -> Unit
) {
    val scope = rememberCoroutineScope()
    val need by rememberUpdatedState(heroNeedPx)
    val roomyNeed by rememberUpdatedState(heroRoomyNeedPx)
    val reportCrowded by rememberUpdatedState(onPanelCrowded)
    val bias by rememberUpdatedState(pressBias)
    // Keep a single policy and read the measured needs and press animation in layout.
    val policy = remember(scope) {
        val panelWidth = AnimatedPanelWidth(scope)
        MeasurePolicy { measurables, constraints ->
            val hero = measurables[0]
            val sensor = measurables.getOrNull(1)
            val totalWidth = constraints.maxWidth
            if (sensor == null) {
                reportCrowded(false)
                val height = constraints.constrainHeight(hero.minIntrinsicHeight(totalWidth))
                val placeable = hero.measure(Constraints.fixed(totalWidth, height))
                return@MeasurePolicy layout(totalWidth, height) { placeable.placeRelative(0, 0) }
            }
            val gap = HeroSensorGap.roundToPx()
            val available = (totalWidth - gap).coerceAtLeast(0)
            val heroNeed = need
            val base = heroSensorBaseSplit(available).second
            val preferred = sensor.maxIntrinsicWidth(Constraints.Infinity)
            reportCrowded(isSensorPanelCrowded(available, preferred, roomyNeed))
            val target = sensorPanelWidth(
                availablePx = available,
                preferredPx = preferred,
                heroNeedPx = heroNeed,
                stepPx = SensorGrowthStep.roundToPx()
            )
            // The move is animated, but the reading is never squeezed while it runs: when
            // the value grows a digit the panel gives the width back at once.
            val restingSensorWidth = panelWidth.widthFor(target, totalWidth)
                .coerceIn(base, maxOf(base, available - (heroNeed ?: available)))
            val restingHeroWidth = available - restingSensorWidth
            val sensorWidth = restingSensorWidth + pressedSplitShiftPx(
                bias = bias(),
                restingSensorPx = restingSensorWidth,
                sensorPreferredPx = preferred,
                heroSparePx = heroNeed?.let { restingHeroWidth - it } ?: 0,
                sensorLimitPx = (available * SENSOR_MAX_SHARE).roundToInt()
            )
            val heroWidth = available - sensorWidth
            // Pressing a card moves the seam without shifting the dashboard below it.
            val height = constraints.constrainHeight(
                maxOf(hero.minIntrinsicHeight(restingHeroWidth), sensor.minIntrinsicHeight(restingSensorWidth))
            )
            val heroPlaceable = hero.measure(Constraints.fixed(heroWidth, height))
            val sensorPlaceable = sensor.measure(Constraints.fixed(sensorWidth, height))
            layout(totalWidth, height) {
                heroPlaceable.placeRelative(0, 0)
                sensorPlaceable.placeRelative(heroWidth + gap, 0)
            }
        }
    }
    Layout(content = content, modifier = modifier, measurePolicy = policy)
}

/** How far a pressed card widens into its neighbour, as a share of the panel's width. */
private const val PRESSED_WIDEN_SHARE = 0.15f

/** The sensor can use the extra press width to reveal its longer text. */
private fun pressedSplitShiftPx(
    bias: Float,
    restingSensorPx: Int,
    sensorPreferredPx: Int,
    heroSparePx: Int,
    sensorLimitPx: Int
): Int {
    val visibleGrowth = restingSensorPx * PRESSED_WIDEN_SHARE
    val revealWidth = sensorPreferredPx - restingSensorPx
    val movement = if (bias > 0) maxOf(visibleGrowth, revealWidth.toFloat()) else visibleGrowth
    val shift = (movement * bias.coerceIn(-1f, 1f)).roundToInt()
    return shift.coerceIn(
        minOf(revealWidth, 0),
        minOf(heroSparePx, sensorLimitPx - restingSensorPx).coerceAtLeast(0)
    )
}

/** The panel's width on its way to a new target. The first width, and a new row width, snap. */
private class AnimatedPanelWidth(private val scope: CoroutineScope) {
    private var width: Animatable<Int, AnimationVector1D>? = null
    private var rowWidth = -1

    fun widthFor(target: Int, rowWidth: Int): Int {
        val current = width
        if (current == null || rowWidth != this.rowWidth) {
            this.rowWidth = rowWidth
            width = Animatable(target, Int.VectorConverter)
            return target
        }
        if (current.targetValue != target) {
            scope.launch {
                current.animateTo(target, spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = 1))
            }
        }
        return current.value
    }
}

/**
 * The sensor panel beside the reading: signal quality and reading age, the sensor's name,
 * and its lifetime (or its status when that matters more), over a fill showing how much
 * of the lifetime is used.
 */
@Composable
internal fun DashboardSensorPanel(
    displayName: String,
    isCloneSource: Boolean,
    cloneTransport: CloneTransport?,
    activeSensors: List<String>,
    /** The sensor's status, shown in place of the lifetime; null to show the lifetime. */
    statusText: String?,
    daysText: String,
    hoursRemaining: Long,
    currentDay: Int,
    progress: Float,
    noiseLevel: Float,
    /** Null hides the reading-age counter. */
    readingMillis: Long?,
    quietWindowUntilMs: Long,
    containerColor: Color,
    contentColor: Color,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
    onQuietWindowClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** Shared with the header, which squeezes the panel's corners while it is pressed. */
    interactionSource: MutableInteractionSource? = null,
    controlsExpanded: Boolean? = null,
    controlsTowardEnd: Boolean = false,
    onControlsAnchor: ((DashboardSensorControlsAnchor) -> Unit)? = null
) {
    // A sensor turning "expiring" fades into its warning colours instead of jumping to them.
    val animatedContainerColor by animateColorAsState(
        targetValue = containerColor,
        animationSpec = ExpressiveMotion.slowEffects(),
        label = "SensorPanelContainer"
    )
    val animatedContentColor by animateColorAsState(
        targetValue = contentColor,
        animationSpec = ExpressiveMotion.slowEffects(),
        label = "SensorPanelContent"
    )
    val expandLabel = controlsExpanded?.let {
        stringResource(if (it) R.string.show_less else R.string.show_more)
    }
    var anchor by remember { mutableStateOf<IntRect?>(null) }
    val anchorModifier = if (onControlsAnchor != null && controlsExpanded != null) {
        Modifier.onGloballyPositioned {
            val position = it.positionInWindow()
            anchor = IntRect(IntOffset(position.x.roundToInt(), position.y.roundToInt()), it.size)
        }
    } else Modifier
    if (onControlsAnchor != null) {
        val density = LocalDensity.current
        SideEffect {
            anchor?.let { bounds ->
                val measuredSize = Size(bounds.width.toFloat(), bounds.height.toFloat())
                val startCornerPx = shape.bottomStart.toPx(measuredSize, density)
                val endCornerPx = shape.bottomEnd.toPx(measuredSize, density)
                onControlsAnchor(
                    DashboardSensorControlsAnchor(
                        bounds = bounds,
                        extendTowardEnd = controlsTowardEnd,
                        innerCornerPx = if (controlsTowardEnd) endCornerPx else startCornerPx,
                        outerCornerPx = if (controlsTowardEnd) startCornerPx else endCornerPx,
                        containerColor = animatedContainerColor,
                        contentColor = animatedContentColor
                    )
                )
            }
        }
    }
    Card(
        onClick = onClick,
        modifier = if (expandLabel == null) modifier else modifier.semantics {
            onClick(label = expandLabel) { onClick(); true }
        },
        colors = CardDefaults.cardColors(containerColor = animatedContainerColor, contentColor = animatedContentColor),
        shape = shape,
        interactionSource = interactionSource
    ) {
        Box(modifier = Modifier.fillMaxSize().then(anchorModifier).sensorLifeFill(progress)) {
            SensorPanelContent(
                modifier = Modifier.fillMaxSize()
                    .padding(horizontal = SensorPanelPadding),
                readouts = {
                    // Quiet window: visible while it runs, so nobody forgets it.
                    if (quietWindowUntilMs > 0L) {
                        QuietWindowHeaderChip(
                            untilMs = quietWindowUntilMs,
                            onClick = onQuietWindowClick,
                            modifier = Modifier.padding(bottom = 4.dp)
                        )
                    }

                    // Signal quality (start) and how old the newest reading is (end). The
                    // counter is opt-in via Display → Dashboard readouts.
                    if (noiseLevel > 0f || readingMillis != null) {
                        SignalQualityAndReadingAgeRow(
                            noiseLevel = noiseLevel,
                            readingMillis = readingMillis,
                            contentColor = animatedContentColor,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                name = {
                    if (displayName.isNotEmpty()) {
                        SensorNameLine(
                            displayName = displayName,
                            isCloneSource = isCloneSource,
                            cloneTransport = cloneTransport,
                            activeSensors = activeSensors,
                            color = animatedContentColor.copy(alpha = 0.7f)
                        )
                    }
                },
                detail = {
                    if (statusText != null) {
                        if (statusText.isNotEmpty()) {
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.labelLarge,
                                color = animatedContentColor,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    } else {
                        val showRemainingHours = hoursRemaining in 0L..24L
                        val lifetimeText = if (showRemainingHours) "$hoursRemaining" + "h" else daysText
                        if (lifetimeText.isNotEmpty()) {
                            SensorLifetimeLine(
                                text = lifetimeText,
                                color = animatedContentColor,
                                // The hourglass is the warning, so it always shows; the calendar
                                // is decoration and steps aside when the text needs its room.
                                iconIsDecorative = !showRemainingHours
                            ) {
                                if (showRemainingHours) {
                                    // Turns faster as the last hours run out.
                                    val duration = (500 + (1500 * (hoursRemaining / 24f))).toInt().coerceAtLeast(500)
                                    AnimatedHourglassIcon(
                                        color = animatedContentColor.copy(alpha = 0.8f),
                                        modifier = Modifier.size(SensorPanelIconSize),
                                        cycleDuration = duration
                                    )
                                } else {
                                    CustomCalendarIcon(
                                        color = animatedContentColor.copy(alpha = 0.6f),
                                        modifier = Modifier
                                            .size(SensorPanelIconSize)
                                            .padding(SensorPanelDrawnIconInset),
                                        currentDay = currentDay
                                    )
                                }
                            }
                        }
                    }
                }
            )
        }
    }
}

/** Holds the name at the vertical midpoint when the readouts and detail leave room. */
@Composable
private fun SensorPanelContent(
    modifier: Modifier,
    readouts: @Composable () -> Unit,
    name: @Composable () -> Unit,
    detail: @Composable () -> Unit,
) {
    Layout(
        modifier = modifier,
        content = {
            Column { readouts() }
            Box { name() }
            Box { detail() }
        }
    ) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val top = measurables[0].measure(loose)
        val middle = measurables[1].measure(loose)
        val bottom = measurables[2].measure(loose)
        val gap = 4.dp.roundToPx()
        val topGap = if (top.height > 0 && (middle.height > 0 || bottom.height > 0)) gap else 0
        val bottomGap = if (middle.height > 0 && bottom.height > 0) gap else 0
        val beforeName = top.height + topGap
        val afterName = bottomGap + bottom.height
        val totalHeight = beforeName + middle.height + afterName
        val height = constraints.constrainHeight(totalHeight + 12.dp.roundToPx() * 2)
        val width = constraints.constrainWidth(maxOf(top.width, middle.width, bottom.width))
        val spare = (height - totalHeight).coerceAtLeast(0)
        val nameTop = if (top.height > 0 && middle.height > 0 && bottom.height > 0 && spare > 0) {
            // Keep the usual measured height, borrowing from its padding when the detail
            // line is taller than the readouts.
            val inset = minOf(8.dp.roundToPx(), spare / 2)
            ((height - middle.height) / 2).coerceIn(beforeName + inset, beforeName + spare - inset)
        } else {
            spare / 2 + beforeName
        }
        layout(width, height) {
            top.placeRelative(0, nameTop - beforeName)
            middle.placeRelative(0, nameTop)
            bottom.placeRelative(0, nameTop + middle.height + bottomGap)
        }
    }
}

/**
 * The share of the sensor's lifetime used, as a tint across the panel from its start edge.
 * It grows and changes colour on the effects spring (a meter must not overshoot), and its
 * leading edge is rounded like the cards around it rather than cut square through the text.
 */
@Composable
private fun Modifier.sensorLifeFill(progress: Float): Modifier {
    val fill by animateFloatAsState(progress.coerceIn(0f, 1f), ExpressiveMotion.slowEffects(), label = "SensorLifeFill")
    val color by animateColorAsState(
        targetValue = when {
            progress > 0.95f -> MaterialTheme.colorScheme.error
            progress > 0.80f -> MaterialTheme.colorScheme.tertiary
            else -> StatusPalette.sensorLifeFill
        }.copy(alpha = SensorLifeFillAlpha),
        animationSpec = ExpressiveMotion.slowEffects(),
        label = "SensorLifeFillColor"
    )
    return drawBehind {
        val width = size.width * fill.coerceIn(0f, 1f)
        if (width <= 0f) return@drawBehind
        // Never more rounding than the fill is wide; a full fill is square, the card clips it.
        val edge = if (fill >= 1f) 0f else minOf(SensorLifeFillEdge.toPx(), width)
        val corner = CornerRadius(edge, edge)
        val rtl = layoutDirection == LayoutDirection.Rtl
        val left = if (rtl) size.width - width else 0f
        val path = Path().apply {
            addRoundRect(
                RoundRect(
                    left = left, top = 0f, right = left + width, bottom = size.height,
                    topLeftCornerRadius = if (rtl) corner else CornerRadius.Zero,
                    topRightCornerRadius = if (rtl) CornerRadius.Zero else corner,
                    bottomRightCornerRadius = if (rtl) CornerRadius.Zero else corner,
                    bottomLeftCornerRadius = if (rtl) corner else CornerRadius.Zero
                )
            )
        }
        drawPath(path, color)
    }
}

private const val SensorLifeFillAlpha = 0.25f
private val SensorLifeFillEdge = 16.dp

internal val SensorPanelPadding = 12.dp
/**
 * Every line of the panel that leads with an icon uses this slot and this gap, so the
 * icons share one column and the text after them one left edge.
 */
internal val SensorPanelIconSize = 14.dp
internal val SensorPanelIconGap = 8.dp
/**
 * The calendar is drawn edge to edge while the font glyphs beside it keep the usual
 * margin inside their box; inset, it reads as the same size as they do.
 */
private val SensorPanelDrawnIconInset = 1.dp

/** The sensor's name, or where a clone's readings come from, then a dot per shown sensor. */
@Composable
private fun SensorNameLine(
    displayName: String,
    isCloneSource: Boolean,
    cloneTransport: CloneTransport?,
    activeSensors: List<String>,
    color: Color,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (isCloneSource) {
            CloneSourceMark(
                transport = cloneTransport,
                showLabel = true,
                tint = color,
                textStyle = MaterialTheme.typography.labelMedium,
            )
        } else {
            var clipped by remember { mutableStateOf(false) }
            Text(
                text = displayName,
                style = MaterialTheme.typography.labelMedium,
                color = color,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
                onTextLayout = { clipped = it.didOverflowWidth },
                modifier = Modifier.weight(1f, fill = false)
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                        drawContent()
                        if (clipped && size.width > 0f) {
                            val fade = minOf(16.dp.toPx(), size.width / 2)
                            val rtl = layoutDirection == LayoutDirection.Rtl
                            drawRect(
                                Brush.horizontalGradient(
                                    colors = if (rtl) listOf(Color.Transparent, Color.Black)
                                    else listOf(Color.Black, Color.Transparent),
                                    startX = if (rtl) 0f else size.width - fade,
                                    endX = if (rtl) fade else size.width
                                ),
                                blendMode = BlendMode.DstIn
                            )
                        }
                    }
            )
        }

        // One dot per sensor on screen; a single sensor needs none.
        if (activeSensors.size > 1) {
            val colorRevision by SensorVisuals.colorRevision.collectAsStateWithLifecycle()
            val sensorColors = remember(activeSensors, colorRevision) {
                SensorVisuals.distinctColorArgbMap(activeSensors)
            }
            Spacer(modifier = Modifier.width(8.dp))
            activeSensors.forEachIndexed { index, serial ->
                androidx.compose.runtime.key(serial) {
                    val accent by animateColorAsState(
                        Color(sensorColors.entries.firstOrNull { (selected, _) ->
                            tk.glucodata.SensorIdentity.matches(selected, serial)
                        }?.value ?: SensorVisuals.colorArgb(serial)),
                        ExpressiveMotion.defaultEffects(),
                        label = "SensorDot"
                    )
                    Box(Modifier.size(6.dp).background(accent, CircleShape))
                    if (index < activeSensors.lastIndex) Spacer(Modifier.width(4.dp))
                }
            }
        }
    }
}

/**
 * The lifetime icon, then the lifetime ("5 / 15", "7h").
 *
 * Whether a decorative icon fits is decided while measuring, against the width this line
 * really gets, and its intrinsic width always counts the icon — so the panel asks for
 * the room to show it, and drops it only when that room is not there.
 */
@Composable
private fun SensorLifetimeLine(
    text: String,
    color: Color,
    iconIsDecorative: Boolean,
    modifier: Modifier = Modifier,
    icon: @Composable () -> Unit
) {
    Layout(
        modifier = modifier,
        content = {
            icon()
            AnimatedContent(
                targetState = text,
                transitionSpec = {
                    (slideInVertically(ExpressiveMotion.defaultSpatial()) { -it / 2 } + fadeIn(ExpressiveMotion.defaultEffects()))
                        .togetherWith(slideOutVertically(ExpressiveMotion.defaultSpatial()) { it / 2 } + fadeOut(ExpressiveMotion.fastEffects()))
                },
                label = "SensorLifetime"
            ) { shown ->
                val countEnd = if (iconIsDecorative) shown.takeWhile(Char::isDigit).length else 0
                val suffixSize = MaterialTheme.typography.labelLarge.fontSize
                val label = remember(shown, countEnd, suffixSize) {
                    buildAnnotatedString {
                        append(shown)
                        if (countEnd in 1 until shown.length) {
                            addStyle(SpanStyle(fontSize = suffixSize), countEnd, shown.length)
                        }
                    }
                }
                Text(
                    text = label,
                    style = (if (countEnd > 0) MaterialTheme.typography.titleLargeEmphasized
                        else MaterialTheme.typography.labelLarge).copy(
                        textDirection = TextDirection.ContentOrLtr,
                        fontFeatureSettings = "tnum"
                    ),
                    color = color,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    ) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val iconMeasurable = measurables[0]
        val textMeasurable = measurables[1]
        val gap = SensorPanelIconGap.roundToPx()
        val iconWidth = iconMeasurable.maxIntrinsicWidth(loose.maxHeight)
        val showIcon = !iconIsDecorative || !constraints.hasBoundedWidth ||
            iconWidth + gap + textMeasurable.maxIntrinsicWidth(loose.maxHeight) <= constraints.maxWidth
        // An icon that is left out is not measured, and so neither placed nor drawn.
        val iconPlaceable = if (showIcon) iconMeasurable.measure(loose) else null
        val textX = if (iconPlaceable != null) iconPlaceable.width + gap else 0
        val textPlaceable = textMeasurable.measure(
            if (constraints.hasBoundedWidth) {
                loose.copy(maxWidth = (constraints.maxWidth - textX).coerceAtLeast(0))
            } else {
                loose
            }
        )
        val width = constraints.constrainWidth(textX + textPlaceable.width)
        val height = constraints.constrainHeight(maxOf(iconPlaceable?.height ?: 0, textPlaceable.height))
        layout(width, height) {
            iconPlaceable?.placeRelative(0, (height - iconPlaceable.height) / 2)
            textPlaceable.placeRelative(textX, (height - textPlaceable.height) / 2)
        }
    }
}
