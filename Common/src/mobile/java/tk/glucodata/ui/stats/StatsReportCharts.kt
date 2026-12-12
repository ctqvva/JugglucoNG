package tk.glucodata.ui.stats

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import tk.glucodata.ui.GlucosePoint
import tk.glucodata.ui.util.GlucoseFormatter
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Palette and typography shared between the report composer and chart renderers.
 * Designed for crisp vector PDF output across screen viewing, color printing, and B&W fax/print.
 */
internal data class ReportRenderPalette(
    val isMonochrome: Boolean,
    val paper: Int,
    val surface: Int,
    val surfaceSubtle: Int,
    val ink: Int,
    val inkSecondary: Int,
    val inkMuted: Int,
    val rule: Int,
    val ruleStrong: Int,
    val accent: Int,
    val accentSoft: Int,
    val agpMedian: Int,
    val agpIqrFill: Int,
    val agpOuterFill: Int,
    val agpOuterStroke: Int,
    val targetBandFill: Int,
    val targetLine: Int,
    val tirVeryLow: Int,
    val tirLow: Int,
    val tirInRange: Int,
    val tirHigh: Int,
    val tirVeryHigh: Int,
    val positive: Int,
    val attention: Int,
    val caution: Int
)

internal data class ReportTypefaces(
    val displayBold: Typeface,
    val headingBold: Typeface,
    val bodyRegular: Typeface,
    val bodyMedium: Typeface,
    val bodyBold: Typeface
)

internal data class AxisScale(
    val minMgDl: Float,
    val maxMgDl: Float,
    val ticksMgDl: List<Float>
)

internal data class AgpPlotPoint(
    val hour: Float,
    val p10: Float?,
    val p25: Float?,
    val median: Float?,
    val p75: Float?,
    val p90: Float?
)

internal data class ThresholdExposureRow(
    val thresholdLabel: String,
    val isLow: Boolean,
    val thresholdMgDl: Float,
    val hoursPerDay: Float,
    val eventsPerDay: Float,
    val avgDurationMinutes: Float,
    val totalEpisodes: Int
)

internal data class HorizontalTirRowItem(
    val label: String,
    val averageText: String,
    val tir: TimeInRangeBreakdown,
    val sampleCount: Int
)

internal object StatsReportCharts {
    private const val MGDL_PER_MMOL = 18.0182f
    private const val MINUTE_MS = 60_000L
    private const val MERGE_GAP_MINUTES = 15L
    private const val MAX_EPISODE_GAP_MINUTES = 30L
    private const val MIN_EPISODE_MINUTES = 15L

    /**
     * Computes clean, clinically readable Y-axis bounds and rounded grid ticks.
     * Prevents non-round tick labels like "1.9", "3.0", "8.4", "9.5".
     */
    fun computeNiceAxisTicks(
        dataMinMgDl: Float,
        dataMaxMgDl: Float,
        targets: StatsTargets,
        isMmol: Boolean,
        desiredTicks: Int = 5
    ): AxisScale {
        val rawMin = min(dataMinMgDl, targets.lowMgDl).coerceAtLeast(36f)
        val rawMax = max(dataMaxMgDl, targets.highMgDl).coerceAtLeast(rawMin + 36f)

        return if (isMmol) {
            val minMmol = (rawMin / MGDL_PER_MMOL)
            val maxMmol = (rawMax / MGDL_PER_MMOL)
            val span = (maxMmol - minMmol).coerceAtLeast(4f)
            val step = when {
                span <= 7.5f -> 2f
                span <= 12f -> 2f
                span <= 18f -> 3f
                span <= 24f -> 4f
                else -> 5f
            }
            val minFloor = if (minMmol >= 2.0f) 2.0f else 0f
            val niceMin = max(minFloor, (floor((minMmol - 0.3f) / step) * step))
            val niceMax = max(niceMin + step * 2f, ceil((maxMmol + 0.6f) / step) * step)
            val ticks = mutableListOf<Float>()
            var v = niceMin
            while (v <= niceMax + 0.01f && ticks.size <= desiredTicks + 4) {
                ticks += v * MGDL_PER_MMOL
                v += step
            }
            AxisScale(
                minMgDl = niceMin * MGDL_PER_MMOL,
                maxMgDl = niceMax * MGDL_PER_MMOL,
                ticksMgDl = ticks
            )
        } else {
            val span = (rawMax - rawMin).coerceAtLeast(80f)
            val step = when {
                span <= 140f -> 40f
                span <= 240f -> 50f
                span <= 360f -> 60f
                else -> 100f
            }
            val minFloor = if (rawMin >= 40f) 40f else 0f
            val niceMin = max(minFloor, floor((rawMin - 12f) / step) * step)
            val niceMax = max(niceMin + step * 2f, ceil((rawMax + 20f) / step) * step)
            val ticks = mutableListOf<Float>()
            var v = niceMin
            while (v <= niceMax + 0.1f && ticks.size <= desiredTicks + 4) {
                ticks += v
                v += step
            }
            AxisScale(minMgDl = niceMin, maxMgDl = niceMax, ticksMgDl = ticks)
        }
    }

    /**
     * Wraps 24 hourly AGP bins (0..23) across a 00:00–24:00 clock.
     * Closes hour 24 to the midnight continuity point only when both hour 0 and hour 23
     * have data, avoiding fabricated curves across unmeasured hours.
     */
    fun wrapAgpBinsTo24Hours(bins: List<AgpHourBin>): List<AgpPlotPoint> {
        val byHour = bins.filter { it.sampleCount > 0 }.associateBy { it.hour }
        if (byHour.isEmpty()) return emptyList()

        val points = mutableListOf<AgpPlotPoint>()
        for (h in 0..23) {
            val bin = byHour[h]
            if (bin != null) {
                points += AgpPlotPoint(
                    hour = h.toFloat(),
                    p10 = bin.p10MgDl,
                    p25 = bin.p25MgDl,
                    median = bin.medianMgDl,
                    p75 = bin.p75MgDl,
                    p90 = bin.p90MgDl
                )
            }
        }
        val first = byHour[0]
        val last = byHour[23]
        if (first != null && last != null) {
            fun avg(a: Float?, b: Float?): Float? = if (a != null && b != null) (a + b) * 0.5f else a ?: b
            points += AgpPlotPoint(
                hour = 24f,
                p10 = avg(last.p10MgDl, first.p10MgDl),
                p25 = avg(last.p25MgDl, first.p25MgDl),
                median = avg(last.medianMgDl, first.medianMgDl),
                p75 = avg(last.p75MgDl, first.p75MgDl),
                p90 = avg(last.p90MgDl, first.p90MgDl)
            )
        }
        return points
    }

    /** Splits AGP points into contiguous hourly runs so unmeasured hour gaps are never bridged. */
    fun splitContiguousAgpRuns(points: List<AgpPlotPoint>): List<List<AgpPlotPoint>> {
        if (points.isEmpty()) return emptyList()
        val runs = mutableListOf<MutableList<AgpPlotPoint>>()
        var current = mutableListOf(points.first())
        runs += current
        for (i in 1 until points.size) {
            if (points[i].hour - points[i - 1].hour > 1.05f) {
                current = mutableListOf(points[i])
                runs += current
            } else {
                current += points[i]
            }
        }
        return runs
    }

    /**
     * Tolerance (mg/dL) allowing standard mmol/L equivalents (3.0 / 3.9 / 10.0 / 13.9 mmol/L)
     * to match fixed international consensus thresholds (54 / 70 / 180 / 250 mg/dL).
     */
    private const val CONSENSUS_THRESHOLD_TOLERANCE_MGDL = 3f

    fun matchesClinicalVeryLow(targets: StatsTargets): Boolean =
        abs(targets.veryLowMgDl - StatsAnalytics.CLINICAL_VERY_LOW_MGDL) <= CONSENSUS_THRESHOLD_TOLERANCE_MGDL

    fun matchesClinicalLow(targets: StatsTargets): Boolean =
        abs(targets.lowMgDl - StatsAnalytics.CLINICAL_LOW_MGDL) <= CONSENSUS_THRESHOLD_TOLERANCE_MGDL

    fun matchesClinicalHigh(targets: StatsTargets): Boolean =
        abs(targets.highMgDl - StatsAnalytics.CLINICAL_HIGH_MGDL) <= CONSENSUS_THRESHOLD_TOLERANCE_MGDL

    fun matchesClinicalVeryHigh(targets: StatsTargets): Boolean =
        abs(targets.veryHighMgDl - StatsAnalytics.CLINICAL_VERY_HIGH_MGDL) <= CONSENSUS_THRESHOLD_TOLERANCE_MGDL

    fun matchesClinicalTargetBand(targets: StatsTargets): Boolean =
        matchesClinicalLow(targets) && matchesClinicalHigh(targets)

