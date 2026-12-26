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
        // Independent synthetic phone sessions reuse the same sensor/node IDs;
        // Robolectric's singleton ownership book otherwise carries the prior
        // test's deliberately retained receipt/negotiation semantics across them.
        peerBook().clear()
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

    @Test fun recoveredLeaseCannotOverwriteWithdrawalRetirementOrRebindingDuringVerification() {
        val node = "watch"
        val cadence = 120_000L
        fun report(owns: Boolean, sample: Long) = SensorOwnershipPolicy.PeerReport(owns, sample, 100_000L)
        for (interleaving in listOf("unchanged", "negative", "retired", "new sample", "rebound")) {
            val book = PeerOwnershipBook()
            assertTrue(book.note(node, first, report(true, 3_000), elapsed = 11_000L, generation = 9L, strict = true))
            val old = book.proof(first, 100_000L, 119_000L, cadence, cadence, 0L, true, { true }, node, 9L)!!
            val validated = OwnershipLeaseCheck.Scope(node, 9L, old.report.lastReadingMs,
                119_000L + old.remainingMs, old.recordedGeneration)
            when (interleaving) {
                "negative" -> book.note(node, first, report(false, 3_000), elapsed = 120_000L, strict = true)
                "retired" -> book.retireClaims()
                "new sample" -> book.note(node, first, report(true, 8_000), elapsed = 120_000L, strict = true)
                "rebound" -> book.note(node, first, report(true, 8_000), elapsed = 120_000L, strict = true, generation = 10L)
            }
            assertEquals(interleaving, interleaving == "unchanged",
                book.noteChecked(first, validated, report(true, 9_000), 75_000L, cadence) { 121_000L })
            if (interleaving == "negative" || interleaving == "retired")
                assertNull(book.proof(first, 121_000L, 121_000L, cadence, cadence, 0L, true, { true }))
        }
    }

    @Test fun peerProofRemainsSourceBound() {
        val book = PeerOwnershipBook()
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

    @Test fun capablePeerUpgradePreservesLegacyUntilAllScopedReceiptsAreReady() {
        val legacy = WearRoutingRequest.record("watch", true, true, first)!!
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), "watch")
        WearDirectSet.resumePhoneRoute("watch") { current ->
            assertEquals(legacy, current)
            val one = prepare("watch", first, current.generation)
            // On startup the callback for the working legacy sensor may not exist yet.
            assertNull(WearDirectSet.commitPreparedAll("watch", current.generation,
                listOf(prepare("watch", second, current.generation)), migrating = current) { setOf(second) })
            val failed = prepare("watch", second, current.generation, false)
            assertNull(WearDirectSet.commitPreparedAll("watch", current.generation, listOf(one, failed),
                migrating = current) { pair })
            assertNull(WearDirectSet.phoneIntent("watch"))
            assertTrue(WearRoutingRequest.directRequested("watch"))
            assertEquals(setOf(first), WearRoutingRequest.effectiveAssignedSensors("watch"))
        }
        // Retry on a subsequent discovery, then a single full route replaces the legacy one.
        WearDirectSet.resumePhoneRoute("watch") { current ->
            val route = WearDirectSet.commitPreparedAll("watch", current.generation,
                pair.map { prepare("watch", it, current.generation) }, migrating = current) { pair }!!
            assertTrue(route.generation > current.generation)
            assertTrue(route.releaseRequired)
            assertTrue(WearDirectSet.acknowledge("watch", route, ready = "migration-ready"))
            assertEquals(pair, WearRoutingRequest.effectiveAssignedSensors("watch"))
            assertTrue(WearRoutingRequest.enterRequested("watch"))
        }
    }

    @Test fun delayedUpgradeReceiptsCannotOverrideUserTurningDirectOff() {
        val legacy = WearRoutingRequest.record("watch", true, false, first)!!
        WearDirectSet.resumePhoneRoute("watch") { current ->
            val receipts = pair.map { prepare("watch", it, current.generation) }
            val off = WearDirectSet.begin("watch", false)!!
            assertNull(WearDirectSet.commitPreparedAll("watch", legacy.generation, receipts, migrating = current) { pair })
            assertEquals(off, WearDirectSet.phoneIntent("watch"))
        }
    }

    @Test fun orphanedReturnGetsDurableNewerOffEvenIfWatchCounterIsAheadOfResetPhoneClock() {
        val token = System.currentTimeMillis() + 86_400_000L
        if (Applic.isWearable) {
            assertTrue(WearDirectSet.acceptReturn("watch", first, token))
        } else {
            // Actual phone receiver, as if app data were reset while the watch retained Direct.
            MessageSender.onCompanionEnabledChanged(true)
            val payload = org.json.JSONObject().put("protocol", "directSet1").put("kind", "return")
                .put("sensor", first).put("token", token).toString().toByteArray()
            WearSensorClaimStatus.onRemoteStatus("watch", byteArrayOf(0) + payload)
        }
        val stop = WearDirectSet.phoneIntent("watch")!!.snapshot
        assertFalse(stop.enabled)
        assertTrue(stop.generation > token)
        assertEquals(stop, WearDirectSet.decode(WearDirectSet.encode(stop)))
        assertTrue(WearDirectSet.newer(WearDirectSet.Snapshot(token, true, pair.associateWith { token }), stop, token))
        assertFalse(WearDirectSet.acceptReturn("watch", second, token))
        assertEquals(stop, WearDirectSet.phoneIntent("watch")!!.snapshot)
        val next = WearDirectSet.begin("watch", true)!!
        assertFalse(WearDirectSet.acceptReturn("watch", first, token))
        assertEquals(next, WearDirectSet.phoneIntent("watch"))
        assertFalse(WearDirectSet.acceptReturn("other", first, Long.MAX_VALUE))
        WearRoutingRequest.record("legacy", true, false, first)
        assertFalse(WearDirectSet.acceptReturn("legacy", first, token))
        assertNull(WearDirectSet.phoneIntent("legacy"))
    }

    @Test fun futureRevisionAndBackwardWallClockDoNotRejectNewProofOrAdmitOldProof() {
        val future = System.currentTimeMillis() + 86_400_000L
        assertTrue(WearDirectSet.acceptReturn("watch", first, future))
        val intent = WearDirectSet.begin("watch", true)!!
        val baseline = 11L
        val route = WearDirectSet.commitPreparedAll("watch", intent.epoch, pair.map { prepare("watch", it, intent.epoch) },
            pair.associateWith { baseline }) { pair }!!
        val boundary = WearDirectSet.phoneIntent("watch")!!.startedElapsed
        assertTrue(route.generation > future)
        assertTrue(boundary in 0 until future)
        assertTrue(WearDirectSet.acknowledge("watch", route))
        val book = PeerOwnershipBook()
        fun proof() = WearDirectSet.recordAcquired("watch", route) {
            book.fresh("watch", it, boundary, baseline, 1000L, boundary + 20)
        }
        book.note("watch", first, SensorOwnershipPolicy.PeerReport(true, 12, future), boundary - 1)
        book.note("other", second, SensorOwnershipPolicy.PeerReport(true, 13, future), boundary + 1)
        assertFalse(proof())
        book.note("watch", second, SensorOwnershipPolicy.PeerReport(true, 11, 1000), boundary + 2)
        assertFalse(proof()) // repeated baseline, even after the route ACK
        book.note("watch", second, SensorOwnershipPolicy.PeerReport(true, 12, 900), boundary + 3)
        assertFalse(proof()) // first receipt is still from before activation
        book.note("watch", first, SensorOwnershipPolicy.PeerReport(true, 13, 800), boundary + 4)
        assertTrue(proof())
        assertTrue(WearDirectSet.acquisitionCompleted("watch", route))

        // Exercise the same source-bound check via an actual ownership wire report.
        MessageSender.onCompanionEnabledChanged(true)
        val serial = second.toByteArray()
        val wire = java.nio.ByteBuffer.allocate(11 + serial.size).put(1).put(1).put(serial.size.toByte())
            .put(serial).putLong(14L).array()
        SensorOwnershipRuntime.onPeerReport(wire, "clock-other")
        assertFalse(SensorOwnershipRuntime.hasFreshPeerReadingProof(second, "clock-watch", boundary, baseline))
        SensorOwnershipRuntime.onPeerReport(wire, "clock-watch")
        assertTrue(SensorOwnershipRuntime.hasFreshPeerReadingProof(second, "clock-watch", boundary, baseline))
    }

    @Test fun delayedUntaggedOwnershipCannotCompleteANewerGlobalGeneration() {
        MessageSender.onCompanionEnabledChanged(true)
        val pending = WearDirectSet.begin("watch", true)!!
        val route = WearDirectSet.commitPreparedAll("watch", pending.epoch, pair.map { prepare("watch", it, pending.epoch) },
            pair.associateWith { 100L }) { pair }!!
        assertTrue(WearDirectSet.acknowledge("watch", route))
        val intent = WearDirectSet.phoneIntent("watch")!!
        for (id in pair) {
            val serial = id.toByteArray()
            val delayed = java.nio.ByteBuffer.allocate(11 + serial.size).put(1).put(1).put(serial.size.toByte())
                .put(serial).putLong(101L).array()
            SensorOwnershipRuntime.onPeerReport(delayed, "watch")
        }
        assertFalse(WearDirectSet.recordActivationProof("watch", intent))
        if (!Applic.isWearable) {
            assertEquals(WearSensorClaimState.REQUESTING, WearSensorClaimStatus.remoteState("watch"))
            fun proof(id: String, gen: Long, sample: Long = 101L, from: String = "watch") {
                val frame = WearDirectSet.proofFrame(WearDirectSet.ReadingProof("phone", gen, id, sample))
                WearSensorClaimStatus.onRemoteStatus(from, frame)
            }
            proof(first, route.generation - 1)
            proof(first, route.generation, from = "other-watch")
            proof(first, route.generation, sample = 100L)
            proof(second, route.generation)
            assertFalse(WearDirectSet.recordActivationProof("watch", intent))
            proof(first, route.generation)
            assertTrue("state=${WearDirectSet.phoneIntent("watch")}, assigned=${WearDirectSet.effectiveAssigned("watch")}, outgoing=${MessageSender.outgoingAllowed()}",
                WearDirectSet.recordActivationProof("watch", intent))
        }
    }

    @Test fun alreadyReadingWatchReportsAdvancesOnlyForActiveSetAndOnlyDuringAcquisition() {
        val route = WearDirectSet.Snapshot(17, true, pair.associateWith { 17L })
        val bytes = WearDirectSet.encode(route)
        val shared = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
        shared.edit().putString("watch.node", "phone").putString("watch.snapshot",
            bytes.copyOfRange(1, bytes.size).toString(Charsets.UTF_8)).commit()
        assertNull(WearDirectSet.readingProof(first, 5, 6)) // no delivered ACK
        assertTrue(WearDirectSet.activateWatch("phone", route))
        assertNull(WearDirectSet.readingProof(first, 5, 5)) // refresh/replay
        assertEquals(WearDirectSet.ReadingProof("phone", 17, first, 6, shared.getString("watch.boot", "")!!),
            WearDirectSet.readingProof(first, 5, 6))
        assertNull(WearDirectSet.readingProof(third, 5, 6))
        assertNotNull(WearDirectSet.readingProof(second, 5, 6))
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(300))
        assertNotNull(WearDirectSet.readingProof(second, 6, 7)) // a five-minute lane can now prove itself
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(DirectAcquisitionBudget.WATCH_PROOF_MS - 300_000L))
        assertNull(WearDirectSet.readingProof(second, 7, 8)) // ordinary heartbeat resumes
    }

    @Test fun acknowledgedWatchRebootRestoresProofWithoutNeedingPhoneOrReactivatingRoute() = kotlinx.coroutines.runBlocking {
        val settings = Applic.app.contentResolver
        android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 37)
        val route = WearDirectSet.Snapshot(17, true, pair.associateWith { 17L })
        val shared = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
        val bytes = WearDirectSet.encode(route)
        if (Applic.isWearable) assertTrue(WearDirectSet.watchApply("phone", bytes))
        else shared.edit().putString("watch.node", "phone").putString("watch.snapshot",
            bytes.copyOfRange(1, bytes.size).toString(Charsets.UTF_8)).commit()
        assertNull(WearDirectSet.readingProof(first, 0, 100)) // new route still requires delivered ACK
        assertTrue(WearDirectSet.activateWatch("phone", route))
        val old = WearDirectSet.readingProof(first, 100, 101)!!
        val initialStart = shared.getLong("watch.startElapsed", -1)
        advanceSeconds(100)
        android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 38)
        assertTrue(WearDirectSet.watchPrefers(first)!!) // persisted assignment remains authorized offline
        if (Applic.isWearable) WearSensorClaim.restoreOnStart() // actual application boot entrypoint
        // Same route's reply/resend is not a new assignment, regardless of boot.
        assertFalse(WearDirectSet.activateWatch("phone", route))
        assertEquals("boot:38", shared.getString("watch.boot", null))
        assertTrue(shared.getLong("watch.startElapsed", -1) > initialStart)
        assertNull(WearDirectSet.readingProof(first, 101, 101)) // no retained/duplicate sample proof
        val new = WearDirectSet.readingProof(first, 101, 102)!!
        assertEquals(route.generation, new.generation)
        var sends = 0
        WearDirectSet.deliverProof(old, { true }, { sends++; true }, { error("unexpected retry") })
        assertEquals(0, sends) // an old locally captured proof cannot be retried under a new boot
        WearDirectSet.deliverProof(new, { true }, { sends++; true }, { error("unexpected retry") })
        assertEquals(1, sends)
        val restoredStart = shared.getLong("watch.startElapsed", -1)
        advanceSeconds(30)
        if (Applic.isWearable) assertTrue(WearDirectSet.watchApply("phone", bytes))
        assertFalse(WearDirectSet.activateWatch("phone", route))
        assertEquals(restoredStart, shared.getLong("watch.startElapsed", -1)) // no renewal on repeated ACK
    }

    private fun phoneProofAfterWatchReboot(atSeconds: Long, timely: Boolean) {
        if (Applic.isWearable) return
        val node = "cadence-watch"
        val settings = Applic.app.contentResolver
        val executor = SensorOwnershipRuntime::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(SensorOwnershipRuntime) as java.util.concurrent.ScheduledExecutorService
        val parked = java.util.concurrent.CountDownLatch(1)
        val unpark = java.util.concurrent.CountDownLatch(1)
        executor.execute { parked.countDown(); unpark.await(10, java.util.concurrent.TimeUnit.SECONDS) }
        assertTrue(parked.await(5, java.util.concurrent.TimeUnit.SECONDS))
        try {
            android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 7)
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute()
            WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(route))
            val before = WearDirectSet.phoneIntent(node)!!
            assertTrue(before.ackElapsed >= 0L)
            assertTrue(WearDirectSet.acceptActivationProof(node, first, route.generation, 101))
            // The same harness represents each endpoint. Keep the phone's
            // original boot marker and elapsed boundary when the watch reboots.
            android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 37)
            val shared = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
            val bytes = WearDirectSet.encode(route)
            shared.edit().putString("watch.node", "phone").putString("watch.snapshot",
                bytes.copyOfRange(1, bytes.size).toString(Charsets.UTF_8)).commit()
            assertTrue(WearDirectSet.activateWatch("phone", route))
            advanceSeconds(atSeconds)
            android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 38)
            assertFalse(WearDirectSet.activateWatch("phone", route))
            val proof = WearDirectSet.readingProof(second, 100, 101)!!
            val duplicateAck = WearDirectSet.watchAckFrame("phone", route, null)!!
            android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 7)
            MessageSender.onCompanionEnabledChanged(true)
            WearSensorClaimStatus.onRemoteStatus(node, duplicateAck)
            WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.proofFrame(proof))
            val after = WearDirectSet.phoneIntent(node)!!
            assertEquals(before.ackElapsed, after.ackElapsed)
            assertEquals(before.startedElapsed, after.startedElapsed)
            assertEquals(before.budgets, after.budgets)
            assertEquals(timely, second in after.provedSamples)
            assertEquals(timely, WearDirectSet.recordActivationProof(node, after))
            if (!timely) {
                assertTrue(WearDirectSet.acquisitionExpired(after))
                assertTrue(WearDirectSet.abortOnPhoneFallback(node, second, route.generation, true))
                assertFalse(WearDirectSet.enabled(node)!!)
            }
        } finally { unpark.countDown() }
    }

    @Test fun newBootProofCanCompleteWithinOriginalFiveMinuteLaneBudget() = phoneProofAfterWatchReboot(345, true)

    @Test fun rebootDoesNotRenewOriginalPhoneDeadline() = phoneProofAfterWatchReboot(360, false)

    private fun advanceSeconds(seconds: Long) = org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(seconds))

    /** Real native five-minute callback + one-minute roster, without a radio or native sensor. */
    private fun cadenceRoute(): WearDirectSet.Snapshot {
        val fast = object : SuperGattCallback(first, 0L, 0) {
            override fun getReadingIntervalMinutes() = 1
        }
        val slow = DexGattCallback(second, 0L)
        assertEquals(5, slow.readingIntervalMinutes)
        SensorBluetooth.gattcallbacks.add(fast)
        SensorBluetooth.gattcallbacks.add(slow)
        val pending = WearDirectSet.begin("cadence-watch", true)!!
        val route = WearDirectSet.commitPreparedAll("cadence-watch", pending.epoch,
            pair.map { prepare("cadence-watch", it, pending.epoch) }, pair.associateWith { 100L }) { pair }!!
        assertEquals(mapOf(first to 180_000L, second to 360_000L), WearDirectSet.phoneIntent("cadence-watch")!!.budgets)
        return route
    }

    @Test fun fastAndFiveMinuteLanesUseTheSameElapsedPolicyButIndependentBudgets() {
        val node = "cadence-watch"
        val route = cadenceRoute()
        // The phone retains collection until complete ACK. Setup/transport
        // latency cannot consume the slow sample's acquisition allowance.
        advanceSeconds(150)
        assertTrue(WearDirectSet.effectiveAssigned(node)!!.isEmpty())
        assertTrue(WearDirectSet.acknowledge(node, route))
        val ack = WearDirectSet.phoneIntent(node)!!.ackElapsed
        advanceSeconds(60)
        MessageSender.onCompanionEnabledChanged(true)
        assertTrue(WearDirectSet.acceptActivationProof(node, first, route.generation, 101))
        advanceSeconds(60)
        assertTrue(WearDirectSet.acknowledge(node, route))
        assertEquals(ack, WearDirectSet.phoneIntent(node)!!.ackElapsed) // duplicate ACK does not renew either lane
        MessageSender.onCompanionEnabledChanged(true)
        assertTrue(WearDirectSet.acceptActivationProof(node, first, route.generation, 102))
        advanceSeconds(90) // old phone and global deadlines have both elapsed
        val pending = WearDirectSet.phoneIntent(node)!!
        assertFalse(WearDirectSet.acquisitionExpired(pending))
        assertEquals(mapOf(first to 102L), pending.provedSamples) // durable advancing proof, not a current report
        assertNull(WearDirectSet.pendingLaneRemaining(node, first, route.generation))
        val remaining = WearDirectSet.pendingLaneRemaining(node, second, route.generation)
        assertEquals(150_000L, remaining)
        val wall = System.currentTimeMillis()
        for (correctedWall in listOf(wall - 3_600_000L, wall, wall + 3_600_000L)) {
            assertFalse(SensorOwnershipPolicy.shouldReadLocally(true, SensorOwnershipPolicy.Intent.YIELD,
                false, 0L, null, correctedWall, 11 * 60_000L, DirectAcquisitionBudget.yieldUntil(correctedWall, remaining, false)))
        }
        advanceSeconds(90)
        MessageSender.onCompanionEnabledChanged(true)
        assertTrue(WearDirectSet.acceptActivationProof(node, second, route.generation, 101))
        assertTrue(WearDirectSet.recordActivationProof(node, pending))
        assertTrue(WearDirectSet.acquisitionCompleted(node, route))
        assertEquals(pair, WearDirectSet.effectiveAssigned(node))
        assertFalse(WearDirectSet.abortOnPhoneFallback(node, first, route.generation, true)) // silence is not a Return
        assertEquals(pair, WearDirectSet.effectiveAssigned(node))
        assertTrue(WearDirectSet.returnGlobalForSensor(node, first, route.generation)) // deliberate Return stops all
        assertEquals(emptySet<String>(), WearDirectSet.effectiveAssigned(node))
    }

    @Test fun reconcileCannotReturnARouteWhenProofArrivesDuringItsOwnershipDecision() {
        if (Applic.isWearable) return
        val node = "cadence-watch"
        val route = cadenceRoute()
        assertTrue(WearDirectSet.acknowledge(node, route))
        val executor = SensorOwnershipRuntime::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(SensorOwnershipRuntime) as java.util.concurrent.ScheduledExecutorService
        val parked = java.util.concurrent.CountDownLatch(1)
        val unpark = java.util.concurrent.CountDownLatch(1)
        executor.execute {
            parked.countDown()
            unpark.await(10, java.util.concurrent.TimeUnit.SECONDS)
        }
        assertTrue(parked.await(5, java.util.concurrent.TimeUnit.SECONDS))
        try {
            // Keep the normal ownership worker parked so only this one actual
            // reconciliation can run across the route/proof commit boundary.
            MessageSender.onCompanionEnabledChanged(true)
            val reconcile = SensorOwnershipRuntime::class.java.getDeclaredMethod("reconcile").apply { isAccessible = true }
            val error = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val deciding = Thread {
                try { reconcile.invoke(SensorOwnershipRuntime) }
                catch (t: Throwable) { error.set(t) }
            }.apply { isDaemon = true }
            synchronized(WearDirectSet) {
                deciding.start()
                // The old implementation has already read its peer report by
                // this monitor boundary, but not the durable first-proof state.
                val until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < until && !(deciding.state == Thread.State.BLOCKED &&
                        deciding.stackTrace.any { it.methodName.startsWith("pendingLaneRemaining") })) {
                    if (!deciding.isAlive) break
                    Thread.yield()
                }
                assertTrue("reconcile did not reach route proof boundary: ${deciding.stackTrace.toList()}",
                    deciding.state == Thread.State.BLOCKED && deciding.stackTrace.any { it.methodName.startsWith("pendingLaneRemaining") })
                // A proof arrives before the pending-state read completes.
                assertTrue(WearDirectSet.acceptActivationProof(node, first, route.generation, 101))
                assertTrue(WearDirectSet.acceptActivationProof(node, second, route.generation, 101))
                assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
                assertEquals(pair, WearDirectSet.effectiveAssigned(node))
            }
            deciding.join(5_000L)
            assertFalse(deciding.isAlive)
            assertNull(error.get())
            val observed = WearDirectSet.phoneIntent(node)!!.snapshot
            assertEquals("freshly proven generation was replaced during reconcile", route, observed)
            assertEquals(pair, WearDirectSet.effectiveAssigned(node))
        } finally {
            unpark.countDown()
        }
    }

    /** Park only the ownership executor so tests explicitly drive real reconciliation. */
    private fun withOwnershipParked(action: () -> Unit) {
        val executor = SensorOwnershipRuntime::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(SensorOwnershipRuntime) as java.util.concurrent.ScheduledExecutorService
        val parked = java.util.concurrent.CountDownLatch(1)
        val unpark = java.util.concurrent.CountDownLatch(1)
        executor.execute { parked.countDown(); unpark.await(10, java.util.concurrent.TimeUnit.SECONDS) }
        assertTrue(parked.await(5, java.util.concurrent.TimeUnit.SECONDS))
        try { action() } finally { unpark.countDown() }
    }

    private fun peerBook(): PeerOwnershipBook =
        SensorOwnershipRuntime::class.java.getDeclaredField("peerProofs").apply { isAccessible = true }
            .get(SensorOwnershipRuntime) as PeerOwnershipBook

    private fun reconcileOwnership() =
        SensorOwnershipRuntime::class.java.getDeclaredMethod("reconcile").apply { isAccessible = true }.invoke(SensorOwnershipRuntime)

    private fun peerWire(id: String, owns: Boolean, sample: Long): ByteArray {
        val serial = id.toByteArray()
        return java.nio.ByteBuffer.allocate(11 + serial.size).put(1).put(if (owns) 1 else 0)
            .put(serial.size.toByte()).put(serial).putLong(sample).array()
    }

    @Test fun coldAcknowledgedRosterBeforeFirstProofUsesOriginalBudget() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val node = "cadence-watch"
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute()
            assertTrue(WearDirectSet.acknowledge(node, route))
            val original = WearDirectSet.phoneIntent(node)!!
            advanceSeconds(150)
            MessageSender.onCompanionEnabledChanged(true)
            val callbacks = SensorBluetooth.mygatts()
            val bluetooth = SensorBluetooth.blueone
            SensorBluetooth.blueone = null
            SensorBluetooth.gattcallbacks.clear()
            try {
                WearProtocol.onPeerVersionReport(WearProtocol.handshake(), node)
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
                assertEquals(original.ackElapsed, WearDirectSet.phoneIntent(node)!!.ackElapsed)
                assertEquals(30_000L, WearDirectSet.pendingLaneRemaining(node, first, route.generation))
                advanceSeconds(15)
                MessageSender.onCompanionEnabledChanged(true)
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                assertEquals(15_000L, WearDirectSet.pendingLaneRemaining(node, first, route.generation))
                advanceSeconds(15)
                MessageSender.onCompanionEnabledChanged(true)
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                assertFalse(WearDirectSet.enabled(node)!!) // cannot outlast original fast-lane deadline
            } finally {
                SensorBluetooth.blueone = bluetooth
                SensorBluetooth.gattcallbacks.addAll(callbacks)
            }
        }
    }

    @Test fun completedDirectSilenceResumesPhoneWithoutRevokingAssignment() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val node = "cadence-watch"
            // Legacy ordinary-negative revocation is valid only after the
            // peer has actually negotiated the old status contract.
            WearProtocol.onPeerVersionReport("v:1\n${WearDirectSet.CAPABILITY}".toByteArray(), node)
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute()
            assertTrue(WearDirectSet.acknowledge(node, route))
            pair.forEach { assertTrue(WearDirectSet.acceptActivationProof(node, it, route.generation, 101)) }
            assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
            reconcileOwnership()
            for (id in pair) assertTrue(SensorOwnershipRuntime.hasStoodDown(id))
            val book = peerBook()
            // Simulate the last authentic selected-watch report having aged past
            // the existing silence policy, without advancing the JVM wall clock.
            for (id in pair) book.note(node, id,
                SensorOwnershipPolicy.PeerReport(true, 101, System.currentTimeMillis() - 32 * 60_000L),
                generation = route.generation)
            reconcileOwnership()
            assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
            for (id in pair) assertFalse(SensorOwnershipRuntime.hasStoodDown(id))
            // A real selected-watch report on reunion yields the phone again.
            for (id in pair) SensorOwnershipRuntime.onPeerReport(peerWire(id, true, 102), node)
            reconcileOwnership()
            assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
            for (id in pair) assertTrue(SensorOwnershipRuntime.hasStoodDown(id))
            SensorOwnershipRuntime.onPeerReport(peerWire(first, false, 102), node)
            reconcileOwnership()
            assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot) // brief disconnect, grace not spent
            SensorOwnershipRuntime.onPeerReport(peerWire(first, true, 103), node)
            // Confirmed selected-watch stand-down after the existing grace.
            book.note(node, first, SensorOwnershipPolicy.PeerReport(false, 103, System.currentTimeMillis() - 16_000L))
            reconcileOwnership()
            assertFalse(WearDirectSet.enabled(node)!!)
        }
    }

    @Test fun acquiredDirectAutoDisconnectWaitsForFreshSelectedPeerOnReunion() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val node = "cadence-watch"
            val prefs = Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
            val autoBefore = prefs.getBoolean(AutoSensorSwitch.PREF_KEY, false)
            val senderField = MessageSender::class.java.getDeclaredField("messagesender").apply { isAccessible = true }
            val saved = senderField.get(null)
            val since = SensorOwnershipRuntime::class.java.getDeclaredField("peerUndiscoverableSince").apply { isAccessible = true }
            val savedSince = since.getLong(SensorOwnershipRuntime)
            try {
                MessageSender.onCompanionEnabledChanged(true)
                prefs.edit().putBoolean(AutoSensorSwitch.PREF_KEY, true).commit()
                val route = cadenceRoute()
                assertTrue(WearDirectSet.acknowledge(node, route))
                pair.forEach { assertTrue(WearDirectSet.acceptActivationProof(node, it, route.generation, 101)) }
                assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
                reconcileOwnership()
                for (id in pair) assertTrue(SensorOwnershipRuntime.hasStoodDown(id))
                val sender = MessageSender(Applic.app)
                sender.nodes = emptySet()
                senderField.set(null, sender)
                since.setLong(SensorOwnershipRuntime, System.currentTimeMillis() - 31_000L)
                reconcileOwnership()
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
                assertFalse(WearDirectSet.status(node) == WearDirectSet.STATUS_WATCH)
                for (id in pair) assertFalse(SensorOwnershipRuntime.hasStoodDown(id))
                // Discovery finds another coupled receiver, not the selected one.
                val other = object : com.google.android.gms.wearable.Node {
                    override fun getId() = "other-watch"
                    override fun getDisplayName() = "other"
                    override fun isNearby() = true
                }
                sender.nodes = setOf(other)
                for (id in pair) SensorOwnershipRuntime.onPeerReport(peerWire(id, true, 999), "other-watch")
                reconcileOwnership()
                for (id in pair) assertFalse(SensorOwnershipRuntime.hasStoodDown(id))
                // A delivered selected-node report, not any discoverable peer, resumes Direct.
                for (id in pair) SensorOwnershipRuntime.onPeerReport(peerWire(id, true, 102), node)
                reconcileOwnership()
                for (id in pair) assertTrue(SensorOwnershipRuntime.hasStoodDown(id))
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
            } finally {
                senderField.set(null, saved)
                since.setLong(SensorOwnershipRuntime, savedSince)
                prefs.edit().putBoolean(AutoSensorSwitch.PREF_KEY, autoBefore).commit()
            }
        }
    }

    @Test fun coldPhoneCacheDoesNotCancelPreviouslyAcquiredRoute() {
        if (Applic.isWearable) return
        val node = "cadence-watch"
        val executor = SensorOwnershipRuntime::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(SensorOwnershipRuntime) as java.util.concurrent.ScheduledExecutorService
        val parked = java.util.concurrent.CountDownLatch(1)
        val unpark = java.util.concurrent.CountDownLatch(1)
        executor.execute { parked.countDown(); unpark.await(10, java.util.concurrent.TimeUnit.SECONDS) }
        assertTrue(parked.await(5, java.util.concurrent.TimeUnit.SECONDS))
        try {
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute()
            assertTrue(WearDirectSet.acknowledge(node, route))
            pair.forEach { assertTrue(WearDirectSet.acceptActivationProof(node, it, route.generation, 101)) }
            assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
            // Simulate process death: disk route/ACK/proof remain, peer cache evaporates.
            val book = SensorOwnershipRuntime::class.java.getDeclaredField("peerProofs").apply { isAccessible = true }
                .get(SensorOwnershipRuntime) as PeerOwnershipBook
            book.clear()
            // Capability discovery also precedes Bluetooth startup. Resume the
            // real saved route while the process's callback roster is still empty.
            val callbacks = SensorBluetooth.mygatts()
            val bluetooth = SensorBluetooth.blueone
            SensorBluetooth.blueone = null
            SensorBluetooth.gattcallbacks.clear()
            try {
                WearProtocol.onPeerVersionReport(WearProtocol.handshake(), node)
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
            } finally {
                SensorBluetooth.blueone = bluetooth
                SensorBluetooth.gattcallbacks.addAll(callbacks)
            }
            val reconcile = SensorOwnershipRuntime::class.java.getDeclaredMethod("reconcile").apply { isAccessible = true }
            reconcile.invoke(SensorOwnershipRuntime)
            assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
            val deadline = WearDirectSet.phoneIntent(node)!!.restoreUntil
            val ack = WearDirectSet.phoneIntent(node)!!.ackElapsed
            val request = WearDirectSet.restoreFrame(node, route)!!
            val nonce = org.json.JSONObject(request.copyOfRange(1, request.size).toString(Charsets.UTF_8)).getString("refresh")
            val current = pair.associateWith { 101L }
            advanceSeconds(20)
            MessageSender.onCompanionEnabledChanged(true)
            // Delayed ordinary ownership and previous-process/previous-route/other-peer
            // replies cannot finish recovery, even when their sample is newer.
            fun ordinary(id: String, owns: Boolean, sample: Long): ByteArray {
                val serial = id.toByteArray()
                return java.nio.ByteBuffer.allocate(11 + serial.size).put(1).put(if (owns) 1 else 0)
                    .put(serial.size.toByte()).put(serial).putLong(sample).array()
            }
            SensorOwnershipRuntime.onPeerReport(ordinary(first, true, 102), node)
            WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(route, "previous-process", current))
            WearSensorClaimStatus.onRemoteStatus("other-watch", WearDirectSet.ack(route, nonce, current))
            val old = route.copy(generation = route.generation - 1, lanes = pair.associateWith { route.generation - 1 })
            WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(old, nonce, current))
            assertEquals(40_000L, WearDirectSet.pendingLaneRemaining(node, first, route.generation))
            assertEquals(WearDirectSet.STATUS_PENDING, WearDirectSet.status(node))
            assertFalse(WearDirectSet.acceptActivationProof(node, first, route.generation, 102))
            // Another cold start cannot buy another 60 seconds.
            book.clear()
            assertEquals(40_000L, WearDirectSet.pendingLaneRemaining(node, second, route.generation))
            assertEquals(deadline, WearDirectSet.phoneIntent(node)!!.restoreUntil)
            WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(route, nonce, current))
            assertEquals(-1L, WearDirectSet.phoneIntent(node)!!.restoreUntil)
            assertEquals(ack, WearDirectSet.phoneIntent(node)!!.ackElapsed)
            assertNull(WearDirectSet.pendingLaneRemaining(node, first, route.generation))
            assertNull(WearDirectSet.pendingLaneRemaining(node, second, route.generation))
            reconcile.invoke(SensorOwnershipRuntime)
            assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
            // Actual stand-down after a successful refresh is ordinary loss, not
            // another cold-cache grace window.
            SensorOwnershipRuntime.onPeerReport(ordinary(first, false, 101), node)
            assertFalse(book.get(node, first, System.currentTimeMillis())!!.owns)
            assertNull(WearDirectSet.pendingLaneRemaining(node, first, route.generation))
            // The existing ordinary stand-down confirmation uses wall time;
            // exercise its deadline without depending on the JVM wall clock.
            val confirmedAt = System.currentTimeMillis() + 16_000L
            val stopped = book.get(node, first, confirmedAt, 15_000L)
            val read = SensorOwnershipPolicy.shouldReadLocally(true, SensorOwnershipPolicy.Intent.YIELD,
                false, 0L, stopped, confirmedAt, 11 * 60_000L)
            assertTrue(read)
            // A simulated future wall time alone is not a real elapsed
            // stand-down at the runtime boundary. Keep Direct until confirmed.
            assertFalse(WearDirectSet.abortOnPhoneFallback(node, first, route.generation, read))
            assertTrue(WearDirectSet.returnGlobalForSensor(node, first, route.generation))
            assertFalse(WearDirectSet.phoneIntent(node)!!.snapshot.enabled)
        } finally { unpark.countDown() }
    }

    @Test fun unresponsiveAcquiredRestoreFallsBackThenFreshProbeRecovers() {
        if (Applic.isWearable) return
        val node = "cadence-watch"
        val executor = SensorOwnershipRuntime::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(SensorOwnershipRuntime) as java.util.concurrent.ScheduledExecutorService
        val parked = java.util.concurrent.CountDownLatch(1)
        val unpark = java.util.concurrent.CountDownLatch(1)
        executor.execute { parked.countDown(); unpark.await(10, java.util.concurrent.TimeUnit.SECONDS) }
        assertTrue(parked.await(5, java.util.concurrent.TimeUnit.SECONDS))
        try {
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute()
            assertTrue(WearDirectSet.acknowledge(node, route))
            pair.forEach { assertTrue(WearDirectSet.acceptActivationProof(node, it, route.generation, 101)) }
            assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
            val book = SensorOwnershipRuntime::class.java.getDeclaredField("peerProofs").apply { isAccessible = true }
                .get(SensorOwnershipRuntime) as PeerOwnershipBook
            book.clear()
            val reconcile = SensorOwnershipRuntime::class.java.getDeclaredMethod("reconcile").apply { isAccessible = true }
            reconcile.invoke(SensorOwnershipRuntime)
            val nonce = org.json.JSONObject(WearDirectSet.restoreFrame(node, route)!!.let { it.copyOfRange(1, it.size) }.toString(Charsets.UTF_8)).getString("refresh")
            advanceSeconds(40)
            MessageSender.onCompanionEnabledChanged(true)
            // One responding lane is not permission to extend the non-responder.
            WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(route, nonce, mapOf(first to 101L)))
            assertEquals(20_000L, WearDirectSet.pendingLaneRemaining(node, second, route.generation))
            advanceSeconds(20)
            MessageSender.onCompanionEnabledChanged(true)
            WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(route, nonce, mapOf(second to 101L)))
            assertEquals(0L, WearDirectSet.pendingLaneRemaining(node, second, route.generation))
            reconcile.invoke(SensorOwnershipRuntime)
            assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
            assertTrue(SensorOwnershipRuntime.hasStoodDown(first))
            assertFalse(SensorOwnershipRuntime.hasStoodDown(second))
            val deadline = WearDirectSet.phoneIntent(node)!!.restoreUntil
            // An untagged delayed heartbeat from the selected watch cannot clear
            // a cold proof cache even though the phone is now collecting.
            SensorOwnershipRuntime.onPeerReport(peerWire(second, true, 102), node)
            reconcile.invoke(SensorOwnershipRuntime)
            assertFalse(SensorOwnershipRuntime.hasStoodDown(second))
            val newFrame = WearDirectSet.restoreFrame(node, route)!!
            val fresh = org.json.JSONObject(newFrame.copyOfRange(1, newFrame.size).toString(Charsets.UTF_8)).getString("refresh")
            assertNotEquals(nonce, fresh)
            assertEquals(deadline, WearDirectSet.phoneIntent(node)!!.restoreUntil) // no renewed wait
            WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(route, nonce, mapOf(second to 102L)))
            assertEquals(0L, WearDirectSet.pendingLaneRemaining(node, second, route.generation))
            WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(route, fresh, mapOf(second to 102L)))
            assertNull(WearDirectSet.pendingLaneRemaining(node, second, route.generation))
            reconcile.invoke(SensorOwnershipRuntime)
            assertTrue(SensorOwnershipRuntime.hasStoodDown(second))
            assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
        } finally { unpark.countDown() }
    }

    @Test fun acquiredFallbackSurvivesColdRosterUntilActualInitializedMismatch() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val node = "cadence-watch"
            val bluetooth = SensorBluetooth.blueone
            try {
                MessageSender.onCompanionEnabledChanged(true)
                val route = cadenceRoute()
                assertTrue(WearDirectSet.acknowledge(node, route))
                pair.forEach { assertTrue(WearDirectSet.acceptActivationProof(node, it, route.generation, 101)) }
                assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
                reconcileOwnership()
                val book = peerBook()
                // Complete Direct, then actually fall back on the phone.
                pair.forEach { book.note(node, it,
                    SensorOwnershipPolicy.PeerReport(true, 101, System.currentTimeMillis() - 32 * 60_000L),
                    generation = route.generation) }
                reconcileOwnership()
                for (id in pair) assertFalse(SensorOwnershipRuntime.hasStoodDown(id))
                val expired = WearDirectSet.phoneIntent(node)!!.restoreUntil
                assertTrue(expired in 0L..android.os.SystemClock.elapsedRealtime())
                val callbacks = SensorBluetooth.mygatts()
                // Simulate process death after fallback: the persisted wait is
                // already spent; discovery precedes the authoritative roster.
                book.clear()
                SensorBluetooth.blueone = null
                SensorBluetooth.gattcallbacks.clear()
                WearProtocol.onPeerVersionReport(WearProtocol.handshake(), node)
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
                assertEquals(expired, WearDirectSet.phoneIntent(node)!!.restoreUntil)
                advanceSeconds(120)
                MessageSender.onCompanionEnabledChanged(true)
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
                assertEquals(expired, WearDirectSet.phoneIntent(node)!!.restoreUntil)
                // Once the roster is actually initialized, keeping the complete
                // set is valid; the spent refresh wait never reopens.
                SensorBluetooth.blueone = SensorBluetooth().apply { bluetoothStarted = true }
                SensorBluetooth.gattcallbacks.addAll(callbacks)
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
                assertEquals(0L, WearDirectSet.pendingLaneRemaining(node, first, route.generation))
                reconcileOwnership()
                for (id in pair) assertFalse(SensorOwnershipRuntime.hasStoodDown(id))
                // Actual initialized sensor removal remains a global abort.
                SensorBluetooth.gattcallbacks.remove(callbacks.single { SensorIdentity.matches(it.SerialNumber, second) })
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                assertFalse(WearDirectSet.enabled(node)!!)
                assertEquals(emptySet<String>(), WearDirectSet.effectiveAssigned(node))
            } finally { SensorBluetooth.blueone = bluetooth }
        }
    }

    @Test fun restoredWatchRepliesOnlyWithActuallyAcceptedLocalReading() {
        if (!Applic.isWearable) return
        val watchFirst = "SIBI:RESTORECALLBACK"
        val watchSecond = "ICAN:RESTORECALLBACK2"
        val route = WearDirectSet.Snapshot(17, true, setOf(watchFirst, watchSecond).associateWith { 17L })
        val nonce = "restart-test-process"
        assertTrue(WearDirectSet.watchApply("phone", WearDirectSet.encode(route, nonce)))
        fun samples(): org.json.JSONObject {
            val frame = WearDirectSet.watchAckFrame("phone", route, nonce)!!
            val body = org.json.JSONObject(frame.copyOfRange(1, frame.size).toString(Charsets.UTF_8))
            assertEquals(nonce, body.getString("refresh"))
            return body.getJSONObject("samples")
        }
        assertEquals(0, samples().length()) // no radio release before ACK
        assertTrue(WearDirectSet.activateWatch("phone", route))
        // Direct's production ACK path arms the watch transport after persisting
        // activation. This fixture supplies fake physical callbacks instead of
        // starting Android Bluetooth; model that same radio-ready boundary.
        SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
        SensorBluetooth.gattcallbacks.add(DexGattCallback(watchFirst, 0L))
        SensorBluetooth.gattcallbacks.add(DexGattCallback(watchSecond, 0L))
        assertEquals(0, samples().length()) // setup/callback existence is not acquisition
        val now = System.currentTimeMillis()
        SensorOwnershipRuntime.noteLocalReading(watchFirst, now)
        assertTrue(SensorOwnershipRuntime.readsLocally(watchFirst))
        assertEquals(now, SensorOwnershipRuntime.freshLocalReadingSample(watchFirst))
        assertEquals(now, samples().getLong(watchFirst))
        assertFalse(samples().has(watchSecond))
        assertNull(WearDirectSet.watchAckFrame("other-phone", route, nonce))
        assertTrue(WearDirectSet.watchApply("phone", WearDirectSet.encode(WearDirectSet.Snapshot(18, false, emptyMap()))))
        assertNull(WearDirectSet.watchAckFrame("phone", route, nonce)) // late reply cannot assert old route
    }

    @Test fun refreshUsesPerReadingOwnershipFreshnessRatherThanDisplayTimeout() {
        if (!Applic.isWearable) return
        val id = "DEX:LONGRESTOREFRESH"
        val route = WearDirectSet.Snapshot(73, true, mapOf(id to 73L))
        val nonce = "cadence-recovery"
        assertTrue(WearDirectSet.watchApply("phone", WearDirectSet.encode(route, nonce)))
        assertTrue(WearDirectSet.activateWatch("phone", route))
        // Simulate the transport that the real Direct ACK activation arms.
        SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
        SensorBluetooth.gattcallbacks.add(DexGattCallback(id, 0L))
        val sample = System.currentTimeMillis() - 6 * 60_000L
        SensorOwnershipRuntime.noteLocalReading(id, sample)
        // Simulate the real accepted receipt having aged in place, independently
        // of the JVM wall clock and without supplying a retained history row.
        val receipts = SensorOwnershipRuntime::class.java.getDeclaredField("localReadingSeenAt").apply { isAccessible = true }
            .get(SensorOwnershipRuntime) as java.util.concurrent.ConcurrentHashMap<String, SensorOwnershipRuntime.LocalReadingReceipt>
        val entry = receipts.entries.single { it.value.sampleTimeMs == sample }
        receipts[entry.key] = SensorOwnershipRuntime.LocalReadingReceipt(sample, sample)
        assertTrue(SensorOwnershipRuntime.readsLocally(id))
        val frame = WearDirectSet.watchAckFrame("phone", route, nonce)!!
        val reported = org.json.JSONObject(frame.copyOfRange(1, frame.size).toString(Charsets.UTF_8)).getJSONObject("samples")
        assertEquals(sample, reported.optLong(id)) // 6m is still within existing 11m ownership freshness
        receipts[entry.key] = SensorOwnershipRuntime.LocalReadingReceipt(sample - 6 * 60_000L, sample - 6 * 60_000L)
        val staleFrame = WearDirectSet.watchAckFrame("phone", route, nonce)!!
        assertFalse(org.json.JSONObject(staleFrame.copyOfRange(1, staleFrame.size).toString(Charsets.UTF_8))
            .getJSONObject("samples").has(id)) // 12m is past the per-reading ownership freshness
    }

    @Test fun continuousProofRetriesAcrossARealGattDisconnect() = kotlinx.coroutines.runBlocking {
        if (!Applic.isWearable) return@runBlocking
        val id = "SIBI:RETRYCONNECTED"
        val route = WearDirectSet.Snapshot(74, true, mapOf(id to 74L))
        assertTrue(WearDirectSet.watchApply("phone", WearDirectSet.encode(route)))
        assertTrue(WearDirectSet.activateWatch("phone", route))
        // The fake GATT below is already on an armed physical transport.
        SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
        val callback = object : SuperGattCallback(id, 0L, 0) {
            fun accepted(sample: Long) = markLocalReadingAccepted(sample)
            override fun getReadingIntervalMinutes() = 1
        }
        val gatt = org.robolectric.shadow.api.Shadow.newInstanceOf(android.bluetooth.BluetoothGatt::class.java)
        callback.mBluetoothGatt = gatt
        SensorBluetooth.gattcallbacks.add(callback)
        callback.onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
        val sample = System.currentTimeMillis()
        callback.accepted(sample)
        assertTrue(SensorOwnershipRuntime.readsLocally(id))
        val proof = WearDirectSet.readingProof(id, sample - 1, sample)!!
        val sent = mutableListOf<ByteArray>()
        WearDirectSet.deliverProof(proof, send = { payload ->
            sent.add(payload)
            if (sent.size == 1) callback.onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_DISCONNECTED)
            sent.size == 2
        }, wait = { advanceSeconds(5) })
        assertFalse(SensorOwnershipRuntime.readsLocally(id))
        assertEquals(2, sent.size)
        assertArrayEquals(sent[0], sent[1])
        callback.onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
        callback.accepted(sample + 1)
        WearDirectSet.deliverProof(proof, send = { sent.add(it); true }, wait = { error("obsolete proof") })
        assertEquals(2, sent.size)
        val next = WearDirectSet.readingProof(id, sample, sample + 1)!!
        SensorOwnershipRuntime::class.java.getDeclaredMethod("release", String::class.java)
            .apply { isAccessible = true }.invoke(SensorOwnershipRuntime, id)
        WearDirectSet.deliverProof(next, send = { sent.add(it); true }, wait = { error("released proof") })
        assertEquals(2, sent.size)
    }

    @Test fun failedSendRetriesExactLateFiveMinuteProof() = kotlinx.coroutines.runBlocking {
        val node = "cadence-watch"
        val route = if (Applic.isWearable) WearDirectSet.Snapshot(17, true, pair.associateWith { 17L }) else cadenceRoute()
        if (!Applic.isWearable) {
            MessageSender.onCompanionEnabledChanged(true)
            assertTrue(WearDirectSet.acknowledge(node, route))
            assertTrue(WearDirectSet.acceptActivationProof(node, first, route.generation, 101))
        }
        val bytes = WearDirectSet.encode(route)
        val shared = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
        shared.edit().putString("watch.node", "phone").putString("watch.snapshot",
            bytes.copyOfRange(1, bytes.size).toString(Charsets.UTF_8)).commit()
        assertTrue(WearDirectSet.activateWatch("phone", route))
        advanceSeconds(345)
        val proof = WearDirectSet.readingProof(second, 100, 101)!!
        val sent = mutableListOf<ByteArray>()
        WearDirectSet.deliverProof(proof, { true }, { payload ->
            sent.add(payload)
            if (sent.size == 2 && !Applic.isWearable) {
                MessageSender.onCompanionEnabledChanged(true)
                WearSensorClaimStatus.onRemoteStatus(node, payload)
            }
            sent.size == 2
        }, { advanceSeconds(5) })
        assertEquals(2, sent.size)
        assertArrayEquals(sent[0], sent[1])
        if (!Applic.isWearable) assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))

        // Failed transmissions stop as soon as the sample is superseded.
        var fresh = true
        var attempts = 0
        WearDirectSet.deliverProof(proof, { fresh }, { attempts++; false }, { fresh = false })
        assertEquals(1, attempts)
        // And an unchanged sample must never be resent into a replacement route.
        val next = WearDirectSet.Snapshot(route.generation + 1, false, emptyMap())
        attempts = 0
        WearDirectSet.deliverProof(proof, { true }, { attempts++; false }, {
            val off = WearDirectSet.encode(next)
            shared.edit().putString("watch.snapshot", off.copyOfRange(1, off.size).toString(Charsets.UTF_8)).commit()
        })
        assertEquals(1, attempts)
    }

    @Test fun missingFastLaneCannotWaitForSlowLaneAndLateProofCannotLatch() {
        val node = "cadence-watch"
        val route = cadenceRoute()
        assertTrue(WearDirectSet.acknowledge(node, route))
        advanceSeconds(180)
        val state = WearDirectSet.phoneIntent(node)!!
        assertTrue(WearDirectSet.acquisitionExpired(state))
        assertEquals(0L, WearDirectSet.pendingLaneRemaining(node, first, route.generation))
        assertEquals(180_000L, WearDirectSet.pendingLaneRemaining(node, second, route.generation))
        assertFalse(WearDirectSet.acceptActivationProof(node, first, route.generation, 101))
        assertFalse(WearDirectSet.recordActivationProof(node, state))
        assertTrue(WearDirectSet.abortOnPhoneFallback(node, first, route.generation, true))
        assertFalse(WearDirectSet.acceptActivationProof(node, second, route.generation, 101))
        assertFalse(WearDirectSet.enabled(node)!!)
    }

    @Test fun lateAckAndRebootCannotRestartTheAcquisitionClock() {
        val node = "cadence-watch"
        android.provider.Settings.Global.putInt(Applic.app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 7)
        val route = cadenceRoute()
        advanceSeconds(DirectAcquisitionBudget.ACK_MS / 1000L)
        assertFalse(WearDirectSet.acknowledge(node, route))
        assertTrue(WearDirectSet.acquisitionExpired(WearDirectSet.phoneIntent(node)!!))
        assertTrue(WearDirectSet.effectiveAssigned(node)!!.isEmpty())
        assertTrue(WearDirectSet.abortGlobal(node, WearDirectSet.phoneIntent(node)!!.epoch))
        SensorBluetooth.gattcallbacks.clear()
        val next = cadenceRoute()
        assertTrue(WearDirectSet.acknowledge(node, next))
        advanceSeconds(120)
        val saved = WearDirectSet.phoneIntent(node)!!
        assertFalse(WearDirectSet.acquisitionExpired(saved))
        android.provider.Settings.Global.putInt(Applic.app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 8)
        assertTrue(WearDirectSet.acquisitionExpired(WearDirectSet.phoneIntent(node)!!))
        assertFalse(WearDirectSet.acceptActivationProof(node, second, next.generation, 101))
    }

    @Test fun queuedReturnCannotClearAnAlreadyProvedReplacementGeneration() {
        if (Applic.isWearable) return
        val node = "cadence-watch"
        MessageSender.onCompanionEnabledChanged(true)
        // Force actual queued release/return/reconcile ordering, not a fake
        // ownership book. Only this test controls the executor temporarily.
        val executor = SensorOwnershipRuntime::class.java.getDeclaredField("executor").let {
            it.isAccessible = true
            it.get(null) as java.util.concurrent.ScheduledExecutorService
        }
        val entered = java.util.concurrent.CountDownLatch(1)
        val unblock = java.util.concurrent.CountDownLatch(1)
        executor.submit { entered.countDown(); unblock.await(5, java.util.concurrent.TimeUnit.SECONDS) }
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val next: WearDirectSet.Snapshot
        try {
            val old = cadenceRoute()
            assertTrue(WearDirectSet.acknowledge(node, old))
            assertTrue(WearDirectSet.abortGlobal(node, WearDirectSet.phoneIntent(node)!!.epoch))
            SensorBluetooth.gattcallbacks.clear()
            next = cadenceRoute()
            assertTrue(WearDirectSet.acknowledge(node, next))
            for (id in pair) assertTrue(WearDirectSet.acceptActivationProof(node, id, next.generation, 101))
        } finally { unblock.countDown() }
        executor.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(next, WearDirectSet.phoneIntent(node)!!.snapshot)
        assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
        for (id in pair) assertTrue(SensorOwnershipRuntime.hasFreshPeerReadingProof(id, node))
    }

    @Test fun unknownAndUnsupportedCadencesUseBoundedConservativeDefault() {
        assertEquals(180_000L, DirectAcquisitionBudget.laneMs(1))
        assertEquals(240_000L, DirectAcquisitionBudget.laneMs(3))
        assertEquals(360_000L, DirectAcquisitionBudget.laneMs(5))
        for (invalid in listOf(0, -1, 15, Int.MAX_VALUE)) assertEquals(360_000L, DirectAcquisitionBudget.laneMs(invalid))
    }

    @Test fun newCapabilityIsNotAssumedForOldOrUnknownPeers() {
        WearProtocol.resetForTest()
        assertNull(WearProtocol.directSetCapability("watch"))
        WearProtocol.onPeerVersionReport("v:${WearProtocol.VERSION}\n${WearRouteProtocol.CAPABILITY}".toByteArray(), "watch")
        assertEquals(false, WearProtocol.directSetCapability("watch"))
        WearProtocol.onPeerVersionReport("v:${WearProtocol.VERSION}\ndirect-route-set-1".toByteArray(), "watch")
        assertEquals(false, WearProtocol.directSetCapability("watch")) // unbound global-proof draft
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), "watch")
        assertEquals(true, WearProtocol.directSetCapability("watch"))
        WearProtocol.resetForTest()
    }
}
