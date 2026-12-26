package tk.glucodata

import android.content.Context
import android.content.ComponentName
import android.content.pm.PackageManager
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TestName
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadow.api.Shadow
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Actual route receive/ACK transmission, with only the Data Layer endpoint faked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [NativeHistoryNames::class, CooperativeReleaseGrantTests.Wire::class, CooperativeReleaseGrantTests.CompanionOn::class, SourceApplicationQuiescenceTests.Radio::class])
class CooperativeReleaseGrantTests {
    @get:Rule val testName = TestName()
    private val suffix get() = testName.methodName.hashCode().toUInt().toString(16)
    private val source get() = "cooperative-peer-$suffix"
    private val serial get() = "SIBI:COOPERATIVE$suffix"
    private val generation = 932L
    private val ownerExecutor get() = SensorOwnershipRuntime::class.java.getDeclaredField("executor").apply { isAccessible = true }
        .get(SensorOwnershipRuntime) as ScheduledExecutorService
    private fun reconcile() = SensorOwnershipRuntime::class.java.getDeclaredMethod("reconcile").apply { isAccessible = true }.invoke(SensorOwnershipRuntime)
    private fun idle() = ownerExecutor.submit {}.get(5, TimeUnit.SECONDS)
    private fun park(action: () -> Unit) {
        val entered = CountDownLatch(1); val unblock = CountDownLatch(1)
        ownerExecutor.submit { entered.countDown(); unblock.await(12, TimeUnit.SECONDS) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        try { action() } finally { unblock.countDown() }
    }
    private fun advance(seconds: Long) = ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds))
    private var oldHolder: SensorBluetooth? = null
    private class Driver(serial: String) : SuperGattCallback(serial, 1L, 0) {
        var starts = 0
        override fun getReadingIntervalMinutes() = 1
        override fun connectDevice(delay: Long): Boolean { starts++; return true }
        override fun reconnect(now: Long): Boolean { starts++; return true }
        fun connected(): BluetoothGatt = Shadow.newInstanceOf(BluetoothGatt::class.java).also {
            mBluetoothGatt = it; onConnectionStateChange(it, 0, BluetoothProfile.STATE_CONNECTED)
        }
        fun accepted(sample: Long) = markLocalReadingAccepted(sample)
    }
    private class ColdDriver(serial: String) : SuperGattCallback(serial, 1L, 0) {
        fun schedule(): Boolean {
            mActiveDeviceAddress = "AA:BB:CC:DD:EE:10"
            mActiveBluetoothDevice = android.bluetooth.BluetoothAdapter.getDefaultAdapter().getRemoteDevice(mActiveDeviceAddress)
            return connectDevice(60_000L)
        }
        fun pending() = connectScheduled()
    }
    private fun driver() = Driver(serial).also { SensorBluetooth.gattcallbacks.add(it) }
    private val senderField = MessageSender::class.java.getDeclaredField("messagesender").apply { isAccessible = true }
    private var oldSender: Any? = null

    @Implements(value = GoogleServices::class, callThroughByDefault = true)
    class CompanionOn {
        companion object { @JvmStatic @Implementation fun isPlayServicesAvailable(context: Context?) = true }
    }

    @Implements(value = MessageSender::class, callThroughByDefault = true)
    class Wire {
        companion object {
            val sent = LinkedBlockingQueue<Triple<String, WearMessagePath, ByteArray>>()
            @Volatile var transportSucceeds = true
            @Volatile var acceptScopedSetup = false
        }
        @Implementation fun nameSendMessageResult(name: String, path: WearMessagePath, data: ByteArray, timeoutSeconds: Long): Boolean {
            sent.add(Triple(name, path, data.copyOf()))
            if (acceptScopedSetup && path == WearMessagePath.SENSOR_HANDOFF) {
                val request = JSONObject(data.toString(Charsets.UTF_8)).optJSONObject("directSetupRequest")
                if (request != null) WearDirectSetup.acceptReceipt(name, WearDirectSetup.Receipt(
                    WearDirectSetup.Ticket(request.getLong("generation"), request.getString("sensor")), true))
            }
            return transportSucceeds
        }
    }

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        for (name in listOf("wear_direct_set", "wear_direct_setup", "wear_routing_request", "tk.glucodata_preferences"))
            Applic.app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        WearProtocol.resetForTest()
        Wire.sent.clear(); Wire.transportSucceeds = true; Wire.acceptScopedSetup = false
        oldHolder = SensorBluetooth.blueone
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.blueone = SensorBluetooth().apply { bluetoothStarted = true }
        SensorIdentity.invalidateCaches()
        SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
        oldSender = senderField.get(null)
        senderField.set(null, MessageSender(Applic.app))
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
            val releases = SensorOwnershipRuntime::class.java.getDeclaredField("releaseState").apply { isAccessible = true }
                .get(SensorOwnershipRuntime) as SensorOwnershipReleaseState
            releases.resume(serial)
            SensorBluetooth.gattcallbacks.clear()
            SensorBluetooth.blueone = oldHolder
            SensorIdentity.invalidateCaches()
            senderField.set(null, oldSender)
            WearProtocol.resetForTest()
            Wire.sent.clear()
        }
    }

    private fun negotiate(common: Boolean = true) = WearProtocol.onPeerVersionReport(
        ("v:1\n${WearDirectSet.CAPABILITY}" + if (common) "\ncooperative-release-1" else "").toByteArray(), source)
    private fun route(gen: Long = generation, cooperative: Boolean = true) = WearDirectSet.Snapshot(gen, true, mapOf(serial to gen), cooperative)
    private fun prepareFrame() = WearDirectSet.encode(route())
    private fun grantFrame(token: String, snapshot: WearDirectSet.Snapshot = route(), extended: Boolean = false,
        committed: Map<String, Long> = emptyMap()) =
        WearDirectSet.encode(snapshot, grant = WearDirectSet.ReleaseGrant(token, 1000L,
            snapshot.lanes.keys.associateWith { 180_000L }, if (extended) snapshot.lanes.keys else emptySet(), committed))
    private fun beginWatch(snapshot: WearDirectSet.Snapshot = route()): String {
        assertTrue(WearDirectSet.watchApply(source, WearDirectSet.encode(snapshot)))
        val reply = waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) {
            it.optString("kind") == "ack" && it.optJSONObject("route")?.optLong("generation") == snapshot.generation && it.has("ready")
        }
        return reply.getString("ready")
    }
    private fun waitForFrame(wanted: WearMessagePath, predicate: (JSONObject) -> Boolean = { true }): JSONObject {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < end) {
            val (node, path, data) = Wire.sent.poll(500, TimeUnit.MILLISECONDS) ?: continue
            if (node == source && path == wanted && data.size >= 3 && data[1] == '{'.code.toByte()) {
                val body = JSONObject(data.copyOfRange(1, data.size).toString(Charsets.UTF_8))
                if (predicate(body)) return body
            }
        }
        error("actual $wanted frame not sent")
    }
    private fun waitForReply() = waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS)
    private fun noGrantSent() = Wire.sent.none { (node, path, data) -> node == source && path == WearMessagePath.BLUETOOTH &&
        data.size >= 3 && data[1] == '{'.code.toByte() && JSONObject(data.copyOfRange(1, data.size).toString(Charsets.UTF_8)).has("releaseGrant") }

    @Test fun nativeQueuedOnCannotSupersedeDurableModernOff() {
        if (Applic.isWearable) return
        WearProtocol.onPeerVersionReport(("v:1\n${WearDirectSet.CAPABILITY}\n${WearDirectSetup.CAPABILITY}\ncooperative-release-1").toByteArray(), source)
        park {
            driver()
            phoneRoute()
            assertTrue(WearDirectSet.abortGlobal(source, WearDirectSet.phoneIntent(source)!!.epoch))
            val off = WearDirectSet.phoneIntent(source)!!.snapshot
            assertFalse(off.enabled)
            Wire.acceptScopedSetup = true
            assertTrue("consume a stale native command so its transport queue can retire", Applic.switchbluetooth(source, byteArrayOf(1), true))
            assertEquals("unversioned JNI command must not create another generation", off, WearDirectSet.phoneIntent(source)!!.snapshot)
            assertFalse(WearRoutingRequest.directRequested(source))
        }
    }

    @Test fun nativeQueuedOnAfterKnownDowngradeCannotEraseModernOffButOldPeerStillWorks() {
        if (Applic.isWearable) return
        negotiate()
        park {
            driver()
            phoneRoute()
            assertTrue(WearDirectSet.abortGlobal(source, WearDirectSet.phoneIntent(source)!!.epoch))
            val oldReport = ("v:1\n${WearRouteProtocol.CAPABILITY}").toByteArray()
            WearProtocol.onPeerVersionReport(oldReport, source)
            WearRoutingRequest.onPeerAvailable(source, reconnected = true)
            assertNull("older transport legitimately drops the modern route record", WearDirectSet.phoneIntent(source))
            assertFalse(WearRoutingRequest.directRequested(source))
            assertTrue(Applic.switchbluetooth(source, byteArrayOf(1), true))
            assertFalse("downgrade must preserve the modern OFF authority", WearRoutingRequest.directRequested(source))
            val genuinelyLegacy = "legacy-native-$suffix"
            WearProtocol.onPeerVersionReport(oldReport, genuinelyLegacy)
            assertTrue("old peer's actual native setup/route remains supported", Applic.switchbluetooth(genuinelyLegacy, byteArrayOf(1), true))
            assertTrue(WearRoutingRequest.directRequested(genuinelyLegacy))
            assertNotNull(WearRoutingRequest.currentCommand(genuinelyLegacy))
        }
    }

    @Test fun staleLegacyOnCannotClearWatchModernOffDuringCapabilityDowngrade() {
        if (!Applic.isWearable) return
        val oldReport = ("v:1\n${WearRouteProtocol.CAPABILITY}").toByteArray()
        WearProtocol.onPeerVersionReport(oldReport, source)
        val claim = Applic.app.getSharedPreferences("wear_sensor_claim", Context.MODE_PRIVATE)
        claim.edit().clear().commit()
        val legacy = WearRouteProtocol.Command(generation - 10L, true, serial)
        assertEquals(true, WearSensorClaim.onRouteMessage(source, WearRouteProtocol.encode(legacy)))
        assertTrue(WearSensorClaim.isDirectRequested())
        negotiate()
        val off = WearDirectSet.Snapshot(generation, false, emptyMap())
        assertTrue(WearDirectSet.watchApply(source, WearDirectSet.encode(off)))
        assertFalse(WearSensorClaim.isDirectRequested())
        WearProtocol.onPeerVersionReport(oldReport, source)
        WearSensorClaim.onRouteMessage(source, WearRouteProtocol.encode(legacy))
        assertFalse("old legacy ON cannot resurrect a canceled modern route", WearSensorClaim.isDirectRequested())
        assertEquals(off, WearDirectSet.watchSnapshot())
        val intentional = WearRouteProtocol.Command(generation + 1L, true, serial)
        assertEquals(true, WearSensorClaim.onRouteMessage(source, WearRouteProtocol.encode(intentional)))
        assertTrue("a genuinely newer versioned legacy command remains eligible", WearSensorClaim.isDirectRequested())
    }

    @Test fun deliveredReadyTransportCannotActivateTargetBeforeSourceApplicationGrant() {
        if (!Applic.isWearable) return
        // The sender receives a successful transport result, but the phone
        // application never receives/commits READY (its executor is absent).
        negotiate()
        assertTrue(WearDirectSet.watchApply(source, prepareFrame()))
        assertEquals("ack", waitForReply().getString("kind"))
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < end && WearDirectSet.watchPrefers(serial) != true) Thread.sleep(25)
        assertFalse("successful READY transport delivery is not source release confirmation", WearDirectSet.watchPrefers(serial) == true)
        assertNull("no acquisition proof before the matching source grant", WearDirectSet.readingProof(serial, 100, 101))
    }
    @Test fun exactGrantActivatesOnceAndInitialAuthorityExpiresEvenWithoutOff() {
        if (!Applic.isWearable) return
        negotiate()
        val token = beginWatch()
        assertFalse(WearDirectSet.watchPrefers(serial) == true)
        assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
        assertFalse(WearDirectSet.watchApply(source, grantFrame("wrong-token")))
        assertFalse(WearDirectSet.watchApply("other-phone", grantFrame(token)))
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token)))
        assertTrue(WearDirectSet.watchPrefers(serial) == true)
        val start = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE).getLong("watch.startElapsed", -1L)
        advance(60)
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token)))
        assertEquals(start, Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE).getLong("watch.startElapsed", -1L))
        advance(121)
        assertFalse("unproved target must stop even if phone's OFF never arrives", WearDirectSet.watchPrefers(serial) == true)
        assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, extended = true)))
        assertFalse("expired local authority cannot be reopened by late extension", WearDirectSet.watchPrefers(serial) == true)
        assertNull(WearDirectSet.readingProof(serial, 100, 101))
    }

    @Test fun lostGrantCannotActivateAfterReadyTtlEvenIfPrepareRepeatedOrOffLost() {
        if (!Applic.isWearable) return
        negotiate()
        val token = beginWatch()
        advance(31)
        assertTrue(WearDirectSet.watchApply(source, prepareFrame()))
        assertFalse(WearDirectSet.watchApply(source, grantFrame(token)))
        assertFalse(WearDirectSet.watchPrefers(serial) == true)
        assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
    }

    @Test fun staleGrantAndPendingWatchRebootNeverReauthorizeNewRoute() {
        if (!Applic.isWearable) return
        negotiate()
        val settings = Applic.app.contentResolver
        android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 7)
        val token = beginWatch()
        android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 8)
        assertFalse(WearDirectSet.watchApply(source, grantFrame(token)))
        val off = WearDirectSet.Snapshot(generation + 1, false, emptyMap())
        assertTrue(WearDirectSet.watchApply(source, WearDirectSet.encode(off)))
        assertFalse(WearDirectSet.watchApply(source, grantFrame(token)))
        val next = route(generation + 2)
        val nextToken = beginWatch(next)
        assertNotEquals(token, nextToken)
        assertFalse(WearDirectSet.watchApply(source, grantFrame(token, next)))
        assertTrue(WearDirectSet.watchApply(source, grantFrame(nextToken, next)))
        assertTrue(WearDirectSet.watchPrefers(serial) == true)
    }

    @Test fun localProofWithoutSourceCommitRemainsBoundedEvenAfterTransportSuccess() {
        if (!Applic.isWearable) return
        negotiate()
        val settings = Applic.app.contentResolver
        android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 11)
        val token = beginWatch()
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token)))
        driver().also { it.connected() }
        SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
        val now = System.currentTimeMillis()
        assertTrue(SensorOwnershipRuntime.noteLocalReading(serial, now))
        val proof = waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) { it.optString("kind") == "proof" }
        assertEquals(generation, proof.getLong("generation"))
        advance(400)
        assertFalse("success at transport layer without source commit cannot extend authority", WearDirectSet.watchPrefers(serial) == true)
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, committed = mapOf(serial to now))))
        assertFalse("late commit echo cannot reauthorize an expired acquisition", WearDirectSet.watchPrefers(serial) == true)
        // A source that already committed this reading no longer monitors
        // initial acquisition. Persist the exact failed route even if discovery
        // no longer sees the phone when the delayed frame reaches this process.
        val pending = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
        assertTrue(pending.getStringSet("returns.$source", emptySet()).orEmpty().contains("$serial|$generation"))
        // Let the offline send loop retire before reconnecting.
        val retries = WearDirectSet::class.java.getDeclaredField("returnRetries").apply { isAccessible = true }
            .get(WearDirectSet) as Set<*>
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (source in retries && System.nanoTime() < limit) Thread.sleep(10)
        assertFalse(source in retries)
        MessageSender.getMessageSender()!!.nodes = setOf(object : com.google.android.gms.wearable.Node {
            override fun getId() = source
            override fun getDisplayName() = "synthetic peer"
            override fun isNearby() = true
        })
        WearDirectSet.onPeerAvailable(source)
        val expired = waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) { it.optString("kind") == "return" }
        assertEquals(generation, expired.getLong("token"))
        assertEquals(serial, expired.getString("sensor"))
        android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 12)
        assertFalse(WearDirectSet.watchPrefers(serial) == true)
        assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
    }

    @Test fun exactSourceCommitEchoMakesOnlyThatLocalProofSteady() {
        if (!Applic.isWearable) return
        negotiate()
        val settings = Applic.app.contentResolver
        android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 11)
        val token = beginWatch()
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token)))
        driver().also { it.connected() }
        SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
        val now = System.currentTimeMillis()
        assertTrue(SensorOwnershipRuntime.noteLocalReading(serial, now))
        waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) { it.optString("kind") == "proof" }
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, committed = mapOf(serial to now + 1))))
        val shared = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
        assertFalse(shared.getStringSet("watch.localProved", emptySet())!!.contains(serial))
        assertFalse(WearDirectSet.watchApply(source, grantFrame("stale", committed = mapOf(serial to now))))
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, committed = mapOf(serial to now))))
        assertTrue(shared.getStringSet("watch.localProved", emptySet())!!.contains(serial))
        advance(400)
        assertTrue("source-confirmed accepted proof is steady", WearDirectSet.watchPrefers(serial) == true)
        android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 12)
        assertTrue(WearDirectSet.watchPrefers(serial) == true)
    }

    @Test fun preexistingOwnerPrepareProtectionExpiresWithoutGrant() {
        if (!Applic.isWearable) return
        negotiate()
        val context = Applic.app
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().putBoolean(AutoSensorSwitch.PREF_KEY, true).commit()
        park {
            driver().also { it.connected() }
            assertTrue(SensorOwnershipRuntime.noteLocalReading(serial, System.currentTimeMillis()))
            beginWatch()
            assertTrue(WearDirectSet.watchPendingLocalOwner(serial))
            context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().putBoolean(AutoSensorSwitch.PREF_KEY, false).commit()
            advance(31)
            assertFalse(WearDirectSet.watchPendingLocalOwner(serial))
            assertFalse(WearDirectSet.watchPrefers(serial) == true)
            assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
        }
    }

    @Test fun offReceiptRequiresExactWatchTransportQuiescence() {
        if (!Applic.isWearable) return
        negotiate()
        val token = beginWatch()
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token)))
        park {
            val cb = driver()
            val gatt = cb.connected()
            val off = WearDirectSet.Snapshot(generation + 1, false, emptyMap())
            assertTrue(WearDirectSet.watchApply(source, WearDirectSet.encode(off)))
            waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) { it.optString("kind") == "ack" && it.optJSONObject("route")?.optLong("generation") == off.generation }
            reconcile()
            assertTrue(cb.pauseRequested())
            assertFalse(SensorOwnershipRuntime.sourceLaneQuiescedForHandoff(serial))
            assertTrue(Wire.sent.none { (_, path, data) -> path == WearMessagePath.SENSOR_CLAIM_STATUS &&
                data.size > 2 && data[1] == '{'.code.toByte() && JSONObject(data.copyOfRange(1, data.size).toString(Charsets.UTF_8)).optString("kind") == "revoked" })
            cb.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
            reconcile()
            val reply = waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) { it.optString("kind") == "revoked" }
            assertEquals(generation, reply.getLong("generation"))
            assertEquals(token, reply.getString("ready"))
            assertEquals(serial, reply.getString("sensor"))
            assertEquals(off.generation, reply.getLong("off"))
            assertFalse(WearDirectSet.watchApply(source, grantFrame(token)))
        }
    }

    @Test fun reachablePendingGrantBlocksAutoButActualPeerLossKeepsAutonomousPolicy() {
        if (!Applic.isWearable) return
        negotiate()
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().putBoolean(AutoSensorSwitch.PREF_KEY, true).commit()
        beginWatch()
        val sender = MessageSender.getMessageSender()!!
        sender.nodes = setOf(object : com.google.android.gms.wearable.Node {
            override fun getId() = source
            override fun getDisplayName() = "synthetic peer"
            override fun isNearby() = true
        })
        assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
        sender.nodes = emptySet()
        val since = SensorOwnershipRuntime::class.java.getDeclaredField("peerUndiscoverableSince").apply { isAccessible = true }
        val old = since.getLong(SensorOwnershipRuntime)
        try {
            since.setLong(SensorOwnershipRuntime, System.currentTimeMillis() - 31_000L)
            assertFalse("actual peer loss leaves ordinary Auto acquisition available", SensorOwnershipRuntime.blocksLocalConnection(serial))
            assertFalse("Auto does not activate the ungranted explicit generation", WearDirectSet.watchPrefers(serial) == true)
        } finally { since.setLong(SensorOwnershipRuntime, old) }
    }

    @Test fun actualTargetGattContactReportsProgressWithoutProofAndExtensionRemainsBounded() {
        if (!Applic.isWearable) return
        negotiate()
        val token = beginWatch()
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token)))
        val cb = driver().also { it.connected() }
        SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
        reconcile()
        val progress = waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) { it.optString("kind") == "progress" }
        assertEquals(generation, progress.getLong("generation"))
        assertEquals(token, progress.getString("ready"))
        assertEquals(serial, progress.getString("sensor"))
        assertFalse(cb.pauseRequested())
        assertTrue(Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE).getStringSet("watch.localProved", emptySet())!!.isEmpty())
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, extended = true)))
        advance(190)
        assertTrue("actual progress permits the bounded ordinary recovery", WearDirectSet.watchPrefers(serial) == true)
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, extended = true)))
        advance(170)
        assertFalse("duplicate extension cannot exceed absolute six-minute authority", WearDirectSet.watchPrefers(serial) == true)
        assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
    }

    @Test fun oldPeerKeepsExistingExactAckActivation() {
        if (!Applic.isWearable) return
        negotiate(common = false)
        assertTrue(WearDirectSet.watchApply(source, WearDirectSet.encode(route(cooperative = false))))
        assertEquals("ack", waitForReply().getString("kind"))
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < end && WearDirectSet.watchPrefers(serial) != true) Thread.sleep(25)
        assertTrue(WearDirectSet.watchPrefers(serial) == true)
    }

    private fun phoneRoute(): WearDirectSet.Snapshot {
        val intent = WearDirectSet.begin(source, true)!!
        val setup = WearDirectSetup.begin(source, serial, intent.epoch)!!.also {
            assertTrue(WearDirectSetup.acceptReceipt(source, WearDirectSetup.Receipt(it.ticket, true)))
            WearDirectSetup.finish(it)
        }
        val exact = setOf(setup.ticket.sensor)
        return WearDirectSet.commitPreparedAll(source, intent.epoch, listOf(setup), exact.associateWith { 100L }) { exact }!!
    }
    private fun progress(snapshot: WearDirectSet.Snapshot, token: String): ByteArray = byteArrayOf(0) +
        JSONObject().put("protocol", "directSet1").put("kind", "progress").put("generation", snapshot.generation)
            .put("sensor", snapshot.lanes.keys.single()).put("ready", token).toString().toByteArray(Charsets.UTF_8)

    @Test fun sourceReadyApplicationAckAndActualDisconnectAreBothRequiredForGrant() {
        if (Applic.isWearable) return
        negotiate()
        park {
            val cb = driver()
            val gatt = cb.connected()
            val snapshot = phoneRoute()
            assertTrue(snapshot.releaseRequired)
            reconcile()
            assertFalse(cb.pauseRequested())
            assertFalse(WearDirectSet.tryReleaseGrant(source))
            val token = "ready-test-nonce"
            // Actual source receiver commits the application ACK; its queued
            // arbitration hasn't run yet, so no release is possible.
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(snapshot, ready = token))
            assertFalse(WearDirectSet.tryReleaseGrant(source))
            assertTrue(noGrantSent())
            val proof = WearDirectSet.ReadingProof(source, snapshot.generation, snapshot.lanes.keys.single(), 101L)
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.proofFrame(proof))
            assertTrue(WearDirectSet.phoneIntent(source)!!.provedSamples.isEmpty())
            reconcile()
            assertTrue(cb.pauseRequested())
            assertFalse("logical pause and disconnect request alone must not grant", WearDirectSet.tryReleaseGrant(source))
            cb.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
            assertTrue(SensorOwnershipRuntime.sourceLaneQuiescedForHandoff(serial))
            assertTrue(WearDirectSet.tryReleaseGrant(source))
            val grant = waitForFrame(WearMessagePath.BLUETOOTH) { it.has("releaseGrant") }.getJSONObject("releaseGrant")
            assertEquals(token, grant.getString("token"))
            val first = WearDirectSet.phoneIntent(source)!!
            assertTrue(first.releasedElapsed >= first.ackElapsed)
            assertFalse(WearDirectSet.tryReleaseGrant(source))
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.proofFrame(proof))
            assertEquals(101L, WearDirectSet.phoneIntent(source)!!.provedSamples[snapshot.lanes.keys.single()])
            val echo = waitForFrame(WearMessagePath.BLUETOOTH) { it.optJSONObject("releaseGrant")?.optJSONObject("committed")?.optLong(snapshot.lanes.keys.single()) == 101L }
            assertEquals(token, echo.getJSONObject("releaseGrant").getString("token"))
        }
    }

    @Test fun lostOffAfterGrantAdmissionHoldsSourceUntilInitialAuthorityExpires() {
        if (Applic.isWearable) return
        negotiate()
        park {
            val cb = driver()
            val snapshot = phoneRoute()
            val token = "ready-progress-nonce"
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(snapshot, ready = token))
            reconcile()
            assertTrue(WearDirectSet.tryReleaseGrant(source))
            waitForFrame(WearMessagePath.BLUETOOTH) { it.has("releaseGrant") }
            // The target may already have consumed grant; the OFF frame is lost.
            advance(40)
            assertTrue(WearDirectSet.abortGlobal(source, WearDirectSet.phoneIntent(source)!!.epoch))
            assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
            reconcile()
            assertTrue(cb.pauseRequested())
            advance(100)
            reconcile()
            assertTrue("source must not reopen during original target authority", cb.pauseRequested())
            advance(41)
            reconcile()
            assertFalse(cb.pauseRequested())
            assertEquals(0L, WearDirectSet.phoneGrantHoldUntil(serial))
        }
    }

    @Test fun exactTargetApplicationRevocationReopensSourceWithoutWaitingDeadline() {
        if (Applic.isWearable) return
        negotiate()
        park {
            val cb = driver()
            val snapshot = phoneRoute()
            val lane = snapshot.lanes.keys.single()
            val token = "ready-revoke-nonce"
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(snapshot, ready = token))
            reconcile()
            assertTrue(WearDirectSet.tryReleaseGrant(source))
            waitForFrame(WearMessagePath.BLUETOOTH) { it.has("releaseGrant") }
            advance(40)
            assertTrue(WearDirectSet.abortGlobal(source, WearDirectSet.phoneIntent(source)!!.epoch))
            val off = WearDirectSet.phoneIntent(source)!!.snapshot
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(off))
            assertTrue("route delivery ACK alone is not target release", SensorOwnershipRuntime.blocksLocalConnection(serial))
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.revokedWire(off.generation, snapshot.generation, "wrong", lane))
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.revokedWire(off.generation, snapshot.generation - 1L, token, lane))
            assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.revokedWire(off.generation, snapshot.generation, token, lane))
            reconcile()
            assertEquals(0L, WearDirectSet.phoneGrantHoldUntil(serial))
            assertFalse(cb.pauseRequested())
        }
    }

    @Test fun coldSourceCannotScheduleBluetoothBeforeFirstReconcileWhileActiveGrantIsUnproved() {
        if (Applic.isWearable) return
        negotiate()
        park {
            val settings = Applic.app.contentResolver
            android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 31)
            driver()
            val snapshot = phoneRoute()
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(snapshot, ready = "ready-cold-source"))
            reconcile()
            assertTrue(WearDirectSet.tryReleaseGrant(source))
            waitForFrame(WearMessagePath.BLUETOOTH) { it.has("releaseGrant") }
            // Process death leaves the real persisted grant in place, without
            // the prior driver's pause/release state or a cancellation fence.
            val releases = SensorOwnershipRuntime::class.java.getDeclaredField("releaseState").apply { isAccessible = true }
                .get(SensorOwnershipRuntime) as SensorOwnershipReleaseState
            releases.resume(serial)
            SensorBluetooth.gattcallbacks.clear()
            val cold = ColdDriver(serial).also { SensorBluetooth.gattcallbacks.add(it) }
            assertEquals(0L, WearDirectSet.phoneGrantHoldUntil(serial)) // no OFF yet
            assertFalse("actual base callback must refuse scheduling before ownership reconciliation", cold.schedule())
            assertFalse(cold.pending())
            android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 32)
            advance(31)
            assertFalse("a source reboot does not shorten target initial authority", cold.schedule())
            assertFalse(cold.pending())
            advance(360)
            assertTrue("grant expiry permits a cold ordinary connection", cold.schedule())
            assertTrue(cold.pending())
            cold.setPause(true)
        }
    }

    @Test fun concurrentNewTargetCannotImplicitlyDiscardTheOldGrantedRoute() {
        if (Applic.isWearable) return
        negotiate()
        park {
            driver()
            val old = phoneRoute()
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(old, ready = "ready-old-target"))
            reconcile()
            assertTrue(WearDirectSet.tryReleaseGrant(source))
            waitForFrame(WearMessagePath.BLUETOOTH) { it.has("releaseGrant") }
            val other = "another-watch-$suffix"
            WearProtocol.onPeerVersionReport(("v:1\n${WearDirectSet.CAPABILITY}\ncooperative-release-1").toByteArray(), other)
            val intent = WearDirectSet.begin(other, true)!!
            val setup = WearDirectSetup.begin(other, serial, intent.epoch)!!.also {
                assertTrue(WearDirectSetup.acceptReceipt(other, WearDirectSetup.Receipt(it.ticket, true)))
                WearDirectSetup.finish(it)
            }
            assertNull(WearDirectSet.commitPreparedAll(other, intent.epoch, listOf(setup)) { setOf(setup.ticket.sensor) })
            assertEquals(old, WearDirectSet.phoneIntent(source)!!.snapshot)
            assertTrue(WearDirectSet.phoneIntent(source)!!.releasedElapsed >= 0L)
            assertFalse(WearDirectSet.tryReleaseGrant(other))
            val legacy = "legacy-watch-$suffix"
            var sentLegacy = 0
            fun attemptLegacy() = WearRoutingRequest.applyPreparedRoute(legacy, true, false, serial,
                sendNetInfo = {}, sendRoute = { sentLegacy++; true }, onChanged = { _, _ -> })
            assertFalse("legacy routing cannot bypass a still-present global assignment", attemptLegacy())
            // Legacy downgrade/return removes the old effective assignment,
            // but its still-consumable initial grant fence remains durable.
            assertTrue(WearDirectSet.abortGlobal(source, WearDirectSet.phoneIntent(source)!!.epoch))
            assertTrue(WearDirectSet.phoneGrantHoldUntil(serial) > 0L)
            assertFalse("legacy routing must also respect the canceled old grant", attemptLegacy())
            assertEquals(0, sentLegacy)
        }
    }

    @Test fun sourceRebootAndDifferentTargetCannotBypassInitialGrantHold() {
        if (Applic.isWearable) return
        negotiate()
        park {
            val settings = Applic.app.contentResolver
            android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 21)
            val cb = driver()
            val snapshot = phoneRoute()
            val token = "ready-reboot-nonce"
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(snapshot, ready = token))
            reconcile()
            assertTrue(WearDirectSet.tryReleaseGrant(source))
            waitForFrame(WearMessagePath.BLUETOOTH) { it.has("releaseGrant") }
            advance(40)
            assertTrue(WearDirectSet.abortGlobal(source, WearDirectSet.phoneIntent(source)!!.epoch))
            val other = "another-watch-$suffix"
            WearProtocol.onPeerVersionReport(("v:1\n${WearDirectSet.CAPABILITY}\ncooperative-release-1").toByteArray(), other)
            val intent = WearDirectSet.begin(other, true)!!
            val setup = WearDirectSetup.begin(other, serial, intent.epoch)!!.also {
                assertTrue(WearDirectSetup.acceptReceipt(other, WearDirectSetup.Receipt(it.ticket, true)))
                WearDirectSetup.finish(it)
            }
            assertNull("a different watch cannot consume the old source's release", WearDirectSet.commitPreparedAll(other, intent.epoch, listOf(setup)) { setOf(setup.ticket.sensor) })
            android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 22)
            advance(31)
            reconcile()
            assertTrue("reboot cannot shorten an already consumed grant to admission TTL", cb.pauseRequested())
            assertTrue(WearDirectSet.phoneGrantHoldUntil(serial) > 0L)
            advance(360)
            reconcile()
            assertFalse(cb.pauseRequested())
            assertEquals(0L, WearDirectSet.phoneGrantHoldUntil(serial))
        }
    }

    @Test fun actualTransportProgressExtendsOnceButNeverBeyondSixMinutes() {
        if (Applic.isWearable) return
        negotiate()
        park {
            driver()
            val snapshot = phoneRoute()
            val token = "ready-progress-nonce"
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(snapshot, ready = token))
            reconcile()
            assertTrue(WearDirectSet.tryReleaseGrant(source))
            waitForFrame(WearMessagePath.BLUETOOTH) { it.has("releaseGrant") }
            val start = WearDirectSet.phoneIntent(source)!!
            advance(170)
            WearSensorClaimStatus.onRemoteStatus(source, progress(snapshot, token))
            val extended = WearDirectSet.phoneIntent(source)!!
            assertEquals(snapshot.lanes.keys, extended.extendedLanes)
            assertTrue(extended.provedSamples.isEmpty())
            assertEquals(start.releasedElapsed, extended.releasedElapsed)
            assertEquals(start.ackElapsed, extended.ackElapsed)
            advance(20)
            assertFalse(WearDirectSet.acquisitionExpired(WearDirectSet.phoneIntent(source)!!))
            WearSensorClaimStatus.onRemoteStatus(source, progress(snapshot, token))
            advance(170)
            assertTrue(WearDirectSet.acquisitionExpired(WearDirectSet.phoneIntent(source)!!))
            assertTrue(WearDirectSet.abortOnPhoneFallback(source, serial, snapshot.generation, true))
            assertFalse(WearDirectSet.enabled(source)!!)
        }
    }

}
