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
import tk.glucodata.R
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
        OttaiBleManager.activateRequestedFor = null
        // The retry below can arm the NFC wake, which is process-wide.
        OttaiNfc.disarmActivationRetry("70D07EDCB416")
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

    @Test
    fun aFreshActivationWhileBluetoothIsOffWaitsForBluetoothRatherThanForItsScan() {
        val adapter = shadowOf(BluetoothAdapter.getDefaultAdapter())
        adapter.setEnabled(false)
        OttaiBleManager.activateRequestedFor = "70D07EDCB416"
        // Setup arms the wait directly: it declines, and the connect that follows waits for Bluetooth.
        assertFalse(manager.awaitFreshActivationAdvertisement())
        assertTrue(manager.connectDevice(0L))
        assertFalse(get("activationCandidateDiscoveryPending") as Boolean)
        assertEquals("IDLE", get("phase").toString())
        // Setup shows what it waits for, also after a reconnect (a loss alarm's) marked a loss of signal.
        assertEquals(Applic.app.getString(R.string.status_bluetooth_off), manager.getDetailedBleStatus())
        manager.reconnect(System.currentTimeMillis())
        assertEquals(Applic.app.getString(R.string.status_bluetooth_off), manager.getDetailedBleStatus())
        val retry = get("reconnectRunnable") as Runnable
        assertTrue((get("handler") as Handler).hasCallbacks(retry))
        // Back on, the retry arms the scan, and nothing connects by the old address beside it.
        adapter.setEnabled(true)
        retry.run()
        assertTrue(get("activationCandidateDiscoveryPending") as Boolean)
        assertFalse((get("handler") as Handler).hasCallbacks(retry))
    }

    @Test
    fun anActivationAskedAgainWhileBluetoothIsOffScansOnceItIsBack() {
        val adapter = shadowOf(BluetoothAdapter.getDefaultAdapter())
        adapter.setEnabled(false)
        OttaiBleManager.activateRequestedFor = "70D07EDCB416"
        // An earlier wait for the sensor's advertisement ran out.
        field(OttaiBleManager::class.java, "freshActivationAdvertisementAbandoned").setBoolean(manager, true)
        assertFalse(manager.awaitFreshActivationAdvertisement())
        assertTrue(manager.connectDevice(0L))
        val retry = get("reconnectRunnable") as Runnable
        adapter.setEnabled(true)
        retry.run()
        // The retry asked for again scans for it rather than connecting by the old address.
        assertTrue(get("activationCandidateDiscoveryPending") as Boolean)
    }

    private fun field(type: Class<*>, name: String) = type.getDeclaredField(name).apply { isAccessible = true }
    private fun get(name: String): Any? = field(OttaiBleManager::class.java, name).get(manager)
}
