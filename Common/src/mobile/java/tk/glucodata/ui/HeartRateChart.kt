package tk.glucodata.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/**
 * Heart rate from Health Connect on the glucose chart. It is a separate layer with its
 * own fixed scale: it never takes part in the glucose Y range, and the app keeps no copy
 * of the data (docs/superpowers/specs/2026-12-13-health-connect-heart-rate-design.md).
 */
enum class HeartRateChartView(val storageValue: String) {
    OFF("off"),
    LINE("line"),
    STRIP("strip"),
    TOOLTIP("tooltip");

    companion object {
        /** A value this build does not know, or none, is Off. */
        fun fromStorage(value: String?): HeartRateChartView =
            entries.firstOrNull { it.storageValue == value } ?: OFF
    }
}

val HeartRateChartView.draws: Boolean
    get() = this == HeartRateChartView.LINE || this == HeartRateChartView.STRIP

val HeartRateChartView.showsTooltip: Boolean
    get() = this != HeartRateChartView.OFF

internal data class HeartRateBucket(val start: Long, val end: Long, val avg: Int, val min: Int, val max: Int)

/** A bucket without an average has no heart rate (no watch worn), so it is not drawn. */
internal fun heartRateBucket(start: Long, end: Long, avg: Long?, min: Long?, max: Long?): HeartRateBucket? {
    if (avg == null || end <= start) return null
    return HeartRateBucket(start, end, avg.toInt(), (min ?: avg).toInt(), (max ?: avg).toInt())
}

private const val HEART_RATE_MIN_BUCKET_MINUTES = 5L

/** The step days for the same window, with buckets of at least five minutes. */
internal fun heartRateDays(center: Long, duration: Long, now: Long = System.currentTimeMillis()): List<ActivityStepDay> =
    activityStepDays(center, duration, now).map {
        it.copy(bucketMinutes = maxOf(it.bucketMinutes, HEART_RATE_MIN_BUCKET_MINUTES))
    }

internal const val HEART_RATE_MIN_BPM = 40
internal const val HEART_RATE_MAX_BPM = 200

/** [HEART_RATE_MAX_BPM] is at [top], [HEART_RATE_MIN_BPM] at the bottom; values outside are clamped. */
internal fun heartRateY(bpm: Int, top: Float, height: Float): Float {
    val clamped = bpm.coerceIn(HEART_RATE_MIN_BPM, HEART_RATE_MAX_BPM)
    val fraction = (clamped - HEART_RATE_MIN_BPM).toFloat() / (HEART_RATE_MAX_BPM - HEART_RATE_MIN_BPM)
    return top + height * (1f - fraction)
}

/** Runs of buckets to draw as one line. A gap of more than two bucket lengths starts a new run. */
internal fun heartRateRuns(buckets: List<HeartRateBucket>): List<List<HeartRateBucket>> {
    val runs = mutableListOf<MutableList<HeartRateBucket>>()
    for (bucket in buckets.sortedBy { it.start }) {
        val run = runs.lastOrNull()
        val previous = run?.last()
        if (previous != null && bucket.start - previous.end <= 2 * (previous.end - previous.start)) {
            run += bucket
        } else {
            runs += mutableListOf(bucket)
        }
    }
    return runs
}

/** The bucket that contains [time], else the nearest one whose edge is within [reachMs]. */
internal fun heartRateAt(buckets: List<HeartRateBucket>, time: Long, reachMs: Long = 10 * 60_000L): HeartRateBucket? {
    buckets.firstOrNull { time >= it.start && time < it.end }?.let { return it }
    return buckets
        .map { it to minOf(abs(time - it.start), abs(time - it.end)) }
        .filter { it.second <= reachMs }
        .minByOrNull { it.second }
        ?.first
}

private const val HEART_RATE_STRIP_GAP_DP = 4f
private const val HEART_RATE_STRIP_HEIGHT_DP = 28f

