package tk.glucodata.drivers.ottai

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OttaiTemperatureHistoryStorageTests {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun collidingSamplesBothSurviveUntilTheRetimeMovesOne() {
        val id = "TEMPTESTCOLLIDE"
        val minute = 60_000L
        val t = 1_800_000_000_000L
        OttaiRegistry.appendTemperatureHistory(context, id, listOf(OttaiRegistry.TemperatureRecord(41, t, 30f)))
        OttaiRegistry.appendTemperatureHistory(context, id, listOf(OttaiRegistry.TemperatureRecord(42, t, 33f)))

        OttaiRegistry.retimeTemperatureHistory(
            context,
            id,
            dataNos = intArrayOf(41, 42),
            provisionalTimestampsMs = longArrayOf(t, t + minute),
            correctedTimestampsMs = longArrayOf(t - minute, t),
        )

        assertEquals(
            listOf(
                OttaiRegistry.TemperatureRecord(41, t - minute, 30f),
                OttaiRegistry.TemperatureRecord(42, t, 33f),
            ),
            OttaiRegistry.loadTemperatureHistory(context, id),
        )
    }
}
