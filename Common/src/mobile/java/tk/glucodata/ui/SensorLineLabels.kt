package tk.glucodata.ui

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import tk.glucodata.SensorIdentity
import tk.glucodata.SensorDisplayName
import tk.glucodata.chart.ChartPointModel
import tk.glucodata.chart.ChartRun
import tk.glucodata.chart.HistoryChartModel
import tk.glucodata.data.HistoryRepository

internal data class SensorLabel(
    val point: ChartPointModel,
    val text: String,
    val start: Boolean,
)

/**
 * A sensor can supply both the merged line and a separate trace. The renderer cuts
 * duplicate edges out of the latter. Rejoin overlapping time spans for annotation
 * only, so neither the cut nor a change of stroke becomes a fake start or end.
 */
internal fun sensorLabels(model: HistoryChartModel, liveIds: List<String> = emptyList()): List<SensorLabel> {
    val runs = model.series.flatMap { it.runs }.filter { it.points.isNotEmpty() }
    val ids = SensorIdentity.distinctLogicalSensorIds(runs.map { it.points.first().sensorId }.distinct())
    val labels = mutableListOf<SensorLabel>()
    for (id in ids) {
        if (!SensorIdentity.isUsableSensorId(id) || HistoryRepository.isImportedHistorySerial(id)) continue
        val name = SensorDisplayName.stripManagedPrefix(id).ifBlank { id }
        val ordered = runs.filter { SensorIdentity.matches(it.points.first().sensorId, id) }
            .sortedBy { it.points.first().timestamp }
        var first = ordered.firstOrNull()?.points?.first() ?: continue
        var last = first
        fun finish(open: Boolean) {
            if (!open || first.timestamp != last.timestamp) labels.add(SensorLabel(first, name, true))
            if (!open && last.timestamp != first.timestamp) labels.add(SensorLabel(last, name, false))
        }
        for (run in ordered) {
            val start = run.points.first()
            if (start.timestamp > last.timestamp) {
                finish(open = false)
                first = start
            }
            if (run.points.last().timestamp > last.timestamp) last = run.points.last()
        }
        val live = liveIds.any { it.isNotBlank() && SensorIdentity.matches(id, it) }
        finish(open = live && model.series.any { series ->
            val tail = series.runs.lastOrNull()?.points?.lastOrNull()
            tail?.timestamp == last.timestamp && SensorIdentity.matches(tail.sensorId, id)
        })
    }
    return labels.sortedBy { it.point.timestamp }
}

internal data class SensorLabelKey(val owner: String?, val timestamp: Long, val start: Boolean)

internal data class PlacedSensorLabel(
    val label: SensorLabel,
    val anchor: Offset,
    val placement: JournalChipPlacement,
) {
    val key = label.key
}

private val SensorLabel.key get() = SensorLabelKey(point.sensorId, point.timestamp, start)

/** Clip each segment to the text's horizontal extent before comparing heights.
 * A steep slope just beside a name shouldn't displace it as the scale changes. */
private fun ChartRun.intersects(
    box: JournalChipBox,
    gap: Float,
    timeX: (Long) -> Float,
    valueY: (Float) -> Float,
): Boolean {
    val left = box.left - gap
    val right = box.right + gap
    val index = points.binarySearchBy(left) { timeX(it.timestamp) }
    val first = if (index >= 0) index else -index - 1
    for (i in first until points.size) {
        val x = timeX(points[i].timestamp)
        if (i == 0 && x > right) break
        val y = valueY(points[i].value)
        val previous = points[if (i == 0) 0 else i - 1]
        val x0 = timeX(previous.timestamp)
        val y0 = valueY(previous.value)
        val from = if (x0 < left && x > x0) y0 + (y - y0) * ((left - x0) / (x - x0)) else y0
        val to = if (x > right && x > x0) y0 + (y - y0) * ((right - x0) / (x - x0)) else y
        if (maxOf(from, to) >= box.top - gap && minOf(from, to) <= box.bottom + gap) return true
        if (x >= right) break
    }
    return false
}

