package tk.glucodata.ui.util

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance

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
): Color {
    if (contrastRatio(this, background) >= minRatio) return this
    if (contrastRatio(alternative, background) >= minRatio) return alternative
    return if (contrastRatio(Color.Black, background) >= contrastRatio(Color.White, background)) {
        Color.Black
    } else {
        Color.White
    }
}
