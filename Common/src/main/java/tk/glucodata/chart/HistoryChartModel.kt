package tk.glucodata.chart

/**
 * The resolved chart: what to draw, already decided.
 *
 * Every renderer of glucose history — the dashboard, the notification, the
 * widget, the watch — consumes this and paints it. None of them resolves a
 * value or decides who the main sensor is. That resolution is not something a
 * renderer can safely reproduce from whatever repository state exists at the
 * time it happens to paint: a recorded value has to win over today's
 * calibration, the main sensor at a minute is a fact the record holds, and
 * both were repeatedly got wrong when each surface approximated them on its
 * own. Deciding once, here, is what makes the surfaces agree.
 *
 * Values are in the display unit the model was built for.
 */
enum class ChartLook {
    /** Drawn as the main line: full weight, range-coloured where the chart tints. */
    MAIN,
    /** Drawn as a secondary line: the sensor's identity colour, thinner, faded. */
    SECONDARY,
}

data class ChartPointModel @JvmOverloads constructor(
    val timestamp: Long,
    val value: Float,
    /** The reading's owner; a merged primary series can contain several sensors. */
    val sensorId: String? = null,
    /** A shared boundary point retains its own look in both adjacent runs. */
    val look: ChartLook = ChartLook.MAIN,
    /** Bounds already displaced to this lane's resolved value, in display units. */
    val uncertainty: tk.glucodata.GlucoseUncertainty? = null,
    /** Drawn from the record rather than resolved live. */
    val fromRecord: Boolean = false,
)

/**
 * A stretch of one series drawn with one look. Consecutive runs of a series
 * share their boundary point, so a change of look is a change of stroke on a
 * continuous line rather than a break in it.
 */
data class ChartRun(
    val look: ChartLook,
    val points: List<ChartPointModel>,
)

enum class ChartLaneKind {
    RAW,
    AUTO,
    /**
     * What the current lane and calibration would make of a series where that
     * differs from the main line. The main line does not move under a
     * calibration edit — it draws the recorded value — which makes a
     * calibration entered against a past fingerstick invisible, and seeing
     * what it does to the curve is the whole reason for entering one there.
     * So the projection is its own faint lane beside the record, present only
     * on recorded stretches where the curves diverge, including their crossings.
     */
    CALIBRATION_PREVIEW,
}

/**
 * A lane drawn thin beside the main line: the other signal in a dual-lane
 * view mode, the uncalibrated source behind a calibrated main line, or the
 * calibration preview. Never the main line itself — the builder leaves that
 * out so a renderer cannot draw it twice.
 */
data class ChartLane(
    val kind: ChartLaneKind,
    val runs: List<ChartRun>,
)