    /**
     * Converts stacked band percentages into pixel lengths across [totalSpan].
     * Returns all zeros when the total percentage is <= 0 (empty report / no readings) so
     * no band ever fills an empty track, and snaps any rounding residual only to the last
     * non-zero band rather than an empty trailing band.
     */
    internal fun computeStackedSegmentLengths(
        percents: List<Float>,
        totalSpan: Float
    ): List<Float> {
        if (percents.isEmpty() || totalSpan <= 0f) return List(percents.size) { 0f }
        val sanitized = percents.map { it.coerceAtLeast(0f) }
        val rawTotal = sanitized.sum()
        if (rawTotal <= 0f) return List(percents.size) { 0f }
        val denom = rawTotal.coerceAtLeast(100f)
        val lastNonZero = sanitized.indexOfLast { it > 0f }
        var used = 0f
        return sanitized.mapIndexed { idx, pct ->
            if (pct <= 0f) {
                0f
            } else if (idx == lastNonZero && rawTotal >= 99.5f) {
                (totalSpan - used).coerceAtLeast(0f).also { used += it }
            } else {
                (totalSpan * (pct / denom)).also { used += it }
            }
        }
    }

    /**
     * Fritsch-Carlson monotone cubic Hermite spline.
     * Smooths hourly AGP curves without ever overshooting local extrema or crossing adjacent bands.
     */
    fun buildMonotoneCurvePath(
        points: List<Pair<Float, Float>>,
        clampMinY: Float = Float.NEGATIVE_INFINITY,
        clampMaxY: Float = Float.POSITIVE_INFINITY
    ): Path {
        val path = Path()
        if (points.isEmpty()) return path
        path.moveTo(points.first().first, points.first().second.coerceIn(clampMinY, clampMaxY))
        if (points.size == 1) return path
        if (points.size == 2) {
            path.lineTo(points[1].first, points[1].second.coerceIn(clampMinY, clampMaxY))
            return path
        }
        appendMonotoneSegments(path, points, clampMinY, clampMaxY)
        return path
    }

    private fun buildClosedMonotoneBandPath(
        upper: List<Pair<Float, Float>>,
        lower: List<Pair<Float, Float>>,
        clampMinY: Float,
        clampMaxY: Float
    ): Path {
        val path = Path()
        if (upper.size < 2 || lower.size < 2) return path
        path.moveTo(upper.first().first, upper.first().second.coerceIn(clampMinY, clampMaxY))
        appendMonotoneSegments(path, upper, clampMinY, clampMaxY)
        val reversedLower = lower.asReversed()
        path.lineTo(reversedLower.first().first, reversedLower.first().second.coerceIn(clampMinY, clampMaxY))
        appendMonotoneSegments(path, reversedLower, clampMinY, clampMaxY)
        path.close()
        return path
    }

    private fun appendMonotoneSegments(
        path: Path,
        pts: List<Pair<Float, Float>>,
        clampMinY: Float,
        clampMaxY: Float
    ) {
        val n = pts.size
        if (n < 2) return
        val xs = FloatArray(n) { pts[it].first }
        val ys = FloatArray(n) { pts[it].second.coerceIn(clampMinY, clampMaxY) }

        val dx = FloatArray(n - 1)
        val slopes = FloatArray(n - 1)
        for (i in 0 until n - 1) {
            dx[i] = xs[i + 1] - xs[i]
            slopes[i] = if (abs(dx[i]) > 1e-4f) (ys[i + 1] - ys[i]) / dx[i] else 0f
        }

        val tangents = FloatArray(n)
        tangents[0] = slopes[0]
        tangents[n - 1] = slopes[n - 2]
        for (i in 1 until n - 1) {
            val s0 = slopes[i - 1]
            val s1 = slopes[i]
            tangents[i] = if (s0 * s1 <= 0f) 0f else (s0 + s1) * 0.5f
        }

        for (i in 0 until n - 1) {
            val s = slopes[i]
            if (abs(s) < 1e-5f) {
                tangents[i] = 0f
                tangents[i + 1] = 0f
            } else {
                val a = tangents[i] / s
                val b = tangents[i + 1] / s
                val h = kotlin.math.hypot(a.toDouble(), b.toDouble()).toFloat()
                if (h > 3f) {
                    val t = 3f / h
                    tangents[i] = t * a * s
                    tangents[i + 1] = t * b * s
                }
            }
        }

        for (i in 0 until n - 1) {
            val d = dx[i] / 3f
            val c1x = xs[i] + d
            val c1y = (ys[i] + tangents[i] * d).coerceIn(clampMinY, clampMaxY)
            val c2x = xs[i + 1] - d
            val c2y = (ys[i + 1] - tangents[i + 1] * d).coerceIn(clampMinY, clampMaxY)
            path.cubicTo(c1x, c1y, c2x, c2y, xs[i + 1], ys[i + 1])
        }
    }

    /**
     * Splits chronological glucose readings into contiguous segments whenever consecutive
     * readings are separated by more than [maxGapMillis]. Eliminates flat lines across outages.
     */
    fun splitReadingsByGaps(
        readings: List<GlucosePoint>,
        maxGapMillis: Long
    ): List<List<GlucosePoint>> {
        if (readings.isEmpty()) return emptyList()
        val sorted = StatsAnalytics.sortedByTimestampIfNeeded(readings)
        val segments = mutableListOf<MutableList<GlucosePoint>>()
        var current = mutableListOf(sorted.first())
        segments += current
        for (i in 1 until sorted.size) {
            val prev = sorted[i - 1]
            val point = sorted[i]
            if (point.timestamp - prev.timestamp > maxGapMillis) {
                current = mutableListOf(point)
                segments += current
            } else {
                current += point
            }
        }
        return segments
    }

    /**
     * Gap-aware, cadence-aware clinical threshold exposure summary.
     * Matches StatsAnalytics.detectEpisodes / summarizeEpisodes rules: breaks runs on sensor
     * outages >30 min, merges brief returns <=15 min, requires duration >=15 min, and normalizes
     * per report window day (`coverage.windowDays.coerceAtLeast(1f)`).
     */
    fun computeThresholdExposures(
        readings: List<GlucosePoint>,
        targets: StatsTargets,
        cadenceMillis: Long,
        windowDays: Float,
        formatGlucose: (Float) -> String
    ): List<ThresholdExposureRow> {
        if (readings.isEmpty()) return emptyList()
        val sorted = StatsAnalytics.sortedByTimestampIfNeeded(readings)
        val safeCadence = cadenceMillis.coerceIn(MINUTE_MS, 15L * MINUTE_MS)
        val daysDenominator = windowDays.coerceAtLeast(1f)

        val lowThresholds = buildList {
            add(targets.veryLowMgDl)
            if (abs(targets.veryLowMgDl - StatsAnalytics.CLINICAL_VERY_LOW_MGDL) >= 4f) {
                add(StatsAnalytics.CLINICAL_VERY_LOW_MGDL)
            }
            add(targets.lowMgDl)
            if (abs(targets.lowMgDl - StatsAnalytics.CLINICAL_LOW_MGDL) >= 4f) {
                add(StatsAnalytics.CLINICAL_LOW_MGDL)
            }
        }.sorted()

        val highThresholds = buildList {
            add(targets.highMgDl)
            if (abs(targets.highMgDl - StatsAnalytics.CLINICAL_HIGH_MGDL) >= 6f) {
                add(StatsAnalytics.CLINICAL_HIGH_MGDL)
            }
            add(targets.veryHighMgDl)
            if (abs(targets.veryHighMgDl - StatsAnalytics.CLINICAL_VERY_HIGH_MGDL) >= 8f) {
                add(StatsAnalytics.CLINICAL_VERY_HIGH_MGDL)
            }
        }.sorted()

        fun evaluate(isLow: Boolean, thresholdMgDl: Float): ThresholdExposureRow {
            val maxGapMs = MAX_EPISODE_GAP_MINUTES * MINUTE_MS
            val mergeWindowMs = MERGE_GAP_MINUTES * MINUTE_MS
            fun past(v: Float): Boolean = if (isLow) v < thresholdMgDl else v > thresholdMgDl

            val runs = ArrayList<Pair<Long, Long>>()
            var runStart: Long? = null
            var runLast: Long? = null
            var prevTs = Long.MIN_VALUE

            sorted.forEach { pt ->
                if (prevTs != Long.MIN_VALUE && pt.timestamp - prevTs > maxGapMs) {
                    if (runStart != null && runLast != null) runs += runStart!! to runLast!!
                    runStart = null
                    runLast = null
                }
                if (past(pt.value)) {
                    if (runStart == null) runStart = pt.timestamp
                    runLast = pt.timestamp
                } else if (runStart != null && runLast != null) {
                    runs += runStart!! to runLast!!
                    runStart = null
                    runLast = null
                }
                prevTs = pt.timestamp
            }
            if (runStart != null && runLast != null) runs += runStart!! to runLast!!

            val merged = ArrayList<Pair<Long, Long>>()
            runs.forEach { (start, end) ->
                val prev = merged.lastOrNull()
                if (prev != null && start - prev.second <= mergeWindowMs) {
                    merged[merged.lastIndex] = prev.first to end
                } else {
                    merged += start to end
                }
            }

            var episodeCount = 0
            var totalMinutes = 0f
            merged.forEach { (start, end) ->
                val durationMin = ((end + safeCadence) - start).toFloat() / MINUTE_MS.toFloat()
                if (durationMin >= MIN_EPISODE_MINUTES) {
                    episodeCount += 1
                    totalMinutes += durationMin
                }
            }

            val prefix = if (isLow) "< " else "> "
            return ThresholdExposureRow(
                thresholdLabel = "$prefix${formatGlucose(thresholdMgDl)}",
                isLow = isLow,
                thresholdMgDl = thresholdMgDl,
                hoursPerDay = (totalMinutes / 60f) / daysDenominator,
                eventsPerDay = episodeCount.toFloat() / daysDenominator,
                avgDurationMinutes = if (episodeCount > 0) totalMinutes / episodeCount.toFloat() else 0f,
                totalEpisodes = episodeCount
            )
        }

        return lowThresholds.map { evaluate(isLow = true, thresholdMgDl = it) } +
            highThresholds.map { evaluate(isLow = false, thresholdMgDl = it) }
    }

