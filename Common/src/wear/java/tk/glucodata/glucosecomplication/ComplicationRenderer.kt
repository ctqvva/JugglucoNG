package tk.glucodata.glucosecomplication

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Typeface
import androidx.compose.ui.graphics.toArgb
import tk.glucodata.Applic
import tk.glucodata.GlucosePoint
import tk.glucodata.GlucoseRangeColors
import tk.glucodata.GlucoseValueTone
import tk.glucodata.Natives
import tk.glucodata.NotificationHistorySource
import tk.glucodata.TrendArrowAngle
import kotlin.math.abs

/**
 * Draws the complications the way the app itself draws.
 *
 * The legacy renderer had its own arrow geometry, driven through
 * `Natives.thresholdchange`, so the complication pointed somewhere the app's own
 * arrow never did — the two disagreed on the same reading. It also took its
 * colours from three standalone `Natives.getComplication*Color` settings, which
 * meant the palette the user picked on the phone reached every surface except
 * these.
 *
 * Everything here goes through [TrendArrowAngle] and [GlucoseRangeColors], the
 * same sources the phone and the watch UI use.
 *
 * Sizing note: a SMALL_IMAGE of type PHOTO is drawn edge to edge in its slot,
 * so every bitmap keeps a [CONTENT_INSET] margin. Without it the artwork runs
 * into the slot's rim and, in the arrow's case, came out looking enormous.
 */
internal object ComplicationRenderer {

    /** Wear renders complications on dark backgrounds. */
    private const val DARK = true

    /**
     * How much history the sparkline shows. Short: a complication is a glance,
     * and three hours of one-minute readings packed into a couple of hundred
     * pixels reads as texture rather than as a shape.
     */
    const val SPARK_WINDOW_MS = 90L * 60L * 1000L

    /**
     * Margin around a PHOTO image. Faces crop these to the slot shape, usually a
     * circle, so the corners are lost — but only just: the inscribed square of a
     * circle needs about 15% off each side, and more than that only makes the
     * artwork small.
     */
    private const val PHOTO_INSET = 0.11f

    /**
     * Margin around an ICON (MonochromaticImage). Faces scale these to the slot
     * themselves rather than cropping, so built-in padding is wasted space —
     * which is why the small arrow and value slots came out tiny.
     */
    private const val ICON_INSET = 0.03f

    /**
     * Icons are tinted by the watch face, so their own colour is only a mask.
     * Drawing them in the range colour left them half-transparent and off-tone
     * next to every other complication on the face.
     */
    const val ICON_TINT = 0xFFFFFFFF.toInt()

    /**
     * Scratch state, one set per thread. Complication services, the watch face and the tile
     * all draw through this object from different threads, and a draw resets and reconfigures
     * the paint between measuring and drawing, so a shared one let one caller change another's
     * text size mid-draw.
     */
    private val threadPaint = ThreadLocal.withInitial { Paint(Paint.ANTI_ALIAS_FLAG) }
    private val threadBounds = ThreadLocal.withInitial { Rect() }
    private val paint: Paint get() = threadPaint.get()!!
    private val bounds: Rect get() = threadBounds.get()!!

    private fun neutral(): Int = 0xFFE3E2DE.toInt()

    fun isMmol(): Boolean = runCatching { Applic.unit == 1 }.getOrDefault(false)

    private fun threshold(source: () -> Float, fallback: Float): Float =
        runCatching(source).getOrNull()?.takeIf { it.isFinite() && it > 0f } ?: fallback

    /**
     * Colour for a value: neutral unless the user asked for range colouring,
     * exactly as the watch's own readouts decide it.
     */
    fun valueColor(value: Float, isMmol: Boolean): Int = GlucoseValueTone.valueColorArgb(
        value = value,
        isDark = DARK,
        isMmol = isMmol,
        targetLow = threshold(Natives::targetlow, GlucoseRangeColors.defaultLow(isMmol)),
        targetHigh = threshold(Natives::targethigh, GlucoseRangeColors.defaultHigh(isMmol)),
        veryLowThreshold = threshold(Natives::alarmverylow, GlucoseRangeColors.defaultVeryLow(isMmol)),
        veryHighThreshold = threshold(Natives::alarmveryhigh, GlucoseRangeColors.defaultVeryHigh(isMmol)),
        fallbackArgb = neutral(),
    )

    /** Band colour for a value, or the neutral tone while it is in range. */
    fun bandColor(value: Float, isMmol: Boolean): Int = GlucoseRangeColors.colorForValue(
        value,
        threshold(Natives::targetlow, GlucoseRangeColors.defaultLow(isMmol)),
        threshold(Natives::targethigh, GlucoseRangeColors.defaultHigh(isMmol)),
        threshold(Natives::alarmverylow, GlucoseRangeColors.defaultVeryLow(isMmol)),
        threshold(Natives::alarmveryhigh, GlucoseRangeColors.defaultVeryHigh(isMmol)),
        neutral(),
        DARK,
        isMmol,
    )

    private fun bitmap(width: Int, height: Int): Pair<Bitmap, Canvas> {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return bmp to Canvas(bmp)
    }

    // ------------------------------------------------------------------ arrow

    /**
     * The app's trend arrow, at [TrendArrowAngle]'s rotation and in the same
     * proportions the Compose renderer uses, so a glance at the watch face and a
     * glance at the app agree.
     */
    @JvmOverloads
    fun arrowBitmap(size: Int, rateMgdlPerMin: Float, color: Int, icon: Boolean = true): Bitmap {
        val (bmp, canvas) = bitmap(size, size)
        val inset = size * (if (icon) ICON_INSET else PHOTO_INSET)
        drawArrow(canvas, size - inset * 2f, size - inset * 2f, rateMgdlPerMin, color, inset, inset)
        return bmp
    }

