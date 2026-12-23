package tk.glucodata.glucosecomplication

import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.PhotoImageComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.SmallImage
import androidx.wear.watchface.complications.data.SmallImageComplicationData
import androidx.wear.watchface.complications.data.SmallImageType
import androidx.wear.watchface.complications.data.TimeRange
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.ComplicationDataTimeline
import androidx.wear.watchface.complications.datasource.SuspendingTimelineComplicationDataSourceService
import androidx.wear.watchface.complications.datasource.TimeInterval
import androidx.wear.watchface.complications.datasource.TimelineEntry
import tk.glucodata.Applic
import tk.glucodata.Notify
import tk.glucodata.R
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.SensorIdentity
import tk.glucodata.SensorVisuals
import tk.glucodata.TrendArrowAngle
import tk.glucodata.ui.WearSensorSelection
import java.time.Instant

internal data class MultiSensorValue(
    val sensorId: String,
    val reading: GlucoseComplicationData.Reading?,
    val colorArgb: Int,
    val expiresAt: Long? = null,
) {
    val text: String get() = reading?.text ?: "—"
}

// A phone and its watch need not have identical clocks. A received reading a few
// seconds ahead of the watch is still the measured reading, not a future forecast.
internal const val MULTI_SENSOR_CLOCK_SKEW_MS = 5_000L

private fun validMultiSensorReading(
    reading: GlucoseComplicationData.Reading?,
    sensor: String,
    now: Long,
    timeout: Long,
): GlucoseComplicationData.Reading? = reading?.takeIf {
    it.timeMillis > 0L && now - it.timeMillis in -MULTI_SENSOR_CLOCK_SKEW_MS until timeout &&
        it.value.isFinite() && it.value > 0f && it.text.isNotBlank() &&
        SensorIdentity.matches(it.sensorId, sensor)
}

/** Keep every selected slot, even when stale, so a peer never impersonates the primary. */
internal fun multiSensorValues(
    selected: List<String>,
    colors: Map<String, Int>,
    now: Long,
    timeout: Long,
    expiry: (String, GlucoseComplicationData.Reading) -> Long = { _, reading ->
        reading.timeMillis.coerceAtMost(now) + timeout
    },
    resolve: (String) -> GlucoseComplicationData.Reading?,
): List<MultiSensorValue> = selected.map { sensor ->
    val reading = validMultiSensorReading(resolve(sensor), sensor, now, timeout)
    val expiresAt = reading?.let { expiry(sensor, it) }?.takeIf { it > now }
    MultiSensorValue(sensor, reading.takeIf { expiresAt != null },
        colors[sensor] ?: WearSensorSelection.colorOf(sensor, colors) ?: 0xFFE3E2DE.toInt(), expiresAt)
}

/**
 * A sync callback for one lane can run while the other lane's live/history
 * resolver is being refreshed. Keep its last proven reading until its actual
 * deadline, never copy a peer's value or carry it across a display-settings change.
 */
internal class MultiSensorReadingCache {
    private data class Entry(
        val reading: GlucoseComplicationData.Reading,
        val viewMode: Int,
        val smoothing: CurrentDisplaySource.SmoothingMode,
    )
    private val last = mutableMapOf<String, Entry>()
    // Only future-skewed samples need an origin distinct from their measured time.
    // Keep that origin until the nominal sample expiry, even if lookup gaps or
    // display changes remove its cached reading. It cannot become fresh again.
    private val clampedOrigins = mutableMapOf<Pair<String, Long>, Long>()

