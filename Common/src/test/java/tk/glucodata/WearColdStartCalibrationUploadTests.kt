package tk.glucodata

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * After a watch process restart the synced calibration is only on disk, and a
 * standalone upload never starts the native Nightscout uploader. The JNI export
 * still has to emit the same mg/dL the watch would show, including a reading
 * the driver already corrected.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [NativeMirrorCalibrationInputs::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class WearColdStartCalibrationUploadTests {
    private val sensor = "AIDEX:COLDSTART1"
    private val timestamp = 1_786_358_640_000L
    private val stockMgdl = 100
    private val prefs get() =
        RuntimeEnvironment.getApplication().getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
    private val watch = SyncedWearCalibrationProvider
    private var previousUnit = 0

    @Before
    fun setUp() {
        previousUnit = Applic.unit
        Applic.app = RuntimeEnvironment.getApplication() as Applic
        Applic.unit = 0
        SensorIdentity.invalidateCaches()
        prefs.edit().clear().commit()
        restart()
        CalibrationAccess.unregisterForTests()
    }

    @After
    fun tearDown() {
        prefs.edit().clear().commit()
        restart()
        CalibrationAccess.unregisterForTests()
        SensorIdentity.invalidateCaches()
        Applic.unit = previousUnit
    }

    /** A new watch process: only what was saved is left. Native uploader stays off. */
    private fun restart() {
        val type = SyncedWearCalibrationProvider::class.java
        (type.getDeclaredField("payloads").apply { isAccessible = true }.get(watch) as MutableMap<*, *>).clear()
        type.getDeclaredField("restored").apply { isAccessible = true }.setBoolean(watch, false)
    }

    private fun payload(
        integratedByDriver: Boolean = false,
        vararg anchors: Double,
    ) = WearCalibrationPayload(
        sensorId = sensor,
        revision = 4L,
        valuesPrecalibrated = false,
        hideInitialWhenCalibrated = false,
        autoIntegratedByDriver = integratedByDriver,
        auto = WearCalibrationMode(anchors),
        raw = WearCalibrationMode(DoubleArray(0)),
    )

    private fun exportedSgv(autoMgdl: Int): Int =
        NightscoutCalibration.getNightscoutCalibrationOverride(sensor, 0, autoMgdl, 0, timestamp)

    @Test
    fun coldStartAppliesSavedCalibrationWithoutStartingTheNativeUploader() {
        watch.update(payload(anchors = doubleArrayOf(100.0, 118.0, timestamp.toDouble())))
        restart()
        CalibrationAccess.register(watch)

        val expected = Math.round(
            watch.getCalibratedValue(stockMgdl.toFloat(), timestamp, false, false, sensor),
        )
        assertTrue("saved calibration must change the stock reading", expected != stockMgdl)
        assertEquals(expected, exportedSgv(stockMgdl))
        assertEquals(expected, NightscoutCalibration.resolveNativeExportedValueMgdl(
            sensor, 0, stockMgdl, 0, timestamp))
    }

    @Test
    fun coldStartLeavesADriverCalibratedReadingUnchanged() {
        val alreadyCalibrated = 118
        watch.update(
            payload(
                integratedByDriver = true,
                anchors = doubleArrayOf(100.0, 118.0, timestamp.toDouble()),
            ),
        )
        restart()
        CalibrationAccess.register(watch)

        assertEquals(
            alreadyCalibrated.toFloat(),
            watch.getCalibratedValue(alreadyCalibrated.toFloat(), timestamp, false, false, sensor),
            0.001f,
        )
        assertEquals(alreadyCalibrated, exportedSgv(alreadyCalibrated))
    }
}