    /**
     * Arrow with the reading's time underneath — the compact slot the watch
     * faces put next to the value.
     */
    @JvmOverloads
    fun arrowWithTimeBitmap(
        size: Int,
        rateMgdlPerMin: Float,
        timeMillis: Long,
        color: Int,
        icon: Boolean = true,
    ): Bitmap {
        val (bmp, canvas) = bitmap(size, size)
        val inset = size * (if (icon) ICON_INSET else PHOTO_INSET)
        val content = size - inset * 2f
        // The arrow takes three quarters of the height; the time is a caption
        // under it, not a second line competing with it.
        val arrowBox = content * 0.74f
        drawArrow(
            canvas, arrowBox, arrowBox, rateMgdlPerMin, color,
            inset + (content - arrowBox) / 2f, inset,
        )
        drawTimeLabel(canvas, size.toFloat(), inset + content * 0.98f, timeMillis, color, size * 0.21f)
        return bmp
    }

    private fun drawTimeLabel(
        canvas: Canvas,
        width: Float,
        baselineY: Float,
        timeMillis: Long,
        color: Int,
        /** Explicit, because a wide chart and a square icon need very
         *  different captions and neither follows from the bitmap width. */
        textSize: Float,
    ) {
        if (timeMillis <= 0L) return
        val text = runCatching {
            android.text.format.DateFormat.getTimeFormat(Applic.app).format(java.util.Date(timeMillis))
        }.getOrNull() ?: return
        paint.reset()
        paint.isAntiAlias = true
        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER
        paint.color = color
        paint.alpha = 0xB4
        paint.textSize = textSize
        canvas.drawText(text, width / 2f, baselineY, paint)
    }

    /** The reading's time alone, as an icon beside a value the text carries. */
    fun timeBitmap(size: Int, timeMillis: Long, color: Int): Bitmap {
        val (bmp, canvas) = bitmap(size, size)
        val inset = size * ICON_INSET
        drawFittedText(
            canvas,
            runCatching {
                android.text.format.DateFormat.getTimeFormat(Applic.app)
                    .format(java.util.Date(timeMillis))
            }.getOrNull() ?: return bmp,
            color, inset, inset, size - inset * 2f, size - inset * 2f,
        )
        return bmp
    }

    fun drawArrow(
        canvas: Canvas,
        width: Float,
        height: Float,
        rateMgdlPerMin: Float,
        color: Int,
        offsetX: Float = 0f,
        offsetY: Float = 0f,
    ) {
        val cx = offsetX + width / 2f
        val cy = offsetY + height / 2f
        val span = minOf(width, height)
        // Mirrors TrendArrowCanvas: a double head past 2 mg/dL/min, the same
        // stroke weight and head proportions, scaled a little with speed.
        val speed = abs(rateMgdlPerMin)
        val showDouble = speed > 2f
        val scale = 1f + (speed * 0.12f).coerceAtMost(0.5f)
        val strokeWidth = span * 0.12f
        val headSpan = span * 0.55f
        val headDepth = headSpan / 2f
        val gap = headDepth * 0.5f
        // Bounded so a fast rate cannot push the head past the content box.
        val arrowLen = (span * (if (showDouble) 0.35f else 0.6f) * scale)
            .coerceAtMost(span * (if (showDouble) 0.42f else 0.72f))
        val totalLen = if (showDouble) arrowLen + gap + headDepth else arrowLen

        paint.reset()
        paint.isAntiAlias = true
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = strokeWidth
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        paint.color = color

        canvas.save()
        canvas.rotate(TrendArrowAngle.rotationDegrees(rateMgdlPerMin), cx, cy)
        val startX = cx - totalLen / 2f
        val tipX = startX + arrowLen
        val wingX = tipX - headDepth
        val path = Path().apply {
            moveTo(startX, cy)
            lineTo(tipX, cy)
            moveTo(wingX, cy - headSpan / 2f)
            lineTo(tipX, cy)
            lineTo(wingX, cy + headSpan / 2f)
            if (showDouble) {
                val secondTipX = tipX + gap + headDepth
                val secondWingX = secondTipX - headDepth
                moveTo(secondWingX, cy - headSpan / 2f)
                lineTo(secondTipX, cy)
                lineTo(secondWingX, cy + headSpan / 2f)
            }
        }
        canvas.drawPath(path, paint)
        canvas.restore()
    }

    // ------------------------------------------------------------------ value

    /** The number alone, sized to the slot. */
    @JvmOverloads
    fun valueBitmap(
        size: Int,
        text: String,
        value: Float,
        isMmol: Boolean,
        color: Int = valueColor(value, isMmol),
        icon: Boolean = true,
    ): Bitmap {
        val (bmp, canvas) = bitmap(size, size)
        val inset = size * (if (icon) ICON_INSET else PHOTO_INSET)
        drawFittedText(
            canvas, text, color,
            inset, inset, size - inset * 2f, size - inset * 2f,
        )
        return bmp
    }

    /**
     * The value with its time beneath it — the form that says not just what the
     * reading is but whether it is still current.
     */
    @JvmOverloads
    fun valueWithTimeBitmap(
        size: Int,
        text: String,
        value: Float,
        timeMillis: Long,
        isMmol: Boolean,
        color: Int = valueColor(value, isMmol),
        icon: Boolean = false,
    ): Bitmap {
        val (bmp, canvas) = bitmap(size, size)
        val inset = size * (if (icon) ICON_INSET else PHOTO_INSET)
        val content = size - inset * 2f
        drawFittedText(canvas, text, color, inset, inset, content, content * 0.66f)
        drawTimeLabel(canvas, size.toFloat(), inset + content * 0.98f, timeMillis, color, size * 0.21f)
        return bmp
    }

