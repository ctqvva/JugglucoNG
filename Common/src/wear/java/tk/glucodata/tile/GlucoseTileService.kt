package tk.glucodata.tile

import android.content.ComponentName
import android.graphics.Bitmap
import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.sp
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import tk.glucodata.Applic
import tk.glucodata.Log
import tk.glucodata.MainActivity
import tk.glucodata.Notify
import tk.glucodata.R
import tk.glucodata.glucosecomplication.ComplicationRenderer
import tk.glucodata.glucosecomplication.GlucoseComplicationData

/**
 * The current glucose on a tile: value, trend arrow, reading time and the recent trace, drawn
 * by the same renderer as the chart complications. Tapping it opens the app.
 *
 * Tiles are laid out by the system, which can only show what a layout describes, so the
 * picture is rendered here and handed over as one image resource. Rendering reads history
 * through the native store, so both callbacks do it off the main thread.
 */
class GlucoseTileService : TileService() {

    /** One rendering: the picture's PNG, or null when there is no reading to show. */
    private class Frame(
        val png: ByteArray? = null,
        val widthPx: Int = 0,
        val heightPx: Int = 0,
        val readingTimeMillis: Long = 0L,
    ) {
        val version = GlucoseTileFrame.version(readingTimeMillis, png)
    }

    @Volatile
    private var lastFrame: Frame? = null

