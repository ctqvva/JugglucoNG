package tk.glucodata

import android.os.Looper
import java.io.File
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = WearSurfaceRefreshTests.TestApplication::class,
    shadows = [WearSurfaceRefreshTests.NativeInputs::class],
)
@ConscryptMode(ConscryptMode.Mode.OFF)
class WearSurfaceRefreshTests {
    class TestApplication : Applic() {
        override fun onCreate() {}
    }

    @Implements(value = Natives::class, callThroughByDefault = false)
    class NativeInputs {
        companion object {
            var primary: String? = null
            var sensors: Array<String> = emptyArray()
            val history = mutableMapOf<String, LongArray>()
            @JvmStatic @Implementation fun getGlucoseHistoryForSensor(id: String, start: Long): LongArray? = history[id]
            @JvmStatic @Implementation fun getSoundType() = 0
            @JvmStatic @Implementation fun lastsensorname(): String? = primary
            @JvmStatic @Implementation fun activeSensors(): Array<String> = sensors
        }
    }

    private var requests = 0

    @Before
    fun registerRefresh() {
        RuntimeEnvironment.getApplication()
        GlucoseValueRefreshAccess.register(object : GlucoseValueRefresh {
            override fun updateAll() { requests++ }
        })
        // The bus is process-wide. Establish a fresh refresh window for each test.
        UiRefreshBus.requestImmediateDataRefresh()
        advanceSeconds(20)
        requests = 0
    }

    @Test
    fun liveReadingsRefreshOnceEachEvenDuringRecentHistoryWork() {
        UiRefreshBus.requestSyncedDataRefresh()
        UiRefreshBus.requestSyncedDataRefresh()
        assertEquals(1, requests)

        UiRefreshBus.requestImmediateDataRefresh()
        assertEquals(2, requests)
        UiRefreshBus.requestImmediateDataRefresh()
        assertEquals(3, requests)

        advanceSeconds(60)
        assertEquals("The live refresh already covered the pending data", 3, requests)
    }

    @Test
    fun mirroredAndBackfillBurstsRetainTheirLatestUpdateWithoutPolling() {
        UiRefreshBus.requestSyncedDataRefresh()
        advanceSeconds(5)
        repeat(30) { UiRefreshBus.requestSyncedDataRefresh() }
        advanceSeconds(14)
        assertEquals(1, requests)
        advanceSeconds(1)
        assertEquals(2, requests)
        advanceSeconds(60)
        assertEquals(2, requests)
    }

    @Test
    fun driverDataEventAfterLivePublicationDoesNotQueueAnotherSurfacePass() {
        UiRefreshBus.requestImmediateDataRefresh()
        val revision = UiRefreshBus.revision.value

        UiRefreshBus.requestDataRefresh()
        advanceSeconds(60)

        assertEquals(1, requests)
        assertEquals(revision + 1, UiRefreshBus.revision.value)
    }

    @Test
    fun deviceRosterRedrawDoesNotRefreshProviders() {
        val revision = UiRefreshBus.revision.value
        UiRefreshBus.requestScreenRedraw()
        assertEquals(revision + 1, UiRefreshBus.revision.value)
        assertEquals(0, requests)
    }

    @Test
    fun watchBusUsesRevisionWithoutAnExtraBroadcast() {
        val app = RuntimeEnvironment.getApplication()
        val revision = UiRefreshBus.revision.value
        UiRefreshBus.requestImmediateDataRefresh()
        assertEquals(revision + 1, UiRefreshBus.revision.value)
        assertFalse(shadowOf(app).broadcastIntents.any { it.action == GlucoseUpdateBroadcaster.ACTION_GLUCOSE_UPDATE })
    }

    @Test
    fun repeatedCalibrationStateAdvancesOrderingWithoutInvalidatingSurfaces() {
        val initial = WearCalibrationPayload(
            sensorId = "TESTSENSOR",
            revision = 1,
            valuesPrecalibrated = false,
            hideInitialWhenCalibrated = false,
            auto = WearCalibrationMode(doubleArrayOf(100.0, 110.0, 1_000.0)),
            raw = WearCalibrationMode(doubleArrayOf()),
        )
        SyncedWearCalibrationProvider.update(initial)
        val revision = UiRefreshBus.revision.value

        fun decoded(next: WearCalibrationPayload) = checkNotNull(
            WearCalibrationPayload.decode(WearCalibrationPayload.encode(next)),
        )
        SyncedWearCalibrationProvider.update(decoded(initial.copy(revision = 3)))
        assertEquals(revision, UiRefreshBus.revision.value)

        val edited = initial.copy(auto = WearCalibrationMode(doubleArrayOf(100.0, 120.0, 1_000.0)))
        SyncedWearCalibrationProvider.update(decoded(edited.copy(revision = 2)))
        assertEquals("An older edit must still be rejected", revision, UiRefreshBus.revision.value)
        SyncedWearCalibrationProvider.update(decoded(edited.copy(revision = 4)))
        assertEquals(revision + 1, UiRefreshBus.revision.value)
    }

