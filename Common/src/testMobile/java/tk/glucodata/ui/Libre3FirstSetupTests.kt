package tk.glucodata.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.material3.Text
import androidx.compose.runtime.remember
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tk.glucodata.Applic
import tk.glucodata.AutoSensorSwitch
import tk.glucodata.R
import tk.glucodata.WatchInterop
import tk.glucodata.drivers.libre3.Libre3Persistence
import tk.glucodata.drivers.libre3.Libre3IdentityProvisioning
import tk.glucodata.drivers.libre3.Libre3Lingo
import tk.glucodata.drivers.libre3.Libre3ReviewApplication
import tk.glucodata.drivers.libre3.Libre3ReviewNatives
import tk.glucodata.drivers.libre3.Libre3SensorRecord
import tk.glucodata.ui.setup.LibreSetupWizard

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Libre3ReviewApplication::class, shadows = [Libre3ReviewNatives::class])
class Libre3FirstSetupTests {
    @get:Rule val compose = createComposeRule()
    private lateinit var app: Applic

    @Before fun freshInstall() {
        app = RuntimeEnvironment.getApplication() as Applic
        Applic.app = app
        Libre3ReviewNatives.reset()
        for (name in listOf(Libre3Persistence.PREFS_NAME, Libre3Persistence.SETTINGS_PREFS_NAME, "tk.glucodata_preferences")) {
            app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test fun settingsAndSearchFollowLocalPairingsEvenWithoutReadings() {
        compose.setContent { Text(if (rememberLibre3SettingsAvailable(LocalContext.current)) "shown" else "hidden") }
        fun libreSearchEntries() = SettingsSearchIndex.resolve(app) { condition ->
            condition != SettingsSearchCondition.LIBRE3 || Libre3Persistence.hasPairedSensors(app)
        }.filter { it.item.entry.target == SettingsSearchTarget.Route("settings/libre3") }

        assertTrue(libreSearchEntries().isEmpty())
        compose.onNodeWithText("hidden").assertExists()
        compose.runOnIdle {
            Libre3Persistence.setCustomIdentitySource(app, Libre3IdentityProvisioning.defaultSource)
            tk.glucodata.Natives.setlibreAccountIDnumber(0x11223344L)
        }
        assertTrue(libreSearchEntries().isEmpty())
        compose.onNodeWithText("hidden").assertExists()

        compose.runOnIdle {
            Libre3Persistence.saveSensor(
                app,
                Libre3SensorRecord(
                    sensorId = "0D1234ABC",
                    bleAddress = "12:34:56:78:90:AB",
                    blePin = ByteArray(4),
                    startTimeMs = 0L,
                    warmupMinutes = 0,
                    wearMinutes = 14 * 24 * 60,
                    receiverId = 1001L,
                    firmware = "",
                    securityVersion = 3,
                    productType = Libre3Lingo.PRODUCT_TYPE,
                ),
            )
        }
        compose.onNodeWithText("shown").assertExists()
        assertEquals(2, libreSearchEntries().size)
        compose.runOnIdle { Libre3Persistence.removeSensor(app, "0D1234ABC") }
        compose.onNodeWithText("hidden").assertExists()
        assertTrue(libreSearchEntries().isEmpty())
    }

    @Test fun firstSetupWizardOpensControlsAndKeepsCredentialToolsCollapsed() {
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) {
                LibreSetupWizard(onDismiss = {}, onScanNfc = {})
            }
        }
        compose.onNodeWithText(app.getString(R.string.libre3_managed_title)).performScrollTo().performClick()
        compose.onNodeWithText(app.getString(R.string.libre3_managed_receiver_account)).assertExists()
        compose.onNodeWithText(app.getString(R.string.libre3_managed_identity_import)).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.libre3_managed_credentials)).performScrollTo().performClick()
        compose.onNodeWithText(app.getString(R.string.libre3_managed_identity_import)).assertExists()
        compose.onNodeWithText(app.getString(R.string.libre3_managed_source_url)).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.libre3_managed_source_title)).performScrollTo().performClick()
        compose.onNodeWithText(app.getString(R.string.libre3_managed_source_url)).assertExists()
    }

    @Test fun automaticSwitchPreferencePersistsEvenIfWatchPushIsUnavailable() {
        WatchInterop.setAutoSensorSwitch("no-watch", true)
        assertTrue(AutoSensorSwitch.isEnabled())
        WatchInterop.setAutoSensorSwitch("no-watch", false)
        assertFalse(AutoSensorSwitch.isEnabled())
    }
    @Test fun receiverSaveFailureIsShownAndCanBeRetriedWithoutCrashingSettings() {
        Libre3Persistence.setReceiverSource(app, Libre3Persistence.RECEIVER_OWN)
        val original = app.getSharedPreferences(Libre3Persistence.PREFS_NAME, Context.MODE_PRIVATE)
        var failWrites = true
        fun failedStorageContext(base: Context) = object : ContextWrapper(base) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name != Libre3Persistence.PREFS_NAME) super.getSharedPreferences(name, mode) else object : SharedPreferences by original {
                    override fun edit(): SharedPreferences.Editor {
                        val delegate = original.edit()
                        return object : SharedPreferences.Editor by delegate {
                            override fun putLong(key: String, value: Long): SharedPreferences.Editor { delegate.putLong(key, value); return this }
                            override fun commit(): Boolean { val saved = delegate.commit(); return saved && !failWrites }
                        }
                    }
                }
        }
        lateinit var context: Context
        compose.setContent {
            val activityContext = LocalContext.current
            context = remember { failedStorageContext(activityContext) }
            CompositionLocalProvider(LocalContext provides context) {
                JugglucoTheme(ThemeMode.DARK) { Libre3SettingsScreen(onBack = {}) }
            }
        }
        val error = app.getString(R.string.libre3_managed_receiver_save_failed)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(error).assertExists()
        assertTrue(runCatching { tk.glucodata.drivers.libre3.Libre3ManagedNfc.receiverId(context) }.isFailure)
        failWrites = false
        compose.onNodeWithText(app.getString(R.string.ottai_retry)).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText(error).fetchSemanticsNodes().isEmpty() }
        assertTrue(tk.glucodata.drivers.libre3.Libre3ManagedNfc.receiverId(context) != 0L)
    }

    @Test fun fetchedAndManualAccountChangesRefreshTheOpenReceiverDisplay() {
        compose.setContent { JugglucoTheme(ThemeMode.DARK) { Libre3ManagedDriverSection() } }
        val missing = app.getString(R.string.libre3_managed_receiver_none)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(missing, substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { tk.glucodata.Natives.setlibreAccountID("fetched-test-account") }
        val fetched = tk.glucodata.drivers.libre3.Libre3ReceiverId.toWireHex(0x11223344L)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(fetched, substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0x11223344L, tk.glucodata.drivers.libre3.Libre3ManagedNfc.receiverId(app))
        compose.runOnIdle { tk.glucodata.Natives.setlibreAccountIDnumber(0x55667788L) }
        val manual = tk.glucodata.drivers.libre3.Libre3ReceiverId.toWireHex(0x55667788L)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(manual, substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0x55667788L, tk.glucodata.drivers.libre3.Libre3ManagedNfc.receiverId(app))
    }

    @Test fun failedSettingsMigrationStillAllowsSetupToOpenAndRetry() {
        val legacy = app.getSharedPreferences(Libre3Persistence.PREFS_NAME, Context.MODE_PRIVATE)
        legacy.edit().putInt("receiver_source", Libre3Persistence.RECEIVER_FROM_LIBREVIEW_ACCOUNT).commit()
        var failWrites = true
        lateinit var context: Context
        compose.setContent {
            val activityContext = LocalContext.current
            context = remember {
                object : ContextWrapper(activityContext) {
                    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                        val original = super.getSharedPreferences(name, mode)
                        if (name != Libre3Persistence.SETTINGS_PREFS_NAME) return original
                        return object : SharedPreferences by original {
                            override fun edit(): SharedPreferences.Editor {
                                val delegate = original.edit()
                                return object : SharedPreferences.Editor by delegate {
                                    override fun commit(): Boolean { val saved = delegate.commit(); return saved && !failWrites }
                                }
                            }
                        }
                    }
                }
            }
            CompositionLocalProvider(LocalContext provides context) {
                JugglucoTheme(ThemeMode.DARK) { Libre3ManagedDriverSection() }
            }
        }
        compose.onNodeWithText(app.getString(R.string.libre3_managed_receiver_account)).assertExists()
        assertTrue(legacy.contains("receiver_source"))
        failWrites = false
        Libre3Persistence.migrateSettingsForExport(context)
        assertFalse(legacy.contains("receiver_source"))
    }

}
