package tk.glucodata.ui.util

import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance

// Dashboard's deliberately muted secondary readouts and metric tones use this
// visual floor, not the normal-text WCAG AA target. Keep the existing aesthetic
// unless a color becomes difficult to distinguish from its own surface.
internal const val DashboardMutedContrastFloor = 3f

/** WCAG contrast against an opaque, already-composited container. */
internal fun contrastRatio(foreground: Color, background: Color): Float {
    val a = foreground.compositeOver(background).luminance()
    val b = background.luminance()
    return (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
}

/**
 * Retain the original color whenever it is readable (including its alpha).
 * For custom containers only: try the matching theme foreground before falling
 * back to a neutral endpoint. Do not change the underlying dynamic color scheme.
 */
internal fun Color.readableOn(
    background: Color,
    alternative: Color,
    minRatio: Float = 4.5f,
    otherBackground: Color = background,
): Color {
    fun ratio(color: Color) = minOf(contrastRatio(color, background), contrastRatio(color, otherBackground))
    if (ratio(this) >= minRatio) return this
    if (ratio(alternative) >= minRatio) return alternative
    return if (ratio(Color.Black) >= ratio(Color.White)) {
        Color.Black
    } else {
        Color.White
    }
}

/** Correct only the rendered tone; retain the semantic palette and identity hue.
 * An already readable color (including alpha) is returned unchanged. */
internal fun Color.semanticReadableOn(
    background: Color,
    minRatio: Float = 4.5f,
    otherBackground: Color = background,
): Color {
    fun ratio(color: Color) = minOf(contrastRatio(color, background), contrastRatio(color, otherBackground))
    if (ratio(this) >= minRatio) return this
    val opaque = copy(alpha = 1f)
    if (ratio(opaque) >= minRatio) {
        // Preserve the original hue and the most transparency that still passes.
        var low = alpha
        var high = 1f
        repeat(12) {
            val mid = (low + high) / 2f
            if (ratio(copy(alpha = mid)) >= minRatio) high = mid else low = mid
        }
        return copy(alpha = high)
    }
    val endpoint = if (ratio(Color.Black) >= ratio(Color.White)) Color.Black else Color.White
    var low = 0f
    var high = 1f
    repeat(12) {
        val mid = (low + high) / 2f
        if (ratio(lerp(opaque, endpoint, mid)) >= minRatio) high = mid else low = mid
    }
    return lerp(opaque, endpoint, high)
}

/** A lifetime meter may run under a label. Reduce only its wash when necessary;
 * keep its hue, extent and animation. The foreground must already pass on the base. */
internal fun Color.keepOverlayReadable(background: Color, foreground: Color): Color {
    if (contrastRatio(foreground, compositeOver(background)) >= 4.5f) return this
    var low = 0f
    var high = alpha
    repeat(12) {
        val mid = (low + high) / 2f
        if (contrastRatio(foreground, copy(alpha = mid).compositeOver(background)) >= 4.5f) {
            low = mid
        } else {
            high = mid
        }
    }
    return copy(alpha = low)
}
