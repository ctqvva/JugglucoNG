package tk.glucodata

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.alerts.AlertConfig
import tk.glucodata.alerts.AlertDefaults
import tk.glucodata.alerts.AlertDeliveryMode
import tk.glucodata.alerts.AlertNotificationDismissAction
import tk.glucodata.alerts.AlertRepository
import tk.glucodata.alerts.AlertType
import tk.glucodata.alerts.HapticProfile

/**
 * Resets AlertRepository's one-time migration/cleanup flags and cached
 * native loss-wait value between Robolectric cases.
 */
internal fun resetAlertRepositoryFlags() {
    listOf(
        "defaultThresholdMigrationDone",
        "hiddenLegacyAlertCleanupDone",
    ).forEach { name ->
        val field = AlertRepository::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.setBoolean(AlertRepository, false)
    }
    val lossField = AlertRepository::class.java.getDeclaredField("cachedNativeLossWaitMinutes")
    lossField.isAccessible = true
    lossField.set(AlertRepository, null)
    val warningsField = AlertRepository::class.java.getDeclaredField("lastRearmMarginWarningByType")
    warningsField.isAccessible = true
    (warningsField.get(AlertRepository) as? MutableMap<*, *>)?.clear()
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = WearAlertConfigSyncTests.TestApplication::class,
    shadows = [WearAlertConfigSyncTests.NativeAlarmSink::class],
)
@ConscryptMode(ConscryptMode.Mode.OFF)
class WearAlertConfigSyncTests {

    class TestApplication : Applic() {
        override fun onCreate() {}
    }

