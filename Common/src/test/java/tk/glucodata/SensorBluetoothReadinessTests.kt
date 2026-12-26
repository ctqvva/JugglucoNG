package tk.glucodata

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import org.robolectric.shadow.api.Shadow
import tk.glucodata.drivers.ManagedBluetoothSensorDriver
import tk.glucodata.drivers.ManagedSensorIdentityRegistry

/** Actual radio lifecycle; only persisted-driver construction and JNI are faked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = RadioReadinessTestApplication::class,
    shadows = [RadioReadinessNatives::class, RadioReadinessRegistry::class])
class SensorBluetoothReadinessTests {
    private val app get() = RuntimeEnvironment.getApplication() as RadioReadinessTestApplication
    private val adapter get() = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val permissions = arrayOf(Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
    private val actions = listOf(BluetoothAdapter.ACTION_STATE_CHANGED,
        BluetoothDevice.ACTION_BOND_STATE_CHANGED, BluetoothDevice.ACTION_PAIRING_REQUEST)
    private var previous: SensorBluetooth? = null
    private val previousBluetoothStatics = mutableMapOf<String, Any?>()
    private var previousAlarms: GlucoseAlarmHandler? = null

    @Before fun init() {
        Applic.app = app
        previous = SensorBluetooth.blueone
        SensorBluetooth.blueone = null
        SensorBluetooth.gattcallbacks.clear()
        for (name in listOf("mBluetoothManager", "mBluetoothAdapter")) {
            SensorBluetooth::class.java.getDeclaredField(name).apply { isAccessible = true }.let {
                previousBluetoothStatics[name] = it.get(null)
                it.set(null, null)
            }
        }
        previousAlarms = SuperGattCallback.glucosealarms
        SuperGattCallback.glucosealarms = object : GlucoseAlarmHandler {
            override fun handlealarm() {}
            override fun setLossAlarm() {}
            override fun setagealarm(numsec: Long, showtime: Long) {}
        }
        RadioReadinessRegistry.drivers.clear()
        RadioReadinessNatives.active = emptyArray()
        shadowOf(app).grantPermissions(*permissions)
        shadowOf(adapter).setEnabled(true)
    }

    @After fun finish() {
        SensorBluetooth.destructor()
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.blueone = previous
        for ((name, value) in previousBluetoothStatics) {
            SensorBluetooth::class.java.getDeclaredField(name).apply { isAccessible = true }.set(null, value)
        }
        SuperGattCallback.glucosealarms = previousAlarms
        RadioReadinessRegistry.drivers.clear()
        RadioReadinessNatives.active = emptyArray()
    }

    private fun receiverCount(action: String): Int = shadowOf(app).registeredReceivers.count { it.intentFilter.hasAction(action) }
    private fun assertReceivers(count: Int) = actions.forEach { assertEquals(it, count, receiverCount(it)) }

    @Test fun emptyArmRegistersReceiverEvenWithAdapterOffAndNoPendingScan() {
        shadowOf(adapter).setEnabled(false)
        SensorBluetooth.start(true)
        assertTrue("initialized transport is ready to observe the next adapter ON event",
            SensorBluetooth.blueone.bluetoothStarted)
        assertReceivers(1)
        SensorBluetooth.start(true)
        assertReceivers(1)
        assertFalse("arming must not turn on the system Bluetooth adapter", adapter.isEnabled)
    }

    @Test fun setupArrivingWhileAdapterOffWaitsForOnWithoutResumingPausedDriver() {
        shadowOf(adapter).setEnabled(false)
        SensorBluetooth.start(true)
        val holder = SensorBluetooth.blueone
        val driver = Driver("BLE-LATE", bluetooth = true)
        val paused = Driver("BLE-PAUSED", bluetooth = true).apply { setPause(true) }
        RadioReadinessRegistry.drivers[driver.SerialNumber] = driver
        RadioReadinessRegistry.drivers[paused.SerialNumber] = paused
        SensorBluetooth.ensurePersistedManagedCallbacks()
        assertTrue(SensorBluetooth.gattcallbacks.containsAll(listOf(driver, paused)))
        assertEquals(0, driver.starts)
        assertEquals(0, paused.starts)
        shadowOf(adapter).setEnabled(true)
        app.sendBroadcast(Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
            .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertSame(holder, SensorBluetooth.blueone)
        assertTrue(holder.bluetoothStarted)
        assertEquals("adapter ON must start the late callback", 1, driver.starts)
        assertEquals("adapter ON must not undo the existing pause", 0, paused.starts)
        assertTrue(paused.pauseRequested())
    }

    @Test fun optionalPairingReceiverRejectionDoesNotBlockOtherBleSensors() {
        app.rejectPairingReceiver = true
        val driver = Driver("BLE-NO-PIN", bluetooth = true)
        RadioReadinessRegistry.drivers[driver.SerialNumber] = driver
        SensorBluetooth.start(true)
        val holder = SensorBluetooth.blueone
        assertTrue("pairing-receiver registration was optional before this fix", holder.bluetoothStarted)
        assertEquals(1, receiverCount(BluetoothAdapter.ACTION_STATE_CHANGED))
        assertEquals(1, receiverCount(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        assertEquals(0, receiverCount(BluetoothDevice.ACTION_PAIRING_REQUEST))
        assertEquals("unrelated physical sensor must still start", 1, driver.starts)
        app.rejectPairingReceiver = false
        SensorBluetooth.start(true)
        assertSame(holder, SensorBluetooth.blueone)
        assertReceivers(1)
        assertEquals("retrying an optional receiver must not restart this callback", 1, driver.starts)
    }

    @Test fun failedPermissionCannotReportReadyAndGrantCanRepairSameHolder() {
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        SensorBluetooth.start(true)
        val holder = SensorBluetooth.blueone
        assertFalse("a missing-permission holder cannot receive Bluetooth state changes", holder.bluetoothStarted)
        assertReceivers(0)
        shadowOf(app).grantPermissions(*permissions)
        SensorBluetooth.start(true)
        assertSame(holder, SensorBluetooth.blueone)
        assertTrue(holder.bluetoothStarted)
        assertReceivers(1)
    }

    @Test fun recordsOnlyHolderArmsExistingManagedCallbackAndReceivesRealAdapterOff() {
        assertTrue(SensorBluetooth.syncNativeDevicesNoBluetooth())
        val holder = SensorBluetooth.blueone
        val driver = Driver("BLE-READY", bluetooth = true)
        SensorBluetooth.gattcallbacks.add(driver)
        assertFalse(holder.bluetoothStarted)
        SensorBluetooth.start(true)
        assertSame(holder, SensorBluetooth.blueone)
        assertSame(driver, SensorBluetooth.gattcallbacks.single())
        assertTrue(holder.bluetoothStarted)
        assertReceivers(1)
        assertEquals("arming must actually connect the already materialized callback", 1, driver.starts)
        val follower = Driver("NET-READY", bluetooth = false)
        SensorBluetooth.gattcallbacks.add(follower)
        shadowOf(adapter).setEnabled(false)
        app.sendBroadcast(Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
            .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("real adapter event must reach the managed driver", 1, driver.adapterOffs)
        assertEquals("an Android Bluetooth event cannot stop a network source", 0, follower.adapterOffs)
        assertTrue("adapter off is not uninitialized transport", holder.bluetoothStarted)
    }

    @Test fun actualAdapterOffInvalidatesPeriodicReceiptButRoutineGattDisconnectDoesNot() {
        val driver = Driver("BLE-PERIODIC-OFF", bluetooth = true, periodic = true)
        RadioReadinessRegistry.drivers[driver.SerialNumber] = driver
        SensorBluetooth.start(true)
        val serial = driver.SerialNumber
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        driver.mBluetoothGatt = gatt
        driver.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        val sample = System.currentTimeMillis()
        driver.accepted(sample)
        assertEquals(sample, SensorOwnershipRuntime.freshLocalReadingSample(serial))
        driver.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
        driver.mBluetoothGatt = null
        assertTrue("normal periodic disconnect keeps an accepted receipt", SensorOwnershipRuntime.readsLocally(serial))
        assertEquals(sample, SensorOwnershipRuntime.freshLocalReadingSample(serial))
        fun adapterState(enabled: Boolean) {
            shadowOf(adapter).setEnabled(enabled)
            app.sendBroadcast(Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE,
                if (enabled) BluetoothAdapter.STATE_ON else BluetoothAdapter.STATE_OFF))
            shadowOf(android.os.Looper.getMainLooper()).idle()
        }
        try {
            adapterState(false)
            assertFalse("adapter OFF is not a routine disconnect", SensorOwnershipRuntime.readsLocally(serial))
            assertNull(SensorOwnershipRuntime.freshLocalReadingSample(serial))
            assertFalse(SensorOwnershipRuntime.canRetryLocalReadingProof(serial, sample))
            driver.accepted(sample + 1L) // old queued work while Bluetooth remains off
            assertNull(SensorOwnershipRuntime.freshLocalReadingSample(serial))
            adapterState(true)
            assertNull("turning Bluetooth on restores the radio, not an old receipt", SensorOwnershipRuntime.freshLocalReadingSample(serial))
            val next = Shadow.newInstanceOf(BluetoothGatt::class.java)
            driver.mBluetoothGatt = next
            driver.onConnectionStateChange(next, 0, BluetoothProfile.STATE_CONNECTED)
            driver.accepted(sample + 2L)
            assertEquals(sample + 2L, SensorOwnershipRuntime.freshLocalReadingSample(serial))
        } finally { adapterState(true) }
    }

    @Test fun logicalBluetoothDisableClearsPeriodicProofEvenWhenSystemAdapterStaysOn() {
        val first = Driver("BLE-PERIODIC-DISARM", bluetooth = true, periodic = true)
        val serial = first.SerialNumber
        RadioReadinessRegistry.drivers[serial] = first
        SensorBluetooth.start(true)
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        first.mBluetoothGatt = gatt
        first.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        val sample = System.currentTimeMillis()
        first.accepted(sample)
        first.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
        first.mBluetoothGatt = null
        assertTrue(SensorOwnershipRuntime.readsLocally(serial))
        // The real records-only transition removes and rematerializes the
        // roster. Keeping the same persisted lane must not keep an old proof.
        val replacement = Driver(serial, bluetooth = true, periodic = true)
        RadioReadinessRegistry.drivers[serial] = replacement
        assertTrue(adapter.isEnabled)
        assertTrue(SensorBluetooth.syncNativeDevicesNoBluetooth())
        assertTrue(adapter.isEnabled)
        assertFalse(SensorBluetooth.blueone.bluetoothStarted)
        assertSame(replacement, SensorBluetooth.gattcallbacks.single())
        assertNull(SensorOwnershipRuntime.freshLocalReadingSample(serial))
        assertFalse(SensorOwnershipRuntime.canRetryLocalReadingProof(serial, sample))
        replacement.accepted(sample + 1L)
        assertFalse("records-only holder cannot renew a local proof", SensorOwnershipRuntime.readsLocally(serial))
        SensorBluetooth.start(true)
        assertTrue(SensorBluetooth.blueone.bluetoothStarted)
        assertSame(replacement, SensorBluetooth.gattcallbacks.single())
        assertNull(SensorOwnershipRuntime.freshLocalReadingSample(serial))
        val next = Shadow.newInstanceOf(BluetoothGatt::class.java)
        replacement.mBluetoothGatt = next
        replacement.onConnectionStateChange(next, 0, BluetoothProfile.STATE_CONNECTED)
        replacement.accepted(sample + 2L)
        assertEquals(sample + 2L, SensorOwnershipRuntime.freshLocalReadingSample(serial))
    }

    @Test fun repeatedNativeStartDoesNotRestartAnAlreadyConnectedDriver() {
        val driver = Driver("BLE-CONNECTED", bluetooth = true)
        RadioReadinessNatives.active = arrayOf(driver.SerialNumber)
        RadioReadinessRegistry.drivers[driver.SerialNumber] = driver
        SensorBluetooth.start(true)
        val holder = SensorBluetooth.blueone
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        driver.mBluetoothGatt = gatt
        driver.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        driver.starts = 0
        SensorBluetooth.start(true)
        assertSame(holder, SensorBluetooth.blueone)
        assertSame(gatt, driver.mBluetoothGatt)
        assertEquals("repeated arming must not disturb a connected sensor", 0, driver.starts)
        assertReceivers(1)
    }

    @Test fun transitionToRecordsOnlyRetiresReceiverRatherThanRearmingOnAdapterEvent() {
        SensorBluetooth.start(true)
        assertReceivers(1)
        assertTrue(SensorBluetooth.syncNativeDevicesNoBluetooth())
        val holder = SensorBluetooth.blueone
        assertFalse(holder.bluetoothStarted)
        assertReceivers(0)
        SensorBluetooth.start(true)
        assertSame(holder, SensorBluetooth.blueone)
        assertReceivers(1)
    }

    @Test fun recordsOnlySyncDoesNotDialPhysicalBleButKeepsNetworkFollower() {
        val ble = Driver("BLE-RECORD", bluetooth = true)
        val network = Driver("NET-RECORD", bluetooth = false)
        RadioReadinessNatives.active = arrayOf(ble.SerialNumber)
        RadioReadinessRegistry.drivers[ble.SerialNumber] = ble
        RadioReadinessRegistry.drivers[network.SerialNumber] = network
        assertTrue(SensorBluetooth.syncNativeDevicesNoBluetooth())
        assertFalse(SensorBluetooth.blueone.bluetoothStarted)
        assertTrue(SensorBluetooth.gattcallbacks.containsAll(listOf(ble, network)))
        assertEquals("records-only import must not start a BLE driver", 0, ble.starts)
        assertEquals("Bluetooth-off must not prevent network follower polling", 1, network.starts)
        assertReceivers(0)
    }

    @Test fun managedOnlyRecordsWithoutAnyNativeSensorsStayAvailableWithoutBle() {
        val ble = Driver("BLE-MANAGED", bluetooth = true)
        val network = Driver("NET-MANAGED", bluetooth = false)
        RadioReadinessRegistry.drivers[ble.SerialNumber] = ble
        RadioReadinessRegistry.drivers[network.SerialNumber] = network
        assertTrue(SensorBluetooth.syncNativeDevicesNoBluetooth())
        assertTrue(SensorBluetooth.gattcallbacks.containsAll(listOf(ble, network)))
        assertEquals(0, ble.starts)
        assertEquals(1, network.starts)
        assertFalse(SensorBluetooth.blueone.bluetoothStarted)
    }

    class Driver(serial: String, private val bluetooth: Boolean, private val periodic: Boolean = false) : SuperGattCallback(serial, 0L, 0), ManagedBluetoothSensorDriver {
        var starts = 0
        var adapterOffs = 0
        override var viewMode = 0
        override fun usesBluetoothDiscovery() = bluetooth
        override fun connectsPerReading() = periodic
        fun accepted(sample: Long) = markLocalReadingAccepted(sample)
        override fun canConnectWithoutDataptr() = true
        override fun connectDevice(delayMillis: Long): Boolean { starts++; return true }
        override fun onBluetoothAdapterUnavailable() { adapterOffs++ }
    }
}

class RadioReadinessTestApplication : Applic() {
    var rejectPairingReceiver = false
    override fun onCreate() {}
    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? {
        if (rejectPairingReceiver && filter.hasAction(BluetoothDevice.ACTION_PAIRING_REQUEST)) {
            throw SecurityException("test pairing receiver rejection")
        }
        return super.registerReceiver(receiver, filter)
    }
}

@Implements(value = Natives::class, callThroughByDefault = false)
class RadioReadinessNatives {
    companion object {
        var active: Array<String> = emptyArray()
        @JvmStatic @Implementation fun __staticInitializer__() {}
        @JvmStatic @Implementation fun getAndroid13() = false
        @JvmStatic @Implementation fun activeSensors() = active
        @JvmStatic @Implementation fun lastsensorname() = "SENSOR-CURRENT"
    }
}

@Implements(ManagedSensorIdentityRegistry::class)
class RadioReadinessRegistry {
    companion object { val drivers = linkedMapOf<String, SensorBluetoothReadinessTests.Driver>() }
    @Implementation fun persistedSensorIds(context: Context): List<String> = drivers.keys.toList()
    @Implementation fun resolveManagedCallbackDataptr(sensorId: String?): Long? = 0L
    @Implementation fun createManagedCallback(context: Context, sensorId: String, dataptr: Long): SuperGattCallback? = drivers[sensorId]
}