    // -------------------------------------------------------------- renderers

    private fun tabularPaint(base: Typeface, size: Float, color: Int, align: Paint.Align = Paint.Align.LEFT): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = base
            textSize = size
            this.color = color
            textAlign = align
            fontFeatureSettings = "tnum"
        }

    private fun mix(a: Int, b: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val inv = 1f - t
        return Color.argb(
            (Color.alpha(a) * inv + Color.alpha(b) * t).roundToInt().coerceIn(0, 255),
            (Color.red(a) * inv + Color.red(b) * t).roundToInt().coerceIn(0, 255),
            (Color.green(a) * inv + Color.green(b) * t).roundToInt().coerceIn(0, 255),
            (Color.blue(a) * inv + Color.blue(b) * t).roundToInt().coerceIn(0, 255)
        )
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    /**
     * Draws a monochrome diagonal hatch inside [rect] when printing in Print B&W mode
     * so adjacent grayscale bands remain unmistakably distinguishable on fax/laser printers.
     */
    private fun drawHatchOverlay(canvas: Canvas, rect: RectF, spacing: Float, color: Int, reverse: Boolean = false) {
        if (rect.width() < 2f || rect.height() < 2f) return
        canvas.save()
        canvas.clipRect(rect)
        val hatchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.4f
            this.color = color
        }
        val span = rect.width() + rect.height()
        var offset = -rect.height()
        while (offset < span) {
            if (!reverse) {
                canvas.drawLine(rect.left + offset, rect.top, rect.left + offset + rect.height(), rect.bottom, hatchPaint)
            } else {
                canvas.drawLine(rect.left + offset + rect.height(), rect.top, rect.left + offset, rect.bottom, hatchPaint)
            }
            offset += spacing
        }
        canvas.restore()
    }

    /**
     * Draws the IDC-consensus vertical stacked 5-band Time in Ranges bar paired with
     * an aligned breakdown table (% + avg time/day + consensus goals).
     */
    fun drawTirDistributionBlock(
        canvas: Canvas,
        bounds: RectF,
        tir: TimeInRangeBreakdown,
        targets: StatsTargets,
        palette: ReportRenderPalette,
        typefaces: ReportTypefaces,
        formatGlucose: (Float) -> String,
        formatPercent: (Float) -> String,
        formatDailyDuration: (Float) -> String,
        bandLabels: List<String>, // VeryHigh, High, InRange, Low, VeryLow
        goalMetText: String,
        belowGoalText: String,
        belowSummaryText: String,
        aboveSummaryText: String,
        locale: Locale = Locale.getDefault()
    ) {
        data class TirRow(
            val label: String,
            val threshold: String,
            val percent: Float,
            val color: Int,
            val goal: String,
            val hatchKind: Int // 0 = solid, 1 = forward hatch, 2 = reverse hatch
        )

        val showVeryHighGoal = matchesClinicalVeryHigh(targets)
        val showAboveGoal = matchesClinicalHigh(targets)
        val showTargetGoal = matchesClinicalTargetBand(targets)
        val showBelowGoal = matchesClinicalLow(targets)
        val showVeryLowGoal = matchesClinicalVeryLow(targets)

        val rows = listOf(
            TirRow(bandLabels[0], "> ${formatGlucose(targets.veryHighMgDl)}", tir.veryHighPercent, palette.tirVeryHigh, if (showVeryHighGoal) "< ${formatLocalePercent(5f, locale = locale)}" else "", 1),
            TirRow(bandLabels[1], "${formatGlucose(targets.highMgDl)}–${formatGlucose(targets.veryHighMgDl)}", tir.highPercent, palette.tirHigh, "", 0),
            TirRow(bandLabels[2], "${formatGlucose(targets.lowMgDl)}–${formatGlucose(targets.highMgDl)}", tir.inRangePercent, palette.tirInRange, if (showTargetGoal) "≥ ${formatLocalePercent(70f, locale = locale)}" else "", 0),
            TirRow(bandLabels[3], "${formatGlucose(targets.veryLowMgDl)}–${formatGlucose(targets.lowMgDl)}", tir.lowPercent, palette.tirLow, "", 0),
            TirRow(bandLabels[4], "< ${formatGlucose(targets.veryLowMgDl)}", tir.veryLowPercent, palette.tirVeryLow, if (showVeryLowGoal) "< ${formatLocalePercent(1f, locale = locale)}" else "", 2)
        )

        val summaryFooterHeight = 40f
        val barTop = bounds.top + 4f
        val barBottom = bounds.bottom - summaryFooterHeight
        val barWidth = 42f
        val barRect = RectF(bounds.left, barTop, bounds.left + barWidth, barBottom)

        // Subtle track background
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.surfaceSubtle }
        canvas.drawRoundRect(barRect, 4f, 4f, fillPaint)

        // Draw stacked segments top (Very High) to bottom (Very Low)
        val rawTotal = rows.sumOf { it.percent.coerceAtLeast(0f).toDouble() }.toFloat()
        val segmentHeights = computeStackedSegmentLengths(rows.map { it.percent }, barRect.height())
        var segTop = barRect.top
        canvas.save()
        val clipPath = Path().apply { addRoundRect(barRect, 4f, 4f, Path.Direction.CW) }
        canvas.clipPath(clipPath)
        rows.forEachIndexed { index, row ->
            val h = segmentHeights[index]
            if (h > 0.4f) {
                val segRect = RectF(barRect.left, segTop, barRect.right, segTop + h)
                fillPaint.color = row.color
                canvas.drawRect(segRect, fillPaint)
                if (palette.isMonochrome && row.hatchKind != 0) {
                    drawHatchOverlay(
                        canvas,
                        segRect,
                        spacing = 7f,
                        color = withAlpha(Color.WHITE, 180),
                        reverse = row.hatchKind == 2
                    )
                }
                segTop += h
            }
        }
        canvas.restore()

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f
            color = palette.ruleStrong
        }
        canvas.drawRoundRect(barRect, 4f, 4f, borderPaint)

        // Breakdown rows on right of bar with IDC-style combined brackets for TAR (<25%) & TBR (<4%)
        val tableLeft = barRect.right + 16f
        val tableRight = bounds.right
        val rowHeight = (barBottom - barTop) / rows.size.toFloat()

        val labelPaint = tabularPaint(typefaces.bodyBold, 15f, palette.ink)
        val subPaint = tabularPaint(typefaces.bodyRegular, 12.5f, palette.inkMuted)
        val pctPaint = tabularPaint(typefaces.bodyBold, 16f, palette.ink, Paint.Align.RIGHT)
        val durPaint = tabularPaint(typefaces.bodyRegular, 13f, palette.inkSecondary, Paint.Align.RIGHT)
        val goalPaint = tabularPaint(typefaces.bodyRegular, 12f, palette.inkMuted, Paint.Align.RIGHT)
        val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.8f
            color = palette.rule
        }

        val bracketX = tableRight - 66f
        val colIndGoalRight = bracketX - 10f
        val colDurRight = colIndGoalRight - 46f
        val maxDurW = rows.maxOfOrNull { durPaint.measureText(formatDailyDuration(it.percent)) } ?: 72f
        val maxLabelW = rows.maxOfOrNull {
            max(labelPaint.measureText(it.label), subPaint.measureText(it.threshold))
        } ?: 80f
        val minPctRight = tableLeft + 17f + maxLabelW + 58f
        val colPctRight = (colDurRight - max(78f, maxDurW + 14f)).coerceAtLeast(minPctRight)

        rows.forEachIndexed { index, row ->
            val rowTop = barTop + index * rowHeight
            val rowCenter = rowTop + rowHeight * 0.5f

            if (index == 2) {
                // Subtle highlight wash for the primary In-Range row
                val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = if (palette.isMonochrome) palette.surfaceSubtle else withAlpha(palette.tirInRange, 22)
                }
                canvas.drawRoundRect(
                    RectF(tableLeft - 6f, rowTop + 2f, tableRight + 4f, rowTop + rowHeight - 2f),
                    4f,
                    4f,
                    highlightPaint
                )
            }

            if (index > 0) {
                val dividerRight = if (index == 1 || index == 4) bracketX - 6f else tableRight
                canvas.drawLine(tableLeft, rowTop, dividerRight, rowTop, rulePaint)
            }

            // Color swatch square
            val swatchRect = RectF(tableLeft, rowCenter - 5.5f, tableLeft + 11f, rowCenter + 5.5f)
            fillPaint.color = row.color
            canvas.drawRoundRect(swatchRect, 2.5f, 2.5f, fillPaint)
            if (palette.isMonochrome && row.hatchKind != 0) {
                drawHatchOverlay(canvas, swatchRect, 4.5f, withAlpha(Color.WHITE, 200), row.hatchKind == 2)
            }

            // Band name + threshold stacked cleanly
            canvas.drawText(row.label, tableLeft + 17f, rowCenter - 2f, labelPaint)
            canvas.drawText(row.threshold, tableLeft + 17f, rowCenter + 13.5f, subPaint)

            // Percent, avg time/day, and individual consensus threshold (Very High <5%, In Range >=70%, Very Low <1%)
            canvas.drawText(formatPercent(row.percent), colPctRight, rowCenter + 5f, pctPaint)
            canvas.drawText(formatDailyDuration(row.percent), colDurRight, rowCenter + 5f, durPaint)
            if (row.goal.isNotEmpty()) {
                val goalRightX = if (index == 2) tableRight else colIndGoalRight
                canvas.drawText(row.goal, goalRightX, rowCenter + 5f, goalPaint)
            }
        }

        // Combined TAR (> high: High + Very High, goal < 25%) and TBR (< low: Low + Very Low, goal < 4%) brackets
        val bracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.1f
            color = palette.ruleStrong
        }
        val combinedValPaint = tabularPaint(typefaces.bodyBold, 13.5f, palette.ink, Paint.Align.RIGHT)
        val combinedGoalPaint = tabularPaint(typefaces.bodyRegular, 11.5f, palette.inkMuted, Paint.Align.RIGHT)

        fun drawCombinedBracket(firstRow: Int, lastRow: Int, combinedPct: Float, goalText: String?, goalExceeded: Boolean) {
            val top = barTop + firstRow * rowHeight + 10f
            val bottom = barTop + (lastRow + 1) * rowHeight - 10f
            val midY = (top + bottom) * 0.5f
            val tickW = 5f
            canvas.drawLine(bracketX - tickW, top, bracketX, top, bracketPaint)
            canvas.drawLine(bracketX, top, bracketX, bottom, bracketPaint)
            canvas.drawLine(bracketX - tickW, bottom, bracketX, bottom, bracketPaint)

            combinedValPaint.color = if (!palette.isMonochrome && goalText != null && goalExceeded) palette.caution else palette.ink
            if (goalText != null) {
                canvas.drawText(formatPercent(combinedPct), tableRight, midY - 1.5f, combinedValPaint)
                canvas.drawText(goalText, tableRight, midY + 13f, combinedGoalPaint)
            } else {
                canvas.drawText(formatPercent(combinedPct), tableRight, midY + 4.5f, combinedValPaint)
            }
        }

        drawCombinedBracket(
            firstRow = 0,
            lastRow = 1,
            combinedPct = tir.aboveRangePercent,
            goalText = if (showAboveGoal) "< ${formatLocalePercent(25f, locale = locale)}" else null,
            goalExceeded = tir.aboveRangePercent >= 25f
        )
        drawCombinedBracket(
            firstRow = 3,
            lastRow = 4,
            combinedPct = tir.belowRangePercent,
            goalText = if (showBelowGoal) "< ${formatLocalePercent(4f, locale = locale)}" else null,
            goalExceeded = tir.belowRangePercent >= 4f
        )

        // Bottom goal status strip
        val stripTop = barBottom + 10f
        canvas.drawLine(bounds.left, stripTop, bounds.right, stripTop, rulePaint)
        if (showTargetGoal && rawTotal > 0f) {
            val goalMet = tir.inRangePercent >= 70f
            val statusColor = if (palette.isMonochrome) palette.ink else if (goalMet) palette.positive else palette.attention
            val statusDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = statusColor }
            canvas.drawCircle(bounds.left + 5f, stripTop + 17f, 4.5f, statusDotPaint)
            val statusTextPaint = tabularPaint(typefaces.bodyBold, 14f, statusColor)
            canvas.drawText(if (goalMet) goalMetText else belowGoalText, bounds.left + 15f, stripTop + 22f, statusTextPaint)
        }

        val summaryRightPaint = tabularPaint(typefaces.bodyRegular, 13.5f, palette.inkSecondary, Paint.Align.RIGHT)
        canvas.drawText("$belowSummaryText  ·  $aboveSummaryText", bounds.right, stripTop + 22f, summaryRightPaint)
    }

    /**
     * Draws a full 24-hour (00:00–24:00) publication-grade Ambulatory Glucose Profile chart
     * with smooth monotone P10–P90 and P25–P75 percentile bands, bold median curve,
     * day-part guides, clean rounded Y-axis ticks, and right-axis target callout tags.
     */
    fun drawAgp24hChart(
        canvas: Canvas,
        bounds: RectF,
        bins: List<AgpHourBin>,
        targets: StatsTargets,
        isMmol: Boolean,
        palette: ReportRenderPalette,
        typefaces: ReportTypefaces,
        formatGlucose: (Float) -> String,
        dayPartLabels: List<String>, // Night, Morning, Afternoon, Evening
        legendTarget: String,
        legendOuter: String,
        legendIqr: String,
        legendMedian: String,
        emptyText: String
    ) {
        val plotPoints = wrapAgpBinsTo24Hours(bins)
        val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f
            color = palette.ruleStrong
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = palette.surface
        }
        canvas.drawRoundRect(bounds, 6f, 6f, bgPaint)
        canvas.drawRoundRect(bounds, 6f, 6f, framePaint)

        if (plotPoints.isEmpty()) {
            val emptyPaint = tabularPaint(typefaces.bodyRegular, 16f, palette.inkMuted, Paint.Align.CENTER)
            canvas.drawText(emptyText, bounds.centerX(), bounds.centerY(), emptyPaint)
            return
        }

        // Top bar: legend right-aligned inside top frame strip
        val legendStripBottom = bounds.top + 32f
        drawAgpLegend(
            canvas = canvas,
            rightX = bounds.right - 16f,
            centerY = bounds.top + 17f,
            palette = palette,
            typefaces = typefaces,
            legendTarget = legendTarget,
            legendOuter = legendOuter,
            legendIqr = legendIqr,
            legendMedian = legendMedian
        )

        val dayPartBarTop = legendStripBottom + 2f
        val dayPartBarBottom = dayPartBarTop + 20f
        val plotRect = RectF(
            bounds.left + 64f,
            dayPartBarBottom + 4f,
            bounds.right - 66f,
            bounds.bottom - 34f
        )

        val allValues = plotPoints.flatMap { listOfNotNull(it.p10, it.p25, it.median, it.p75, it.p90) }
        val scale = computeNiceAxisTicks(
            dataMinMgDl = allValues.minOrNull() ?: targets.lowMgDl,
            dataMaxMgDl = allValues.maxOrNull() ?: targets.highMgDl,
            targets = targets,
            isMmol = isMmol
        )

        fun xForHour(hour: Float): Float = plotRect.left + (hour / 24f) * plotRect.width()
        fun yFor(value: Float): Float {
            val ratio = ((value - scale.minMgDl) / (scale.maxMgDl - scale.minMgDl)).coerceIn(0f, 1f)
            return plotRect.bottom - ratio * plotRect.height()
        }

        // Subtle alternating day-part header labels (00–06, 06–12, 12–18, 18–24)
        val dayPartTextPaint = tabularPaint(typefaces.bodyMedium, 12f, palette.inkMuted, Paint.Align.CENTER)
        val nightWashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = palette.surfaceSubtle
        }
        canvas.drawRect(xForHour(0f), plotRect.top, xForHour(6f), plotRect.bottom, nightWashPaint)
        for (q in 0 until 4) {
            val qLeft = xForHour(q * 6f)
            val qRight = xForHour((q + 1) * 6f)
            canvas.drawText(dayPartLabels[q], (qLeft + qRight) * 0.5f, dayPartBarBottom - 5f, dayPartTextPaint)
        }

        // Target range shaded band
        val targetTop = yFor(targets.highMgDl)
        val targetBottom = yFor(targets.lowMgDl)
        val targetBandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = palette.targetBandFill
        }
        canvas.drawRect(plotRect.left, targetTop, plotRect.right, targetBottom, targetBandPaint)

        // Horizontal nice gridlines + left Y-axis ticks
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.8f
            color = palette.rule
        }
        val axisLabelPaint = tabularPaint(typefaces.bodyRegular, 13f, palette.inkMuted, Paint.Align.RIGHT)
        scale.ticksMgDl.forEach { tickMg ->
            val y = yFor(tickMg)
            canvas.drawLine(plotRect.left, y, plotRect.right, y, gridPaint)
            canvas.drawText(formatGlucose(tickMg), plotRect.left - 10f, y + 4.5f, axisLabelPaint)
        }

        // Vertical 3-hour gridlines (stronger at 6h boundaries)
        val xAxisPaint = tabularPaint(typefaces.bodyRegular, 13f, palette.inkSecondary, Paint.Align.CENTER)
        for (h in 0..24 step 3) {
            val x = xForHour(h.toFloat())
            gridPaint.color = if (h % 6 == 0) palette.ruleStrong else palette.rule
            gridPaint.strokeWidth = if (h % 6 == 0) 0.9f else 0.6f
            canvas.drawLine(x, plotRect.top, x, plotRect.bottom, gridPaint)
            val label = String.format(Locale.US, "%02d:00", h)
            xAxisPaint.textAlign = when (h) {
                0 -> Paint.Align.LEFT
                24 -> Paint.Align.RIGHT
                else -> Paint.Align.CENTER
            }
            val drawX = when (h) {
                0 -> x
                24 -> x
                else -> x
            }
            canvas.drawText(label, drawX, plotRect.bottom + 20f, xAxisPaint)
        }

        // Target High / Low horizontal reference lines + right-axis value tags
        val targetLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.4f
            color = palette.targetLine
            pathEffect = DashPathEffect(floatArrayOf(6f, 4f), 0f)
        }
        canvas.drawLine(plotRect.left, targetTop, plotRect.right, targetTop, targetLinePaint)
        canvas.drawLine(plotRect.left, targetBottom, plotRect.right, targetBottom, targetLinePaint)

        // Optional very-low subtle hairline if visible inside plot
        if (targets.veryLowMgDl > scale.minMgDl && targets.veryLowMgDl < targets.lowMgDl) {
            val veryLowY = yFor(targets.veryLowMgDl)
            val vLowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1f
                color = withAlpha(palette.tirVeryLow, if (palette.isMonochrome) 140 else 160)
                pathEffect = DashPathEffect(floatArrayOf(3f, 4f), 0f)
            }
            canvas.drawLine(plotRect.left, veryLowY, plotRect.right, veryLowY, vLowPaint)
        }

        // Right-axis target callout pills (never collide with left Y ticks!)
        val tagPaint = tabularPaint(typefaces.bodyBold, 12f, palette.targetLine, Paint.Align.LEFT)
        val tagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (palette.isMonochrome) palette.surfaceSubtle else withAlpha(palette.targetLine, 24)
        }
        listOf(targets.highMgDl to targetTop, targets.lowMgDl to targetBottom).forEach { (mgVal, yPos) ->
            val label = formatGlucose(mgVal)
            val w = tagPaint.measureText(label) + 12f
            val pill = RectF(plotRect.right + 6f, yPos - 9.5f, min(bounds.right - 4f, plotRect.right + 6f + w), yPos + 9.5f)
            canvas.drawRoundRect(pill, 4f, 4f, tagBgPaint)
            canvas.drawText(label, pill.left + 6f, yPos + 4.2f, tagPaint)
        }

        // Clip data curves cleanly inside plot frame and draw per contiguous hourly run
        // so unmeasured hour gaps are never bridged with fabricated curves.
        canvas.save()
        canvas.clipRect(plotRect)

        val outerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = palette.agpOuterFill
        }
        val outerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.4f
            color = palette.agpOuterStroke
            if (palette.isMonochrome) {
                pathEffect = DashPathEffect(floatArrayOf(5f, 4f), 0f)
            }
        }
        val iqrFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = palette.agpIqrFill
        }
        val medianPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.6f
            color = palette.agpMedian
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val singlePointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = palette.agpMedian
        }

        splitContiguousAgpRuns(plotPoints).forEach { run ->
            val p90Pts = run.mapNotNull { pt -> pt.p90?.let { xForHour(pt.hour) to yFor(it) } }
            val p10Pts = run.mapNotNull { pt -> pt.p10?.let { xForHour(pt.hour) to yFor(it) } }
            val p75Pts = run.mapNotNull { pt -> pt.p75?.let { xForHour(pt.hour) to yFor(it) } }
            val p25Pts = run.mapNotNull { pt -> pt.p25?.let { xForHour(pt.hour) to yFor(it) } }
            val medPts = run.mapNotNull { pt -> pt.median?.let { xForHour(pt.hour) to yFor(it) } }

            if (p90Pts.size >= 2 && p10Pts.size >= 2) {
                val outerBand = buildClosedMonotoneBandPath(p90Pts, p10Pts, plotRect.top, plotRect.bottom)
                canvas.drawPath(outerBand, outerFillPaint)
                canvas.drawPath(buildMonotoneCurvePath(p90Pts, plotRect.top, plotRect.bottom), outerStrokePaint)
                canvas.drawPath(buildMonotoneCurvePath(p10Pts, plotRect.top, plotRect.bottom), outerStrokePaint)
            }

            if (p75Pts.size >= 2 && p25Pts.size >= 2) {
                val iqrBand = buildClosedMonotoneBandPath(p75Pts, p25Pts, plotRect.top, plotRect.bottom)
                canvas.drawPath(iqrBand, iqrFillPaint)
            }

            if (medPts.size >= 2) {
                canvas.drawPath(buildMonotoneCurvePath(medPts, plotRect.top, plotRect.bottom), medianPaint)
            } else if (medPts.size == 1) {
                canvas.drawCircle(medPts.first().first, medPts.first().second, 3.2f, singlePointPaint)
            }
        }

        canvas.restore()

        // Crisp plot border on top
        canvas.drawRect(plotRect, framePaint)
    }

    private fun drawAgpLegend(
        canvas: Canvas,
        rightX: Float,
        centerY: Float,
        palette: ReportRenderPalette,
        typefaces: ReportTypefaces,
        legendTarget: String,
        legendOuter: String,
        legendIqr: String,
        legendMedian: String
    ) {
        val textPaint = tabularPaint(typefaces.bodyRegular, 12.5f, palette.inkSecondary)
        val gap = 18f
        val swatchW = 18f

        data class Item(val label: String, val kind: Int) // 0=target, 1=outer, 2=iqr, 3=median
        val items = listOf(
            Item(legendTarget, 0),
            Item(legendOuter, 1),
            Item(legendIqr, 2),
            Item(legendMedian, 3)
        )
        val totalWidth = items.sumOf { (swatchW + 6f + textPaint.measureText(it.label) + gap).toDouble() }.toFloat() - gap
        var x = rightX - totalWidth

        items.forEach { item ->
            when (item.kind) {
                0 -> {
                    val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.targetBandFill }
                    canvas.drawRect(x, centerY - 5f, x + swatchW, centerY + 5f, fill)
                    val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE; strokeWidth = 1.3f; color = palette.targetLine
                        pathEffect = DashPathEffect(floatArrayOf(4f, 3f), 0f)
                    }
                    canvas.drawLine(x, centerY - 5f, x + swatchW, centerY - 5f, line)
                    canvas.drawLine(x, centerY + 5f, x + swatchW, centerY + 5f, line)
                }
                1 -> {
                    val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.agpOuterFill }
                    canvas.drawRect(x, centerY - 5f, x + swatchW, centerY + 5f, fill)
                    val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.2f; color = palette.agpOuterStroke }
                    canvas.drawLine(x, centerY - 5f, x + swatchW, centerY - 5f, line)
                    canvas.drawLine(x, centerY + 5f, x + swatchW, centerY + 5f, line)
                }
                2 -> {
                    val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.agpIqrFill }
                    canvas.drawRect(x, centerY - 5f, x + swatchW, centerY + 5f, fill)
                }
                3 -> {
                    val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE; strokeWidth = 3.2f; color = palette.agpMedian; strokeCap = Paint.Cap.ROUND
                    }
                    canvas.drawLine(x, centerY, x + swatchW, centerY, line)
                }
            }
            canvas.drawText(item.label, x + swatchW + 6f, centerY + 4f, textPaint)
            x += swatchW + 6f + textPaint.measureText(item.label) + gap
        }
    }

    /**
     * Draws a crisp 24-column stacked exposure ribbon across 00:00–24:00.
     * Each column shows that clock hour's five-band glucose distribution.
     */
    fun drawHourlyExposureRibbonChart(
        canvas: Canvas,
        bounds: RectF,
        hourlyStats: List<HourlyGlucoseStats>,
        palette: ReportRenderPalette,
        typefaces: ReportTypefaces,
        locale: Locale = Locale.getDefault()
    ) {
        val byHour = hourlyStats.associateBy { it.hour }
        val plotRect = RectF(bounds.left + 64f, bounds.top + 6f, bounds.right - 66f, bounds.bottom - 24f)
        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.surfaceSubtle }
        canvas.drawRoundRect(plotRect, 4f, 4f, trackPaint)

        val colW = plotRect.width() / 24f
        val gap = 2f
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val bandColors = listOf(
            palette.tirVeryHigh,
            palette.tirHigh,
            palette.tirInRange,
            palette.tirLow,
            palette.tirVeryLow
        )

        canvas.save()
        val clip = Path().apply { addRoundRect(plotRect, 4f, 4f, Path.Direction.CW) }
        canvas.clipPath(clip)

        for (hour in 0..23) {
            val stats = byHour[hour] ?: continue
            if (stats.sampleCount <= 0) continue
            val left = plotRect.left + hour * colW + gap * 0.5f
            val right = left + (colW - gap).coerceAtLeast(1f)
            val pcts = listOf(
                stats.tir.veryHighPercent,
                stats.tir.highPercent,
                stats.tir.inRangePercent,
                stats.tir.lowPercent,
                stats.tir.veryLowPercent
            )
            val segmentHeights = computeStackedSegmentLengths(pcts, plotRect.height())
            var top = plotRect.top
            segmentHeights.forEachIndexed { idx, h ->
                if (h > 0.3f) {
                    fillPaint.color = bandColors[idx]
                    canvas.drawRect(left, top, right, top + h, fillPaint)
                    if (palette.isMonochrome && (idx == 0 || idx == 4)) {
                        drawHatchOverlay(canvas, RectF(left, top, right, top + h), 5.5f, withAlpha(Color.WHITE, 190), idx == 4)
                    }
                    top += h
                }
            }
        }
        canvas.restore()

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 0.9f; color = palette.ruleStrong
        }
        canvas.drawRoundRect(plotRect, 4f, 4f, borderPaint)

        // Left Y-axis 100% / 0% reference
        val yPaint = tabularPaint(typefaces.bodyRegular, 11.5f, palette.inkMuted, Paint.Align.RIGHT)
        canvas.drawText(formatLocalePercent(100f, locale = locale), plotRect.left - 8f, plotRect.top + 10f, yPaint)
        canvas.drawText(formatLocalePercent(0f, locale = locale), plotRect.left - 8f, plotRect.bottom, yPaint)

        // Bottom hour labels matching AGP above
        val xPaint = tabularPaint(typefaces.bodyRegular, 12f, palette.inkMuted, Paint.Align.CENTER)
        listOf(0, 6, 12, 18, 24).forEach { h ->
            val x = plotRect.left + (h / 24f) * plotRect.width()
            xPaint.textAlign = when (h) {
                0 -> Paint.Align.LEFT
                24 -> Paint.Align.RIGHT
                else -> Paint.Align.CENTER
            }
            canvas.drawText(String.format(Locale.US, "%02d:00", h), x, plotRect.bottom + 16f, xPaint)
        }
    }

    /**
     * Dual-panel Daily Trend chart:
     * Top 72%: Daily average curve + min–max vertical range whiskers over target range band.
     * Bottom 24%: Aligned daily 5-band TIR stacked bars directly under each date.
     */
    fun drawDailyTrendCompositeChart(
        canvas: Canvas,
        bounds: RectF,
        days: List<DayBreakdown>,
        targets: StatsTargets,
        isMmol: Boolean,
        palette: ReportRenderPalette,
        typefaces: ReportTypefaces,
        formatGlucose: (Float) -> String,
        tirStripLabel: String,
        emptyText: String,
        locale: Locale = Locale.getDefault()
    ) {
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.surface }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f; color = palette.ruleStrong }
        canvas.drawRoundRect(bounds, 6f, 6f, bgPaint)
        canvas.drawRoundRect(bounds, 6f, 6f, borderPaint)

        if (days.isEmpty()) {
            val emptyPaint = tabularPaint(typefaces.bodyRegular, 15f, palette.inkMuted, Paint.Align.CENTER)
            canvas.drawText(emptyText, bounds.centerX(), bounds.centerY(), emptyPaint)
            return
        }

        val sortedDays = days.sortedBy { it.date }
        val plotLeft = bounds.left + 64f
        val plotRight = bounds.right - 22f
        val innerHeight = bounds.height() - 56f
        val trendRect = RectF(plotLeft, bounds.top + 18f, plotRight, bounds.top + 18f + innerHeight * 0.72f)
        val stripRect = RectF(plotLeft, trendRect.bottom + 14f, plotRight, bounds.bottom - 28f)

        val scale = computeNiceAxisTicks(
            dataMinMgDl = sortedDays.minOf { it.minMgDl },
            dataMaxMgDl = sortedDays.maxOf { it.maxMgDl },
            targets = targets,
            isMmol = isMmol
        )

        val n = sortedDays.size
        val slotWidth = trendRect.width() / n.coerceAtLeast(1).toFloat()
        fun xForIndex(i: Int): Float = trendRect.left + (i + 0.5f) * slotWidth
        fun yFor(mgDl: Float): Float {
            val r = ((mgDl - scale.minMgDl) / (scale.maxMgDl - scale.minMgDl)).coerceIn(0f, 1f)
            return trendRect.bottom - r * trendRect.height()
        }

        // Target band
        val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.targetBandFill }
        canvas.drawRect(trendRect.left, yFor(targets.highMgDl), trendRect.right, yFor(targets.lowMgDl), targetPaint)

        // Gridlines & Y labels
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.75f; color = palette.rule }
        val yPaint = tabularPaint(typefaces.bodyRegular, 12.5f, palette.inkMuted, Paint.Align.RIGHT)
        scale.ticksMgDl.forEach { tick ->
            val y = yFor(tick)
            canvas.drawLine(trendRect.left, y, trendRect.right, y, gridPaint)
            canvas.drawText(formatGlucose(tick), trendRect.left - 10f, y + 4.2f, yPaint)
        }

        // Dashed target limits
        val targetLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 1.1f; color = palette.targetLine
            pathEffect = DashPathEffect(floatArrayOf(5f, 4f), 0f)
        }
        canvas.drawLine(trendRect.left, yFor(targets.highMgDl), trendRect.right, yFor(targets.highMgDl), targetLinePaint)
        canvas.drawLine(trendRect.left, yFor(targets.lowMgDl), trendRect.right, yFor(targets.lowMgDl), targetLinePaint)

        // Min–Max whiskers for each day
        val whiskerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (slotWidth * 0.24f).coerceIn(1.5f, 6f)
            color = withAlpha(palette.accent, if (palette.isMonochrome) 75 else 64)
            strokeCap = Paint.Cap.ROUND
        }
        val meanPts = ArrayList<Pair<Float, Float>>(n)
        sortedDays.forEachIndexed { idx, day ->
            val x = xForIndex(idx)
            canvas.drawLine(x, yFor(day.maxMgDl), x, yFor(day.minMgDl), whiskerPaint)
            meanPts += x to yFor(day.averageMgDl)
        }

        // Daily average line
        if (meanPts.size >= 2) {
            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2.6f
                color = palette.agpMedian
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val linePath = Path().apply {
                moveTo(meanPts.first().first, meanPts.first().second)
                meanPts.drop(1).forEach { (x, y) -> lineTo(x, y) }
            }
            canvas.drawPath(linePath, linePaint)
        }

        // Daily average dots (colored by TIR goal status when count <= 35)
        if (n <= 45) {
            val dotRadius = if (n <= 18) 3.8f else 2.6f
            val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.surface }
            sortedDays.forEachIndexed { idx, day ->
                val (x, y) = meanPts[idx]
                dotPaint.color = when {
                    palette.isMonochrome -> palette.ink
                    day.tir.inRangePercent >= 70f -> palette.positive
                    day.tir.inRangePercent >= 50f -> palette.attention
                    else -> palette.caution
                }
                canvas.drawCircle(x, y, dotRadius + 1.2f, ringPaint)
                canvas.drawCircle(x, y, dotRadius, dotPaint)
            }
        }
        canvas.drawRect(trendRect, borderPaint)

        // Bottom aligned TIR stacked strip
        val stripLabelPaint = tabularPaint(typefaces.bodyMedium, 11.5f, palette.inkMuted, Paint.Align.RIGHT)
        canvas.drawText(tirStripLabel, stripRect.left - 10f, stripRect.centerY() + 4f, stripLabelPaint)

        val barGap = if (n > 45) 0.5f else 2f
        val barW = (slotWidth - barGap).coerceAtLeast(1.5f)
        val segPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val colors = listOf(palette.tirVeryHigh, palette.tirHigh, palette.tirInRange, palette.tirLow, palette.tirVeryLow)

        sortedDays.forEachIndexed { idx, day ->
            val left = xForIndex(idx) - barW * 0.5f
            val right = left + barW
            val pcts = listOf(
                day.tir.veryHighPercent,
                day.tir.highPercent,
                day.tir.inRangePercent,
                day.tir.lowPercent,
                day.tir.veryLowPercent
            )
            val segmentHeights = computeStackedSegmentLengths(pcts, stripRect.height())
            var top = stripRect.top
            segmentHeights.forEachIndexed { bIdx, h ->
                if (h > 0.3f) {
                    segPaint.color = colors[bIdx]
                    canvas.drawRect(left, top, right, top + h, segPaint)
                    top += h
                }
            }
        }
        canvas.drawRect(stripRect, borderPaint)

        // X-axis date labels (evenly sampled, max 7 labels so never overlapping)
        val dateFmt = localizedStatsDateFormatter("MMMd", locale)
        val maxLabels = min(n, 7)
        val labelIndices = if (n <= maxLabels) {
            (0 until n).toList()
        } else {
            (0 until maxLabels).map { step ->
                ((step.toFloat() / (maxLabels - 1).toFloat()) * (n - 1)).roundToInt()
            }.distinct()
        }
        val xPaint = tabularPaint(typefaces.bodyRegular, 12f, palette.inkMuted, Paint.Align.CENTER)
        labelIndices.forEach { idx ->
            val x = xForIndex(idx)
            val text = sortedDays[idx].date.format(dateFmt)
            xPaint.textAlign = when {
                idx == 0 && n > 1 -> Paint.Align.LEFT
                idx == n - 1 && n > 1 -> Paint.Align.RIGHT
                else -> Paint.Align.CENTER
            }
            val drawX = when {
                idx == 0 && n > 1 -> stripRect.left
                idx == n - 1 && n > 1 -> stripRect.right
                else -> x
            }
            canvas.drawText(text, drawX, stripRect.bottom + 17f, xPaint)
        }
    }

    /**
     * Draws clean horizontal 5-band TIR breakdown rows (used for Time-of-Day and Day-of-Week).
     */
    fun drawHorizontalTirRows(
        canvas: Canvas,
        bounds: RectF,
        items: List<HorizontalTirRowItem>,
        palette: ReportRenderPalette,
        typefaces: ReportTypefaces,
        formatPercent: (Float) -> String
    ) {
        if (items.isEmpty()) return
        val rowHeight = (bounds.height() / items.size.toFloat()).coerceIn(24f, 44f)
        val labelW = 94f
        val avgW = 74f
        val pctW = 58f
        val barLeft = bounds.left + labelW
        val barRight = (bounds.right - pctW - avgW - 14f).coerceAtLeast(barLeft + 60f)
        val barH = (rowHeight * 0.44f).coerceIn(10f, 16f)

        val labelPaint = tabularPaint(typefaces.bodyMedium, 14f, palette.ink)
        val pctPaint = tabularPaint(typefaces.bodyBold, 14f, palette.ink, Paint.Align.RIGHT)
        val avgPaint = tabularPaint(typefaces.bodyRegular, 13.5f, palette.inkSecondary, Paint.Align.RIGHT)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val colors = listOf(palette.tirVeryLow, palette.tirLow, palette.tirInRange, palette.tirHigh, palette.tirVeryHigh)

        items.forEachIndexed { idx, item ->
            val rowTop = bounds.top + idx * rowHeight
            val cy = rowTop + rowHeight * 0.5f

            canvas.drawText(item.label, bounds.left, cy + 4.8f, labelPaint)

            val barRect = RectF(barLeft, cy - barH * 0.5f, barRight, cy + barH * 0.5f)
            fillPaint.color = palette.surfaceSubtle
            canvas.drawRoundRect(barRect, 3f, 3f, fillPaint)

            if (item.sampleCount > 0) {
                val pcts = listOf(
                    item.tir.veryLowPercent,
                    item.tir.lowPercent,
                    item.tir.inRangePercent,
                    item.tir.highPercent,
                    item.tir.veryHighPercent
                )
                val segmentWidths = computeStackedSegmentLengths(pcts, barRect.width())
                canvas.save()
                val clip = Path().apply { addRoundRect(barRect, 3f, 3f, Path.Direction.CW) }
                canvas.clipPath(clip)
                var x = barRect.left
                segmentWidths.forEachIndexed { bIdx, w ->
                    if (w > 0.4f) {
                        fillPaint.color = colors[bIdx]
                        canvas.drawRect(x, barRect.top, x + w, barRect.bottom, fillPaint)
                        x += w
                    }
                }
                canvas.restore()

                canvas.drawText(formatPercent(item.tir.inRangePercent), bounds.right - avgW - 6f, cy + 4.8f, pctPaint)
                canvas.drawText(item.averageText, bounds.right, cy + 4.8f, avgPaint)
            } else {
                canvas.drawText("—", bounds.right - avgW - 6f, cy + 4.8f, avgPaint)
                canvas.drawText("—", bounds.right, cy + 4.8f, avgPaint)
            }
        }
    }

    /**
     * Draws a crisp GRI 5-zone (A–E) track with marker and Hypo vs Hyper component bar.
     */
    fun drawGriGauge(
        canvas: Canvas,
        bounds: RectF,
        gri: GlycemiaRiskIndex,
        palette: ReportRenderPalette,
        typefaces: ReportTypefaces,
        lowLabel: String,
        highLabel: String
    ) {
        val zoneColors = if (palette.isMonochrome) {
            listOf(
                Color.rgb(220, 220, 220),
                Color.rgb(180, 180, 180),
                Color.rgb(138, 138, 138),
                Color.rgb(92, 92, 92),
                Color.rgb(42, 42, 42)
            )
        } else {
            listOf(
                palette.tirInRange,
                mix(palette.tirInRange, palette.tirHigh, 0.55f),
                palette.tirHigh,
                mix(palette.tirHigh, palette.tirVeryHigh, 0.6f),
                palette.tirVeryHigh
            )
        }

        val trackTop = bounds.top + 6f
        val trackH = 11f
        val gap = 4f
        val blockW = (bounds.width() - gap * 4f) / 5f
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val zoneLabelPaint = tabularPaint(typefaces.bodyMedium, 11f, palette.inkMuted, Paint.Align.CENTER)
        val zones = listOf("A", "B", "C", "D", "E")

        zoneColors.forEachIndexed { idx, col ->
            val left = bounds.left + idx * (blockW + gap)
            fillPaint.color = withAlpha(col, 225)
            canvas.drawRoundRect(RectF(left, trackTop, left + blockW, trackTop + trackH), 3f, 3f, fillPaint)
            canvas.drawText(zones[idx], left + blockW * 0.5f, trackTop + trackH + 14f, zoneLabelPaint)
        }

        // Current GRI score marker
        val markerX = bounds.left + (gri.value.coerceIn(0f, 100f) / 100f) * bounds.width()
        val clampedX = markerX.coerceIn(bounds.left + 7f, bounds.right - 7f)
        val cy = trackTop + trackH * 0.5f
        fillPaint.color = palette.paper
        canvas.drawCircle(clampedX, cy, 8f, fillPaint)
        fillPaint.color = palette.ink
        canvas.drawCircle(clampedX, cy, 4.8f, fillPaint)

        // Hypo vs Hyper component bar below zone labels
        val compTop = trackTop + trackH + 24f
        val compH = 8f
        val compRect = RectF(bounds.left, compTop, bounds.right, compTop + compH)
        fillPaint.color = palette.surfaceSubtle
        canvas.drawRoundRect(compRect, 4f, 4f, fillPaint)

        val lowW = compRect.width() * (gri.hypoComponent.coerceIn(0f, 100f) / 100f)
        val highW = compRect.width() * (gri.hyperComponent.coerceIn(0f, 100f) / 100f)
        canvas.save()
        val clip = Path().apply { addRoundRect(compRect, 4f, 4f, Path.Direction.CW) }
        canvas.clipPath(clip)
        if (lowW > 0.5f) {
            fillPaint.color = palette.tirVeryLow
            canvas.drawRect(compRect.left, compRect.top, compRect.left + lowW, compRect.bottom, fillPaint)
        }
        if (highW > 0.5f) {
            fillPaint.color = palette.tirVeryHigh
            val endX = min(compRect.right, compRect.left + lowW + highW)
            canvas.drawRect(compRect.left + lowW, compRect.top, endX, compRect.bottom, fillPaint)
        }
        canvas.restore()

        val metaPaint = tabularPaint(typefaces.bodyRegular, 12f, palette.inkSecondary)
        canvas.drawText(lowLabel, bounds.left, compRect.bottom + 15f, metaPaint)
        metaPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(highLabel, bounds.right, compRect.bottom + 15f, metaPaint)
    }

    /**
     * Draws a compact, publication-grade daily 24h glucose profile card (used in 2-col × 7-row grid).
     * Features: gap-aware trace breaking, subtle red/amber excursion fills, target range band,
     * Y-axis ticks, and header bar with date, daily avg, TIR%, and miniature stacked TIR bar.
     */
    fun drawDailyMiniProfileCard(
        canvas: Canvas,
        bounds: RectF,
        dayLabel: String,
        dayReadings: List<GlucosePoint>,
        dayBreakdown: DayBreakdown?,
        targets: StatsTargets,
        cadenceMillis: Long,
        isMmol: Boolean,
        palette: ReportRenderPalette,
        typefaces: ReportTypefaces,
        formatGlucose: (Float) -> String,
        formatPercent: (Float) -> String,
        noReadingsText: String
    ) {
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.surface }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.9f; color = palette.ruleStrong }
        canvas.drawRoundRect(bounds, 5f, 5f, bgPaint)
        canvas.drawRoundRect(bounds, 5f, 5f, borderPaint)

        // Header bar inside mini card
        val headerBottom = bounds.top + 27f
        val headerBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.surfaceSubtle }
        canvas.save()
        val cardClip = Path().apply { addRoundRect(bounds, 5f, 5f, Path.Direction.CW) }
        canvas.clipPath(cardClip)
        canvas.drawRect(bounds.left, bounds.top, bounds.right, headerBottom, headerBg)
        canvas.restore()
        canvas.drawLine(bounds.left, headerBottom, bounds.right, headerBottom, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 0.7f; color = palette.rule
        })

        val dayPaint = tabularPaint(typefaces.bodyBold, 14f, palette.ink)
        canvas.drawText(dayLabel, bounds.left + 11f, bounds.top + 18.5f, dayPaint)

        if (dayBreakdown != null && dayBreakdown.readingCount > 0) {
            val miniBarW = 54f
            val miniBarH = 7f
            val miniBarRect = RectF(bounds.right - 10f - miniBarW, bounds.top + 10f, bounds.right - 10f, bounds.top + 10f + miniBarH)
            drawMiniInlineTirBar(canvas, miniBarRect, dayBreakdown.tir, palette)

            val statText = "${formatGlucose(dayBreakdown.averageMgDl)}  ·  ${formatPercent(dayBreakdown.tir.inRangePercent)}"
            val statPaint = tabularPaint(typefaces.bodyMedium, 12.5f, palette.inkSecondary, Paint.Align.RIGHT)
            canvas.drawText(statText, miniBarRect.left - 10f, bounds.top + 18f, statPaint)
        }

        if (dayReadings.isEmpty()) {
            val emptyPaint = tabularPaint(typefaces.bodyRegular, 13f, palette.inkMuted, Paint.Align.CENTER)
            canvas.drawText(noReadingsText, bounds.centerX(), (headerBottom + bounds.bottom) * 0.5f + 4f, emptyPaint)
            return
        }

        val plotRect = RectF(bounds.left + 40f, headerBottom + 8f, bounds.right - 12f, bounds.bottom - 20f)
        val dataMax = max(dayReadings.maxOf { it.value }, targets.highMgDl + 30f)
        val yMin = if (isMmol) 2.0f * MGDL_PER_MMOL else 40f
        val yMax = if (isMmol) {
            (ceil((dataMax / MGDL_PER_MMOL) / 2f) * 2f).coerceAtLeast(14f) * MGDL_PER_MMOL
        } else {
            (ceil(dataMax / 50f) * 50f).coerceAtLeast(250f)
        }

        val zone = ZoneId.systemDefault()
        fun xFor(pt: GlucosePoint): Float {
            val dt = Instant.ofEpochMilli(pt.timestamp).atZone(zone)
            val hour = dt.hour + dt.minute / 60f + dt.second / 3600f
            return plotRect.left + (hour / 24f).coerceIn(0f, 1f) * plotRect.width()
        }
        fun yFor(mgDl: Float): Float {
            val r = ((mgDl - yMin) / (yMax - yMin)).coerceIn(0f, 1f)
            return plotRect.bottom - r * plotRect.height()
        }

        val targetTopY = yFor(targets.highMgDl)
        val targetBottomY = yFor(targets.lowMgDl)

        // Subtle target band fill
        val targetFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.targetBandFill }
        canvas.drawRect(plotRect.left, targetTopY, plotRect.right, targetBottomY, targetFill)

        // Vertical 6h gridlines
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.6f; color = palette.rule }
        for (h in listOf(6, 12, 18)) {
            val x = plotRect.left + (h / 24f) * plotRect.width()
            canvas.drawLine(x, plotRect.top, x, plotRect.bottom, gridPaint)
        }

        // Target high & low reference hairlines
        val targetRule = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 0.9f; color = withAlpha(palette.targetLine, 180)
        }
        canvas.drawLine(plotRect.left, targetTopY, plotRect.right, targetTopY, targetRule)
        canvas.drawLine(plotRect.left, targetBottomY, plotRect.right, targetBottomY, targetRule)

        // Left Y-axis labels (yMax, targetHigh, targetLow — deduplicated if close)
        val yPaint = tabularPaint(typefaces.bodyRegular, 10.5f, palette.inkMuted, Paint.Align.RIGHT)
        val yTicks = mutableListOf(yMax to plotRect.top, targets.highMgDl to targetTopY, targets.lowMgDl to targetBottomY)
        var lastDrawnY = Float.NEGATIVE_INFINITY
        yTicks.forEach { (mgVal, yPos) ->
            if (abs(yPos - lastDrawnY) >= 13f) {
                canvas.drawText(formatGlucose(mgVal), plotRect.left - 5f, yPos + 3.5f, yPaint)
                lastDrawnY = yPos
            }
        }

        // Gap-aware trace segments with subtle low/high excursion shading
        val maxGapMs = max(25L * MINUTE_MS, cadenceMillis * 3L)
        val segments = splitReadingsByGaps(dayReadings, maxGapMs)

        val tracePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.0f
            color = palette.agpMedian
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val lowFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = withAlpha(palette.tirVeryLow, if (palette.isMonochrome) 85 else 95)
        }
        val highFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = withAlpha(palette.tirHigh, if (palette.isMonochrome) 55 else 80)
        }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.agpMedian }

        canvas.save()
        canvas.clipRect(plotRect)
        segments.forEach { seg ->
            if (seg.size == 1) {
                canvas.drawCircle(xFor(seg.first()), yFor(seg.first().value), 2.2f, dotPaint)
                return@forEach
            }
            val linePath = Path()
            val areaPath = Path()
            val firstX = xFor(seg.first())
            val firstY = yFor(seg.first().value)
            linePath.moveTo(firstX, firstY)
            areaPath.moveTo(firstX, targetTopY)
            areaPath.lineTo(firstX, firstY)

            val lowAreaPath = Path()
            lowAreaPath.moveTo(firstX, targetBottomY)
            lowAreaPath.lineTo(firstX, firstY)

            var lastX = firstX
            for (i in 1 until seg.size) {
                val x = xFor(seg[i])
                val y = yFor(seg[i].value)
                linePath.lineTo(x, y)
                areaPath.lineTo(x, y)
                lowAreaPath.lineTo(x, y)
                lastX = x
            }
            areaPath.lineTo(lastX, targetTopY)
            areaPath.close()
            lowAreaPath.lineTo(lastX, targetBottomY)
            lowAreaPath.close()

            // Clip high fill strictly above targetTopY
            canvas.save()
            canvas.clipRect(plotRect.left, plotRect.top, plotRect.right, targetTopY)
            canvas.drawPath(areaPath, highFillPaint)
            canvas.restore()

            // Clip low fill strictly below targetBottomY
            canvas.save()
            canvas.clipRect(plotRect.left, targetBottomY, plotRect.right, plotRect.bottom)
            canvas.drawPath(lowAreaPath, lowFillPaint)
            canvas.restore()

            canvas.drawPath(linePath, tracePaint)
        }
        canvas.restore()

        // Plot frame
        canvas.drawRect(plotRect, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 0.7f; color = palette.ruleStrong
        })

        // Bottom X-axis labels
        val xPaint = tabularPaint(typefaces.bodyRegular, 10.5f, palette.inkMuted, Paint.Align.CENTER)
        listOf(0, 6, 12, 18, 24).forEach { h ->
            val x = plotRect.left + (h / 24f) * plotRect.width()
            xPaint.textAlign = when (h) {
                0 -> Paint.Align.LEFT
                24 -> Paint.Align.RIGHT
                else -> Paint.Align.CENTER
            }
            canvas.drawText(String.format(Locale.US, "%02d", h), x, plotRect.bottom + 13f, xPaint)
        }
    }

    /** Tiny inline 5-band TIR bar used inside daily mini-profile headers and daily outcome table rows. */
    fun drawMiniInlineTirBar(
        canvas: Canvas,
        rect: RectF,
        tir: TimeInRangeBreakdown,
        palette: ReportRenderPalette
    ) {
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.surfaceSubtle }
        canvas.drawRoundRect(rect, 3f, 3f, fillPaint)
        val pcts = listOf(tir.veryLowPercent, tir.lowPercent, tir.inRangePercent, tir.highPercent, tir.veryHighPercent)
        val colors = listOf(palette.tirVeryLow, palette.tirLow, palette.tirInRange, palette.tirHigh, palette.tirVeryHigh)
        val segmentWidths = computeStackedSegmentLengths(pcts, rect.width())

        canvas.save()
        val clip = Path().apply { addRoundRect(rect, 3f, 3f, Path.Direction.CW) }
        canvas.clipPath(clip)
        var x = rect.left
        segmentWidths.forEachIndexed { idx, w ->
            if (w > 0.3f) {
                fillPaint.color = colors[idx]
                canvas.drawRect(x, rect.top, x + w, rect.bottom, fillPaint)
                x += w
            }
        }
        canvas.restore()
    }
}
