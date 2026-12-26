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
    private val source = "coupled-peer"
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
    private fun report(serial: String, owns: Boolean, sample: Long, node: String = source) {
        val bytes = serial.toByteArray()
        val payload = ByteBuffer.allocate(11 + bytes.size).put(1).put(if (owns) 1 else 0)
            .put(bytes.size.toByte()).put(bytes).putLong(sample).array()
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
            val threeKey = "auto:" + sibling.lowercase()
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
