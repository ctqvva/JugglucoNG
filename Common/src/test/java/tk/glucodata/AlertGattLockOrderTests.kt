package tk.glucodata

import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.alerts.AlertRuntimeManager
import tk.glucodata.ui.DisplayValues

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = AlertGattLockOrderTests.TestApplication::class, shadows = [
    AlertGattLockOrderTests.NativeSource::class,
    AlertGattLockOrderTests.DisplaySource::class,
    AlertGattLockOrderTests.NotificationSink::class,
])
@ConscryptMode(ConscryptMode.Mode.OFF)
class AlertGattLockOrderTests {
    class TestApplication : Applic() { override fun onCreate() = Unit }

    private val callback = object : SuperGattCallback(SENSOR, 0L, 0) {
        fun reportLoss() = noteLossOfSignal(System.currentTimeMillis())
    }
    private val readingTime = System.currentTimeMillis() / 1000 * 1000 + 928
    private val gattAtAlarm = CountDownLatch(1)
    private val monitorAtAlarm = CountDownLatch(1)
    private val releaseGatt = CountDownLatch(1)
    private val releaseMonitor = CountDownLatch(1)
    private val abortGatt = AtomicBoolean()

    @Before fun prepare() {
        Applic.app = RuntimeEnvironment.getApplication() as TestApplication
        Notify.pureglucoseformat = "%.0f"
        SensorBluetooth.gattcallbacks.add(callback)
        NativeSource.highWater = readingTime / 1000 * 1000
        assertTrue(AlertRuntimeManager.resetForTests())
        // Warm the monitor as in a running session. Bootstrap would consume the first
        // snapshot in a new process without replaying it through the publisher.
        AlertRuntimeManager.onNewReading(SENSOR, 120f, 0f, readingTime - 180_000L, 0)
        SuperGattCallback.glucosealarms = object : GlucoseAlarmHandler {
            override fun handlealarm() = Unit
            override fun setLossAlarm() = Unit
            override fun setagealarm(numsec: Long, showtime: Long) {
                assertEquals(readingTime, numsec)
                if (Thread.holdsLock(callback)) {
                    // Relatch after the first clear so a second clear is observable.
                    callback.reportLoss()
                    gattAtAlarm.countDown()
                    assertTrue(releaseGatt.await(10, SECONDS))
                    // Let the old implementation unwind instead of permanently
                    // deadlocking the JVM when the assertion detects the reverse edge.
                    if (abortGatt.get()) throw AbortGatt()
                } else {
                    monitorAtAlarm.countDown()
                    assertTrue(releaseMonitor.await(10, SECONDS))
                }
            }
        }
    }

    @After fun cleanup() {
        SuperGattCallback.glucosealarms = null
        SensorBluetooth.gattcallbacks.remove(callback)
        DisplaySource.current = null
        assertTrue(AlertRuntimeManager.resetForTests())
    }

    @Test fun managedReplayCanClearLossWhileGattIsAboutToEnterAlertRuntime() {
        runInterleaving(readingTime, "managed") { gatt, monitor, _ ->
            if (!monitorAtAlarm.await(5, SECONDS)) {
                val info = ManagementFactory.getThreadMXBean().getThreadInfo(monitor.threadId(), 12)
                fail("Alert replay did not reach setagealarm while the GATT monitor was held.\n$info")
            }
            assertEquals("", callback.constatstatusstr)
            releaseGatt.countDown()
            assertWaitingForAlertRuntime(gatt, monitor)
        }
        assertEquals(readingTime, SuperGattCallback.previousglucose.time)
    }

    @Test fun roundedNativeReplayCannotClearLossAfterGattAcceptedTheExactTime() {
        runInterleaving(NativeSource.highWater, "native") { _, _, monitored ->
            monitored.get(5, SECONDS)
            assertEquals(1L, monitorAtAlarm.count)
            assertEquals("Loss of signal", callback.constatstatusstr)
        }
        assertEquals(readingTime, SuperGattCallback.previousglucose.time)
    }

