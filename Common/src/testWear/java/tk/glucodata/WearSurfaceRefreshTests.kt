package tk.glucodata

import android.os.Looper
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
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
            @JvmStatic @Implementation fun getSoundType() = 0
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
        val lastPushField = WearSync2::class.java.getDeclaredField("lastPushMs").apply { isAccessible = true }
        val lastPush = lastPushField.get(null) as AtomicLong
        val savedTime = lastPush.getAndSet(0L)
        val savedSender = senderField.get(null)
        try {
            senderField.set(null, null)
            WearSync2.pushTail()
            assertEquals(0L, lastPush.get())
            val sender = MessageSender(RuntimeEnvironment.getApplication())
            sender.nodes = emptySet()
            senderField.set(null, sender)
            WearSync2.pushTail()
            assertEquals(0L, lastPush.get())
            sender.nodes = null
            WearSync2.pushTail()
            assertTrue("An unfinished discovery is not a negative result", lastPush.get() > 0L)
        } finally {
            senderField.set(null, savedSender)
            lastPush.set(savedTime)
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
