package tk.glucodata

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** Keep actual ownership announcement entrypoint under test, replacing only the Wear send. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [NativeHistoryNames::class, AutoOwnershipTransportTests.Transport::class,
        AutoAcquisitionOwnershipTests.CompanionOn::class])
class AutoOwnershipTransportTests {
    private val lane = "SIBI:AXPORTONE"
    private val sibling = "ICAN:AXPORTTWO"
    private var oldHolder: SensorBluetooth? = null
    private val executor get() = SensorOwnershipRuntime::class.java.getDeclaredField("executor")
        .apply { isAccessible = true }.get(SensorOwnershipRuntime) as ScheduledExecutorService
    private fun announce() = SensorOwnershipRuntime::class.java.getDeclaredMethod("announce")
        .apply { isAccessible = true }.invoke(SensorOwnershipRuntime)

    @Implements(value = MessageSender.Companion::class, callThroughByDefault = true)
    class Transport {
        companion object {
            val attempts = ConcurrentHashMap<Pair<String, String>, Int>()
            val reports = ConcurrentHashMap<Pair<String, String>, Triple<String, Boolean, Long>>()
            val payloads = ConcurrentHashMap<Pair<String, String>, ByteArray>()
            internal val checks = java.util.concurrent.LinkedBlockingQueue<Pair<String, OwnershipLeaseCheck.Frame>>()
            val chunks = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())
            @Volatile var ready = CountDownLatch(4)
            @Volatile var peers = setOf("test-watch")
            @Volatile var failures = true
            fun capture(node: String, data: ByteArray): Boolean {
                val report = SensorOwnershipRuntime.decode(data) ?: return false
                reports[node to report.first] = report
                payloads[node to report.first] = data.copyOf()
                val count = attempts.merge(node to report.first, 1, Int::plus)!!
                ready.countDown()
                return !failures || count > 1
            }
        }
        // Both actual legacy entrypoints: the unfixed implementation sends only once.
        @Implementation fun sendSyncMessageAwait(path: WearMessagePath, data: ByteArray, timeoutSeconds: Long): Boolean =
            if (path == WearMessagePath.SYNC2_OWN) capture("test-watch", data) else {
                if (path == WearMessagePath.SYNC2_CHUNK) chunks.add(data)
                true
            }
        @Implementation fun sendSyncMessage(path: WearMessagePath, data: ByteArray): Boolean =
            if (path == WearMessagePath.SYNC2_OWN) capture("test-watch", data) else true
        // The isolated per-node transport endpoints introduced by the fix.
        @Implementation fun ownershipTargets(): Set<String> = peers
        @Implementation fun sendOwnershipCheckTo(node: String, data: ByteArray) {
            checks.offer(node to requireNotNull(OwnershipLeaseCheck.decode(data)))
        }
        @Implementation fun sendOwnershipReportTo(node: String, data: ByteArray, timeoutSeconds: Long): Boolean = capture(node, data)
    }

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit()
            .putBoolean(AutoSensorSwitch.PREF_KEY, true).commit()
        for (name in listOf("wear_direct_set", "wear_routing_request"))
            Applic.app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        oldHolder = SensorBluetooth.blueone
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.blueone = SensorBluetooth().apply { bluetoothStarted = true }
        SensorIdentity.invalidateCaches()
        Transport.attempts.clear()
        Transport.reports.clear()
        Transport.payloads.clear()
        Transport.checks.clear()
        WearProtocol.resetForTest()
        Transport.ready = CountDownLatch(4)
        Transport.peers = setOf("test-watch")
        Transport.failures = true
        if (!Applic.isWearable) {
            // The real phone gate rechecks Play Services and the enabled receiver
            // after its short cache TTL. Keep both enabled, not just its cache.
            Applic.app.packageManager.setComponentEnabledSetting(
                android.content.ComponentName(Applic.app, "tk.glucodata.MessageReceiver"),
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                android.content.pm.PackageManager.DONT_KILL_APP,
            )
            MessageSender.onCompanionEnabledChanged(true)
        }
        executor.submit {}.get(5, TimeUnit.SECONDS)
    }
    @After fun finish() {
        // The arbitration executor outlives a Robolectric test method. Drop
        // just this fixture's peer reports / releases so an extra test lane
        // cannot become a real announce() candidate in the next method.
        val used = SensorBluetooth.gattcallbacks.map { it.SerialNumber }
        executor.submit {
            val forget = SensorOwnershipRuntime::class.java.getDeclaredMethod("forgetPeerReport", String::class.java)
                .apply { isAccessible = true }
            val releases = SensorOwnershipRuntime::class.java.getDeclaredField("releaseState")
                .apply { isAccessible = true }.get(SensorOwnershipRuntime) as SensorOwnershipReleaseState
            for (id in used) { forget.invoke(SensorOwnershipRuntime, id); releases.resume(id) }
        }.get(5, TimeUnit.SECONDS)
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.blueone = oldHolder
        SensorIdentity.invalidateCaches()
        Transport.failures = false
        WearProtocol.resetForTest()
        SensorOwnershipRuntime.onOwnershipPeersChanged(Transport.peers, emptySet())
    }
    @Test fun failedAutomaticStandDownRetriesEachLaneWithoutHeartbeatWait() {
        // Drivers are registered and do not hold a link/receipt. Ownership announces
        // this actual state to an already discovered peer, whose first send fails.
        SensorBluetooth.gattcallbacks.add(object : SuperGattCallback(lane, 0L, 0) {})
        SensorBluetooth.gattcallbacks.add(object : SuperGattCallback(sibling, 0L, 0) {})
        executor.submit { announce() }.get(5, TimeUnit.SECONDS)
        assertTrue("each lane must be retried after failed delivery", Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(2, Transport.attempts["test-watch" to lane])
        assertEquals(2, Transport.attempts["test-watch" to sibling])
        // A successful delivery does not cause retries on routine arbitration.
        executor.submit { announce() }.get(5, TimeUnit.SECONDS)
        Thread.sleep(150)
        assertEquals(4, Transport.attempts.values.sum())
    }

    @Test fun failedFirstPeerDoesNotHideAnotherPeerAndRejoinResendsState() {
        Transport.peers = setOf("test-watch", "second-watch")
        Transport.ready = CountDownLatch(8)
        SensorBluetooth.gattcallbacks.add(object : SuperGattCallback(lane, 0L, 0) {})
        SensorBluetooth.gattcallbacks.add(object : SuperGattCallback(sibling, 0L, 0) {})
        executor.submit { announce() }.get(5, TimeUnit.SECONDS)
        assertTrue("both peers and both lanes should retry independently", Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(4, Transport.attempts.size)
        assertTrue(Transport.attempts.values.all { it == 2 })
        Transport.failures = false
        Transport.ready = CountDownLatch(2)
        val started = SensorOwnershipRuntime::class.java.getDeclaredField("started").apply { isAccessible = true }
        val old = started.getBoolean(SensorOwnershipRuntime)
        started.setBoolean(SensorOwnershipRuntime, true)
        try {
            SensorOwnershipRuntime.onOwnershipPeersChanged(emptySet(), setOf("test-watch"))
            assertTrue("rediscovered peer needs the current snapshot before heartbeat", Transport.ready.await(4, TimeUnit.SECONDS))
            assertEquals(3, Transport.attempts["test-watch" to lane])
            assertEquals(3, Transport.attempts["test-watch" to sibling])
            assertEquals(2, Transport.attempts["second-watch" to lane])
            assertEquals(2, Transport.attempts["second-watch" to sibling])
        } finally { started.setBoolean(SensorOwnershipRuntime, old) }
    }
    @Test fun capableColdReceiverDoesNotGetPositiveRetainedReceiptAfterItsCadence() {
        val serial = "SIBI:AXPORTLIVE"
        val capable = "test-watch"
        val legacy = "second-watch"
        Transport.peers = setOf(capable, legacy)
        Transport.failures = false
        Transport.ready = CountDownLatch(2)
        WearProtocol.onPeerVersionReport("v:1\nauto-reading-lease-1".toByteArray(), capable)
        class Driver : SuperGattCallback(serial, 0L, 0) {
            override fun getReadingIntervalMinutes() = 1
            fun connectForTest() {
                val gatt = org.robolectric.shadow.api.Shadow.newInstanceOf(android.bluetooth.BluetoothGatt::class.java)
                mBluetoothGatt = gatt
                onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
            }
            fun accept(sample: Long) = markLocalReadingAccepted(sample)
        }
        val driver = Driver()
        SensorBluetooth.gattcallbacks.add(driver)
        val sample = System.currentTimeMillis()
        executor.submit {
            driver.connectForTest()
            driver.accept(sample)
            announce()
        }.get(5, TimeUnit.SECONDS)
        assertTrue(Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(true, Transport.reports[capable to serial]?.second)
        assertEquals(true, Transport.reports[legacy to serial]?.second)
        // Sender still has the same accepted timestamp and connected GATT;
        // elapsed time, not its retained data/clock, invalidates the lease.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(121))
        Transport.ready = CountDownLatch(1)
        executor.submit {
            assertTrue("the real companion gate must remain enabled past its cache TTL", MessageSender.outgoingAllowed())
            announce()
        }.get(5, TimeUnit.SECONDS)
        assertTrue("new-capability peer must receive a negative transition", Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(false, Transport.reports[capable to serial]?.second)
        assertEquals(sample, Transport.reports[capable to serial]?.third)
        assertEquals("older Auto-only wire is unchanged", 11 + serial.toByteArray().size,
            Transport.payloads[capable to serial]!!.size)
        assertEquals("older peer retains its ordinary status contract", true, Transport.reports[legacy to serial]?.second)
        assertEquals(1, Transport.attempts[legacy to serial])
        Transport.ready = CountDownLatch(1)
        executor.submit { driver.accept(sample + 1000L) }.get(5, TimeUnit.SECONDS)
        assertTrue("genuinely advancing acceptance must immediately restore the claim", Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(true, Transport.reports[capable to serial]?.second)
        assertEquals(sample + 1000L, Transport.reports[capable to serial]?.third)
    }

    @Test fun advancingAcceptedReadingRenewsNegotiatedLeaseWithAutoOff() = verifyAdvancingReceiptRenews(false)
    @Test fun advancingAcceptedReadingRenewsNegotiatedLeaseWithAutoOn() = verifyAdvancingReceiptRenews(true)

    private fun verifyAdvancingReceiptRenews(auto: Boolean) {
        org.junit.Assume.assumeTrue("run Direct on its acquiring watch; Auto on both roles", auto || Applic.isWearable)
        val serial = if (auto) "SIBI:AXLEASERENEWA" else "SIBI:AXLEASERENEWD"
        val node = "test-watch"
        val legacy = "old-peer"
        // This is an already-armed local collector. Applying the real setting
        // toggle here would tear down this fixture's fake Wear Bluetooth stack
        // before any sample (the unrelated toggle path has its own tests).
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit()
            .putBoolean(AutoSensorSwitch.PREF_KEY, auto).commit()
        SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
        executor.submit {}.get(5, TimeUnit.SECONDS)
        Transport.peers = setOf(node, legacy)
        Transport.failures = false
        if (!auto) {
            val route = WearDirectSet.Snapshot(19, true, mapOf(serial to 19L))
            val payload = WearDirectSet.encode(route)
            Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE).edit()
                .putString("watch.node", node)
                .putString("watch.snapshot", payload.copyOfRange(1, payload.size).toString(Charsets.UTF_8)).commit()
            assertTrue(WearDirectSet.activateWatch(node, route))
        }
        WearProtocol.onPeerVersionReport("v:1\nownership-lease-1".toByteArray(), node)
        class Driver : SuperGattCallback(serial, 0L, 0) {
            override fun getReadingIntervalMinutes() = 3
            fun connectForTest() {
                val gatt = org.robolectric.shadow.api.Shadow.newInstanceOf(android.bluetooth.BluetoothGatt::class.java)
                mBluetoothGatt = gatt
                onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
            }
            fun accept(sample: Long) = markLocalReadingAccepted(sample)
        }
        val driver = Driver()
        SensorBluetooth.gattcallbacks.add(driver)
        val first = System.currentTimeMillis() - 180_000L
        executor.submit { driver.connectForTest(); driver.accept(first); announce() }.get(5, TimeUnit.SECONDS)
        fun waitUntil(check: () -> Boolean): Boolean {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!check() && System.nanoTime() < end) Thread.sleep(10)
            return check()
        }
        val initial = waitUntil { listOf(node, legacy).all { Transport.reports[it to serial]?.third == first } }
        assertTrue("initial real receipt missing: reports=${Transport.reports} expected=$first", initial)
        // A real callback, no manual tick, tail/chunk delivery, reconnect or heartbeat.
        val next = first + 180_000L
        executor.submit { driver.accept(next) }.get(5, TimeUnit.SECONDS)
        assertTrue("new accepted sample must renew the negotiated owner's lease before expiry",
            waitUntil { Transport.reports[node to serial]?.third == next })
        assertEquals(true, Transport.reports[node to serial]?.second)
        assertEquals("ordinary status peer must not get per-reading traffic", first, Transport.reports[legacy to serial]?.third)
        val count = Transport.attempts[node to serial]
        executor.submit { driver.accept(next); announce() }.get(5, TimeUnit.SECONDS)
        assertEquals("an identical sample is not a renewal", count, Transport.attempts[node to serial])
        // The inverse path: a peer missed this advancing status entirely. Its
        // read-only check can recover this very acceptance, never the older one.
        val query = OwnershipLeaseCheck.Frame(serial, if (auto) 0L else 19L, first, 17L)
        SensorOwnershipRuntime.onPeerReport(OwnershipLeaseCheck.encode(query), node)
        val (to, response) = requireNotNull(Transport.checks.poll(4, TimeUnit.SECONDS))
        assertEquals(node, to); assertEquals(query.copy(answer = next, ageMs = response.ageMs), response)
        SensorOwnershipRuntime.onPeerReport(OwnershipLeaseCheck.encode(query.copy(baseline = next)), node)
        executor.submit {}.get(5, TimeUnit.SECONDS)
        val worker = SensorOwnershipRuntime::class.java.getDeclaredField("ownershipSendWorker")
            .apply { isAccessible = true }.get(SensorOwnershipRuntime) as ScheduledExecutorService
        worker.submit {}.get(5, TimeUnit.SECONDS)
        assertTrue("a repeated sample cannot satisfy the query", Transport.checks.isEmpty())

    }

    @Test fun commonPeerGetsReceiptExpiryEvenWhenAutoIsOff() {
        if (Applic.isWearable) return
        val serial = "SIBI:AXPORTCOMMON"
        val node = "test-watch"
        AutoSensorSwitch.setEnabled(false)
        executor.submit {}.get(5, TimeUnit.SECONDS)
        Transport.attempts.clear()
        Transport.reports.clear()
        Transport.peers = setOf(node)
        Transport.failures = false
        Transport.ready = CountDownLatch(1)
        WearProtocol.onPeerVersionReport("v:1\nauto-reading-lease-1\nownership-lease-1".toByteArray(), node)
        class Driver : SuperGattCallback(serial, 0L, 0) {
            override fun getReadingIntervalMinutes() = 1
            fun connectForTest() {
                val gatt = org.robolectric.shadow.api.Shadow.newInstanceOf(android.bluetooth.BluetoothGatt::class.java)
                mBluetoothGatt = gatt
                onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
            }
            fun accept(sample: Long) = markLocalReadingAccepted(sample)
        }
        val driver = Driver()
        SensorBluetooth.gattcallbacks.add(driver)
        val sample = System.currentTimeMillis()
        executor.submit {
            driver.connectForTest()
            driver.accept(sample)
            announce()
        }.get(5, TimeUnit.SECONDS)
        assertTrue(Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(true, Transport.reports[node to serial]?.second)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(121))
        Transport.ready = CountDownLatch(1)
        executor.submit {
            assertTrue(MessageSender.outgoingAllowed())
            announce()
        }.get(5, TimeUnit.SECONDS)
        assertTrue("generic peer must receive a receipt expiry with Auto off", Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(false, Transport.reports[node to serial]?.second)
        assertEquals(sample, Transport.reports[node to serial]?.third)
    }

    @Test fun automaticFallbackChecksTheCurrentOwnerBeforeCompetingForBle() = verifyBoundedCheck(true)
    @Test fun acquiredDirectChecksTheCurrentOwnerBeforeCompetingForBle() = verifyBoundedCheck(false)

    private fun verifyBoundedCheck(auto: Boolean) {
        org.junit.Assume.assumeFalse("exercises the phone arbitration and physical pause gate", Applic.isWearable)
        val node = "test-watch"
        val suffix = if (auto) "A" else "D"
        val lanes = listOf("SIBI:AXCHECKOWNER$suffix", "ICAN:AXCHECKLOST$suffix")
        AutoSensorSwitch.setEnabled(auto)
        executor.submit {}.get(5, TimeUnit.SECONDS)
        Transport.failures = false
        WearProtocol.onPeerVersionReport(WearProtocol.handshake().toString(Charsets.UTF_8).lineSequence()
            .filterNot { it == "cooperative-release-1" }.joinToString("\n").toByteArray(), node)
        val drivers = lanes.map { id -> object : SuperGattCallback(id, 0L, 0) {
            override fun getReadingIntervalMinutes() = 1
            override fun connectDevice(delay: Long) = true
            override fun reconnect(now: Long) = true
        } }
        SensorBluetooth.gattcallbacks.addAll(drivers)
        val sample = System.currentTimeMillis() / 1000L * 1000L
        val reconcile = SensorOwnershipRuntime::class.java.getDeclaredMethod("reconcile").apply { isAccessible = true }
        val generation = executor.submit<Long> {
            val gen = if (auto) {
                val status = SensorOwnershipRuntime::class.java.getDeclaredMethod("encode", String::class.java,
                    Boolean::class.javaPrimitiveType, Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                lanes.forEach {
                    SensorOwnershipRuntime.onPeerReport(status.invoke(SensorOwnershipRuntime, it, true, sample, true) as ByteArray, node)
                }
                0L
            } else {
                val intent = WearDirectSet.begin(node, true)!!
                val ready = lanes.map {
                    WearDirectSetup.begin(node, it, intent.epoch)!!.also { request ->
                        assertTrue(WearDirectSetup.acceptReceipt(node, WearDirectSetup.Receipt(request.ticket, true)))
                        WearDirectSetup.finish(request)
                    }
                }
                val set = ready.mapTo(HashSet()) { it.ticket.sensor }
                val route = WearDirectSet.commitPreparedAll(node, intent.epoch, ready, set.associateWith { sample - 60_000L }) { set }!!
                assertTrue(WearDirectSet.acknowledge(node, route))
                set.forEach { assertTrue(WearDirectSet.acceptActivationProof(node, it, route.generation, sample)) }
                assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
                route.generation
            }
            reconcile.invoke(SensorOwnershipRuntime)
            assertTrue("initial $gen paused=${drivers.map { it.pauseRequested() }}",
                drivers.all { it.pauseRequested() })
            gen
        }.get(5, TimeUnit.SECONDS)
        fun advance(seconds: Long) {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(seconds))
            executor.submit { reconcile.invoke(SensorOwnershipRuntime) }.get(5, TimeUnit.SECONDS)
        }
        // Stall the normal retry transport: neither lane's pre-expiry query may
        // queue behind that unrelated blocking send.
        val blocked = CountDownLatch(1)
        val busy = CountDownLatch(1)
        val worker = SensorOwnershipRuntime::class.java.getDeclaredField("ownershipSendWorker")
            .apply { isAccessible = true }.get(SensorOwnershipRuntime) as ScheduledExecutorService
        worker.execute { busy.countDown(); blocked.await(20, TimeUnit.SECONDS) }
        assertTrue(busy.await(3, TimeUnit.SECONDS))
        val queries = try {
            advance(110)
            (1..2).map {
                val (peer, query) = requireNotNull(Transport.checks.poll(4, TimeUnit.SECONDS))
                assertEquals(node, peer); assertEquals(generation, query.generation); assertEquals(sample, query.baseline)
                query
            }.associateBy { it.lane }
        } finally { blocked.countDown() }
        fun reply(id: String) {
            val data = OwnershipLeaseCheck.encode(queries.getValue(id).copy(answer = sample + 60_000, ageMs = 50_000))
            SensorOwnershipRuntime.onPeerReport(data, node)
            executor.submit {}.get(5, TimeUnit.SECONDS)
        }
        reply(lanes.first())
        advance(11)
        assertTrue("lost initial telemetry was recovered; no competing GATT", drivers.first().pauseRequested())
        assertFalse("a lost query or unreachable owner cannot delay fallback", drivers.last().pauseRequested())
        reply(lanes.last()); advance(1)
        assertFalse("late reply cannot stand down the new collector", drivers.last().pauseRequested())
    }

    @Test fun staleGeneratedStatusFallsBackOneAcquiredDirectLaneWithoutRevokingSibling() {
        if (Applic.isWearable) return
        val one = "SIBI:AXPORTEXPIRES"
        val three = "ICAN:AXPORTHEALTHY"
        val node = "test-watch"
        AutoSensorSwitch.setEnabled(false)
        executor.submit {}.get(5, TimeUnit.SECONDS)
        Transport.attempts.clear()
        Transport.reports.clear()
        Transport.payloads.clear()
        Transport.peers = setOf(node)
        Transport.failures = false
        Transport.ready = CountDownLatch(2)
        // This fixture isolates the earlier v2 steady-lease contract; actual
        // cooperative READY/grant/revocation is covered by the dedicated tests.
        val prior = WearProtocol.handshake().toString(Charsets.UTF_8).lineSequence().filterNot { it == "cooperative-release-1" }.joinToString("\n")
        WearProtocol.onPeerVersionReport(prior.toByteArray(), node)
        class Driver(serial: String, private val cadence: Int) : SuperGattCallback(serial, 0L, 0) {
            override fun getReadingIntervalMinutes() = cadence
            override fun connectDevice(delay: Long): Boolean = true
            override fun reconnect(now: Long): Boolean = true
            override fun disconnect() {
                val gatt = mBluetoothGatt
                if (gatt != null) onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_DISCONNECTED)
                mBluetoothGatt = null
            }
            fun connectForTest() {
                val gatt = org.robolectric.shadow.api.Shadow.newInstanceOf(android.bluetooth.BluetoothGatt::class.java)
                mBluetoothGatt = gatt
                onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
            }
            fun accept(sample: Long) = markLocalReadingAccepted(sample)
        }
        val fast = Driver(one, 1)
        val healthy = Driver(three, 3)
        SensorBluetooth.gattcallbacks.add(fast)
        SensorBluetooth.gattcallbacks.add(healthy)
        val sample = System.currentTimeMillis() / 1000L * 1000L
        executor.submit {
            fast.connectForTest(); healthy.connectForTest()
            fast.accept(sample); healthy.accept(sample)
            announce()
        }.get(5, TimeUnit.SECONDS)
        assertTrue(Transport.ready.await(4, TimeUnit.SECONDS))
        val oldPositive = Transport.payloads[node to one]!!.copyOf()
        // Produce the actual sender's stale negative without changing its
        // physical contact. Feed that exact packet through the receiver below.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(121))
        Transport.ready = CountDownLatch(1)
        executor.submit { announce() }.get(5, TimeUnit.SECONDS)
        assertTrue(Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(false, Transport.reports[node to one]?.second)
        assertEquals(sample, Transport.reports[node to one]?.third)
        assertEquals(true, Transport.reports[node to three]?.second)
        val stale = Transport.payloads[node to one]!!.copyOf()
        val reconcile = SensorOwnershipRuntime::class.java.getDeclaredMethod("reconcile").apply { isAccessible = true }
        executor.submit {
            val intent = WearDirectSet.begin(node, true)!!
            val ready = listOf(one, three).map { serial ->
                WearDirectSetup.begin(node, serial, intent.epoch)!!.also {
                    assertTrue(WearDirectSetup.acceptReceipt(node, WearDirectSetup.Receipt(it.ticket, true)))
                    WearDirectSetup.finish(it)
                }
            }
            val lanes = ready.mapTo(HashSet()) { it.ticket.sensor }
            val route = WearDirectSet.commitPreparedAll(node, intent.epoch, ready,
                lanes.associateWith { sample - 60_000L }) { lanes }!!
            assertTrue(WearDirectSet.acknowledge(node, route))
            route.lanes.keys.forEach { assertTrue(WearDirectSet.acceptActivationProof(node, it, route.generation, sample)) }
            assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
            reconcile.invoke(SensorOwnershipRuntime)
            assertTrue(fast.pauseRequested()); assertTrue(healthy.pauseRequested())
            SensorOwnershipRuntime.onPeerReport(stale, node)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(16))
            SensorOwnershipRuntime.onPeerReport(oldPositive, node)
            reconcile.invoke(SensorOwnershipRuntime)
            assertEquals("ordinary generated stale status cannot revoke the requested Direct route", route, WearDirectSet.phoneIntent(node)!!.snapshot)
            assertEquals(12 + one.toByteArray().size, stale.size)
            assertEquals(0x43.toByte(), stale.last())
            assertEquals(Triple(one, false, sample), SensorOwnershipRuntime.decode(stale))
            assertFalse("stale lane falls back", fast.pauseRequested())
            assertTrue("healthy sibling must remain on the selected watch", healthy.pauseRequested())
            assertTrue(WearDirectSet.acquisitionCompleted(node, route))
            // Explicit token-bound Return still revokes the whole desired route,
            // as required by the existing Direct user policy.
            assertTrue(WearDirectSet.returnGlobalForSensor(node, one, route.generation))
            assertFalse(WearDirectSet.phoneIntent(node)!!.snapshot.enabled)
        }.get(5, TimeUnit.SECONDS)
    }

}
