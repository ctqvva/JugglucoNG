package tk.glucodata.drivers.sibionics

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothDevice
import tk.glucodata.Applic
import tk.glucodata.Natives
import tk.glucodata.SensorBluetooth
import tk.glucodata.SuperGattCallback
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Exercise the real driver and shared connect scheduler against a fake radio.
 * No storage, algorithm, or glucose output is required for this link-state bug. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = SibionicsPausedDisconnectTest.TestApplication::class,
    shadows = [SibionicsPausedDisconnectTest.NativeStub::class,
        SibionicsPausedDisconnectTest.DeviceStub::class, SibionicsPausedDisconnectTest.GattStub::class])
class SibionicsPausedDisconnectTest {
    class TestApplication : Applic() { override fun onCreate() {} }

    @Implements(value = Natives::class, callThroughByDefault = false)
    class NativeStub {
        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() {}
            @JvmStatic @Implementation fun getDeviceAddress(pointer: Long, scanned: Boolean): String = ADDRESS
        }
    }

    @Implements(BluetoothDevice::class)
    class DeviceStub : ShadowBluetoothDevice() {
        @RealObject private lateinit var actual: BluetoothDevice
        @Implementation
        public override fun connectGatt(context: Context, autoConnect: Boolean, callback: BluetoothGattCallback,
            transport: Int): BluetoothGatt = Shadow.newInstanceOf(BluetoothGatt::class.java).also {
                Shadow.extract<GattStub>(it).peer = actual
                opened.add(it)
            }
    }

    @Implements(value = BluetoothGatt::class, callThroughByDefault = false)
    class GattStub {
        lateinit var peer: BluetoothDevice
        val notify = BluetoothGattCharacteristic(SibionicsConstants.CHAR_NOTIFY_FF31,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).also {
            it.addDescriptor(BluetoothGattDescriptor(SibionicsConstants.CCCD, 0))
        }
        private val write = BluetoothGattCharacteristic(SibionicsConstants.CHAR_WRITE_FF32,
            BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
        private val service = BluetoothGattService(SibionicsConstants.SERVICE_FF30,
            BluetoothGattService.SERVICE_TYPE_PRIMARY).also {
            it.addCharacteristic(notify)
            it.addCharacteristic(write)
        }
        var closes = 0
        var disconnects = 0
        @Implementation fun getDevice(): BluetoothDevice = peer
        @Implementation fun getService(uuid: UUID): BluetoothGattService? =
            service.takeIf { uuid == it.uuid }
        @Implementation fun discoverServices(): Boolean = true
        @Implementation fun requestConnectionPriority(priority: Int): Boolean = true
        @Implementation fun setCharacteristicNotification(ch: BluetoothGattCharacteristic, enabled: Boolean): Boolean = true
        @Implementation fun writeDescriptor(descriptor: BluetoothGattDescriptor): Boolean = true
        @Implementation fun writeCharacteristic(ch: BluetoothGattCharacteristic): Boolean = true
        @Implementation fun disconnect() { disconnects++ }
        @Implementation fun close() { closes++ }
    }

    companion object {
        private const val ADDRESS = "02:00:00:00:00:01"
        private val opened = LinkedBlockingQueue<BluetoothGatt>()
    }

    private lateinit var driver: SibionicsBleManager
    private val gattField = SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }
    private val pendingField = SuperGattCallback::class.java.getDeclaredField("connectPending").apply { isAccessible = true }
    private fun field(name: String) = SibionicsBleManager::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun gatt() = gattField.get(driver) as BluetoothGatt?
    private fun phase() = field("phase").get(driver) as SibionicsLinkPhase
    private fun drain() = shadowOf((field("handler").get(driver) as Handler).looper).idle()

    @Before fun setUp() {
        Applic.app = RuntimeEnvironment.getApplication() as TestApplication
        opened.clear()
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        SensorBluetooth.blueone = SensorBluetooth()
        driver = SibionicsBleManager("SIBI:SYNTHETICGS1", 1L)
    }

    @After fun tearDown() {
        driver.setPause(true)
        driver.close()
        SensorBluetooth.blueone = null
        opened.clear()
    }

    private fun awaitAttempt(): BluetoothGatt {
        val attempt = opened.poll(5, TimeUnit.SECONDS) ?: error("No new Bluetooth GATT scheduled")
        // The base scheduler holds this monitor until connectGatt's result is stored.
        synchronized(driver) { assertSame(attempt, gatt()) }
        return attempt
    }

    private fun streaming(attempt: BluetoothGatt = run {
        assertTrue(driver.connectDevice(0))
        awaitAttempt()
    }): BluetoothGatt {
        driver.onConnectionStateChange(attempt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        drain()
        driver.onServicesDiscovered(attempt, BluetoothGatt.GATT_SUCCESS)
        val radio = Shadow.extract<GattStub>(attempt)
        driver.onDescriptorWrite(attempt, radio.notify.getDescriptor(SibionicsConstants.CCCD), BluetoothGatt.GATT_SUCCESS)
        // A syntactically valid page starts/refreshes the streaming phase. Empty
        // synthetic payload avoids changing the user's or fixture's medical history.
        emitEmptyPage(attempt)
        drain()
        assertEquals(SibionicsLinkPhase.STREAMING, phase())
        assertTrue(driver.hasLocallyConnectedGatt())
        return attempt
    }

    private fun emitEmptyPage(attempt: BluetoothGatt) {
        val page = byteArrayOf(0xAA.toByte(), 0x55, 9, 0, 0)
        page[4] = SibionicsProtocol.checksum(page, 4)
        driver.onCharacteristicChanged(attempt, Shadow.extract<GattStub>(attempt).notify, page)
    }

    private fun pausedRelease(attempt: BluetoothGatt) {
        // Exactly the two driver calls made by SensorOwnershipRuntime.release.
        driver.setPause(true)
        driver.disconnect()
        assertEquals(1, Shadow.extract<GattStub>(attempt).disconnects)
        driver.onConnectionStateChange(attempt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
    }

    @Test fun physicalDisconnectWhilePausedClearsFreshStreamingLinkWithoutReconnect() {
        val a = streaming()
        pausedRelease(a)
        drain()
        assertTrue(driver.pauseRequested())
        assertNull(gatt())
        assertEquals(SibionicsLinkPhase.IDLE, phase())
        assertFalse(driver.hasLocallyConnectedGatt())
        assertEquals(0L, field("reconnectDueAtMs").getLong(driver))
        assertFalse(pendingField.getBoolean(driver))
        assertFalse(driver.connectDevice(0))
        assertTrue(opened.isEmpty())
        assertTrue(Shadow.extract<GattStub>(a).closes > 0)

        // Null current GATT must not make a late retired callback look current.
        driver.onConnectionStateChange(a, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        emitEmptyPage(a)
        drain()
        assertNull(gatt())
        assertEquals(SibionicsLinkPhase.IDLE, phase())
        assertTrue(driver.pauseRequested())

        driver.setPause(false)
        assertTrue(driver.connectDevice(0))
        val b = awaitAttempt()
        assertNotSame(a, b)
        streaming(b)
    }

    @Test fun immediateResumeBeforeHandlerCleanupRetiresOldGattAndProtectsReplacement() {
        val a = streaming()
        // The queued connection handler needs this monitor. Holding it reproduces
        // resume immediately after Android's callback, before handler cleanup.
        synchronized(driver) {
            pausedRelease(a)
            driver.setPause(false)
            assertTrue(driver.connectDevice(0))
        }
        val b = awaitAttempt()
        streaming(b)

        // Multiple late callbacks from A must not invalidate B's proof or
        // notification session, even after A's initial cleanup has been processed.
        driver.onConnectionStateChange(a, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        driver.onConnectionStateChange(a, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        driver.onConnectionStateChange(a, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        drain()
        assertSame(b, gatt())
        assertEquals(SibionicsLinkPhase.STREAMING, phase())
        assertTrue(driver.hasLocallyConnectedGatt())
        assertEquals(0, Shadow.extract<GattStub>(b).closes)
        assertTrue(opened.isEmpty())
    }

    @Test fun explicitSoftDisconnectClearsSharedProofBeforeRetiredCallback() {
        val a = streaming()
        driver.softDisconnect()
        assertNull(gatt())
        assertNull(SuperGattCallback::class.java.getDeclaredField("locallyConnectedGatt").apply {
            isAccessible = true
        }.get(driver))
        assertTrue(driver.pauseRequested())

        driver.softReconnect()
        val b = awaitAttempt()
        streaming(b)
        driver.onConnectionStateChange(a, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        drain()
        assertSame(b, gatt())
        assertTrue(driver.hasLocallyConnectedGatt())
    }

    @Test fun duplicateConnectAgainstFreshStreamingGattStillCoalesces() {
        val a = streaming()
        assertTrue(driver.connectDevice(0))
        drain()
        assertSame(a, gatt())
        assertFalse(pendingField.getBoolean(driver))
        assertTrue(opened.isEmpty())
        assertEquals(0, Shadow.extract<GattStub>(a).closes)
    }
}