data class ChartSeriesModel(
    val sensorId: String,
    /** Whether this is the currently selected primary sensor's series. */
    val isPrimary: Boolean,
    val viewMode: Int,
    val colorArgb: Int,
    val runs: List<ChartRun>,
    /** Lanes drawn thin beside this series' main run: the other signal in a dual mode, a source lane, a preview. */
    val secondaryLanes: List<ChartLane> = emptyList(),
) {
    val isEmpty: Boolean get() = runs.all { it.points.isEmpty() }

    /** The main-line value at a timestamp, for lookups that are not drawing. */
    private val valueByTimestamp: Map<Long, Float> by lazy(LazyThreadSafetyMode.NONE) {
        HashMap<Long, Float>().also { map ->
            runs.forEach { run -> run.points.forEach { p -> map.putIfAbsent(p.timestamp, p.value) } }
        }
    }

    fun valueAt(timestamp: Long): Float? = valueByTimestamp[timestamp]

    /**
     * Where this series' line passes at [timestamp], for pinning a mark onto the drawn
     * curve: interpolated between the points either side when both are within
     * [maxGapMillis], else the nearer one within it, else null. Unlike [valueAt] it does
     * not need a reading in that very minute, so a 5-minute sensor still has a value
     * between its readings.
     */
    fun lineValueNear(timestamp: Long, maxGapMillis: Long): Float? {
        var best: Float? = null
        var bestDistance = Long.MAX_VALUE
        for (run in runs) {
            val points = run.points
            if (points.isEmpty()) continue
            val insertion = firstIndexAtOrAfter(points, timestamp)
            if (insertion < points.size && points[insertion].timestamp == timestamp) {
                val value = points[insertion].value
                if (value.isFinite()) return value
                continue
            }
            val before = points.getOrNull(insertion - 1)?.takeIf { timestamp - it.timestamp <= maxGapMillis && it.value.isFinite() }
            val after = points.getOrNull(insertion)?.takeIf { it.timestamp - timestamp <= maxGapMillis && it.value.isFinite() }
            if (before != null && after != null) {
                val fraction = (timestamp - before.timestamp).toFloat() / (after.timestamp - before.timestamp)
                return before.value + (after.value - before.value) * fraction
            }
            val near = before ?: after ?: continue
            val distance = kotlin.math.abs(near.timestamp - timestamp)
            if (distance < bestDistance) {
                bestDistance = distance
                best = near.value
            }
        }
        return best
    }

    /** Only the Auto lane owns sensor uncertainty. Never borrow an older interval. */
    fun uncertaintyAt(timestamp: Long, isRawLane: Boolean, sourceLane: Boolean): tk.glucodata.GlucoseUncertainty? {
        if (isRawLane) return null
        val selected = if (sourceLane) secondaryLanes.firstOrNull { it.kind == ChartLaneKind.AUTO }?.runs ?: return null else runs
        return nearestInMinute(selected, timestamp)?.uncertainty?.takeIf { it.isUsable }
    }

    /**
     * Builds the lookup now, on the caller's thread. The first [valueAt] used
     * to build it — an entry per point of the whole timeline — wherever it
     * happened to be asked, which was the draw. A builder that resolves the
     * model on a worker thread calls this before handing the model over.
     */
    fun prepareLookups() {
        valueByTimestamp
    }

    /**
     * What this series paints in the minute holding [timestamp]: its line's
     * point and each drawn thin lane's, the one nearest [timestamp] inside the
     * minute. A cursor dot or tooltip row taken from anywhere else — the
     * sensor's own point, before calibration, smoothing or a record — sits on
     * a line nobody drew. The calibration preview is left out: it is a faint
     * projection, not a line the cursor marks.
     */
    fun cursorAt(timestamp: Long): ChartCursor? {
        val line = nearestInMinute(runs, timestamp)
        val lanes = ArrayList<ChartLaneValue>(secondaryLanes.size)
        for (lane in secondaryLanes) {
            if (lane.kind == ChartLaneKind.CALIBRATION_PREVIEW) continue
            val point = nearestInMinute(lane.runs, timestamp) ?: continue
            lanes.add(ChartLaneValue(lane.kind, point.value))
        }
        if (line == null && lanes.isEmpty()) return null
        return ChartCursor(line, lanes)
    }

    private fun nearestInMinute(runs: List<ChartRun>, timestamp: Long): ChartPointModel? {
        var best: ChartPointModel? = null
        val minuteStart = MainSensorOwnership.minuteOf(timestamp)
        val minuteEnd = minuteStart + MainSensorOwnership.MINUTE_MS
        for (run in runs) {
            val pts = run.points
            if (pts.isEmpty()) continue
            if (pts[pts.size - 1].timestamp < minuteStart || pts[0].timestamp >= minuteEnd) continue
            val insertion = firstIndexAtOrAfter(pts, timestamp)
            if (insertion < pts.size && pts[insertion].timestamp == timestamp) {
                return pts[insertion]
            }
            val before = if (insertion > 0 && pts[insertion - 1].timestamp >= minuteStart) pts[insertion - 1] else null
            val after = if (insertion < pts.size && pts[insertion].timestamp < minuteEnd) pts[insertion] else null
            val candidate = when {
                before == null -> after
                after == null -> before
                closer(after.timestamp, before.timestamp, timestamp) -> after
                else -> before
            } ?: continue
            if (best == null || closer(candidate.timestamp, best.timestamp, timestamp)) best = candidate
        }
        return best
    }
}

private fun firstIndexAtOrAfter(points: List<ChartPointModel>, timestamp: Long): Int {
    var low = 0
    var high = points.size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (points[mid].timestamp < timestamp) low = mid + 1 else high = mid
    }
    return low
}

private fun firstIndexAfter(points: List<ChartPointModel>, timestamp: Long): Int {
    var low = 0
    var high = points.size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (points[mid].timestamp <= timestamp) low = mid + 1 else high = mid
    }
    return low
}

/**
 * The element of [sorted] (ascending by [timestampOf]) nearest [timestamp]
 * inside the minute holding it; the later one on a tie. The one matching rule
 * the cursor dots and the tooltip rows share, so they cannot pick different
 * readings for one minute.
 */
fun <T> nearestInMinuteOf(sorted: List<T>, timestamp: Long, timestampOf: (T) -> Long): T? {
    if (sorted.isEmpty()) return null
    val minuteStart = MainSensorOwnership.minuteOf(timestamp)
    val minuteEnd = minuteStart + MainSensorOwnership.MINUTE_MS
    val insertion = sorted.binarySearchBy(timestamp, selector = timestampOf).let { if (it >= 0) return sorted[it] else -it - 1 }
    val before = sorted.getOrNull(insertion - 1)?.takeIf { timestampOf(it) >= minuteStart }
    val after = sorted.getOrNull(insertion)?.takeIf { timestampOf(it) < minuteEnd }
    return when {
        before == null -> after
        after == null -> before
        closer(timestampOf(after), timestampOf(before), timestamp) -> after
        else -> before
    }
}

