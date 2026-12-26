package tk.glucodata

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** Keep actual ownership announcement entrypoint under test, replacing only the Wear send. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [NativeHistoryNames::class, AutoOwnershipTransportTests.Transport::class,
        AutoAcquisitionOwnershipTests.CompanionOn::class])
class AutoOwnershipTransportTests {
    private val lane = "SIBI:AXPORTONE"
    private val sibling = "ICAN:AXPORTTWO"
    private var oldHolder: SensorBluetooth? = null
    private val executor get() = SensorOwnershipRuntime::class.java.getDeclaredField("executor")
        .apply { isAccessible = true }.get(SensorOwnershipRuntime) as ScheduledExecutorService
    private fun announce() = SensorOwnershipRuntime::class.java.getDeclaredMethod("announce")
        .apply { isAccessible = true }.invoke(SensorOwnershipRuntime)

    @Implements(value = MessageSender.Companion::class, callThroughByDefault = true)
    class Transport {
        companion object {
            val attempts = ConcurrentHashMap<Pair<String, String>, Int>()
            val reports = ConcurrentHashMap<Pair<String, String>, Triple<String, Boolean, Long>>()
            val chunks = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())
            @Volatile var ready = CountDownLatch(4)
            @Volatile var peers = setOf("test-watch")
            @Volatile var failures = true
            fun capture(node: String, data: ByteArray): Boolean {
                val report = SensorOwnershipRuntime.decode(data) ?: return false
                reports[node to report.first] = report
                val count = attempts.merge(node to report.first, 1, Int::plus)!!
                ready.countDown()
                return !failures || count > 1
            }
        }
        // Both actual legacy entrypoints: the unfixed implementation sends only once.
        @Implementation fun sendSyncMessageAwait(path: WearMessagePath, data: ByteArray, timeoutSeconds: Long): Boolean =
            if (path == WearMessagePath.SYNC2_OWN) capture("test-watch", data) else {
                if (path == WearMessagePath.SYNC2_CHUNK) chunks.add(data)
                true
            }
        @Implementation fun sendSyncMessage(path: WearMessagePath, data: ByteArray): Boolean =
            if (path == WearMessagePath.SYNC2_OWN) capture("test-watch", data) else true
        // The isolated per-node transport endpoints introduced by the fix.
        @Implementation fun ownershipTargets(): Set<String> = peers
        @Implementation fun sendOwnershipReportTo(node: String, data: ByteArray, timeoutSeconds: Long): Boolean = capture(node, data)
    }

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit()
            .putBoolean(AutoSensorSwitch.PREF_KEY, true).commit()
        for (name in listOf("wear_direct_set", "wear_routing_request"))
            Applic.app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        oldHolder = SensorBluetooth.blueone
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.blueone = SensorBluetooth().apply { bluetoothStarted = true }
        SensorIdentity.invalidateCaches()
        Transport.attempts.clear()
        Transport.reports.clear()
        WearProtocol.resetForTest()
        Transport.ready = CountDownLatch(4)
        Transport.peers = setOf("test-watch")
        Transport.failures = true
        if (!Applic.isWearable) {
            // The real phone gate rechecks Play Services and the enabled receiver
            // after its short cache TTL. Keep both enabled, not just its cache.
            Applic.app.packageManager.setComponentEnabledSetting(
                android.content.ComponentName(Applic.app, "tk.glucodata.MessageReceiver"),
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                android.content.pm.PackageManager.DONT_KILL_APP,
            )
            MessageSender.onCompanionEnabledChanged(true)
        }
        executor.submit {}.get(5, TimeUnit.SECONDS)
    }
    @After fun finish() {
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.blueone = oldHolder
        SensorIdentity.invalidateCaches()
        Transport.failures = false
        WearProtocol.resetForTest()
        SensorOwnershipRuntime.onOwnershipPeersChanged(Transport.peers, emptySet())
    }
    @Test fun failedAutomaticStandDownRetriesEachLaneWithoutHeartbeatWait() {
        // Drivers are registered and do not hold a link/receipt. Ownership announces
        // this actual state to an already discovered peer, whose first send fails.
        SensorBluetooth.gattcallbacks.add(object : SuperGattCallback(lane, 0L, 0) {})
        SensorBluetooth.gattcallbacks.add(object : SuperGattCallback(sibling, 0L, 0) {})
        executor.submit { announce() }.get(5, TimeUnit.SECONDS)
        assertTrue("each lane must be retried after failed delivery", Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(2, Transport.attempts["test-watch" to lane])
        assertEquals(2, Transport.attempts["test-watch" to sibling])
        // A successful delivery does not cause retries on routine arbitration.
        executor.submit { announce() }.get(5, TimeUnit.SECONDS)
        Thread.sleep(150)
        assertEquals(4, Transport.attempts.values.sum())
    }

    @Test fun failedFirstPeerDoesNotHideAnotherPeerAndRejoinResendsState() {
        Transport.peers = setOf("test-watch", "second-watch")
        Transport.ready = CountDownLatch(8)
        SensorBluetooth.gattcallbacks.add(object : SuperGattCallback(lane, 0L, 0) {})
        SensorBluetooth.gattcallbacks.add(object : SuperGattCallback(sibling, 0L, 0) {})
        executor.submit { announce() }.get(5, TimeUnit.SECONDS)
        assertTrue("both peers and both lanes should retry independently", Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(4, Transport.attempts.size)
        assertTrue(Transport.attempts.values.all { it == 2 })
        Transport.failures = false
        Transport.ready = CountDownLatch(2)
        val started = SensorOwnershipRuntime::class.java.getDeclaredField("started").apply { isAccessible = true }
        val old = started.getBoolean(SensorOwnershipRuntime)
        started.setBoolean(SensorOwnershipRuntime, true)
        try {
            SensorOwnershipRuntime.onOwnershipPeersChanged(emptySet(), setOf("test-watch"))
            assertTrue("rediscovered peer needs the current snapshot before heartbeat", Transport.ready.await(4, TimeUnit.SECONDS))
            assertEquals(3, Transport.attempts["test-watch" to lane])
            assertEquals(3, Transport.attempts["test-watch" to sibling])
            assertEquals(2, Transport.attempts["second-watch" to lane])
            assertEquals(2, Transport.attempts["second-watch" to sibling])
        } finally { started.setBoolean(SensorOwnershipRuntime, old) }
    }
    @Test fun capableColdReceiverDoesNotGetPositiveRetainedReceiptAfterItsCadence() {
        val serial = "SIBI:AXPORTLIVE"
        val capable = "test-watch"
        val legacy = "second-watch"
        Transport.peers = setOf(capable, legacy)
        Transport.failures = false
        Transport.ready = CountDownLatch(2)
        WearProtocol.onPeerVersionReport("v:1\nauto-reading-lease-1".toByteArray(), capable)
        class Driver : SuperGattCallback(serial, 0L, 0) {
            override fun getReadingIntervalMinutes() = 1
            fun connectForTest() {
                val gatt = org.robolectric.shadow.api.Shadow.newInstanceOf(android.bluetooth.BluetoothGatt::class.java)
                mBluetoothGatt = gatt
                onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
            }
            fun accept(sample: Long) = markLocalReadingAccepted(sample)
        }
        val driver = Driver()
        SensorBluetooth.gattcallbacks.add(driver)
        val sample = System.currentTimeMillis()
        executor.submit {
            driver.connectForTest()
            driver.accept(sample)
            announce()
        }.get(5, TimeUnit.SECONDS)
        assertTrue(Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(true, Transport.reports[capable to serial]?.second)
        assertEquals(true, Transport.reports[legacy to serial]?.second)
        // Sender still has the same accepted timestamp and connected GATT;
        // elapsed time, not its retained data/clock, invalidates the lease.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(121))
        Transport.ready = CountDownLatch(1)
        executor.submit {
            assertTrue("the real companion gate must remain enabled past its cache TTL", MessageSender.outgoingAllowed())
            announce()
        }.get(5, TimeUnit.SECONDS)
        assertTrue("new-capability peer must receive a negative transition", Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(false, Transport.reports[capable to serial]?.second)
        assertEquals(sample, Transport.reports[capable to serial]?.third)
        assertEquals("older peer retains its ordinary status contract", true, Transport.reports[legacy to serial]?.second)
        assertEquals(1, Transport.attempts[legacy to serial])
        Transport.ready = CountDownLatch(1)
        executor.submit { driver.accept(sample + 1000L) }.get(5, TimeUnit.SECONDS)
        assertTrue("genuinely advancing acceptance must immediately restore the claim", Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(true, Transport.reports[capable to serial]?.second)
        assertEquals(sample + 1000L, Transport.reports[capable to serial]?.third)
    }

    @Test fun commonPeerGetsReceiptExpiryEvenWhenAutoIsOff() {
        if (Applic.isWearable) return
        val serial = "SIBI:AXPORTCOMMON"
        val node = "test-watch"
        AutoSensorSwitch.setEnabled(false)
        executor.submit {}.get(5, TimeUnit.SECONDS)
        Transport.attempts.clear()
        Transport.reports.clear()
        Transport.peers = setOf(node)
        Transport.failures = false
        Transport.ready = CountDownLatch(1)
        WearProtocol.onPeerVersionReport("v:1\nauto-reading-lease-1\nownership-lease-1".toByteArray(), node)
        class Driver : SuperGattCallback(serial, 0L, 0) {
            override fun getReadingIntervalMinutes() = 1
            fun connectForTest() {
                val gatt = org.robolectric.shadow.api.Shadow.newInstanceOf(android.bluetooth.BluetoothGatt::class.java)
                mBluetoothGatt = gatt
                onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
            }
            fun accept(sample: Long) = markLocalReadingAccepted(sample)
        }
        val driver = Driver()
        SensorBluetooth.gattcallbacks.add(driver)
        val sample = System.currentTimeMillis()
        executor.submit {
            driver.connectForTest()
            driver.accept(sample)
            announce()
        }.get(5, TimeUnit.SECONDS)
        assertTrue(Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(true, Transport.reports[node to serial]?.second)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(121))
        Transport.ready = CountDownLatch(1)
        executor.submit {
            assertTrue(MessageSender.outgoingAllowed())
            announce()
        }.get(5, TimeUnit.SECONDS)
        assertTrue("generic peer must receive a receipt expiry with Auto off", Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(false, Transport.reports[node to serial]?.second)
        assertEquals(sample, Transport.reports[node to serial]?.third)
    }

}
