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

    @Implements(value = GoogleServices::class, callThroughByDefault = true)
    class CompanionOff {
        companion object { @JvmStatic @Implementation fun isPlayServicesAvailable(context: android.content.Context?) = false }
    }

    @Test
    @Config(shadows = [NativeInputs::class, CompanionOff::class, TailTransport::class])
    fun disabledWearCompanionDoesNotOfferOrSendTail() {
        val senderField = MessageSender::class.java.getDeclaredField("messagesender").apply { isAccessible = true }
        val serial = "TAILTEST"
        val now = System.currentTimeMillis()
        val savedSender = senderField.get(null)
        val savedApp = Applic.app
        Applic.app = RuntimeEnvironment.getApplication() as TestApplication
        WearSync2.clearPendingSealSyncForTests()
        TailTransport.chunks.clear()
        try {
            val sender = MessageSender(RuntimeEnvironment.getApplication())
            sender.nodes = null
            senderField.set(null, sender)
            assertFalse(Applic.useWearos())
            WearSync2.pushTail(serial, now)
            assertEquals(0L, WearSync2.lastTailOfferForTests(serial))
            assertTrue(TailTransport.chunks.isEmpty())
        } finally {
            senderField.set(null, savedSender)
            WearSync2.clearPendingSealSyncForTests()
            Applic.app = savedApp
        }
    }

    @Implements(value = MessageSender.Companion::class, callThroughByDefault = true)
    class TailTransport {
        companion object {
            val chunks = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())
            @Volatile var failSerial: String? = null
            fun serial(bytes: ByteArray): String = bytes.copyOfRange(5, 5 + (bytes[4].toInt() and 0xff)).decodeToString()
        }
        @Implementation fun sendSyncMessageAwait(path: WearMessagePath, data: ByteArray, timeoutSeconds: Long): Boolean {
            if (path != WearMessagePath.SYNC2_CHUNK) return true
            chunks += data
            return serial(data) != failSerial
        }
    }

    private enum class TailScenario { NORMAL, DISCONNECTED, FAILED_LANE, SATURATED, ALREADY_DISCONNECTED, SATURATED_ADVANCING }

    @Test
    @Config(shadows = [NativeInputs::class, TailTransport::class, AutoAcquisitionOwnershipTests.CompanionOn::class])
    fun acceptedSecondaryDispatchQueuesTailButMirroredCallbackDoesNotDriveAlarmsOrTail() =
        exerciseSecondaryTail(TailScenario.NORMAL)

    @Test
    @Config(shadows = [NativeInputs::class, TailTransport::class, AutoAcquisitionOwnershipTests.CompanionOn::class])
    fun peerDisappearingBeforeWakeDoesNotLoseAcceptedSecondary() =
        exerciseSecondaryTail(TailScenario.DISCONNECTED)

    @Test
    @Config(shadows = [NativeInputs::class, TailTransport::class, AutoAcquisitionOwnershipTests.CompanionOn::class])
    fun failedSecondaryTransportRetriesWithoutASecondReadingOrResendingPrimary() =
        exerciseSecondaryTail(TailScenario.FAILED_LANE)

    @Test
    @Config(shadows = [NativeInputs::class, TailTransport::class, AutoAcquisitionOwnershipTests.CompanionOn::class])
    fun fourOffersStillServePrimaryFirstAndDeferOverflowLane() =
        exerciseSecondaryTail(TailScenario.SATURATED)

    @Test
    @Config(shadows = [NativeInputs::class, TailTransport::class, AutoAcquisitionOwnershipTests.CompanionOn::class])
    fun acceptedSecondaryWhilePeerKnownAbsentWaitsForReachability() =
        exerciseSecondaryTail(TailScenario.ALREADY_DISCONNECTED)

    @Test
    @Config(shadows = [NativeInputs::class, TailTransport::class, AutoAcquisitionOwnershipTests.CompanionOn::class])
    fun simultaneousAdvancingSecondariesCannotStarveOverflowLane() =
        exerciseSecondaryTail(TailScenario.SATURATED_ADVANCING)

    private fun exerciseSecondaryTail(scenario: TailScenario) {
        val primary = "TAILPRIMARY"
        val secondary = "TAILSECONDARY" + scenario.ordinal
        val extraLanes = if (scenario in setOf(TailScenario.SATURATED, TailScenario.SATURATED_ADVANCING)) (1..3).map { "TAILOTHER$it" } else emptyList()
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
        extraLanes.forEach { NativeInputs.history[it] = longArrayOf(now / 1000L, 1250L, 1100L) }
        TailTransport.chunks.clear()
        TailTransport.failSerial = secondary.takeIf { scenario == TailScenario.FAILED_LANE }
        SensorBluetooth.gattcallbacks.add(callback)
        SensorIdentity.invalidateCaches()
        WearSync2.clearPendingSealSyncForTests()
        try {
            val sender = MessageSender(RuntimeEnvironment.getApplication())
            sender.nodes = null
            senderField.set(null, sender)
            if (scenario == TailScenario.ALREADY_DISCONNECTED) {
                sender.nodes = emptySet()
                assertTrue("the peer is already absent before the accepted reading", MessageSender.historyPeerUnreachable())
            } else {
                MessageSender.noteWearHistoryRequester("test-phone")
                assertFalse("a live peer is reachable", MessageSender.historyPeerUnreachable())
            }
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
            val sync = WearSync2::class.java.getDeclaredField("executor").apply { isAccessible = true }
                .get(WearSync2) as java.util.concurrent.ScheduledExecutorService
            val unblock = java.util.concurrent.CountDownLatch(1)
            sync.submit { check(unblock.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
            try {
                SuperGattCallback.dowithglucose(secondary, 125, 125f, 0f, 0, now, 0L, 330_000L, 0)
                assertEquals(now / 1000L, WearSync2.lastTailOfferForTests(secondary))
                extraLanes.forEach { WearSync2.pushTail(it, now) }
                if (scenario == TailScenario.DISCONNECTED) {
                    val field = MessageSender::class.java.getDeclaredField("historyPeer").apply { isAccessible = true }
                    (field.get(sender) as java.util.concurrent.atomic.AtomicReference<*>).set(null)
                    sender.nodes = emptySet()
                    assertTrue("the peer disappeared after offering the lane", MessageSender.historyPeerUnreachable())
                }
            } finally { unblock.countDown() }
            sync.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
            if (scenario != TailScenario.NORMAL) {
                val expected = when (scenario) {
                    TailScenario.DISCONNECTED, TailScenario.ALREADY_DISCONNECTED -> emptyList()
                    TailScenario.SATURATED, TailScenario.SATURATED_ADVANCING -> listOf(primary, secondary) + extraLanes.take(2)
                    else -> listOf(primary, secondary)
                }
                assertEquals(expected, TailTransport.chunks.map(TailTransport::serial))
                TailTransport.chunks.clear()
                TailTransport.failSerial = null
                MessageSender.noteWearHistoryRequester("test-phone")
                assertFalse("a live peer returned", MessageSender.historyPeerUnreachable())
                val schedule = WearSync2::class.java.getDeclaredMethod("scheduleLiveTail", java.lang.Long.TYPE)
                    .apply { isAccessible = true }
                // Drive the real scheduled sender on Robolectric's advanced clock,
                // rather than wait 45 wall-clock seconds for the retry callback.
                if (scenario == TailScenario.SATURATED_ADVANCING) {
                    val lanes = listOf(secondary) + extraLanes
                    var previous: Set<String> = (listOf(secondary) + extraLanes.take(2)).toSet()
                    // All four advance in the same order, every round. A fixed
                    // primary reserve must not permanently exclude the fourth.
                    repeat(5) { round ->
                        advanceSeconds(44)
                        // Real wall-clock calls are not advanced by Robolectric's
                        // looper. Use distinct wire seconds within allowed skew.
                        val sample = now + (round + 1) * 1000L
                        lanes.forEach {
                            NativeInputs.history[it] = longArrayOf(sample / 1000L, 1250L, 1100L)
                            WearSync2.pushTail(it, sample)
                            assertEquals("a new generation must be offered", sample / 1000L,
                                WearSync2.lastTailOfferForTests(it))
                        }
                        advanceSeconds(1)
                        schedule.invoke(WearSync2, 0L)
                        sync.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
                        val sent = TailTransport.chunks.map(TailTransport::serial)
                        assertTrue("bounded primary-first transfer: ${sent}", sent.size <= 4 && sent.firstOrNull() == primary)
                        val current = sent.drop(1).toSet()
                        assertEquals("each lane must receive service within two rounds", lanes.toSet(), previous + current)
                        previous = current
                        TailTransport.chunks.clear()
                    }
                    return
                }
                advanceSeconds(45)
                schedule.invoke(WearSync2, 0L)
                sync.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
                val retry = when (scenario) {
                    TailScenario.DISCONNECTED, TailScenario.ALREADY_DISCONNECTED -> listOf(primary, secondary)
                    TailScenario.SATURATED -> listOf(extraLanes.last())
                    else -> listOf(secondary)
                }
                assertEquals("complete the unsent batch without a new sample", retry,
                    TailTransport.chunks.map(TailTransport::serial))
            }
            val chunks = TailTransport.chunks.associate { bytes ->
                val buf = java.nio.ByteBuffer.wrap(bytes)
                buf.get() // version
                val flags = buf.get().toInt()
                val count = buf.short.toInt()
                val id = ByteArray(buf.get().toInt() and 0xff).also { buf.get(it) }.decodeToString()
                id to listOf(flags.toLong() and 16L, count.toLong(), buf.long, buf.int.toLong(), buf.int.toLong())
            }
            if (scenario == TailScenario.NORMAL) {
                assertEquals("Do not change fallback selection on older receivers", listOf(primary, secondary), chunks.keys.toList())
                assertEquals("Primary history still travels without a false live receipt",
                    listOf(0L, 1L, now / 1000L - 60L, 950L, 900L), chunks[primary])
            }
            if (scenario != TailScenario.SATURATED) {
                assertEquals("The secondary that woke the link must travel as the exact accepted live end",
                    listOf(16L, 1L, now / 1000L, 1250L, 1100L), chunks[secondary])
            }

            if (scenario != TailScenario.NORMAL) {
                TailTransport.chunks.clear()
                advanceSeconds(45)
                WearSync2::class.java.getDeclaredMethod("scheduleLiveTail", java.lang.Long.TYPE)
                    .apply { isAccessible = true }.invoke(WearSync2, 0L)
                sync.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
                assertTrue("completed transport no longer retries", TailTransport.chunks.isEmpty())
                return
            }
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
            TailTransport.chunks.clear()
            TailTransport.failSerial = null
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