/** Whether [a] is nearer [target] than [b], the later one winning a tie. */
private fun closer(a: Long, b: Long, target: Long): Boolean {
    val da = kotlin.math.abs(a - target)
    val db = kotlin.math.abs(b - target)
    return da < db || (da == db && a > b)
}

/** A thin lane's value under the cursor. */
data class ChartLaneValue(val kind: ChartLaneKind, val value: Float)

/**
 * One series under the cursor. [line] is the point of the series' own line —
 * main or secondary look, as ownership drew it — if it drew one there.
 */
data class ChartCursor(
    val line: ChartPointModel?,
    val lanes: List<ChartLaneValue>,
)

data class HistoryChartModel(
    val series: List<ChartSeriesModel>,
) {
    val primary: ChartSeriesModel? = series.firstOrNull { it.isPrimary }
    val peers: List<ChartSeriesModel> = series.filter { !it.isPrimary }

    /** Includes every painted lane, so a preview or calibrated peer cannot be clipped. */
    fun visibleValueRange(startTime: Long, endTime: Long, includeUncertainty: Boolean = false): Pair<Float?, Float?> {
        var low = Float.POSITIVE_INFINITY
        var high = Float.NEGATIVE_INFINITY
        fun scanRun(run: ChartRun) {
            val pts = run.points
            val size = pts.size
            if (size == 0) return
            if (pts[size - 1].timestamp < startTime || pts[0].timestamp > endTime) return
            val from = firstIndexAtOrAfter(pts, startTime)
            val to = firstIndexAfter(pts, endTime)
            for (i in from until to) {
                val p = pts[i]
                val value = p.value
                if (value.isFinite() && value > 0.1f) {
                    if (value < low) low = value
                    if (value > high) high = value
                    if (includeUncertainty) {
                        val u = p.uncertainty
                        if (u != null && u.isUsable) {
                            if (u.lower < low) low = u.lower
                            if (u.upper > high) high = u.upper
                        }
                    }
                }
            }
        }
        for (i in series.indices) {
            val s = series[i]
            val runs = s.runs
            for (r in runs.indices) scanRun(runs[r])
            val lanes = s.secondaryLanes
            for (l in lanes.indices) {
                val laneRuns = lanes[l].runs
                for (r in laneRuns.indices) scanRun(laneRuns[r])
            }
        }
        return low.takeIf { it.isFinite() } to high.takeIf { it.isFinite() }
    }

    /**
     * Main points actually inside the viewport, excluding borrowed stroke
     * boundaries, and those drawn from the record.
     *
     * A record is not something presented: its minute already holds that value,
     * so recording it again can do nothing — unless the record has just been
     * released and the points are older than the release, when it would write
     * the released value straight back.
     */
    fun presentedMainValues(startTime: Long, endTime: Long): List<PresentedChartValue> {
        val values = LinkedHashMap<Long, PresentedChartValue>()
        for (s in series) for (run in s.runs) {
            if (run.look != ChartLook.MAIN) continue
            val pts = run.points
            if (pts.isEmpty() || pts[pts.size - 1].timestamp < startTime || pts[0].timestamp > endTime) continue
            val from = firstIndexAtOrAfter(pts, startTime)
            val to = firstIndexAfter(pts, endTime)
            for (i in from until to) {
                val p = pts[i]
                if (p.look != ChartLook.MAIN || p.fromRecord) continue
                val minute = MainSensorOwnership.minuteOf(p.timestamp)
                // A sealed point may start this visible stroke. Carry only its
                // minute, never its glucose. Exclude off-screen and borrowed
                // boundaries, even when they are in the same list of points.
                val previous = if (i > from && pts[i - 1].look == ChartLook.MAIN) {
                    MainSensorOwnership.minuteOf(pts[i - 1].timestamp)
                } else null
                values.putIfAbsent(minute, PresentedChartValue(
                    minute, p.value, p.sensorId ?: s.sensorId, s.viewMode, previous,
                ))
            }
        }
        return values.values.toList()
    }

    companion object {
        val EMPTY = HistoryChartModel(emptyList())
    }
}

data class PresentedChartValue(
    val minuteMs: Long,
    val value: Float,
    val sensorId: String,
    val viewMode: Int,
    val previousMainMinuteMs: Long? = null,
)
