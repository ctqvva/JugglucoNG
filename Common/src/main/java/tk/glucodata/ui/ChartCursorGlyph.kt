package tk.glucodata.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke

/** Sample the same vertical band gradient used for the measured trace. */
internal fun chartCursorTraceColor(stops: List<Pair<Float, Color>>, position: Float, fallback: Color): Color {
    if (!position.isFinite() || stops.isEmpty()) return fallback
    val p = position.coerceIn(0f, 1f)
    for (i in 1 until stops.size) {
        val (end, endColor) = stops[i]
        if (p < end) {
            val (start, startColor) = stops[i - 1]
            return lerp(startColor, endColor, (p - start) / (end - start))
        }
    }
    return stops.last().second
}

internal fun chartCursorFace(stroke: Color, surface: Color, band: Color): Color =
    band.compositeOver(stroke.compositeOver(surface))

/** Shared concentric cursor glyph; the opaque rim hides the grid and crosshair. */
internal fun DrawScope.drawChartCursorGlyph(center: Offset, radius: Float, face: Color, rim: Color, surface: Color) {
    val inset = lerp(face, surface, 0.25f)
    drawCircle(rim, radius, center)
    drawCircle(face, radius * 0.82f, center)
    drawCircle(inset, radius * 0.66f, center, style = Stroke(width = radius * 0.105f))
    drawCircle(surface, radius * 0.21f, center)
}
