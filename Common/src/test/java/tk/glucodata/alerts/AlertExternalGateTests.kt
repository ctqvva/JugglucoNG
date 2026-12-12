package tk.glucodata.alerts

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.Applic
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.LiveReadingLanes
import tk.glucodata.Natives
import tk.glucodata.SensorBluetooth
import tk.glucodata.SensorIdentity
import tk.glucodata.SuperGattCallback
import tk.glucodata.drivers.ManagedBluetoothSensorDriver
import tk.glucodata.ui.DisplayValues

/**
 * Validation-gate regression: a gated (unvalidated) managed sensor must not
 * adopt glucose into alert state, and switching to it must invalidate the
 * previous sensor's cached glucose/trend instead of evaluating alerts
 * against it under the fresh timestamp. On-device presentation is untouched
 * (these tests only exercise the alarm boundary).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = AlertExternalGateTests.TestApplication::class,
    shadows = [AlertExternalGateTests.DisplaySource::class,
        AlertExternalGateTests.ConfigSource::class,
        AlertExternalGateTests.NativeSource::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class AlertExternalGateTests {
    class TestApplication : Applic() { override fun onCreate() {} }

    private class FakeGatedDriver(private val serial: String) : SuperGattCallback(serial, 0L, 0),
        ManagedBluetoothSensorDriver {
        private var mode = 0
        override var viewMode: Int
            get() = mode
            set(value) { mode = value }
        override fun allowsExternalPublication(): Boolean = false
        override fun matchesManagedSensorId(sensorId: String?): Boolean =
            SensorIdentity.matches(serial, sensorId)
        override fun getManagedUiSnapshot(activeSensorId: String?) = null
    }

    @Implements(CurrentDisplaySource::class)
    class DisplaySource {
        companion object {
            var current: CurrentDisplaySource.Snapshot? = null

            @JvmStatic @Implementation
            fun resolveCurrent(maxAgeMillis: Long, preferredSensorId: String?, historyWindowMs: Long):
                CurrentDisplaySource.Snapshot? = current

            @JvmStatic @Implementation
            fun resolveIncomingReading(reading: LiveReadingLanes, rate: Float, time: Long, sensor: String?,
                generation: Int, index: Int, source: String, historyWindowMs: Long,
                preferIncomingSample: Boolean): CurrentDisplaySource.Snapshot? {
                val value = reading.stockAuto
                return snapshot(time, value, sensor)
            }

            fun snapshot(time: Long, value: Float, sensor: String?): CurrentDisplaySource.Snapshot =
                CurrentDisplaySource.Snapshot(
                    time, 0f, sensor, 0, 0, 0, "managed", value, Float.NaN, value,
                    value.toInt(), false,
                    DisplayValues(value, primaryStr = "$value", fullFormatted = "$value mg/dL"),
                )
        }
    }

    @Implements(AlertRepository::class)
    class ConfigSource {
        @Implementation
        fun loadConfig(type: AlertType) = AlertDefaults.defaultConfig(type, false)
    }

    @Implements(value = Natives::class, callThroughByDefault = false)
    class NativeSource {
        companion object {
            @JvmStatic @Implementation fun readalarmsuspension(kind: Int): Short = 30
        }
    }

    private val gatedSerial = "SIBI:GATED00001"
    private lateinit var fakeDriver: FakeGatedDriver

    private fun field(name: String): Any? {
        val f = AlertRuntimeManager::class.java.getDeclaredField(name)
        f.isAccessible = true
        return f.get(AlertRuntimeManager)
    }

    @Before fun setUp() {
        Applic.app = RuntimeEnvironment.getApplication() as TestApplication
        assertTrue(AlertRuntimeManager.resetForTests())
        Applic.app.getSharedPreferences("signal_restored_reading", Context.MODE_PRIVATE)
            .edit().clear().commit()
        DisplaySource.current = null
        fakeDriver = FakeGatedDriver(gatedSerial)
        SensorBluetooth.gattcallbacks.add(fakeDriver)
    }

    @After fun tearDown() {
        SensorBluetooth.gattcallbacks.remove(fakeDriver)
        DisplaySource.current = null
        assertTrue("runtime worker failed to terminate", AlertRuntimeManager.resetForTests())
    }

    @Test
    fun gatedReadingInvalidatesPreviousSensorsCachedGlucose() {
        val t0 = 1_700_000_000_000L
        // Validated sensor seeds alert state (default allows publication).
        AlertRuntimeManager.onNewReading(
            "validated-sensor", LiveReadingLanes.stock(100f, Float.NaN), 0f, t0, 0,
        )
        assertEquals(100f, field("lastGlucoseValue") as Float, 0.001f)

        // The gated sensor's reading must not be adopted, and must clear the
        // previous sensor's cached value/trend/snapshot.
        val evaluation = AlertRuntimeManager.onNewReading(
            gatedSerial, LiveReadingLanes.stock(180f, Float.NaN), 0f, t0 + 60_000L, 0,
        )
        assertFalse(evaluation.standardGlucoseAlertHandled)
        assertTrue((field("lastGlucoseValue") as Float).isNaN())
        assertTrue((field("lastRate") as Float).isNaN())
        assertNull(field("lastDisplaySnapshot"))
        // Loss-of-signal time tracking still advances.
        assertEquals(t0 + 60_000L, field("lastReadingTimeMs") as Long)
    }

    @Test
    fun managedFallbackSyncInvalidatesPreviousSensorsCachedGlucose() {
        val t0 = 1_700_000_000_000L
        AlertRuntimeManager.onNewReading(
            "validated-sensor", LiveReadingLanes.stock(100f, Float.NaN), 0f, t0, 0,
        )
        assertEquals(100f, field("lastGlucoseValue") as Float, 0.001f)

        // resolveCurrent now falls back to the gated managed snapshot: the
        // periodic sync must invalidate rather than adopt/re-publish it.
        DisplaySource.current = DisplaySource.snapshot(t0 + 120_000L, 180f, gatedSerial)
        AlertRuntimeManager.ensureMonitoring()

        assertTrue((field("lastGlucoseValue") as Float).isNaN())
        assertNull(field("lastDisplaySnapshot"))
        assertEquals(t0 + 120_000L, field("lastReadingTimeMs") as Long)
    }
}
