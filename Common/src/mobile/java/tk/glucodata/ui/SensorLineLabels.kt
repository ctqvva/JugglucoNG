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
import tk.glucodata.SensorDisplayName
import tk.glucodata.SensorVisuals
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

internal data class SensorLabel(
    val point: ChartPointModel,
    val text: String,
    val start: Boolean,
    val accent: Color,
)

/** A style change shares a boundary point. Gaps and identity changes each start a new pair. */
internal fun sensorLabels(model: HistoryChartModel, liveIds: List<String> = emptyList()): List<SensorLabel> {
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
    val tails = model.series.mapNotNull { it.runs.lastOrNull()?.points?.lastOrNull() }.toSet()
    val identities = spans.mapNotNull { it.first.sensorId }.distinct().associateWith { id ->
        SensorDisplayName.stripManagedPrefix(id).ifBlank { id } to Color(SensorVisuals.colorArgb(id))
    }
    return buildList {
        for ((first, last) in spans) {
            val id = first.sensorId ?: continue
            if (!SensorIdentity.isUsableSensorId(id) || HistoryRepository.isImportedHistorySerial(id)) continue
            // The current reading is an open end, even when another live sensor
            // updates more frequently. A prior gap or a handoff still gets its marker.
            val open = last in tails && liveIds.any { it.isNotBlank() && SensorIdentity.matches(id, it) }
            val (label, accent) = identities.getValue(id)
            if (!open || first.timestamp != last.timestamp) add(SensorLabel(first, label, true, accent))
            if (!open && last.timestamp != first.timestamp) add(SensorLabel(last, label, false, accent))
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
    val h = paint.descent() - paint.ascent() + gap * 3
    // Give the two sides of the latest handoff first choice of space.
    for ((point, text, start, accent) in labels.asReversed()) {
        val x = timeX(point.timestamp)
        val y = valueY(point.value)
        if (x !in 0f..width || y !in 0f..height) continue
        val available = width - gap * 10
        if (available <= 0f) continue
        val name = if (paint.measureText(text) <= available) text else {
            val count = paint.breakText(text, true, available - paint.measureText("…"), null)
            if (count < 4) continue
            text.take(count / 2) + "…" + text.takeLast(count / 2)
        }
        val w = paint.measureText(name) + gap * 8
        if (w + gap * 2 >= width) continue
        val left = (if (start) x - gap * 3 else x - w + gap * 3).coerceIn(gap, width - gap - w)
        val above = y - gap * 5 - h
        val below = y + gap * 5
        val positions = if (start) listOf(above, below) else listOf(below, above)
        val bounds = positions.firstNotNullOfOrNull { top ->
            Rect(left, top, left + w, top + h).takeIf { rect ->
                rect.top >= gap && rect.bottom < height - gap && occupied.none { it.overlaps(rect) }
            }
        } ?: continue
        occupied.add(bounds.inflate(gap))
        val anchor = Offset(x, y)
        drawLine(foreground, anchor, Offset(x.coerceIn(left + h / 2, bounds.right - h / 2), bounds.center.y), 1.dp.toPx())
        drawCircle(foreground, gap, anchor)
        drawCircle(accent, gap * 0.65f, anchor)
        drawRoundRect(background, bounds.topLeft, bounds.size, CornerRadius(h / 2))
        val dotX = if (start) bounds.left + gap * 3 else bounds.right - gap * 3
        drawCircle(accent, gap, Offset(dotX, bounds.center.y))
        val textX = bounds.center.x + (if (start) 1.5f else -1.5f) * gap
        drawContext.canvas.nativeCanvas.drawText(name, textX, bounds.center.y - (paint.ascent() + paint.descent()) / 2, paint)
    }
}