    /** Value with the arrow beside it, for the wider compact slots. */
    @JvmOverloads
    fun valueWithArrowBitmap(
        size: Int,
        text: String,
        value: Float,
        rate: Float,
        isMmol: Boolean,
        color: Int = valueColor(value, isMmol),
        icon: Boolean = false,
    ): Bitmap {
        val (bmp, canvas) = bitmap(size, size)
        val inset = size * (if (icon) ICON_INSET else PHOTO_INSET)
        val content = size - inset * 2f
        // Value on top, arrow beneath: side by side in a round slot leaves both
        // small, because the pair has to fit the slot's width at its narrowest.
        val valueHeight = content * 0.60f
        drawFittedText(canvas, text, color, inset, inset, content, valueHeight)
        val arrowBox = content * 0.34f
        drawArrow(
            canvas, arrowBox, arrowBox, rate, color,
            inset + (content - arrowBox) / 2f,
            inset + content - arrowBox,
        )
        return bmp
    }

    /**
     * Fits [text] to a box by measuring it rather than guessing a size, so a
     * three-digit mg/dL reading and a 4.5 mmol one both fill their slot.
     *
     * Centred on the font's own metrics and advance width, not on the tight ink
     * box. A value like "5,1" has a comma that descends and sits to one side, so
     * centring its ink box put the digits visibly off-centre and left the glyph
     * looking misaligned in the slot.
     */
    private fun drawFittedText(
        canvas: Canvas,
        text: String,
        color: Int,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
    ) {
        if (text.isEmpty() || width <= 0f || height <= 0f) return
        paint.reset()
        paint.isAntiAlias = true
        paint.style = Paint.Style.FILL
        paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        paint.textAlign = Paint.Align.CENTER
        paint.color = color

        // Start from the box height and shrink until both dimensions fit. Cap
        // the cap-height at the box so a short string cannot overshoot.
        paint.textSize = height
        val metrics = paint.fontMetrics
        val glyphHeight = (metrics.descent - metrics.ascent).coerceAtLeast(1f)
        var size = height * (height / glyphHeight)
        paint.textSize = size
        val advance = paint.measureText(text)
        if (advance > width) {
            size *= width / advance
            paint.textSize = size
        }

        // Vertical centre from the metrics: the visual middle of a line sits
        // halfway between ascent and descent, not at the ink box's centre.
        val centred = paint.fontMetrics
        val baseline = top + height / 2f - (centred.ascent + centred.descent) / 2f
        canvas.drawText(text, left + width / 2f, baseline, paint)
    }

    /** How wide [text] draws when fitted to [height], for laying a row out. */
    private fun measuredWidth(text: String, height: Float): Float {
        if (text.isEmpty() || height <= 0f) return 0f
        paint.reset()
        paint.isAntiAlias = true
        paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        paint.textSize = height
        val metrics = paint.fontMetrics
        val glyphHeight = (metrics.descent - metrics.ascent).coerceAtLeast(1f)
        paint.textSize = height * (height / glyphHeight)
        return paint.measureText(text)
    }

    /** A blank of the right shape, for a slot with nothing to show. */
    fun noValueBitmap(size: Int): Bitmap = bitmap(size, size).first

    // -------------------------------------------------------------- sparkline

    // One refresh asks every complication to redraw, and each was reading three
    // hours of history for itself. They are all drawing the same window at the
    // same instant, so the read is shared for a few seconds.
    private const val SPARK_CACHE_MS = 5_000L
    private data class SparkCacheKey(val sensor: String?, val isMmol: Boolean, val raw: Boolean, val windowMs: Long)
    private data class SparkCacheEntry(val at: Long, val points: List<GlucosePoint>)
    private val sparkCache = mutableMapOf<SparkCacheKey, SparkCacheEntry>()
    private val sparkCacheLock = Any()
    private var sparkGeneration = 0L

    internal data class SparkSeries(
        val points: List<GlucosePoint>,
        val peerColor: Int? = null,
        val forecast: List<tk.glucodata.data.prediction.GlucosePredictionPoint> = emptyList(),
        val palette: tk.glucodata.ui.WearTracePalette? = null,
    )

    fun invalidateSparkCache() = synchronized(sparkCacheLock) {
        sparkCache.clear()
        sparkGeneration++
    }

    /**
     * A plausible curve for the complication picker, which asks for preview
     * data before this app necessarily has any history. Answering null there
     * removes the app from the picker entirely.
     */
    private fun syntheticPoints(
        isMmol: Boolean, windowMs: Long = SPARK_WINDOW_MS, now: Long = System.currentTimeMillis(),
    ): List<GlucosePoint> {
        val step = windowMs / 36
        val mid = if (isMmol) 6.4f else 115f
        val swing = if (isMmol) 1.6f else 29f
        return (0..36).map { index ->
            val phase = index / 36f * 2f * Math.PI.toFloat()
            val value = mid + swing * kotlin.math.sin(phase * 1.6f) * (0.55f + 0.45f * index / 36f)
            GlucosePoint(now - windowMs + index * step, value, value)
        }
    }

    /**
     * Recent history for the sparkline, or empty when there is too little.
     *
     * Smoothed with the user's own setting. These read history directly rather
     * than through WearGlucoseStore, which is where the app's screens get their
     * smoothing, so the complications and the watch face were drawing the raw
     * trace beside a smoothed one in the app.
     */
    fun sparkPoints(isMmol: Boolean): List<GlucosePoint> =
        sparkPoints(isMmol, tk.glucodata.ui.WearSensorSelection.resolve())

