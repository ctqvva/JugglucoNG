package tk.glucodata

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tk.glucodata.data.SettingsExporter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = SettingsExporterSecretPrefsTests.TestApplication::class)
class SettingsExporterSecretPrefsTests {

    class TestApplication : Applic() {
        override fun onCreate() { /* No native initialization in the JVM harness. */ }
    }

    private fun stringEntry(value: String): JSONObject =
        JSONObject().put("type", "string").put("value", value)

    @Test
    fun vendorCredentialPreferencesAreNeverExported() {
        assertTrue(SettingsExporter.isSecretPreferenceFile("lumiflex_cloud"))
        assertTrue(SettingsExporter.isSecretPreferenceFile("ican_cloud"))
        assertTrue(SettingsExporter.isSecretPreferenceFile("dexcom_share"))
        assertTrue(SettingsExporter.isSecretPreferenceFile(tk.glucodata.RestrictedMode.PREFS_NAME))
        assertTrue(SettingsExporter.isSecretPreferenceFile(tk.glucodata.drivers.futan.FutanPersistence.PREFS_NAME))
        assertFalse(SettingsExporter.isSecretPreferenceFile("tk.glucodata_preferences"))
    }

    @Test
    fun managedSelectionUsesAliasWithoutAnUnfilteredXmlCopyAndRebindsOnlyLocally() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val serial = "A".repeat(10) + "TEST"
        val ordinaryFile = context.getSharedPreferences("ordinary_example", Context.MODE_PRIVATE)
        val prefs = context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        val persistence = tk.glucodata.drivers.futan.FutanPersistence
        persistence.setSerialNumber(context, serial)
        assertTrue(prefs.edit().putString("managed_current_sensor", serial).putInt("ordinary", 42).commit())
        assertTrue(ordinaryFile.edit().putInt("ordinary", 7).commit())

        val snapshot = SettingsExporter.buildSharedPreferences(context)
        val main = snapshot.getJSONObject("tk.glucodata_preferences")
        assertFalse(main.has("rawXmlBase64"))
        assertTrue(snapshot.getJSONObject("ordinary_example").has("rawXmlBase64"))
        assertFalse(snapshot.has(persistence.PREFS_NAME))
        val values = main.getJSONObject("values")
        val exported = values.getJSONObject("managed_current_sensor").getString("value")
        assertEquals(tk.glucodata.drivers.futan.FutanLogRedaction.exportAlias(serial), exported)
        assertFalse(main.toString().contains(serial))
        assertEquals(42, values.getJSONObject("ordinary").getInt("value"))

        SettingsExporter.importSharedPreferences(context, snapshot)
        assertEquals(serial, prefs.getString("managed_current_sensor", null))
        persistence.clear(context)
        SettingsExporter.importSharedPreferences(context, snapshot)
        assertFalse(prefs.contains("managed_current_sensor"))
        assertEquals(42, prefs.getInt("ordinary", -1))
    }

    @Test
    fun legacyBackupCannotRestoreSecretPreferences() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("lumiflex_cloud", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().clear().commit()

        val payload = JSONObject()
            .put(
                "lumiflex_cloud",
                JSONObject().put(
                    "values",
                    JSONObject().put("lumiflex_cloud_token", stringEntry("s3cret")),
                ),
            )
            .put(
                "tk.glucodata_preferences",
                JSONObject().put(
                    "values",
                    JSONObject().put("some_key", stringEntry("keep")),
                ),
            )

        SettingsExporter.importSharedPreferences(context, payload)

        assertFalse(
            context.getSharedPreferences("lumiflex_cloud", Context.MODE_PRIVATE)
                .contains("lumiflex_cloud_token"),
        )
        assertEquals(
            "keep",
            context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
                .getString("some_key", ""),
        )
    }
}
