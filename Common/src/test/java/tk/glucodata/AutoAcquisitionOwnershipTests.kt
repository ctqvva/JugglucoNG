package tk.glucodata

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.ComponentName
import android.content.pm.PackageManager
import java.time.Duration
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

/** Exercise the real ownership announcement/receive/reconcile paths, not a second policy simulator. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [NativeHistoryNames::class, AutoAcquisitionOwnershipTests.CompanionOn::class])
class AutoAcquisitionOwnershipTests {
    @Implements(value = GoogleServices::class, callThroughByDefault = true)
    class CompanionOn {
        companion object { @JvmStatic @Implementation fun isPlayServicesAvailable(context: Context?) = true }
    }

    private var oldHolder: SensorBluetooth? = null
    private val source get() = "coupled-peer-$suffix"
    @get:Rule val testName = TestName()
    // Robolectric can reuse singleton state; keep each test's physical sensor identity distinct.
    private val suffix get() = testName.methodName.hashCode().toUInt().toString(16)
    private val lane get() = "SIBI:AUTO$suffix"
    private val sibling get() = "ICAN:AUTO$suffix"

    private class Driver(serial: String, private val cadence: Int = 1) : SuperGattCallback(serial, 0L, 0) {
        var starts = 0
        var disconnects = 0
        var beforeContactProof: (() -> Unit)? = null
        override fun getReadingIntervalMinutes() = cadence
        override fun connectsPerReading(): Boolean { beforeContactProof?.invoke(); return false }
        override fun connectDevice(delay: Long): Boolean { starts++; return true }
        override fun reconnect(now: Long): Boolean { starts++; return true }
        override fun disconnect() {
            disconnects++
            val gatt = mBluetoothGatt
            if (gatt != null) onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
            mBluetoothGatt = null
        }
        fun connected() {
            val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
            mBluetoothGatt = gatt
            onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        }
        fun accepted(sample: Long) = markLocalReadingAccepted(sample)
    }

    private val executor: ScheduledExecutorService get() = SensorOwnershipRuntime::class.java
        .getDeclaredField("executor").apply { isAccessible = true }.get(SensorOwnershipRuntime) as ScheduledExecutorService
    private fun reconcile() = SensorOwnershipRuntime::class.java.getDeclaredMethod("reconcile")
        .apply { isAccessible = true }.invoke(SensorOwnershipRuntime)
    private fun announce() = SensorOwnershipRuntime::class.java.getDeclaredMethod("announce")
        .apply { isAccessible = true }.invoke(SensorOwnershipRuntime)
    private fun report(serial: String, owns: Boolean, sample: Long, node: String = source, common: Boolean = false) {
        val bytes = serial.toByteArray()
        val payload = ByteBuffer.allocate(11 + bytes.size + if (common) 1 else 0).put(1).put(if (owns) 1 else 0)
            .put(bytes.size.toByte()).put(bytes).putLong(sample).apply { if (common) put(0x43.toByte()) }.array()
        SensorOwnershipRuntime.onPeerReport(payload, node)
    }
    private fun lastAnnounced(serial: String): Pair<Boolean, Boolean>? {
        @Suppress("UNCHECKED_CAST")
        val announcements = SensorOwnershipRuntime::class.java.getDeclaredField("lastAnnounced")
            .apply { isAccessible = true }.get(SensorOwnershipRuntime) as Map<String, Pair<Boolean, Boolean>>
        return announcements.entries.singleOrNull { SensorIdentity.matches(it.key, serial) }?.value
    }
    private fun add(serial: String, cadence: Int = 1) = Driver(serial, cadence).also {
        SensorBluetooth.gattcallbacks.add(it)
    }
    private fun park(action: () -> Unit) {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        executor.submit { entered.countDown(); unblock.await(10, TimeUnit.SECONDS) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        try { action() } finally { unblock.countDown() }
    }
    private fun idle() { executor.submit {}.get(5, TimeUnit.SECONDS) }

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        for (name in listOf("wear_direct_set", "wear_direct_setup", "wear_routing_request", "wear_auto_return", "tk.glucodata_preferences"))
            Applic.app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        SensorBluetooth.gattcallbacks.clear()
        oldHolder = SensorBluetooth.blueone
        SensorBluetooth.blueone = SensorBluetooth().apply { bluetoothStarted = true }
        SensorIdentity.invalidateCaches()
        // Mirror delivered setting; avoid starting a real watch radio in a JVM test.
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
            .edit().putBoolean(AutoSensorSwitch.PREF_KEY, true).commit()
        WearProtocol.resetForTest()
        if (!Applic.isWearable) {
            Applic.app.packageManager.setComponentEnabledSetting(ComponentName(Applic.app, "tk.glucodata.MessageReceiver"),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            MessageSender.onCompanionEnabledChanged(true)
        }
        idle()
    }

    @After fun finish() {
        idle()
        park {
            val forget = SensorOwnershipRuntime::class.java.getDeclaredMethod("forgetPeerReport", String::class.java)
                .apply { isAccessible = true }
            val releases = SensorOwnershipRuntime::class.java.getDeclaredField("releaseState")
                .apply { isAccessible = true }.get(SensorOwnershipRuntime) as SensorOwnershipReleaseState
            for (id in listOf(lane, sibling)) {
                forget.invoke(SensorOwnershipRuntime, id)
                releases.resume(id)
            }
            SensorBluetooth.gattcallbacks.clear()
            SensorBluetooth.blueone = oldHolder
            SensorIdentity.invalidateCaches()
        }
    }

    private fun capable(node: String = source) {
        WearProtocol.onPeerVersionReport("v:1\nauto-reading-lease-1".toByteArray(), node)
    }

    private fun advance(seconds: Long) = ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds))

    private fun commonCapable(node: String = source) {
        WearProtocol.onPeerVersionReport("v:1\nauto-reading-lease-1\nownership-lease-1".toByteArray(), node)
    }

    private fun directRoute(serial: String, baseline: Long): WearDirectSet.Snapshot =
        directRoute(setOf(serial), baseline)

    private fun directRoute(serials: Set<String>, baseline: Long): WearDirectSet.Snapshot {
        val intent = WearDirectSet.begin(source, true)!!
        val prepared = serials.map { serial ->
            WearDirectSetup.begin(source, serial, intent.epoch)!!.also {
                assertTrue(WearDirectSetup.acceptReceipt(source, WearDirectSetup.Receipt(it.ticket, true)))
                WearDirectSetup.finish(it)
            }
        }
        val lanes = prepared.mapTo(HashSet()) { it.ticket.sensor }
        val route = WearDirectSet.commitPreparedAll(source, intent.epoch, prepared,
            lanes.associateWith { baseline }) { lanes }!!
        assertTrue(WearDirectSet.acknowledge(source, route))
        return route
    }

    private fun markedTail(serial: String, sampleMs: Long, node: String = source) {
        val frame = WearSync2.encodeChunk(
            serial, longArrayOf(sampleMs / 1000L, 1000L, 0L), 0, 1, true,
            0L, false, false, null, null, watchLiveEnd = true,
        )
        WearSync2.handleChunkNow(frame, readsLocallyOverride = true, nodeId = node)
    }

    @Test fun acquiredDirectUsesSameAdvancingCadenceLeaseWithoutRevokingRequest() {
        if (Applic.isWearable) return
        park {
            commonCapable()
            AutoSensorSwitch.setEnabled(false)
            val cb = add(lane, 1)
            val sample = System.currentTimeMillis() / 1000L * 1000L - 60_000L
            val route = directRoute(lane, sample - 60_000L)
            val id = route.lanes.keys.single()
            assertTrue(WearDirectSet.acceptActivationProof(source, id, route.generation, sample))
            assertTrue(WearDirectSet.recordActivationProof(source, WearDirectSet.phoneIntent(source)!!))
            reconcile()
            assertTrue(cb.pauseRequested())
            advance(121)
            report(lane, true, sample)
            reconcile()
            assertFalse("an acquired Direct lane must expire on the same cadence as Auto", cb.pauseRequested())
            assertEquals("fallback must not revoke the acknowledged Direct preference", route, WearDirectSet.phoneIntent(source)!!.snapshot)
            assertTrue(WearDirectSet.acquisitionCompleted(source, route))
            report(lane, true, sample)
            reconcile()
            assertFalse("old same-sample positive cannot re-stand-down an acquired fallback", cb.pauseRequested())
            markedTail(lane, sample + 60_000L)
            reconcile()
            assertTrue("new accepted source proof can restore this acquired route", cb.pauseRequested())
            assertEquals(route, WearDirectSet.phoneIntent(source)!!.snapshot)
        }
    }

    @Test fun acquiredDirectKeepsCadenceEvidenceThroughDiscoveryAndExplicitDowngrade() {
        if (Applic.isWearable) return
        park {
            commonCapable()
            AutoSensorSwitch.setEnabled(false)
            val cb = add(lane, 1)
            val sample = System.currentTimeMillis() / 1000L * 1000L - 60_000L
            val route = directRoute(lane, sample - 60_000L)
            assertTrue(WearDirectSet.acceptActivationProof(source, route.lanes.keys.single(), route.generation, sample))
            assertTrue(WearDirectSet.recordActivationProof(source, WearDirectSet.phoneIntent(source)!!))
            reconcile()
            assertTrue(cb.pauseRequested())
            // Discovery loses the selected watch; with Auto off, the route
            // is still desired and only its actual reading lease may expire.
            SensorOwnershipRuntime.onOwnershipPeersChanged(setOf(source), emptySet())
            assertNull(WearProtocol.ownershipLeaseCapability(source))
            advance(121)
            reconcile()
            assertFalse("unknown capability cannot retroactively lengthen the established cadence lease", cb.pauseRequested())
            assertEquals(route, WearDirectSet.phoneIntent(source)!!.snapshot)
            SensorOwnershipRuntime.onOwnershipPeersChanged(emptySet(), setOf(source))
            report(lane, true, sample)
            reconcile()
            assertFalse("same old status cannot renew a common lease during rediscovery", cb.pauseRequested())
            markedTail(lane, sample + 60_000L)
            reconcile()
            assertTrue("actual advancing source proof remains usable during negotiation", cb.pauseRequested())
            advance(121)
            reconcile()
            assertFalse(cb.pauseRequested())
            report(lane, true, sample + 60_000L)
            WearProtocol.onPeerVersionReport("v:1\n${WearDirectSet.CAPABILITY}".toByteArray(), source)
            reconcile()
            assertFalse("an older handshake cannot reinterpret a cached report as new legacy contact", cb.pauseRequested())
            report(lane, true, sample + 60_000L)
            reconcile()
            assertTrue("fresh post-handshake status restores the genuinely old peer's contract", cb.pauseRequested())
            advance(121)
            report(lane, true, sample + 60_000L)
            reconcile()
            assertTrue(cb.pauseRequested())
            assertEquals(route, WearDirectSet.phoneIntent(source)!!.snapshot)
        }
    }

    @Test fun delayedFirstProofKeepsNegotiatedCadenceAfterDiscoveryWithoutPriorEntry() {
        if (Applic.isWearable) return
        park {
            commonCapable()
            AutoSensorSwitch.setEnabled(false)
            val cb = add(lane, 1)
            val sample = System.currentTimeMillis() / 1000L * 1000L - 60_000L
            val route = directRoute(lane, sample - 60_000L)
            // Setup/ACK succeeded on a known capable peer, but no ordinary
            // receipt or first proof has arrived when discovery loses it.
            assertFalse(SensorOwnershipRuntime.confirmedDirectGeneration(source, lane, route.generation))
            assertEquals(0L, SensorOwnershipRuntime.peerReadingProofSample(lane, source))
            SensorOwnershipRuntime.onOwnershipPeersChanged(setOf(source), emptySet())
            assertNull(WearProtocol.ownershipLeaseCapability(source))
            advance(10)
            val id = route.lanes.keys.single()
            assertTrue(WearDirectSet.acceptActivationProof(source, id, route.generation, sample))
            assertEquals(sample, WearDirectSet.phoneIntent(source)!!.provedSamples[id])
            assertTrue(WearDirectSet.recordActivationProof(source, WearDirectSet.phoneIntent(source)!!))
            reconcile()
            assertTrue(cb.pauseRequested())
            advance(121)
            reconcile()
            assertFalse("a source's first delayed proof must not inherit the 31-minute legacy heartbeat lease", cb.pauseRequested())
            assertEquals(route, WearDirectSet.phoneIntent(source)!!.snapshot)
            assertTrue(WearDirectSet.acquisitionCompleted(source, route))
        }
    }

    @Test fun commonStatusMarkerDeterminesFirstProofInterpretationBeforeHandshake() {
        if (Applic.isWearable) return
        park {
            AutoSensorSwitch.setEnabled(false)
            val cb = add(lane, 1)
            val sample = System.currentTimeMillis() / 1000L * 1000L - 60_000L
            val route = directRoute(lane, sample - 60_000L)
            assertNull(WearProtocol.ownershipLeaseCapability(source))
            report(lane, false, sample, common = true)
            assertFalse(SensorOwnershipRuntime.confirmedDirectGeneration(source, lane, route.generation))
            assertFalse(SensorOwnershipRuntime.hasFreshPeerReadingProof(lane, source))
            val id = route.lanes.keys.single()
            assertTrue(WearDirectSet.acceptActivationProof(source, id, route.generation, sample))
            assertEquals(sample, WearDirectSet.phoneIntent(source)!!.provedSamples[id])
            assertTrue(SensorOwnershipRuntime.confirmedDirectGeneration(source, lane, route.generation))
            assertFalse("tagged acquisition fact cannot revive a marked negative during negotiation", SensorOwnershipRuntime.hasFreshPeerReadingProof(lane, source))
            assertTrue(WearDirectSet.recordActivationProof(source, WearDirectSet.phoneIntent(source)!!))
            reconcile()
            assertFalse(cb.pauseRequested())
            markedTail(lane, sample + 60_000L)
            reconcile()
            assertTrue("marker established common evidence, not route authority", cb.pauseRequested())
            assertEquals(route, WearDirectSet.phoneIntent(source)!!.snapshot)
        }
    }

    @Test fun sameRealMarkedTailRenewsAnAcquiredDirectLease() {
        if (Applic.isWearable) return
        park {
            commonCapable()
            AutoSensorSwitch.setEnabled(false)
            val cb = add(lane, 1)
            val sample = System.currentTimeMillis() / 1000L * 1000L - 120_000L
            val route = directRoute(lane, sample - 60_000L)
            assertTrue(WearDirectSet.acceptActivationProof(source, route.lanes.keys.single(), route.generation, sample))
            assertTrue(WearDirectSet.recordActivationProof(source, WearDirectSet.phoneIntent(source)!!))
            reconcile()
            assertTrue(cb.pauseRequested())
            advance(60)
            markedTail(lane, sample + 60_000L)
            assertEquals("the Direct owner uses the same accepted marked proof", sample + 60_000L,
                SensorOwnershipRuntime.peerReadingProofSample(lane, source))
            advance(61)
            reconcile()
            assertTrue(cb.pauseRequested())
            markedTail(lane, sample + 60_000L)
            advance(61)
            reconcile()
            assertFalse("duplicate final tail must not keep an acquired Direct lane paused", cb.pauseRequested())
            assertEquals(route, WearDirectSet.phoneIntent(source)!!.snapshot)
        }
    }

    @Test fun markedReceiptCannotAuthorizeAnExplicitDirectGenerationAndSameProofCanBind() {
        if (Applic.isWearable) return
        park {
            commonCapable(); commonCapable("another-peer")
            AutoSensorSwitch.setEnabled(false)
            val cb = add(lane, 1)
            val sample = System.currentTimeMillis() / 1000L * 1000L
            val route = directRoute(lane, sample - 60_000L)
            markedTail(lane, sample, "another-peer")
            markedTail(lane, sample)
            assertFalse(SensorOwnershipRuntime.confirmedDirectGeneration(source, lane, route.generation))
            assertFalse(WearDirectSet.recordActivationProof(source, WearDirectSet.phoneIntent(source)!!))
            // The very same accepted sample can arrive first via the data lane
            // and then via its exact generation proof, without a second lease.
            advance(60)
            assertTrue(WearDirectSet.acceptActivationProof(source, route.lanes.keys.single(), route.generation, sample))
            assertTrue(SensorOwnershipRuntime.confirmedDirectGeneration(source, lane, route.generation))
            assertTrue(WearDirectSet.recordActivationProof(source, WearDirectSet.phoneIntent(source)!!))
            reconcile()
            assertTrue(cb.pauseRequested())
            advance(61)
            reconcile()
            assertFalse("binding an already observed generation receipt cannot renew its lease", cb.pauseRequested())
            assertEquals(route, WearDirectSet.phoneIntent(source)!!.snapshot)
        }
    }

    @Test fun duplicatePositiveCannotRenewAStaleDirectLeaseOrRevokePreference() {
        if (Applic.isWearable) return
        park {
            commonCapable()
            AutoSensorSwitch.setEnabled(false)
            val cb = add(lane, 1)
            val sample = System.currentTimeMillis()
            val route = directRoute(lane, sample - 60_000L)
            assertTrue(WearDirectSet.acceptActivationProof(source, route.lanes.keys.single(), route.generation, sample))
            assertTrue(WearDirectSet.recordActivationProof(source, WearDirectSet.phoneIntent(source)!!))
            reconcile()
            assertTrue(cb.pauseRequested())
            report(lane, false, sample)
            advance(16)
            report(lane, true, sample)
            // An ordinary common-capability negative means current receipt
            // unavailable, not a generation-scoped Return of the assignment.
            assertFalse(SensorOwnershipRuntime.confirmedDirectStandDown(source, lane, route.generation))
            reconcile()
            assertFalse(cb.pauseRequested())
            assertEquals(route, WearDirectSet.phoneIntent(source)!!.snapshot)
            assertTrue(WearDirectSet.acquisitionCompleted(source, route))
        }
    }

    @Test fun authenticatedFirstProofSurvivesEarlierNegativeWithoutRevivingCurrentLease() {
        if (Applic.isWearable) return
        park {
            commonCapable()
            AutoSensorSwitch.setEnabled(false)
            val cb = add(lane, 1)
            val sample = System.currentTimeMillis() / 1000L * 1000L - 60_000L
            val route = directRoute(lane, sample - 60_000L)
            // The independently transported status reports that the exact
            // accepted sample's source is currently unavailable. The tagged
            // accepted proof is still a valid acquisition fact for this route.
            report(lane, false, sample)
            assertFalse(SensorOwnershipRuntime.hasFreshPeerReadingProof(lane, source))
            val canonical = route.lanes.keys.single()
            assertTrue("tagged timely acceptance cannot be vetoed by the raw negative watermark",
                WearDirectSet.acceptActivationProof(source, canonical, route.generation, sample))
            assertEquals(sample, WearDirectSet.phoneIntent(source)!!.provedSamples[canonical])
            assertTrue(SensorOwnershipRuntime.confirmedDirectGeneration(source, lane, route.generation))
            assertFalse("historical acquisition cannot manufacture current ownership", SensorOwnershipRuntime.hasFreshPeerReadingProof(lane, source))
            assertTrue(WearDirectSet.recordActivationProof(source, WearDirectSet.phoneIntent(source)!!))
            reconcile()
            assertFalse(cb.pauseRequested())
            assertEquals(route, WearDirectSet.phoneIntent(source)!!.snapshot)
            markedTail(lane, sample + 60_000L)
            reconcile()
            assertTrue("a genuinely advancing receipt restores ownership", cb.pauseRequested())
        }
    }

    @Test fun authenticatedFirstProofOlderThanNewerMarkedTailDoesNotRegressLease() {
        if (Applic.isWearable) return
        park {
            commonCapable()
            AutoSensorSwitch.setEnabled(false)
            val cb = add(lane, 1)
            val sample = System.currentTimeMillis() / 1000L * 1000L - 60_000L
            val newest = sample + 60_000L
            val route = directRoute(lane, sample - 60_000L)
            markedTail(lane, newest)
            assertFalse(SensorOwnershipRuntime.confirmedDirectGeneration(source, lane, route.generation))
            advance(30)
            val canonical = route.lanes.keys.single()
            assertTrue("older authenticated first proof must bind without replacing newer evidence",
                WearDirectSet.acceptActivationProof(source, canonical, route.generation, sample))
            assertEquals(sample, WearDirectSet.phoneIntent(source)!!.provedSamples[canonical])
            assertEquals(newest, SensorOwnershipRuntime.peerReadingProofSample(lane, source))
            assertTrue(WearDirectSet.recordActivationProof(source, WearDirectSet.phoneIntent(source)!!))
            reconcile()
            assertTrue(cb.pauseRequested())
            advance(91)
            reconcile()
            assertFalse("binding historical fact cannot renew newer live evidence", cb.pauseRequested())
            assertEquals(route, WearDirectSet.phoneIntent(source)!!.snapshot)
        }
    }

    @Test fun provedLaneMayFallbackWhileSiblingStillAcquiringWithoutRestartingInitialBudget() {
        if (Applic.isWearable) return
        park {
            commonCapable()
            AutoSensorSwitch.setEnabled(false)
            val fast = add(lane, 1)
            val slow = add(sibling, 5)
            val sample = System.currentTimeMillis() / 1000L * 1000L - 60_000L
            val route = directRoute(setOf(lane, sibling), sample - 60_000L)
            val fastId = route.lanes.keys.single { SensorIdentity.matches(it, lane) }
            val slowId = route.lanes.keys.single { SensorIdentity.matches(it, sibling) }
            assertTrue(WearDirectSet.acceptActivationProof(source, fastId, route.generation, sample))
            assertFalse(WearDirectSet.recordActivationProof(source, WearDirectSet.phoneIntent(source)!!))
            val initialAck = WearDirectSet.phoneIntent(source)!!.ackElapsed
            val initialRemaining = WearDirectSet.pendingLaneRemaining(source, sibling, route.generation)!!
            reconcile()
            assertTrue(fast.pauseRequested()); assertTrue(slow.pauseRequested())
            report(lane, false, sample)
            advance(16)
            reconcile()
            assertEquals("a proved lane's temporary fallback cannot revoke the acquiring sibling", route, WearDirectSet.phoneIntent(source)!!.snapshot)
            assertFalse(fast.pauseRequested())
            assertTrue(slow.pauseRequested())
            assertEquals(initialAck, WearDirectSet.phoneIntent(source)!!.ackElapsed)
            assertEquals(initialRemaining - 16_000L, WearDirectSet.pendingLaneRemaining(source, sibling, route.generation))
            assertEquals(sample, WearDirectSet.phoneIntent(source)!!.provedSamples[fastId])
            markedTail(lane, sample + 60_000L)
            reconcile()
            assertTrue(fast.pauseRequested())
            assertTrue(WearDirectSet.acceptActivationProof(source, slowId, route.generation, sample + 60_000L))
            assertTrue(WearDirectSet.recordActivationProof(source, WearDirectSet.phoneIntent(source)!!))
        }
    }

    @Test fun unresolvedOwnershipCapabilityCannotRevokeButKnownLegacyKeepsItsOldSemantics() {
        if (Applic.isWearable) return
        park {
            AutoSensorSwitch.setEnabled(false)
            add(lane, 1)
            val sample = System.currentTimeMillis()
            val route = directRoute(lane, sample - 60_000L)
            val id = route.lanes.keys.single()
            assertTrue(WearDirectSet.acceptActivationProof(source, id, route.generation, sample))
            assertTrue(WearDirectSet.recordActivationProof(source, WearDirectSet.phoneIntent(source)!!))
            val book = SensorOwnershipRuntime::class.java.getDeclaredField("peerProofs")
                .apply { isAccessible = true }.get(SensorOwnershipRuntime) as PeerOwnershipBook
            // The JVM wall clock cannot be advanced by ShadowSystemClock.
            // Simulate the recorded local arrival times of actual legacy status
            // after the 15-second confirmation grace.
            val now = System.currentTimeMillis()
            book.note(source, lane, SensorOwnershipPolicy.PeerReport(true, sample, now - 20_000L),
                generation = route.generation)
            book.note(source, lane, SensorOwnershipPolicy.PeerReport(false, sample, now - 16_000L))
            assertFalse("unknown capability must not infer a legacy explicit stand-down",
                SensorOwnershipRuntime.confirmedDirectStandDown(source, lane, route.generation))
            val olderHandshake = "v:1\n${WearDirectSet.CAPABILITY}".toByteArray()
            WearProtocol.onPeerVersionReport(olderHandshake, source)
            assertTrue("explicitly known old global peer retains old negative semantics",
                SensorOwnershipRuntime.confirmedDirectStandDown(source, lane, route.generation))
            // A modern sender can know our capability before our own cache
            // has refreshed. Its v1 ownership extension is availability only,
            // even while our cache explicitly says the previous peer was old.
            val bytes = lane.toByteArray()
            val marked = ByteBuffer.allocate(12 + bytes.size).put(1).put(0)
                .put(bytes.size.toByte()).put(bytes).putLong(sample).put(0x43.toByte()).array()
            assertEquals(Triple(lane, false, sample), SensorOwnershipRuntime.decode(marked))
            SensorOwnershipRuntime.onPeerReport(marked, source)
            assertFalse("a marked current availability word is not a legacy Return",
                SensorOwnershipRuntime.confirmedDirectStandDown(source, lane, route.generation))
            SensorOwnershipRuntime.onOwnershipPeersChanged(setOf(source), emptySet())
            assertFalse("rediscovery must re-negotiate before legacy revocation", SensorOwnershipRuntime.confirmedDirectStandDown(source, lane, route.generation))
            WearProtocol.onPeerVersionReport(olderHandshake, source)
            assertFalse("pre-rediscovery stale negative cannot revoke after a downgrade handshake",
                SensorOwnershipRuntime.confirmedDirectStandDown(source, lane, route.generation))
            book.note(source, lane, SensorOwnershipPolicy.PeerReport(false, sample, now - 16_000L), legacyStatus = true)
            assertTrue("a newly acknowledged old peer's ordinary status keeps the legacy contract",
                SensorOwnershipRuntime.confirmedDirectStandDown(source, lane, route.generation))
            assertTrue(WearDirectSet.abortOnPhoneFallback(source, lane, route.generation, true))
        }
    }

    @Test fun olderPeerStillHasLegacyDirectOwnershipHeartbeat() {
        if (Applic.isWearable) return
        park {
            capable() // previous capability only: no common ownership lease
            AutoSensorSwitch.setEnabled(false)
            val cb = add(lane)
            val sample = System.currentTimeMillis()
            val route = directRoute(lane, sample - 60_000L)
            assertTrue(WearDirectSet.acceptActivationProof(source, route.lanes.keys.single(), route.generation, sample))
            assertTrue(WearDirectSet.recordActivationProof(source, WearDirectSet.phoneIntent(source)!!))
            reconcile()
            assertTrue(cb.pauseRequested())
            advance(121)
            report(lane, true, sample)
            reconcile()
            assertTrue("old peer has no common cadence-proof wire contract", cb.pauseRequested())
            assertEquals(route, WearDirectSet.phoneIntent(source)!!.snapshot)
        }
    }

    private fun localReceipt(serial: String): SensorOwnershipRuntime.LocalReadingReceipt? {
        @Suppress("UNCHECKED_CAST")
        val receipts = SensorOwnershipRuntime::class.java.getDeclaredField("localReadingSeenAt")
            .apply { isAccessible = true }.get(SensorOwnershipRuntime) as Map<String, SensorOwnershipRuntime.LocalReadingReceipt>
        return receipts.entries.singleOrNull { SensorIdentity.matches(it.key, serial) }?.value
    }

    @Test fun duplicateAndOlderAcceptedCallbackCannotRenewArrivalOrReplaceProof() {
        park {
            val cb = add(lane)
            cb.connected()
            val sample = System.currentTimeMillis() - 1_000L
            cb.accepted(sample)
            val original = checkNotNull(localReceipt(lane))
            advance(60)
            cb.accepted(sample)
            assertEquals("a repeated measurement does not renew the ownership lease", original, localReceipt(lane))
            cb.accepted(sample - 60_000L)
            assertEquals("an older packet cannot replace the accepted sample", original, localReceipt(lane))
            assertTrue(SensorOwnershipRuntime.canRetryLocalReadingProof(lane, sample))
            assertFalse(SensorOwnershipRuntime.canRetryLocalReadingProof(lane, sample - 60_000L))
            cb.accepted(sample + 1_000L)
            val next = checkNotNull(localReceipt(lane))
            assertEquals(sample + 1_000L, next.sampleTimeMs)
            assertTrue(next.arrivalElapsedMs > original.arrivalElapsedMs)
            assertFalse(SensorOwnershipRuntime.canRetryLocalReadingProof(lane, sample))
        }
    }

    @Test fun impossibleAcceptedCallbackTimestampCannotClaimFreshReading() {
        park {
            val cb = add(lane)
            cb.connected()
            val now = System.currentTimeMillis()
            for (bad in listOf(0L, -1L, now + 60_000L, now - 21 * 60_000L)) {
                cb.accepted(bad)
                assertNull("invalid sample must never become positive receipt", localReceipt(lane))
                assertFalse(SensorOwnershipRuntime.hasFreshLocalReadingProof(lane))
            }
            // Existing small source clock lead must still be allowed.
            cb.accepted(now + 5_000L)
            assertEquals(now + 5_000L, SensorOwnershipRuntime.freshLocalReadingSample(lane))
        }
    }

    @Test fun releaseAndResumeNeedAdvancingSampleNotQueuedDuplicate() {
        park {
            val cb = add(lane)
            cb.connected()
            val sample = System.currentTimeMillis()
            cb.accepted(sample)
            assertNotNull(localReceipt(lane))
            val release = SensorOwnershipRuntime::class.java.getDeclaredMethod("release", String::class.java)
                .apply { isAccessible = true }
            val resume = SensorOwnershipRuntime::class.java.getDeclaredMethod("resume", String::class.java, String::class.java)
                .apply { isAccessible = true }
            release.invoke(SensorOwnershipRuntime, lane)
            cb.accepted(sample + 1L)
            assertNull(localReceipt(lane))
            resume.invoke(SensorOwnershipRuntime, lane, "test return")
            cb.connected()
            cb.accepted(sample)
            assertNull("a re-delivered old sample cannot reacquire the lane", localReceipt(lane))
            cb.accepted(sample + 2L)
            assertEquals(sample + 2L, SensorOwnershipRuntime.freshLocalReadingSample(lane))
        }
    }

    @Test fun concurrentReleaseAndAcceptedCallbackNeverLeaveReceiptOnReleasedLane() {
        park {
            val cb = add(lane)
            val release = SensorOwnershipRuntime::class.java.getDeclaredMethod("release", String::class.java)
                .apply { isAccessible = true }
            val resume = SensorOwnershipRuntime::class.java.getDeclaredMethod("resume", String::class.java, String::class.java)
                .apply { isAccessible = true }
            val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
            try {
                val base = System.currentTimeMillis()
                repeat(40) { i ->
                    resume.invoke(SensorOwnershipRuntime, lane, "test return")
                    cb.connected()
                    val entry = java.util.concurrent.CyclicBarrier(2)
                    val note = workers.submit { entry.await(5, TimeUnit.SECONDS); cb.accepted(base + i) }
                    val yield = workers.submit { entry.await(5, TimeUnit.SECONDS); release.invoke(SensorOwnershipRuntime, lane) }
                    note.get(10, TimeUnit.SECONDS); yield.get(10, TimeUnit.SECONDS)
                    assertTrue(SensorOwnershipRuntime.hasStoodDown(lane))
                    assertNull("released lane cannot retain a racing receipt", localReceipt(lane))
                }
            } finally { workers.shutdownNow() }
        }
    }

    @Test fun announceCannotReuseReceiptCapturedBeforeReleaseAndResume() {
        park {
            val cb = add(lane)
            cb.connected()
            cb.accepted(System.currentTimeMillis())
            announce()
            assertEquals(true to true, lastAnnounced(lane))
            val release = SensorOwnershipRuntime::class.java.getDeclaredMethod("release", String::class.java)
                .apply { isAccessible = true }
            val resume = SensorOwnershipRuntime::class.java.getDeclaredMethod("resume", String::class.java, String::class.java)
                .apply { isAccessible = true }
            // Trigger a real release/resume precisely inside announce's contact
            // query, after its former early receipt read. The new GATT is not
            // yet proven by an accepted measurement.
            cb.beforeContactProof = {
                cb.beforeContactProof = null
                release.invoke(SensorOwnershipRuntime, lane)
                resume.invoke(SensorOwnershipRuntime, lane, "test return during announce")
                cb.connected()
            }
            announce()
            assertNull(localReceipt(lane))
            assertEquals("no stale positive receipt may survive the transition", false to false, lastAnnounced(lane))
        }
    }

    @Test fun noAdvancingReportExpiresOnlyEachDeclaredCadenceWhilePeerRemainsReachable() {
        park {
            capable()
            val one = add(lane, 1)
            val three = add(sibling, 3)
            val sample = System.currentTimeMillis()
            report(lane, true, sample); report(sibling, true, sample)
            reconcile()
            assertTrue(one.pauseRequested()); assertTrue(three.pauseRequested())
            @Suppress("UNCHECKED_CAST")
            val deadlines = SensorOwnershipRuntime::class.java.getDeclaredField("scheduledReconcileDeadlines")
                .apply { isAccessible = true }.get(SensorOwnershipRuntime) as Map<String, Long>
            val threeKey = "lease:" + sibling.lowercase()
            val threeDeadline = deadlines[threeKey]
            assertEquals(android.os.SystemClock.elapsedRealtime() + 240_000L, threeDeadline)
            // Advertised peer still reachable but no actual later reading. A
            // repeated old ownership heartbeat must not extend either lease.
            advance(121)
            report(lane, true, sample); report(sibling, true, sample)
            reconcile()
            assertFalse("one-minute peer proof cannot hide a missing reading for 11 minutes", one.pauseRequested())
            assertTrue("three-minute sensor's next reading is not even due yet", three.pauseRequested())
            assertEquals("duplicate status cannot reschedule the advancing deadline", threeDeadline, deadlines[threeKey])
            advance(120); reconcile()
            assertFalse("three-minute lane must eventually be released too", three.pauseRequested())
        }
    }

    @Test fun markedAdvancingTailRenewsLeaseButReplayAndOrdinaryHistoryDoNot() {
        park {
            capable()
            // Intentionally use the real decoder and its local-owner guard; a
            // transport ownership proof does not authorize rewriting local rows.
            val cb = add(lane, 1)
            // Advance monotonic lease time independently of wall clock.
            // Every wire sample below remains inside real receiver freshness.
            val sample = System.currentTimeMillis() / 1000L * 1000L - 120_000L
            report(lane, true, sample); reconcile()
            assertTrue(cb.pauseRequested())
            advance(60)
            fun tail(timeMs: Long, marked: Boolean, final: Boolean = true): ByteArray = WearSync2.encodeChunk(
                serial = lane, triples = longArrayOf(timeMs / 1000L, 1000L, 0L), offset = 0, count = 1,
                final = final, libre3Grid = 0L, includeSealedTrailer = false, freezeEnabled = false,
                sealedMgdl10 = null, sealedViewModes = null, watchLiveEnd = marked,
            )
            val newest = sample + 60_000L
            WearSync2.handleChunkNow(tail(newest, true), readsLocallyOverride = true, nodeId = source)
            advance(61); reconcile()
            assertTrue("actual fresh final marked source sample must renew peer lease", cb.pauseRequested())
            // Same sample retransmitted and an unannotated newer history row.
            WearSync2.handleChunkNow(tail(newest, true), readsLocallyOverride = true, nodeId = source)
            WearSync2.handleChunkNow(tail(sample + 120_000L, false), readsLocallyOverride = true, nodeId = source)
            WearSync2.handleChunkNow(tail(sample + 120_000L, true, final = false), readsLocallyOverride = true, nodeId = source)
            advance(61); reconcile()
            assertFalse("history or replay cannot renew the current source lease", cb.pauseRequested())
        }
    }

    @Test fun secondPeerNegativeCannotEraseFirstPeersSourceProofAndLegacyKeepsOldTimeout() {
        park {
            capable(); capable("another-peer")
            val cb = add(lane)
            val legacy = add(sibling)
            val sample = System.currentTimeMillis()
            report(lane, true, sample)
            report(lane, false, 0, "another-peer")
            report(sibling, true, sample, "legacy-peer")
            advance(16); reconcile()
            assertTrue("unrelated peer must not overwrite live source", cb.pauseRequested())
            assertTrue(legacy.pauseRequested())
            advance(110); reconcile()
            assertFalse(cb.pauseRequested())
            assertTrue("old peer's sparse ownership heartbeat cannot be treated as per-reading proof", legacy.pauseRequested())
        }
    }

    @Test fun olderDuplicatePositiveCannotUndoExplicitSourceStandDown() {
        park {
            capable()
            val cb = add(lane)
            val sample = System.currentTimeMillis()
            report(lane, true, sample); reconcile()
            assertTrue(cb.pauseRequested())
            report(lane, false, sample)
            advance(16); reconcile()
            assertFalse(cb.pauseRequested())
            report(lane, true, sample); reconcile()
            assertFalse("old same-sample positive must not reclaim released lane", cb.pauseRequested())
        }
    }

    @Test fun manualReturnCannotForgetHighWaterAndTrustDelayedSameWatchSample() {
        if (Applic.isWearable) return
        lateinit var cb: Driver
        val sample = System.currentTimeMillis() / 1000L * 1000L
        park {
            capable()
            cb = add(lane)
            report(lane, true, sample)
            reconcile()
            assertTrue(cb.pauseRequested())
        }
        // Real phone-side Return entrypoint: explicitly reclaim the lane, with
        // Auto still armed for when the bounded preference has elapsed.
        SensorOwnershipRuntime.requestPhoneOwnership(lane, preferTemporarily = true)
        idle()
        assertFalse(cb.pauseRequested())
        park {
            report(lane, false, 0)
            report(lane, true, sample)
            reconcile()
            assertFalse("manual phone preference is still active", cb.pauseRequested())
            @Suppress("UNCHECKED_CAST")
            val windows = SensorOwnershipRuntime::class.java.getDeclaredField("phoneReturnUntil")
                .apply { isAccessible = true }.get(SensorOwnershipRuntime) as MutableMap<String, Long>
            val id = lane.lowercase()
            assertTrue(requireNotNull(windows[id]) > System.currentTimeMillis())
            // The JVM wall clock is not controlled by ShadowSystemClock.
            // Expire the actual created window rather than skipping Return.
            windows[id] = System.currentTimeMillis() - 1L
            reconcile()
            assertFalse("pre-Return sample cannot establish a second lease", cb.pauseRequested())
            // The same peer can resume Auto with a genuinely advancing sample
            // after its restart/reacquisition; a different lane is independent.
            report(lane, true, sample + 1000L)
            reconcile()
            assertTrue(cb.pauseRequested())
            val other = add(sibling)
            report(sibling, true, sample - 1000L)
            reconcile()
            assertTrue(other.pauseRequested())
        }
    }

    @Test fun previouslyProvenLaneCanRecoverWhenPeerOnlyClaimsGattContact() {
        park {
            val cb = add(lane)
            val now = System.currentTimeMillis()
            report(lane, true, now - 60_000L)
            reconcile()
            assertTrue("actual peer sample should release standby", SensorOwnershipRuntime.hasStoodDown(lane))
            assertTrue(cb.pauseRequested())
            // Same remote lane reconnected/restarted, but still has no new accepted sample.
            report(lane, true, 0L)
            reconcile()
            assertFalse("provisional GATT-only peer monopolized an established lane", SensorOwnershipRuntime.hasStoodDown(lane))
            assertFalse(cb.pauseRequested())
            assertTrue(cb.starts > 0)
            cb.connected()
            cb.accepted(now)
            announce()
            assertEquals(true to true, lastAnnounced(lane))
        }
    }

    @Test fun acceptedRemoteSampleStillWinsAgainstIdleLocalCollector() {
        park {
            val cb = add(lane)
            report(lane, true, System.currentTimeMillis() - 3_000L)
            reconcile()
            assertTrue(SensorOwnershipRuntime.hasStoodDown(lane))
            assertTrue(cb.pauseRequested())
        }
    }

    @Test fun establishedLocalGattContactDoesNotAdvertiseAcquiredWithoutReceipt() {
        park {
            val cb = add(lane)
            // Observe an already-streaming sensor on the peer, then acquire its BLE link.
            report(lane, true, System.currentTimeMillis() - 60_000L)
            cb.connected()
            // The local contact itself is a legitimate lower-layer fact; no receipt accepted yet.
            assertTrue(SensorOwnershipRuntime.readsLocally(lane))
            assertNull(SensorOwnershipRuntime.freshLocalReadingSample(lane))
            announce()
            assertEquals("a bare transport contact must not be announced acquired for Auto", false to false, lastAnnounced(lane))
            cb.accepted(System.currentTimeMillis())
            announce()
            assertEquals(true to true, lastAnnounced(lane))
        }
    }

    @Test fun unstartedWarmupKeepsExistingProvisionalContactSemantics() {
        park {
            val cb = add(lane)
            cb.connected()
            assertTrue(SensorOwnershipRuntime.readsLocally(lane))
            assertNull(SensorOwnershipRuntime.freshLocalReadingSample(lane))
            announce()
            assertEquals(true to false, lastAnnounced(lane))
        }
    }

    @Test fun disablingAutoImmediatelyReturnsItsOwnLanesButPreservesUserPause() {
        if (Applic.isWearable) return
        lateinit var normal: Driver
        lateinit var userPaused: Driver
        park {
            normal = add(lane)
            userPaused = add(sibling, 3)
            userPaused.setPause(true)
            report(lane, true, System.currentTimeMillis() - 1_000L)
            report(sibling, true, System.currentTimeMillis() - 1_000L)
            reconcile()
            assertTrue(SensorOwnershipRuntime.hasStoodDown(lane))
            assertTrue(normal.pauseRequested())
            assertTrue(userPaused.pauseRequested())
            // Real public settings entrypoint. Peer need not receive a toggle/stand-down.
            AutoSensorSwitch.setEnabled(false)
        }
        // No explicit reconcile: the switch must make the owning runtime act now.
        idle()
        assertFalse("stale automatic claim keeps normal phone lane paused after Auto off", SensorOwnershipRuntime.hasStoodDown(lane))
        assertFalse(normal.pauseRequested())
        assertTrue(normal.starts > 0)
        assertTrue("Auto must not undo the user's manual pause", userPaused.pauseRequested())
        assertEquals(0, userPaused.starts)
        park {
            AutoSensorSwitch.setEnabled(true)
            report(sibling, true, System.currentTimeMillis() - 1_000L)
            reconcile()
            assertFalse("an external pause is not owned by Auto", SensorOwnershipRuntime.hasStoodDown(sibling))
            report(sibling, true, 0L)
            reconcile()
            assertTrue(userPaused.pauseRequested())
            assertEquals(0, userPaused.starts)
        }
    }

    @Test fun autoOffDoesNotRevokeAcknowledgedDirectSet() {
        if (Applic.isWearable) return
        lateinit var route: WearDirectSet.Snapshot
        lateinit var cb: Driver
        park {
            cb = add(lane)
            val intent = WearDirectSet.begin(source, true)!!
            val prepared = WearDirectSetup.begin(source, lane, intent.epoch)!!
            assertTrue(WearDirectSetup.acceptReceipt(source, WearDirectSetup.Receipt(prepared.ticket, true)))
            WearDirectSetup.finish(prepared)
            val canonical = prepared.ticket.sensor
            route = WearDirectSet.commitPreparedAll(source, intent.epoch, listOf(prepared)) { setOf(canonical) }!!
            assertTrue(WearDirectSet.acknowledge(source, route))
            val sample = System.currentTimeMillis()
            assertTrue(WearDirectSet.acceptActivationProof(source, canonical, route.generation, sample))
            assertTrue(WearDirectSet.recordActivationProof(source, WearDirectSet.phoneIntent(source)!!))
            reconcile()
            assertTrue(SensorOwnershipRuntime.hasStoodDown(lane))
            AutoSensorSwitch.setEnabled(false)
        }
        idle()
        assertEquals(route, WearDirectSet.phoneIntent(source)!!.snapshot)
        assertTrue(SensorOwnershipRuntime.hasStoodDown(lane))
        assertTrue(cb.pauseRequested())
        assertEquals(0, cb.starts)
    }
}