/** The strip sits under the steps ribbon. Null when the chart is too short to hold it. */
internal fun heartRateStripBounds(chartHeightPx: Float, density: Float): ClosedFloatingPointRange<Float>? {
    val top = (activityRibbonBottom.value + HEART_RATE_STRIP_GAP_DP) * density
    val bottom = top + HEART_RATE_STRIP_HEIGHT_DP * density
    return if (bottom > chartHeightPx) null else top..bottom
}

/** Average, minimum and maximum at [time] for the chart tooltip, or null when none is near. */
internal fun heartRateTooltipValues(buckets: List<HeartRateBucket>, time: Long): Triple<Int, Int, Int>? =
    heartRateAt(buckets, time)?.let { Triple(it.avg, it.min, it.max) }

/**
 * A faint minimum-to-maximum band with the average as a thin line over it, on the fixed
 * 40-200 bpm scale between [top] and [top] + [height]. Drawn before the glucose line, so
 * glucose stays on top.
 */
internal fun DrawScope.drawHeartRate(
    runs: List<List<HeartRateBucket>>,
    top: Float,
    height: Float,
    viewportStart: Long,
    viewportEnd: Long,
    dataWidth: Float,
    color: Color,
    timeToX: (Long) -> Float,
    dashed: Boolean = false,
    reusableBandPath: Path = Path(),
    reusableLinePath: Path = Path(),
) {
    if (height <= 0f || runs.isEmpty()) return
    val band = reusableBandPath
    val line = reusableLinePath
    // Across the glucose plot the average is dashed, so it never reads as a glucose trace.
    val stroke = Stroke(
        width = 1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round,
        pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())) else null,
    )
    clipRect(right = dataWidth, top = top, bottom = top + height) {
        for (run in runs) {
            if (run.last().end <= viewportStart || run.first().start >= viewportEnd) continue
            if (run.size == 1) {
                // An isolated reading keeps its range and the dashes, like a run does.
                val only = run.first()
                val left = timeToX(only.start)
                val right = timeToX(only.end)
                band.rewind()
                band.moveTo(left, heartRateY(only.max, top, height))
                band.lineTo(right, heartRateY(only.max, top, height))
                band.lineTo(right, heartRateY(only.min, top, height))
                band.lineTo(left, heartRateY(only.min, top, height))
                band.close()
                drawPath(band, color.copy(alpha = 0.14f))
                val y = heartRateY(only.avg, top, height)
                drawLine(
                    color.copy(alpha = 0.7f), Offset(left, y), Offset(right, y),
                    stroke.width, StrokeCap.Round, pathEffect = stroke.pathEffect,
                )
                continue
            }
            fun x(bucket: HeartRateBucket) = timeToX(bucket.start + (bucket.end - bucket.start) / 2)
            band.rewind()
            run.forEachIndexed { index, bucket ->
                val y = heartRateY(bucket.max, top, height)
                if (index == 0) band.moveTo(x(bucket), y) else band.lineTo(x(bucket), y)
            }
            for (bucket in run.asReversed()) band.lineTo(x(bucket), heartRateY(bucket.min, top, height))
            band.close()
            drawPath(band, color.copy(alpha = 0.14f))
            line.rewind()
            run.forEachIndexed { index, bucket ->
                val y = heartRateY(bucket.avg, top, height)
                if (index == 0) line.moveTo(x(bucket), y) else line.lineTo(x(bucket), y)
            }
            drawPath(line, color.copy(alpha = 0.7f), style = stroke)
        }
    }
}

// Samsung Health can write heart rate hours late, so the newest value shows with its age
// rather than disappearing after a few minutes; after a day it is no longer "current".
private const val CURRENT_HEART_RATE_MAX_AGE_MS = 24 * 60 * 60_000L
private const val HEART_RATE_FRESH_MS = 15 * 60_000L

/**
 * One measured heart rate and the time it was measured. The header uses this, not a bucket:
 * a bucket's end is the end of its time slice, and its average changes with the zoom.
 */
internal data class HeartRateSample(val time: Long, val bpm: Int)

