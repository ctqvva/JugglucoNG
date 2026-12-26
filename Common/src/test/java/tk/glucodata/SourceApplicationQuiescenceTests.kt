package tk.glucodata

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothProfile
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow

/** Actual ownership report/reconciliation with controlled Android GATT completions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [NativeHistoryNames::class, AutoAcquisitionOwnershipTests.CompanionOn::class,
        SourceApplicationQuiescenceTests.Radio::class])
class SourceApplicationQuiescenceTests {
    @Implements(value = BluetoothGatt::class, callThroughByDefault = false)
    class Radio {
        var disconnects = 0
        var closes = 0
        var rejectClose = false
        @Implementation fun disconnect() { disconnects++ }
        @Implementation fun close() {
            closes++
            if (rejectClose) throw SecurityException("synthetic close denied")
        }
    }

    private class Driver(serial: String, val periodic: Boolean = false) : SuperGattCallback(serial, 1L, 0) {
        var closeOnRelease = false
        var disconnects = 0
        var rejectDisconnect = false
        var privateScanActive = false
        override fun quiesceAuxiliaryAcquisition() { privateScanActive = false }
        override fun connectsPerReading() = periodic
        override fun reconnect(now: Long) = true
        override fun disconnect() {
            disconnects++
            if (rejectDisconnect) throw SecurityException("synthetic local cleanup denied")
            if (closeOnRelease) closeGattTransport() else super.disconnect()
        }
        fun transport(connected: Boolean): BluetoothGatt = Shadow.newInstanceOf(BluetoothGatt::class.java).also {
            mBluetoothGatt = it
            if (connected) onConnectionStateChange(it, 0, BluetoothProfile.STATE_CONNECTED)
        }
        fun accepted(time: Long) = markLocalReadingAccepted(time)
        fun scheduleConnection(): Boolean {
            mActiveDeviceAddress = "AA:BB:CC:DD:EE:10"
            mActiveBluetoothDevice = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(mActiveDeviceAddress)
            return connectDevice(60_000L)
        }
        fun pendingConnection() = connectScheduled()
    }

    private class NativeAccu(serial: String) : AccuGattCallback(serial, 1L) {
        fun connecting(): BluetoothGatt = Shadow.newInstanceOf(BluetoothGatt::class.java).also { mBluetoothGatt = it }
        override fun reconnect(now: Long) = true
    }

    private class PeriodicDex(serial: String) : DexGattCallback(serial, 1L) {
        fun accepted(time: Long) = markLocalReadingAccepted(time)
        override fun reconnect(now: Long) = true
    }

    @get:Rule val testName = TestName()
    private val id get() = "SIBI:QUIESCE" + testName.methodName.hashCode().toUInt().toString(16)
    private val sibling get() = "ICAN:QUIESCE" + testName.methodName.hashCode().toUInt().toString(16)
    private val source get() = "quiesce-peer-$id"
    private var oldHolder: SensorBluetooth? = null
    private val executor get() = SensorOwnershipRuntime::class.java.getDeclaredField("executor")
        .apply { isAccessible = true }.get(SensorOwnershipRuntime) as ScheduledExecutorService
    private fun reconcile() = SensorOwnershipRuntime::class.java.getDeclaredMethod("reconcile")
        .apply { isAccessible = true }.invoke(SensorOwnershipRuntime)
    private fun park(work: () -> Unit) {
        val entered = CountDownLatch(1); val unblock = CountDownLatch(1)
        executor.submit { entered.countDown(); unblock.await(10, TimeUnit.SECONDS) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        try { work() } finally { unblock.countDown() }
    }
    private fun idle() = executor.submit {}.get(5, TimeUnit.SECONDS)
    private fun idleNative() {
        val done = CountDownLatch(1)
        MessageReceiver.runNativeOp("quiescence fixture barrier") { done.countDown() }
        assertTrue("native ownership work did not finish", done.await(5, TimeUnit.SECONDS))
    }

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        idle()
        idleNative()
        for (name in listOf("wear_direct_set", "wear_direct_setup", "wear_routing_request", "wear_auto_return", "tk.glucodata_preferences"))
            Applic.app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        SensorBluetooth.gattcallbacks.clear()
        oldHolder = SensorBluetooth.blueone
        SensorBluetooth.blueone = SensorBluetooth().apply { bluetoothStarted = true }
        // A records-only or disarmed radio from an earlier Wear test invalidates
        // local acquisition proof even if the holder now says it has started.
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
        SensorIdentity.invalidateCaches()
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
            .edit().putBoolean(AutoSensorSwitch.PREF_KEY, true).commit()
        WearProtocol.resetForTest()
        WearProtocol.onPeerVersionReport("v:1\nauto-reading-lease-1\nownership-lease-1".toByteArray(), source)
        if (!Applic.isWearable) {
            Applic.app.packageManager.setComponentEnabledSetting(ComponentName(Applic.app, "tk.glucodata.MessageReceiver"),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            MessageSender.onCompanionEnabledChanged(true)
        }
        idle()
    }

    @After fun finish() {
        idle()
        // Reconcile enqueues keepWatchRadioArmed on a separate native slot.
        // Finish that work before restoring the old holder.
        idleNative()
        idle()
        park {
            val forget = SensorOwnershipRuntime::class.java.getDeclaredMethod("forgetPeerReport", String::class.java)
                .apply { isAccessible = true }
            val releases = SensorOwnershipRuntime::class.java.getDeclaredField("releaseState")
                .apply { isAccessible = true }.get(SensorOwnershipRuntime) as SensorOwnershipReleaseState
            for (serial in listOf(id, sibling)) {
                forget.invoke(SensorOwnershipRuntime, serial)
                releases.resume(serial)
            }
            SensorBluetooth.gattcallbacks.clear()
            SensorBluetooth.blueone = oldHolder
            SensorIdentity.invalidateCaches()
        }
    }

    private fun add(serial: String = id, periodic: Boolean = false) = Driver(serial, periodic).also {
        SensorBluetooth.gattcallbacks.add(it)
    }
    private fun peerReading() {
        val bytes = id.toByteArray()
        val wire = ByteBuffer.allocate(12 + bytes.size).put(1).put(1).put(bytes.size.toByte())
            .put(bytes).putLong(System.currentTimeMillis()).put(0x43.toByte()).array()
        SensorOwnershipRuntime.onPeerReport(wire, source)
        reconcile()
    }

    private fun sourceReady(): Boolean = SensorOwnershipRuntime.sourceLaneQuiescedForHandoff(id)

    @Test fun gateBeforeExactTransportTerminalDoesNotCertifyAppRelease() = park {
        val cb = add()
        val current = cb.transport(connected = true)
        val unrelated = Shadow.newInstanceOf(BluetoothGatt::class.java)
        peerReading()
        assertTrue(cb.pauseRequested())
        assertTrue(SensorOwnershipRuntime.hasStoodDown(id))
        assertEquals(1, Shadow.extract<Radio>(current).disconnects)
        assertFalse("disconnect request is not a completed source release", sourceReady())
        cb.onConnectionStateChange(unrelated, 0, BluetoothProfile.STATE_DISCONNECTED)
        assertFalse("retired unrelated callback cannot certify this release", sourceReady())
        cb.onConnectionStateChange(current, 0, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue("exact terminal transport completes the application release", sourceReady())
        cb.onConnectionStateChange(current, 0, BluetoothProfile.STATE_CONNECTED)
        assertFalse("an unexpectedly active captured client invalidates completion", sourceReady())
        cb.onConnectionStateChange(current, 0, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(sourceReady())
    }

    @Test fun laneReleaseQueryDoesNotWaitForDriverMonitor() = park {
        val cb = add()
        peerReading()
        assertTrue(sourceReady())
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val hold = Thread {
            synchronized(cb) {
                entered.countDown()
                unblock.await(10, TimeUnit.SECONDS)
            }
        }
        val query = FutureTask { sourceReady() }
        try {
            hold.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            Thread(query).start()
            assertTrue("grant polling must not wait for a driver holding its monitor", query.get(2, TimeUnit.SECONDS))
        } finally {
            unblock.countDown()
            hold.join(5000L)
            query.cancel(true)
        }
    }

    @Test fun successfulClientRetirementCertifiesApplicationReleaseWithoutPhysicalCallback() = park {
        val cb = add().apply { closeOnRelease = true }
        val current = cb.transport(connected = true)
        peerReading()
        assertEquals(1, Shadow.extract<Radio>(current).closes)
        assertTrue("actual client close, not radio detachment", sourceReady())
    }

    @Test fun actualNativeAccuPausedGuardStillObservesExactTerminal() = park {
        val cb = NativeAccu(id).also { SensorBluetooth.gattcallbacks.add(it) }
        val current = cb.connecting()
        peerReading()
        assertTrue(cb.pauseRequested())
        assertFalse(sourceReady())
        // Accu normally exits before its protocol connection-state handling while paused.
        cb.onConnectionStateChange(current, 8, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(sourceReady())
    }

    @Test fun actualPeriodicDexIdleReleasesEvenWithFreshAcceptedReading() = park {
        val cb = PeriodicDex(id).also { SensorBluetooth.gattcallbacks.add(it) }
        assertTrue("requires an actual per-reading driver", cb.connectsPerReading())
        val sample = System.currentTimeMillis() - 60_000L
        cb.accepted(sample)
        assertTrue("fresh accepted periodic reading must establish an exact local receipt",
            SensorOwnershipRuntime.hasRecentLocalReadingAtWireTime(id, sample / 1000L, 90_000L))
        assertTrue(SensorOwnershipRuntime.readsLocally(id))
        peerReading()
        assertTrue(cb.pauseRequested())
        assertTrue("no active app transport to await during periodic idle", sourceReady())
    }

    @Test fun canceledPendingConnectionDoesNotCreateAnUnboundedReleaseWait() = park {
        val cb = add()
        assertTrue(cb.scheduleConnection())
        assertTrue(cb.pendingConnection())
        peerReading()
        assertTrue(cb.pauseRequested())
        assertFalse(cb.pendingConnection())
        assertTrue(sourceReady())
    }

    @Test fun advertisementOnlySourceStopsPrivateWorkAndRejectsLateAcceptance() = park {
        val cb = add().apply { privateScanActive = true }
        cb.accepted(System.currentTimeMillis() - 60_000L)
        peerReading()
        assertFalse("private advertisement work must stop while release is active", cb.privateScanActive)
        assertTrue("passive acquisition has no physical GATT to disconnect", sourceReady())
        cb.accepted(System.currentTimeMillis()) // already queued before release
        assertFalse(SensorOwnershipRuntime.hasFreshLocalReadingProof(id))
    }

    @Test fun throwingIdleDisconnectCannotCertifyUnfinishedLocalRelease() = park {
        val cb = add().apply { rejectDisconnect = true }
        peerReading()
        assertTrue(SensorOwnershipRuntime.hasStoodDown(id))
        assertTrue(cb.pauseRequested())
        assertEquals(1, cb.disconnects)
        assertFalse("idle transport is not proof of successful driver cleanup", sourceReady())
    }

    @Test fun failedClientCloseCannotCertifyApplicationRelease() = park {
        val cb = add().apply { closeOnRelease = true }
        val current = cb.transport(connected = true)
        Shadow.extract<Radio>(current).rejectClose = true
        peerReading()
        assertTrue(SensorOwnershipRuntime.hasStoodDown(id))
        assertEquals(1, Shadow.extract<Radio>(current).closes)
        assertFalse("a cleared reference after close failure is not release evidence", sourceReady())
        cb.onConnectionStateChange(current, 0, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue("terminal callback for the exact retired release transport can still prove quiescence", sourceReady())
    }

    @Test fun releaseQuiescesAllMatchingPhysicalCallbacksAndNotSibling() = park {
        val first = add()
        val second = add()
        val other = add(sibling)
        val a = first.transport(connected = true)
        val b = second.transport(connected = true)
        other.transport(connected = true)
        peerReading()
        assertTrue(first.pauseRequested()); assertTrue(second.pauseRequested())
        assertFalse(other.pauseRequested())
        assertEquals(1, first.disconnects); assertEquals(1, second.disconnects)
        assertEquals(0, other.disconnects)
        first.onConnectionStateChange(a, 0, BluetoothProfile.STATE_DISCONNECTED)
        assertFalse(sourceReady())
        second.onConnectionStateChange(b, 0, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(sourceReady())
    }
}
