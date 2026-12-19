package tk.glucodata.drivers.ottai

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.content.Context
import java.lang.reflect.Proxy
import java.util.UUID
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import tk.glucodata.Applic
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.HistoryRepositoryBridge
import tk.glucodata.HistoryWriteListener
import tk.glucodata.HistoryWriteOutcome
import tk.glucodata.SuperGattCallback

/** Replays the time-anchor and empty-store state from the Oct 29 field trace through the manager. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OttaiRemovalTestApplication::class,
    shadows = [OttaiRemovalNatives::class, OttaiRecoveryGatt::class])
class OttaiStreamRecoveryTests {
    private val sensor = "70D07EDCB416"
    private lateinit var manager: OttaiBleManager
    private var oldBridge: Any? = null
    private var queries = 0
    private var stored = longArrayOf()
    private val submitted = mutableListOf<List<Long>>()
    private var writeListener: HistoryWriteListener? = null
    private var submission = HistoryWriteOutcome.QUEUED
    private val oldStart = 1_793_223_480_000L

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication() as Applic
        Applic.app = context
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().clear().commit()
        OttaiRemovalNatives.reset()
        OttaiRecoveryGatt.requests.clear()
        manager = OttaiBleManager(sensor, 0L)
        set("materials", OttaiRegistry.DeviceMaterials("", "x", "", oldStart, "E1.1.4", 0))
        val bridgeField = HistoryRepositoryAccess::class.java.getDeclaredField("bridge").apply { isAccessible = true }
        oldBridge = bridgeField.get(HistoryRepositoryAccess)
        HistoryRepositoryAccess.register(Proxy.newProxyInstance(
            HistoryRepositoryBridge::class.java.classLoader, arrayOf(HistoryRepositoryBridge::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getHistoryTimestampsForSensorBlocking" -> { queries++; stored }
                "storeHistoryBatchAsync" -> {
                    submitted += (args!![1] as LongArray).toList()
                    writeListener = args[4] as HistoryWriteListener?
                    submission
                }
                "getHistoryForNotificationForSensor" -> emptyList<tk.glucodata.GlucosePoint>()
                else -> null
            }
        } as HistoryRepositoryBridge)
    }

    @After
    fun tearDown() {
        HistoryRepositoryAccess::class.java.getDeclaredField("bridge").apply { isAccessible = true }
            .set(HistoryRepositoryAccess, oldBridge)
        SuperGattCallback::class.java.getDeclaredField("stop").apply { isAccessible = true }.setBoolean(manager, true)
        manager.close()
    }

    @Test
    fun historyEstimateCannotTrapLiveReadingsSeventySixMinutesInThePast() {
        set("streamStartTimeMs", oldStart)
        set("streamStartReliable", false)
        val arrival = 1_793_228_632_000L
        val sample = invoke("resolveSampleTimeMs", reading(11), true, arrival) as Long
        assertEquals(arrival, sample)
        assertTrue(OttaiBleManager.isFreshLiveSample(arrival, sample))
        assertTrue(get("streamStartReliable") as Boolean)
        val r = reading(11)
        val emitted = invoke("emitReading", r, true, arrival, listOf(r), 0, false)!!
        assertTrue(emitted.javaClass.getDeclaredField("publishCurrent").apply { isAccessible = true }.getBoolean(emitted))
        assertTrue(emitted.javaClass.getDeclaredField("persist").apply { isAccessible = true }.getBoolean(emitted))
    }

    @Test
    fun pendingSyaiBindSchedulesAnotherAttemptAndStopsAfterCancellation() {
        val context = RuntimeEnvironment.getApplication() as Applic
        OttaiRegistry.saveApiBase(context, OttaiConstants.API_BASE_SYAI)
        OttaiRegistry.ensureSensorRecord(context, sensor, "", "Syai CGM")
        val pending = OttaiRegistry.PendingSyaiBind(oldStart, "owner")
        OttaiRegistry.savePendingSyaiBind(context, sensor, pending)
        set("confirmedSyaiBind", pending)

        // No signed-in session. The retry is on the manager's timer, independent of BLE.
        val handler = get("handler") as android.os.Handler
        val retry = get("syaiBindRetry") as Runnable
        invoke("finishPendingSyaiBind")
        assertTrue(handler.hasCallbacks(retry))
        retry.run()
        assertTrue(handler.hasCallbacks(retry))
        assertEquals(pending, OttaiRegistry.pendingSyaiBind(context, sensor))

        OttaiRegistry.savePendingSyaiBind(context, sensor, null)
        retry.run()
        assertFalse(handler.hasCallbacks(retry))
    }

    @Test
    fun pendingSyaiBindKeepsLongestPreheatOnlyForTheActivatedSensor() {
        val context = RuntimeEnvironment.getApplication() as Applic
        val owner = OttaiCloudClient.LoginResult("owner", "owner-token", "root")
        OttaiRegistry.saveCloudSession(context, OttaiConstants.API_BASE_SYAI, OttaiRegistry.SessionProfile.SYAI_PHONE, owner)
        val pending = OttaiRegistry.PendingSyaiBind(oldStart, owner.userId)
        OttaiRegistry.rememberSyaiValidationPreheat(context, sensor, 1_800_000L)
        OttaiRegistry.rememberSyaiValidationPreheat(context, sensor, 60_000L)
        assertEquals(1_800_000L, OttaiRegistry.syaiSetupPreheatMs(context, sensor, 0L))
        OttaiRegistry.saveActiveTimeMs(context, sensor, oldStart)
        OttaiRegistry.rememberSyaiValidationPreheat(context, sensor, 7_200_000L)
        assertEquals(60_000L, OttaiRegistry.syaiSetupPreheatMs(context, sensor, 60_000L))
        fun finish(mac: String, ms: Long): Long {
            OttaiRegistry.savePendingSyaiBind(context, sensor, pending)
            val device = JSONObject().put("mac", mac).put("preheatPeriodTime", ms)
            val response = JSONObject().put("data", JSONObject().put("cgmDeviceRespVO", device))
            assertTrue(OttaiCloudClient.finishPendingSyaiActivation(context, sensor, "X1", pending) { url, _, _ ->
                OttaiCloudClient.CloudRequestResult(if (url.endsWith(OttaiConstants.EP_BIND_V3)) response else JSONObject(), null)
            })
            assertNull(OttaiRegistry.pendingSyaiBind(context, sensor))
            return OttaiRegistry.loadMaterials(context, sensor).preheatPeriodMs
        }
        assertEquals(1_800_000L, finish(sensor, 0L))
        assertEquals(1_800_000L, finish("001122334455", 3_600_000L))
        assertEquals(3_600_000L, finish(OttaiConstants.macWithColons(sensor), 3_600_000L))
        assertEquals(3_600_000L, finish(sensor, 600_000L))
    }

    @Test
    fun pendingSyaiBindUsesTheOriginalAccountEvenIfTheSessionChangesDuringTheRequest() {
        val context = RuntimeEnvironment.getApplication() as Applic
        val syai = OttaiConstants.API_BASE_SYAI
        val watch = OttaiRegistry.SessionProfile.WATCH
        val otherAccount = OttaiCloudClient.LoginResult("other", "other-token", "root")
        val owner = OttaiCloudClient.LoginResult("owner", "owner-token", "root")
        val pending = OttaiRegistry.PendingSyaiBind(oldStart, owner.userId)
        OttaiRegistry.savePendingSyaiBind(context, sensor, pending)
        OttaiRegistry.saveCloudSession(context, syai, watch, otherAccount)
        assertFalse(OttaiCloudClient.finishPendingSyaiActivation(context, sensor, "X1", pending) { _, _, _ ->
            error("A retry reached the server under another Syai account")
        })
        assertEquals(pending, OttaiRegistry.pendingSyaiBind(context, sensor))

        OttaiRegistry.saveCloudSession(context, syai, watch, owner)
        val calls = mutableListOf<Long>()
        assertTrue(OttaiCloudClient.finishPendingSyaiActivation(context, sensor, "X1", pending) { url, body, headers ->
            assertTrue(url.startsWith(syai))
            assertEquals(owner.accessToken, headers["Authorization"])
            calls += if (url.endsWith(OttaiConstants.EP_BIND_V3)) body.getLong("activeTime") else body.getLong("state")
            OttaiRegistry.saveCloudSession(context, OttaiConstants.API_BASE, OttaiRegistry.SessionProfile.CN_PHONE, otherAccount)
            OttaiCloudClient.CloudRequestResult(JSONObject().put("code", "OK"), null)
        })
        assertEquals(listOf(1L, oldStart, 0L), calls)
        assertNull(OttaiRegistry.pendingSyaiBind(context, sensor))
    }

    @Test
    fun failedHistoryIssueRetriesTheDiffOnTheNextLiveCounter() {
        set("streamStartTimeMs", 1_793_227_980_000L)
        invoke("requestRoomBackfillAfterLive", 22, 22, true)
        assertEquals(1, queries)
        assertTrue(get("historyDiffRetryPending") as Boolean)
        set("phase", enumValue("Phase", "STREAMING"))
        set("sessionKeyHex", "00".repeat(16))
        SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }
            .set(manager, Shadow.newInstanceOf(BluetoothGatt::class.java))
        invoke("requestRoomBackfillAfterLive", 23, 22, true)
        assertEquals(2, queries)
        assertEquals(listOf(0 to 23), OttaiRecoveryGatt.requests)
    }

    @Test
    fun newActivationDiscardsThePreviousCloudStartAndHistoryEstimate() {
        set("streamStartTimeMs", oldStart)
        val r = reading(11)
        invoke("emitReading", r, true, r.monitorTimeMs, listOf(r), 0, false)
        invoke("markActivationCommandSent")
        val context = RuntimeEnvironment.getApplication() as Applic
        assertEquals(0L, (get("materials") as OttaiRegistry.DeviceMaterials).activeTimeMs)
        assertEquals(0L, OttaiRegistry.loadMaterials(context, sensor).activeTimeMs)
        assertTrue(OttaiRegistry.loadProvisionalActiveTime(context, sensor) > 0L)
        assertEquals(0L, get("streamStartTimeMs"))
        assertEquals(0, invoke("estimatedNewestDataNo"))
        val arrival = System.currentTimeMillis()
        assertEquals(arrival, invoke("resolveSampleTimeMs", r.copy(monitorTimeMs = 0L), true, arrival))
    }

    @Test
    fun restartWithDecodedCounterButEmptyRoomRequestsTheMissingHistory() {
        val start = 1_793_227_980_000L
        set("streamStartTimeMs", start)
        set("streamStartReliable", true)
        set("lastDataNo", 22)
        set("phase", enumValue("Phase", "STREAMING"))
        set("sessionKeyHex", "00".repeat(16))
        SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }
            .set(manager, Shadow.newInstanceOf(BluetoothGatt::class.java))
        invoke("requestRoomBackfillAfterLive", 22, 22, true)
        assertEquals(1, queries)
        assertEquals(listOf(0 to 22), OttaiRecoveryGatt.requests)
        assertTrue(get("roomBackfillChecked") as Boolean)
    }

    @Test
    fun reconnectDiffRequestsOnlyTheMissingWindow() {
        val start = 1_793_227_980_000L
        stored = (0 until 22).filter { it !in 11..15 }.map { start + it * 60_000L }.toLongArray()
        set("streamStartTimeMs", start)
        set("phase", enumValue("Phase", "STREAMING"))
        set("sessionKeyHex", "00".repeat(16))
        SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }
            .set(manager, Shadow.newInstanceOf(BluetoothGatt::class.java))
        invoke("requestRoomBackfillAfterLive", 22, 22, true)
        assertEquals(listOf(11 to 5), OttaiRecoveryGatt.requests)
    }

    @Test
    fun oldMinuteFlooredRowsStillCoverHistoryAfterSecondsArePreserved() {
        val minuteStart = 1_793_227_980_000L
        stored = (0 until 22).map { minuteStart + it * 60_000L }.toLongArray()
        set("streamStartTimeMs", minuteStart + 53_000L)
        invoke("requestRoomBackfillAfterLive", 22, 22, true)
        assertEquals(1, queries)
        assertTrue(get("roomBackfillChecked") as Boolean)
        assertTrue(OttaiRecoveryGatt.requests.isEmpty())
    }

    @Test
    fun unconfirmedAnchorDoesNotRefreshARepeatedPolledCounter() {
        set("materials", (get("materials") as OttaiRegistry.DeviceMaterials).copy(activeTimeMs = 0L))
        val arrival = System.currentTimeMillis()
        val r = reading(23).copy(monitorTimeMs = 0L)
        assertEquals(arrival, invoke("resolveSampleTimeMs", r, true, arrival))
        assertEquals(arrival, invoke("resolveSampleTimeMs", r, true, arrival + 8_000L))
        assertEquals(0L, (get("materials") as OttaiRegistry.DeviceMaterials).activeTimeMs)
        // The next independent counter still confirms activation with the stable stream anchor.
        invoke("resolveSampleTimeMs", reading(24).copy(monitorTimeMs = 0L), true, arrival + 60_000L)
        assertEquals(arrival - 23 * 60_000L, (get("materials") as OttaiRegistry.DeviceMaterials).activeTimeMs)
    }

    @Test
    fun acceptedNotifyPreservesSecondsAndRepeatedPollKeepsItsOriginalAge() {
        val arrival = 1_793_229_351_000L
        val start = 1_793_227_920_000L
        set("streamStartTimeMs", start)
        set("streamStartReliable", true)
        set("lastDataNo", 22)
        val r = reading(23)
        val emitted = invoke("emitReading", r, true, arrival, listOf(r), 0, true)!!
        val sample = emitted.javaClass.getDeclaredField("sampleMs").apply { isAccessible = true }.getLong(emitted)
        assertEquals(arrival, sample)
        // Same counter read eight seconds later must keep the notify's date, not be rejuvenated.
        assertEquals(arrival, invoke("resolveSampleTimeMs", r, true, arrival + 8_000L))
        assertEquals(arrival, manager.getCurrentSnapshot(Long.MAX_VALUE)?.timeMillis)
    }

    @Test
    fun firstNotifyCannotBypassTheBoundedCorrectionWithACounterFourAhead() {
        val arrival = 1_793_229_351_000L
        val start = arrival - 23 * 60_000L
        set("streamStartTimeMs", start)
        set("streamStartReliable", true)
        set("lastDataNo", 22)
        val r = reading(27)
        invoke("emitReading", r, true, arrival, listOf(r), 0, true)
        assertEquals(start, get("streamStartTimeMs"))
    }

    @Test
    fun repeatedCounterKeepsItsCappedTimeBeforeAndAfterArrivalPassesTheLateAnchor() {
        val arrival = System.currentTimeMillis()
        val genuineStart = arrival - 11 * 60_000L
        // A poll of counter 10 arrived twenty seconds late. Counter 11 is prompt, so its
        // anchored date is ahead of arrival and must be capped, but only once for this counter.
        val delayedPollAt = arrival - 60_000L + 20_000L
        invoke("seedStreamTimeAnchor", 10, delayedPollAt, "live", true, delayedPollAt)
        set("lastDataNo", 10)
        val r = reading(11)
        val first = invoke("emitReading", r, true, arrival, listOf(r), 0, false)!!
        assertEquals(arrival, emittedLong(first, "sampleMs"))
        assertTrue(emittedBoolean(first, "publishCurrent"))
        for (delay in listOf(8_000L, 25_000L)) {
            val replay = invoke("emitReading", r, true, arrival + delay, listOf(r), 0, false)!!
            assertEquals(arrival, emittedLong(replay, "sampleMs"))
            assertFalse(emittedBoolean(replay, "publishCurrent"))
            assertFalse(emittedBoolean(replay, "persist"))
            assertEquals(arrival, manager.getCurrentSnapshot(Long.MAX_VALUE)?.timeMillis)
        }
        assertEquals(genuineStart + 20_000L, get("streamStartTimeMs"))
        // Distinct counters must still publish and corroborate the bounded anchor correction.
        val next = reading(12)
        val emitted = invoke("emitReading", next, true, arrival + 60_000L, listOf(next), 0, false)!!
        assertTrue(emittedBoolean(emitted, "publishCurrent"))
        val following = reading(13)
        invoke("emitReading", following, true, arrival + 120_000L, listOf(following), 0, false)
        assertEquals(genuineStart, get("streamStartTimeMs"))
        val replay = invoke("emitReading", next, true, arrival + 128_000L, listOf(next), 0, false)!!
        assertEquals(arrival + 60_000L, emittedLong(replay, "sampleMs"))
        assertFalse(emittedBoolean(replay, "publishCurrent"))
    }

    @Test
    fun genuineLowerCountersReplaceACorruptHighActivationCandidateAndPersistTheStart() {
        set("materials", (get("materials") as OttaiRegistry.DeviceMaterials).copy(activeTimeMs = 0L))
        val arrival = System.currentTimeMillis()
        val start = arrival - 20 * 60_000L
        fun resolve(n: Int, delay: Long) = invoke("resolveSampleTimeMs",
            reading(n).copy(monitorTimeMs = 0L), true, arrival + delay)
        resolve(20, 0L)
        resolve(2_000, 60_000L)
        assertEquals(2_000, get("pendingConfirmedDataNo"))
        resolve(21, 60_000L)
        assertEquals(21, get("pendingConfirmedDataNo"))
        assertEquals(0L, (get("materials") as OttaiRegistry.DeviceMaterials).activeTimeMs)
        resolve(21, 68_000L) // replay cannot confirm the replacement candidate
        assertEquals(0L, (get("materials") as OttaiRegistry.DeviceMaterials).activeTimeMs)
        resolve(22, 120_000L)
        assertEquals(start, (get("materials") as OttaiRegistry.DeviceMaterials).activeTimeMs)
        assertEquals(start, OttaiRegistry.loadMaterials(RuntimeEnvironment.getApplication(), sensor).activeTimeMs)
    }

    @Test
    fun sameCounterCannotReplaceOrConfirmACandidateAfterALongDelay() {
        set("materials", (get("materials") as OttaiRegistry.DeviceMaterials).copy(activeTimeMs = 0L))
        val start = System.currentTimeMillis() - 20 * 60_000L
        invoke("offerConfirmedActiveTime", start, 20)
        invoke("offerConfirmedActiveTime", start + 5 * 60_000L, 20)
        assertEquals(start, get("pendingConfirmedStartMs"))
        assertEquals(0L, (get("materials") as OttaiRegistry.DeviceMaterials).activeTimeMs)
    }

    private fun emittedLong(reading: Any, name: String): Long =
        reading.javaClass.getDeclaredField(name).apply { isAccessible = true }.getLong(reading)
    private fun emittedBoolean(reading: Any, name: String): Boolean =
        reading.javaClass.getDeclaredField(name).apply { isAccessible = true }.getBoolean(reading)

    @Test
    fun repeatedCounterCappedByALateAnchorKeepsItsTimestampAndPublicationClaim() {
        val arrival = System.currentTimeMillis()
        val start = arrival - 101 * 60_000L
        set("materials", (get("materials") as OttaiRegistry.DeviceMaterials).copy(activeTimeMs = start))
        val lateSeedArrival = arrival - 60_000L + 20_000L
        invoke("seedStreamTimeAnchor", 100, lateSeedArrival, "live", true, lateSeedArrival)
        val r = reading(101)

        assertEquals(Triple(arrival, true, true), liveEmission(r, arrival))
        // Both while the anchor is ahead, and after arrival has overtaken it, this is one sample.
        for (delay in listOf(8_000L, 25_000L, 60_000L, 181_000L)) {
            assertEquals(Triple(arrival, false, false), liveEmission(r, arrival + delay))
            assertEquals(arrival, manager.getCurrentSnapshot(Long.MAX_VALUE)?.timeMillis)
        }
        assertEquals(start + 20_000L, get("streamStartTimeMs"))
        assertEquals(Triple(arrival + 240_000L, true, true), liveEmission(reading(105), arrival + 240_000L))
    }

    @Test
    fun rejectedCappedReadingDoesNotPinItsTimestamp() {
        val arrival = System.currentTimeMillis()
        val start = arrival - 5 * 60_000L
        set("streamStartTimeMs", start + 20_000L)
        set("streamStartReliable", true)
        // Capped at its arrival, then refused for warmup.
        val r = reading(5)
        assertNull(invoke("emitReading", r, true, arrival, listOf(r), 0, false))
        assertEquals(arrival + 8_000L, invoke("resolveSampleTimeMs", r, true, arrival + 8_000L))
    }

    @Test
    fun agreeingLowerCounterAndRepeatedCounterCannotCorroborateOrRearmActivation() {
        set("materials", (get("materials") as OttaiRegistry.DeviceMaterials).copy(activeTimeMs = 0L))
        val start = System.currentTimeMillis() - 23 * 60_000L
        invoke("offerConfirmedActiveTime", start, 23)
        invoke("offerConfirmedActiveTime", start + 60_000L, 22)
        // Even a much later replay of the same counter is not a different activation candidate.
        invoke("offerConfirmedActiveTime", start + 180_000L, 23)
        assertEquals(start, get("pendingConfirmedStartMs"))
        assertEquals(23, get("pendingConfirmedDataNo"))
        assertEquals(0L, (get("materials") as OttaiRegistry.DeviceMaterials).activeTimeMs)
        invoke("offerConfirmedActiveTime", start, 24)
        assertEquals(start, (get("materials") as OttaiRegistry.DeviceMaterials).activeTimeMs)
    }

    private fun streaming() {
        set("phase", enumValue("Phase", "STREAMING"))
        set("sessionKeyHex", "00".repeat(16))
        set("commandStatus", 3)
        SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }
            .set(manager, Shadow.newInstanceOf(BluetoothGatt::class.java))
    }

    @Suppress("UNCHECKED_CAST")
    private fun holes() = get("historyHoles") as MutableList<OttaiBleManager.HistoryHole>

    private fun inFlight(start: Int, end: Int) = OttaiBleManager.HistoryWindowProgress(start, end).also { set("historyWindow", it) }

    @Test
    fun aWindowClosedByOneCallerIsNotChargedAgainByTheOther() {
        // A response completes [100,130) and the watchdog gives up on it: whichever settles
        // second must find the window gone, not settle a blank copy as missing.
        val window = inFlight(100, 130).apply { mark((100 until 130).toList(), OttaiBleManager.RECORD_SETTLED) }
        holes() += OttaiBleManager.HistoryHole(100, 130, 0)

        val first = invoke("settleHistoryWindow", window) as OttaiBleManager.HistoryWindowRuns
        assertEquals(listOf(OttaiBleManager.MissingRange(100, 130)), first.settled)
        assertTrue(holes().isEmpty())
        assertNull(get("historyWindow"))

        assertNull("second settlement is a no-op", invoke("settleHistoryWindow", window))
        assertTrue("completed records are not put back on the ledger", holes().isEmpty())
    }

    @Test
    fun aWatchdogRunQueuedBeforeTheWindowWasReArmedLeavesItAlone() {
        streaming()
        val window = inFlight(100, 130)
        window.watchdogDueAtMs = android.os.SystemClock.uptimeMillis() + 60_000L // a frame re-armed it

        invoke("checkHistoryWatchdog")
        assertEquals(0, window.retries)
        assertTrue(OttaiRecoveryGatt.requests.isEmpty())
        assertSame(window, get("historyWindow"))

        window.watchdogDueAtMs = 0L // now genuinely overdue
        invoke("checkHistoryWatchdog")
        assertEquals(1, window.retries)
        assertEquals(listOf(100 to 30), OttaiRecoveryGatt.requests)
        assertSame("the retry keeps the window and what it received", window, get("historyWindow"))
    }

    @Test
    fun aWatchdogAfterTheWindowClosedNeitherRetriesNorResurrectsIt() {
        streaming()
        val window = inFlight(100, 130).apply { mark((100 until 130).toList(), OttaiBleManager.RECORD_SETTLED) }
        invoke("settleHistoryWindow", window) // the response completed it

        invoke("checkHistoryWatchdog") // the run that was already queued
        assertTrue(OttaiRecoveryGatt.requests.isEmpty())
        assertNull(get("historyWindow"))
    }

    @Test
    fun aChunkRunQueuedBeforeTheLiveRestartDoesNotReplaceTheNewWindow() {
        streaming()
        val window = inFlight(500, 520) // the chain the live path just started
        set("pendingHistoryReason", "room-backfill")
        set("pendingHistoryNextStart", 520)
        set("pendingHistoryEndExclusive", 800)

        assertEquals(false, invoke("requestPendingHistoryChunk"))
        assertTrue(OttaiRecoveryGatt.requests.isEmpty())
        assertSame(window, get("historyWindow"))
    }

    @Test
    fun unjudgedHistoryWaitsForALiveReadingWithoutSpendingAttempts() {
        streaming()
        holes() += OttaiBleManager.HistoryHole(100, 130, 0)
        set("materials", (get("materials") as OttaiRegistry.DeviceMaterials).copy(method = ""))
        val window = inFlight(100, 130).apply { mark((100 until 130).toList(), OttaiBleManager.RECORD_DEFERRED) }

        invoke("settleHistoryWindow", window)
        assertEquals(listOf(OttaiBleManager.HistoryHole(100, 130, 0)), holes())

        invoke("retryNextHistoryHole")
        assertTrue("nothing is fetched that could only be deferred again", OttaiRecoveryGatt.requests.isEmpty())
        assertTrue(get("holeRetryAwaitsJudgement") as Boolean)

        set("materials", (get("materials") as OttaiRegistry.DeviceMaterials).copy(method = "x"))
        invoke("resumeDeferredHoleRetry") // a live reading was accepted
        assertFalse(get("holeRetryAwaitsJudgement") as Boolean)
        invoke("retryNextHistoryHole")
        assertEquals(listOf(100 to 30), OttaiRecoveryGatt.requests)
    }

    @Test
    fun historyWaitsWithoutSpendingAttemptsWhileAClockStepAnchorIsOnProbation() {
        streaming()
        holes() += OttaiBleManager.HistoryHole(100, 130, 0)
        // A clock step moved the anchor with a seed's lag; no notify has checked it yet.
        set("laggedStepNotifiesLeft", 2)
        val window = inFlight(100, 130).apply { mark((100 until 130).toList(), OttaiBleManager.RECORD_DEFERRED) }

        invoke("settleHistoryWindow", window)
        assertEquals(listOf(OttaiBleManager.HistoryHole(100, 130, 0)), holes())
        invoke("retryNextHistoryHole")
        assertTrue(OttaiRecoveryGatt.requests.isEmpty())
        assertTrue(get("holeRetryAwaitsJudgement") as Boolean)

        set("laggedStepNotifiesLeft", 0)
        invoke("resumeDeferredHoleRetry")
        invoke("retryNextHistoryHole")
        assertEquals(listOf(100 to 30), OttaiRecoveryGatt.requests)
    }

    @Test
    fun anEndedSensorDatesTheHistoryAClockStepProbationHeld() {
        streaming()
        set("commandStatus", 4)
        set("lastDataNo", 140)
        holes() += OttaiBleManager.HistoryHole(100, 130, 0)
        set("laggedStepNotifiesLeft", 2)
        set("holeRetryAwaitsJudgement", true)
        // No live frame will come to end the probation; the final backfill dates as the anchor stands.
        invoke("runEndedHistoryBackfill")
        assertFalse(invoke("historyAwaitsArrivalCheck") as Boolean)
        assertFalse(get("holeRetryAwaitsJudgement") as Boolean)
    }

    @Test
    fun aDeferralTheDriverCouldHaveJudgedStillSpendsAnAttempt() {
        // Method and activation start are both known, so nothing excuses these records: the
        // attempt cap must still bound how often they are asked for.
        val window = inFlight(100, 130).apply { mark((100 until 130).toList(), OttaiBleManager.RECORD_DEFERRED) }
        invoke("settleHistoryWindow", window)
        assertEquals(listOf(OttaiBleManager.HistoryHole(100, 130, 1)), holes())
    }

    private fun storeHistory(vararg dataNos: Int): Any? {
        set("streamStartTimeMs", oldStart)
        val batch = dataNos.map(::reading)
        val emitted = batch.mapIndexed { i, r -> invoke("emitReading", r, false, r.monitorTimeMs, batch, i, false)!! }
        return invoke("storeDecodedReadings", emitted, false)
    }

    @Test
    fun historyTheStoreGaveUpOnGoesBackOnTheLedger() {
        assertEquals(true, storeHistory(100, 101, 102, 110))
        assertEquals(1, submitted.size)
        assertTrue("queued is not lost", holes().isEmpty())

        writeListener!!.onHistoryWriteSettled(HistoryWriteOutcome.FAILED)
        assertEquals(
            listOf(OttaiBleManager.HistoryHole(100, 103, 1), OttaiBleManager.HistoryHole(110, 111, 1)),
            holes(),
        )
    }

    @Test
    fun storedOrSkippedHistoryStaysOffTheLedger() {
        storeHistory(100, 101)
        writeListener!!.onHistoryWriteSettled(HistoryWriteOutcome.PERSISTED)
        writeListener!!.onHistoryWriteSettled(HistoryWriteOutcome.SKIPPED)
        assertTrue(holes().isEmpty())
    }

    private fun finishFrame(window: OttaiBleManager.HistoryWindowProgress?, vararg dataNos: Int) {
        set("streamStartTimeMs", oldStart)
        val batch = dataNos.map(::reading)
        val emitted = batch.mapIndexed { i, r -> invoke("emitReading", r, false, r.monitorTimeMs, batch, i, false)!! }
        val states = OttaiBleManager::class.java.declaredClasses.single { it.simpleName == "HistoryFrameStates" }
            .declaredConstructors.first { it.parameterCount == 3 }.apply { isAccessible = true }
            .newInstance(window, dataNos.toList(), dataNos.toList())
        invoke("finishHistoryFrame", emitted, states, System.currentTimeMillis())
    }

    @Test
    fun aWindowClosesOverTheRecordsTheStoreTook() {
        holes() += OttaiBleManager.HistoryHole(100, 102, 0)
        finishFrame(inFlight(100, 102), 100, 101)
        assertNull(get("historyWindow"))
        assertTrue(holes().isEmpty())
    }

    @Test
    fun aWindowDoesNotCloseOverRecordsTheStoreRefused() {
        submission = HistoryWriteOutcome.FAILED
        holes() += OttaiBleManager.HistoryHole(100, 102, 0)
        finishFrame(inFlight(100, 102), 100, 101)
        assertNull(get("historyWindow"))
        assertEquals(listOf(OttaiBleManager.HistoryHole(100, 102, 1)), holes())
    }

    @Test
    fun aFrameOfAReplacedRequestIsStoredButLeavesTheNewRequestAlone() {
        val old = inFlight(100, 102)
        // The live path restarts the chain over an overlapping range before the frame is settled.
        val current = inFlight(95, 102)
        holes() += OttaiBleManager.HistoryHole(95, 102, 0)

        finishFrame(old, 100, 101)

        assertEquals(listOf(2), submitted.map { it.size })
        assertSame(current, get("historyWindow"))
        assertEquals(-1, current.bestDataNo)
        assertTrue(current.states.all { it == 0.toByte() })
        assertEquals(listOf(OttaiBleManager.HistoryHole(95, 102, 0)), holes())
    }

    @Test
    fun aFrameThatAnsweredNoRequestLeavesALaterOneAlone() {
        val current = inFlight(95, 102)
        finishFrame(null, 100, 101)
        assertSame(current, get("historyWindow"))
        assertEquals(-1, current.bestDataNo)
    }

    @Test
    fun aFrameStillQueuedWhenTheSensorIsStoppedStoresNothing() {
        val window = inFlight(100, 102)
        SuperGattCallback::class.java.getDeclaredField("stop").apply { isAccessible = true }.setBoolean(manager, true)
        finishFrame(window, 100, 101)
        assertTrue(submitted.isEmpty())
    }

    private fun liveEmission(r: OttaiReading, arrival: Long): Triple<Long, Boolean, Boolean> {
        val emitted = invoke("emitReading", r, true, arrival, listOf(r), 0, false)!!
        fun field(name: String) = emitted.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(emitted)
        return Triple(field("sampleMs") as Long, field("publishCurrent") as Boolean, field("persist") as Boolean)
    }

    private fun reading(n: Int) = OttaiReading(
        OttaiRecord(n, 0, n * 60, 13_411, 33.8, ByteArray(12)), 7.2,
        oldStart + n * 60_000L, true,
    )

    private fun enumValue(type: String, value: String): Any =
        OttaiBleManager::class.java.declaredClasses.single { it.simpleName == type }.enumConstants!!.single { it.toString() == value }
    // Trailing parameters the caller leaves out (optional callbacks) are passed as null.
    private fun invoke(name: String, vararg args: Any): Any? {
        val method = OttaiBleManager::class.java.declaredMethods.single { it.name == name }.apply { isAccessible = true }
        return method.invoke(manager, *args, *arrayOfNulls<Any>(method.parameterCount - args.size))
    }
    private fun set(name: String, value: Any) = OttaiBleManager::class.java.getDeclaredField(name).apply { isAccessible = true }.set(manager, value)
    private fun get(name: String): Any? = OttaiBleManager::class.java.getDeclaredField(name).apply { isAccessible = true }.get(manager)
}

@Implements(value = BluetoothGatt::class, callThroughByDefault = false)
class OttaiRecoveryGatt {
    @Implementation
    fun getService(uuid: UUID): BluetoothGattService? = if (uuid == OttaiConstants.SERVICE_CGM) {
        BluetoothGattService(uuid, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
            addCharacteristic(BluetoothGattCharacteristic(OttaiConstants.CHAR_HISTORY_REQUEST,
                BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE))
        }
    } else null

    @Implementation
    fun writeCharacteristic(c: BluetoothGattCharacteristic): Boolean {
        val v = c.value
        fun le(i: Int) = (v[i].toInt() and 255) or ((v[i + 1].toInt() and 255) shl 8)
        requests += le(0) to le(2)
        return true
    }

    companion object { val requests = mutableListOf<Pair<Int, Int>>() }
}
