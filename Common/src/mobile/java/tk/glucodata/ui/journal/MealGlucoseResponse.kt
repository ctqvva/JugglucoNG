package tk.glucodata.ui.journal

import tk.glucodata.ui.GlucosePoint
import tk.glucodata.ui.viewmodel.JournalGlucoseAnchors
import kotlin.math.abs

/**
 * What happened to glucose after one meal, derived from the merged timeline
 * the journal and the main chart already draw — nothing is stored for it, so
 * meals logged before this screen existed get a response too, and a later
 * backfill or calibration moves these numbers exactly as it moves the chart.
 *
 * Values are in display units: the caller hands over points already converted
 * by the same merged-window flow the chart reads.
 */
internal data class MealGlucoseResponse(
    /** Nearest reading to the meal time within [MealGlucoseResponses.WINDOW_MS]. */
    val before: GlucosePoint?,
    /** Nearest reading to meal + 2 h within the same window. */
    val afterTwoHours: GlucosePoint?,
    /** [afterTwoHours] minus [before], or null when either is missing. Never invented. */
    val difference: Float?,
    /** Highest reading in 0–3 h after the meal, with its own timestamp. */
    val peak: GlucosePoint?,
    /** Readings inside 0–3 h after the meal, ascending; gaps stay gaps. */
    val chartPoints: List<GlucosePoint>,
    val state: State,
) {
    enum class State {
        /** 3 h have passed and both anchor readings exist. */
        COMPLETE,

        /** Both anchors exist but 3 h have not passed; the peak can still grow. */
        COLLECTING,

        /** Meal + 2 h has not been reached yet; there is no response to show. */
        NOT_ENOUGH_DATA,

        /** Enough time has passed but an anchor reading is missing in its window. */
        MISSING_VALUE,
    }
}

internal object MealGlucoseResponses {
    /** How far from the anchor moment a reading may sit and still count as that moment's value. */
    const val WINDOW_MS = JournalGlucoseAnchors.MAX_ANCHOR_DISTANCE_MS
    const val TWO_HOURS_MS = 2L * 60L * 60L * 1000L
    const val THREE_HOURS_MS = 3L * 60L * 60L * 1000L

    /** The stretch of merged timeline a meal detail needs loaded. */
    fun loadWindow(mealTimestamp: Long): LongRange =
        (mealTimestamp - WINDOW_MS)..(mealTimestamp + THREE_HOURS_MS + WINDOW_MS)

    /**
     * [points] is the merged timeline around the meal, ascending, in display
     * units. [nowMs] decides which state the response is in; a meal logged in
     * the future is simply not enough data.
     */
    fun compute(points: List<GlucosePoint>, mealTimestamp: Long, nowMs: Long): MealGlucoseResponse {
        val sorted = points
            .filter { it.value.isFinite() && it.value > 0f }
            .sortedBy { it.timestamp }
        val before = nearestWithin(sorted, mealTimestamp)
        val twoHourMark = mealTimestamp + TWO_HOURS_MS
        val after = if (nowMs >= twoHourMark - WINDOW_MS) {
            // A reading up to the window before the mark can already be the
            // +2 h value; one from the future of "now" cannot exist in the
            // store, but a clock change must not let it count early either.
            nearestWithin(sorted.filter { it.timestamp <= nowMs }, twoHourMark)
        } else {
            null
        }
        val chartEnd = minOf(mealTimestamp + THREE_HOURS_MS, nowMs)
        val chartPoints = sorted.filter { it.timestamp in mealTimestamp..chartEnd }
        val peak = chartPoints.maxByOrNull { it.value }
        val state = when {
            nowMs < twoHourMark - WINDOW_MS -> MealGlucoseResponse.State.NOT_ENOUGH_DATA
            before == null || after == null -> MealGlucoseResponse.State.MISSING_VALUE
            nowMs < mealTimestamp + THREE_HOURS_MS -> MealGlucoseResponse.State.COLLECTING
            else -> MealGlucoseResponse.State.COMPLETE
        }
        return MealGlucoseResponse(
            before = before,
            afterTwoHours = after,
            difference = if (before != null && after != null) after.value - before.value else null,
            peak = peak,
            chartPoints = chartPoints,
            state = state,
        )
    }

    /** The journal ledger's nearest-reading rule, with its window. */
    private fun nearestWithin(points: List<GlucosePoint>, timestamp: Long): GlucosePoint? {
        val nearest = points.minByOrNull { abs(it.timestamp - timestamp) } ?: return null
        return nearest.takeIf { abs(it.timestamp - timestamp) <= WINDOW_MS }
    }

    /**
     * Splits [points] into drawable runs: readings farther apart than
     * [gapThresholdMs] are not joined, so a hole in the data looks like a
     * hole. A lone reading is a run of one, for the caller to draw as a dot.
     */
    fun segments(points: List<GlucosePoint>, gapThresholdMs: Long): List<List<GlucosePoint>> {
        if (points.isEmpty()) return emptyList()
        val sorted = points.sortedBy { it.timestamp }
        val out = ArrayList<List<GlucosePoint>>()
        var run = arrayListOf(sorted.first())
        for (point in sorted.drop(1)) {
            if (point.timestamp - run.last().timestamp > gapThresholdMs) {
                out.add(run)
                run = arrayListOf()
            }
            run.add(point)
        }
        out.add(run)
        return out
    }
}