    private val blankPng: ByteArray by lazy {
        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).toPng()
    }

    override fun onTileRequest(
        requestParams: RequestBuilders.TileRequest,
    ): ListenableFuture<TileBuilders.Tile> {
        val device = requestParams.deviceConfiguration
        return background("tile") {
            val frame = render(device.screenWidthDp, device.screenHeightDp, device.screenDensity)
            lastFrame = frame
            buildGlucoseTile(
                version = frame.version,
                noValue = layout(null, device.screenDensity),
                reading = frame.takeIf { it.png != null }?.let { layout(it, device.screenDensity) },
                readingTimeMillis = frame.readingTimeMillis,
                tileCreatedAtMillis = System.currentTimeMillis(),
            )
        }
    }

    override fun onTileResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest,
    ): ListenableFuture<ResourceBuilders.Resources> {
        val device = requestParams.deviceConfiguration
        return background("resources") {
            // A saved layout has a validity window for one reading. On service recreation,
            // only redraw the image if the current reading still has that timestamp.
            val version = requestParams.version
            val frame = lastFrame?.takeIf { it.version == version }
                ?: GlucoseTileFrame.readingTimeFromVersion(version)?.takeIf { it > 0L }?.let {
                    render(device.screenWidthDp, device.screenHeightDp, device.screenDensity, it)
                }
            // Always name the image: a layout saved while a reading was shown still points at
            // it, and the reading may have expired since. A blank one stands in then.
            val png = frame?.png ?: blankPng
            val widthPx = if (frame?.png == null) 1 else frame.widthPx
            val heightPx = if (frame?.png == null) 1 else frame.heightPx
            ResourceBuilders.Resources.Builder()
                .setVersion(version)
                .addIdToImageMapping(
                    IMAGE_ID,
                    ResourceBuilders.ImageResource.Builder()
                        .setInlineResource(
                            ResourceBuilders.InlineImageResource.Builder()
                                .setData(png)
                                .setWidthPx(widthPx)
                                .setHeightPx(heightPx)
                                .setFormat(ResourceBuilders.IMAGE_FORMAT_UNDEFINED)
                                .build(),
                        )
                        .build(),
                )
                .build()
        }
    }

    private fun render(
        screenWidthDp: Int,
        screenHeightDp: Int,
        density: Float,
        expectedReadingTimeMillis: Long? = null,
    ): Frame {
        val isMmol = ComplicationRenderer.isMmol()
        val size = GlucoseTileFrame.chartSize(screenWidthDp, screenHeightDp, density)
        val reading = runCatching { GlucoseComplicationData.currentReading() }.getOrNull()
            ?.takeIf { expectedReadingTimeMillis == null || it.timeMillis == expectedReadingTimeMillis }
        if (reading == null) return Frame()
        val bitmap = runCatching {
            ComplicationRenderer.chartBitmap(
                width = size.widthPx,
                height = size.heightPx,
                isMmol = isMmol,
                valueText = reading.text,
                value = reading.value,
                rate = reading.rate,
                timeMillis = reading.timeMillis,
                showArrow = true,
                showTime = true,
                inset = false,
            ) ?: ComplicationRenderer.valueWithArrowBitmap(
                GlucoseTileFrame.valueSide(size), reading.text, reading.value, reading.rate, isMmol,
            )
        }.onFailure { Log.stack(LOG_ID, "render", it) }.getOrNull()
            ?: return Frame()
        return Frame(bitmap.toPng(), bitmap.width, bitmap.height, reading.timeMillis)
    }

    private fun layout(frame: Frame?, density: Float): LayoutElementBuilders.LayoutElement {
        val open = ModifiersBuilders.Clickable.Builder()
            .setId("open")
            .setOnClick(ActionBuilders.launchAction(ComponentName(this, MainActivity::class.java)))
            .build()
        val content: LayoutElementBuilders.LayoutElement = if (frame?.png == null) {
            LayoutElementBuilders.Text.Builder()
                .setText(getString(R.string.novalue))
                .setFontStyle(
                    LayoutElementBuilders.FontStyle.Builder()
                        .setSize(sp(20f))
                        .setColor(argb(TEXT_COLOR))
                        .build(),
                )
                .build()
        } else {
            LayoutElementBuilders.Image.Builder()
                .setResourceId(IMAGE_ID)
                .setWidth(dp(GlucoseTileFrame.dp(frame.widthPx, density)))
                .setHeight(dp(GlucoseTileFrame.dp(frame.heightPx, density)))
                .setContentScaleMode(LayoutElementBuilders.CONTENT_SCALE_MODE_FIT)
                .build()
        }
        return LayoutElementBuilders.Box.Builder()
            .setWidth(expand())
            .setHeight(expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(ModifiersBuilders.Modifiers.Builder().setClickable(open).build())
            .addContent(content)
            .build()
    }

    private fun Bitmap.toPng(): ByteArray =
        ByteArrayOutputStream().also { compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    private fun <T> background(tag: String, work: () -> T): ListenableFuture<T> =
        CallbackToFutureAdapter.getFuture { completer ->
            worker.execute {
                try {
                    completer.set(work())
                } catch (t: Throwable) {
                    Log.stack(LOG_ID, tag, t)
                    completer.setException(t)
                }
            }
            tag
        }

    companion object {
        private const val LOG_ID = "GlucoseTileService"
        private const val IMAGE_ID = "glucose"
        private const val TEXT_COLOR = 0xFFE3E2DE.toInt()

        private val worker = Executors.newSingleThreadExecutor()

        /** Redraw an added tile after a new reading, like the complications. */
        fun update() {
            runCatching {
                getUpdater(Applic.app).requestUpdate(GlucoseTileService::class.java)
            }
        }
    }
}

/** Wear OS switches to the fallback at expiry without calling back into the service. */
internal fun buildGlucoseTile(
    version: String,
    noValue: LayoutElementBuilders.LayoutElement,
    reading: LayoutElementBuilders.LayoutElement?,
    readingTimeMillis: Long,
    tileCreatedAtMillis: Long,
): TileBuilders.Tile {
    val timeline = TimelineBuilders.Timeline.Builder()
        .addTimelineEntry(TimelineBuilders.TimelineEntry.fromLayoutElement(noValue))
    if (reading != null && readingTimeMillis > 0) {
        timeline.addTimelineEntry(
            TimelineBuilders.TimelineEntry.Builder()
                .setLayout(LayoutElementBuilders.Layout.fromLayoutElement(reading))
                .setValidity(
                    TimelineBuilders.TimeInterval.Builder()
                        // The reading already passed freshness checks. A peer clock ahead of
                        // the watch must not delay showing it.
                        .setStartMillis(minOf(tileCreatedAtMillis, readingTimeMillis))
                        .setEndMillis(readingTimeMillis + Notify.glucosetimeout)
                        .build(),
                )
                .build(),
        )
    }
    return TileBuilders.Tile.Builder()
        .setResourcesVersion(version)
        .setTileTimeline(timeline.build())
        .build()
}