    @Synchronized
    fun values(
        selected: List<String>,
        colors: Map<String, Int>,
        now: Long,
        timeout: Long,
        isMmol: Boolean,
        viewModes: Map<String, Int>,
        resolved: Map<String, GlucoseComplicationData.Reading?>,
        smoothing: CurrentDisplaySource.SmoothingMode,
    ): List<MultiSensorValue> {
        last.keys.retainAll(selected.toSet())
        clampedOrigins.keys.removeAll { (_, timestamp) -> now - timestamp >= timeout }
        fun expires(sensor: String, reading: GlucoseComplicationData.Reading): Long {
            val timestamp = reading.timeMillis
            val key = sensor to timestamp
            val origin = clampedOrigins[key] ?: if (timestamp > now) {
                now.also { clampedOrigins[key] = it }
            } else timestamp
            return origin + timeout
        }
        return multiSensorValues(selected, colors, now, timeout, ::expires) { sensor ->
            val mode = viewModes[sensor]
            val previous = last[sensor]?.takeIf {
                it.viewMode == mode && it.reading.isMmol == isMmol && it.smoothing == smoothing
            }?.reading
            val candidate = validMultiSensorReading(resolved[sensor], sensor, now, timeout)
                ?.takeIf { it.isMmol == isMmol && expires(sensor, it) > now }
            val retained = validMultiSensorReading(previous, sensor, now, timeout)
                ?.takeIf { expires(sensor, it) > now }
            val newest = listOfNotNull(candidate, retained).maxByOrNull { it.timeMillis }
            if (newest != null && mode != null) last[sensor] = Entry(newest, mode, smoothing)
            else last.remove(sensor)
            newest
        }
    }
}

internal fun multiSensorDeadlines(values: List<MultiSensorValue>): List<Long> =
    values.mapNotNull { it.expiresAt }.distinct().sorted()

internal fun multiSensorAt(values: List<MultiSensorValue>, at: Long): List<MultiSensorValue> =
    values.map { value ->
        if (value.expiresAt != null && value.expiresAt <= at)
            value.copy(reading = null, expiresAt = null) else value
    }

internal data class BundledFaceTimeline(
    val missing: List<MultiSensorValue>,
    val intervals: List<Pair<Long, Long>>,
)

internal fun bundledFaceTimeline(values: List<MultiSensorValue>, now: Long, limit: Int): BundledFaceTimeline =
    BundledFaceTimeline(
        values.map { it.copy(reading = null, expiresAt = null) },
        (listOf(now) + multiSensorDeadlines(multiSensorAt(values, now).take(limit))).zipWithNext(),
    )

internal fun multiSensorText(values: List<MultiSensorValue>, arrows: Boolean, missingText: String = "—"): String =
    values.joinToString(" · ") { value ->
        val rate = value.reading?.rate
        val rotation = rate?.let { -TrendArrowAngle.rotationDegrees(it) } ?: 0f
        val arrow = if (!arrows || rate == null || !rate.isFinite()) "" else when {
            rate > 2f -> "↑↑"
            rotation >= 67.5f -> "↑"
            rotation >= 22.5f -> "↗"
            rate < -2f -> "↓↓"
            rotation <= -67.5f -> "↓"
            rotation <= -22.5f -> "↘"
            else -> "→"
        }
        (value.reading?.text ?: missingText) + arrow
    }

/** Captions must describe the rendered lanes, whose deadlines drive the timeline. */
internal fun multiSensorSummary(
    values: List<MultiSensorValue>,
    arrows: Boolean,
    limit: Int,
    missingText: String = "—",
    label: (MultiSensorValue) -> String,
): Pair<String, String> {
    val visible = values.take(limit)
    val hidden = values.size - visible.size
    val suffix = if (hidden > 0) " · +$hidden" else ""
    return (multiSensorText(visible, arrows, missingText) + suffix) to
        (visible.joinToString("; ") { "${label(it)}: ${it.reading?.text ?: missingText}" } + suffix)
}

