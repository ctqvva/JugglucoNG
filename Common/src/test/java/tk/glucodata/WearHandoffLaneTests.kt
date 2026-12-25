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
        Applic.app.getSharedPreferences("wear_direct_setup", Context.MODE_PRIVATE).edit().clear().commit()
        WearDirectSetup.cancelAll()

        SensorBluetooth.gattcallbacks.clear()
        ManagedCurrentSensor.invalidate()
        SensorIdentity.invalidateCaches()
    }
    @After fun finish() {
        ManagedCurrentSensor.invalidate()
        SensorIdentity.invalidateCaches()
    }

    @Test fun nativeOnlyRouteRetainsBoundedLegacyTransportWithoutClaimingAppliedSetup() {
        val sensor = "TESTLIBRE2"
        val wire = ManagedSensorHandoff.forSelectedSensor(Applic.app, sensor)
        assertFalse(ManagedSensorHandoff.nativeOnlyLegacyRoute(wire, sensor))
        assertFalse(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, wire, sensor))
        val callback = Libre2GattCallback(sensor, 42L)
        SensorBluetooth.gattcallbacks.add(callback)
        try {
            assertTrue(ManagedSensorHandoff.nativeOnlyLegacyRoute(wire, sensor))
            assertFalse(ManagedSensorHandoff.nativeOnlyLegacyRoute(wire, "OTHERLIBRE2"))
            assertTrue(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, wire, sensor))
            assertFalse(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, wire, "OTHERLIBRE2"))
            val request = WearDirectSetup.begin("watch-a", sensor)!!
            assertFalse(WearDirectSetup.awaitKnownCapability(request, wire, null, { true },
                { fail("unknown capability sent setup"); false }, {}))
            assertTrue(WearDirectSetup.awaitKnownCapability(request, wire, true, { true },
                { assertArrayEquals(wire, it); true }, { fail("native-only route incorrectly waits for setup ACK") }))
            assertFalse(WearRoutingRequest.directRequested("watch-a"))
            val strict = WearDirectSetup.begin("watch-a", sensor)!!
            assertFalse(WearDirectSetup.awaitKnownCapability(strict, wire, false, { true },
                { fail("new set sent native setup to old peer"); false }, {}, allowNativeLegacy = false))
            assertFalse(WearDirectSetup.awaitKnownCapability(strict, wire, true, { true },
                { assertTrue(JSONObject(it.toString(Charsets.UTF_8)).has("directSetupRequest")); true },
                { WearDirectSetup.acceptReceipt("watch-a", WearDirectSetup.Receipt(strict.ticket, false)) }, allowNativeLegacy = false))
            val ticket = WearDirectSetup.Ticket(120, sensor)
            fun receive() = WearDirectSetup.applyReceived(Applic.app, "phone", wire, ticket,
                ready = { ManagedSensorHandoff.directReceiptReady(Applic.app, wire, sensor) }) {
                ManagedSensorHandoff.applyIncomingForDirect(Applic.app, wire, sensor)
            }
            assertEquals(true, receive()?.applied)
            SensorBluetooth.gattcallbacks.remove(callback)
            assertEquals(false, receive()?.applied)
            SensorBluetooth.gattcallbacks.add(callback)
            val managed = JSONObject(wire.toString(Charsets.UTF_8)).put("managedSensorId", sensor)
            assertFalse(ManagedSensorHandoff.nativeOnlyLegacyRoute(managed.toString().toByteArray(), sensor))
            val malformed = JSONObject(wire.toString(Charsets.UTF_8))
            malformed.getJSONArray("entries").put(JSONObject().put("prefs", "tk.glucodata_preferences")
                .put("key", "sibionics_test_cursor_$sensor").put("type", "long").put("value", 1L))
            assertFalse(ManagedSensorHandoff.nativeOnlyLegacyRoute(malformed.toString().toByteArray(), sensor))
            val managedRequest = WearDirectSetup.begin("watch-b", first)!!
            var strictAttempts = 0
            assertFalse(WearDirectSetup.awaitKnownCapability(managedRequest, wire, true, { true },
                { strictAttempts++; assertTrue(JSONObject(it.toString(Charsets.UTF_8)).has("directSetupRequest")); true }, {}))
            assertEquals(3, strictAttempts)
        } finally { SensorBluetooth.gattcallbacks.remove(callback) }
    }

    @Test
    @Config(shadows = [CareSensNativeShadow::class])
    fun nativeBackedCareSensNeedsExactConcreteCallbackOnBothEndpoints() {
        val sensor = "SYNTHETIC123"
        val wire = ManagedSensorHandoff.forSelectedSensor(Applic.app, sensor)
        fun ready() = ManagedSensorHandoff.applyIncomingForDirect(Applic.app, wire, sensor)
        fun legacy() = ManagedSensorHandoff.nativeOnlyLegacyRoute(wire, sensor)
        assertFalse(ready())
        assertFalse(legacy())
        val unrelated = CareSensAirGattCallback.create("SYNTHETIC456", 43L)
        val noPointer = CareSensAirGattCallback.create(sensor, 0L)
        val exact = CareSensAirGattCallback.create(sensor, 42L)
        SensorBluetooth.gattcallbacks.add(unrelated)
        SensorBluetooth.gattcallbacks.add(noPointer)
        try {
            assertFalse(ready())
            assertFalse(legacy())
            SensorBluetooth.gattcallbacks.add(exact)
            assertTrue(ready())
            assertTrue(legacy())
            assertTrue(ManagedSensorHandoff.directReceiptReady(Applic.app, wire, sensor))
            SensorBluetooth.gattcallbacks.remove(exact)
            assertFalse(ManagedSensorHandoff.directReceiptReady(Applic.app, wire, sensor))
        } finally {
            SensorBluetooth.gattcallbacks.removeAll(listOf(unrelated, noPointer, exact))
        }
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

    @Test fun directRouteWaitsForMatchingAppliedSetupReceiptAndRetransmitsSamePayload() {
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf(record(first), record(second))).commit()
        ManagedCurrentSensor.set(first)
        val request = WearDirectSetup.begin("watch-a", first)!!
        val payload = ManagedSensorHandoff.forSelectedSensor(Applic.app, first)
        val wires = mutableListOf<ByteArray>()
        assertTrue(WearDirectSetup.awaitKnownCapability(request, payload, true, allowed = { true },
            send = { data ->
                assertFalse(WearRoutingRequest.directRequested("watch-a"))
                wires += data
                true // transport took the setup, but receiver hasn't applied it yet
            },
            wait = {
                if (wires.size == 2) {
                    assertFalse(WearDirectSetup.acceptReceipt("watch-b", WearDirectSetup.Receipt(request.ticket, true)))
                    assertFalse(WearDirectSetup.acceptReceipt("watch-a",
                        WearDirectSetup.Receipt(request.ticket.copy(sensor = second), true)))
                    assertTrue(WearDirectSetup.acceptReceipt("watch-a", WearDirectSetup.Receipt(request.ticket, true)))
                    assertFalse(WearDirectSetup.acceptReceipt("watch-a", WearDirectSetup.Receipt(request.ticket, false)))
                }
            }))
        assertEquals(2, wires.size)
        assertArrayEquals(wires.first(), wires.last())
        assertFalse(WearRoutingRequest.directRequested("watch-a"))
        assertTrue(WearRoutingRequest.applyPreparedRoute("watch-a", true, false, first,
            mayApply = { WearDirectSetup.current(request) }, sendNetInfo = {},
            sendRoute = { assertEquals(first, it.serial); true }, onChanged = { _, _ -> }))
        assertTrue(WearRoutingRequest.directRequested("watch-a"))
        assertFalse(WearDirectSetup.current(request))
    }

    @Test fun failedTimedOutUnknownAndSupersededSetupCannotActivateRoute() {
        val payload = "{}".toByteArray()
        val failed = WearDirectSetup.begin("watch-a", first)!!
        assertFalse(WearDirectSetup.awaitKnownCapability(failed, payload, true, { true }, { true },
            { WearDirectSetup.acceptReceipt("watch-a", WearDirectSetup.Receipt(failed.ticket, false)) }))
        assertFalse(WearRoutingRequest.directRequested("watch-a"))
        val timed = WearDirectSetup.begin("watch-a", first)!!
        var sends = 0
        assertFalse(WearDirectSetup.awaitKnownCapability(timed, payload, true, { true }, { sends++; true }, {}))
        assertEquals(3, sends)
        assertFalse(WearRoutingRequest.directRequested("watch-a"))
        assertFalse(WearDirectSetup.awaitKnownCapability(timed, payload, null, { true }, { fail("unknown peer sent setup"); false }, {}))
        val oldPeer = WearDirectSetup.begin("watch-b", second)!!
        assertTrue(WearDirectSetup.awaitKnownCapability(oldPeer, payload, false, { true },
            { assertArrayEquals(payload, it); true }, { fail("old peer waited for ACK") }))
        // Explicit Phone while a setup waits cancels that node, not another lane.
        WearRoutingRequest.record("watch-a", false, false, first)
        assertFalse(WearDirectSetup.acceptReceipt("watch-a", WearDirectSetup.Receipt(timed.ticket, true)))
        assertTrue(WearDirectSetup.current(oldPeer))
        val firstRequest = WearDirectSetup.begin("watch-a", first)!!
        val reassigned = WearDirectSetup.begin("watch-a", second)!!
        assertFalse(WearDirectSetup.acceptReceipt("watch-a", WearDirectSetup.Receipt(firstRequest.ticket, true)))
        assertTrue(WearDirectSetup.acceptReceipt("watch-a", WearDirectSetup.Receipt(reassigned.ticket, true)))
        assertFalse(WearRoutingRequest.applyPreparedRoute("watch-a", true, false, first,
            mayApply = { WearDirectSetup.current(firstRequest) }, sendNetInfo = { fail("stale setup sent netinfo") },
            sendRoute = { fail("stale setup sent route"); false }, onChanged = { _, _ -> fail("stale route applied") }))
        assertFalse(WearRoutingRequest.directRequested("watch-a"))
        assertTrue(WearDirectSetup.current(oldPeer))
    }

    @Test fun watchReceiptReflectsActualApplicationAndDuplicateNeverReapplies() {
        val context = Applic.app
        val ticket = WearDirectSetup.Ticket(10, first)
        val payload = "{}".toByteArray()
        var applies = 0
        assertEquals(WearDirectSetup.Receipt(ticket, true),
            WearDirectSetup.applyReceived(context, "phone", payload, ticket) { applies++; true })
        assertEquals(WearDirectSetup.Receipt(ticket, true),
            WearDirectSetup.applyReceived(context, "phone", payload, ticket) { fail("duplicate applied"); false })
        assertEquals(1, applies)
        assertEquals(WearDirectSetup.Receipt(ticket, false),
            WearDirectSetup.applyReceived(context, "phone", payload, ticket, ready = { false }) { fail("duplicate reapplied"); true })
        assertNull(WearDirectSetup.applyReceived(context, "phone", "different".toByteArray(), ticket) { fail("changed duplicate applied"); true })
        assertNull(WearDirectSetup.applyReceived(context, "phone", payload, ticket.copy(generation = 9)) { fail("old setup applied"); true })
        val next = ticket.copy(generation = 11)
        assertEquals(WearDirectSetup.Receipt(next, false),
            WearDirectSetup.applyReceived(context, "phone", payload, next) { false })
        assertEquals(WearDirectSetup.Receipt(next, false),
            WearDirectSetup.applyReceived(context, "phone", payload, next) { fail("failed duplicate reapplied"); true })
    }

    @Test fun strictDirectSetupImportsOnlySelectedLaneAndPreservesCurrentOtherSensor() {
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf(record(first), record(second)))
            .putLong("sibionics_test_cursor_$first", 11L).putLong("sibionics_test_cursor_$second", 22L).commit()
        ManagedCurrentSensor.set(first)
        val payload = ManagedSensorHandoff.forSelectedSensor(Applic.app, second)
        // Simulate the receiver owning/provisioning another lane.
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf(record(first)))
            .putLong("sibionics_test_cursor_$first", 500L).remove("sibionics_test_cursor_$second").commit()
        assertTrue(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, payload, second))
        assertEquals(first, ManagedCurrentSensor.get())
        assertEquals(500L, prefs.getLong("sibionics_test_cursor_$first", -1L))
        assertEquals(22L, prefs.getLong("sibionics_test_cursor_$second", -1L))
        val malicious = JSONObject(payload.toString(Charsets.UTF_8))
        malicious.getJSONArray("entries").put(JSONObject().put("prefs", "tk.glucodata_preferences")
            .put("key", "sibionics_test_cursor_$first").put("type", "long").put("value", 1L))
        assertFalse(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, malicious.toString().toByteArray(), second))
        assertEquals(500L, prefs.getLong("sibionics_test_cursor_$first", -1L))
        assertFalse(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, payload, first))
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
