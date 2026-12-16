package tk.glucodata.ui

import android.content.Context
import android.graphics.Paint
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import tk.glucodata.Applic
import tk.glucodata.SensorIdentity
import tk.glucodata.chart.ChartPointModel
import tk.glucodata.chart.HistoryChartModel
import tk.glucodata.data.HistoryRepository

internal object SensorLineLabels {
    private const val KEY = "sensor_line_labels"
    private val prefs by lazy { Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE) }
    private val state by lazy { mutableStateOf(prefs.getBoolean(KEY, true)) }
    val enabled get() = state.value

    fun set(enabled: Boolean) {
        prefs.edit().putBoolean(KEY, enabled).apply()
        state.value = enabled
    }
}

internal data class SensorLabel(val point: ChartPointModel, val text: String, val start: Boolean)

/** A style change shares a boundary point. Gaps and identity changes each start a new pair. */
internal fun sensorLabels(model: HistoryChartModel): List<SensorLabel> {
    val spans = mutableListOf<Pair<ChartPointModel, ChartPointModel>>()
    for (series in model.series) {
        var first: ChartPointModel? = null
        var last: ChartPointModel? = null
        for (run in series.runs) {
            val point = run.points.firstOrNull() ?: continue
            if (first != null && (last != point || !SensorIdentity.matches(first.sensorId, point.sensorId))) {
                spans.add(first to checkNotNull(last))
                first = null
            }
            if (first == null) first = point
            last = run.points.last()
        }
        if (first != null) spans.add(first to checkNotNull(last))
    }
    val ids = spans.mapNotNull { it.first.sensorId }.distinct()
    return buildList {
        for ((first, last) in spans) {
            val id = first.sensorId ?: continue
            if (!SensorIdentity.isUsableSensorId(id) || HistoryRepository.isImportedHistorySerial(id)) continue
            var length = 4
            while (length < id.length && ids.any { it != id && it.takeLast(length) == id.takeLast(length) }) length++
            val label = if (length < id.length) "…" + id.takeLast(length) else id
            add(SensorLabel(first, label, true))
            if (last.timestamp != first.timestamp) add(SensorLabel(last, label, false))
        }
    }
}

internal fun DrawScope.drawSensorLabels(
    labels: List<SensorLabel>,
    width: Float,
    height: Float,
    timeX: (Long) -> Float,
    valueY: (Float) -> Float,
    paint: Paint,
    background: Color,
    foreground: Color,
) {
    if (labels.isEmpty()) return
    val occupied = mutableListOf<Rect>()
    val gap = 4.dp.toPx()
    val h = paint.descent() - paint.ascent() + gap * 2
    for ((point, text, start) in labels) {
        val x = timeX(point.timestamp)
        val y = valueY(point.value)
        if (x !in 0f..width || y !in 0f..height) continue
        val w = paint.measureText(text) + gap * 3
        if (w + gap * 2 >= width) continue
        val left = (if (start) x - gap * 2 else x - w + gap * 2).coerceIn(gap, width - gap - w)
        val above = y - gap * 3 - h
        val below = y + gap * 3
        val bounds = listOf(above, below).map { Rect(left, it, left + w, it + h) }
            .firstOrNull { rect ->
                rect.top >= gap && rect.bottom < height - gap && occupied.none { it.overlaps(rect) }
            } ?: continue
        occupied.add(bounds.inflate(gap))
        val anchor = Offset(x, y)
        drawLine(foreground, anchor, Offset(x.coerceIn(left + gap, bounds.right - gap), bounds.center.y), 1.dp.toPx())
        drawCircle(background, 3.dp.toPx(), anchor)
        drawCircle(foreground, 2.dp.toPx(), anchor)
        drawRoundRect(background, bounds.topLeft, bounds.size, CornerRadius(h / 2))
        drawContext.canvas.nativeCanvas.drawText(text, bounds.center.x, bounds.top + gap - paint.ascent(), paint)
    }
}
