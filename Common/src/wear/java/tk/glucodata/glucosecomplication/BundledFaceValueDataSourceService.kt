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
    override val persistentMissingFallback = true
    internal override fun photoBitmap(values: List<MultiSensorValue>): Bitmap =
        bundledFaceHeaderBitmap(values, Applic.app.resources.getFont(R.font.ibm_plex_sans_var),
            Applic.app.getString(R.string.novalue))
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
// Fresh readings show only the value and arrow. The explicit missing state
// replaces an expired value, without relying on another provider callback.
internal fun bundledFaceHeaderBitmap(
    values: List<MultiSensorValue>,
    plex: Typeface,
    missingText: String,
): Bitmap {
    val width = 390
    val height = 78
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

    if (values.isEmpty() || values.size == 1 && values[0].reading == null) {
        text(missingText, 195f, 39f, 30f, 350f, light, 0xffb0bec5.toInt())
        return image
    }
    if (values.size == 1) {
        val reading = requireNotNull(values[0].reading)
        // Center the number and arrow as one group, not two fixed columns.
        paint.typeface = bold
        paint.textSize = 66f
        val numberWidth = paint.measureText(reading.text).coerceAtMost(270f)
        val rate = reading.rate?.takeIf { it.isFinite() }
        val arrowWidth = if (rate == null) 0f else 52.64f
        val gap = if (rate == null) 0f else 14f
        val left = (width - numberWidth - gap - arrowWidth) / 2f
        text(reading.text, left + numberWidth / 2f, 39f, 66f, 270f, bold, 0xffffffff.toInt())
        rate?.let {
            ComplicationRenderer.drawArrow(canvas, arrowWidth, arrowWidth, it,
                0xffffffff.toInt(), left + numberWidth + gap, (height - arrowWidth) / 2f)
        }
        return image
    }
    // Keep at most three readable lanes, in the same order as the chart.
    // The remaining selected sensors still appear in the chart; mark their
    // count instead of squeezing all values into illegible columns.
    val visible = values.take(BUNDLED_FACE_HEADER_MAX_LANES)
    val hiddenCount = values.size - visible.size
    val primaryWidth = width * if (visible.size == 2) .56f else .42f
    val peerWidth = (width - primaryWidth) / (visible.size - 1)
    visible.forEachIndexed { index, value ->
        val cell = if (index == 0) primaryWidth else peerWidth
        val x = if (index == 0) 0f else primaryWidth + peerWidth * (index - 1)
        val ink = SensorVisuals.blendArgb(0xffe3e2de.toInt(), value.colorArgb,
            if (index == 0) SensorVisuals.PRIMARY_TEXT_BLEND else SensorVisuals.PEER_TEXT_BLEND)
        val reading = value.reading
        val rate = reading?.rate?.takeIf { it.isFinite() }
        val arrow = if (rate == null) 0f else (cell * .24f).coerceAtMost(if (index == 0) 49f else 34f)
        val gap = if (rate == null) 0f else 8f
        val hasOverflow = hiddenCount > 0 && index == visible.lastIndex
        val markerWidth = if (hasOverflow) 28f else 0f
        val textWidth = cell - arrow - gap - markerWidth - 10f
        val valueText = reading?.text ?: missingText
        val font = if (reading == null) light else bold
        val size = if (reading == null) 24f else if (index == 0) 66f else 45f
        paint.typeface = font
        paint.textSize = size
        val measured = paint.measureText(valueText).coerceAtMost(textWidth)
        val left = x + (cell - markerWidth - measured - gap - arrow) / 2f
        text(valueText, left + measured / 2f, 39f, size, textWidth, font, ink)
        rate?.let {
            ComplicationRenderer.drawArrow(canvas, arrow, arrow, it, ink,
                left + measured + gap, (height - arrow) / 2f)
        }
        if (hasOverflow) {
            text("+$hiddenCount", x + cell - markerWidth / 2f, 39f, 17f,
                markerWidth - 4f, light, 0xffb0bec5.toInt())
        }
    }
    return image
}
