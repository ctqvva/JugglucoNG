package tk.glucodata

import android.content.Context
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercise the real standby wire encoder/receiver with two synthetic driver records. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [NativeHistoryNames::class])
class WearHandoffLaneTests {
    private val first = "SIBI:TESTPRIMARY"
    private val second = "SIBI:TESTSECONDARY"
    private val record = { id: String -> "$id||Demo|eu|TEST||" }
    private val prefs get() = Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        prefs.edit().clear().commit()
        SensorBluetooth.gattcallbacks.clear()
        ManagedCurrentSensor.invalidate()
        SensorIdentity.invalidateCaches()
    }
    @After fun finish() {
        ManagedCurrentSensor.invalidate()
        SensorIdentity.invalidateCaches()
    }

    @Test fun standbyCarriesOnlyItsOwnRosterAndNeverChangesSelection() {
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf(record(first), record(second)))
            .putLong("sibionics_test_cursor_$first", 12L)
            .putLong("sibionics_test_cursor_$second", 25L).commit()
        ManagedCurrentSensor.set(first)
        val bytes = ManagedSensorHandoff.createStandbyPayload(Applic.app, second)
        val root = JSONObject(String(bytes, Charsets.UTF_8))
        assertEquals(2, root.getInt("version"))
        assertEquals(second, root.getString("managedSensorId"))
        assertFalse(String(bytes, Charsets.UTF_8).contains(first))
        assertTrue(String(bytes, Charsets.UTF_8).contains("sibionics_test_cursor_$second"))

        // A receiver with a different selected sensor must keep it. The merge
        // adds only the standby record and retains its own primary cursor.
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf(record(first)))
            .putLong("sibionics_test_cursor_$first", 500L).remove("sibionics_test_cursor_$second").commit()
        assertTrue(ManagedSensorHandoff.applyIncoming(Applic.app, bytes))
        assertEquals(first, ManagedCurrentSensor.get())
        assertEquals(setOf(record(first), record(second)), prefs.getStringSet("sibionics_managed_sensors", emptySet()))
        assertEquals(500L, prefs.getLong("sibionics_test_cursor_$first", -1L))
        assertEquals(25L, prefs.getLong("sibionics_test_cursor_$second", -1L))
    }

    @Test fun selectedDirectSetupDoesNotFollowAChangedMainSensor() {
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf(record(first), record(second))).commit()
        val selected = first
        ManagedCurrentSensor.set(second)
        val root = JSONObject(String(ManagedSensorHandoff.forSelectedSensor(Applic.app, selected), Charsets.UTF_8))
        assertEquals(first, root.getString("managedSensorId"))
        // The global selector itself is not a transferable per-lane value.
        val entries = root.getJSONArray("entries")
        for (i in 0 until entries.length()) {
            val value = entries.getJSONObject(i)
            if (value.getString("key") == "sibionics_managed_sensors") {
                assertFalse(value.toString().contains(second))
            }
        }
    }

    @Test fun onlyTheAssignedWatchAndLaneCanRevokeADirectRoute() {
        WearRoutingRequest.record("watch-a", true, true, first)
        assertFalse(WearRoutingRequest.revokeFromWatch("watch-b", first))
        assertFalse(WearRoutingRequest.revokeFromWatch("watch-a", second))
        assertTrue(WearRoutingRequest.directRequested("watch-a"))
        assertTrue(WearRoutingRequest.revokeFromWatch("watch-a", first))
        assertFalse(WearRoutingRequest.directRequested("watch-a"))
        assertTrue(WearRoutingRequest.enterRequested("watch-a"))
    }
}
