package tk.glucodata.drivers.ottai

import android.bluetooth.BluetoothAdapter
import android.os.Handler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import tk.glucodata.Applic
import tk.glucodata.SuperGattCallback

/** A connect that runs while Bluetooth is off. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OttaiRemovalTestApplication::class,
    shadows = [OttaiRemovalNatives::class, OttaiRecoveryGatt::class])
class OttaiBluetoothOffTests {
    private lateinit var manager: OttaiBleManager

    @Before
    fun setUp() {
        Applic.app = RuntimeEnvironment.getApplication() as Applic
        OttaiRemovalNatives.reset()
        manager = OttaiBleManager("70D07EDCB416", 0L)
        manager.mActiveDeviceAddress = "70:D0:7E:DC:B4:16"
    }

    @After
    fun tearDown() {
        field(SuperGattCallback::class.java, "stop").setBoolean(manager, true)
        manager.close()
    }

    @Test
    fun aConnectWhileBluetoothIsOffStaysIdleAndLooksAgain() {
        val adapter = shadowOf(BluetoothAdapter.getDefaultAdapter())
        adapter.setEnabled(false)
        assertTrue(manager.connectDevice(0L))
        // No phantom CONNECTING for the watchdog to sit on.
        assertEquals("IDLE", get("phase").toString())
        assertEquals(0L, get("lastBleActivityAtMs"))
        val retry = get("reconnectRunnable") as Runnable
        assertTrue((get("handler") as Handler).hasCallbacks(retry))
        adapter.setEnabled(true)
        retry.run()
        assertTrue(get("lastBleActivityAtMs") as Long > 0L)
        // Once a connect is under way, the retry queued while Bluetooth was off is gone.
        assertFalse((get("handler") as Handler).hasCallbacks(retry))
    }

    private fun field(type: Class<*>, name: String) = type.getDeclaredField(name).apply { isAccessible = true }
    private fun get(name: String): Any? = field(OttaiBleManager::class.java, name).get(manager)
}
