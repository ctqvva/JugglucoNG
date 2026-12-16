package tk.glucodata.ui.components

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import kotlinx.coroutines.delay
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.unit.dp
import tk.glucodata.logic.TrendEngine

/**
 * Incremented when a cached hero header scrolls back into view so entrance/attention
 * motions inside [TrendIndicator] and [tk.glucodata.ui.CustomCalendarIcon] replay
 * without forcing full header disposal and recomposition on scroll.
 */
val LocalHeroRevealGeneration = compositionLocalOf { 0 }

@Composable
fun TrendIndicator(
    trendResult: TrendEngine.TrendResult,
    modifier: Modifier = Modifier,
    color: Color = Color.Black,
    outlineColor: Color? = null,
    shadowColor: Color? = null
) {
    // "Optically Correct Arrow" Engine
    // 1. Visual: 90-degree Head, Round Caps/Joins, Optical Centering.
    // 2. Logic: shared TrendArrowAngle math — 45 deg per mg/dL/min, vertical
    // at +/-2 (classic CGM convention), flat below the Flat trend state so a
    // noise-level drift never tilts the arrow. Must match the notification.
    val targetRotation = tk.glucodata.TrendArrowAngle.rotationDegrees(trendResult.velocity)

    // Animate Rotation — read inside DrawScope so rotation animation never recomposes.
    val rotationState = animateFloatAsState(
        targetValue = targetRotation,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioLowBouncy,
            stiffness = Spring.StiffnessLow
        ),
        label = "TrendRotation"
    )
    val reusableArrowPath = remember { Path() }
    val reusableSecondPath = remember { Path() }
    val strokeCache = remember { TrendIndicatorStrokeCache() }

    // Dynamic Scale + "Active Reading" Pulse
    val speed = kotlin.math.abs(trendResult.velocity)
    val baseScale = 1.0f + (speed * 0.12f).coerceAtMost(0.5f)

    // Pulse Animation: Triggered when trendResult changes (New Reading) or hero scrolls back into view
    val revealGeneration = LocalHeroRevealGeneration.current
    val pulseAnim = remember { Animatable(1f) }
    LaunchedEffect(trendResult, revealGeneration) {
        // 1. Initial "Kick" (Immediate Visual Feedback)
        pulseAnim.snapTo(1.25f)
        pulseAnim.animateTo(
            targetValue = 1.0f,
            animationSpec = spring(dampingRatio = 0.5f, stiffness = Spring.StiffnessMedium)
        )

        // 2. Decaying "Heartbeat" (Lingering Resonance)
        // User Request: "Stick for some time", "Slower after a while", "Stop slowly"

        // Pulse 1: Medium Speed, Medium Amplitude
        delay(250)
        pulseAnim.animateTo(1.15f, tween(300, easing = FastOutSlowInEasing))
        pulseAnim.animateTo(1.0f, tween(300, easing = FastOutSlowInEasing))

        // Pulse 2: Slower, Smaller (Slowing down)
        delay(400)
        pulseAnim.animateTo(1.08f, tween(500, easing = LinearOutSlowInEasing))
        pulseAnim.animateTo(1.0f, tween(500, easing = LinearOutSlowInEasing))

        // Pulse 3: Very Slow, Almost Invisible (Stopping slowly)
        delay(600)
        pulseAnim.animateTo(1.03f, tween(800, easing = LinearOutSlowInEasing))
        pulseAnim.animateTo(1.0f, tween(800, easing = LinearOutSlowInEasing))
    }

    Canvas(modifier = modifier.size(24.dp)) {
        // Animation changes only the pixels; reading it in composition rebuilt
        // the indicator on every frame of its multi-second pulse.
        val totalScale = baseScale * pulseAnim.value
        val cx = size.width / 2
        val cy = size.height / 2

        // Specs (User Tuned)
        val showDouble = speed > 2.0f

        // Fast: -> > (Arrow + Gap + Head)
        // Normal: ->

        val strokeWidth = size.width * 0.12f // 12% (Bold)

        // Base dimensions
        val headSpan = size.width * 0.55f
        val headDepth = headSpan / 2
        val gap = headDepth * 0.5f // Gap between arrow tip and 2nd head

        // Calculate Total Length for Centering
        // Normal: Arrow Length ~ 0.6w
        // Fast: Shortened Arrow (~0.45w) + Gap + HeadDepth

        val arrowLenFactor = if (showDouble) 0.35f else 0.6f
        val arrowLen = size.width * arrowLenFactor * totalScale
        val totalVisualLen = if (showDouble) arrowLen + gap + headDepth else arrowLen

        rotate(rotationState.value, pivot = Offset(cx, cy)) {
            val arrStyle = strokeCache.arrowStroke(strokeWidth)
            val outlineStyle = if (outlineColor != null) {
                strokeCache.outlineStroke(strokeWidth)
            } else {
                null
            }

            // Centering Logic
            // We want the center of "totalVisualLen" to be at cx
            val startX = cx - totalVisualLen/2

            // 1. Draw Main Arrow (->)
            // Shaft Start to Arrow Tip
            val arrowTipX = startX + arrowLen
            val arrowWingX = arrowTipX - headDepth

            reusableArrowPath.rewind()
            reusableArrowPath.apply {
                // Shaft
                moveTo(startX, cy)
                lineTo(arrowTipX, cy)

                // Head 1
                moveTo(arrowWingX, cy - headSpan/2)
                lineTo(arrowTipX, cy)
                lineTo(arrowWingX, cy + headSpan/2)
            }
            if (outlineColor == null) {
                shadowColor?.let {
                    translate(top = strokeWidth * 0.38f) {
                        drawPath(path = reusableArrowPath, color = it.copy(alpha = it.alpha * 0.58f), style = arrStyle)
                    }
                }
            }
            if (outlineColor != null && outlineStyle != null) {
                drawPath(path = reusableArrowPath, color = outlineColor, style = outlineStyle)
            }
            drawPath(path = reusableArrowPath, color = color, style = arrStyle)

            if (showDouble) {
                // 2. Draw Second Head (>)
                // Positioned after Arrow Tip + Gap
                val secondTipX = arrowTipX + gap + headDepth
                val secondWingX = arrowTipX + gap

                reusableSecondPath.rewind()
                reusableSecondPath.apply {
                    moveTo(secondWingX, cy - headSpan/2)
                    lineTo(secondTipX, cy)
                    lineTo(secondWingX, cy + headSpan/2)
                }
                if (outlineColor == null) {
                    shadowColor?.let {
                        translate(top = strokeWidth * 0.38f) {
                            drawPath(path = reusableSecondPath, color = it.copy(alpha = it.alpha * 0.58f), style = arrStyle)
                        }
                    }
                }
                if (outlineColor != null && outlineStyle != null) {
                    drawPath(path = reusableSecondPath, color = outlineColor, style = outlineStyle)
                }
                drawPath(path = reusableSecondPath, color = color, style = arrStyle)
            }
        }
    }
}

private class TrendIndicatorStrokeCache {
    private var lastWidth = Float.NaN
    private var cachedArrow: Stroke? = null
    private var cachedOutline: Stroke? = null

    fun arrowStroke(width: Float): Stroke {
        if (width != lastWidth || cachedArrow == null) {
            lastWidth = width
            cachedArrow = Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round)
            cachedOutline = null
        }
        return cachedArrow!!
    }

    fun outlineStroke(width: Float): Stroke {
        if (width != lastWidth || cachedOutline == null) {
            arrowStroke(width)
            cachedOutline = Stroke(width = width * 1.35f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        }
        return cachedOutline!!
    }
}
