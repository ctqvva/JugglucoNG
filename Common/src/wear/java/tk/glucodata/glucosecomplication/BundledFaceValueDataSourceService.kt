package tk.glucodata.glucosecomplication

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import tk.glucodata.Applic
import tk.glucodata.R
import tk.glucodata.SensorVisuals

/** Dedicated wide slot of the bundled WFF face. Other faces retain their usual providers. */
class BundledFaceValueDataSourceService : MultiSensorComplicationBase() {
    override val showArrows = true
    override val previewSensorCount = 1
    override val renderedSensorLimit = BUNDLED_FACE_HEADER_MAX_LANES
    internal override fun photoBitmap(values: List<MultiSensorValue>): Bitmap =
        bundledFaceHeaderBitmap(values, Applic.app.resources.getFont(R.font.ibm_plex_sans_var))
}

internal const val BUNDLED_FACE_HEADER_MAX_LANES = 3

// The weighted overload exists only on API 28+. The watch app still runs
// on API 26/27, and this complication may be discovered by their pickers.
internal fun bundledFaceTypeface(plex: Typeface, weight: Int): Typeface =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        Typeface.create(plex, weight, false)
    } else {
        Typeface.create(plex, if (weight >= 700) Typeface.BOLD else Typeface.NORMAL)
    }

// Use the XML viewport size: the complete timeline contains one bitmap per
// deadline, so avoid oversized parcels while keeping the native 450px face sharp.
// A single lane follows the original WFF value (66), arrow (56), measured-at (23)
// geometry. Multiple selected lanes have their own time caption and trend arrow.
internal fun bundledFaceHeaderBitmap(
    values: List<MultiSensorValue>,
    plex: Typeface,
    readingTime: (GlucoseComplicationData.Reading?) -> String? = GlucoseComplicationData::readingTimeText,
): Bitmap {
    val width = 390
    val height = 104
    val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(image)
    val bold = bundledFaceTypeface(plex, 700)
    val light = bundledFaceTypeface(plex, 300)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    fun text(s: String, x: Float, y: Float, size: Float, maxWidth: Float, type: Typeface, color: Int) {
        paint.typeface = type
        paint.textSize = size
        paint.color = color
        val measured = paint.measureText(s)
        if (measured > maxWidth) paint.textSize *= maxWidth / measured
        val baseline = y - (paint.ascent() + paint.descent()) / 2f
        canvas.drawText(s, x, baseline, paint)
    }

    if (values.isEmpty()) {
        text("--", 195f, 46f, 30f, 390f, light, 0xffb0bec5.toInt())
        return image
    }
    if (values.size == 1) {
        val reading = values[0].reading
        text(reading?.text ?: "--", 150f, 36f, 66f, 280f, bold, 0xffffffff.toInt())
        reading?.rate?.takeIf { it.isFinite() }?.let {
            ComplicationRenderer.drawArrow(canvas, 52.64f, 52.64f, it, 0xffffffff.toInt(), 299.68f, 9.68f)
        }
        readingTime(reading)?.let { text(it, 195f, 88f, 23f, 390f, light, 0xffb0bec5.toInt()) }
        return image
    }
    // Keep at most three readable lanes, in the same order as the chart.
    // The remaining selected sensors still appear in the chart; mark their
    // count instead of squeezing all values into illegible columns.
    val visible = values.take(BUNDLED_FACE_HEADER_MAX_LANES)
    val hiddenCount = values.size - visible.size
    val cell = width.toFloat() / visible.size
    visible.forEachIndexed { index, value ->
        val x = cell * index
        val ink = SensorVisuals.blendArgb(0xffe3e2de.toInt(), value.colorArgb,
            if (index == 0) SensorVisuals.PRIMARY_TEXT_BLEND else SensorVisuals.PEER_TEXT_BLEND)
        val arrow = (cell * .24f).coerceAtMost(40f)
        val textWidth = cell - arrow - 12f
        val reading = value.reading
        text(reading?.text ?: "--", x + 5f + textWidth / 2f, 36f, 55f, textWidth, bold, ink)
        reading?.rate?.takeIf { it.isFinite() }?.let {
            ComplicationRenderer.drawArrow(canvas, arrow, arrow, it, ink,
                x + cell - arrow - 5f, 36f - arrow / 2f)
        }
        val hasOverflow = hiddenCount > 0 && index == visible.lastIndex
        val markerWidth = if (hasOverflow) 38f else 0f
        readingTime(reading)?.let {
            text(it, x + (cell - markerWidth) / 2f, 88f, 23f, cell - markerWidth - 8f,
                light, 0xffb0bec5.toInt())
        }
        if (hasOverflow) {
            text("+$hiddenCount", x + cell - markerWidth / 2f, 88f, 17f,
                markerWidth - 8f, light, 0xffb0bec5.toInt())
        }
    }
    return image
}