    private fun sparkPoints(
        isMmol: Boolean, sensor: String?, windowMs: Long = SPARK_WINDOW_MS,
        now: Long = System.currentTimeMillis(),
    ): List<GlucosePoint> {
        val lane = primaryLane(sensor)
        val key = SparkCacheKey(sensor, isMmol, lane, windowMs)
        val generation = synchronized(sparkCacheLock) {
            sparkCache.entries.removeAll { now - it.value.at !in 0 until SPARK_CACHE_MS }
            sparkCache[key]?.let { return it.points }
            sparkGeneration
        }
        val from = now - windowMs
        val points = runCatching {
            val history = NotificationHistorySource.getDisplayHistory(from, isMmol, sensor)
                .filter { it.timestamp in from..now }
            // Use each selected sensor's own calibration, just as the Wear chart does.
            tk.glucodata.ui.WearGlucoseStore.calibrate(history, sensor, lane, isMmol)
                .mapNotNull { point ->
                    val laneValue = if (lane) {
                        point.rawValue.takeIf { it.isFinite() && it > 0f } ?: point.value
                    } else {
                        point.value
                    }
                    val sealed = point.sealedDisplayValue.takeIf { it.isFinite() && it > 0.1f }
                    val value = laneValue.takeIf { it.isFinite() && it > 0f } ?: sealed
                    if (value != null && value.isFinite() && value > 0f) {
                        GlucosePoint(point.timestamp, value, point.rawValue).also {
                            it.sealedDisplayValue = point.sealedDisplayValue
                            it.sealedDisplayViewMode = point.sealedDisplayViewMode
                        }
                    } else {
                        null
                    }
                }
        }.getOrDefault(emptyList())
        val smoothed = applySealedSparkValues(smooth(points))
        synchronized(sparkCacheLock) {
            if (generation == sparkGeneration) sparkCache[key] = SparkCacheEntry(now, smoothed)
        }
        return smoothed
    }

    /** One independently loaded lane per selected sensor; never merge their points. */
    internal fun selectedSparkSeries(
        selected: List<String>,
        colors: Map<String, Int>,
        load: (String) -> List<GlucosePoint>,
    ): List<SparkSeries> = selected.mapIndexedNotNull { index, sensor ->
        val points = load(sensor)
        if (points.size < 2) null else SparkSeries(
            points,
            if (index == 0) null else tk.glucodata.SensorVisuals.blendArgb(
                colors[sensor] ?: tk.glucodata.ui.WearSensorSelection.colorOf(sensor, colors) ?: neutral(),
                neutral(), 0.46f,
            ),
        )
    }

    private fun sparkSeries(
        isMmol: Boolean, selectedSensors: List<String>?, windowMs: Long = SPARK_WINDOW_MS,
        now: Long = System.currentTimeMillis(),
    ): List<SparkSeries> {
        if (!selectedSensors.isNullOrEmpty()) {
            val colors = tk.glucodata.SensorVisuals.distinctColorArgbMap(selectedSensors)
            return selectedSparkSeries(selectedSensors, colors) { sparkPoints(isMmol, it, windowMs, now) }
        }
        val sensor = if (selectedSensors == null) tk.glucodata.ui.WearSensorSelection.resolve() else null
        val points = sparkPoints(isMmol, sensor, windowMs, now)
        return points.takeIf { it.size >= 2 }?.let { listOf(SparkSeries(it)) }.orEmpty()
    }

    /** A peer-only curve is fine for a trace-only slot, never under a primary value. */
    internal fun canRenderSparkSeries(series: List<SparkSeries>, requirePrimary: Boolean): Boolean =
        series.isNotEmpty() && (!requirePrimary || series.any { it.peerColor == null })


    /**
     * Overlays sealed display values onto [GlucosePoint.value] after smoothing so
     * frozen historical readings are drawn verbatim and do not smear neighbors.
     */
    internal fun applySealedSparkValues(points: List<GlucosePoint>): List<GlucosePoint> {
        if (points.isEmpty()) return points
        if (points.none { it.sealedDisplayValue.isFinite() && it.sealedDisplayValue > 0.1f }) return points
        return points.map { point ->
            val sealed = point.sealedDisplayValue.takeIf { it.isFinite() && it > 0.1f } ?: return@map point
            if (point.value == sealed) {
                point
            } else {
                GlucosePoint(point.timestamp, sealed, point.rawValue).also {
                    it.sealedDisplayValue = point.sealedDisplayValue
                    it.sealedDisplayViewMode = point.sealedDisplayViewMode
                }
            }
        }
    }

    /**
     * True when the sensor's view mode puts the raw lane first.
     *
     * The trace plotted the auto lane unconditionally while the value beside it
     * came from the primary one, so in a raw mode the two described different
     * readings — and the colouring followed the lane nobody was looking at, so
     * a low value could sit above a plainly in-range curve.
     */
    private fun primaryLane(sensor: String?): Boolean = runCatching {
        val mode = tk.glucodata.CurrentDisplaySource.resolveViewModeForSensor(sensor)
        mode == 1 || mode == 3
    }.getOrDefault(false)

    /** The user's smoothing, applied exactly as the watch's own store applies it. */
    private fun smooth(points: List<GlucosePoint>): List<GlucosePoint> {
        val context = Applic.app ?: return points
        val minutes = runCatching {
            tk.glucodata.DataSmoothing.graphSmoothingMinutes(context)
        }.getOrDefault(0)
        val collapseMinutes = runCatching {
            tk.glucodata.DataSmoothing.graphCollapseMinutes(context)
        }.getOrDefault(0)
        if (minutes <= 0 && collapseMinutes <= 0) return points
        return runCatching {
            tk.glucodata.GlucoseSmoothing.smooth(
                points = points,
                smoothingMinutes = minutes,
                collapseMinutes = collapseMinutes,
                timestamp = { it.timestamp },
                value = { it.value },
                rawValue = { it.rawValue },
                withValues = { point, auto, raw ->
                    GlucosePoint(point.timestamp, auto, raw).also {
                        it.sealedDisplayValue = point.sealedDisplayValue
                        it.sealedDisplayViewMode = point.sealedDisplayViewMode
                    }
                },
            )
        }.getOrDefault(points)
    }