    @Implements(value = Natives::class, callThroughByDefault = false)
    class NativeAlarmSink {
        companion object {
            var low = 3.6f
            var high = 9.0f
            var veryLow = 3.2f
            var veryHigh = 12.0f
            var preLow = 3.9f
            var preHigh = 8.0f
            var hasLow = true
            var hasHigh = true
            var hasVeryLow = true
            var hasVeryHigh = true
            var hasPreLow = false
            var hasPreHigh = false
            var hasLoss = false
            val disturb = HashMap<Int, Boolean>()
            val sound = HashMap<Int, Boolean>()
            val vibrate = HashMap<Int, Boolean>()
            val flash = HashMap<Int, Boolean>()
            val ringUri = HashMap<Int, String>()
            val duration = HashMap<Int, Int>()
            val suspension = HashMap<Int, Short>()
            var lastGlucoseTimeMs = 0L

            fun reset() {
                low = 3.6f
                high = 9.0f
                veryLow = 3.2f
                veryHigh = 12.0f
                preLow = 3.9f
                preHigh = 8.0f
                hasLow = true
                hasHigh = true
                hasVeryLow = true
                hasVeryHigh = true
                hasPreLow = false
                hasPreHigh = false
                hasLoss = false
                disturb.clear()
                sound.clear()
                vibrate.clear()
                flash.clear()
                ringUri.clear()
                duration.clear()
                suspension.clear()
                lastGlucoseTimeMs = 0L
            }

            @JvmStatic @Implementation fun alarmlow(): Float = low
            @JvmStatic @Implementation fun alarmhigh(): Float = high
            @JvmStatic @Implementation fun alarmverylow(): Float = veryLow
            @JvmStatic @Implementation fun alarmveryhigh(): Float = veryHigh
            @JvmStatic @Implementation fun alarmprelow(): Float = preLow
            @JvmStatic @Implementation fun alarmprehigh(): Float = preHigh
            @JvmStatic @Implementation fun hasalarmlow(): Boolean = hasLow
            @JvmStatic @Implementation fun hasalarmhigh(): Boolean = hasHigh
            @JvmStatic @Implementation fun hasalarmverylow(): Boolean = hasVeryLow
            @JvmStatic @Implementation fun hasalarmveryhigh(): Boolean = hasVeryHigh
            @JvmStatic @Implementation fun hasalarmprelow(): Boolean = hasPreLow
            @JvmStatic @Implementation fun hasalarmprehigh(): Boolean = hasPreHigh
            @JvmStatic @Implementation fun hasalarmloss(): Boolean = hasLoss

            @JvmStatic @Implementation
            fun setalarms(
                alow: Float,
                ahigh: Float,
                toofast: Boolean,
                tooslow: Boolean,
                available: Boolean,
                loss: Boolean,
            ) {
                low = alow
                high = ahigh
                hasLow = toofast
                hasHigh = tooslow
                hasLoss = loss
            }

            @JvmStatic @Implementation
            fun setAdvancedAlarms(
                vLow: Float,
                vHigh: Float,
                hasVLow: Boolean,
                hasVHigh: Boolean,
                hasPLow: Boolean,
                hasPHigh: Boolean,
                pLow: Float,
                pHigh: Float,
            ) {
                veryLow = vLow
                veryHigh = vHigh
                hasVeryLow = hasVLow
                hasVeryHigh = hasVHigh
                hasPreLow = hasPLow
                hasPreHigh = hasPHigh
                preLow = pLow
                preHigh = pHigh
            }

            @JvmStatic @Implementation
            fun setAlertConfig(type: Int, threshold: Float, enabled: Boolean) {
                if (type <= 4) {
                    setalarms(
                        if (type == 0) threshold else low,
                        if (type == 1) threshold else high,
                        if (type == 0) enabled else hasLow,
                        if (type == 1) enabled else hasHigh,
                        false,
                        if (type == 4) enabled else hasLoss,
                    )
                } else if (type <= 8) {
                    setAdvancedAlarms(
                        if (type == 5) threshold else veryLow,
                        if (type == 6) threshold else veryHigh,
                        if (type == 5) enabled else hasVeryLow,
                        if (type == 6) enabled else hasVeryHigh,
                        if (type == 7) enabled else hasPreLow,
                        if (type == 8) enabled else hasPreHigh,
                        if (type == 7) threshold else preLow,
                        if (type == 8) threshold else preHigh,
                    )
                }
            }

            @JvmStatic @Implementation fun getalarmdisturb(type: Int): Boolean = disturb[type] ?: false
            @JvmStatic @Implementation fun setalarmdisturb(type: Int, value: Boolean) { disturb[type] = value }
            @JvmStatic @Implementation fun alarmhassound(type: Int): Boolean = sound[type] ?: true
            @JvmStatic @Implementation fun alarmhasvibration(type: Int): Boolean = vibrate[type] ?: true
            @JvmStatic @Implementation fun alarmhasflash(type: Int): Boolean = flash[type] ?: false
            @JvmStatic @Implementation fun readalarmsuspension(type: Int): Short = suspension[type] ?: 30
            @JvmStatic @Implementation fun writealarmsuspension(type: Int, value: Short) { suspension[type] = value }
            @JvmStatic @Implementation fun writealarmduration(type: Int, value: Int) { duration[type] = value }
            @JvmStatic @Implementation fun lastglucosetime(): Long = lastGlucoseTimeMs
            @JvmStatic @Implementation
            fun writering(type: Int, uri: String, hasSound: Boolean, hasFlash: Boolean, hasVibrate: Boolean) {
                ringUri[type] = uri
                sound[type] = hasSound
                flash[type] = hasFlash
                vibrate[type] = hasVibrate
            }
        }
    }

    private var savedUnit = 0
    private var savedGlucoseAlarms: GlucoseAlarmHandler? = null
    private var savedLastFoundL = 0L

    @Before
    fun setup() {
        val app = ApplicationProvider.getApplicationContext<TestApplication>()
        Applic.app = app
        savedUnit = Applic.unit
        savedGlucoseAlarms = SuperGattCallback.glucosealarms
        savedLastFoundL = SuperGattCallback.lastfoundL
        Applic.unit = 1
        Log.doLog = false
        NativeAlarmSink.reset()
        app.getSharedPreferences("tk.glucodata.alerts", Context.MODE_PRIVATE).edit().clear().commit()
        resetAlertRepositoryFlags()
    }

    @After
    fun tearDown() {
        Applic.unit = savedUnit
        SuperGattCallback.glucosealarms = savedGlucoseAlarms
        SuperGattCallback.lastfoundL = savedLastFoundL
        Applic.app.getSharedPreferences("tk.glucodata.alerts", Context.MODE_PRIVATE).edit().clear().commit()
        resetAlertRepositoryFlags()
    }

