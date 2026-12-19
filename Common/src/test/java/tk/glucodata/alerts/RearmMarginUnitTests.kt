package tk.glucodata.alerts

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.Applic
import tk.glucodata.Log
import tk.glucodata.WearAlertConfigSyncTests
import tk.glucodata.resetAlertRepositoryFlags

/**
 * B1: the rearm margin is stored canonically in mg/dL and converted to display
 * units on read, with a one-time legacy migration and a plausibility clamp, so
 * a margin written in mg/dL can never become a 10 mmol/L hysteresis after a
 * unit switch. Also pins that a stuck (never-clearing) episode cannot starve
 * lower-priority alert types of delivery.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = RearmMarginUnitTests.TestApplication::class,
    shadows = [WearAlertConfigSyncTests.NativeAlarmSink::class],
)
@ConscryptMode(ConscryptMode.Mode.OFF)
class RearmMarginUnitTests {

    class TestApplication : Applic() {
        override fun onCreate() {}
    }

    private var savedUnit = 0

    @Before
    fun setup() {
        val app = ApplicationProvider.getApplicationContext<TestApplication>()
        Applic.app = app
        savedUnit = Applic.unit
        Applic.unit = 1
        Log.doLog = false
        WearAlertConfigSyncTests.NativeAlarmSink.reset()
        alertPrefs().edit().clear().commit()
        resetAlertRepositoryFlags()
    }

    @After
    fun tearDown() {
        Applic.unit = savedUnit
        alertPrefs().edit().clear().commit()
        resetAlertRepositoryFlags()
    }

    private fun alertPrefs(): SharedPreferences =
        Applic.app.getSharedPreferences("tk.glucodata.alerts", Context.MODE_PRIVATE)

    private fun loadedMargin(type: AlertType): Float =
        AlertRepository.loadConfig(type).rearmMargin
            ?: error("rearmMargin unexpectedly null for $type")

    private fun seedRawRearmMargin(type: AlertType, value: Float) {
        alertPrefs().edit().putFloat("alert_${type.id}_rearmMargin", value).commit()
    }

    private fun persistedMargin(type: AlertType): Float =
        alertPrefs().getFloat("alert_${type.id}_rearmMargin", Float.NaN)

    // Mirrors AlertRuntimeManager.standardGlucoseAlertTypes priority order.
    private val priority = listOf(
        AlertType.VERY_LOW,
        AlertType.LOW,
        AlertType.VERY_HIGH,
        AlertType.HIGH,
        AlertType.PRE_LOW,
        AlertType.PRE_HIGH,
    )

    private companion object {
        const val REARM_MARGIN_MIGRATION_KEY = "alert_rearm_margin_unit_v1"
    }

    // ------------------------------------------------------------ repository

    @Test
    fun marginSavedInMgDlReadsBackAsSamePhysicalMarginInMmolAndBack() {
        Applic.unit = 0
        val config = AlertDefaults.defaultConfig(AlertType.VERY_LOW, isMmol = false).copy(
            enabled = true,
            threshold = 58f,
            rearmMargin = 10f,
        )
        AlertRepository.saveConfig(config)
        // Canonical store: written in mg/dL.
        assertEquals(10f, persistedMargin(AlertType.VERY_LOW), 0.01f)

        Applic.unit = 1
        assertEquals(0.6f, loadedMargin(AlertType.VERY_LOW), 0.05f)

        Applic.unit = 0
        // Back in mg/dL the same physical margin reads ~10 again (tolerance
        // covers a migration re-persist of 0.6 mmol -> ~10.8 mg/dL).
        assertEquals(10f, loadedMargin(AlertType.VERY_LOW), 1.0f)
    }

    @Test
    fun marginSavedInMmolModeIsStoredCanonicallyInMgDl() {
        Applic.unit = 1
        val config = AlertDefaults.defaultConfig(AlertType.VERY_LOW, isMmol = true).copy(
            enabled = true,
            rearmMargin = 0.6f,
        )
        AlertRepository.saveConfig(config)
        // Canonical store: 0.6 mmol/L == 0.6 * 18.0182 mg/dL.
        assertEquals(0.6f * 18.0182f, persistedMargin(AlertType.VERY_LOW), 0.5f)

        // Read back in mmol/L: the same physical margin survives a save/load cycle.
        assertEquals(0.6f, loadedMargin(AlertType.VERY_LOW), 0.05f)

        // And in mg/dL mode the same physical margin reads ~10.8 mg/dL.
        Applic.unit = 0
        assertEquals(0.6f * 18.0182f, loadedMargin(AlertType.VERY_LOW), 0.5f)
    }

    @Test
    fun legacyMgDlMarginInMmolModeIsMigratedToCanonicalMgDl() {
        Applic.unit = 1
        seedRawRearmMargin(AlertType.VERY_LOW, 10.0f)

        assertEquals(0.6f, loadedMargin(AlertType.VERY_LOW), 0.05f)
        // Re-persisted canonically in mg/dL: 0.6 mmol * 18.0182 ~= 10.8.
        assertEquals(10.8f, persistedMargin(AlertType.VERY_LOW), 0.5f)
        assertTrue(alertPrefs().getBoolean(REARM_MARGIN_MIGRATION_KEY, false))

        // One-time only: a fresh in-memory flag must not convert again, the
        // persisted migration key alone guards the canonical value.
        resetAlertRepositoryFlags()
        assertEquals(0.6f, loadedMargin(AlertType.VERY_LOW), 0.05f)
        assertEquals(10.8f, persistedMargin(AlertType.VERY_LOW), 0.5f)
    }

    @Test
    fun legacyMgDlMarginInMgDlModeIsLeftAlone() {
        Applic.unit = 0
        seedRawRearmMargin(AlertType.VERY_LOW, 10.0f)

        assertEquals(10.0f, loadedMargin(AlertType.VERY_LOW), 0.01f)
        assertEquals(10.0f, persistedMargin(AlertType.VERY_LOW), 0.01f)
    }

    @Test
    fun legacyMmolMarginInMmolModeSurvivesMigration() {
        Applic.unit = 1
        seedRawRearmMargin(AlertType.VERY_LOW, 0.6f)

        assertEquals(0.6f, loadedMargin(AlertType.VERY_LOW), 0.05f)

        // Still the same physical margin after a fresh process-style reload
        // (in-memory flag reset, migration key persists).
        resetAlertRepositoryFlags()
        assertEquals(0.6f, loadedMargin(AlertType.VERY_LOW), 0.05f)
    }

    @Test
    fun implausibleCanonicalMarginInMmolModeFallsBackToUnitDefault() {
        Applic.unit = 1
        // 180 mg/dL canonical (= 10 mmol) survived migration; the read clamp
        // must ignore it instead of re-arming with a 10 mmol hysteresis.
        seedRawRearmMargin(AlertType.VERY_LOW, 180f)
        alertPrefs().edit().putBoolean(REARM_MARGIN_MIGRATION_KEY, true).commit()

        assertEquals(
            AlertDefaults.THRESHOLD_REARM_MARGIN_MMOL,
            loadedMargin(AlertType.VERY_LOW),
            0.001f,
        )
    }

    @Test
    fun implausibleCanonicalMarginInMgDlModeFallsBackToUnitDefault() {
        Applic.unit = 0
        seedRawRearmMargin(AlertType.VERY_LOW, 180f)
        alertPrefs().edit().putBoolean(REARM_MARGIN_MIGRATION_KEY, true).commit()

        assertEquals(
            AlertDefaults.THRESHOLD_REARM_MARGIN_MGDL,
            loadedMargin(AlertType.VERY_LOW),
            0.001f,
        )
    }

    @Test
    fun plausibleLargeCanonicalMarginIsPreserved() {
        alertPrefs().edit().putBoolean(REARM_MARGIN_MIGRATION_KEY, true).commit()

        Applic.unit = 1
        seedRawRearmMargin(AlertType.VERY_LOW, 36f) // 2.0 mmol: large but in range
        assertEquals(2.0f, loadedMargin(AlertType.VERY_LOW), 0.05f)

        Applic.unit = 0
        seedRawRearmMargin(AlertType.VERY_LOW, 50f) // UI maximum in mg/dL
        assertEquals(50f, loadedMargin(AlertType.VERY_LOW), 0.01f)
    }

    @Test
    fun zeroMarginOptOutSurvivesUnitSwitch() {
        Applic.unit = 0
        AlertRepository.saveConfig(
            AlertDefaults.defaultConfig(AlertType.VERY_LOW, isMmol = false).copy(
                enabled = true,
                threshold = 58f,
                rearmMargin = 0f,
            )
        )
        assertEquals(0f, persistedMargin(AlertType.VERY_LOW), 0f)

        Applic.unit = 1
        assertEquals(0f, loadedMargin(AlertType.VERY_LOW), 0f)

        Applic.unit = 0
        assertEquals(0f, loadedMargin(AlertType.VERY_LOW), 0f)
    }

    @Test
    fun legacyZeroMarginInMmolModeStaysZeroAfterMigration() {
        Applic.unit = 1
        seedRawRearmMargin(AlertType.VERY_LOW, 0f)

        assertEquals(0f, loadedMargin(AlertType.VERY_LOW), 0f)
        assertEquals(0f, persistedMargin(AlertType.VERY_LOW), 0f)
    }

    // ------------------------------------------------------------- selection

    @Test
    fun deliveryOwnerPicksFirstEligibleActiveTypeInPriorityOrder() {
        // VERY_LOW is stuck active but its episode already fired; LOW just entered.
        val owner = StandardAlertSelection.deliveryOwner(
            priority,
            setOf(AlertType.VERY_LOW, AlertType.LOW),
        ) { it == AlertType.LOW }
        assertEquals(AlertType.LOW, owner)

        // When several are eligible, priority order decides.
        val firstEligible = StandardAlertSelection.deliveryOwner(
            priority,
            setOf(AlertType.LOW, AlertType.HIGH),
        ) { true }
        assertEquals(AlertType.LOW, firstEligible)
    }

    @Test
    fun deliveryOwnerFallsBackToFirstActiveTypeWhenNoneEligible() {
        val owner = StandardAlertSelection.deliveryOwner(
            priority,
            setOf(AlertType.VERY_LOW, AlertType.LOW),
        ) { false }
        assertEquals(AlertType.VERY_LOW, owner)
    }

    @Test
    fun deliveryOwnerReturnsNullWhenNothingActive() {
        val owner = StandardAlertSelection.deliveryOwner(priority, emptySet()) { true }
        assertNull(owner)
    }

    @Test
    fun deliveryOwnerIgnoresEligibleButInactiveTypes() {
        // Eligibility alone never selects an inactive type; the fallback is
        // the first ACTIVE type (state bookkeeping only).
        val owner = StandardAlertSelection.deliveryOwner(
            priority,
            setOf(AlertType.LOW),
        ) { it == AlertType.VERY_LOW }
        assertEquals(AlertType.LOW, owner)
    }

    // ------------------------------------------------------------- scenario

    @Test
    fun stuckVeryLowEpisodeDoesNotStarveFreshLowDelivery() {
        // The reported night: VERY_LOW threshold 3.2 with a legacy 10.0 margin
        // read in mmol/L, so its episode can never clear (3.9 < 3.2 + 10.0).
        // LOW (threshold 4.0, margin 0.6) is crossed fresh at the same value.
        val episodes = AlertEpisodeState<AlertType>()
        episodes.update(setOf(AlertType.VERY_LOW)) // long-active, already fired

        val configs = mapOf(
            AlertType.VERY_LOW to AlertConfig(
                type = AlertType.VERY_LOW,
                enabled = true,
                threshold = 3.2f,
                rearmMargin = 10.0f,
            ),
            AlertType.LOW to AlertConfig(
                type = AlertType.LOW,
                enabled = true,
                threshold = 4.0f,
                rearmMargin = 0.6f,
            ),
        )
        val active = StandardGlucoseAlertEvaluator.resolveActive(
            glucoseValue = 3.9f,
            rate = 0f,
            configs = configs,
            alertTypes = listOf(AlertType.VERY_LOW, AlertType.LOW),
            isMmol = true,
            isConfigActive = { true },
            wasConditionActive = { it == AlertType.VERY_LOW },
        )
        assertTrue(AlertType.VERY_LOW in active) // stuck by the 10 mmol margin
        assertTrue(AlertType.LOW in active) // fresh entry below 4.0

        val transition = episodes.update(active.keys)
        assertFalse(transition.shouldTryFire(AlertType.VERY_LOW))
        assertTrue(transition.shouldTryFire(AlertType.LOW))

        // A delivery attempt must be possible for LOW despite the stuck
        // higher-priority episode.
        assertEquals(
            AlertType.LOW,
            StandardAlertSelection.deliveryOwner(priority, active.keys, transition::shouldTryFire),
        )
    }
}