    private fun runInterleaving(
        replayTime: Long,
        source: String,
        verify: (Thread, Thread, FutureTask<Unit>) -> Unit,
    ) {
        // Same monitor ownership as iCan/Libre 2 onCharacteristicChanged. The real
        // publisher runs through its main-sensor, timestamp and callback lookup gates.
        val published = FutureTask {
            synchronized(callback) {
                try {
                    SuperGattCallback.dowithglucose(SENSOR, 125, 125f, 0f, 0, readingTime, 0L, 330_000L, 0)
                } catch (_: AbortGatt) { /* Regression cleanup. */ }
            }
        }
        val gatt = Thread(published, "test GATT").apply { isDaemon = true; start() }
        val monitored = FutureTask { AlertRuntimeManager.ensureMonitoring() }
        val monitor = Thread(monitored, "test alert monitor").apply { isDaemon = true }
        try {
            assertTrue("GATT reading did not pass realtime acceptance", gattAtAlarm.await(5, SECONDS))
            DisplaySource.current = snapshot(replayTime, source)
            monitor.start()
            verify(gatt, monitor, monitored)
        } catch (failure: Throwable) {
            abortGatt.set(true)
            throw failure
        } finally {
            releaseMonitor.countDown()
            releaseGatt.countDown()
            published.get(10, SECONDS)
            if (monitor.isAlive || monitored.isDone) monitored.get(10, SECONDS)
        }
    }

    private fun assertWaitingForAlertRuntime(gatt: Thread, monitor: Thread) {
        val threads = ManagementFactory.getThreadMXBean()
        val deadline = System.nanoTime() + SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val info = threads.getThreadInfo(gatt.threadId(), 32) ?: break
            if (info.lockOwnerId == monitor.threadId()) {
                assertTrue(info.stackTrace.any {
                    it.className == AlertRuntimeManager::class.java.name && it.methodName == "onNewReading"
                })
                return
            }
            LockSupport.parkNanos(1_000_000)
        }
        fail("GATT publication did not wait for the real alert runtime lock")
    }

    private class AbortGatt : RuntimeException()

    @Implements(value = Natives::class, callThroughByDefault = false)
    class NativeSource {
        companion object {
            var highWater = 0L
            @JvmStatic @Implementation fun __staticInitializer__() = Unit
            @JvmStatic @Implementation fun lastsensorname() = SENSOR
            @JvmStatic @Implementation fun activeSensors() = arrayOf(SENSOR)
            @JvmStatic @Implementation fun lastglucosetime() = highWater
        }
    }

    @Implements(CurrentDisplaySource::class)
    class DisplaySource {
        companion object {
            @Volatile var current: CurrentDisplaySource.Snapshot? = null
            @JvmStatic @Implementation
            fun resolveCurrent(maxAge: Long, sensor: String?, window: Long) = current

            @JvmStatic @Implementation
            fun resolveIncomingReading(reading: LiveReadingLanes, rate: Float, time: Long, sensor: String?,
                generation: Int, index: Int, source: String, window: Long, preferIncoming: Boolean) = snapshot(time, source)
        }
    }

    @Implements(Notify::class)
    class NotificationSink {
        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() = Unit
            @JvmStatic @Implementation fun clearSignalLoss() = Unit
            @JvmStatic @Implementation fun notifySignalLoss(lastReading: Long) = Unit
            @JvmStatic @Implementation fun cancelRetrySession(kind: Int, reason: String) = Unit
        }
    }

    private companion object {
        const val SENSOR = "7BF00099C663AABB"

        fun snapshot(time: Long, source: String) = CurrentDisplaySource.Snapshot(
            time, 0f, SENSOR, 0, 0, 0, source, 125f, Float.NaN, 125f, 125, false,
            DisplayValues(125f, primaryStr = "125", fullFormatted = "125 mg/dL"),
        )
    }
}