    @Test
    fun roundTripsThresholdsSoundDeliveryEvaluationAndGlobals() {
        val high = AlertDefaults.defaultConfig(AlertType.HIGH, isMmol = true).copy(
            enabled = true,
            threshold = 10.0f,
            rearmMargin = 0f,
            fallRateSuppress = 1.5f,
            deliveryMode = AlertDeliveryMode.NOTIFICATION_ONLY,
            overrideDND = true,
            soundEnabled = false,
            vibrationEnabled = true,
            soundDelayEnabled = true,
            soundDelaySeconds = 45,
            defaultSnoozeMinutes = 25,
            alarmDurationSeconds = 12,
            timeRangeEnabled = true,
            activeStartHour = 22,
            activeStartMinute = 30,
            activeEndHour = 7,
            activeEndMinute = 15,
            retryEnabled = true,
            retryIntervalMinutes = 8,
            retryCount = 4,
        )
        val falling = AlertDefaults.defaultConfig(AlertType.FALLING_FAST, isMmol = true).copy(
            enabled = true,
            deltaThreshold = 0.8f,
            deltaCount = 4,
            deltaBorder = 6.5f,
            deltaIntervalMinutes = 5,
            earlyTriggerEnabled = true,
            soundEnabled = false,
        )
        val expiry = AlertDefaults.defaultConfig(AlertType.SENSOR_EXPIRY, isMmol = true).copy(
            enabled = true,
            expiryWarningMinutes = setOf(1440, 360, 60),
        )
        val snapshot = WearAlertConfigSync.Snapshot(
            sourceIsMmol = true,
            configs = listOf(high, falling, expiry),
            sameDirectionSuppressionMinutes = 12,
            acknowledgedHighCoverageEnabled = false,
            notificationDismissAction = AlertNotificationDismissAction.SNOOZE,
        )

        val encoded = WearAlertConfigSync.encode(snapshot)
        val wire = encoded.toString(Charsets.UTF_8)
        assertTrue(wire.startsWith("${WearProtocol.versionLine()}\n"))
        assertFalse(wire.contains(":soundVol="))
        assertFalse(wire.contains(":haptic="))

        val decoded = WearAlertConfigSync.decode(encoded)
        assertNotNull(decoded)
        assertEquals(snapshot, decoded)
    }

    @Test
    fun unsupportedAlarmTypePreventsReceiptButKnownTypesStillApply() {
        val known = AlertDefaults.defaultConfig(AlertType.HIGH, isMmol = true)
        val wire = WearAlertConfigSync.encode(WearAlertConfigSync.Snapshot(true, listOf(known)))
        val mixed = wire + "a:999999:enabled=true\na:999999:threshold=12\n".toByteArray()
        var receipts = 0
        fun apply(payload: ByteArray) {
            val decoded = checkNotNull(WearAlertConfigSync.decode(payload))
            assertEquals(listOf(AlertType.HIGH), decoded.configs.map { it.type })
            assertEquals(1, WearAlertConfigSync.apply(decoded, targetIsMmol = true) { receipts++ })
        }
        apply(mixed)
        assertEquals(0, receipts)
        apply(wire)
        assertEquals(1, receipts)
    }

    @Test
    fun rejectsEmptyMalformedAndFutureProtocolPayloads() {
        assertNull(WearAlertConfigSync.decode(null))
        assertNull(WearAlertConfigSync.decode(ByteArray(0)))
        assertNull(WearAlertConfigSync.decode("garbage".toByteArray()))
        assertNull(WearAlertConfigSync.decode("v:1\nunit=1\n".toByteArray()))
        assertNull(WearAlertConfigSync.decode("v:${WearProtocol.VERSION + 1}\nunit=1\na:1:enabled=true\n".toByteArray()))
    }

