package tk.glucodata.drivers.futan

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import tk.glucodata.Natives
import tk.glucodata.SensorBluetooth
import tk.glucodata.UiRefreshBus
import tk.glucodata.WearPrefsSync
import tk.glucodata.settings.KEY_SENSOR_UPDATE_INTERVAL
import tk.glucodata.settings.SettingsRegistry

/**
 * Wear-side verification that Futan update-interval changes sent by the phone through
 * [WearPrefsSync] update the watch's [FutanPersistence] and live [FutanBleManager],
 * preserve latest-selection ordering under out-of-order delivery, and stop remote
 * SUB_CURRENT polling when set to 5 minutes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = WearFutanIntervalSyncTests.TestWearApp::class,
    shadows = [
        WearFutanIntervalSyncTests.ShadowWearNatives::class,
        WearFutanIntervalSyncTests.ShadowNoRefresh::class,
    ],
)
@ConscryptMode(ConscryptMode.Mode.OFF)
class WearFutanIntervalSyncTests {

    class TestWearApp : Applic() {
        override fun onCreate() = Unit
    }

    @Implements(UiRefreshBus::class)
    class ShadowNoRefresh {
        companion object {
            @JvmStatic @Implementation fun requestDataRefresh() = Unit
            @JvmStatic @Implementation fun requestSyncedDataRefresh() = Unit
            @JvmStatic @Implementation fun requestStatusRefresh() = Unit
        }
    }

    @Implements(Natives::class, callThroughByDefault = false)
    class ShadowWearNatives {
        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() {}
            @JvmStatic @Implementation fun finishSensorById(id: String?): Boolean = true
            @JvmStatic @Implementation fun getDeviceAddress(ptr: Long, local: Boolean): String? = null
            @JvmStatic @Implementation fun getSensorStartmsec(ptr: Long): Long = 0L
        }
    }

    private lateinit var app: TestWearApp
    private var previousApp: Applic? = null
    private val sensorId = "26100AD6517F07"

    @Before
    fun setUp() {
        previousApp = Applic.app
        app = RuntimeEnvironment.getApplication() as TestWearApp
        Applic.app = app
        FutanPersistence.clear(app)
        app.getSharedPreferences(SettingsRegistry.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        SensorBluetooth.gattcallbacks.clear()
    }

    @After
    fun tearDown() {
        SensorBluetooth.gattcallbacks.filterIsInstance<FutanBleManager>().forEach {
            it.terminateManagedSensor(wipeData = false)
        }
        SensorBluetooth.gattcallbacks.clear()
        FutanPersistence.clear(app)
        Applic.app = previousApp
    }

    @Test
    fun wearPrefsSyncRoutesIntervalUpdatesToWatchOwnerWithOrderingAndStopsFiveMinutePolling() {
        assertTrue("Wear flavor must report Applic.isWearable == true", Applic.isWearable)

        FutanPersistence.setSerialNumber(app, sensorId)
        FutanPersistence.setUpdateIntervalForSensor(app, sensorId, FutanUpdateInterval.MIN_1)

        val manager = FutanBleManager(sensorId, 0L)
        SensorBluetooth.gattcallbacks.add(manager)
        assertEquals(FutanUpdateInterval.MIN_1, manager.getUpdateInterval())

        val alias = FutanLogRedaction.exportAlias(sensorId)
        val payload15s = "v1\ns:$KEY_SENSOR_UPDATE_INTERVAL=$alias|15|1001\n".toByteArray(Charsets.UTF_8)
        val payload5m = "v1\ns:$KEY_SENSOR_UPDATE_INTERVAL=$alias|300|1002\n".toByteArray(Charsets.UTF_8)

        // Apply newer 5m selection first, then deliver out-of-order older 15s packet.
        assertTrue(WearPrefsSync.apply(app, payload5m) > 0)
        assertEquals(FutanUpdateInterval.MIN_5, FutanPersistence.getUpdateInterval(app))
        assertEquals(FutanUpdateInterval.MIN_5, manager.getUpdateInterval())
        assertFalse(manager.getUpdateInterval().requiresSubCurrentPolling)

        // Out-of-order older revision (1001 < 1002) must NOT revert 5m back to 15s.
        WearPrefsSync.apply(app, payload15s)
        assertEquals(FutanUpdateInterval.MIN_5, FutanPersistence.getUpdateInterval(app))
        assertEquals(FutanUpdateInterval.MIN_5, manager.getUpdateInterval())

        // Newer 30s selection (1003 > 1002) updates both persistence and active watch driver.
        val payload30s = "v1\ns:$KEY_SENSOR_UPDATE_INTERVAL=$alias|30|1003\n".toByteArray(Charsets.UTF_8)
        assertTrue(WearPrefsSync.apply(app, payload30s) > 0)
        assertEquals(FutanUpdateInterval.SEC_30, FutanPersistence.getUpdateInterval(app))
        assertEquals(FutanUpdateInterval.SEC_30, manager.getUpdateInterval())
        assertTrue(manager.getUpdateInterval().requiresSubCurrentPolling)

        // Selection for a different Futan sensor alias must not affect the active watch sensor.
        val otherAlias = FutanLogRedaction.exportAlias("CB123412750817")
        val payloadOther = "v1\ns:$KEY_SENSOR_UPDATE_INTERVAL=$otherAlias|15|1004\n".toByteArray(Charsets.UTF_8)
        WearPrefsSync.apply(app, payloadOther)
        assertEquals(FutanUpdateInterval.SEC_30, FutanPersistence.getUpdateInterval(app))
        assertEquals(FutanUpdateInterval.SEC_30, manager.getUpdateInterval())
    }
}