    /**
     * The trace with any combination of value, arrow and time over it.
     *
     * Four complications share this: trace alone, and the trace with a value,
     * with a value and arrow, or with all three. Which parts are drawn is the
     * caller's choice rather than four near-identical renderers.
     */
    @JvmOverloads
    fun chartBitmap(
        width: Int,
        height: Int,
        isMmol: Boolean,
        valueText: String? = null,
        value: Float = Float.NaN,
        rate: Float = Float.NaN,
        timeMillis: Long = 0L,
        showArrow: Boolean = false,
        showTime: Boolean = false,
        inset: Boolean = true,
        allowSynthetic: Boolean = false,
        selectedSensors: List<String>? = null,
        requirePrimarySeries: Boolean = false,
    ): Bitmap? {
        val loaded = sparkSeries(isMmol, selectedSensors)
        val series = if (canRenderSparkSeries(loaded, requirePrimarySeries)) loaded
            else if (allowSynthetic) listOf(SparkSeries(syntheticPoints(isMmol)))
            else return null
        if (width <= 0 || height <= 0) return null

        val (bmp, canvas) = bitmap(width, height)
        val marginX = if (inset) width * PHOTO_INSET else 0f
        val marginY = if (inset) height * PHOTO_INSET else 0f
        val contentW = width - marginX * 2f
        val contentH = height - marginY * 2f
        val color = valueColor(value, isMmol)

        // The header takes a share of the height only when there is something
        // to put in it. With nothing above or below, the trace would run the
        // full height of the box and read as a wall, so it is inset a little
        // instead — the breathing room the header would otherwise have given.
        val hasHeader = valueText != null
        val headerH = if (hasHeader) contentH * 0.30f else 0f
        val timeH = if (showTime) contentH * 0.11f else 0f
        val squish = if (!hasHeader && !showTime) contentH * 0.13f else 0f
        val chartTop = marginY + headerH + squish
        val chartH = contentH - headerH - timeH - squish * 2f

        canvas.save()
        canvas.translate(marginX, chartTop)
        val now = System.currentTimeMillis()
        drawSparkSeries(
            canvas, contentW, chartH, series, isMmol, now - SPARK_WINDOW_MS, now,
            // Let the band reach the bitmap's own edges.
            floatArrayOf(marginX, chartTop, marginX, height - chartTop - chartH),
        )
        canvas.restore()

        if (hasHeader) {
            // Value dominant, arrow tucked against it rather than pinned to the
            // far edge, and both centred as one group. Sizing the arrow off the
            // header height and pushing it right made it compete with the value.
            val arrowBox = if (showArrow) headerH * 0.58f else 0f
            val gap = if (showArrow) headerH * 0.10f else 0f
            val valueW = measuredWidth(valueText!!, headerH) .coerceAtMost(contentW - arrowBox - gap)
            val groupW = valueW + gap + arrowBox
            val groupX = marginX + (contentW - groupW) / 2f
            drawFittedText(canvas, valueText, color, groupX, marginY, valueW, headerH)
            if (showArrow) {
                drawArrow(
                    canvas, arrowBox, arrowBox, rate, color,
                    groupX + valueW + gap, marginY + (headerH - arrowBox) / 2f,
                )
            }
        }
        if (showTime) {
            // Smallest of the three, and measured off the box height so a wide
            // chart does not get a caption sized from its length.
            drawTimeLabel(
                canvas, width.toFloat(), marginY + contentH * 0.99f, timeMillis, color,
                timeH * 0.92f,
            )
        }
        return bmp
    }

    /**
     * A sparkline of the last [SPARK_WINDOW_MS], banded by range the way the
     * charts are, with the value over it.
     *
     * Returns null when there is nothing worth drawing, so the caller can offer
     * no data rather than an empty box.
     */
    fun sparklineBitmap(
        width: Int,
        height: Int,
        isMmol: Boolean,
        valueText: String? = null,
        value: Float = Float.NaN,
        inset: Boolean = true,
        allowSynthetic: Boolean = false,
    ): Bitmap? {
        val points = sparkPoints(isMmol).takeIf { it.size >= 2 }
            ?: if (allowSynthetic) syntheticPoints(isMmol) else emptyList()
        if (points.size < 2 || width <= 0 || height <= 0) return null
        val (bmp, canvas) = bitmap(width, height)
        val marginX = if (inset) width * PHOTO_INSET else 0f
        val marginY = if (inset) height * PHOTO_INSET else 0f
        val now = System.currentTimeMillis()

        // The value sits above the trace rather than on it: overlaid text at
        // complication size buries the shape it is meant to accompany.
        val labelHeight = if (valueText != null) (height - marginY * 2f) * 0.42f else 0f
        val chartTop = marginY + labelHeight
        val chartHeight = height - marginY - chartTop
        canvas.save()
        canvas.translate(marginX, chartTop)
        drawSparkline(
            canvas, width - marginX * 2f, chartHeight, points, isMmol,
            now - SPARK_WINDOW_MS, now,
        )
        canvas.restore()

        if (valueText != null) {
            drawFittedText(
                canvas, valueText, valueColor(value, isMmol),
                marginX, marginY, width - marginX * 2f, labelHeight * 0.86f,
            )
        }
        return bmp
    }

