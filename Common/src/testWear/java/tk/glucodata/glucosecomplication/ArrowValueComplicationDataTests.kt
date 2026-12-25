package tk.glucodata.glucosecomplication

import android.app.PendingIntent
import android.content.Intent
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.data.TimeRange
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tk.glucodata.Applic
import tk.glucodata.Notify
import tk.glucodata.R
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ArrowValueComplicationDataTests.TestApplication::class)
class ArrowValueComplicationDataTests {
    class TestApplication : Applic() {
        override fun onCreate() {}
    }

    private val now = 1_800_000_000_000L
    private val textTypes = listOf(ComplicationType.SHORT_TEXT, ComplicationType.LONG_TEXT, ComplicationType.RANGED_VALUE)
    private lateinit var tap: PendingIntent

    @Before fun setup() {
        Applic.app = RuntimeEnvironment.getApplication() as Applic
        tap = PendingIntent.getActivity(Applic.app, 0, Intent("test.open"), PendingIntent.FLAG_IMMUTABLE)
    }

    private fun reading(value: Float = 101f, text: String = "101", rate: Float = 1f, mmol: Boolean = false) =
        GlucoseComplicationData.Reading(value, text, mmol, now, rate, 0)

    private fun data(type: ComplicationType, reading: GlucoseComplicationData.Reading?, preview: Boolean = false) =
        requireNotNull(GlucoseComplicationData.valueArrowTextData(type, reading, "Glucose+arrow", tap, preview))

    private fun text(data: ComplicationData): String = when (data) {
        is ShortTextComplicationData -> {
            assertNull(data.title)
            assertNull(data.smallImage)
            assertNull(data.monochromaticImage)
            data.text
        }
        is LongTextComplicationData -> {
            assertNull(data.title)
            assertNull(data.smallImage)
            assertNull(data.monochromaticImage)
            data.text
        }
        is RangedValueComplicationData -> {
            assertNull(data.title)
            assertNull(data.smallImage)
            assertNull(data.monochromaticImage)
            requireNotNull(data.text)
        }
        else -> error("Expected text complication")
    }.getTextAt(Applic.app.resources, Instant.ofEpochMilli(now)).toString()

    @Test fun previewAndLiveTextCarryValueAndDirectionWithoutOptionalImagesOrTimeTitle() {
        for (type in textTypes) for (preview in listOf(false, true)) {
            val result = data(type, reading(), preview)
            assertEquals("101↗", text(result))
            assertEquals(type, result.type)
            assertEquals(tap, result.tapAction)
            if (result is RangedValueComplicationData) assertEquals(101f, result.value, 0f)
        }
    }

    @Test fun allDirectionsAndUnknownRateUseTheSameReadoutInBothUnits() {
        val directions = listOf(3f to "↑↑", 1.5f to "↑", 1f to "↗", 0.4f to "→",
            -1f to "↘", -1.5f to "↓", -3f to "↓↓", Float.NaN to "", Float.POSITIVE_INFINITY to "")
        for (type in textTypes) for ((rate, glyph) in directions) {
            assertEquals("101$glyph", text(data(type, reading(rate = rate))))
            assertEquals("5,6$glyph", text(data(type, reading(5.6f, "5,6", rate, mmol = true))))
        }
    }

    @Test fun absentReadingHasNoArrowAndLiveValueExpiresAtOriginalDeadline() {
        for (type in textTypes) {
            val missing = data(type, null)
            assertEquals(Applic.app.getString(R.string.novalue), text(missing))
            assertEquals(TimeRange.ALWAYS, missing.validTimeRange)
            assertEquals(TimeRange.ALWAYS, data(type, reading(), preview = true).validTimeRange)
            val result = data(type, reading())
            assertEquals(TimeRange.before(Instant.ofEpochMilli(now + Notify.glucosetimeout)), result.validTimeRange)
        }
    }

    @Test fun imageSlotsStayOnTheirExistingBitmapPath() {
        for (type in listOf(ComplicationType.PHOTO_IMAGE, ComplicationType.SMALL_IMAGE)) {
            assertNull(GlucoseComplicationData.valueArrowTextData(type, reading(), "Glucose+arrow", tap))
        }
    }
}
