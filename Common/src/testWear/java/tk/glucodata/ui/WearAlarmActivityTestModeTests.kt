package tk.glucodata.ui

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.Applic
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.Log
import tk.glucodata.Natives
import tk.glucodata.Notify
import tk.glucodata.alerts.AlertType

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = WearAlarmActivityTestModeTests.TestApplication::class,
    shadows = [WearAlarmActivityTestModeTests.NativeSink::class],
)
@ConscryptMode(ConscryptMode.Mode.OFF)
class WearAlarmActivityTestModeTests {

    class TestApplication : Applic() {
        override fun onCreate() {}
    }

    @Implements(value = Natives::class, callThroughByDefault = false)
    class NativeSink {
        companion object {
            @JvmStatic
            @Implementation
            fun getxDripTrendName(rate: Float): String = when {
                !rate.isFinite() -> ""
                rate <= -2f -> "SingleDown"
                rate <= -1f -> "FortyFiveDown"
                rate >= 2f -> "SingleUp"
                rate >= 1f -> "FortyFiveUp"
                else -> "Flat"
            }
        }
    }

    @Before
    fun setup() {
        Applic.app = ApplicationProvider.getApplicationContext<TestApplication>()
        Log.doLog = false
    }

    @Test
    fun testAlarmUsesIntentSampleValueAndRateInsteadOfLiveSnapshot() {
        val liveSnapshot = CurrentDisplaySource.Snapshot(
            timeMillis = System.currentTimeMillis(),
            rate = 0.0f,
            sensorId = "493008040",
            sensorGen = 0,
            index = 1,
            viewMode = 0,
            source = "test",
            autoValue = 6.2f,
            rawValue = Float.NaN,
            sharedDisplayValue = 6.2f,
            sharedMgdl = 112,
            isMmol = true,
            displayValues = DisplayValues(
                primaryValue = 6.2f,
                primaryStr = "6.2",
                fullFormatted = "6.2",
            ),
        )
        val testIntent = Intent().apply {
            putExtra(AlarmActivity.EXTRA_ALERT_TYPE_ID, AlertType.LOW.id)
            putExtra(AlarmActivity.EXTRA_GLUCOSE_VAL, "3.4")
            putExtra(AlarmActivity.EXTRA_RATE, -1.4f)
            putExtra(Notify.EXTRA_ALARM_TEST, true)
        }
        val activity = Robolectric.buildActivity(AlarmActivity::class.java, testIntent).get()

        val testModel = activity.buildUiModel(testIntent, liveSnapshot)
        assertEquals("3.4", testModel.primaryGlucose)
        assertNull(testModel.secondaryGlucose)
        assertEquals("↘", testModel.trend)
        assertNull(testModel.glucoseColor)

        val liveIntent = Intent(testIntent).apply {
            putExtra(Notify.EXTRA_ALARM_TEST, false)
        }
        val liveModel = activity.buildUiModel(liveIntent, liveSnapshot)
        assertEquals("6.2", liveModel.primaryGlucose)
        assertEquals("→", liveModel.trend)
    }
}
