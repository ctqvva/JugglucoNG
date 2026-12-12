package tk.glucodata.widget

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt
import tk.glucodata.NotificationChartDrawer
import tk.glucodata.NotificationMultiSensorSource.PeerCurrent
import tk.glucodata.WidgetDisplaySource

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class WidgetReadingHeaderTests {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test fun singleReadingUsesTheLeadingInsetAndAnIndependentTrailingArrow() {
        val root = render("5,8", 73, Bitmap.createBitmap(27, 27, Bitmap.Config.ARGB_8888))
        val images = root.allImages()
        val reading = images.single { it.contentDescription == "5,8" }
        val arrow = images.single { it !== reading }
        assertEquals(px(18), root.boundsOf(reading).left)
        assertEquals(px(18), root.width - root.boundsOf(arrow).right)
    }

    @Test fun multisensorStripKeepsTheSameLeadingInset() {
        val root = render("5,8 4,8", 133, null)
        val strip = root.allImages().single { it.contentDescription == "5,8 4,8" }
        assertEquals(px(18), root.boundsOf(strip).left)
        assertEquals(px(78), root.height)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun singleAndMultiSensorPrimaryArrowsUseTheSameRenderedSize() {
        val textColor = 0xffeeeeee.toInt()
        val arrowColor = 0xff00cc44.toInt()
        val peer = NotificationChartDrawer.ValueItem("6,4", textColor, Float.NaN)
        for ((fontScale, arrowScale) in listOf(1.10f to 1.0f, 0.9f to 0.8f, 1.2f to 1.3f)) {
            val single = NotificationChartDrawer.drawWidgetGlucoseText(
                app, "6,5", textColor, textColor, textColor, emptyList(), fontScale, 400,
                true, 1.0f, true, arrowScale, false, arrowColor,
            )
            val inline = NotificationChartDrawer.drawWidgetGlucoseText(
                app, "6,5", textColor, textColor, textColor, listOf(peer), fontScale, 400,
                true, 1.0f, true, arrowScale, true, arrowColor,
            )
            val trailing = NotificationChartDrawer.drawReadingSizedArrow(
                app, 1.0f, true, arrowColor, arrowScale, single.height,
            )
            try {
                assertEquals(trailing.inkSize(arrowColor), inline.inkSize(arrowColor))
            } finally {
                single.recycle()
                inline.recycle()
                trailing.recycle()
            }
        }
    }

    private fun Bitmap.inkSize(color: Int): Pair<Int, Int> {
        val bounds = Rect()
        for (y in 0 until height) for (x in 0 until width) {
            if (getPixel(x, y) == color) bounds.union(x, y, x + 1, y + 1)
        }
        assertTrue("trend arrow must have visible ink", !bounds.isEmpty)
        return bounds.width() to bounds.height()
    }

    @Test fun missingWidgetSlotsUseTheLastReadingTimestampNotAnElapsedAge() {
        val timestamp = 1_731_927_600_000L
        val first = WidgetDisplaySource.unavailableValue(app, timestamp)
        val later = WidgetDisplaySource.unavailableValue(app, timestamp + 86_400_000L)
        assertTrue(first.startsWith("— "))
        assertTrue(first != later)
        val slots = WidgetDisplaySource.peerValueItems(app, listOf(
            PeerCurrent("known", null, 0xff116677.toInt(), timestamp),
            PeerCurrent("unknown", null, 0xff885533.toInt()),
        ))
        assertEquals(listOf(first, "—"), slots.map { it.text })
        assertTrue(slots.all { it.rate.isNaN() })
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun widgetTimestampsHaveRoomInBothSensorSlotsWithoutIncreasingStripHeight() {
        val color = 0xffeeeeee.toInt()
        val timestamp = "— Dec 11, 23:59"
        val stalePeer = NotificationChartDrawer.ValueItem(timestamp, color, Float.NaN)
        for ((primary, peers) in listOf(
            timestamp to emptyList(),
            "5,8" to listOf(stalePeer),
        )) {
            val compact = NotificationChartDrawer.drawMultiGlucoseText(
                app, primary, color, color, color, peers, 1f, 400, true, Float.NaN, true, 1f, false, color,
            )
            val widget = NotificationChartDrawer.drawWidgetGlucoseText(
                app, primary, color, color, color, peers, 1f, 400, true, Float.NaN, true, 1f, false, color,
            )
            try {
                assertTrue(widget.width > compact.width)
                assertEquals(compact.height, widget.height)
            } finally {
                compact.recycle()
                widget.recycle()
            }
        }
    }

    @OptIn(ExperimentalGlanceRemoteViewsApi::class)
    private fun render(description: String, bitmapWidth: Int, arrow: Bitmap?): ViewGroup = runBlocking {
        val bitmap = Bitmap.createBitmap(px(bitmapWidth), px(61), Bitmap.Config.ARGB_8888)
        val remoteViews = GlanceRemoteViews().compose(app, DpSize(256.dp, 78.dp)) {
            WidgetReadingHeader(bitmap, description, "", arrow)
        }.remoteViews
        (remoteViews.apply(app, null) as ViewGroup).also {
            it.measure(exact(px(256)), exact(px(78)))
            it.layout(0, 0, it.measuredWidth, it.measuredHeight)
        }
    }

    private fun View.allImages(): List<ImageView> = when (this) {
        is ImageView -> listOf(this)
        is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).allImages() }
        else -> emptyList()
    }

    private fun ViewGroup.boundsOf(view: View): Rect =
        Rect(0, 0, view.width, view.height).also {
            offsetDescendantRectToMyCoords(view, it)
            assertTrue(it.width() > 0)
        }

    private fun px(dp: Int) = (dp * app.resources.displayMetrics.density).roundToInt()
    private fun exact(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)
}
