package tk.glucodata

import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.After
import org.robolectric.RuntimeEnvironment
import android.content.Context
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [NativeHistoryNames::class])
class WearDirectSetTests {
    private val first = "SIBI:TESTPRIMARY"
    private val second = "ICAN:TESTSECONDARY"
    private val third = "LIBRE:TESTTHIRD"
    private val pair = setOf(first, second)
    private val all = pair + third

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        for (name in listOf("wear_direct_set", "wear_direct_setup", "wear_routing_request"))
            Applic.app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        WearDirectSetup.cancelAll()
        SensorBluetooth.gattcallbacks.clear()
    }
    @After fun finish() { WearDirectSetup.cancelAll(); WearProtocol.resetForTest() }

    /** Use the real persisted setup request and exact matching receipt path. */
    private fun prepare(node: String, sensor: String, epoch: Long, applied: Boolean = true): WearDirectSetup.Pending {
        val request = WearDirectSetup.begin(node, sensor, epoch)!!
        assertFalse(WearDirectSetup.acceptReceipt("wrong-$node", WearDirectSetup.Receipt(request.ticket, true)))
        assertTrue(WearDirectSetup.acceptReceipt(node, WearDirectSetup.Receipt(request.ticket, applied)))
        WearDirectSetup.finish(request)
        return request
    }

    @Test fun allThreeExactSetupsCommitInOneSnapshotAndRequireExactRouteAck() {
        val intent = WearDirectSet.begin("watch", true)!!
        val prepared = mutableListOf(prepare("watch", first, intent.epoch))
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, prepared) { all })
        assertTrue(WearDirectSet.assigned("watch")!!.isEmpty())
        prepared += prepare("watch", second, intent.epoch)
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, prepared) { all })
        prepared += prepare("watch", third, intent.epoch)
        val route = WearDirectSet.commitPreparedAll("watch", intent.epoch, prepared) { all }!!
        assertEquals(all, route.lanes.keys)
        assertEquals(setOf(route.generation), route.lanes.values.toSet())
        assertTrue(WearDirectSet.effectiveAssigned("watch")!!.isEmpty())
        val partial = route.copy(lanes = route.lanes - first)
        assertFalse(WearDirectSet.acknowledge("watch", partial))
        assertTrue(WearDirectSet.effectiveAssigned("watch")!!.isEmpty())
        assertFalse(WearDirectSet.globalAcquired(route, partial.lanes.keys) { true })
        assertTrue(WearDirectSet.acknowledge("watch", route))
        assertEquals(all, WearDirectSet.effectiveAssigned("watch"))
        assertFalse(WearDirectSet.globalAcquired(route, all) { it != first })
        assertTrue(WearDirectSet.globalAcquired(route, all) { true })
    }

    @Test fun oneFailedOrUnavailableSetupAbortsGlobalInsteadOfEnrollingSibling() {
        val intent = WearDirectSet.begin("watch", true)!!
        val accepted = prepare("watch", first, intent.epoch)
        val unavailable = prepare("watch", second, intent.epoch, false)
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, listOf(accepted, unavailable)) { pair })
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, listOf(accepted)) { all })
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, emptyList()) { emptySet() })
        assertTrue(WearDirectSet.effectiveAssigned("watch")!!.isEmpty())
        assertTrue(WearDirectSet.abortGlobal("watch", intent.epoch))
        assertFalse(WearDirectSet.enabled("watch")!!)
        assertTrue(WearDirectSet.assigned("watch")!!.isEmpty())
        assertFalse(WearDirectSet.abortGlobal("watch", intent.epoch))
    }

    @Test fun preparedRosterMustStillMatchEligibilityAndSourceNode() {
        val intent = WearDirectSet.begin("watch", true)!!
        val one = prepare("watch", first, intent.epoch)
        val wrongNode = prepare("watch-b", second, intent.epoch)
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, listOf(one, wrongNode)) { pair })
        val two = prepare("watch", second, intent.epoch)
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, listOf(one, two)) { all })
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, listOf(one, two)) { setOf(first) })
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, listOf(one, two, one)) { pair })
        assertNotNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, listOf(one, two)) { pair })
    }

    @Test fun currentGlobalFailureReturnsAllEvenWhenSiblingHasAReading() {
        val intent = WearDirectSet.begin("watch", true)!!
        val route = WearDirectSet.commitPreparedAll("watch", intent.epoch, pair.map { prepare("watch", it, intent.epoch) }) { pair }!!
        assertTrue(WearDirectSet.acknowledge("watch", route))
        assertFalse(WearDirectSet.globalAcquired(route, pair) { it == second })
        assertFalse(WearDirectSet.abortOnPhoneFallback("watch", first, route.generation, false))
        assertFalse(WearDirectSet.abortOnPhoneFallback("other-watch", first, route.generation, true))
        assertFalse(WearDirectSet.abortOnPhoneFallback("watch", first, route.generation - 1, true))
        assertTrue(WearDirectSet.abortOnPhoneFallback("watch", first, route.generation, true))
        val off = WearDirectSet.phoneIntent("watch")!!.snapshot
        assertFalse(off.enabled)
        assertTrue(off.lanes.isEmpty())
        assertTrue(off.generation > route.generation)
        assertFalse(WearDirectSet.acknowledge("watch", route))
        assertEquals(emptySet<String>(), WearDirectSet.effectiveAssigned("watch"))
    }

    @Test fun staleSetupAndAckCannotReanimateAnOffOrReplacementRoute() {
        val intent = WearDirectSet.begin("watch", true)!!
        val prepared = all.map { prepare("watch", it, intent.epoch) }
        val route = WearDirectSet.commitPreparedAll("watch", intent.epoch, prepared) { all }!!
        val off = WearDirectSet.begin("watch", false)!!
        assertFalse(off.snapshot.enabled)
        assertFalse(WearDirectSet.acknowledge("watch", route))
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, prepared) { all })
        val replacement = WearDirectSet.begin("watch", true)!!
        assertNotEquals(intent.epoch, replacement.epoch)
        assertNull(WearDirectSet.commitPreparedAll("watch", replacement.epoch, prepared) { all })
        assertFalse(WearDirectSet.abortGlobal("watch", intent.epoch))
        val next = WearDirectSet.commitPreparedAll("watch", replacement.epoch, all.map { prepare("watch", it, replacement.epoch) }) { all }!!
        assertFalse(WearDirectSet.acknowledge("watch", route))
        assertTrue(WearDirectSet.acknowledge("watch", next))
        assertEquals(all, WearDirectSet.effectiveAssigned("watch"))
    }

    @Test fun noTwoWatchesOrLegacyRouteCanClaimSameSensorInGlobalBatch() {
        val a = WearDirectSet.begin("watch-a", true)!!
        val b = WearDirectSet.begin("watch-b", true)!!
        assertNotNull(WearDirectSet.commitPreparedAll("watch-a", a.epoch, pair.map { prepare("watch-a", it, a.epoch) }) { pair })
        assertNull(WearDirectSet.commitPreparedAll("watch-b", b.epoch, all.map { prepare("watch-b", it, b.epoch) }) { all })
        assertTrue(WearDirectSet.assigned("watch-b")!!.isEmpty())
        assertNull(WearRoutingRequest.record("watch-legacy", true, false, first))
        assertTrue(WearDirectSet.abortGlobal("watch-b", b.epoch))
        assertEquals(pair, WearDirectSet.assigned("watch-a"))
    }

    @Test fun individualReturnOnGlobalDirectStopsAllAndStaleReturnCannotStopReplacement() {
        val intent = WearDirectSet.begin("watch", true)!!
        val route = WearDirectSet.commitPreparedAll("watch", intent.epoch, pair.map { prepare("watch", it, intent.epoch) }) { pair }!!
        assertTrue(WearDirectSet.acknowledge("watch", route))
        assertFalse(WearDirectSet.returnGlobalForSensor("watch", first, route.generation - 1))
        val returned = WearRoutingRequest.revokeSensor(first)
        assertEquals(1, returned.size)
        assertFalse(returned.single().legacyStop)
        assertFalse(WearDirectSet.enabled("watch")!!)
        assertTrue(WearDirectSet.effectiveAssigned("watch")!!.isEmpty())
        val replacement = WearDirectSet.begin("watch", true)!!
        val next = WearDirectSet.commitPreparedAll("watch", replacement.epoch, pair.map { prepare("watch", it, replacement.epoch) }) { pair }!!
        assertFalse(WearDirectSet.returnGlobalForSensor("watch", first, route.generation))
        assertEquals(next, WearDirectSet.phoneIntent("watch")!!.snapshot)
    }

    @Test fun explicitGlobalDirectPrefersEveryAssignedLaneAndAutoIsComplementary() {
        val prefer = SensorOwnershipPolicy.Intent.PREFER
        val take = SensorOwnershipPolicy.Intent.TAKE
        val never = SensorOwnershipPolicy.Intent.NEVER
        assertEquals(prefer, globalSetWatchIntent(prefer, false))
        assertEquals(prefer, globalSetWatchIntent(prefer, true))
        assertEquals(never, globalSetWatchIntent(take, false))
        assertEquals(take, globalSetWatchIntent(take, true))
        val temporary = phoneReturnIntent(take, 3_000, 1_000)
        assertEquals(prefer, temporary)
        assertTrue(SensorOwnershipPolicy.shouldReadLocally(true, temporary, false, 0,
            SensorOwnershipPolicy.PeerReport(true, 100, 999), 1_000, 3_000))
    }

    @Test fun peerProofRemainsSourceBound() {
        val book = DirectPeerProofBook()
        book.note("other-watch", first, SensorOwnershipPolicy.PeerReport(true, 100, 100))
        assertNull(book.get("target-watch", first, 101))
        book.note("target-watch", first, SensorOwnershipPolicy.PeerReport(false, 0, 101))
        assertFalse(book.get("target-watch", first, 102)!!.hasReadingProof)
        assertTrue(book.get("other-watch", first, 102)!!.hasReadingProof)
        book.note("target-watch", first, SensorOwnershipPolicy.PeerReport(true, 110, 110))
        assertEquals(110L, book.get("target-watch", first, 111)!!.lastReadingMs)
    }

    @Test fun fullSnapshotIsExactAndDurablyOrdered() {
        val both = WearDirectSet.Snapshot(3, true, pair.associateWith { 3L })
        val off = WearDirectSet.Snapshot(4, false, emptyMap())
        assertEquals(both, WearDirectSet.decode(WearDirectSet.encode(both)))
        assertEquals(off, WearDirectSet.decode(WearDirectSet.encode(off)))
        assertTrue(WearDirectSet.newer(both, off, 3))
        assertFalse(WearDirectSet.newer(off, both, 4))
        assertTrue(WearDirectSet.newer(off, off, 4))
        assertFalse(WearDirectSet.newer(off, both.copy(generation = 4), 4))
        assertNull(WearDirectSet.decode(WearRouteProtocol.encode(WearRouteProtocol.Command(4, true, first))))
        assertNull(WearRouteProtocol.decodeCommand(WearDirectSet.encode(both)))
        assertNull(WearRouteProtocol.decodeLegacyCommand(WearDirectSet.encode(off)))
        assertNull(WearDirectSet.decode(WearDirectSet.encode(off.copy(lanes = mapOf(first to 2L)))))
        assertNull(WearDirectSet.decode(WearDirectSet.encode(both.copy(lanes = emptyMap()))))
        assertNull(WearDirectSet.decode(WearDirectSet.encode(both.copy(lanes = mapOf(first to 3L, second to 2L)))))
    }

    @Test fun initialAcquisitionProofIsDurableOnlyForTheExactCompleteGeneration() {
        val intent = WearDirectSet.begin("watch", true)!!
        val baselines = mapOf(first to 100L, second to 200L)
        val route = WearDirectSet.commitPreparedAll("watch", intent.epoch, pair.map { prepare("watch", it, intent.epoch) }, baselines) { pair }!!
        assertEquals(baselines, WearDirectSet.phoneIntent("watch")!!.firstProofBaselines)
        assertFalse(WearDirectSet.recordAcquired("watch", route) { true })
        assertFalse(WearDirectSet.acquisitionCompleted("watch", route))
        assertTrue(WearDirectSet.acknowledge("watch", route))
        assertFalse(WearDirectSet.recordAcquired("watch", route) { it == first })
        assertTrue(WearDirectSet.recordAcquired("watch", route) { true })
        assertTrue(WearDirectSet.acquisitionCompleted("watch", route))
        // A later absent proof does not reopen the initial acquisition deadline.
        assertFalse(WearDirectSet.recordAcquired("watch", route) { false })
        assertTrue(WearDirectSet.acquisitionCompleted("watch", route))
        WearDirectSet.begin("watch", false)
        assertTrue(WearDirectSet.phoneIntent("watch")!!.firstProofBaselines.isEmpty())
        assertFalse(WearDirectSet.acquisitionCompleted("watch", route))
        val replacement = WearDirectSet.begin("watch", true)!!
        val next = WearDirectSet.commitPreparedAll("watch", replacement.epoch, pair.map { prepare("watch", it, replacement.epoch) }) { pair }!!
        assertTrue(WearDirectSet.acknowledge("watch", next))
        assertFalse(WearDirectSet.acquisitionCompleted("watch", next))
        assertFalse(WearDirectSet.recordAcquired("watch", route) { true })
    }

    @Test fun receivedWatchRouteDoesNotPreferUntilExactAckTransportSucceeds() {
        val shared = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
        fun persist(node: String, snapshot: WearDirectSet.Snapshot) {
            shared.edit().putString("watch.node", node).putString("watch.snapshot",
                WearDirectSet.encode(snapshot).copyOfRange(1, WearDirectSet.encode(snapshot).size).toString(Charsets.UTF_8)).commit()
        }
        val route = WearDirectSet.Snapshot(3, true, pair.associateWith { 3L })
        persist("phone", route)
        assertEquals(false, WearDirectSet.watchPrefers(first))
        assertEquals(false, WearDirectSet.watchPrefers(second))
        assertFalse(WearDirectSet.activateWatch("other-phone", route))
        assertTrue(WearDirectSet.activateWatch("phone", route))
        assertEquals(true, WearDirectSet.watchPrefers(first))
        assertEquals(true, WearDirectSet.watchPrefers(second))
        assertFalse(WearDirectSet.activateWatch("phone", route))
        val off = WearDirectSet.Snapshot(4, false, emptyMap())
        persist("phone", off)
        assertEquals(false, WearDirectSet.watchPrefers(first))
        assertFalse(WearDirectSet.activateWatch("phone", route))
        val replacement = WearDirectSet.Snapshot(5, true, pair.associateWith { 5L })
        persist("phone", replacement)
        assertEquals(false, WearDirectSet.watchPrefers(first))
        assertFalse(WearDirectSet.activateWatch("phone", route))
        assertTrue(WearDirectSet.activateWatch("phone", replacement))
    }

    @Test fun knownOldPeerCannotSilentlyReceiveOneOfSeveralEligibleLanes() {
        assertNull(WearRoutingRequest.legacySingleTarget(emptyList(), null))
        assertNull(WearRoutingRequest.legacySingleTarget(pair.toList(), first))
        assertNull(WearRoutingRequest.legacySingleTarget(pair.toList(), null))
        assertNull(WearRoutingRequest.legacySingleTarget(listOf(first), second))
        assertEquals(first, WearRoutingRequest.legacySingleTarget(listOf(first), null))
        assertEquals(first, WearRoutingRequest.legacySingleTarget(listOf(first), first))
    }

    @Test fun newCapabilityIsNotAssumedForOldOrUnknownPeers() {
        WearProtocol.resetForTest()
        assertNull(WearProtocol.directSetCapability("watch"))
        WearProtocol.onPeerVersionReport("v:${WearProtocol.VERSION}\n${WearRouteProtocol.CAPABILITY}".toByteArray(), "watch")
        assertEquals(false, WearProtocol.directSetCapability("watch"))
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), "watch")
        assertEquals(true, WearProtocol.directSetCapability("watch"))
        WearProtocol.resetForTest()
    }
}
