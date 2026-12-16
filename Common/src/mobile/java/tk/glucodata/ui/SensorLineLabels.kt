package tk.glucodata.ui

import android.content.Context
import android.graphics.Paint
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import tk.glucodata.Applic
import tk.glucodata.SensorIdentity
import tk.glucodata.SensorDisplayName
import tk.glucodata.chart.ChartPointModel
import tk.glucodata.chart.ChartRun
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
        SensorDisplayName.stripManagedPrefix(id).ifBlank { id }
    }
    return buildList {
        for ((first, last) in spans) {
            val id = first.sensorId ?: continue
            if (!SensorIdentity.isUsableSensorId(id) || HistoryRepository.isImportedHistorySerial(id)) continue
            // The current reading is an open end, even when another live sensor
            // updates more frequently. A prior gap or a handoff still gets its marker.
            val open = last in tails && liveIds.any { it.isNotBlank() && SensorIdentity.matches(id, it) }
            val label = identities.getValue(id)
            if (!open || first.timestamp != last.timestamp) add(SensorLabel(first, label, true))
            if (!open && last.timestamp != first.timestamp) add(SensorLabel(last, label, false))
        }
    }
}

internal fun DrawScope.drawSensorLabels(
    labels: List<SensorLabel>,
    model: HistoryChartModel,
    width: Float,
    height: Float,
    timeX: (Long) -> Float,
    valueY: (Float) -> Float,
    paint: Paint,
    foreground: Color,
) {
    if (labels.isEmpty()) return
    val occupied = mutableListOf<Rect>()
    val gap = 4.dp.toPx()
    val h = paint.descent() - paint.ascent()
    // Check only the strokes under a candidate label, including segments whose
    // endpoints are both outside its bounds. Most viewports have no labels at all.
    val visibleRuns by lazy(LazyThreadSafetyMode.NONE) {
        buildList {
            fun include(run: ChartRun) {
                val points = run.points
                if (points.isNotEmpty() && timeX(points.last().timestamp) >= 0f &&
                    timeX(points.first().timestamp) <= width) add(run)
            }
            for (series in model.series) {
                series.runs.forEach(::include)
                series.secondaryLanes.forEach { it.runs.forEach(::include) }
            }
        }
    }
    fun crossesTrace(rect: Rect): Boolean = visibleRuns.any { run ->
        val points = run.points
        val index = points.binarySearchBy(rect.left) { timeX(it.timestamp) }
        val first = if (index >= 0) index else -index - 1
        for (i in first until points.size) {
            val x = timeX(points[i].timestamp)
            val y = valueY(points[i].value)
            if (i == 0 && x > rect.right) break
            val previousY = if (i == 0) y else valueY(points[i - 1].value)
            if (maxOf(previousY, y) >= rect.top && minOf(previousY, y) <= rect.bottom) return@any true
            if (x >= rect.right) break
        }
        false
    }
    // Give the two sides of the latest handoff first choice of space.
    for ((point, text, start) in labels.asReversed()) {
        val x = timeX(point.timestamp)
        val y = valueY(point.value)
        if (x !in 0f..width || y !in 0f..height) continue
        val available = width - gap * 2
        if (available <= 0f) continue
        val name = if (paint.measureText(text) <= available) text else {
            val count = paint.breakText(text, true, available - paint.measureText("…"), null)
            if (count < 4) continue
            text.take(count / 2) + "…" + text.takeLast(count / 2)
        }
        val w = paint.measureText(name)
        if (w + gap * 2 >= width) continue
        val left = (if (start) x - gap else x - w + gap).coerceIn(gap, width - gap - w)
        val preferred = if (start) -1 else 1
        val bounds = listOf(4, -4, 6, -6, 8, -8).firstNotNullOfOrNull { offset ->
            val edge = y + preferred * offset * gap
            val top = if (edge < y) edge - h else edge
            Rect(left, top, left + w, top + h).takeIf { rect ->
                rect.top >= gap && rect.bottom < height - gap &&
                    occupied.none { it.overlaps(rect) } && !crossesTrace(rect.inflate(gap))
            }
        } ?: continue
        occupied.add(bounds.inflate(gap))
        val above = bounds.top < y
        drawLine(
            foreground.copy(alpha = 0.65f),
            Offset(x, y + if (above) -gap / 2 else gap / 2),
            Offset(x, if (above) bounds.bottom + gap else bounds.top - gap),
            strokeWidth = 1.dp.toPx(),
        )
        drawContext.canvas.nativeCanvas.drawText(name, bounds.center.x, bounds.top - paint.ascent(), paint)
    }
}