    @Test
    fun convertsDisplayUnitFieldsOnlyWhenUnitsDiffer() {
        val phoneHighMmol = AlertConfig(
            type = AlertType.HIGH,
            enabled = true,
            threshold = 10.0f,
            rearmMargin = 0.6f,
            fallRateSuppress = 1.5f, // mg/dL per minute — must NOT be converted
            deltaThreshold = 0.6f,
            deltaBorder = 10.0f,
            customSoundUri = "content://phone/ringtone/1",
            flashEnabled = true,
            soundVolumePercent = 35,
            hapticProfile = HapticProfile.STRONG,
            soundEnabled = false,
            vibrationEnabled = true,
        )
        val watchLocal = AlertConfig(
            type = AlertType.HIGH,
            customSoundUri = "content://watch/ringtone/local",
            flashEnabled = false,
            soundVolumePercent = 85,
            hapticProfile = HapticProfile.SOFT,
            soundEnabled = true,
            vibrationEnabled = false,
        )

        // Same unit: verbatim threshold; local ringtone, flash, volume, and haptic profile preserved,
        // while phone sound/vibration enablement syncs.
        val sameUnit = WearAlertConfigSync.resolveForTarget(phoneHighMmol, watchLocal, sourceIsMmol = true, targetIsMmol = true)
        assertEquals(10.0f, sameUnit.threshold)
        assertEquals(0.6f, sameUnit.rearmMargin)
        assertEquals(1.5f, sameUnit.fallRateSuppress)
        assertEquals("content://watch/ringtone/local", sameUnit.customSoundUri)
        assertFalse(sameUnit.flashEnabled)
        assertEquals(85, sameUnit.soundVolumePercent)
        assertEquals(HapticProfile.SOFT, sameUnit.hapticProfile)
        assertFalse(sameUnit.soundEnabled)
        assertTrue(sameUnit.vibrationEnabled)

        // Different unit (mmol/L -> mg/dL): converts glucose fields, leaves fallRateSuppress intact.
        val toMgdl = WearAlertConfigSync.resolveForTarget(phoneHighMmol, watchLocal, sourceIsMmol = true, targetIsMmol = false)
        assertEquals(180f, toMgdl.threshold)
        assertEquals(11f, toMgdl.rearmMargin)
        assertEquals(1.5f, toMgdl.fallRateSuppress)
        assertEquals(11f, toMgdl.deltaThreshold)
        assertEquals(180f, toMgdl.deltaBorder)

        // Opt-out 0f stays 0f across unit conversion.
        assertEquals(0f, WearAlertConfigSync.convertDisplayUnit(0f, sourceIsMmol = true, targetIsMmol = false))
    }

    @Test
    fun applyingPhoneConfigsSyncsLegacyThresholdAndDisabledSoundWithoutMigrationClobber() {
        // Watch starts on legacy/default values (High=9.0, Low=3.6, sound=true).
        // Phone sends High=10.0 (which equals LEGACY_HIGH_THRESHOLD_MMOL), Low=3.9,
        // VeryLow=3.1, and soundEnabled=false.
        val snapshot = WearAlertConfigSync.Snapshot(
            sourceIsMmol = true,
            configs = listOf(
                AlertConfig(
                    type = AlertType.HIGH,
                    enabled = true,
                    threshold = 10.0f,
                    soundEnabled = false,
                    vibrationEnabled = true,
                    overrideDND = false,
                    deliveryMode = AlertDeliveryMode.NOTIFICATION_ONLY,
                ),
                AlertConfig(
                    type = AlertType.LOW,
                    enabled = true,
                    threshold = 3.9f,
                    soundEnabled = false,
                    overrideDND = true,
                ),
                AlertConfig(
                    type = AlertType.VERY_LOW,
                    enabled = true,
                    threshold = 3.1f,
                    soundEnabled = false,
                ),
                AlertConfig(
                    type = AlertType.PERSISTENT_HIGH,
                    enabled = true,
                    threshold = 10.0f,
                    durationMinutes = 45,
                    soundEnabled = false,
                ),
            ),
            sameDirectionSuppressionMinutes = 10,
            acknowledgedHighCoverageEnabled = false,
            notificationDismissAction = AlertNotificationDismissAction.SNOOZE,
        )

        val applied = WearAlertConfigSync.apply(snapshot, targetIsMmol = true)
        assertEquals(4, applied)

        // Simulate a later fresh load (even if in-memory migration flag resets).
        resetAlertRepositoryFlags()

        val loadedHigh = AlertRepository.loadConfig(AlertType.HIGH)
        assertEquals(10.0f, loadedHigh.threshold!!, 0.01f)
        assertFalse(loadedHigh.soundEnabled)
        assertFalse(NativeAlarmSink.sound[AlertType.HIGH.id]!!)
        assertEquals(AlertDeliveryMode.NOTIFICATION_ONLY, loadedHigh.deliveryMode)
        assertTrue(AlertRepository.isOverrideDndFromPhone(AlertType.HIGH.id))
        assertFalse(loadedHigh.overrideDND)

        val loadedLow = AlertRepository.loadConfig(AlertType.LOW)
        assertEquals(3.9f, loadedLow.threshold!!, 0.01f)
        assertFalse(loadedLow.soundEnabled)
        assertTrue(loadedLow.overrideDND)

        val loadedVeryLow = AlertRepository.loadConfig(AlertType.VERY_LOW)
        assertEquals(3.1f, loadedVeryLow.threshold!!, 0.01f)
        assertFalse(loadedVeryLow.soundEnabled)

        val loadedPersistent = AlertRepository.loadConfig(AlertType.PERSISTENT_HIGH)
        assertEquals(10.0f, loadedPersistent.threshold!!, 0.01f)
        assertEquals(45, loadedPersistent.durationMinutes)
        assertFalse(loadedPersistent.soundEnabled)

        assertEquals(10, AlertRepository.loadSameDirectionSuppressionMinutes())
        assertFalse(AlertRepository.loadAcknowledgedHighCoverageEnabled())
        assertEquals(AlertNotificationDismissAction.SNOOZE, AlertRepository.loadNotificationDismissAction())
    }