    /**
     * @param bandBleed how far past each edge of the plot the target band may
     *        spread, as [left, top, right, bottom]. The band is a background,
     *        so it should reach the edge of the bitmap; stopping it at the
     *        plot's inset made it read as a floating rectangle whenever a limit
     *        fell outside the fitted range and was clamped to the plot edge.
     */
    @JvmOverloads
    fun drawSparkline(
        canvas: Canvas,
        width: Float,
        height: Float,
        points: List<GlucosePoint>,
        isMmol: Boolean,
        from: Long,
        to: Long,
        bandBleed: FloatArray = FloatArray(4),
        strokeWidth: Float? = null,
    ) {
        drawSparkSeries(canvas, width, height, listOf(SparkSeries(points)), isMmol, from, to, bandBleed)
    }

    /** Picker preview or an existing actual-history fallback, in the same WFF geometry. */
    internal fun bundledChartFallbackBitmap(
        isMmol: Boolean, selectedSensors: List<String>,
        allowSynthetic: Boolean = false, now: Long = System.currentTimeMillis(),
    ): Bitmap? {
        val loaded = sparkSeries(isMmol, selectedSensors, BUNDLED_CHART_WINDOW_MS, now)
        return bundledChartBitmap(loaded, now, isMmol)
            ?: if (allowSynthetic) bundledChartBitmap(
                listOf(SparkSeries(syntheticPoints(isMmol, BUNDLED_CHART_WINDOW_MS, now))), now, isMmol,
            ) else null
    }

    internal data class BundledChartEndpoint(val fraction: Float, val faceY: Float)
    internal data class BundledChartAxis(val left: Float, val right: Float)

    /**
     * Use the whole linear time axis unless an actual newest-sample dot would
     * be cropped by the round bezel. All sensors share this one axis, even
     * when a stale peer is near the left or a forecast reaches the right rim.
     * Reserve only what is needed for measured endpoints; older history and
     * forecast lines may run naturally into the physical screen edge.
     */
    internal fun bundledChartAxis(width: Float, endpoints: List<BundledChartEndpoint>): BundledChartAxis {
        if (width <= 0f || endpoints.isEmpty()) return BundledChartAxis(0f, 0f)
        val center = width / 2f
        val radius = (center - BUNDLED_CHART_ENDPOINT_CLEARANCE).coerceAtLeast(0f)
        val limits = endpoints.map { endpoint ->
            val dy = endpoint.faceY - center
            val inset = center - kotlin.math.sqrt((radius * radius - dy * dy).coerceAtLeast(0f))
            endpoint.fraction.coerceIn(0f, 1f) to inset
        }
        // A sufficiently inset symmetric axis would always protect every dot.
        // Instead compute the smallest necessary left margin assuming that
        // worst-case right margin, then the right margin with that left fixed.
        val maximum = limits.maxOf { it.second }
        val left = limits.maxOf { (fraction, inset) ->
            if (fraction < 1f) (inset - (width - maximum) * fraction) / (1f - fraction) else 0f
        }.coerceIn(0f, maximum)
        val right = limits.maxOf { (fraction, inset) ->
            if (fraction > 0f) (left * (1f - fraction) + width * fraction - (width - inset)) / fraction else 0f
        }.coerceIn(0f, maximum)
        return BundledChartAxis(left, right)
    }

    /** Match the fixed WFF viewport instead of stretching the generic square photo. */
    internal fun bundledChartBitmap(series: List<SparkSeries>, now: Long, isMmol: Boolean): Bitmap? {
        val width = BUNDLED_CHART_WIDTH
        val height = BUNDLED_CHART_HEIGHT
        val from = now - BUNDLED_CHART_WINDOW_MS
        val futureLimit = now + BUNDLED_CHART_WINDOW_MS / 4
        val visible = series.mapNotNull { lane ->
            val points = lane.points.filter { it.timestamp in from..now && it.value.isFinite() && it.value > 0f }
            if (points.size < 2) null else lane.copy(
                points = points,
                forecast = lane.forecast.filter { it.timestamp <= futureLimit },
            )
        }
        if (visible.isEmpty()) return null
        val end = maxOf(now, visible.maxOfOrNull { it.forecast.lastOrNull()?.timestamp ?: now } ?: now)
        val (bmp, canvas) = bitmap(width, height)
        val insetTop = BUNDLED_CHART_PLOT_INSET_TOP
        canvas.save()
        canvas.translate(0f, insetTop)
        // The range band spans the full round face. The time axis reaches the
        // bezel too, with only the minimum safety space for measured dots.
        val insetBottom = BUNDLED_CHART_PLOT_INSET_BOTTOM
        drawSparkSeries(canvas, width.toFloat(), height - insetTop - insetBottom, visible, isMmol, from, end,
            bandBleed = floatArrayOf(0f, insetTop, 0f, insetBottom), strokeWidth = 3f,
            bandAlpha = 0x14, bandEdgeFadePx = 4f, bundledFace = true)
        canvas.restore()
        return bmp
    }

