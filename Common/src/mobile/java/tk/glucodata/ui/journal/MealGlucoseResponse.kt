package tk.glucodata.ui.journal

import tk.glucodata.ui.DisplayValueResolver
import tk.glucodata.ui.GlucosePoint
import tk.glucodata.ui.GlucosePointSegments
import tk.glucodata.ui.util.GlucoseFormatter
import tk.glucodata.ui.viewmodel.JournalGlucoseAnchors
import kotlin.math.abs

/**
 * What happened to glucose after one meal, derived from the merged timeline
 * the journal and the main chart already draw — nothing is stored for it, so
 * meals logged before this screen existed get a response too, and a later
 * backfill or calibration moves these numbers exactly as it moves the chart.
 *
 * Values are in display units: the caller hands over points already converted
 * by the same merged-window flow the chart reads and resolved through
 * [MealGlucoseResponses.displayedPoints], so a recorded display value,
 * calibration and the selected raw lane move these numbers exactly as they
 * move the main chart's primary line.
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
     * The values the main chart's primary line draws for [points], in display
     * units: [calibratedFor] supplies the recorded-or-computed calibrated
     * value for a point in the selected lane (the app passes
     * `SealedGlucoseValue.calibratedFor`), and [DisplayValueResolver] picks
     * the primary number exactly as it does for the hero and reading rows —
     * calibrated first, then the raw lane in raw modes, then auto. Without
     * this the detail read `point.value` alone and disagreed with the chart
     * for anyone using calibration, recorded display values or the raw lane.
     * No smoothing: the response reports readings as displayed, not reshaped.
     */
    fun displayedPoints(
        points: List<GlucosePoint>,
        viewMode: Int,
        unit: String,
        calibratedFor: (point: GlucosePoint, isRawMode: Boolean) -> Float?,
    ): List<GlucosePoint> {
        val isRawMode = viewMode == 1 || viewMode == 3
        val isMmol = GlucoseFormatter.isMmol(unit)
        return points.map { point ->
            val calibrated = calibratedFor(point, isRawMode)
            val primary = DisplayValueResolver.resolve(
                autoValue = point.value,
                rawValue = point.rawValue,
                viewMode = viewMode,
                isMmol = isMmol,
                unitLabel = unit,
                calibratedValue = calibrated,
                calibratedIsRecorded = calibrated != null && point.sealedDisplayValue == calibrated,
            ).primaryValue
            if (primary == point.value) point else point.copy(value = primary)
        }
    }

    /**
     * [points] is the merged timeline around the meal, ascending, in display
     * units. [nowMs] decides which state the response is in; a meal logged in
     * the future is simply not enough data.
     */
    fun compute(points: List<GlucosePoint>, mealTimestamp: Long, nowMs: Long): MealGlucoseResponse {
        val sorted = points
            // The main chart's validity rule: at or below 0.1 is not a
            // reading it draws, so it must not anchor a meal response either.
            .filter { it.value.isFinite() && it.value > 0.1f }
            .sortedBy { it.timestamp }
        val before = nearestWithin(sorted, mealTimestamp)
        val twoHourMark = mealTimestamp + TWO_HOURS_MS
        val after = if (nowMs >= twoHourMark) {
            // The ±20-minute window chooses which reading counts as the +2 h
            // value, but the result itself is withheld until two hours have
            // actually passed, as the waiting message promises: at +100
            // minutes a reading already sits in the window, yet showing it
            // (and the change) then would present a 100-minute response as
            // the 2-hour one. A reading from the future of "now" cannot
            // exist in the store, but a clock change must not let it count
            // early either.
            nearestWithin(sorted.filter { it.timestamp <= nowMs }, twoHourMark)
        } else {
            null
        }
        val chartEnd = minOf(mealTimestamp + THREE_HOURS_MS, nowMs)
        val chartPoints = sorted.filter { it.timestamp in mealTimestamp..chartEnd }
        val peak = chartPoints.maxByOrNull { it.value }
        val state = when {
            nowMs < twoHourMark -> MealGlucoseResponse.State.NOT_ENOUGH_DATA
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
     * Splits [points] into drawable runs with the main chart's own splitter:
     * readings farther apart than [gapThresholdMs] are not joined, and neither
     * are readings from different sensors, so a sensor swap inside the window
     * breaks the line instead of bridging two calibration series. A lone
     * reading is a run of one, for the caller to draw as a dot.
     */
    fun segments(points: List<GlucosePoint>, gapThresholdMs: Long): List<List<GlucosePoint>> =
        GlucosePointSegments.split(points.sortedBy { it.timestamp }, gapThresholdMs)
}