    @Test
    fun knownEmptyPeerSetDoesNotQueueHistoryOrSpendTheTailInterval() {
        val senderField = MessageSender::class.java.getDeclaredField("messagesender").apply { isAccessible = true }
        val serial = "TAILTEST"
        val now = System.currentTimeMillis()
        val savedSender = senderField.get(null)
        WearSync2.clearPendingSealSyncForTests()
        try {
            senderField.set(null, null)
            WearSync2.pushTail(serial, now)
            assertEquals(0L, WearSync2.lastTailOfferForTests(serial))
            val sender = MessageSender(RuntimeEnvironment.getApplication())
            sender.nodes = emptySet()
            senderField.set(null, sender)
            WearSync2.pushTail(serial, now)
            assertEquals(0L, WearSync2.lastTailOfferForTests(serial))
            sender.nodes = null
            WearSync2.pushTail(serial, now)
            assertEquals("An unfinished discovery is not a negative result", now / 1000L,
                WearSync2.lastTailOfferForTests(serial))
        } finally {
            senderField.set(null, savedSender)
            WearSync2.clearPendingSealSyncForTests()
        }
    }

    @Test
    @Config(shadows = [NativeInputs::class, AutoOwnershipTransportTests.Transport::class, AutoAcquisitionOwnershipTests.CompanionOn::class])
    fun acceptedSecondaryDispatchQueuesTailButMirroredCallbackDoesNotDriveAlarmsOrTail() {
        val primary = "TAILPRIMARY"
        val secondary = "TAILSECONDARY"
        val mirror = "TAILMIRROR"
        val now = System.currentTimeMillis()
        val savedApp = Applic.app
        val savedAlarms = SuperGattCallback.glucosealarms
        val senderField = MessageSender::class.java.getDeclaredField("messagesender").apply { isAccessible = true }
        val savedSender = senderField.get(null)
        val receiptField = SensorOwnershipRuntime::class.java.getDeclaredField("localReadingSeenAt").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val receipts = receiptField.get(SensorOwnershipRuntime) as ConcurrentHashMap<String, SensorOwnershipRuntime.LocalReadingReceipt>
        val lastReadingsField = SensorOwnershipRuntime::class.java.getDeclaredField("localReadings").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val lastReadings = lastReadingsField.get(SensorOwnershipRuntime) as ConcurrentHashMap<String, Long>
        val key = secondary.lowercase()
        val callback = object : SuperGattCallback(secondary, 0L, 0) {
            override fun connectsPerReading() = true
        }
        val savedReceipt = receipts.put(key, SensorOwnershipRuntime.LocalReadingReceipt(now - 60_000L, now - 1_000L))
        val savedReading = lastReadings[key]
        Applic.app = RuntimeEnvironment.getApplication() as TestApplication
        NativeInputs.primary = primary
        // Native discovery reflects its own roster, not the set of locally accepted lanes.
        NativeInputs.sensors = arrayOf(primary, mirror)
        NativeInputs.history[primary] = longArrayOf(now / 1000L - 60L, 950L, 900L)
        NativeInputs.history[secondary] = longArrayOf(now / 1000L, 1250L, 1100L)
        AutoOwnershipTransportTests.Transport.chunks.clear()
        SensorBluetooth.gattcallbacks.add(callback)
        SensorIdentity.invalidateCaches()
        WearSync2.clearPendingSealSyncForTests()
        try {
            val sender = MessageSender(RuntimeEnvironment.getApplication())
            sender.nodes = null
            senderField.set(null, sender)
            MessageSender.noteWearHistoryRequester("test-phone")
            assertFalse("a live peer is reachable", MessageSender.historyPeerUnreachable())
            assertTrue("sender installed", MessageSender.getMessageSender() === sender)
            SuperGattCallback.glucosealarms = object : GlucoseAlarmHandler {
                override fun handlealarm() = fail("Secondary must not handle an alarm")
                override fun setLossAlarm() = fail("Secondary must not set loss alarm")
                override fun setagealarm(numsec: Long, showtime: Long) = fail("Secondary must not drive main freshness")
            }
            // Supply the radio-ready event for this fake physical transport.
            // The previously observed local receipt avoids triggering async routing
            // reconciliation in the fixture; the new receipt uses the real policy.
            SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
            assertTrue("advancing source receipt", SensorOwnershipRuntime.noteLocalReading(secondary, now))
            assertTrue("retained receipt", SensorOwnershipRuntime.hasRecentLocalReadingAtWireTime(secondary, now / 1000L, 90_000L))
            assertTrue(SensorOwnershipRuntime.readsLocally(secondary))
            assertEquals(primary, SensorIdentity.resolveLiveMainSensor(secondary))
            SuperGattCallback.dowithglucose(secondary, 125, 125f, 0f, 0, now, 0L, 330_000L, 0)
            assertEquals(now / 1000L, WearSync2.lastTailOfferForTests(secondary))

            val sync = WearSync2::class.java.getDeclaredField("executor").apply { isAccessible = true }
                .get(WearSync2) as java.util.concurrent.ScheduledExecutorService
            sync.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
            val chunks = AutoOwnershipTransportTests.Transport.chunks.associate { bytes ->
                val buf = java.nio.ByteBuffer.wrap(bytes)
                buf.get() // version
                val flags = buf.get().toInt()
                val count = buf.short.toInt()
                val id = ByteArray(buf.get().toInt() and 0xff).also { buf.get(it) }.decodeToString()
                id to listOf(flags.toLong() and 16L, count.toLong(), buf.long, buf.int.toLong(), buf.int.toLong())
            }
            assertEquals("Do not change fallback selection on older receivers", listOf(primary, secondary), chunks.keys.toList())
            assertEquals("Primary history still travels without a false live receipt",
                listOf(0L, 1L, now / 1000L - 60L, 950L, 900L), chunks[primary])
            assertEquals("The secondary that woke the link must travel as the exact accepted live end",
                listOf(16L, 1L, now / 1000L, 1250L, 1100L), chunks[secondary])

            assertFalse(SensorOwnershipRuntime.readsLocally(mirror))
            SuperGattCallback.dowithglucose(mirror, 120, 120f, 0f, 0, now, 0L, 330_000L, 0)
            assertEquals(0L, WearSync2.lastTailOfferForTests(mirror))
            // A modest sensor-clock lead is still a genuine accepted sample.
            val skewed = now + 5_000L
            SensorOwnershipRuntime.noteLocalReading(secondary, skewed)
            SuperGattCallback.dowithglucose(secondary, 125, 125f, 0f, 0, skewed, 0L, 330_000L, 0)
            assertEquals(skewed / 1000L, WearSync2.lastTailOfferForTests(secondary))
            // A stale or materially future packet cannot wake a new tail even if received locally.
            SensorOwnershipRuntime.noteLocalReading(secondary, now - 400_000L)
            SuperGattCallback.dowithglucose(secondary, 125, 125f, 0f, 0, now - 400_000L, 0L, 330_000L, 0)
            SensorOwnershipRuntime.noteLocalReading(secondary, now + 60_000L)
            SuperGattCallback.dowithglucose(secondary, 125, 125f, 0f, 0, now + 60_000L, 0L, 330_000L, 0)
            assertEquals(skewed / 1000L, WearSync2.lastTailOfferForTests(secondary))
        } finally {
            senderField.set(null, savedSender)
            NativeInputs.history.clear()
            SuperGattCallback.glucosealarms = savedAlarms
            SensorBluetooth.gattcallbacks.remove(callback)
            if (savedReceipt == null) receipts.remove(key) else receipts[key] = savedReceipt
            if (savedReading == null) lastReadings.remove(key) else lastReadings[key] = savedReading
            NativeInputs.primary = null
            NativeInputs.sensors = emptyArray()
            SensorIdentity.invalidateCaches()
            WearSync2.clearPendingSealSyncForTests()
            Applic.app = savedApp
        }
    }

    @Test
    fun acceptedSensorDispatchUsesTheBusAsTheOnlySurfaceRefresh() {
        val relativePath = "src/main/java/tk/glucodata/SuperGattCallback.java"
        val source = listOf(File(relativePath), File("Common", relativePath)).first { it.isFile }.readText()
        val dispatch = source.substringAfter("    static void dowithglucose(")
            .substringBefore("    static void emitExchangeOutputs(")
        assertEquals(1, Regex("UiRefreshBus\\.requestImmediateDataRefresh\\(\\)").findAll(dispatch).count())
        assertFalse(dispatch.contains("GlucoseValueRefreshAccess"))
    }

    private fun advanceSeconds(seconds: Long) =
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds))
}