    private fun drawSparkSeries(
        canvas: Canvas,
        width: Float,
        height: Float,
        series: List<SparkSeries>,
        isMmol: Boolean,
        from: Long,
        to: Long,
        bandBleed: FloatArray = FloatArray(4),
        strokeWidth: Float? = null,
        bandAlpha: Int = 0x1A,
        bandEdgeFadePx: Float = 0f,
        bundledFace: Boolean = false,
    ) {
        val points = series.flatMap { it.points }
        if (points.size < 2 || width <= 0f || height <= 0f) return
        val low = threshold(Natives::targetlow, GlucoseRangeColors.defaultLow(isMmol))
        val high = threshold(Natives::targethigh, GlucoseRangeColors.defaultHigh(isMmol))

        // The app's own chart numbers, not approximations of them: fit to the
        // data, but never to a span narrower than MIN_SPAN, or a calm hour of
        // readings is amplified into a mountain range. This is what made the
        // complication look nothing like the chart in the app.
        val forecasts = series.flatMap { it.forecast }
        var minValue = minOf(points.minOf { it.value }, forecasts.minOfOrNull { it.value } ?: Float.MAX_VALUE)
        var maxValue = maxOf(points.maxOf { it.value }, forecasts.maxOfOrNull { it.value } ?: -Float.MAX_VALUE)
        val minSpan = if (isMmol) 3f else 54f
        if (maxValue - minValue < minSpan) {
            val mid = (maxValue + minValue) / 2f
            minValue = mid - minSpan / 2f
            maxValue = mid + minSpan / 2f
        }
        val pad = ((maxValue - minValue) * 0.12f).coerceAtLeast(if (isMmol) 0.4f else 8f)
        val bottom = minValue - pad
        val range = (maxValue - minValue + pad * 2f).coerceAtLeast(0.1f)
        val duration = (to - from).toFloat().coerceAtLeast(1f)

        fun y(value: Float) = height - ((value - bottom) / range) * height
        val axis = if (bundledFace) bundledChartAxis(width, series.mapNotNull { lane ->
            lane.points.lastOrNull()?.let { newest ->
                BundledChartEndpoint(
                    (newest.timestamp - from) / duration,
                    BUNDLED_CHART_FACE_TOP + BUNDLED_CHART_PLOT_INSET_TOP + y(newest.value),
                )
            }
        }) else BundledChartAxis(0f, 0f)
        fun x(timestamp: Long) = axis.left + ((timestamp - from) / duration) * (width - axis.left - axis.right)

        paint.reset()
        paint.isAntiAlias = true

        // Target band, filled, spanning the full width. Clamped to the box so a
        // limit that falls outside the fitted range still shades everything on
        // its side rather than being skipped.
        paint.style = Paint.Style.FILL
        // The app draws this at 6% alpha; at 19% it read as a green slab.
        // A complication-sized chart needs a little more than the app's
        // full-screen chart to read at a glance, so about 10% here.
        paint.color = (GlucoseRangeColors.targetBackground(DARK) and 0x00FFFFFF) or (bandAlpha shl 24)
        // A limit outside the fitted range bleeds to the bitmap edge rather
        // than stopping at the plot's, so the band reads as shading behind the
        // trace and never as a box drawn in the middle of the slot.
        val highY = y(high)
        val lowY = y(low)
        val bandTop = if (highY <= 0f) -bandBleed[1] else highY
        val bandBottom = if (lowY >= height) height + bandBleed[3] else lowY
        if (bandBottom > bandTop) {
            // Feather only actual visible thresholds, never a clipped plot edge.
            // Keep the entire fade inside the target band, even for narrow bands.
            val fade = bandEdgeFadePx.coerceAtMost((bandBottom - bandTop) / 3f)
            val fadeTop = if (highY > 0f) fade else 0f
            val fadeBottom = if (lowY < height) fade else 0f
            if (fadeTop > 0f || fadeBottom > 0f) {
                val color = paint.color
                val transparent = color and 0x00FFFFFF
                val positions = mutableListOf(0f)
                val colors = mutableListOf(if (fadeTop > 0f) transparent else color)
                if (fadeTop > 0f) {
                    positions += fadeTop / (bandBottom - bandTop)
                    colors += color
                }
                if (fadeBottom > 0f) {
                    positions += 1f - fadeBottom / (bandBottom - bandTop)
                    colors += color
                }
                positions += 1f
                colors += if (fadeBottom > 0f) transparent else color
                // Alpha is already present in the shader colors; do not multiply it twice.
                paint.alpha = 255
                paint.shader = android.graphics.LinearGradient(
                    0f, bandTop, 0f, bandBottom, colors.toIntArray(), positions.toFloatArray(),
                    android.graphics.Shader.TileMode.CLAMP,
                )
            }
            canvas.drawRect(
                -bandBleed[0], bandTop, width + bandBleed[2], bandBottom, paint,
            )
            paint.shader = null
        }

        // Banded by height with the app's own gradient, not classified per
        // segment. A discrete classification calls everything inside the target
        // neutral, so a trace hugging a limit — which is exactly when the colour
        // matters — came out plain white beside a tinted one in the app. The
        // gradient fades into a band before the line is crossed, so approaching
        // a limit already shows.
        val veryLow = threshold(Natives::alarmverylow, GlucoseRangeColors.defaultVeryLow(isMmol))
        val veryHigh = threshold(Natives::alarmveryhigh, GlucoseRangeColors.defaultVeryHigh(isMmol))
        fun stopsFor(palette: tk.glucodata.ui.WearTracePalette) =
            tk.glucodata.ui.GlucoseChartBands.verticalStops(
                veryHigh = palette.veryHigh, high = palette.high, inRange = palette.inRange,
                low = palette.low, veryLow = palette.veryLow,
                yVeryHigh = y(veryHigh), yHigh = y(high), yLow = y(low), yVeryLow = y(veryLow),
                chartHeightPx = height, fadePx = height * 0.06f,
            )
        val defaultPalette = tk.glucodata.ui.wearTracePalette(
            androidx.compose.ui.graphics.Color(neutral()), androidx.compose.ui.graphics.Color(neutral()),
            null, false,
        )

        paint.style = Paint.Style.STROKE
        // ~1.3% of the width, as the app strokes it. At 6% the trace was a
        // chunky ribbon rather than a line.
        paint.strokeWidth = strokeWidth ?: (width * 0.014f).coerceIn(1.5f, 6f)
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        // Explicitly, before any shader: the band fill above left its own colour
        // — a nearly transparent dark green — in the paint, so any path where
        // the gradient did not take stroked the trace in it and the line all but
        // disappeared against a black dial.
        paint.color = neutral()
        // LinearGradient needs strictly ascending positions; equal ones arise
        // whenever two thresholds land on the same pixel, which off-canvas
        // limits routinely do.
        fun gradientFor(palette: tk.glucodata.ui.WearTracePalette): android.graphics.LinearGradient? {
            val stops = stopsFor(palette)
            val ascending = ArrayList<Pair<Float, Int>>(stops.size)
            stops.forEach { (position, color) ->
                val last = ascending.lastOrNull()?.first
                if (last == null || position > last) ascending += position to color.toArgb()
            }
            return if (ascending.size >= 2) {
                runCatching {
                    android.graphics.LinearGradient(
                        0f, 0f, 0f, height,
                        IntArray(ascending.size) { ascending[it].second },
                        FloatArray(ascending.size) { ascending[it].first },
                        android.graphics.Shader.TileMode.CLAMP,
                    )
                }.getOrNull()
            } else {
                null
            }

        }
        val gradient = gradientFor(defaultPalette)
        val primaryStroke = paint.strokeWidth
        // Peers first, on the same axis; their stable sensor tints distinguish
        // their traces even when the primary passes through an alarm band.
        series.asReversed().forEach { lane ->
            if (lane.points.size < 2) return@forEach
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = if (lane.peerColor == null) primaryStroke else primaryStroke * 0.78f
            paint.color = lane.palette?.inRange?.toArgb() ?: lane.peerColor ?: neutral()
            paint.shader = lane.palette?.let(::gradientFor) ?: if (lane.peerColor == null) gradient else null
            if (paint.shader != null) paint.alpha = 255
            val trace = Path()
            lane.points.forEachIndexed { index, point ->
                val px = x(point.timestamp)
                val py = y(point.value)
                if (index == 0) trace.moveTo(px, py) else trace.lineTo(px, py)
            }
            canvas.drawPath(trace, paint)
            val newest = lane.points.last()
            paint.style = Paint.Style.FILL
            canvas.drawCircle(x(newest.timestamp), y(newest.value), paint.strokeWidth * 1.35f, paint)
            // Forecasts remain visually distinct from measured history. Start
            // from the exact plotted sample, with no solid or synthetic link.
            if (lane.forecast.size >= 2) {
                val samples = listOf(newest.timestamp to newest.value) +
                    lane.forecast.drop(1).map { it.timestamp to it.value }
                val forecast = Path().apply {
                    moveTo(x(samples.first().first), y(samples.first().second))
                    for (index in 1 until samples.lastIndex) {
                        val (time, value) = samples[index]
                        val (nextTime, nextValue) = samples[index + 1]
                        quadTo(x(time), y(value), (x(time) + x(nextTime)) / 2f, (y(value) + y(nextValue)) / 2f)
                    }
                    val last = samples.last()
                    lineTo(x(last.first), y(last.second))
                }
                paint.style = Paint.Style.STROKE
                val color = (lane.peerColor ?: neutral()) and 0x00FFFFFF
                val startX = x(samples.first().first)
                val endX = maxOf(startX + 1f, x(samples.last().first))
                val primary = lane.peerColor == null
                paint.alpha = 255
                paint.shader = android.graphics.LinearGradient(
                    startX, 0f, endX, 0f,
                    intArrayOf(color or ((if (primary) 148 else 97) shl 24),
                        color or ((if (primary) 97 else 61) shl 24), color or (26 shl 24)),
                    floatArrayOf(0f, 0.55f, 1f), android.graphics.Shader.TileMode.CLAMP,
                )
                paint.strokeWidth *= .8f
                paint.pathEffect = android.graphics.DashPathEffect(floatArrayOf(6f, 4f), 0f)
                canvas.drawPath(forecast, paint)
                paint.pathEffect = null
                paint.shader = null
            }
        }
        paint.shader = null
    }

