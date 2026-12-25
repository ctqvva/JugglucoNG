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
        Applic.app.getSharedPreferences("wear_routing_request", Context.MODE_PRIVATE).edit().clear().commit()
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

    @Test fun legacyAndModernRouteApplyPersistTheSameVersionedCommandBeforeDispatch() {
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf(record(first), record(second))).commit()
        ManagedCurrentSensor.set(first)
        val frames = mutableListOf<WearRouteProtocol.Command>()
        val changes = mutableListOf<Pair<Boolean, String?>>()
        fun apply(direct: Boolean, target: String?, force: Boolean): Boolean =
            WearRoutingRequest.applyPreparedRoute("watch-a", direct, true, target, force,
                sendNetInfo = {
                    assertEquals(direct, WearRoutingRequest.directRequested("watch-a"))
                    assertEquals(direct, WearRoutingRequest.currentCommand("watch-a")?.direct)
                },
                sendRoute = { command ->
                    assertEquals(command, WearRoutingRequest.currentCommand("watch-a"))
                    frames.add(WearRouteProtocol.decodeCommand(WearRouteProtocol.encode(command))!!)
                    true
                },
                onChanged = { onWatch, sensor -> changes.add(onWatch to sensor) },
            )

        assertTrue(apply(true, first, false)) // modern setup pinned first
        val on = frames.single()
        ManagedCurrentSensor.set(second)
        assertTrue(apply(false, null, true)) // legacy Phone button
        val off = frames.last()
        assertTrue(off.generation > on.generation)
        assertFalse(off.direct)
        assertEquals(first, off.serial)
        assertEquals(false to first, changes.last())
        assertFalse(WearRoutingRequest.directRequested("watch-a"))
        assertTrue(apply(true, second, true)) // legacy Watch uses its selected setup
        val next = frames.last()
        assertTrue(next.direct)
        assertEquals(second, next.serial)
        assertTrue(next.generation > off.generation)

        val before = frames.size
        assertFalse(WearRoutingRequest.applyPreparedRoute("watch-a", false, true, null, true,
            mayApply = { false }, sendNetInfo = { fail("superseded legacy request sent netinfo") },
            sendRoute = { fail("superseded legacy request sent route"); false },
            onChanged = { _, _ -> fail("superseded legacy request changed route") }))
        assertEquals(before, frames.size)
        assertEquals(next, WearRoutingRequest.currentCommand("watch-a"))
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

    @Test fun staleReturnForSameSensorCannotRevokeNewAssignmentAndOffRevisionAcknowledgesReturn() {
        val old = WearRoutingRequest.record("watch-a", true, true, first)!!
        val returned = WearRouteProtocol.Reply(old.generation, WearRouteProtocol.Kind.RETURN, false, first)
        val stopped = WearRoutingRequest.record("watch-a", false, true, first)!!
        val current = WearRoutingRequest.record("watch-a", true, true, first)!!
        assertTrue(old.generation < stopped.generation && stopped.generation < current.generation)
        assertFalse(WearRoutingRequest.revokeFromWatch("watch-a", returned))
        assertEquals(current, WearRoutingRequest.currentCommand("watch-a"))
        assertFalse(WearRoutingRequest.revokeFromWatch("watch-b", returned.copy(generation = current.generation)))
        assertFalse(WearRoutingRequest.revokeFromWatch("watch-a", returned.copy(generation = current.generation, serial = second)))
        assertTrue(WearRoutingRequest.directRequested("watch-a"))
        assertFalse(WearRoutingRequest.acknowledge("watch-a", WearRouteProtocol.Reply(old.generation, WearRouteProtocol.Kind.ACK, true, first)))
        assertTrue(WearRoutingRequest.acknowledge("watch-a", WearRouteProtocol.Reply(current.generation, WearRouteProtocol.Kind.ACK, true, first)))
        assertTrue(WearRoutingRequest.revokeFromWatch("watch-a", returned.copy(generation = current.generation)))
        val ack = WearRoutingRequest.currentCommand("watch-a")!!
        assertFalse(ack.direct)
        assertTrue(ack.generation > current.generation)
        assertFalse(WearRoutingRequest.revokeFromWatch("watch-a", returned.copy(generation = current.generation)))
        assertEquals(ack, WearRoutingRequest.currentCommand("watch-a"))
        assertTrue(WearRoutingRequest.acknowledge("watch-a", WearRouteProtocol.Reply(ack.generation, WearRouteProtocol.Kind.ACK, false, first)))
        assertTrue(WearRoutingRequest.enterRequested("watch-a"))
    }

    @Test fun defaultsPersistAnOffRevisionBeforeAnyResetMessageCanBeSent() {
        val assigned = WearRoutingRequest.record("watch-a", true, true, first)!!
        WearRoutingRequest.clear("watch-a")
        val off = WearRoutingRequest.stopCommand("watch-a")!!
        assertFalse(off.direct)
        assertTrue(off.generation > assigned.generation)
        assertEquals(off, WearRoutingRequest.currentCommand("watch-a"))
        assertFalse(WearRoutingRequest.directRequested("watch-a"))
        assertFalse(WearRoutingRequest.enterRequested("watch-a"))
        assertEquals(off, WearRoutingRequest.stopCommand("watch-a"))
        val next = WearRoutingRequest.record("watch-a", true, false, first)!!
        assertFalse(WearRouteProtocol.acceptsDefaults(WearRouteProtocol.encode(off), next, next.generation, false))
    }

    @Test fun onlyTheAssignedWatchAndLaneCanRevokeADirectRoute() {
        val route = WearRoutingRequest.record("watch-a", true, true, first)!!
        val returned = WearRouteProtocol.Reply(route.generation, WearRouteProtocol.Kind.RETURN, false, first)
        assertFalse(WearRoutingRequest.revokeFromWatch("watch-b", returned))
        assertFalse(WearRoutingRequest.revokeFromWatch("watch-a", returned.copy(serial = second)))
        assertTrue(WearRoutingRequest.directRequested("watch-a"))
        assertTrue(WearRoutingRequest.revokeFromWatch("watch-a", returned))
        assertFalse(WearRoutingRequest.directRequested("watch-a"))
        assertTrue(WearRoutingRequest.enterRequested("watch-a"))
    }
}
