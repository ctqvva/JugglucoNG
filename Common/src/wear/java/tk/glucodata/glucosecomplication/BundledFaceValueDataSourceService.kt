package tk.glucodata.glucosecomplication

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import tk.glucodata.Applic
import tk.glucodata.R
import tk.glucodata.SensorVisuals

/** Dedicated wide slot of the bundled WFF face. Other faces retain their usual providers. */
class BundledFaceValueDataSourceService : MultiSensorComplicationBase() {
    override val showArrows = true
    override val previewSensorCount = 1
    internal override fun photoBitmap(values: List<MultiSensorValue>): Bitmap =
        bundledFaceHeaderBitmap(values, Applic.app.resources.getFont(R.font.ibm_plex_sans_var))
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
    val bold = Typeface.create(plex, 700, false)
    val light = Typeface.create(plex, 300, false)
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
    val cell = width.toFloat() / values.size
    values.forEachIndexed { index, value ->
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
        readingTime(reading)?.let { text(it, x + cell / 2f, 88f, 23f, cell - 8f, light, 0xffb0bec5.toInt()) }
    }
    return image
}