internal fun newestHeartRateSample(samples: List<HeartRateSample>): HeartRateSample? = samples.maxByOrNull { it.time }

/** The newest sample, if it was measured at most a day before [now]. */
internal fun currentHeartRate(sample: HeartRateSample?, now: Long): HeartRateSample? =
    sample?.takeIf { now - it.time <= CURRENT_HEART_RATE_MAX_AGE_MS }

/** A value older than fifteen minutes shows its age, so a late sync never looks current. */
internal fun heartRateShowsAge(sample: HeartRateSample, now: Long): Boolean = now - sample.time > HEART_RATE_FRESH_MS

/** Nearest resting heart rate sample within [reachMs] of [time], or null when none is near. */
internal fun restingHeartRateAt(
    samples: List<HeartRateSample>,
    time: Long,
    reachMs: Long = 15 * 60_000L,
): HeartRateSample? = samples
    .asSequence()
    .map { it to abs(it.time - time) }
    .filter { (_, delta) -> delta <= reachMs }
    .minByOrNull { (_, delta) -> delta }
    ?.first

/** Nearest visible resting heart rate marker within [hitRadiusPx] of a chart tap, or null. */
internal fun findTappedRestingHeartRate(
    samples: List<HeartRateSample>,
    tapX: Float,
    tapY: Float,
    top: Float,
    height: Float,
    viewportStart: Long,
    viewportEnd: Long,
    hitRadiusPx: Float,
    timeToX: (Long) -> Float,
): HeartRateSample? {
    if (height <= 0f || samples.isEmpty() || hitRadiusPx <= 0f) return null
    var best: HeartRateSample? = null
    var bestDistSq = hitRadiusPx * hitRadiusPx
    for (sample in samples) {
        if (sample.time < viewportStart || sample.time > viewportEnd) continue
        val dx = timeToX(sample.time) - tapX
        val dy = heartRateY(sample.bpm, top, height) - tapY
        val distSq = dx * dx + dy * dy
        if (distSq <= bestDistSq) {
            bestDistSq = distSq
            best = sample
        }
    }
    return best
}

/**
 * Draws standalone [RestingHeartRateRecord] points as isolated hollow diamonds on the fixed
 * 40-200 bpm scale. Never connects consecutive points into a continuous trace.
 */
internal fun DrawScope.drawRestingHeartRateMarkers(
    samples: List<HeartRateSample>,
    top: Float,
    height: Float,
    viewportStart: Long,
    viewportEnd: Long,
    dataWidth: Float,
    color: Color,
    timeToX: (Long) -> Float,
    reusableDiamondPath: Path = Path(),
    selectedSample: HeartRateSample? = null,
) {
    if (height <= 0f || samples.isEmpty()) return
    val baseRadius = 4.dp.toPx()
    val selectedRadius = 6.dp.toPx()
    val stroke = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val selectedStroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val dotRadius = 1.5.dp.toPx()
    clipRect(right = dataWidth, top = top, bottom = top + height) {
        for (sample in samples) {
            if (sample.time < viewportStart || sample.time > viewportEnd) continue
            val isSelected = sample == selectedSample
            val radius = if (isSelected) selectedRadius else baseRadius
            val x = timeToX(sample.time)
            val y = heartRateY(sample.bpm, top, height)
            reusableDiamondPath.rewind()
            reusableDiamondPath.moveTo(x, y - radius)
            reusableDiamondPath.lineTo(x + radius, y)
            reusableDiamondPath.lineTo(x, y + radius)
            reusableDiamondPath.lineTo(x - radius, y)
            reusableDiamondPath.close()
            if (isSelected) {
                drawPath(reusableDiamondPath, color.copy(alpha = 0.22f))
            }
            drawPath(reusableDiamondPath, color.copy(alpha = if (isSelected) 1f else 0.85f), style = if (isSelected) selectedStroke else stroke)
            drawCircle(color.copy(alpha = if (isSelected) 1f else 0.85f), radius = dotRadius, center = Offset(x, y))
        }
    }
}