    /**
     * The wide form: value and arrow on the left, sparkline filling the rest.
     * For the long slots a watch face gives to weather and the like, where a
     * square sparkline would be a postage stamp in the middle of the row.
     */
    fun wideChartBitmap(
        width: Int,
        height: Int,
        isMmol: Boolean,
        valueText: String,
        value: Float,
        rate: Float,
        allowSynthetic: Boolean = false,
    ): Bitmap? {
        val points = sparkPoints(isMmol).takeIf { it.size >= 2 }
            ?: if (allowSynthetic) syntheticPoints(isMmol) else emptyList()
        if (points.size < 2 || width <= 0 || height <= 0) return null
        val (bmp, canvas) = bitmap(width, height)
        val marginY = height * 0.10f
        val contentHeight = height - marginY * 2f
        val color = valueColor(value, isMmol)

        val valueWidth = width * 0.26f
        drawFittedText(canvas, valueText, color, 0f, marginY, valueWidth, contentHeight * 0.78f)
        val arrowBox = contentHeight * 0.5f
        drawArrow(
            canvas, arrowBox, arrowBox, rate, color,
            valueWidth, marginY + (contentHeight - arrowBox) / 2f,
        )

        val chartLeft = valueWidth + arrowBox + width * 0.03f
        canvas.save()
        canvas.translate(chartLeft, marginY)
        val now = System.currentTimeMillis()
        drawSparkline(
            canvas, width - chartLeft, contentHeight, points, isMmol,
            now - SPARK_WINDOW_MS, now,
        )
        canvas.restore()
        return bmp
    }
}