internal fun placeSensorLabels(
    labels: List<SensorLabel>,
    model: HistoryChartModel,
    width: Float,
    height: Float,
    timeX: (Long) -> Float,
    valueY: (Float) -> Float,
    textWidth: (String) -> Float,
    textHeight: Float,
    gap: Float,
    previous: Map<SensorLabelKey, JournalChipSlot>,
    obstacles: List<JournalChipBox>,
): List<PlacedSensorLabel> {
    val minTop = gap
    val maxTop = (height - textHeight - gap).coerceAtLeast(minTop)
    val anchors = ArrayList<Offset>()
    val visible = ArrayList<SensorLabel>()
    val requests = ArrayList<JournalChipRequest>()
    for (label in labels) {
        val x = timeX(label.point.timestamp)
        if (x !in -width..width * 2f) continue
        val reach = textWidth(label.text) + gap * 7
        if (x !in -reach..width + reach) continue
        // Leave room on either side of the midpoint even at large font scales.
        // Keep both ends of a long serial so a padded suffix never stands alone.
        val available = width / 2 - gap * 4
        var name = label.text
        var count = name.length
        while (count > 2 && textWidth(name) > available) {
            count--
            name = label.text.take(count / 2) + "…" + label.text.takeLast(count - count / 2)
        }
        val y = valueY(label.point.value)
        val anchor = Offset(x, y.coerceIn(0f, height))
        anchors.add(anchor)
        visible.add(if (name == label.text) label else label.copy(text = name))
        val top = if (label.start) anchor.y - textHeight - 2 * gap else anchor.y + 2 * gap
        requests.add(JournalChipRequest(
            anchorX = x, baseTop = top.coerceIn(minTop, maxTop),
            width = textWidth(name), kind = label.key,
            // Keep nearby slots stable, but retry a long detour once the obstruction moves.
            previous = previous[label.key]?.takeIf { it.lift in -1..1 && it.nudge == 0 },
            initialSlot = if (label.start) null else JournalChipSlot(side = -1, lift = 0, nudge = 0),
        ))
    }
    if (requests.isEmpty()) return emptyList()
    val runs = buildList {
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
    val placements = JournalChipLayout.place(
        requests,
        JournalChipLayout.Spec(
            chipHeight = textHeight, sideOffset = gap * 3, rowStep = textHeight + gap,
            nudgeStep = gap * 2, gap = gap, minX = 0f, maxX = width, minTop = minTop, maxTop = maxTop,
            maxLift = 6, maxDrop = 6, maxNudge = 2,
        ),
        obstacles,
        intersectsTrace = { box, margin -> runs.any { it.intersects(box, margin, timeX, valueY) } },
    )
    return placements.mapIndexed { i, placement -> PlacedSensorLabel(visible[i], anchors[i], placement) }
}

@Composable
internal fun SensorLabelsOverlay(
    labels: List<SensorLabel>,
    model: HistoryChartModel,
    width: Float,
    height: Float,
    timeX: (Long) -> Float,
    valueY: (Float) -> Float,
    paint: Paint,
    foreground: Color,
    obstacles: List<JournalChipBox> = emptyList(),
) {
    val slots = remember { HashMap<SensorLabelKey, JournalChipSlot>() }
    val gap = with(LocalDensity.current) { 4.dp.toPx() }
    val placed = placeSensorLabels(
        labels, model, width, height, timeX, valueY, paint::measureText,
        paint.descent() - paint.ascent(), gap, slots, obstacles,
    )
    slots.clear()
    if (placed.isEmpty()) return
    val motions = placed.map { item ->
        val (label, anchor, placement) = item
        val slot = placement.slot
        slots[label.key] = slot
        key(label.key) {
            val target = Offset(placement.box.left, placement.box.top) - anchor
            val motion = remember { ChartLabelMotion(slot, target) }
            motion.moveTo(slot, target)
            LaunchedEffect(slot) { motion.settle() }
            motion
        }
    }
    Canvas(Modifier.fillMaxSize()) {
        clipRect(right = width, bottom = height) {
            placed.forEachIndexed { index, (label, anchor, placement) ->
                val position = anchor + motions[index].position
                val half = (placement.box.right - placement.box.left) / 2
                val center = position + Offset(half, (paint.descent() - paint.ascent()) / 2)
                // Mark the exact endpoint and leave a small gap only at the text.
                val edge = Offset(
                    anchor.x.coerceIn(position.x, position.x + 2 * half),
                    anchor.y.coerceIn(position.y, position.y + paint.descent() - paint.ascent()),
                )
                val delta = edge - anchor
                val distance = delta.getDistance()
                if (distance > gap) {
                    val inset = delta * (gap / distance)
                    drawLine(
                        color = foreground.copy(alpha = 0.65f),
                        start = anchor,
                        end = edge - inset,
                        strokeWidth = 1.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }
                drawCircle(foreground, radius = 1.75.dp.toPx(), center = anchor)
                drawContext.canvas.nativeCanvas.drawText(label.text, center.x, position.y - paint.ascent(), paint)
            }
        }
    }
}
