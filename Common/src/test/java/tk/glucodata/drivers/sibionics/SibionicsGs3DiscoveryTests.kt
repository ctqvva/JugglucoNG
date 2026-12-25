package tk.glucodata.drivers.sibionics

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.os.Handler
import java.time.Duration
import java.util.UUID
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import tk.glucodata.Applic
import tk.glucodata.Natives
import tk.glucodata.SuperGattCallback

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Gs3DiscoveryApp::class, shadows = [Gs3DiscoveryNatives::class, Gs3Gatt::class])
class SibionicsGs3DiscoveryTests {
    private val address = "02:00:00:00:00:01"
    private lateinit var manager: SibionicsGs3BleManager
    private lateinit var handler: Handler
    private lateinit var gatt: BluetoothGatt
    private lateinit var radio: Gs3Gatt

    @Before fun setUp() {
        Applic.app = RuntimeEnvironment.getApplication() as Applic
        manager = SibionicsGs3BleManager("SIBI:TESTGS300001", 0L)
        handler = field("handler") as Handler
        shadowOf(handler.looper).pause()
        connect()
    }

    @After fun tearDown() {
        manager.close()
    }

    private fun field(name: String) =
        manager.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(manager)

    private fun reconnectQueued() = handler.hasCallbacks(field("reconnectRunnable") as Runnable)
    private fun advance(ms: Long) = shadowOf(handler.looper).idleFor(Duration.ofMillis(ms))

    private fun connect(mac: String = address) {
        gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        radio = Shadow.extract(gatt)
        radio.address = mac
        SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }
            .set(manager, gatt)
        manager.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        advance(250)
        assertEquals(1, radio.discoveries)
    }

    private fun discovered(status: Int = BluetoothGatt.GATT_SUCCESS) {
        manager.onServicesDiscovered(gatt, status)
        shadowOf(handler.looper).idle()
    }

    private fun exhaustDiscovery(status: Int = BluetoothGatt.GATT_SUCCESS) {
        repeat(3) {
            assertEquals(it + 1, radio.discoveries)
            discovered(status)
            if (it < 2) advance(3_000)
        }
        assertTrue(radio.closed)
    }

    @Test fun slowDiscoveryThenMissingServiceRecoversWithoutOverlappingRequests() {
        advance(5_500)
        assertEquals(1, radio.discoveries)
        discovered()
        discovered() // duplicate callback during retry delay
        advance(2_999)
        assertEquals(1, radio.discoveries)
        advance(1)
        assertEquals(2, radio.discoveries)
        radio.complete = true
        discovered()
        assertTrue(radio.readIdentity)
        assertTrue(manager.matchDeviceName(null, address))
        assertFalse(reconnectQueued())
        assertFalse(handler.hasCallbacks(field("discoveryTimeoutRunnable") as Runnable))
    }

    @Test fun previouslyWorkingAddressGetsFreshGattThenRemainsEligibleForPeriodicRecovery() {
        radio.complete = true
        discovered()
        assertTrue(radio.readIdentity)
        manager.onConnectionStateChange(gatt, 8, BluetoothProfile.STATE_DISCONNECTED)
        shadowOf(handler.looper).idle()
        assertTrue(reconnectQueued())
        connect()
        exhaustDiscovery()
        assertTrue(reconnectQueued())
        assertTrue(manager.matchDeviceName(null, address))

        val stale = gatt
        connect()
        manager.onServicesDiscovered(stale, BluetoothGatt.GATT_SUCCESS)
        exhaustDiscovery()
        assertFalse(reconnectQueued())
        assertTrue(manager.matchDeviceName(null, address))
        connect()
        radio.complete = true
        discovered()
        assertTrue(radio.readIdentity)
    }

    @Test fun differentAddressCannotInheritCompatibility() {
        radio.complete = true
        discovered()
        manager.onConnectionStateChange(gatt, 8, BluetoothProfile.STATE_DISCONNECTED)
        shadowOf(handler.looper).idle()
        val other = "02:00:00:00:00:02"
        connect(other)
        radio.partial = true
        exhaustDiscovery()
        assertFalse(manager.matchDeviceName(null, other))
        assertFalse(reconnectQueued())
    }

    @Test fun failedDiscoveryIsNotEvidenceOfIncompatibility() {
        exhaustDiscovery(BluetoothGatt.GATT_FAILURE)
        assertTrue(reconnectQueued())
        assertTrue(manager.matchDeviceName(null, address))
    }

    @Test fun oneIncompleteResultAfterTwoTransportFailuresDoesNotRejectTheAddress() {
        radio.accept = false
        discovered(BluetoothGatt.GATT_FAILURE)
        advance(3_000)
        assertEquals(2, radio.discoveries)
        radio.accept = true
        advance(3_000)
        assertEquals(3, radio.discoveries)
        discovered()
        assertTrue(reconnectQueued())
        assertTrue(manager.matchDeviceName(null, address))
    }

    @Test fun stoppingDuringRetryCancelsDiscoveryAndRecovery() {
        discovered()
        manager.softDisconnect()
        advance(30_000)
        assertEquals(1, radio.discoveries)
        assertTrue(radio.closed)
        assertFalse(reconnectQueued())
    }

    @Test fun silentDiscoveryClosesTheLinkBeforeRetrying() {
        advance(9_000)
        assertEquals(1, radio.discoveries)
        assertTrue(radio.closed)
        assertTrue(reconnectQueued())
        discovered()
        assertTrue(manager.matchDeviceName(null, address))
    }
}

class Gs3DiscoveryApp : Applic() {
    override fun onCreate() {}
}

@Implements(value = Natives::class, callThroughByDefault = false)
class Gs3DiscoveryNatives {
    companion object {
        @JvmStatic @Implementation fun __staticInitializer__() {}
    }
}

@Implements(value = BluetoothGatt::class, callThroughByDefault = false)
class Gs3Gatt {
    lateinit var address: String
    var discoveries = 0
    var accept = true
    var complete = false
    var partial = false
    var readIdentity = false
    var closed = false

    @Suppress("DEPRECATION")
    @Implementation fun getDevice(): BluetoothDevice = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address)
    @Implementation fun discoverServices(): Boolean {
        discoveries++
        return accept
    }
    @Implementation fun close() { closed = true }
    @Implementation fun readCharacteristic(characteristic: BluetoothGattCharacteristic): Boolean {
        readIdentity = characteristic.uuid == SibionicsGs3Identity.SERIAL_NUMBER_STRING
        return readIdentity
    }

    @Implementation fun getService(uuid: UUID): BluetoothGattService? {
        val service = BluetoothGattService(uuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        fun add(id: UUID) = service.addCharacteristic(BluetoothGattCharacteristic(id, 0, 0))
        when (uuid) {
            SibionicsConstants.SERVICE_FF30 -> {
                if (!complete && !partial) return null
                add(SibionicsConstants.CHAR_NOTIFY_FF31)
                if (complete) add(SibionicsConstants.CHAR_WRITE_FF32)
            }
            SibionicsGs3Identity.DEVICE_INFORMATION_SERVICE -> add(SibionicsGs3Identity.SERIAL_NUMBER_STRING)
            else -> return null
        }
        return service
    }
}