abstract class MultiSensorComplicationBase : SuspendingTimelineComplicationDataSourceService() {
    protected abstract val showArrows: Boolean
    protected open val previewSensorCount = 2
    protected open val renderedSensorLimit = Int.MAX_VALUE
    protected open val persistentMissingFallback = false
    internal open fun photoBitmap(values: List<MultiSensorValue>): Bitmap = multiSensorBitmap(values, showArrows)

    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        val now = System.currentTimeMillis()
        val values = liveValues().takeIf { it.size >= previewSensorCount } ?: previewValues(now)
        return build(type, values, TimeRange.ALWAYS, preview = true)
    }

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationDataTimeline? {
        val values = liveValues()
        val now = System.currentTimeMillis()
        val current = multiSensorAt(values, now)
        val deadlines = multiSensorDeadlines(current.take(renderedSensorLimit))
        // The default remains safe on faces without timeline support. Timeline-capable
        // faces can drop only the expired lane and keep the remaining one until its
        // own deadline even when all callbacks stop.
        if (persistentMissingFallback) {
            // The default is the all-missing state. The live intervals carry
            // independently expiring values; after the last interval even a
            // stopped provider shows No value rather than a stale number.
            val timeline = bundledFaceTimeline(current, now, renderedSensorLimit)
            val default = build(request.complicationType, timeline.missing, TimeRange.ALWAYS, preview = false)
                ?: return null
            val entries = timeline.intervals.mapNotNull { (start, end) ->
                val data = build(request.complicationType, multiSensorAt(current, start),
                    TimeRange.before(Instant.ofEpochMilli(end)), preview = false) ?: return@mapNotNull null
                TimelineEntry(TimeInterval(Instant.ofEpochMilli(start), Instant.ofEpochMilli(end)), data)
            }
            return ComplicationDataTimeline(default, entries)
        }
        val range = deadlines.firstOrNull()?.let { TimeRange.before(Instant.ofEpochMilli(it)) } ?: TimeRange.ALWAYS
        val default = build(request.complicationType, current, range, preview = false) ?: return null
        val entries = deadlines.zipWithNext().mapNotNull { (start, end) ->
            val after = multiSensorAt(current, start)
            val data = build(request.complicationType, after, TimeRange.before(Instant.ofEpochMilli(end)), preview = false)
                ?: return@mapNotNull null
            TimelineEntry(TimeInterval(Instant.ofEpochMilli(start), Instant.ofEpochMilli(end)), data)
        }
        return ComplicationDataTimeline(default, entries)
    }

    private fun liveValues(): List<MultiSensorValue> {
        val selected = WearSensorSelection.selected()
        val colors = runCatching { SensorVisuals.distinctColorArgbMap(selected) }.getOrDefault(emptyMap())
        val mmol = ComplicationRenderer.isMmol()
        val smoothing = CurrentDisplaySource.localSmoothingMode()
        val modes = selected.associateWith { CurrentDisplaySource.resolveViewModeForSensor(it) }
        val readings = selected.associateWith { runCatching { GlucoseComplicationData.currentReading(it) }.getOrNull() }
        // Capture the time *after* reading resolution, which can overlap an incoming
        // sample; a timestamp acquired mid-request must not be discarded.
        return cache.values(selected, colors, System.currentTimeMillis(), Notify.glucosetimeout, mmol, modes, readings, smoothing)
    }

    private fun build(
        type: ComplicationType,
        values: List<MultiSensorValue>,
        range: TimeRange,
        preview: Boolean,
    ): ComplicationData? {
        val (visibleText, visibleDescription) = multiSensorSummary(values, showArrows, renderedSensorLimit,
            if (persistentMissingFallback) Applic.app.getString(R.string.novalue) else "—") {
            if (preview) it.sensorId else tk.glucodata.SensorDisplayName.resolve(it.sensorId)
        }
        val text = visibleText.ifBlank { Applic.app.getString(R.string.novalue) }
        val description = PlainComplicationText.Builder(visibleDescription.ifBlank { text }).build()
        val tap = GlucoseComplicationData.tapAction()
        return when (type) {
            ComplicationType.LONG_TEXT -> LongTextComplicationData.Builder(
                PlainComplicationText.Builder(text).build(), description,
            ).setTapAction(tap).setValidTimeRange(range).build()
            ComplicationType.SMALL_IMAGE -> SmallImageComplicationData.Builder(
                SmallImage.Builder(Icon.createWithBitmap(multiSensorBitmap(values, showArrows)), SmallImageType.PHOTO).build(),
                description,
            ).setTapAction(tap).setValidTimeRange(range).build()
            ComplicationType.PHOTO_IMAGE -> PhotoImageComplicationData.Builder(
                Icon.createWithBitmap(photoBitmap(values)), description,
            ).setTapAction(tap).setValidTimeRange(range).build()
            else -> null
        }
    }

    private companion object {
        val cache = MultiSensorReadingCache()
    }

    private fun previewValues(now: Long): List<MultiSensorValue> {
        val mmol = ComplicationRenderer.isMmol()
        return listOf(101f to 0.4f, 126f to -1.2f).take(previewSensorCount).mapIndexed { index, (mgdl, rate) ->
            val value = if (mmol) mgdl / 18.0182f else mgdl
            MultiSensorValue(
                "${index + 1}",
                GlucoseComplicationData.Reading(value, tk.glucodata.ui.util.GlucoseFormatter.format(value, mmol), mmol, now, rate, 0),
                if (index == 0) 0xFFE3E2DE.toInt() else 0xFF4285F4.toInt(),
            )
        }
    }
}

