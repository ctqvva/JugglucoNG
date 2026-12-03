package tk.glucodata

import android.app.UiModeManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.res.Configuration
import android.database.Cursor
import android.database.MatrixCursor
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import android.os.OperationCanceledException
import android.speech.tts.TextToSpeech
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowTextToSpeech
import org.robolectric.util.ReflectionHelpers

/**
 * End-to-end Robolectric verification of [VoiceAudioTrigger] + [VoiceReadings] + [Talker]:
 * - Persists Bluetooth & car audio preferences cleanly
 * - Activates automatically when a selected BT audio device or Android Auto car mode connects
 * - Routes periodic speech over media audio and overrides the separation interval and schedule
 * - Allows one-tap session mute via [VoiceReadings.setOn] without mutating manual Speak glucose
 * - Tears down idle Talker and clears session mute on disconnect (never gets stuck ON)
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = SpeechTestApplication::class,
    shadows = [VoiceTriggerTestNatives::class, VoiceTriggerTestEngine::class],
)
class VoiceAudioTriggerTests {

    private lateinit var app: SpeechTestApplication
    private lateinit var audio: AudioManager
    private lateinit var uiMode: UiModeManager
    private var previousApp: Applic? = null

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as SpeechTestApplication
        previousApp = Applic.app
        Applic.app = app
        audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        uiMode = app.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        shadowOf(audio).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)

        VoiceTriggerTestNatives.reset()
        VoiceTriggerTestEngine.reset()
        FakeCarConnectionProvider.reset()
        SuperGattCallback.dotalk = false
        SuperGattCallback.talker?.destruct()
        SuperGattCallback.talker = null
        Talker.nexttime = 0L
        Talker.lastSpokenReadingTimeMs = 0L

        Notify.doTurnFocusoff()
        Notify::class.java.getDeclaredField("audioManager").apply { isAccessible = true }.set(null, audio)
        Notify.makenotification_audio()

        app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().clear().commit()
        VoiceAudioTrigger.resetForTests()
        // Tests that exercise retry scheduling opt into it explicitly.
        VoiceAudioTrigger.carProjectionRetryDelaysMs = longArrayOf()
        shadowOf(audio).setOutputDevices(emptyList())
        uiMode.disableCarMode(0)
    }

    @After
    fun tearDown() {
        if (!::app.isInitialized) return
        try {
            VoiceAudioTrigger.setEnabled(app, false)
            awaitMonitoringWork()
            assertEquals("No provider call may outlive the test", 0, FakeCarConnectionProvider.activeQueries.get())
        } finally {
            VoiceAudioTrigger.resetForTests()
            FakeCarConnectionProvider.reset()
            SuperGattCallback.dotalk = false
            SuperGattCallback.talker?.destruct()
            SuperGattCallback.talker = null
            Notify.doTurnFocusoff()
            shadowOf(Looper.getMainLooper()).idle()
            SensorTraceRing.reset()
            Applic.app = previousApp
        }
    }

    private fun awaitMonitoringWork() {
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Projection queries must finish", VoiceAudioTrigger.awaitCarProjectionIdleForTests())
        // Check all workers: a single scheduler marker can run alongside a bonded-cache refresh.
        withSchedulerHeld { }
    }

    private fun <T> withSchedulerHeld(timeoutMs: Long = 5_000L, action: () -> T): T {
        val scheduler = Applic.scheduler as ScheduledThreadPoolExecutor
        val entered = CountDownLatch(scheduler.corePoolSize)
        val release = CountDownLatch(1)
        val markers = List(scheduler.corePoolSize) {
            scheduler.submit {
                entered.countDown()
                release.await()
            }
        }
        try {
            assertTrue("All application scheduler workers must reach the barrier", entered.await(timeoutMs, TimeUnit.MILLISECONDS))
            return action()
        } finally {
            release.countDown()
            markers.forEach { it.get(5, TimeUnit.SECONDS) }
        }
    }

    private fun awaitWorkerExit(worker: Thread, executorField: String) {
        val pool = ReflectionHelpers.getStaticField<ThreadPoolExecutor>(VoiceAudioTrigger::class.java, executorField)
        val keepAlive = pool.getKeepAliveTime(TimeUnit.NANOSECONDS)
        // These pools have zero core threads. Retire this worker as soon as its current task returns.
        pool.setKeepAliveTime(0, TimeUnit.NANOSECONDS)
        try {
            worker.join(2_000L)
            assertFalse("${worker.name} must finish its in-flight task", worker.isAlive)
        } finally {
            pool.setKeepAliveTime(keepAlive, TimeUnit.NANOSECONDS)
        }
    }

    private fun fakeBtDevice(
        address: String,
        name: String,
        type: Int = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
    ): AudioDeviceInfo {
        val info = AudioDeviceInfoBuilder.newBuilder()
            .setType(type)
            .build()
        val portField = AudioDeviceInfo::class.java.getDeclaredField("mPort").apply { isAccessible = true }
        val port = portField.get(info)!!
        port.javaClass.getDeclaredField("mAddress").apply { isAccessible = true }.set(port, address)
        var cls: Class<*>? = port.javaClass
        while (cls != null) {
            try {
                cls.getDeclaredField("mName").apply { isAccessible = true }.set(port, name)
                break
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        return info
    }

    @Test
    fun selectedBluetoothDevice_activatesSpeechOnMediaStreamWithCustomIntervalAndBypassesSchedule() {
        // Manual voice is OFF, notification stream is NOTIFICATION, and SpeakSchedule is closed.
        VoiceTriggerTestNatives.voiceActiveVal = false
        VoiceTriggerTestNatives.soundTypeVal = AudioAttributes.USAGE_NOTIFICATION
        Notify.makenotification_audio()
        SpeakSchedule.setEnabled(app, true)
        SpeakSchedule.setStartMinutes(app, 0)
        SpeakSchedule.setEndMinutes(app, 1) // almost always outside schedule

        val carMac = "AA:BB:CC:DD:EE:FF"
        VoiceAudioTrigger.toggleSavedDevice(
            app,
            VoiceAudioPolicy.SavedDevice(
                id = "mac:$carMac",
                address = carMac,
                name = "Mazda Connect",
                isCar = true,
            ),
        )
        VoiceAudioTrigger.setIntervalSeconds(app, 300)
        VoiceAudioTrigger.setUseMediaStream(app, true)
        VoiceAudioTrigger.setSpeakAlarms(app, true)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)

        assertFalse(VoiceAudioTrigger.isAutoReadingSpeechActive(app))
        assertFalse(VoiceAudioTrigger.isAlarmSpeechEnabled(app))
        assertNull(SuperGattCallback.talker)

        // Car stereo connects over Bluetooth A2DP.
        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice(carMac, "Mazda Connect")))
        VoiceAudioTrigger.refreshState(app)

        assertTrue(VoiceAudioTrigger.isAutoReadingSpeechActive(app))
        assertTrue(VoiceAudioTrigger.isAlarmSpeechEnabled(app))
        assertTrue(VoiceAudioTrigger.useMediaStreamNow(app))
        assertEquals(300, VoiceAudioTrigger.effectiveIntervalSeconds(app, 60))
        assertNotNull("Talker should warm up automatically on connect", SuperGattCallback.talker)

        val status = VoiceReadings.status(app)
        assertTrue(status.on)
        assertTrue(status.autoAudioActive)
        assertEquals("Mazda Connect", status.autoAudioDeviceName)
        assertTrue(status.autoAudioViaCar)
        assertEquals(300, status.intervalSeconds)
        assertNull("Schedule hold must not apply while car audio triggers voice", status.resumesAtMinutes)

        // Periodic speech routes over USAGE_MEDIA even though default stream is USAGE_NOTIFICATION,
        // and restores USAGE_NOTIFICATION afterwards.
        val talker = SuperGattCallback.talker!!
        talker.engineReady = true
        Talker.nexttime = 0L
        talker.selspeak("5.8, stable")
        assertEquals(AudioAttributes.USAGE_MEDIA, VoiceTriggerTestEngine.attributesAtSpeak!!.usage)
        assertEquals(AudioAttributes.USAGE_NOTIFICATION, VoiceTriggerTestEngine.currentAttributes!!.usage)
        assertEquals("5.8, stable", shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).lastSpokenText)

        // Leaving the car immediately stops auto speech and cleans up idle Talker.
        shadowOf(audio).setOutputDevices(emptyList())
        VoiceAudioTrigger.refreshState(app)

        assertFalse(VoiceAudioTrigger.isAutoReadingSpeechActive(app))
        assertFalse(VoiceAudioTrigger.isAlarmSpeechEnabled(app))
        assertFalse(VoiceReadings.isActive(app))
        assertNull("Idle Talker should shut down when car disconnects", SuperGattCallback.talker)
    }

    @Test
    fun dashboardOrNotificationTurnOff_mutesOnlyCurrentSessionWithoutChangingManualOrSavedSetting() {
        val carMac = "11:22:33:44:55:66"
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.ANY_BLUETOOTH_AUDIO)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)

        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice(carMac, "BMW 530i")))
        VoiceAudioTrigger.refreshState(app)
        assertTrue(VoiceReadings.isActive(app))

        // User taps "Turn off voice" on dashboard pill or notification.
        VoiceReadings.setOn(app, false)
        assertTrue(VoiceAudioTrigger.isSessionMuted())
        assertFalse(VoiceReadings.isActive(app))
        assertFalse("Manual Speak glucose must stay off", VoiceReadings.isOn())
        assertTrue("Bluetooth auto-speak preference must stay enabled", VoiceAudioTrigger.isEnabled(app))

        // Tapping "Turn on voice" resumes the session without enabling manual Speak glucose permanently.
        VoiceReadings.setOn(app, true)
        assertFalse(VoiceAudioTrigger.isSessionMuted())
        assertTrue(VoiceReadings.isActive(app))
        assertFalse(VoiceReadings.isOn())

        // Mute again, then disconnect and reconnect after the dropout cooldown -> next drive starts unmuted.
        VoiceReadings.setOn(app, false)
        assertTrue(VoiceAudioTrigger.isSessionMuted())
        shadowOf(audio).setOutputDevices(emptyList())
        VoiceAudioTrigger.refreshState(app)
        assertFalse(VoiceAudioTrigger.isSessionMuted())
        VoiceAudioTrigger.lastPausedDisconnectedAtMs = System.currentTimeMillis() - VoiceAudioPolicy.CONNECT_ANNOUNCE_COOLDOWN_MS - 1_000L

        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice(carMac, "BMW 530i")))
        VoiceAudioTrigger.refreshState(app)
        assertTrue("New connection after cooldown should automatically resume unmuted", VoiceReadings.isActive(app))
    }

    @Test
    fun androidAutoCarMode_triggersEvenWithoutMatchingBluetoothDevice() {
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        VoiceAudioTrigger.setIncludeCarMode(app, true)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)

        assertFalse(VoiceAudioTrigger.isAutoReadingSpeechActive(app))

        uiMode.enableCarMode(0)
        assertEquals(Configuration.UI_MODE_TYPE_CAR, uiMode.currentModeType)
        VoiceAudioTrigger.refreshState(app)

        assertTrue(VoiceAudioTrigger.isAutoReadingSpeechActive(app))
        val match = VoiceAudioTrigger.currentMatch(app)
        assertTrue(match.viaCarMode)
        assertEquals("car_mode", match.triggerKey)

        uiMode.disableCarMode(0)
        VoiceAudioTrigger.refreshState(app)
        assertFalse(VoiceAudioTrigger.isAutoReadingSpeechActive(app))
    }

    @Test
    fun disconnectingLongCarInterval_clampsNextTimeBackToDefaultInterval() {
        VoiceTriggerTestNatives.voiceActiveVal = true
        VoiceTriggerTestNatives.voiceSeparationVal = 60
        Talker.getvalues()
        SuperGattCallback.dotalk = true

        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.ANY_BLUETOOTH_AUDIO)
        VoiceAudioTrigger.setIntervalSeconds(app, 1800) // 30 min in car
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)

        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice("AA:BB:CC:DD:EE:FF", "My Car")))
        VoiceAudioTrigger.refreshState(app)

        val talker = SuperGattCallback.talker!!
        talker.engineReady = true
        Talker.nexttime = 0L
        val beforeSpeak = System.currentTimeMillis()
        talker.selspeak("6.2, stable")
        assertTrue("Car interval should schedule ~30 min ahead", Talker.nexttime >= beforeSpeak + 1_700_000L)

        // Leave car -> nexttime must clamp back to default 60s instead of silencing manual speech for 30 min.
        shadowOf(audio).setOutputDevices(emptyList())
        val beforeDisconnect = System.currentTimeMillis()
        VoiceAudioTrigger.refreshState(app)
        assertTrue(
            "After leaving car, nexttime should clamp to <= now + default interval",
            Talker.nexttime <= beforeDisconnect + 70_000L,
        )
    }

    @Test
    fun pausingDuringCarSession_preservesManualSpeakGlucoseAcrossResumeAndDisconnect() {
        VoiceTriggerTestNatives.voiceActiveVal = true
        SuperGattCallback.dotalk = true
        val carMac = "AA:BB:CC:DD:EE:11"
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.ANY_BLUETOOTH_AUDIO)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)

        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice(carMac, "Family Car")))
        VoiceAudioTrigger.refreshState(app)
        assertTrue(VoiceReadings.isActive(app))

        // Pause during drive -> readings stop, but manual Speak glucose stays persisted as true.
        VoiceReadings.setOn(app, false)
        assertTrue(VoiceAudioTrigger.isSessionPaused(app))
        assertFalse(VoiceReadings.isActive(app))
        assertTrue("Manual Speak glucose must not be overwritten on session pause", VoiceReadings.isOn())

        val talker = SuperGattCallback.talker ?: Talker(app).also { SuperGattCallback.talker = it }
        talker.engineReady = true
        Talker.nexttime = 0L
        talker.selspeak("6.4, stable")
        assertNull("Paused session must not speak readings", VoiceTriggerTestEngine.attributesAtSpeak)

        // Resume -> active again.
        VoiceReadings.setOn(app, true)
        assertFalse(VoiceAudioTrigger.isSessionPaused(app))
        assertTrue(VoiceReadings.isActive(app))

        // Pause again, then disconnect -> manual Speak glucose resumes automatically outside the car.
        VoiceReadings.setOn(app, false)
        assertFalse(VoiceReadings.isActive(app))
        shadowOf(audio).setOutputDevices(emptyList())
        VoiceAudioTrigger.refreshState(app)
        assertFalse(VoiceAudioTrigger.isSessionPaused(app))
        assertTrue("Manual Speak glucose must remain on after leaving the car", VoiceReadings.isOn())
        assertTrue(VoiceReadings.isActive(app))
    }

    @Test
    fun speakConnectAnnouncement_doesNotSpeakWhenSessionWasPausedOrDisconnected() {
        val carMac = "AA:BB:CC:DD:EE:22"
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.ANY_BLUETOOTH_AUDIO)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)

        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice(carMac, "Work Van")))
        VoiceAudioTrigger.refreshState(app)
        val talker = SuperGattCallback.talker!!
        talker.engineReady = true

        VoiceAudioTrigger.setSessionMuted(app, true)
        assertFalse(
            "Paused session must not emit a connect announcement",
            talker.speakConnectAnnouncement("5.9, stable", true, false),
        )
        assertNull(VoiceTriggerTestEngine.attributesAtSpeak)
    }

    @Test
    fun switchingFromPausedHeadphonesToSelectedCar_clearsSessionPause() {
        val budsMac = "11:22:33:44:55:01"
        val carMac = "AA:BB:CC:DD:EE:99"
        VoiceAudioTrigger.toggleSavedDevice(
            app,
            VoiceAudioPolicy.SavedDevice("mac:$budsMac", budsMac, "Pixel Buds", isCar = false),
        )
        VoiceAudioTrigger.toggleSavedDevice(
            app,
            VoiceAudioPolicy.SavedDevice("mac:$carMac", carMac, "Mazda Connect", isCar = true),
        )
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)

        // Connect earbuds and pause speech.
        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice(budsMac, "Pixel Buds")))
        VoiceAudioTrigger.refreshState(app)
        assertTrue(VoiceReadings.isActive(app))
        VoiceReadings.setOn(app, false)
        assertTrue(VoiceAudioTrigger.isSessionPaused(app))
        assertFalse(VoiceReadings.isActive(app))

        // Switch to car (while earbuds briefly overlap, then disconnect): car must NOT inherit earbuds' pause.
        shadowOf(audio).setOutputDevices(
            listOf(fakeBtDevice(budsMac, "Pixel Buds"), fakeBtDevice(carMac, "Mazda Connect"))
        )
        VoiceAudioTrigger.refreshState(app)
        assertFalse("Switching to a different matched device must clear prior session pause", VoiceAudioTrigger.isSessionPaused(app))
        assertTrue(VoiceReadings.isActive(app))
        assertEquals("Mazda Connect", VoiceAudioTrigger.currentMatch(app).displayLabel)
    }

    @Test
    fun androidAutoProjectionProvider_updatesAsyncAndNeverQueriesOnReadingPath() {
        FakeCarConnectionProvider.queryCount.set(0)
        FakeCarConnectionProvider.state = VoiceAudioTrigger.CONNECTION_TYPE_PROJECTION
        Robolectric.buildContentProvider(FakeCarConnectionProvider::class.java)
            .create(VoiceAudioTrigger.CAR_CONNECTION_AUTHORITY)

        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        VoiceAudioTrigger.setIncludeCarMode(app, true)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)

        // Confirm UiModeManager is NOT in car mode (Android 12+ behavior).
        assertFalse(uiMode.currentModeType == Configuration.UI_MODE_TYPE_CAR)

        // Wait for startup's async projection refresh to settle, then verify activation.
        assertTrue(VoiceAudioTrigger.awaitCarProjectionIdleForTests())
        assertTrue("Android Auto CarConnection projection must activate voice", VoiceAudioTrigger.isAutoReadingSpeechActive(app))
        assertEquals("car_mode", VoiceAudioTrigger.currentMatch(app).triggerKey)

        // Critical: the live glucose reading path (off the main thread) must NEVER perform a
        // synchronous contentResolver.query() against the external Android Auto provider.
        val queriesBeforeReading = FakeCarConnectionProvider.queryCount.get()
        val reading = FutureTask { VoiceAudioTrigger.refreshAndCheckReadingSpeech(app) }
        Thread(reading).start()
        assertTrue(reading.get(5, TimeUnit.SECONDS))
        assertEquals(
            "Glucose reading path must read cached projection state without synchronous IPC",
            queriesBeforeReading,
            FakeCarConnectionProvider.queryCount.get(),
        )

        // Disconnect projection via async projection refresh -> deactivates cleanly.
        FakeCarConnectionProvider.state = VoiceAudioTrigger.CONNECTION_TYPE_NOT_CONNECTED
        VoiceAudioTrigger.refreshCarProjectionAsync(app)
        assertTrue(VoiceAudioTrigger.awaitCarProjectionIdleForTests())
        assertFalse(VoiceAudioTrigger.isAutoReadingSpeechActive(app))
    }

    @Test
    fun everyReadingCarInterval_doesNotSkipFastConsecutiveReadings() {
        VoiceTriggerTestNatives.voiceSeparationVal = 300
        Talker.getvalues()

        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.ANY_BLUETOOTH_AUDIO)
        VoiceAudioTrigger.setIntervalSeconds(app, VoiceAudioPolicy.INTERVAL_EVERY_READING)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)

        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice("AA:BB:CC:DD:EE:44", "Fast Car")))
        VoiceAudioTrigger.refreshState(app)
        assertEquals(0L, VoiceAudioTrigger.effectiveIntervalMs(app, 300_000L))

        val talker = SuperGattCallback.talker!!
        talker.engineReady = true
        Talker.nexttime = 0L
        VoiceTriggerTestEngine.speakCount = 0

        talker.selspeak("6.1, stable", 1_000L)
        val afterFirst = System.currentTimeMillis()
        assertEquals(1, VoiceTriggerTestEngine.speakCount)
        assertTrue(
            "Every reading preset must not advance nexttime ahead into the future",
            Talker.nexttime <= afterFirst,
        )
        // Duplicate delivery of the exact same reading timestamp must NOT speak twice.
        // Simulate crossing Talker's strict wall-clock gate, even within the same JVM clock tick.
        Talker.nexttime = afterFirst - 1L
        talker.selspeak("6.1, stable", 1_000L)
        assertEquals("Same reading timestamp must be deduplicated in Every reading mode", 1, VoiceTriggerTestEngine.speakCount)

        // Newer reading arriving right after must speak immediately (no 60s throttle).
        talker.selspeak("6.2, stable", 2_000L)
        assertEquals("Every reading preset must speak consecutive readings without 60s skipping", 2, VoiceTriggerTestEngine.speakCount)
    }

    @Test
    fun scoOnlyWatchOrHandsfreeDevice_neverTriggersSpeech() {
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.ANY_BLUETOOTH_AUDIO)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)

        // Galaxy Watch connected over SCO (call audio only, no A2DP media route).
        shadowOf(audio).setOutputDevices(
            listOf(fakeBtDevice("AA:BB:CC:DD:EE:55", "Galaxy Watch6", AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        )
        VoiceAudioTrigger.refreshState(app)
        assertFalse("SCO-only smartwatch must NOT activate voice readings", VoiceAudioTrigger.isAutoReadingSpeechActive(app))
        assertFalse("SCO-only smartwatch must NOT trigger media routing", VoiceAudioTrigger.useMediaStreamNow(app))
    }

    @Test
    fun briefBluetoothDropout_preservesUserSessionPause() {
        val carMac = "AA:BB:CC:DD:EE:77"
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.ANY_BLUETOOTH_AUDIO)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)

        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice(carMac, "My Car")))
        VoiceAudioTrigger.refreshState(app)
        assertTrue(VoiceReadings.isActive(app))

        // User pauses voice for this drive.
        VoiceReadings.setOn(app, false)
        assertTrue(VoiceAudioTrigger.isSessionPaused(app))

        // Brief 50ms dropout and reconnect of the exact same device.
        shadowOf(audio).setOutputDevices(emptyList())
        VoiceAudioTrigger.refreshState(app)
        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice(carMac, "My Car")))
        VoiceAudioTrigger.refreshState(app)

        assertTrue("Short dropout of the same device must keep user's pause intact", VoiceAudioTrigger.isSessionPaused(app))
        assertFalse(VoiceReadings.isActive(app))
    }

    @Test
    fun staleAndroidAutoProjection_recoversViaThrottledAsyncRefreshOnReadingPath() {
        FakeCarConnectionProvider.queryCount.set(0)
        FakeCarConnectionProvider.state = VoiceAudioTrigger.CONNECTION_TYPE_PROJECTION
        Robolectric.buildContentProvider(FakeCarConnectionProvider::class.java)
            .create(VoiceAudioTrigger.CAR_CONNECTION_AUTHORITY)

        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        VoiceAudioTrigger.setIncludeCarMode(app, true)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)

        assertTrue(VoiceAudioTrigger.awaitCarProjectionIdleForTests())
        VoiceAudioTrigger.refreshCarProjectionNow(app)
        assertTrue(VoiceAudioTrigger.isAutoReadingSpeechActive(app))

        // Android Auto crashes without sending CAR_CONNECTION_UPDATED; provider now reports disconnected.
        FakeCarConnectionProvider.state = VoiceAudioTrigger.CONNECTION_TYPE_NOT_CONNECTED
        // Pretend >30s elapsed since last projection check so the reading path queues an async recheck.
        VoiceAudioTrigger.lastCarProjectionCheckMs = System.currentTimeMillis() - 60_000L
        VoiceAudioTrigger.refreshAndCheckReadingSpeech(app)

        assertTrue(VoiceAudioTrigger.awaitCarProjectionIdleForTests())
        assertFalse(
            "Throttled async projection refresh must recover when Android Auto disconnect broadcast was missed",
            VoiceAudioTrigger.isAutoReadingSpeechActive(app),
        )
    }

    @Test
    fun nonCarHeadphones_respectSpeakScheduleWhileCarBypassesIt() {
        // Set a schedule that is definitely closed right now (1-minute window 12 hours away).
        val nowCal = java.util.Calendar.getInstance()
        val nowMins = nowCal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + nowCal.get(java.util.Calendar.MINUTE)
        val farStart = (nowMins + 720) % 1440
        val farEnd = (farStart + 1) % 1440
        SpeakSchedule.setStartMinutes(app, farStart)
        SpeakSchedule.setEndMinutes(app, farEnd)
        SpeakSchedule.setEnabled(app, true)
        assertFalse(SpeakSchedule.isWithinSchedule(app))

        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.ANY_BLUETOOTH_AUDIO)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)

        // Ordinary headphones (Audio-Technica — must NOT be misclassified as a car!) respect schedule.
        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice("11:22:33:44:55:99", "Audio-Technica")))
        VoiceAudioTrigger.refreshState(app)
        assertFalse("Headphones must not bypass Speak schedule", VoiceAudioTrigger.isAutoReadingSpeechActive(app))

        // Actual car ("Audi MMI") bypasses Speak schedule while driving.
        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice("AA:BB:CC:DD:EE:88", "Audi MMI")))
        VoiceAudioTrigger.refreshState(app)
        assertTrue("Car audio should bypass Speak schedule while driving", VoiceAudioTrigger.isAutoReadingSpeechActive(app))
    }

    @Test
    fun speakTwice_queuesTwoReadingPassesOverCarAudio() {
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.ANY_BLUETOOTH_AUDIO)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)
        Talker.setSpeakTwice(app, true)

        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice("AA:BB:CC:DD:EE:66", "My Car")))
        VoiceAudioTrigger.refreshState(app)

        val talker = SuperGattCallback.talker!!
        talker.engineReady = true
        Talker.nexttime = 0L
        VoiceTriggerTestEngine.speakCount = 0

        talker.selspeak("6.4, stable", 5_000L)
        assertEquals("Speak twice must queue two spoken passes for one reading", 2, VoiceTriggerTestEngine.speakCount)
    }

    @Test
    fun dualModeBudsConnectedViaA2dpAndBleHeadset_listOnlyOnce() {
        shadowOf(audio).setOutputDevices(
            listOf(
                fakeBtDevice("AA:BB:CC:11:22:01", "Steven's Buds", AudioDeviceInfo.TYPE_BLUETOOTH_A2DP),
                fakeBtDevice("44:55:66:77:88:02", "Steven's Buds", AudioDeviceInfo.TYPE_BLE_HEADSET),
            )
        )
        val result = VoiceAudioTrigger.listSelectableDevices(app, includeAllPaired = false)
        assertEquals("Dual-mode Classic + LE Audio Buds must appear once in Connected now", 1, result.connected.size)
        assertEquals("Steven's Buds", result.connected[0].name)
        assertEquals(listOf("44:55:66:77:88:02"), result.connected[0].alternateAddresses)
    }

    @Test
    fun disconnectedProjectionCache_recoversViaThrottledAsyncRefreshOnReadingPath() {
        FakeCarConnectionProvider.queryCount.set(0)
        FakeCarConnectionProvider.state = VoiceAudioTrigger.CONNECTION_TYPE_NOT_CONNECTED
        Robolectric.buildContentProvider(FakeCarConnectionProvider::class.java)
            .create(VoiceAudioTrigger.CAR_CONNECTION_AUTHORITY)

        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        VoiceAudioTrigger.setIncludeCarMode(app, true)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)

        assertTrue(VoiceAudioTrigger.awaitCarProjectionIdleForTests())
        assertFalse(VoiceAudioTrigger.isAutoReadingSpeechActive(app))

        // Provider now reports active Android Auto (e.g. startup query had transiently failed).
        FakeCarConnectionProvider.state = VoiceAudioTrigger.CONNECTION_TYPE_PROJECTION
        VoiceAudioTrigger.lastCarProjectionCheckMs = System.currentTimeMillis() - 60_000L
        VoiceAudioTrigger.refreshAndCheckReadingSpeech(app)

        assertTrue(VoiceAudioTrigger.awaitCarProjectionIdleForTests())
        assertTrue(
            "Throttled async refresh while disconnected must recover an active Android Auto connection",
            VoiceAudioTrigger.isAutoReadingSpeechActive(app),
        )
    }

    @Test
    fun carProjectionRefresh_runsOffSharedSchedulerAndCoalescesOverlappingRequests() {
        FakeCarConnectionProvider.reset()
        FakeCarConnectionProvider.state = VoiceAudioTrigger.CONNECTION_TYPE_PROJECTION
        Robolectric.buildContentProvider(FakeCarConnectionProvider::class.java)
            .create(VoiceAudioTrigger.CAR_CONNECTION_AUTHORITY)

        val enteredFirstQuery = java.util.concurrent.CountDownLatch(1)
        val releaseFirstQuery = java.util.concurrent.CountDownLatch(1)
        FakeCarConnectionProvider.onQuery = { _ ->
            if (FakeCarConnectionProvider.queryCount.get() == 1) {
                enteredFirstQuery.countDown()
                releaseFirstQuery.await(5L, java.util.concurrent.TimeUnit.SECONDS)
            }
        }

        try {
            VoiceAudioTrigger.refreshCarProjectionAsync(app)
            assertTrue("First provider query should start on dedicated executor", enteredFirstQuery.await(5, TimeUnit.SECONDS))

            // Both scheduler workers must stay available while the external provider query stalls.
            withSchedulerHeld(1_000L) { }

            // Burst of 5 refresh requests during an in-flight query must coalesce into at most 1 follow-up.
            repeat(5) {
                VoiceAudioTrigger.refreshCarProjectionAsync(app)
            }
        } finally {
            releaseFirstQuery.countDown()
        }
        assertTrue(VoiceAudioTrigger.awaitCarProjectionIdleForTests())

        assertEquals("Dedicated worker must never overlap provider queries", 1, FakeCarConnectionProvider.maxConcurrentQueries.get())
        assertEquals("Burst of overlapping refreshes must coalesce to 1 in-flight + 1 follow-up", 2, FakeCarConnectionProvider.queryCount.get())
        assertTrue(
            "Expected VoiceCarProjection worker thread, got ${FakeCarConnectionProvider.lastQueryThreadName}",
            FakeCarConnectionProvider.lastQueryThreadName?.startsWith("VoiceCarProjection") == true,
        )
    }

    @Test
    fun carProjectionQuery_timesOutViaCancellationSignal() {
        FakeCarConnectionProvider.reset()
        FakeCarConnectionProvider.state = VoiceAudioTrigger.CONNECTION_TYPE_PROJECTION
        Robolectric.buildContentProvider(FakeCarConnectionProvider::class.java)
            .create(VoiceAudioTrigger.CAR_CONNECTION_AUTHORITY)

        val queryEntered = CountDownLatch(1)
        val canceled = CountDownLatch(1)
        FakeCarConnectionProvider.onQuery = { signal ->
            signal?.setOnCancelListener { canceled.countDown() }
            queryEntered.countDown()
            if (canceled.await(5, TimeUnit.SECONDS)) {
                throw OperationCanceledException()
            }
        }
        VoiceAudioTrigger.carProjectionQueryTimeoutMs = 50L

        val query = FutureTask { VoiceAudioTrigger.queryCarProjectionProvider(app) }
        withSchedulerHeld {
            Thread(query).start()
            assertTrue("Provider must install its cancellation listener", queryEntered.await(2, TimeUnit.SECONDS))
        }
        assertEquals(VoiceAudioTrigger.CONNECTION_TYPE_NOT_CONNECTED, query.get(5, TimeUnit.SECONDS))
        assertEquals(0L, canceled.count)
    }

    @Test
    fun closingAlarmSpeech_revalidatesEligibilityBeforePlaybackAndReleasesFocus() {
        // Keep the TTS engine alive via touchTalk so pause/disconnect does not tear down talker.
        VoiceTriggerTestNatives.touchTalkVal = true
        VoiceTriggerTestNatives.speakAlarmsVal = false

        val carMac = "AA:BB:CC:DD:EE:88"
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.ANY_BLUETOOTH_AUDIO)
        VoiceAudioTrigger.setSpeakAlarms(app, true)
        VoiceAudioTrigger.setUseMediaStream(app, true)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)

        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice(carMac, "Mazda Connect")))
        VoiceAudioTrigger.refreshState(app)
        assertTrue(VoiceAudioTrigger.isAlarmSpeechEnabled(app))

        val talker = SuperGattCallback.talker!!
        talker.engineReady = true
        val values = tk.glucodata.ui.DisplayValueResolver.resolve(
            autoValue = 4.1f,
            rawValue = 4.1f,
            calibratedValue = 4.1f,
            viewMode = 0,
            isMmol = true,
        )
        val snapshot = CurrentDisplaySource.Snapshot(
            timeMillis = 1_700_000_000_000L,
            rate = -1f,
            sensorId = "alarm-test",
            sensorGen = 0,
            index = 0,
            viewMode = 0,
            source = "test",
            autoValue = values.primaryValue,
            rawValue = values.primaryValue,
            sharedDisplayValue = values.primaryValue,
            sharedMgdl = 74,
            isMmol = true,
            displayValues = values,
        )

        var focusAbandoned = false
        val focus = SpeechFocus(object : SpeechFocus.Audio {
            override fun request() {}
            override fun abandon() {
                focusAbandoned = true
            }
        })

        // 1) Session paused during the 300 ms delay -> must NOT speak, must still release focus.
        VoiceReadings.setOn(app, false)
        assertTrue(VoiceAudioTrigger.isSessionPaused(app))
        assertNotNull(SuperGattCallback.talker)
        focusAbandoned = false
        VoiceTriggerTestEngine.speakCount = 0
        Notify.speakClosingAlarmIfEligible(app, snapshot, false, focus.reserve())
        assertEquals("Paused session must block delayed closing alarm speech", 0, VoiceTriggerTestEngine.speakCount)
        assertTrue("Focus hold must still be released when closing alarm speech is skipped", focusAbandoned)

        // 2) Resume, then disconnect BT during the 300 ms delay -> must NOT speak, must still release focus.
        VoiceReadings.setOn(app, true)
        shadowOf(audio).setOutputDevices(emptyList())
        VoiceAudioTrigger.refreshState(app)
        assertNotNull(SuperGattCallback.talker)
        focusAbandoned = false
        VoiceTriggerTestEngine.speakCount = 0
        Notify.speakClosingAlarmIfEligible(app, snapshot, false, focus.reserve())
        assertEquals("Disconnected BT device must block delayed closing alarm speech", 0, VoiceTriggerTestEngine.speakCount)
        assertTrue("Focus hold must still be released after disconnect", focusAbandoned)

        // 3) Reconnected and active -> closing alarm speech plays over media stream and releases focus.
        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice(carMac, "Mazda Connect")))
        VoiceAudioTrigger.refreshState(app)
        focusAbandoned = false
        VoiceTriggerTestEngine.speakCount = 0
        Notify.speakClosingAlarmIfEligible(app, snapshot, false, focus.reserve())
        assertEquals("Active connected BT device must speak closing alarm", 1, VoiceTriggerTestEngine.speakCount)
        assertEquals(AudioAttributes.USAGE_MEDIA, VoiceTriggerTestEngine.attributesAtSpeak?.usage)
        assertTrue("Focus hold must be released after queuing closing alarm", focusAbandoned)
    }

    @Test
    fun customConnectAnnounceDelay_persistsAndDrivesSchedulingDelay() {
        assertEquals(4, VoiceAudioTrigger.loadConfig(app).connectAnnounceDelaySeconds)
        assertEquals(4_000L, VoiceAudioTrigger.connectAnnouncementDelayMs(app, isRetry = false))
        assertEquals(VoiceAudioPolicy.CONNECT_TTS_RETRY_DELAY_MS, VoiceAudioTrigger.connectAnnouncementDelayMs(app, isRetry = true))

        VoiceAudioTrigger.setAnnounceConnectDelaySeconds(app, 15)
        assertEquals(15, VoiceAudioTrigger.loadConfig(app).connectAnnounceDelaySeconds)
        assertEquals(15_000L, VoiceAudioTrigger.connectAnnouncementDelayMs(app, isRetry = false))
        assertEquals(VoiceAudioPolicy.CONNECT_TTS_RETRY_DELAY_MS, VoiceAudioTrigger.connectAnnouncementDelayMs(app, isRetry = true))

        VoiceAudioTrigger.setAnnounceConnectDelaySeconds(app, 0)
        assertEquals(4, VoiceAudioTrigger.loadConfig(app).connectAnnounceDelaySeconds)
    }

    @Test
    fun resolveTestAudioAttributes_respectsMediaSwitchWhenNotificationAudibleAndFallsBackWhenMuted() {
        // Media OFF, Override silent OFF, Notification audible -> uses notification stream.
        VoiceTriggerTestNatives.soundTypeVal = AudioAttributes.USAGE_NOTIFICATION
        Notify.makenotification_audio()
        audio.setStreamVolume(AudioManager.STREAM_NOTIFICATION, 5, 0)
        assertEquals(AudioAttributes.USAGE_NOTIFICATION, Talker.resolveTestAudioAttributes(app).usage)

        // Notification muted (0) -> falls back to media so Test stays audible.
        audio.setStreamVolume(AudioManager.STREAM_NOTIFICATION, 0, 0)
        assertEquals(AudioAttributes.USAGE_MEDIA, Talker.resolveTestAudioAttributes(app).usage)

        // Global Media ON -> uses media stream.
        audio.setStreamVolume(AudioManager.STREAM_NOTIFICATION, 5, 0)
        VoiceTriggerTestNatives.soundTypeVal = AudioAttributes.USAGE_MEDIA
        Notify.makenotification_audio()
        assertEquals(AudioAttributes.USAGE_MEDIA, Talker.resolveTestAudioAttributes(app).usage)

        // Global Media OFF, but BT car connected with Route through media audio ON -> uses media stream.
        VoiceTriggerTestNatives.soundTypeVal = AudioAttributes.USAGE_NOTIFICATION
        Notify.makenotification_audio()
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.ANY_BLUETOOTH_AUDIO)
        VoiceAudioTrigger.setUseMediaStream(app, true)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)
        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice("AA:BB:CC:DD:EE:90", "Mazda Connect")))
        VoiceAudioTrigger.refreshState(app)
        assertEquals(AudioAttributes.USAGE_MEDIA, Talker.resolveTestAudioAttributes(app).usage)
    }

    @Test
    fun softerVoiceVolume_passesReducedVolumeBundleToTts() {
        VoiceAudioBoost.setLevel(app, VoiceAudioBoost.LEVEL_SOFTER)
        assertEquals(VoiceAudioBoost.LEVEL_SOFTER, VoiceAudioBoost.getLevel(app))

        VoiceTriggerTestNatives.voiceActiveVal = true
        SuperGattCallback.dotalk = true
        SuperGattCallback.newtalker(app)
        val talker = SuperGattCallback.talker!!
        talker.engineReady = true
        Talker.nexttime = 0L
        VoiceTriggerTestEngine.reset()

        talker.selspeak("6.2, stable", 10_000L)
        assertEquals(1, VoiceTriggerTestEngine.speakCount)
        assertEquals(0.55f, VoiceTriggerTestEngine.lastParams?.getFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME) ?: -1f, 0.01f)

        // Restoring Normal passes null params (direct untouched TTS path).
        VoiceAudioBoost.setLevel(app, VoiceAudioBoost.LEVEL_NORMAL)
        Talker.nexttime = 0L
        VoiceTriggerTestEngine.reset()
        talker.selspeak("6.3, stable", 20_000L)
        assertEquals(1, VoiceTriggerTestEngine.speakCount)
        assertNull(VoiceTriggerTestEngine.lastParams)
    }

    @Test
    fun scheduledHeadphonesOutsideSchedule_isActiveMatchesDashboardSoNotificationCanPause() {
        val nowCal = java.util.Calendar.getInstance()
        val nowMins = nowCal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + nowCal.get(java.util.Calendar.MINUTE)
        val farStart = (nowMins + 720) % 1440
        val farEnd = (farStart + 1) % 1440
        SpeakSchedule.setStartMinutes(app, farStart)
        SpeakSchedule.setEndMinutes(app, farEnd)
        SpeakSchedule.setEnabled(app, true)
        assertFalse(SpeakSchedule.isWithinSchedule(app))

        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.ANY_BLUETOOTH_AUDIO)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)

        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice("11:22:33:44:55:99", "Audio-Technica")))
        VoiceAudioTrigger.refreshState(app)

        // Dashboard status is ON (waiting for schedule), so notification isActive() must also be true
        // allowing the user to pause the upcoming scheduled speech from the notification.
        assertTrue(VoiceReadings.status(app).on)
        assertTrue(VoiceReadings.isActive(app))
        VoiceReadings.setOn(app, false)
        assertTrue(VoiceAudioTrigger.isSessionPaused(app))
        assertFalse(VoiceReadings.isActive(app))
        assertFalse(VoiceReadings.status(app).on)
    }

    @Test
    fun acquireUiMonitoring_whenAlreadyRegistered_refreshesStaleAndroidAutoProjection() {
        FakeCarConnectionProvider.reset()
        FakeCarConnectionProvider.state = VoiceAudioTrigger.CONNECTION_TYPE_NOT_CONNECTED
        Robolectric.buildContentProvider(FakeCarConnectionProvider::class.java)
            .create(VoiceAudioTrigger.CAR_CONNECTION_AUTHORITY)

        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        VoiceAudioTrigger.setIncludeCarMode(app, true)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)
        assertTrue(VoiceAudioTrigger.awaitCarProjectionIdleForTests())
        assertFalse(VoiceAudioTrigger.isAutoReadingSpeechActive(app))

        // Android Auto becomes active without a broadcast arriving while monitoring is already registered.
        FakeCarConnectionProvider.state = VoiceAudioTrigger.CONNECTION_TYPE_PROJECTION
        VoiceAudioTrigger.acquireUiMonitoring(app)
        try {
            assertTrue(VoiceAudioTrigger.awaitCarProjectionIdleForTests())
            assertTrue(
                "Opening Voice settings must re-query Android Auto projection even when monitoring is already registered",
                VoiceAudioTrigger.isAutoReadingSpeechActive(app),
            )
        } finally {
            VoiceAudioTrigger.releaseUiMonitoring(app)
        }
    }

    @Test
    fun diagnosticLogging_deduplicatesUnchangedSnapshotsLogsRejectionReasonsAndSanitizesMacs() {
        SensorTraceRing.reset()
        val savedMac = "AA:BB:CC:DD:EE:01"
        val otherMac = "11:22:33:44:55:02"
        VoiceAudioTrigger.toggleSavedDevice(
            app,
            VoiceAudioPolicy.SavedDevice(
                id = "mac:$savedMac",
                address = savedMac,
                name = "My Car",
                isCar = true,
            ),
        )
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        VoiceAudioTrigger.setIncludeCarMode(app, false)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)
        awaitMonitoringWork()

        fun snapshotDiagnostics() = SensorTraceRing.snapshot().filter {
            it.contains("/VoiceAudioTrigger state[") ||
                it.contains("/VoiceAudioTrigger outputs[") ||
                it.contains("/VoiceAudioTrigger match[")
        }

        // Connect a device with the same name but a different MAC -> must reject with mac_mismatch.
        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice(otherMac, "My Car")))
        SensorTraceRing.reset()
        VoiceAudioTrigger.refreshState(app, "test_first")
        val afterFirst = snapshotDiagnostics()
        assertTrue("Expected state diagnostic line", afterFirst.any { it.contains("NO_MATCH") })
        assertTrue("Expected raw output diagnostic line", afterFirst.any { it.contains("A2DP:My Car(**55:02)") })
        assertTrue("Expected explicit rejection reason", afterFirst.any { it.contains("mac_mismatch") })

        // A provider error logs under the same tag without changing the route snapshot.
        FakeCarConnectionProvider.onQuery = { throw SecurityException("projection provider denied access") }
        Robolectric.buildContentProvider(FakeCarConnectionProvider::class.java)
            .create(VoiceAudioTrigger.CAR_CONNECTION_AUTHORITY)
        VoiceAudioTrigger.refreshCarProjectionAsync(app)
        assertTrue(VoiceAudioTrigger.awaitCarProjectionIdleForTests())
        assertTrue(SensorTraceRing.snapshot().any { it.contains("/VoiceAudioTrigger carProjection failure=security_exception") })

        // Repeated refresh with unchanged state must emit zero duplicate snapshot lines.
        VoiceAudioTrigger.refreshState(app, "test_repeat")
        assertEquals("Unchanged snapshots must be deduplicated", afterFirst, snapshotDiagnostics())

        // Switch to the matching saved device -> activates and logs sanitized key.
        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice(savedMac, "My Car")))
        VoiceAudioTrigger.refreshState(app, "test_match")
        val allLines = SensorTraceRing.snapshot().filter { it.contains("VoiceAudioTrigger") }
        assertTrue("Expected MATCH diagnostic line", allLines.any { it.contains("MATCH(dev:mac:**EE:01") })
        assertTrue("Expected activated transition log", allLines.any { it.contains("activated: key=dev:mac:**EE:01") })

        // Full MAC addresses must NEVER appear anywhere in diagnostic logs.
        assertFalse("Full saved MAC must never be logged", allLines.any { it.contains(savedMac, ignoreCase = true) })
        assertFalse("Full other MAC must never be logged", allLines.any { it.contains(otherMac, ignoreCase = true) })
    }

    @Test
    fun bondedCacheLoad_refreshesStateWhenBondedMetadataChanges() {
        val btManager = app.getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager
        val adapter = btManager.adapter
        val shadowAdapter = shadowOf(adapter)
        shadowAdapter.setEnabled(true)
        shadowOf(app).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)

        val carMac = "AA:BB:CC:DD:EE:42"
        val bondedCar = adapter.getRemoteDevice(carMac)
        shadowOf(bondedCar).setName("Car Audio")

        // Saved device is identified by MAC + name; AudioManager omits MAC on this output.
        VoiceAudioTrigger.toggleSavedDevice(
            app,
            VoiceAudioPolicy.SavedDevice(
                id = "mac:$carMac",
                address = carMac,
                name = "Car Audio",
                isCar = true,
            ),
        )
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        VoiceAudioTrigger.setIncludeCarMode(app, false)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)
        awaitMonitoringWork()

        // Start with bonded cache empty and a connected output reporting only the name -> matches name fallback,
        // then populate bonded devices with two same-name devices (ambiguous!) and call refreshBondedCacheNow:
        // refreshState must automatically re-run and re-evaluate against the updated bonded metadata.
        val otherCar = adapter.getRemoteDevice("AA:BB:CC:DD:EE:99")
        shadowOf(otherCar).setName("Car Audio")
        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice("", "Car Audio")))
        VoiceAudioTrigger.refreshState(app, "before_bonded")
        assertTrue(VoiceAudioTrigger.isAutoReadingSpeechActive(app))

        shadowAdapter.setBondedDevices(setOf(bondedCar, otherCar))
        VoiceAudioTrigger.refreshBondedCacheNow(app)
        assertFalse(
            "Updated bonded metadata revealing an ambiguous paired name must immediately trigger refreshState",
            VoiceAudioTrigger.isAutoReadingSpeechActive(app),
        )
    }

    @Test
    fun hfpDisconnect_preservesActiveA2dpProfileIdentity() {
        val btManager = app.getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager
        val adapter = btManager.adapter
        val shadowAdapter = shadowOf(adapter)
        shadowAdapter.setEnabled(true)
        shadowOf(app).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)

        val selectedMac = "AA:BB:CC:DD:EE:01"
        val otherMac = "AA:BB:CC:DD:EE:02"
        val selectedCar = adapter.getRemoteDevice(selectedMac)
        val otherCar = adapter.getRemoteDevice(otherMac)
        shadowOf(selectedCar).setName("Car Multimedia")
        shadowOf(selectedCar).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        shadowOf(otherCar).setName("Car Multimedia")
        shadowOf(otherCar).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        shadowAdapter.setBondedDevices(setOf(selectedCar, otherCar))

        VoiceAudioTrigger.toggleSavedDevice(
            app,
            VoiceAudioPolicy.SavedDevice(
                id = "mac:$selectedMac",
                address = selectedMac,
                name = "Car Multimedia",
                isCar = true,
            ),
        )
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        VoiceAudioTrigger.setIncludeCarMode(app, false)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)
        awaitMonitoringWork()
        VoiceAudioTrigger.refreshBondedCacheNow(app)

        // AudioManager omits MAC for the active A2DP output (two bonded cars share "Car Multimedia").
        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice("", "Car Multimedia", AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)))

        // A2DP connects -> HFP connects -> HFP disconnects while A2DP stays connected.
        VoiceAudioTrigger.updateProfileCache(app, android.bluetooth.BluetoothProfile.A2DP, selectedCar, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
        VoiceAudioTrigger.updateProfileCache(app, android.bluetooth.BluetoothProfile.HEADSET, selectedCar, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
        VoiceAudioTrigger.refreshState(app, "both_connected")
        assertTrue(VoiceAudioTrigger.isAutoReadingSpeechActive(app))

        VoiceAudioTrigger.updateProfileCache(app, android.bluetooth.BluetoothProfile.HEADSET, selectedCar, android.bluetooth.BluetoothProfile.STATE_DISCONNECTED)
        VoiceAudioTrigger.refreshState(app, "hfp_disconnected")
        assertTrue(
            "HFP disconnect must NOT delete active A2DP profile identity",
            VoiceAudioTrigger.isAutoReadingSpeechActive(app),
        )

        // Once A2DP itself disconnects, ambiguous name fails closed again.
        VoiceAudioTrigger.updateProfileCache(app, android.bluetooth.BluetoothProfile.A2DP, selectedCar, android.bluetooth.BluetoothProfile.STATE_DISCONNECTED)
        VoiceAudioTrigger.refreshState(app, "a2dp_disconnected")
        assertFalse(VoiceAudioTrigger.isAutoReadingSpeechActive(app))
    }

    @Test
    fun profileProxyReconciliation_seedsConnectedA2dpIdentityWithoutAcceptingCallOnlyHfp() {
        val btManager = app.getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager
        val adapter = btManager.adapter
        val shadowAdapter = shadowOf(adapter)
        shadowAdapter.setEnabled(true)
        shadowOf(app).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)

        val selectedMac = "AA:BB:CC:DD:EE:11"
        val otherMac = "AA:BB:CC:DD:EE:12"
        val selectedCar = adapter.getRemoteDevice(selectedMac)
        val otherCar = adapter.getRemoteDevice(otherMac)
        shadowOf(selectedCar).setName("Car Multimedia")
        shadowOf(selectedCar).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        shadowOf(otherCar).setName("Car Multimedia")
        shadowOf(otherCar).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        shadowAdapter.setBondedDevices(setOf(selectedCar, otherCar))

        VoiceAudioTrigger.toggleSavedDevice(
            app,
            VoiceAudioPolicy.SavedDevice(
                id = "mac:$selectedMac",
                address = selectedMac,
                name = "Car Multimedia",
                isCar = true,
            ),
        )
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        VoiceAudioTrigger.setIncludeCarMode(app, false)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)
        awaitMonitoringWork()
        VoiceAudioTrigger.refreshBondedCacheNow(app)

        // Unselected same-name car on HFP proxy with NO media output -> must NOT activate (strict identity matching).
        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice("", "Car Multimedia", AudioDeviceInfo.TYPE_BLUETOOTH_SCO)))
        VoiceAudioTrigger.reconcileConnectedProfileDevices(app, android.bluetooth.BluetoothProfile.HEADSET, listOf(otherCar))
        assertFalse("Unselected same-name HFP car must never trigger speech", VoiceAudioTrigger.isAutoReadingSpeechActive(app))

        // Explicitly selected bonded car on HFP proxy -> activates as calls-only in Selected devices mode!
        VoiceAudioTrigger.reconcileConnectedProfileDevices(app, android.bluetooth.BluetoothProfile.HEADSET, listOf(selectedCar))
        assertTrue(
            "Explicitly selected bonded HFP-only car must activate in Selected devices mode",
            VoiceAudioTrigger.isAutoReadingSpeechActive(app),
        )
        val callsOnlyPicker = VoiceAudioTrigger.listSelectableDevices(app, includeAllPaired = false)
        val callsOnlyRow = callsOnlyPicker.connected.single { it.address == selectedMac }
        assertTrue(callsOnlyRow.isConnected)
        assertFalse("HFP-only car must expose calls-only status (hasMediaAudio = false)", callsOnlyRow.hasMediaAudio)

        // Switching to Any Bluetooth audio mode still requires a media output -> HFP-only must NOT trigger!
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.ANY_BLUETOOTH_AUDIO)
        assertFalse("Calls-only HFP/SCO must NOT trigger Any Bluetooth audio mode", VoiceAudioTrigger.isAutoReadingSpeechActive(app))

        // Back to Selected devices with HFP cleared: active A2DP media output with omitted MAC + live A2DP proxy reconciliation -> activates as media-capable!
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        VoiceAudioTrigger.reconcileConnectedProfileDevices(app, android.bluetooth.BluetoothProfile.HEADSET, emptyList())
        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice("", "Car Multimedia", AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)))
        VoiceAudioTrigger.refreshState(app, "before_proxy")
        VoiceAudioTrigger.reconcileConnectedProfileDevices(app, android.bluetooth.BluetoothProfile.A2DP, listOf(selectedCar))
        assertTrue(
            "Reconciling live A2DP proxy devices must identify an already-connected car without historical broadcasts",
            VoiceAudioTrigger.isAutoReadingSpeechActive(app),
        )
        val mediaPicker = VoiceAudioTrigger.listSelectableDevices(app, includeAllPaired = false)
        assertTrue(mediaPicker.connected.single { it.address == selectedMac }.hasMediaAudio)
    }

    @Test
    fun carProjectionTransientFailure_preservesConnectedWithinGraceThenExpiresAndRetries() {
        FakeCarConnectionProvider.reset()
        FakeCarConnectionProvider.state = VoiceAudioTrigger.CONNECTION_TYPE_PROJECTION
        Robolectric.buildContentProvider(FakeCarConnectionProvider::class.java)
            .create(VoiceAudioTrigger.CAR_CONNECTION_AUTHORITY)

        VoiceAudioTrigger.carProjectionGraceMs = 60_000L
        VoiceAudioTrigger.carProjectionRetryDelaysMs = longArrayOf(50L, 100L)
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        VoiceAudioTrigger.setIncludeCarMode(app, true)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)
        assertTrue(VoiceAudioTrigger.awaitCarProjectionIdleForTests())
        assertEquals(VoiceAudioTrigger.CarProjectionStatus.CONNECTED, VoiceAudioTrigger.carProjectionStatus)
        assertTrue(VoiceAudioTrigger.isAutoReadingSpeechActive(app))

        // Keep the real retry from racing the explicitly timed results below.
        withSchedulerHeld {
            val confirmedAt = VoiceAudioTrigger.carProjectionConfirmedAtMs
            VoiceAudioTrigger.applyCarProjectionResult(
                app,
                VoiceAudioTrigger.CarProjectionQueryResult.Failure("timeout(5000ms)", retryable = true),
                nowMs = confirmedAt + 5_000L,
            )
            assertEquals(VoiceAudioTrigger.CarProjectionStatus.CONNECTED, VoiceAudioTrigger.carProjectionStatus)
            assertTrue("Transient failure inside grace window must not drop active Android Auto session", VoiceAudioTrigger.isAutoReadingSpeechActive(app))
            val retry = ReflectionHelpers.getStaticField<ScheduledFuture<*>?>(
                VoiceAudioTrigger::class.java, "carProjectionRetryTask",
            )
            assertNotNull("A retryable failure must schedule a retry", retry)

            // Failure past grace window expires to UNKNOWN and deactivates speech.
            VoiceAudioTrigger.applyCarProjectionResult(
                app,
                VoiceAudioTrigger.CarProjectionQueryResult.Failure("timeout(5000ms)", retryable = false),
                nowMs = confirmedAt + 90_000L,
            )
            assertEquals(VoiceAudioTrigger.CarProjectionStatus.UNKNOWN, VoiceAudioTrigger.carProjectionStatus)
            assertFalse("Expired Android Auto session must deactivate speech", VoiceAudioTrigger.isAutoReadingSpeechActive(app))

            // Definitive NOT_CONNECTED immediately sets DISCONNECTED (no grace delay).
            VoiceAudioTrigger.applyCarProjectionResult(
                app,
                VoiceAudioTrigger.CarProjectionQueryResult.Definitive(VoiceAudioTrigger.CONNECTION_TYPE_PROJECTION),
            )
            assertTrue(VoiceAudioTrigger.isAutoReadingSpeechActive(app))
            assertTrue("Definitive recovery cancels the queued retry", retry!!.isCancelled)
            VoiceAudioTrigger.applyCarProjectionResult(
                app,
                VoiceAudioTrigger.CarProjectionQueryResult.Definitive(VoiceAudioTrigger.CONNECTION_TYPE_NOT_CONNECTED),
            )
            assertEquals(VoiceAudioTrigger.CarProjectionStatus.DISCONNECTED, VoiceAudioTrigger.carProjectionStatus)
            assertFalse(VoiceAudioTrigger.isAutoReadingSpeechActive(app))
        }
    }

    @Test
    fun hungCarProjectionQueryIgnoringCancellation_doesNotObstructSubsequentRefresh() {
        FakeCarConnectionProvider.reset()
        FakeCarConnectionProvider.state = VoiceAudioTrigger.CONNECTION_TYPE_PROJECTION
        Robolectric.buildContentProvider(FakeCarConnectionProvider::class.java)
            .create(VoiceAudioTrigger.CAR_CONNECTION_AUTHORITY)

        VoiceAudioTrigger.carProjectionQueryTimeoutMs = 50L
        VoiceAudioTrigger.carProjectionRetryDelaysMs = longArrayOf() // disable auto-retry so test controls second call
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        VoiceAudioTrigger.setIncludeCarMode(app, true)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)

        val enteredHungQuery = CountDownLatch(1)
        val releaseHungQuery = CountDownLatch(1)
        val hungWorker = AtomicReference<Thread>()
        FakeCarConnectionProvider.ignoreCancellation = true
        FakeCarConnectionProvider.onQuery = { _ ->
            if (FakeCarConnectionProvider.queryCount.get() == 1) {
                hungWorker.set(Thread.currentThread())
                enteredHungQuery.countDown()
                // Deliberately ignore CancellationSignal to simulate a hung remote Binder provider.
                releaseHungQuery.await(5, TimeUnit.SECONDS)
            }
        }

        try {
            withSchedulerHeld {
                VoiceAudioTrigger.refreshCarProjectionAsync(app)
                assertTrue(enteredHungQuery.await(2, TimeUnit.SECONDS))
            }
            // The logical timeout releases single-flight even while the first worker is blocked.
            assertTrue(VoiceAudioTrigger.awaitCarProjectionIdleForTests(2_000L))
            assertEquals(VoiceAudioTrigger.CarProjectionStatus.UNKNOWN, VoiceAudioTrigger.carProjectionStatus)

            // Subsequent reconciliation succeeds on the spare worker slot.
            withSchedulerHeld {
                VoiceAudioTrigger.refreshCarProjectionAsync(app)
                assertTrue(VoiceAudioTrigger.awaitCarProjectionIdleForTests(2_000L))
                assertEquals(VoiceAudioTrigger.CarProjectionStatus.CONNECTED, VoiceAudioTrigger.carProjectionStatus)
            }

            // Return a stale NOT_CONNECTED from the first provider call.
            FakeCarConnectionProvider.state = VoiceAudioTrigger.CONNECTION_TYPE_NOT_CONNECTED
        } finally {
            releaseHungQuery.countDown()
            hungWorker.get()?.let { awaitWorkerExit(it, "carProjectionExecutor") }
        }
        assertEquals(VoiceAudioTrigger.CarProjectionStatus.CONNECTED, VoiceAudioTrigger.carProjectionStatus)
    }

    @Test
    fun staleProfileReconciliation_doesNotOverwriteNewerBroadcastEvent() {
        val btManager = app.getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager
        val adapter = btManager.adapter
        val shadowAdapter = shadowOf(adapter)
        shadowAdapter.setEnabled(true)
        shadowOf(app).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)

        val selectedMac = "AA:BB:CC:DD:EE:21"
        val otherMac = "AA:BB:CC:DD:EE:22"
        val selectedCar = adapter.getRemoteDevice(selectedMac)
        val otherCar = adapter.getRemoteDevice(otherMac)
        shadowOf(selectedCar).setName("Car Multimedia")
        shadowOf(selectedCar).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        shadowOf(otherCar).setName("Car Multimedia")
        shadowOf(otherCar).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        shadowAdapter.setBondedDevices(setOf(selectedCar, otherCar))

        VoiceAudioTrigger.toggleSavedDevice(
            app,
            VoiceAudioPolicy.SavedDevice(
                id = "mac:$selectedMac",
                address = selectedMac,
                name = "Car Multimedia",
                isCar = true,
            ),
        )
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        VoiceAudioTrigger.setIncludeCarMode(app, false)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)
        awaitMonitoringWork()
        VoiceAudioTrigger.refreshBondedCacheNow(app)

        shadowOf(audio).setOutputDevices(listOf(fakeBtDevice("", "Car Multimedia", AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)))

        // 1) Snapshot starts before a newer CONNECTED broadcast arrives -> empty stale snapshot must NOT wipe it out.
        val revBeforeConnect = VoiceAudioTrigger.profileRevisionForTests(android.bluetooth.BluetoothProfile.A2DP)
        VoiceAudioTrigger.updateProfileCache(
            app,
            android.bluetooth.BluetoothProfile.A2DP,
            selectedCar,
            android.bluetooth.BluetoothProfile.STATE_CONNECTED,
        )
        VoiceAudioTrigger.refreshState(app, "after_connect_broadcast")
        assertTrue(VoiceAudioTrigger.isAutoReadingSpeechActive(app))

        VoiceAudioTrigger.reconcileConnectedProfileDevices(
            app = app,
            profile = android.bluetooth.BluetoothProfile.A2DP,
            devices = emptyList(),
            expectedRevision = revBeforeConnect,
        )
        VoiceAudioTrigger.refreshState(app, "after_stale_empty_reconcile")
        assertTrue(
            "Stale empty proxy snapshot must not overwrite newer CONNECTED broadcast",
            VoiceAudioTrigger.isAutoReadingSpeechActive(app),
        )

        // 2) Snapshot starts before a newer DISCONNECTED broadcast arrives -> stale connected snapshot must NOT resurrect it.
        val revBeforeDisconnect = VoiceAudioTrigger.profileRevisionForTests(android.bluetooth.BluetoothProfile.A2DP)
        VoiceAudioTrigger.updateProfileCache(
            app,
            android.bluetooth.BluetoothProfile.A2DP,
            selectedCar,
            android.bluetooth.BluetoothProfile.STATE_DISCONNECTED,
        )
        VoiceAudioTrigger.refreshState(app, "after_disconnect_broadcast")
        assertFalse(VoiceAudioTrigger.isAutoReadingSpeechActive(app))

        VoiceAudioTrigger.reconcileConnectedProfileDevices(
            app = app,
            profile = android.bluetooth.BluetoothProfile.A2DP,
            devices = listOf(selectedCar),
            expectedRevision = revBeforeDisconnect,
        )
        VoiceAudioTrigger.refreshState(app, "after_stale_connected_reconcile")
        assertFalse(
            "Stale connected proxy snapshot must not resurrect a newer DISCONNECTED broadcast",
            VoiceAudioTrigger.isAutoReadingSpeechActive(app),
        )
    }

    @Test
    fun timeoutCallback_completesLogicalTimeoutEvenWhenCancellationSignalBlocks() {
        FakeCarConnectionProvider.reset()
        FakeCarConnectionProvider.state = VoiceAudioTrigger.CONNECTION_TYPE_PROJECTION
        Robolectric.buildContentProvider(FakeCarConnectionProvider::class.java)
            .create(VoiceAudioTrigger.CAR_CONNECTION_AUTHORITY)

        VoiceAudioTrigger.carProjectionQueryTimeoutMs = 50L
        VoiceAudioTrigger.carProjectionRetryDelaysMs = longArrayOf()
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        VoiceAudioTrigger.setIncludeCarMode(app, true)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)

        val queryEntered = CountDownLatch(1)
        val cancelEntered = CountDownLatch(1)
        val releaseAll = CountDownLatch(1)
        val queryWorker = AtomicReference<Thread>()
        val cancelWorker = AtomicReference<Thread>()
        FakeCarConnectionProvider.onQuery = { signal ->
            signal?.setOnCancelListener {
                // Simulate a wedged remote ICancellationSignal.cancel() Binder call.
                cancelWorker.set(Thread.currentThread())
                cancelEntered.countDown()
                releaseAll.await(5, TimeUnit.SECONDS)
            }
            queryWorker.set(Thread.currentThread())
            queryEntered.countDown()
            releaseAll.await(5, TimeUnit.SECONDS)
        }

        try {
            withSchedulerHeld {
                VoiceAudioTrigger.refreshCarProjectionAsync(app)
                assertTrue(queryEntered.await(2, TimeUnit.SECONDS))
            }
            assertTrue(
                "Dedicated cancel worker should invoke CancellationSignal.cancel()",
                cancelEntered.await(2, TimeUnit.SECONDS),
            )
            // Logical timeout must already have completed even while CancellationSignal.cancel() is still blocked.
            assertTrue(
                "Logical timeout must release single-flight even while remote cancel blocks",
                VoiceAudioTrigger.awaitCarProjectionIdleForTests(2_000L),
            )
            assertEquals(VoiceAudioTrigger.CarProjectionStatus.UNKNOWN, VoiceAudioTrigger.carProjectionStatus)

            // Both scheduler workers must remain available while the remote cancel blocks.
            withSchedulerHeld(1_000L) { }
        } finally {
            releaseAll.countDown()
            queryWorker.get()?.let { awaitWorkerExit(it, "carProjectionExecutor") }
            cancelWorker.get()?.let { awaitWorkerExit(it, "carProjectionCancelExecutor") }
        }
    }

    @Test
    fun carProjectionGracePeriod_enforcesScheduledExpirationAutomaticallyAndCancelsOnRecovery() {
        FakeCarConnectionProvider.reset()
        FakeCarConnectionProvider.state = VoiceAudioTrigger.CONNECTION_TYPE_PROJECTION
        Robolectric.buildContentProvider(FakeCarConnectionProvider::class.java)
            .create(VoiceAudioTrigger.CAR_CONNECTION_AUTHORITY)

        var fakeMonotonicMs = 10_000L
        VoiceAudioTrigger.monotonicClockMs = { fakeMonotonicMs }
        VoiceAudioTrigger.carProjectionGraceMs = 100L
        VoiceAudioTrigger.carProjectionRetryDelaysMs = longArrayOf()
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        VoiceAudioTrigger.setIncludeCarMode(app, true)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)
        assertTrue(VoiceAudioTrigger.awaitCarProjectionIdleForTests())
        assertEquals(VoiceAudioTrigger.CarProjectionStatus.CONNECTED, VoiceAudioTrigger.carProjectionStatus)
        assertTrue(VoiceAudioTrigger.isAutoReadingSpeechActive(app))

        val projectionLock = ReflectionHelpers.getStaticField<ReentrantLock>(
            VoiceAudioTrigger::class.java, "carProjectionLock",
        )
        fun scheduledExpiry() = checkNotNull(ReflectionHelpers.getStaticField<ScheduledFuture<*>?>(
            VoiceAudioTrigger::class.java, "carProjectionExpiryTask",
        )) { "Projection failure within grace must schedule expiration" }
        val failure = VoiceAudioTrigger.CarProjectionQueryResult.Failure("timeout(5000ms)", retryable = false)

        // 1) Failure schedules expiry, then recovery cancels it before deadline -> stays CONNECTED.
        // Hold the transition lock to order recovery before expiry even if the scheduler wakes early.
        val cancelledExpiry = projectionLock.withLock {
            VoiceAudioTrigger.applyCarProjectionResult(app, failure, nowMs = fakeMonotonicMs)
            assertEquals(VoiceAudioTrigger.CarProjectionStatus.CONNECTED, VoiceAudioTrigger.carProjectionStatus)
            val expiry = scheduledExpiry()
            fakeMonotonicMs += 20L
            VoiceAudioTrigger.applyCarProjectionResult(
                app,
                VoiceAudioTrigger.CarProjectionQueryResult.Definitive(VoiceAudioTrigger.CONNECTION_TYPE_PROJECTION),
                nowMs = fakeMonotonicMs,
            )
            expiry
        }
        assertTrue("Definitive recovery must cancel the scheduled expiry", cancelledExpiry.isCancelled)
        assertEquals(
            "Definitive recovery must cancel any pending grace-expiry timer",
            VoiceAudioTrigger.CarProjectionStatus.CONNECTED,
            VoiceAudioTrigger.carProjectionStatus,
        )
        assertTrue(VoiceAudioTrigger.isAutoReadingSpeechActive(app))

        // 2) Persistent failure with ZERO subsequent refreshes automatically expires at deadline.
        val expiry = projectionLock.withLock {
            VoiceAudioTrigger.applyCarProjectionResult(app, failure, nowMs = fakeMonotonicMs)
            assertEquals(VoiceAudioTrigger.CarProjectionStatus.CONNECTED, VoiceAudioTrigger.carProjectionStatus)
            assertTrue(VoiceAudioTrigger.state.value.autoActive)
            scheduledExpiry()
        }
        // UNKNOWN becomes visible before refreshState publishes. Wait for the whole callback.
        expiry.get(2, TimeUnit.SECONDS)
        assertEquals(
            "Scheduled grace expiration must transition CONNECTED -> UNKNOWN without needing another query",
            VoiceAudioTrigger.CarProjectionStatus.UNKNOWN,
            VoiceAudioTrigger.carProjectionStatus,
        )
        assertFalse("Published stateFlow must deactivate on scheduled grace expiry", VoiceAudioTrigger.state.value.autoActive)
        assertFalse("Auto speech must deactivate on scheduled grace expiry", VoiceAudioTrigger.isAutoReadingSpeechActive(app))
    }

    @Test
    fun stevenDecember1Trace_selectedBondedHfpOnlyToyotaActivatesAndSpeaksOverMediaWithoutSco() {
        // Reproduces Steven's Dec 1 trace (juggluco-trace-20261201-120747.log.txt):
        // - enabled=true, scope=selected, includeCar=false
        // - saved=[TK-HS006(**D4:B3), Toyota Touch 2 with Go(**20:3D)]
        // - Another unselected HFP device stays connected throughout (hfp=1 -> hfp=2 -> hfp=1)
        // - Toyota connects over HFP only (isCar=false in BT class, Media Audio disabled) followed by SCO audioCallback
        // - Announcements play via standard media stream (phone speaker when no A2DP output exists, no SCO playback)
        val btManager = app.getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager
        val adapter = btManager.adapter
        val shadowAdapter = shadowOf(adapter)
        shadowAdapter.setEnabled(true)
        shadowOf(app).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)

        val headphonesMac = "AA:BB:CC:DD:D4:B3"
        val toyotaMac = "AA:BB:CC:DD:20:3D"
        val otherHfpMac = "11:22:33:44:55:01"

        val headphones = adapter.getRemoteDevice(headphonesMac)
        val toyota = adapter.getRemoteDevice(toyotaMac)
        val otherHfp = adapter.getRemoteDevice(otherHfpMac)
        shadowOf(headphones).setName("TK-HS006")
        shadowOf(headphones).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        shadowOf(toyota).setName("Toyota Touch 2 with Go")
        shadowOf(toyota).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        shadowOf(otherHfp).setName("Desk Handsfree")
        shadowOf(otherHfp).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        shadowAdapter.setBondedDevices(setOf(headphones, toyota, otherHfp))

        // Close SpeakSchedule to verify the HFP-only Toyota is still recognized as a driving session via its name.
        val nowCal = java.util.Calendar.getInstance()
        val nowMins = nowCal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + nowCal.get(java.util.Calendar.MINUTE)
        val farStart = (nowMins + 720) % 1440
        SpeakSchedule.setStartMinutes(app, farStart)
        SpeakSchedule.setEndMinutes(app, (farStart + 1) % 1440)
        SpeakSchedule.setEnabled(app, true)
        assertFalse(SpeakSchedule.isWithinSchedule(app))

        VoiceAudioTrigger.toggleSavedDevice(
            app,
            VoiceAudioPolicy.SavedDevice(
                id = "mac:$headphonesMac",
                address = headphonesMac,
                name = "TK-HS006",
                isCar = false,
            ),
        )
        VoiceAudioTrigger.toggleSavedDevice(
            app,
            VoiceAudioPolicy.SavedDevice(
                id = "mac:$toyotaMac",
                address = toyotaMac,
                name = "Toyota Touch 2 with Go",
                isCar = true,
            ),
        )
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        VoiceAudioTrigger.setIncludeCarMode(app, false)
        VoiceAudioTrigger.setUseMediaStream(app, true)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)
        awaitMonitoringWork()
        VoiceAudioTrigger.refreshBondedCacheNow(app)

        // Baseline: unselected HFP device connected (hfp=1, a2dp=0, raw=[none]) -> must stay inactive.
        VoiceAudioTrigger.updateProfileCache(
            app,
            android.bluetooth.BluetoothProfile.HEADSET,
            otherHfp,
            android.bluetooth.BluetoothProfile.STATE_CONNECTED,
        )
        VoiceAudioTrigger.refreshState(app, "baseline_unselected_hfp")
        assertFalse("Unselected HFP device must not activate speech", VoiceAudioTrigger.isAutoReadingSpeechActive(app))
        assertNull(SuperGattCallback.talker)

        // Trace step 1: btBroadcast profile=HFP state=CONNECTED dev=Toyota Touch 2 with Go(**20:3D) isCar=false (raw=[none], hfp=2).
        VoiceAudioTrigger.updateProfileCache(
            app,
            android.bluetooth.BluetoothProfile.HEADSET,
            toyota,
            android.bluetooth.BluetoothProfile.STATE_CONNECTED,
        )
        VoiceAudioTrigger.refreshState(app, "bt_hfp_connected")
        assertTrue("Selected bonded HFP-only Toyota must activate immediately", VoiceAudioTrigger.isAutoReadingSpeechActive(app))
        val matchAfterHfp = VoiceAudioTrigger.currentMatch(app)
        assertEquals("dev:mac:$toyotaMac", matchAfterHfp.triggerKey)
        assertEquals("Toyota Touch 2 with Go", matchAfterHfp.displayLabel)
        assertTrue("Toyota Touch 2 with Go must be treated as a car driving session", matchAfterHfp.viaCarMode)
        assertNotNull("Talker must warm up when selected HFP-only car connects", SuperGattCallback.talker)

        // Trace step 2: audioCallback added=[SCO:Toyota Touch 2 with Go(**20:3D)].
        shadowOf(audio).setOutputDevices(
            listOf(fakeBtDevice(toyotaMac, "Toyota Touch 2 with Go", AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        )
        VoiceAudioTrigger.refreshState(app, "audio_added")
        assertTrue(VoiceAudioTrigger.isAutoReadingSpeechActive(app))
        val toyotaStateEntries = VoiceAudioTrigger.state.value.connectedDevices.filter { it.address == toyotaMac }
        assertEquals("HFP + SCO for the same car must deduplicate to a single entry", 1, toyotaStateEntries.size)
        assertFalse("Calls-only car must report hasMediaAudio = false", toyotaStateEntries.single().hasMediaAudio)

        // Picker exposes Toyota under Connected now with calls-only status (hasMediaAudio = false).
        val picker = VoiceAudioTrigger.listSelectableDevices(app, includeAllPaired = false)
        val toyotaPickerRow = picker.connected.single { it.address == toyotaMac }
        assertTrue(toyotaPickerRow.isConnected)
        assertTrue(toyotaPickerRow.isSelected)
        assertTrue(toyotaPickerRow.isCar)
        assertFalse("Device picker must expose calls-only connection status", toyotaPickerRow.hasMediaAudio)

        // Speech routes through standard USAGE_MEDIA (phone speaker since no A2DP sink exists — never SCO / USAGE_VOICE_COMMUNICATION).
        val talker = SuperGattCallback.talker!!
        talker.engineReady = true
        Talker.nexttime = 0L
        VoiceTriggerTestEngine.reset()
        talker.selspeak("6.4, stable", 12_000L)
        assertEquals(1, VoiceTriggerTestEngine.speakCount)
        assertEquals(AudioAttributes.USAGE_MEDIA, VoiceTriggerTestEngine.attributesAtSpeak!!.usage)

        // Switching to Any Bluetooth audio mode with the exact same calls-only car must NOT stay active.
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.ANY_BLUETOOTH_AUDIO)
        assertFalse(
            "Any Bluetooth audio mode must still require media audio output",
            VoiceAudioTrigger.isAutoReadingSpeechActive(app),
        )
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        assertTrue(VoiceAudioTrigger.isAutoReadingSpeechActive(app))

        // Trace step 3: btBroadcast profile=HFP state=DISCONNECTED dev=Toyota Touch 2 with Go(**20:3D) + audioCallback removed=[SCO:...].
        shadowOf(audio).setOutputDevices(emptyList())
        VoiceAudioTrigger.updateProfileCache(
            app,
            android.bluetooth.BluetoothProfile.HEADSET,
            toyota,
            android.bluetooth.BluetoothProfile.STATE_DISCONNECTED,
        )
        VoiceAudioTrigger.refreshState(app, "bt_hfp_disconnected")
        assertFalse(
            "Disconnecting Toyota while unselected HFP device remains connected (hfp=1) must deactivate immediately",
            VoiceAudioTrigger.isAutoReadingSpeechActive(app),
        )
        assertNull("Idle Talker must tear down on disconnect", SuperGattCallback.talker)
        val pickerAfterDisconnect = VoiceAudioTrigger.listSelectableDevices(app, includeAllPaired = false)
        assertTrue(pickerAfterDisconnect.connected.none { it.address == toyotaMac })
        assertTrue(pickerAfterDisconnect.paired.any { it.address == toyotaMac && !it.isConnected && it.isSelected })
    }

    @Test
    fun unbondedOrAmbiguousScoOnlyDevice_neverTriggersSelectedDevicesMode() {
        val btManager = app.getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager
        val adapter = btManager.adapter
        val shadowAdapter = shadowOf(adapter)
        shadowAdapter.setEnabled(true)
        shadowOf(app).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)

        val carAMac = "AA:BB:CC:DD:EE:31"
        val carBMac = "AA:BB:CC:DD:EE:32"
        val unbondedMac = "AA:BB:CC:DD:EE:99"

        VoiceAudioTrigger.toggleSavedDevice(
            app,
            VoiceAudioPolicy.SavedDevice(
                id = "mac:$carAMac",
                address = carAMac,
                name = "Car Multimedia",
                isCar = true,
            ),
        )
        VoiceAudioTrigger.toggleSavedDevice(
            app,
            VoiceAudioPolicy.SavedDevice(
                id = "mac:$unbondedMac",
                address = unbondedMac,
                name = "Unbonded Car",
                isCar = true,
            ),
        )
        VoiceAudioTrigger.setScope(app, VoiceAudioPolicy.Scope.SELECTED_DEVICES)
        VoiceAudioTrigger.setIncludeCarMode(app, false)
        VoiceAudioTrigger.setAnnounceOnConnect(app, false)
        VoiceAudioTrigger.setEnabled(app, true)
        awaitMonitoringWork()

        // 1) Unbonded SCO device must NOT trigger even if its MAC matches a saved entry.
        val carA = adapter.getRemoteDevice(carAMac)
        val carB = adapter.getRemoteDevice(carBMac)
        shadowOf(carA).setName("Car Multimedia")
        shadowOf(carA).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        shadowOf(carB).setName("Car Multimedia")
        shadowOf(carB).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        shadowAdapter.setBondedDevices(setOf(carA, carB))
        VoiceAudioTrigger.refreshBondedCacheNow(app)

        shadowOf(audio).setOutputDevices(
            listOf(fakeBtDevice(unbondedMac, "Unbonded Car", AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        )
        VoiceAudioTrigger.refreshState(app, "unbonded_sco")
        assertFalse("Unbonded SCO-only device must never trigger speech", VoiceAudioTrigger.isAutoReadingSpeechActive(app))

        // 2) Ambiguous same-name SCO output with omitted MAC and no HFP profile identity must fail closed.
        shadowOf(audio).setOutputDevices(
            listOf(fakeBtDevice("", "Car Multimedia", AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        )
        VoiceAudioTrigger.refreshState(app, "ambiguous_sco")
        assertFalse("Ambiguous same-name SCO output without MAC must fail closed", VoiceAudioTrigger.isAutoReadingSpeechActive(app))
    }
}

class FakeCarConnectionProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor = query(uri, projection, selection, selectionArgs, sortOrder, null)

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
        cancellationSignal: CancellationSignal?,
    ): Cursor {
        val active = activeQueries.incrementAndGet()
        maxConcurrentQueries.accumulateAndGet(active, ::maxOf)
        lastQueryThreadName = Thread.currentThread().name
        queryCount.incrementAndGet()
        try {
            onQuery?.invoke(cancellationSignal)
            if (!ignoreCancellation) cancellationSignal?.throwIfCanceled()
            val cursor = MatrixCursor(arrayOf(VoiceAudioTrigger.CAR_CONNECTION_COLUMN))
            cursor.addRow(arrayOf(state))
            return cursor
        } finally {
            activeQueries.decrementAndGet()
        }
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        @Volatile
        var state: Int = VoiceAudioTrigger.CONNECTION_TYPE_NOT_CONNECTED
        val queryCount = java.util.concurrent.atomic.AtomicInteger(0)
        val activeQueries = java.util.concurrent.atomic.AtomicInteger(0)
        val maxConcurrentQueries = java.util.concurrent.atomic.AtomicInteger(0)
        @Volatile
        var lastQueryThreadName: String? = null
        @Volatile
        var onQuery: ((CancellationSignal?) -> Unit)? = null
        @Volatile
        var ignoreCancellation = false

        fun reset() {
            state = VoiceAudioTrigger.CONNECTION_TYPE_NOT_CONNECTED
            queryCount.set(0)
            activeQueries.set(0)
            maxConcurrentQueries.set(0)
            lastQueryThreadName = null
            onQuery = null
            ignoreCancellation = false
        }
    }
}

@Implements(TextToSpeech::class)
class VoiceTriggerTestEngine : ShadowTextToSpeech() {
    @Implementation
    fun setAudioAttributes(value: AudioAttributes): Int {
        currentAttributes = value
        return TextToSpeech.SUCCESS
    }

    @Implementation
    override fun speak(
        text: CharSequence?,
        queueMode: Int,
        params: Bundle?,
        utteranceId: String?,
    ): Int {
        attributesAtSpeak = currentAttributes
        lastParams = params
        speakCount++
        return super.speak(text, queueMode, params, utteranceId)
    }

    companion object {
        var currentAttributes: AudioAttributes? = null
        var attributesAtSpeak: AudioAttributes? = null
        var lastParams: Bundle? = null
        var speakCount: Int = 0

        fun reset() {
            currentAttributes = null
            attributesAtSpeak = null
            lastParams = null
            speakCount = 0
        }
    }
}

@Implements(Natives::class)
class VoiceTriggerTestNatives {
    companion object {
        var soundTypeVal: Int = AudioAttributes.USAGE_NOTIFICATION
        var voiceActiveVal: Boolean = false
        var speakAlarmsVal: Boolean = false
        var touchTalkVal: Boolean = false
        var speakMessagesVal: Boolean = false
        var voiceSeparationVal: Int = 60

        fun reset() {
            soundTypeVal = AudioAttributes.USAGE_NOTIFICATION
            voiceActiveVal = false
            speakAlarmsVal = false
            touchTalkVal = false
            speakMessagesVal = false
            voiceSeparationVal = 60
        }

        @JvmStatic @Implementation fun getSoundType(): Int = soundTypeVal
        @JvmStatic @Implementation fun getVoiceActive(): Boolean = voiceActiveVal
        @JvmStatic @Implementation fun speakalarms(): Boolean = speakAlarmsVal
        @JvmStatic @Implementation fun gettouchtalk(): Boolean = touchTalkVal
        @JvmStatic @Implementation fun speakmessages(): Boolean = speakMessagesVal
        @JvmStatic @Implementation fun getVoiceSpeed(): Float = 1.0f
        @JvmStatic @Implementation fun getVoicePitch(): Float = 1.0f
        @JvmStatic @Implementation fun getVoiceSeparation(): Int = voiceSeparationVal
        @JvmStatic @Implementation fun getVoiceTalker(): Int = 0
        @JvmStatic @Implementation fun saveVoice(speed: Float, pitch: Float, sep: Int, talker: Int, active: Boolean) {
            voiceSeparationVal = sep
            voiceActiveVal = active
        }
    }
}