    @Test
    fun applyingSyncedLossConfigDoesNotResetLossTimerOrMutateLastFound() {
        var setLossAlarmCalls = 0
        SuperGattCallback.glucosealarms = object : GlucoseAlarmHandler {
            override fun handlealarm() = Unit
            override fun setLossAlarm() {
                setLossAlarmCalls++
            }
            override fun setagealarm(numsec: Long, showtime: Long) = Unit
        }
        val oldReadingMs = System.currentTimeMillis() - 15 * 60 * 1000L
        SuperGattCallback.lastfoundL = oldReadingMs
        NativeAlarmSink.lastGlucoseTimeMs = oldReadingMs
        NativeAlarmSink.hasLoss = true
        NativeAlarmSink.suspension[AlertType.LOSS.id] = 20

        // Routine sync repeating the same enabled LOSS config must not touch setLossAlarm or lastfoundL.
        val sameLoss = WearAlertConfigSync.Snapshot(
            sourceIsMmol = true,
            configs = listOf(
                AlertConfig(
                    type = AlertType.LOSS,
                    enabled = true,
                    durationMinutes = 20,
                    soundEnabled = false,
                ),
            ),
        )
        assertEquals(1, WearAlertConfigSync.apply(sameLoss, targetIsMmol = true))
        assertEquals(0, setLossAlarmCalls)
        assertEquals(oldReadingMs, SuperGattCallback.lastfoundL)

        // Changing LOSS wait duration still must never reset lastfoundL to "now" or invoke setLossAlarm().
        val shorterLoss = WearAlertConfigSync.Snapshot(
            sourceIsMmol = true,
            configs = listOf(
                AlertConfig(
                    type = AlertType.LOSS,
                    enabled = true,
                    durationMinutes = 10,
                    soundEnabled = false,
                ),
            ),
        )
        assertEquals(1, WearAlertConfigSync.apply(shorterLoss, targetIsMmol = true))
        assertEquals(0, setLossAlarmCalls)
        assertEquals(oldReadingMs, SuperGattCallback.lastfoundL)
        assertEquals(10.toShort(), NativeAlarmSink.suspension[AlertType.LOSS.id])
    }

    @Test
    fun deliveryResendsIdenticalSnapshotOnSubsequentRequests() {
        val sent = mutableListOf<Pair<String?, String>>()
        val delivery = WearPrefsDelivery(
            encode = { "v:1\nunit=1\na:1:enabled=true\n".toByteArray(Charsets.UTF_8) },
            send = { node, bytes -> sent += node to bytes.toString(Charsets.UTF_8) },
        )

        delivery.pushTo("watch-1")
        delivery.pushTo("watch-1")
        delivery.push()

        assertEquals(3, sent.size)
        assertEquals("watch-1", sent[0].first)
        assertEquals("watch-1", sent[1].first)
        assertNull(sent[2].first)
    }
}