/** Stack the reading/arrow groups, not the arrows themselves, in a round slot. */
internal fun multiSensorBitmap(values: List<MultiSensorValue>, arrows: Boolean): Bitmap {
    // The slot on a small watch is roughly 120 px. 256 px remains sharp
    // and avoids shipping oversized bitmaps for each expiry transition.
    val size = 256
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif", Typeface.BOLD) }
    val rows = values.ifEmpty { listOf(MultiSensorValue("", null, 0xFFE3E2DE.toInt())) }
    val contentHeight = size * 0.68f
    val rowHeight = contentHeight / rows.size
    val arrowWidth = if (arrows) (rowHeight * 0.42f).coerceAtMost(size * 0.14f) else 0f
    val gap = if (arrows) arrowWidth * 0.18f else 0f
    paint.textSize = (rowHeight * 0.83f).coerceAtMost(size * 0.33f)
    val maxWidth = size * 0.72f - arrowWidth - gap
    val widest = rows.maxOf { paint.measureText(it.text) }
    if (widest > maxWidth) paint.textSize *= maxWidth / widest
    // Align arrows and the trailing edge of the numeric values between rows.
    val textWidth = rows.maxOf { paint.measureText(it.text) }
    val left = (size - textWidth - arrowWidth - gap) / 2f
    rows.forEachIndexed { index, value ->
        val centerY = (size - contentHeight) / 2f + rowHeight * (index + 0.5f)
        val baseline = centerY - (paint.ascent() + paint.descent()) / 2f
        paint.color = SensorVisuals.blendArgb(
            0xFFE3E2DE.toInt(), value.colorArgb,
            if (index == 0) SensorVisuals.PRIMARY_TEXT_BLEND else SensorVisuals.PEER_TEXT_BLEND,
        )
        canvas.drawText(value.text, left + textWidth - paint.measureText(value.text), baseline, paint)
        if (arrows) value.reading?.rate?.takeIf { it.isFinite() }?.let { rate ->
            ComplicationRenderer.drawArrow(canvas, arrowWidth, arrowWidth, rate, paint.color,
                left + textWidth + gap, centerY - arrowWidth / 2f)
        }
    }
    return bitmap
}

class MultiSensorDataSourceService : MultiSensorComplicationBase() {
    override val showArrows = false

    companion object {
        @JvmStatic
        fun update() {
            listOf(MultiSensorDataSourceService::class.java, MultiSensorArrowDataSourceService::class.java, BundledFaceValueDataSourceService::class.java).forEach {
                ComplicationDataSourceUpdateRequester.create(Applic.app, ComponentName(Applic.app, it)).requestUpdateAll()
            }
        }
    }
}

class MultiSensorArrowDataSourceService : MultiSensorComplicationBase() {
    override val showArrows = true
}
