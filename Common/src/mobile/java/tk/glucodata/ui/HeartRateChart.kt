package tk.glucodata.ui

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
