package tk.glucodata

import android.Manifest
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothManager
import java.util.UUID
import java.util.concurrent.TimeUnit
import tk.glucodata.drivers.api.ApiGlucoseSourceManager
import tk.glucodata.drivers.mq.MQFollowerManager
import tk.glucodata.drivers.nightscout.NightscoutFollowerManager
import tk.glucodata.share.lumiflex.LumiflexFollowerManager

/**
 * The managed scan's timeout stops the scan and schedules a retry. That retry has to stay
 * guarded until it runs, or a connect attempt in between schedules a second scan beside it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [ScanRetryNatives::class, ScanRetryBluetoothManagerShadow::class, ScanRetryOwnershipShadow::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class SensorBluetoothScanRetryTests {

    private class CountingScanner : Scanner {
        var starts = 0
        var stops = 0
        var coversTargets = true
        override fun init() = true
        override fun start(): Boolean {
            starts++
            return true
        }
        override fun stop() {
            stops++
        }
        override fun coversPendingTargets() = coversTargets
    }

    private lateinit var blue: SensorBluetooth
    private val scanner = CountingScanner()
    private var previous: SensorBluetooth? = null

    @Before
    fun setUp() {
        ScanRetryBluetoothManagerShadow.connectionStates.clear()
        ScanRetryOwnershipShadow.blockedSerials.clear()
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
        val manager = app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        shadowOf(manager.adapter).setEnabled(true)
        blue = SensorBluetooth()
        blue.scanner = scanner
        previous = SensorBluetooth.blueone
        SensorBluetooth.blueone = blue
    }

    @After
    fun tearDown() {
        blue.stopScan(false)
        SensorBluetooth.gattcallbacks.clear()
        ScanRetryBluetoothManagerShadow.connectionStates.clear()
        ScanRetryOwnershipShadow.blockedSerials.clear()
        SensorBluetooth.blueone = previous
    }

    private fun generation(): Long =
        SensorBluetooth::class.java.getDeclaredField("scanGeneration").let {
            it.isAccessible = true
            it.getLong(blue)
        }

    private fun timeout(generation: Long) {
        SensorBluetooth::class.java.getDeclaredMethod("scanTimedOut", java.lang.Long.TYPE).let {
            it.isAccessible = true
            it.invoke(blue, generation)
        }
    }

    @Test
    fun timeoutRetryStaysPendingSoASecondStartIsRefused() {
        blue.mScanning = true
        timeout(generation())

        assertEquals(1, scanner.stops)
        assertFalse(blue.mScanning)
        assertTrue("retry is guarded until it runs", SensorBluetooth.scanActiveOrPending())
        val retry = blue.scanFuture
        assertNotNull(retry)

        blue.scanStarter(2 * 60_000L) // due after the retry
        assertSame("no second scan scheduled beside the retry", retry, blue.scanFuture)
        assertFalse(retry!!.isCancelled)
    }

    @Test
    fun stopCancelsThePendingRetry() {
        blue.mScanning = true
        timeout(generation())
        val retry = blue.scanFuture!!

        blue.stopScan(false)
        assertTrue(retry.isCancelled)
        assertFalse(SensorBluetooth.scanActiveOrPending())
    }

    @Test
    fun anEarlierRequestMovesThePendingRetryForward() {
        blue.mScanning = true
        timeout(generation()) // retry pending a minute out
        val retry = blue.scanFuture!!

        // The zero-delay scan runs on Applic.scheduler right away and, with nothing in the
        // roster, clears scanstart. runScan is synchronized on blue, so holding its monitor
        // keeps the worker out until the pending state has been checked.
        synchronized(blue) {
            blue.scanStarter(0L) // Forget in the Bluetooth diagnostics
            val sooner = blue.scanFuture!!
            assertNotSame(retry, sooner)
            assertTrue("the old retry is retired, not left to start a second scan", retry.isCancelled)
            assertTrue(sooner.getDelay(TimeUnit.MILLISECONDS) <= 1_000L)
            assertTrue(SensorBluetooth.scanActiveOrPending())
        }
    }

    private fun roster(serial: String, bluetooth: Boolean) = object : SuperGattCallback(serial, 0L, 0) {
        override fun usesBluetoothDiscovery() = bluetooth
    }

    @Test
    fun aFollowerDoesNotKeepTheScanLookingForIt() {
        val sensor = roster("SENSOR1", bluetooth = true)
        val follower = roster("FOLLOW1", bluetooth = false)
        val roster = listOf<SuperGattCallback>(sensor, follower)
        assertFalse(SensorBluetooth.everyScanTargetFound(roster))

        val manager = RuntimeEnvironment.getApplication().getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        sensor.mActiveBluetoothDevice = manager.adapter.getRemoteDevice("00:11:22:33:44:55")
        assertTrue("the only Bluetooth sensor is found", SensorBluetooth.everyScanTargetFound(roster))

        assertTrue(SensorBluetooth.hasScanTargets(roster))
        assertFalse("followers alone give the scan nothing to find", SensorBluetooth.hasScanTargets(listOf(follower)))
    }

    @Test
    fun networkFollowersOptOutOfDiscovery() {
        for (type in listOf(
            NightscoutFollowerManager::class.java,
            MQFollowerManager::class.java,
            LumiflexFollowerManager::class.java,
            ApiGlucoseSourceManager::class.java,
        )) {
            assertSame(type.simpleName, type, type.getMethod("usesBluetoothDiscovery").declaringClass)
        }
    }

    @Test
    fun staleTimeoutDoesNotStopANewerScan() {
        blue.mScanning = true
        val old = generation()
        blue.stopScan(false)
        blue.scanStarter(60_000L)
        blue.mScanning = true // the newer scan is up

        timeout(old)
        assertTrue(blue.mScanning)
        assertEquals("only the explicit stop reached the scanner", 1, scanner.stops)
    }

    @Test
    fun connectedSensorDoesNotKeepScanningOrReschedulingTimeouts() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val device = manager.adapter.getRemoteDevice("E0:40:EB:8A:2B:4C")
        val sensor = roster("493008040", bluetooth = true)
        sensor.mActiveBluetoothDevice = device
        sensor.mBluetoothGatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        ScanRetryBluetoothManagerShadow.connectionStates[device.address] = BluetoothProfile.STATE_CONNECTED

        SensorBluetooth.gattcallbacks.add(sensor)

        assertFalse(blue.needsBluetoothDiscovery(sensor))
        assertFalse(blue.hasPendingScanTarget(SensorBluetooth.gattcallbacks))

        // Starting a scan when the only sensor is already connected must be skipped.
        blue.scanStarter(0L)
        assertFalse(SensorBluetooth.scanActiveOrPending())
        assertEquals(0, scanner.starts)

        // Even if a scan was already active, timeout must stop without rescheduling retries.
        blue.mScanning = true
        timeout(generation())
        assertEquals(1, scanner.stops)
        assertFalse(blue.mScanning)
        assertFalse(SensorBluetooth.scanActiveOrPending())

        // stopScanIfIdle cancels an active scan once every target is connected.
        blue.mScanning = true
        SensorBluetooth.stopScanIfIdle()
        assertEquals(2, scanner.stops)
        assertFalse(blue.mScanning)

        // A stale GATT reference on a disconnected sensor still permits discovery.
        ScanRetryBluetoothManagerShadow.connectionStates[device.address] = BluetoothProfile.STATE_DISCONNECTED
        assertTrue(blue.needsBluetoothDiscovery(sensor))
        assertTrue(blue.hasPendingScanTarget(SensorBluetooth.gattcallbacks))
    }

    @Test
    fun ownershipBlockedCallbackDoesNotKeepScanRunning() {
        val manager = RuntimeEnvironment.getApplication().getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val local = roster("LOCAL1", bluetooth = true)
        local.mActiveBluetoothDevice = manager.adapter.getRemoteDevice("00:11:22:33:44:55")
        val watchOwned = roster("WATCH1", bluetooth = true)
        ScanRetryOwnershipShadow.blockedSerials.add("WATCH1")
        val roster = listOf<SuperGattCallback>(local, watchOwned)
        assertTrue("watch-owned callback must not keep everyScanTargetFound false",
            SensorBluetooth.everyScanTargetFound(roster))
        assertFalse("watch-owned callback must not need local BLE discovery",
            blue.needsBluetoothDiscovery(watchOwned))
    }

    @Test
    fun activeScanRestartsWhenNewlyDisconnectedSensorIsOutsideActiveFilters() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val libreService = UUID.fromString("0000fde3-0000-1000-8000-00805f9b34fb")
        val libre = object : SuperGattCallback("LIBRE1", 0L, 0) {
            override fun getService(): UUID = libreService
        }
        val medtrum = object : SuperGattCallback("493008040", 0L, 0) {
            override fun getService(): UUID? = null
        }
        val medtrumDevice = manager.adapter.getRemoteDevice("E0:40:EB:8A:2B:4C")
        medtrum.mActiveBluetoothDevice = medtrumDevice
        medtrum.mBluetoothGatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        ScanRetryBluetoothManagerShadow.connectionStates[medtrumDevice.address] = BluetoothProfile.STATE_CONNECTED
        SensorBluetooth.gattcallbacks.addAll(listOf(libre, medtrum))

        // While Medtrum is connected, an active scan filtered to Libre's service covers all pending targets.
        assertTrue(blue.scanFiltersCoverPendingTargets(setOf(libreService), SensorBluetooth.gattcallbacks))

        // Once Medtrum disconnects, the Libre-only filter no longer covers Medtrum (service == null).
        ScanRetryBluetoothManagerShadow.connectionStates[medtrumDevice.address] = BluetoothProfile.STATE_DISCONNECTED
        assertFalse(blue.scanFiltersCoverPendingTargets(setOf(libreService), SensorBluetooth.gattcallbacks))
        assertTrue(blue.scanFiltersCoverPendingTargets(null, SensorBluetooth.gattcallbacks))

        // Requesting a scan while an inadequate filtered scan is active must stop and reschedule it.
        synchronized(blue) {
            blue.mScanning = true
            scanner.coversTargets = false
            blue.scanStarter(0L)
            assertEquals("narrow active scan must be stopped", 1, scanner.stops)
            assertFalse(blue.mScanning)
            assertTrue("refreshed scan must be scheduled", SensorBluetooth.scanActiveOrPending())
        }
    }
}

@Implements(SensorOwnershipRuntime::class)
class ScanRetryOwnershipShadow {
    companion object {
        val blockedSerials = mutableSetOf<String>()

        @JvmStatic
        @Implementation
        fun blocksLocalConnection(serial: String?): Boolean = serial in blockedSerials
    }
}

@Implements(BluetoothManager::class)
class ScanRetryBluetoothManagerShadow : ShadowBluetoothManager() {
    companion object {
        val connectionStates = mutableMapOf<String, Int>()
    }

    @Implementation
    fun getConnectionState(device: android.bluetooth.BluetoothDevice, profile: Int): Int {
        return connectionStates[device.address] ?: BluetoothProfile.STATE_DISCONNECTED
    }
}

@Implements(value = Natives::class, callThroughByDefault = false)
class ScanRetryNatives {
    companion object {
        @JvmStatic @Implementation fun __staticInitializer__() {}
        @JvmStatic @Implementation fun getAndroid13(): Boolean = false
    }
}
