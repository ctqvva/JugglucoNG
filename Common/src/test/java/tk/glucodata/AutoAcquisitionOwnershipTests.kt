package tk.glucodata

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import android.content.Context
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

/** Exercise the real ownership announcement/receive/reconcile paths, not a second policy simulator. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [NativeHistoryNames::class])
class AutoAcquisitionOwnershipTests {
    private var oldHolder: SensorBluetooth? = null
    private val source = "coupled-peer"
    @get:Rule val testName = TestName()
    // Robolectric can reuse singleton state; keep each test's physical sensor identity distinct.
    private val suffix get() = testName.methodName.hashCode().toUInt().toString(16)
    private val lane get() = "SIBI:AUTO$suffix"
    private val sibling get() = "ICAN:AUTO$suffix"

    private class Driver(serial: String, private val cadence: Int = 1) : SuperGattCallback(serial, 0L, 0) {
        var starts = 0
        var disconnects = 0
        override fun getReadingIntervalMinutes() = cadence
        override fun connectDevice(delay: Long): Boolean { starts++; return true }
        override fun reconnect(now: Long): Boolean { starts++; return true }
        override fun disconnect() {
            disconnects++
            val gatt = mBluetoothGatt
            if (gatt != null) onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
            mBluetoothGatt = null
        }
        fun connected() {
            val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
            mBluetoothGatt = gatt
            onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        }
        fun accepted(sample: Long) = markLocalReadingAccepted(sample)
    }

    private val executor: ScheduledExecutorService get() = SensorOwnershipRuntime::class.java
        .getDeclaredField("executor").apply { isAccessible = true }.get(SensorOwnershipRuntime) as ScheduledExecutorService
    private fun reconcile() = SensorOwnershipRuntime::class.java.getDeclaredMethod("reconcile")
        .apply { isAccessible = true }.invoke(SensorOwnershipRuntime)
    private fun announce() = SensorOwnershipRuntime::class.java.getDeclaredMethod("announce")
        .apply { isAccessible = true }.invoke(SensorOwnershipRuntime)
    private fun report(serial: String, owns: Boolean, sample: Long) {
        val bytes = serial.toByteArray()
        val payload = ByteBuffer.allocate(11 + bytes.size).put(1).put(if (owns) 1 else 0)
            .put(bytes.size.toByte()).put(bytes).putLong(sample).array()
        SensorOwnershipRuntime.onPeerReport(payload, source)
    }
    private fun lastAnnounced(serial: String): Pair<Boolean, Boolean>? {
        @Suppress("UNCHECKED_CAST")
        val announcements = SensorOwnershipRuntime::class.java.getDeclaredField("lastAnnounced")
            .apply { isAccessible = true }.get(SensorOwnershipRuntime) as Map<String, Pair<Boolean, Boolean>>
        return announcements.entries.singleOrNull { SensorIdentity.matches(it.key, serial) }?.value
    }
    private fun add(serial: String, cadence: Int = 1) = Driver(serial, cadence).also {
        SensorBluetooth.gattcallbacks.add(it)
    }
    private fun park(action: () -> Unit) {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        executor.submit { entered.countDown(); unblock.await(10, TimeUnit.SECONDS) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        try { action() } finally { unblock.countDown() }
    }
    private fun idle() { executor.submit {}.get(5, TimeUnit.SECONDS) }

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        for (name in listOf("wear_direct_set", "wear_direct_setup", "wear_routing_request", "wear_auto_return", "tk.glucodata_preferences"))
            Applic.app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        SensorBluetooth.gattcallbacks.clear()
        oldHolder = SensorBluetooth.blueone
        SensorBluetooth.blueone = SensorBluetooth().apply { bluetoothStarted = true }
        SensorIdentity.invalidateCaches()
        // Mirror delivered setting; avoid starting a real watch radio in a JVM test.
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
            .edit().putBoolean(AutoSensorSwitch.PREF_KEY, true).commit()
        if (!Applic.isWearable) MessageSender.onCompanionEnabledChanged(true)
        idle()
    }

    @After fun finish() {
        idle()
        park {
            val forget = SensorOwnershipRuntime::class.java.getDeclaredMethod("forgetPeerReport", String::class.java)
                .apply { isAccessible = true }
            val releases = SensorOwnershipRuntime::class.java.getDeclaredField("releaseState")
                .apply { isAccessible = true }.get(SensorOwnershipRuntime) as SensorOwnershipReleaseState
            for (id in listOf(lane, sibling)) {
                forget.invoke(SensorOwnershipRuntime, id)
                releases.resume(id)
            }
            SensorBluetooth.gattcallbacks.clear()
            SensorBluetooth.blueone = oldHolder
            SensorIdentity.invalidateCaches()
        }
    }

    @Test fun previouslyProvenLaneCanRecoverWhenPeerOnlyClaimsGattContact() {
        park {
            val cb = add(lane)
            val now = System.currentTimeMillis()
            report(lane, true, now - 60_000L)
            reconcile()
            assertTrue("actual peer sample should release standby", SensorOwnershipRuntime.hasStoodDown(lane))
            assertTrue(cb.pauseRequested())
            // Same remote lane reconnected/restarted, but still has no new accepted sample.
            report(lane, true, 0L)
            reconcile()
            assertFalse("provisional GATT-only peer monopolized an established lane", SensorOwnershipRuntime.hasStoodDown(lane))
            assertFalse(cb.pauseRequested())
            assertTrue(cb.starts > 0)
            cb.connected()
            cb.accepted(now)
            announce()
            assertEquals(true to true, lastAnnounced(lane))
        }
    }

    @Test fun acceptedRemoteSampleStillWinsAgainstIdleLocalCollector() {
        park {
            val cb = add(lane)
            report(lane, true, System.currentTimeMillis() - 3_000L)
            reconcile()
            assertTrue(SensorOwnershipRuntime.hasStoodDown(lane))
            assertTrue(cb.pauseRequested())
        }
    }

    @Test fun establishedLocalGattContactDoesNotAdvertiseAcquiredWithoutReceipt() {
        park {
            val cb = add(lane)
            // Observe an already-streaming sensor on the peer, then acquire its BLE link.
            report(lane, true, System.currentTimeMillis() - 60_000L)
            cb.connected()
            // The local contact itself is a legitimate lower-layer fact; no receipt accepted yet.
            assertTrue(SensorOwnershipRuntime.readsLocally(lane))
            assertNull(SensorOwnershipRuntime.freshLocalReadingSample(lane))
            announce()
            assertEquals("a bare transport contact must not be announced acquired for Auto", false to false, lastAnnounced(lane))
            cb.accepted(System.currentTimeMillis())
            announce()
            assertEquals(true to true, lastAnnounced(lane))
        }
    }

    @Test fun unstartedWarmupKeepsExistingProvisionalContactSemantics() {
        park {
            val cb = add(lane)
            cb.connected()
            assertTrue(SensorOwnershipRuntime.readsLocally(lane))
            assertNull(SensorOwnershipRuntime.freshLocalReadingSample(lane))
            announce()
            assertEquals(true to false, lastAnnounced(lane))
        }
    }

    @Test fun disablingAutoImmediatelyReturnsItsOwnLanesButPreservesUserPause() {
        if (Applic.isWearable) return
        lateinit var normal: Driver
        lateinit var userPaused: Driver
        park {
            normal = add(lane)
            userPaused = add(sibling, 3)
            userPaused.setPause(true)
            report(lane, true, System.currentTimeMillis() - 1_000L)
            report(sibling, true, System.currentTimeMillis() - 1_000L)
            reconcile()
            assertTrue(SensorOwnershipRuntime.hasStoodDown(lane))
            assertTrue(normal.pauseRequested())
            assertTrue(userPaused.pauseRequested())
            // Real public settings entrypoint. Peer need not receive a toggle/stand-down.
            AutoSensorSwitch.setEnabled(false)
        }
        // No explicit reconcile: the switch must make the owning runtime act now.
        idle()
        assertFalse("stale automatic claim keeps normal phone lane paused after Auto off", SensorOwnershipRuntime.hasStoodDown(lane))
        assertFalse(normal.pauseRequested())
        assertTrue(normal.starts > 0)
        assertTrue("Auto must not undo the user's manual pause", userPaused.pauseRequested())
        assertEquals(0, userPaused.starts)
        park {
            AutoSensorSwitch.setEnabled(true)
            report(sibling, true, System.currentTimeMillis() - 1_000L)
            reconcile()
            assertFalse("an external pause is not owned by Auto", SensorOwnershipRuntime.hasStoodDown(sibling))
            report(sibling, true, 0L)
            reconcile()
            assertTrue(userPaused.pauseRequested())
            assertEquals(0, userPaused.starts)
        }
    }

    @Test fun autoOffDoesNotRevokeAcknowledgedDirectSet() {
        if (Applic.isWearable) return
        lateinit var route: WearDirectSet.Snapshot
        lateinit var cb: Driver
        park {
            cb = add(lane)
            val intent = WearDirectSet.begin(source, true)!!
            val prepared = WearDirectSetup.begin(source, lane, intent.epoch)!!
            assertTrue(WearDirectSetup.acceptReceipt(source, WearDirectSetup.Receipt(prepared.ticket, true)))
            WearDirectSetup.finish(prepared)
            val canonical = prepared.ticket.sensor
            route = WearDirectSet.commitPreparedAll(source, intent.epoch, listOf(prepared)) { setOf(canonical) }!!
            assertTrue(WearDirectSet.acknowledge(source, route))
            val sample = System.currentTimeMillis()
            assertTrue(WearDirectSet.acceptActivationProof(source, canonical, route.generation, sample))
            assertTrue(WearDirectSet.recordActivationProof(source, WearDirectSet.phoneIntent(source)!!))
            reconcile()
            assertTrue(SensorOwnershipRuntime.hasStoodDown(lane))
            AutoSensorSwitch.setEnabled(false)
        }
        idle()
        assertEquals(route, WearDirectSet.phoneIntent(source)!!.snapshot)
        assertTrue(SensorOwnershipRuntime.hasStoodDown(lane))
        assertTrue(cb.pauseRequested())
        assertEquals(0, cb.starts)
    }
}
