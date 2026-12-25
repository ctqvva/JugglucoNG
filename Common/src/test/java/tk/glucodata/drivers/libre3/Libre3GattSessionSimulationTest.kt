package tk.glucodata.drivers.libre3

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.security.keystore.KeyGenParameterSpec
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.math.BigInteger
import java.security.Key
import java.security.KeyStoreSpi
import java.security.SecureRandom
import java.security.Security
import java.security.Signature
import java.security.cert.Certificate
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.AlgorithmParameterSpec
import java.time.Duration
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import tk.glucodata.Applic
import tk.glucodata.GlucosePoint
import tk.glucodata.HealthConnect
import tk.glucodata.HealthConnectAccess
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.HistoryRepositoryBridge
import tk.glucodata.MainActivity
import tk.glucodata.SensorOwnershipRuntime
import tk.glucodata.SuperGattCallback

/**
 * The real driver over a scripted GATT link to a simulated sensor: connect, discovery, the
 * security CCCDs, full authorization, the data CCCD chain, live readings, the clinical and
 * history requests, a disconnect, and the cached-authorization reconnect. Every byte the driver
 * writes is decoded by the simulated sensor, which answers the way a Libre 3 does (and as the
 * captures in [Libre3CapturedVectorsTest] show). Synthetic keys only; no Android BLE stack.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = Libre3ReviewApplication::class,
    shadows = [Libre3ReviewNatives::class, Libre3PublicationShadow::class, Libre3SimGattShadow::class],
)
class Libre3GattSessionSimulationTest {
    private val sensorId = "0RRC989AQ"
    private val address = "CC:22:DF:B8:F9:58"
    private val pin = Libre3Bytes.parseHex("3225ec72")!!
    private val life = 14_563
    private lateinit var context: Context
    private lateinit var manager: Libre3BleManager
    private lateinit var sim: SimulatedLibre3Sensor
    private val roomWrites = Collections.synchronizedList(mutableListOf<Long>())
    /** Runs on the driver thread inside a Room history write, before it returns. */
    @Volatile private var onRoomStore: (() -> Unit)? = null
    private var oldBridge: Any? = null
    private var oldHealth: Any? = null

    @Before fun setup() {
        Security.insertProviderAt(FakeAndroidKeyStore.Provider(), 1)
        context = RuntimeEnvironment.getApplication()
        Applic.app = context as Applic
        context.getSharedPreferences(Libre3Persistence.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(Libre3Persistence.SETTINGS_PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        Libre3ReviewNatives.reset()
        oldHealth = HealthConnectAccess.get()
        HealthConnectAccess.register(object : HealthConnect {
            override fun start(activity: MainActivity) {}
            override fun stop() {}
            override fun writeAll(sensorPtr: Long, sensorName: String) {}
        })
        oldBridge = HistoryRepositoryAccess::class.java.getDeclaredField("bridge").apply { isAccessible = true }.get(HistoryRepositoryAccess)
        HistoryRepositoryAccess.register(Proxy.newProxyInstance(
            HistoryRepositoryBridge::class.java.classLoader, arrayOf(HistoryRepositoryBridge::class.java),
        ) { _, method, args -> when (method.name) {
            "getHistoryTimestampsForSensorBlocking" -> roomWrites.toLongArray()
            "storeHistoryBatchWithSourceBlocking" -> true.also {
                onRoomStore?.invoke()
                roomWrites.addAll((args!![1] as LongArray).toList())
            }
            "getHistoryForNotificationForSensor" -> emptyList<GlucosePoint>()
            else -> null
        } } as HistoryRepositoryBridge)

        // App identity: scalar 0x4444 and a certificate carrying its public key.
        val identity = Libre3AppIdentity.create("app", ByteArray(30) + byteArrayOf(0x44, 0x44), Libre3Bytes.parseHex(CERT_HEX)!!)
        val json = Libre3AppIdentity.toJson(listOf(identity)).toByteArray()
        Libre3Persistence.installIdentities(context, "sim", Libre3IdentityProvisioning.sha256Hex(json), json, "test")

        wear(life, 20_160)
    }

    /** A sensor that has been worn [lifeCount] minutes of its rated [wearMinutes]. */
    private fun wear(lifeCount: Int, wearMinutes: Int, productType: Int = Libre3SensorRecord.PRODUCT_LIBRE3) {
        if (::manager.isInitialized) runCatching { manager.setPause(true); manager.close() }
        val identity = Libre3AppIdentity.create("app", ByteArray(30) + byteArrayOf(0x44, 0x44), Libre3Bytes.parseHex(CERT_HEX)!!)
        // Life count L is sent as its minute ends, at activation + (L + 1) min: now.
        val start = System.currentTimeMillis() - (lifeCount + 1) * 60_000L
        // Each case is another sensor under the same serial; a sensor's grid is otherwise kept for good.
        Libre3Persistence.removeSensor(context, sensorId)
        context.getSharedPreferences(Libre3Persistence.PREFS_NAME, Context.MODE_PRIVATE).edit().remove("lifeZero.$sensorId").commit()
        Libre3Persistence.saveSensor(context, Libre3SensorRecord(sensorId, address, pin, start, 60, wearMinutes, 0x6f0d8378L, "1.4.2.30", 1, productType))
        sim = SimulatedLibre3Sensor(identity.staticPublicKey, pin, lifeCount)
        Libre3SimGattShadow.sim = sim
        manager = Libre3BleManager(sensorId)
        manager.patchSigningKeys = listOf(Libre3P256.encode(sim.signing.public as ECPublicKey))
        sim.driver = manager
    }

    @After fun cleanup() {
        runCatching { manager.setPause(true); manager.close() }
        Libre3SimGattShadow.sim = null
        HistoryRepositoryAccess::class.java.getDeclaredField("bridge").apply { isAccessible = true }.set(HistoryRepositoryAccess, oldBridge)
        HealthConnectAccess::class.java.getDeclaredField("bridge").apply { isAccessible = true }.set(HealthConnectAccess, oldHealth)
        Security.removeProvider("AndroidKeyStore")
        FakeAndroidKeyStore.keys.clear()
        Applic.app = null
    }

    private fun field(name: String) = Libre3BleManager::class.java.getDeclaredField(name).apply { isAccessible = true }
    private val looper get() = (field("liveHandler").get(manager) as Handler).looper

    /** Runs the driver thread and the simulated sensor's replies until both are quiet. */
    private fun settle() {
        repeat(10_000) {
            shadowOf(looper).idle()
            val next = sim.events.pollFirst() ?: return
            next()
        }
        fail("the simulated link never went quiet")
    }

    private fun advance(ms: Long) {
        shadowOf(looper).idleFor(Duration.ofMillis(ms))
        settle()
    }

    private fun connect(): BluetoothGatt {
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        sim.gatt = gatt
        SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }.set(manager, gatt)
        manager.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        settle()
        advance(300) // discovery waits 250 ms after the link comes up
        return gatt
    }

    private fun lifeTime(lifeCount: Int): Long =
        Libre3Persistence.loadSensor(context, sensorId)!!.startTimeMs + (lifeCount + 1) * 60_000L

    @Test fun onlyRepeatedPeerDropsWithChallengeCommandPendingSuggestAnNfcRescan() {
        val hint = context.getString(tk.glucodata.R.string.libre3_status_rescan_nfc)
        fun drop(status: Int, expected: Boolean) {
            sim.disconnectAtChallengeCommand = status
            connect()
            assertEquals(Libre3BleManager.Phase.IDLE, manager.phase)
            assertEquals(expected, manager.getManagedUiSnapshot(sensorId)!!.recoveryHint == hint)
            assertTrue(reconnectScheduled())
        }
        drop(19, false)
        drop(19, false)
        drop(133, false)
        repeat(3) { drop(19, it == 2) }
        manager.onNfcRecordUpdated()
        settle()
        assertTrue(manager.getManagedUiSnapshot(sensorId)!!.recoveryHint.isEmpty())
        repeat(3) { drop(19, it == 2) }
        sim.disconnectAtChallengeCommand = null
        connect()
        assertEquals(Libre3BleManager.Phase.STREAMING, manager.phase)
        assertTrue(manager.getManagedUiSnapshot(sensorId)!!.recoveryHint.isEmpty())
    }

    @Test fun cachedChallengeDropDoesNotCountTowardFullAuthorizationHint() {
        val gatt = connect()
        manager.onConnectionStateChange(gatt, 19, BluetoothProfile.STATE_DISCONNECTED)
        settle()
        sim.reconnect(nextLife = life + 1, mgdl = 104)
        sim.disconnectAtChallengeCommand = 19
        repeat(3) {
            connect() // One cached attempt, then two full attempts.
            assertTrue(manager.getManagedUiSnapshot(sensorId)!!.recoveryHint.isEmpty())
            assertTrue(reconnectScheduled())
        }
        connect()
        assertTrue(manager.getManagedUiSnapshot(sensorId)!!.recoveryHint.isNotEmpty())
    }

    @Test fun longHistoryReplayKeepsTheLinkAndCommitsLiveMinutesDuringTheTransfer() {
        // The minute stream is current, but the history request starts at minute 5 (#1260).
        field("lastLifeCount").setInt(manager, life - 1)
        sim.answerControls = false
        val gatt = connect()
        assertArrayEquals(Libre3ControlCommand.historicalFrom(5), sim.controls.single())
        repeat(65) { page ->
            advance(1_000)
            sim.sendHistory(65 + page * 30)
            if (page == 59) sim.sendGlucose(life + 1, 104)
            settle()
            if (page == 2) assertTrue(roomWrites.contains(lifeTime(life)))
        }
        assertTrue(roomWrites.contains(lifeTime(life + 1)))
        assertEquals(104f, field("lastReadingMgdl").get(manager) as Float)
        assertFalse(gatt in sim.closed)
        assertEquals(0, Libre3Persistence.getLastHistoricLifeCount(context, sensorId))
        sim.completeControl()
        settle()
        assertEquals((life - 16) / 5 * 5, Libre3Persistence.getLastHistoricLifeCount(context, sensorId))
        assertEquals(Libre3BleManager.Phase.STREAMING, manager.phase)
    }

    @Test fun stalledHistoryLeavesLiveDataRunningAndRetriesOnlyOnAFreshLink() {
        field("lastLifeCount").setInt(manager, life - 1)
        sim.answerControls = false
        val gatt = connect()
        sim.sendHistory(65)
        settle()
        advance(20_000)
        sim.sendHistory(65) // A repeated page is not forward progress.
        sim.sendGlucose(life + 1, 101)
        settle()
        advance(11_000)
        assertFalse(gatt in sim.closed)
        assertNull(field("controlInFlight").get(manager))
        sim.completeControl()
        sim.sendStatus()
        sim.sendGlucose(life + 2, 102)
        settle()
        advance(2_500)
        assertEquals(1, sim.controls.size)
        assertEquals(0, Libre3Persistence.getLastHistoricLifeCount(context, sensorId))
        assertTrue(roomWrites.contains(lifeTime(life + 2)))
        assertEquals(Libre3BleManager.Phase.STREAMING, manager.phase)
        manager.onConnectionStateChange(gatt, 19, BluetoothProfile.STATE_DISCONNECTED)
        settle()
        sim.reconnect(life + 3, 103)
        sim.answerControls = true
        connect()
        assertArrayEquals(Libre3ControlCommand.historicalFrom(5), sim.controls.single())
        assertTrue(Libre3Persistence.getLastHistoricLifeCount(context, sensorId) > 0)
    }

    @Test fun clinicalProgressExtendsOnlyItsOwnDeadlineAndStillAllowsHistory() {
        sim.answerControls = false
        val gatt = connect()
        advance(20_000)
        sim.sendClinical(life - 2)
        settle()
        advance(20_000)
        sim.sendClinical(life - 1)
        sim.completeControl()
        settle()
        assertEquals(2, sim.controls.size)
        advance(20_000)
        sim.sendClinical(life)
        settle()
        advance(11_000)
        assertNull(field("controlInFlight").get(manager))
        assertFalse(gatt in sim.closed)
    }

    @Test fun lateWriteAckCannotStartAbandonedHistoryAndLiveWatchdogStillRuns() {
        // The clinical completion can arrive before Android acknowledges its GATT write.
        sim.holdControlAck = true
        val gatt = connect()
        assertEquals(1, sim.controls.size)
        advance(31_000)
        sim.acknowledgeControl()
        settle()
        assertEquals(1, sim.controls.size)
        assertFalse(gatt in sim.closed)
        advance(270_000)
        assertTrue(gatt in sim.closed)
        assertTrue(reconnectScheduled())
    }

    @Test fun firstPairStreamsBackfillsAndReconnectsWithCachedAuthorization() {
        val gatt = connect()

        // Full authorization, in the order the reference drivers and real sensors use.
        assertEquals(listOf(0x01, 0x02, 0x03, 0x09, 0x0D, 0x0E, 0x11, 0x08), sim.commands)
        assertArrayEquals("the app certificate reached the sensor", Libre3Bytes.parseHex(CERT_HEX), sim.appCertificate)
        assertEquals(Libre3BleManager.Phase.STREAMING, manager.phase)
        assertEquals(98f, field("lastReadingMgdl").get(manager) as Float)
        val cached = Libre3Persistence.loadCachedAuth(context, sensorId)!!
        assertArrayEquals(sim.kAuth, cached.first)
        assertEquals("sim/app", cached.second)
        // The data CCCDs, in the legacy driver's order, every one acknowledged.
        assertEquals(Libre3Gatt.DATA_NOTIFY_ORDER, sim.cccds.drop(Libre3Gatt.SECURITY_NOTIFY_ORDER.size))
        // Patch status asked for the missed minutes and the committed history.
        assertEquals(
            listOf(Libre3ControlCommand.clinicalFrom(life - 360), Libre3ControlCommand.historicalFrom(5)).map(Libre3Bytes::hex),
            sim.controls.map(Libre3Bytes::hex),
        )

        advance(2_500) // backfill flush
        for (minute in listOf(life - 2, life - 1, life)) {
            assertTrue("minute $minute stored", roomWrites.contains(lifeTime(minute)))
        }
        // History sits on the sensor's absolute five-minute grid: the page, the clinical
        // records' committed value and the live frame's committed value all land.
        for (minute in (14_515..14_545 step 5)) assertTrue("history $minute stored", roomWrites.contains(lifeTime(minute)))

        // Link loss, then a reconnect that must reuse the cached kAuth: no certificate exchange.
        manager.onConnectionStateChange(gatt, 19, BluetoothProfile.STATE_DISCONNECTED)
        settle()
        sim.reconnect(nextLife = life + 1, mgdl = 104)
        connect()
        assertEquals(listOf(0x11, 0x08), sim.commands)
        assertEquals(Libre3BleManager.Phase.STREAMING, manager.phase)
        assertEquals(104f, field("lastReadingMgdl").get(manager) as Float)
    }

    /** Nothing on the phone ends a Plus at day 14, nor either model at its rated end: the sensor does. */
    @Test fun readingsCrossDayFourteenAndDayFifteenUntilTheSensorStops() {
        val day = 24 * 60
        for ((wearMinutes, model) in listOf(14 * day to "Libre 3", 15 * day to "Libre 3 Plus")) {
            for (first in listOf(14 * day - 1, 14 * day, 14 * day + 1, 14 * day + 12 * 60 + 1, 15 * day - 1, 15 * day, 15 * day + 1)) {
                val case = "$model at minute $first"
                Libre3ReviewNatives.reset()
                roomWrites.clear()
                wear(first, wearMinutes)
                val gatt = connect()
                advance(2_500)
                assertEquals(case, Libre3BleManager.Phase.STREAMING, manager.phase)
                assertTrue("$case stored", roomWrites.contains(lifeTime(first)))
                assertTrue("$case native", Libre3ReviewNatives.nativeSeconds.contains(lifeTime(first) / 1000L))
                assertEquals(case, wearMinutes / day, Libre3ReviewNatives.wearDays)

                // The sensor reports the end of its rated wear and keeps sending.
                manager.onConnectionStateChange(gatt, 19, BluetoothProfile.STATE_DISCONNECTED)
                settle()
                sim.reconnect(nextLife = first + 1, mgdl = 104)
                sim.errorData = 5
                connect()
                advance(2_500)
                assertEquals(case, Libre3BleManager.Phase.STREAMING, manager.phase)
                assertEquals(case, 104f, field("lastReadingMgdl").get(manager) as Float)
                assertTrue("$case + 1 stored", roomWrites.contains(lifeTime(first + 1)))
                assertFalse(case, Libre3Persistence.isEnded(context, sensorId))

                val snapshot = manager.getManagedUiSnapshot(sensorId)!!
                assertEquals(case, model, snapshot.vendorModel)
                assertEquals(case, "FreeStyle $model", snapshot.displayName)
                assertEquals(case, snapshot.startTimeMs + wearMinutes * 60_000L, snapshot.officialEndMs)
                assertEquals(case, snapshot.officialEndMs, snapshot.expectedEndMs)
            }
        }
    }

    @Test fun repeatedActiveWarningLogsBothLifeCountsAndRawEventWithoutStoppingStream() {
        sim.errorData = 7
        connect()
        sim.sendStatus(life + 1)
        settle()

        assertEquals(Libre3BleManager.Phase.STREAMING, manager.phase)
        val status = field("lastStatus").get(manager) as Libre3PatchStatus
        assertEquals(Libre3PatchStatus.Attention.CHECK_SENSOR, status.attention)
        val trace = tk.glucodata.SensorTraceRing.snapshot()
        for (current in life..life + 1) {
            assertTrue("missing patch status at $current", trace.any {
                it.contains(
                    "$sensorId: status state=4 error=7 life=$current event=7 disconnect=19/0 " +
                        "statusLife=10397 eventDataRaw=224",
                )
            })
        }
    }

    @Test fun onlyAShutDownSensorStopsReconnecting() {
        wear(15 * 24 * 60, 15 * 24 * 60)
        sim.errorData = 6
        connect()
        assertTrue(Libre3Persistence.isEnded(context, sensorId))
        assertFalse(manager.connectDevice(0))
    }

    /** Installed Libre 3 credentials are not Lingo's, and the default download has none for it. */
    @Test fun aLingoWithoutItsOwnIdentityWaitsForAnImport() {
        wear(life, 14 * 24 * 60, Libre3Lingo.PRODUCT_TYPE)
        tk.glucodata.SensorBluetooth.gattcallbacks.add(manager)
        try {
            connect()
            assertTrue("no security command with the wrong identity", sim.commands.isEmpty())
            assertTrue(manager.isWaitingForCredentials())
            assertFalse(manager.isWaitingForDownload())
            assertEquals(context.getString(tk.glucodata.R.string.libre3_status_lingo_identity_missing),
                manager.getManagedUiSnapshot(sensorId)!!.detailedStatus)
            val busy = Libre3Registry::class.java.getDeclaredField("provisioning").apply { isAccessible = true }
                .get(null) as java.util.concurrent.atomic.AtomicBoolean
            assertFalse("no download was started", busy.get())
            assertEquals("Lingo", manager.getManagedUiSnapshot(sensorId)!!.vendorModel)
            // A Libre 3 that waits is still served.
            assertTrue(Libre3Persistence.ensureIdentities(context))
        } finally {
            tk.glucodata.SensorBluetooth.gattcallbacks.remove(manager)
        }
    }

    @Test fun firstAuthorizationUsesOnlyAnEligiblePackagedIdentity() {
        val prefs = context.getSharedPreferences(Libre3Persistence.PREFS_NAME, Context.MODE_PRIVATE)
        val record = Libre3Persistence.loadSensor(context, sensorId)!!
        // Existing imports always win, even when an APK contains the default set.
        assertEquals("sim/app", Libre3Persistence.authorizationSnapshot(context, sensorId).identities.single().label)
        prefs.edit().clear().commit()
        Libre3Persistence.saveSensor(context, record.copy(productType = Libre3Lingo.PRODUCT_TYPE))
        assertTrue(Libre3Persistence.authorizationSnapshot(context, sensorId).identities.isEmpty())
        assertFalse(Libre3Persistence.hasIdentities(context))

        Libre3Persistence.saveSensor(context, record)
        val custom = Libre3IdentitySource.custom("https://example.test/keys", "a".repeat(64))!!
        Libre3Persistence.setCustomIdentitySource(context, custom)
        assertTrue(Libre3Persistence.authorizationSnapshot(context, sensorId).identities.isEmpty())
        Libre3Persistence.setCustomIdentitySource(context, null)

        val first = Libre3Persistence.authorizationSnapshot(context, sensorId)
        if (!tk.glucodata.BuildConfig.LIBRE3_BUNDLED ||
            Libre3Persistence.buildIdentitySource != Libre3IdentityProvisioning.defaultSource) {
            assertTrue(first.identities.isEmpty())
            return
        }
        assertTrue(first.identities.isNotEmpty())
        assertEquals("apk", Libre3Persistence.identityVersions(context).single().origin)
        assertEquals(record, Libre3Persistence.loadSensor(context, sensorId))
        assertEquals(first.identities.map { it.label }, Libre3Persistence.loadIdentities(context).map { it.label })
        Libre3Persistence.clearIdentities(context)
        assertTrue(Libre3Persistence.authorizationSnapshot(context, sensorId).identities.isEmpty())
        assertFalse(Libre3Persistence.ensureIdentities(context))
        val source = Libre3IdentityProvisioning.defaultSource
        assertTrue(Libre3Persistence.provisionIdentities(context, source).isNotEmpty())
        assertFalse(Libre3Persistence.autoProvisionBlocked(context))
        assertEquals("apk", Libre3Persistence.identityVersions(context).single().origin)

        // Fresh NFC setup also installs the pinned asset without a managed sensor record.
        prefs.edit().clear().commit()
        assertTrue(Libre3Persistence.ensureIdentities(context, sensorId, isLingo = false))
        assertEquals("apk", Libre3Persistence.identityVersions(context).single().origin)
    }

    @Test fun credentialsArrivingLaterWakeTheWaitingDriver() {
        tk.glucodata.SensorBluetooth.gattcallbacks.add(manager)
        try {
            // Removed credentials: the handshake stops and waits instead of retrying.
            Libre3Persistence.clearIdentities(context)
            settle()
            connect()
            assertTrue(manager.isWaitingForCredentials())
            assertTrue("no security command without credentials", sim.commands.isEmpty())
            assertEquals(context.getString(tk.glucodata.R.string.libre3_status_identity_missing),
                manager.getManagedUiSnapshot(sensorId)!!.detailedStatus)
            awaitCredentialWorker()

            // Settings (download or file import) installs a set: the driver reconnects by itself.
            val identity = Libre3AppIdentity.create("app", ByteArray(30) + byteArrayOf(0x44, 0x44), Libre3Bytes.parseHex(CERT_HEX)!!)
            val json = Libre3AppIdentity.toJson(listOf(identity)).toByteArray()
            Libre3Persistence.installIdentities(context, "sim2", Libre3IdentityProvisioning.sha256Hex(json), json, "test")
            advance(300)
            assertFalse(manager.isWaitingForCredentials())

            connect()
            assertEquals(listOf(0x01, 0x02, 0x03, 0x09, 0x0D, 0x0E, 0x11, 0x08), sim.commands)
            assertEquals(Libre3BleManager.Phase.STREAMING, manager.phase)
        } finally {
            tk.glucodata.SensorBluetooth.gattcallbacks.remove(manager)
        }
    }

    /**
     * From a tester's trace: the chart asks for every point of a sensor no driver owns (the record
     * the removed driver left), each answer built this snapshot, and each snapshot decrypted the
     * cached kAuth through the Keystore. Thousands of those on the main thread were the ANRs.
     */
    @Test fun askingForTheUiSnapshotNeverTouchesTheKeystore() {
        connect()
        tk.glucodata.SensorBluetooth.gattcallbacks.add(manager)
        try {
            FakeAndroidKeyStore.reads.set(0)
            assertTrue(manager.getManagedUiSnapshot(sensorId)!!.isVendorPaired)
            repeat(3_000) {
                tk.glucodata.drivers.ManagedSensorRuntime.integratesUserCalibration(
                    Libre3IdentityAdapter.legacyNativeName(sensorId), false)
            }
            assertEquals(0, FakeAndroidKeyStore.reads.get())
            Libre3Persistence.clearCachedAuth(context, sensorId)
            assertFalse(manager.getManagedUiSnapshot(sensorId)!!.isVendorPaired)
        } finally {
            tk.glucodata.SensorBluetooth.gattcallbacks.remove(manager)
        }
    }

    /**
     * From the same trace: a link the killed process left up answered service discovery with an
     * empty table, and the driver waited for an NFC scan although the next connection was fine.
     */
    @Test fun anIncompleteServiceDiscoveryIsRetried() {
        sim.emptyDiscoveries = 1
        connect()
        assertTrue(sim.commands.isEmpty())
        assertTrue("the driver reconnects by itself", reconnectScheduled())
        assertTrue("the stale service table is dropped", sim.refreshes > 0)

        connect()
        assertEquals(Libre3BleManager.Phase.STREAMING, manager.phase)
    }

    @Test fun fullAuthorizationReportsWhereThePeerDisconnectedAndHonorsTurbo() {
        // The follow-up on #1252 shows repeated drops without an identity refusal.
        sim.disconnectAfterChallenge = true
        connect()
        assertTrue(sim.priorityRequests.isEmpty())
        assertTrue(tk.glucodata.SensorTraceRing.snapshot().any {
            it.contains("$sensorId: disconnected status=19 in AUTHENTICATING stage=AWAIT_PHASE6_READY pending=none")
        })
        Libre3ReviewNatives.highPriority = true
        connect()
        assertEquals(listOf(BluetoothGatt.CONNECTION_PRIORITY_HIGH), sim.priorityRequests)
        assertEquals(0, field("identityRejections").get(manager))
        assertTrue(reconnectScheduled())
        assertTrue(Libre3Persistence.loadCachedAuth(context, sensorId) == null)

        Libre3ReviewNatives.highPriority = false
        sim.disconnectAfterChallenge = false
        connect()
        assertEquals(BluetoothGatt.CONNECTION_PRIORITY_BALANCED, sim.priorityRequests.last())
        assertEquals(Libre3BleManager.Phase.STREAMING, manager.phase)
    }

    @Test fun priorityRequestFailureDoesNotAbortDiscovery() {
        Libre3ReviewNatives.highPriority = true
        sim.failPriorityRequest = true
        connect()
        assertEquals(listOf(BluetoothGatt.CONNECTION_PRIORITY_HIGH), sim.priorityRequests)
        assertEquals(Libre3BleManager.Phase.STREAMING, manager.phase)
    }

    @Test fun disconnectsDuringCertificateUploadDoNotExhaustTheOnlyIdentity() {
        // #1252: the peer can disconnect before any command or fragment has been acknowledged.
        // Two commands, nine certificate fragments, then CertificateLoadDone.
        for (write in 1..12) {
            sim.disconnectBeforeWriteAck = write
            connect()
            assertEquals("write $write", 0, field("identityRejections").get(manager))
            assertTrue("write $write should retry", reconnectScheduled())
        }
        assertEquals(300_000L, reconnectDelay())
        connect()
        assertEquals(Libre3BleManager.Phase.STREAMING, manager.phase)
        assertEquals(3_000L, reconnectDelay())
    }

    @Test fun onlyPeerDropsAfterCertificateLoadDoneCountTowardsRefusalLimit() {
        sim.disconnectAfterCertificate = 19
        connect()
        assertArrayEquals(Libre3Bytes.parseHex(CERT_HEX), sim.appCertificate)
        assertEquals(1, field("identityRejections").get(manager))
        assertTrue(reconnectScheduled())

        // A new connection must not inherit the previous link's completed write.
        sim.disconnectBeforeWriteAck = 3
        connect()
        assertEquals(1, field("identityRejections").get(manager))
        sim.disconnectAfterCertificate = 133
        connect()
        assertEquals(1, field("identityRejections").get(manager))
        assertTrue(reconnectScheduled())

        sim.disconnectAfterCertificate = 19
        connect()
        assertTrue(field("identityRejected").getBoolean(manager))
        assertFalse(reconnectScheduled())
        manager.softReconnect()
        settle()
        assertFalse(field("identityRejected").getBoolean(manager))
        sim.disconnectAfterCertificate = null
        connect()
        assertEquals(Libre3BleManager.Phase.STREAMING, manager.phase)
    }

    @Test fun startAuthenticationWriteFailuresBackOffWithoutRejectingTheIdentity() {
        sim.failWriteStart = true
        repeat(4) {
            connect()
            assertTrue(reconnectScheduled())
        }
        assertEquals(0, field("identityRejections").get(manager))
        assertEquals(6_000L, reconnectDelay())
        sim.failWriteStart = false
        connect()
        assertEquals(Libre3BleManager.Phase.STREAMING, manager.phase)
    }

    @Test fun repeatedIncompleteDiscoveriesBackOffAndSayWhyButNeverStop() {
        val rejected = context.getString(tk.glucodata.R.string.libre3_status_services_missing)
        sim.emptyDiscoveries = Int.MAX_VALUE
        val delays = (1..14).map { attempt ->
            connect()
            assertTrue("attempt $attempt", reconnectScheduled())
            assertEquals(attempt >= 3, manager.getDetailedBleStatus() == rejected)
            reconnectDelay()
        }
        assertEquals(listOf(3_000L, 3_000L, 3_000L, 6_000L), delays.take(4))
        assertEquals(300_000L, delays.last())

        sim.emptyDiscoveries = 0
        connect()
        assertEquals(Libre3BleManager.Phase.STREAMING, manager.phase)
        assertEquals(3_000L, reconnectDelay())
    }

    /** SensorOwnershipRuntime's own release(serial) and resume(serial, reason). */
    private fun ownership(name: String, vararg args: String) = SensorOwnershipRuntime::class.java.declaredMethods
        .single { it.name == name && it.parameterTypes.toList() == List(args.size) { String::class.java } }
        .apply { isAccessible = true }.invoke(SensorOwnershipRuntime, *args)

    /**
     * Phone/watch ownership hands a streaming sensor to the other device with setPause(true) and
     * disconnect(), and takes it back with setPause(false) and connectDevice(). Android reports the
     * drop late, never, or only once the next GATT exists. Each time the old link is closed with
     * its per-link state, nothing reconnects while the other device holds the sensor, the sensor
     * connects again when taken back, and no late report closes the GATT that replaced it.
     */
    @Test fun aSensorTakenBackFromTheOtherDeviceConnectsAgain() {
        val ownershipExecutor = ReflectionHelpers.getStaticField<ScheduledExecutorService>(
            SensorOwnershipRuntime::class.java, "executor",
        )
        tk.glucodata.SensorBluetooth.gattcallbacks.add(manager)
        try {
            var old = connect()
            var next = life
            for (report in listOf("late", "never", "after the next link")) {
                assertEquals(report, Libre3BleManager.Phase.STREAMING, manager.phase)
                // The live reading queued ownership reconciliation. Run the scripted release
                // after it, on the same executor, then drain the driver's queued teardown.
                ownershipExecutor.submit { ownership("release", sensorId) }.get(5, TimeUnit.SECONDS)
                settle()
                assertTrue("$report: the released link is closed", old in sim.closed)
                assertFalse(report, manager.hasLocallyConnectedGatt())
                assertEquals(report, Libre3BleManager.Phase.IDLE, manager.phase)
                if (report == "late") {
                    manager.onConnectionStateChange(old, 0, BluetoothProfile.STATE_DISCONNECTED)
                    settle()
                }
                assertFalse("$report: nothing reconnects while released", reconnectScheduled())
                assertEquals(report, Libre3BleManager.Phase.IDLE, manager.phase)

                ownership("resume", sensorId, "test")
                settle()
                assertEquals("$report: a connect went out", Libre3BleManager.Phase.CONNECTING, manager.phase)
                sim.reconnect(nextLife = ++next, mgdl = 100 + next - life)
                val current = connect()
                if (report == "after the next link") {
                    manager.onConnectionStateChange(old, 0, BluetoothProfile.STATE_DISCONNECTED)
                    settle()
                }
                assertFalse("$report: the replacement stays open", current in sim.closed)
                assertEquals(report, Libre3BleManager.Phase.STREAMING, manager.phase)
                assertEquals(report, (100 + next - life).toFloat(), field("lastReadingMgdl").get(manager) as Float)
                old = current
            }

            // Paused by something else, the link drops: cleaned up, and nothing reconnects until resumed.
            manager.setPause(true)
            manager.onConnectionStateChange(old, 8, BluetoothProfile.STATE_DISCONNECTED)
            settle()
            assertTrue(old in sim.closed)
            assertEquals(Libre3BleManager.Phase.IDLE, manager.phase)
            assertFalse(reconnectScheduled())
            manager.setPause(false)
            assertTrue(manager.connectDevice(60_000L))
            settle()
            assertEquals(Libre3BleManager.Phase.CONNECTING, manager.phase)
        } finally {
            ownership("resume", sensorId, "test")
            tk.glucodata.SensorBluetooth.gattcallbacks.remove(manager)
        }
    }

    /**
     * The other device hands the sensor back while the driver thread is still writing history to
     * Room: release and resume both land in that write, with nothing run on the driver thread in
     * between. The old link had a backfill request in flight, unanswered, and its timers armed.
     * The connect path itself creates the replacement GATT, and only once the old link's state is
     * gone: the replacement authorizes, asks for its own backfill, outlasts the old request's
     * timeout and the old setup deadline, and late callbacks of the old GATT change nothing.
     */
    @Config(shadows = [Libre3SimDeviceShadow::class])
    @Test fun takingASensorBackWhileHistoryIsSavedStartsTheReplacementClean() {
        tk.glucodata.SensorBluetooth.gattcallbacks.add(manager)
        val oldBlue = tk.glucodata.SensorBluetooth.blueone
        tk.glucodata.SensorBluetooth.blueone = tk.glucodata.SensorBluetooth()
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        try {
            sim.answerControls = false
            val old = connect()
            assertEquals(Libre3BleManager.Phase.STREAMING, manager.phase)
            assertEquals("the old link's backfill request is in flight", 1, sim.controls.size)

            var handedBack: Throwable? = null
            onRoomStore = {
                onRoomStore = null
                // Another thread, as SensorOwnershipRuntime's; this one is busy storing.
                Thread {
                    runCatching {
                        ownership("release", sensorId)
                        ownership("resume", sensorId, "test")
                        // Past the resume's 200 ms connect delay, still inside the write.
                        Thread.sleep(600L)
                    }.onFailure { handedBack = it }
                }.apply { start(); join(10_000L) }
            }
            advance(2_500) // the backfill flush, and with it the release and the resume
            handedBack?.let { throw it }
            assertTrue("the released link is closed", old in sim.closed)

            val deadline = System.currentTimeMillis() + 5_000L
            while (sim.created.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10L)
            assertEquals("one replacement GATT", 1, sim.created.size)
            val replacement = sim.created.single()
            assertTrue(replacement !== old)
            sim.reconnect(nextLife = life + 1, mgdl = 104)
            sim.answerControls = true
            sim.gatt = replacement
            manager.onConnectionStateChange(replacement, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            settle()
            advance(300)
            assertEquals(Libre3BleManager.Phase.STREAMING, manager.phase)
            assertEquals(104f, field("lastReadingMgdl").get(manager) as Float)
            assertEquals("cached authorization on the replacement", listOf(0x11, 0x08), sim.commands)
            assertTrue("the replacement asks for its own backfill", sim.controls.isNotEmpty())

            // Late callbacks of the old GATT.
            val control = BluetoothGattCharacteristic(Libre3Gatt.PATCH_CONTROL, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
            manager.onCharacteristicWrite(old, control, BluetoothGatt.GATT_SUCCESS)
            manager.onCharacteristicChanged(old, control, ByteArray(7))
            manager.onDescriptorWrite(old, BluetoothGattDescriptor(Libre3Gatt.CCCD, 0).also { control.addDescriptor(it) }, 133)
            manager.onServicesDiscovered(old, 129)
            manager.onConnectionStateChange(old, 0, BluetoothProfile.STATE_CONNECTED)
            manager.onConnectionStateChange(old, 19, BluetoothProfile.STATE_DISCONNECTED)
            settle()
            // Past the old request's 30 s timeout and the old link's 60 s setup deadline.
            advance(61_000)
            assertFalse("the replacement stays open", replacement in sim.closed)
            assertEquals(Libre3BleManager.Phase.STREAMING, manager.phase)
            assertTrue(manager.hasLocallyConnectedGatt())
            assertEquals(1, sim.created.size)
        } finally {
            onRoomStore = null
            tk.glucodata.SensorBluetooth.blueone = oldBlue
            ownership("resume", sensorId, "test")
            tk.glucodata.SensorBluetooth.gattcallbacks.remove(manager)
        }
    }

    private val reconnectRunnable get() = field("reconnectRunnable").get(manager) as Runnable
    private fun reconnectScheduled() = (field("liveHandler").get(manager) as Handler).hasCallbacks(reconnectRunnable)
    private fun reconnectDelay() = Libre3BleManager::class.java.getDeclaredMethod("reconnectDelayMs")
        .apply { isAccessible = true }.invoke(manager) as Long

    /** The background download started by the waiting driver; removed credentials end it at once. */
    private fun awaitCredentialWorker() {
        val busy = Libre3Registry::class.java.getDeclaredField("provisioning").apply { isAccessible = true }
            .get(null) as java.util.concurrent.atomic.AtomicBoolean
        val deadline = System.currentTimeMillis() + 5_000L
        while (busy.get()) {
            if (System.currentTimeMillis() > deadline) fail("credential download never finished")
            Thread.sleep(10L)
        }
    }

    companion object {
        /** Certificate whose public key belongs to scalar 0x4444 (also in Libre3FullAuthSimulationTest). */
        val CERT_HEX = "03000102030405060708090a0b0c0d0e0f1000005f92a79201000000000000000004a85b3aad6f3a346d85523141cb434e1caf4c642b2b3cc952cb07a635cb6a1df1bcbdadb66bae8eb25eca92f8b08b67be02cc736150dd7ffcd3f019c875f9ffde" + "0".repeat(128)
    }
}

/** A Libre 3 on the other end of the link. Replies are queued as GATT callbacks for [settle]. */
class SimulatedLibre3Sensor(private val appStaticPub: ByteArray, private val pin: ByteArray, private var life: Int) {
    val events = ConcurrentLinkedDeque<() -> Unit>()
    lateinit var driver: Libre3BleManager
    lateinit var gatt: BluetoothGatt
    val signing = Libre3P256.generateKeyPair()
    private val static = Libre3P256.generateKeyPair()
    private val ephemeral = Libre3P256.generateKeyPair()
    private val r1 = ByteArray(16) { (0xA0 + it).toByte() }
    private val nonce5 = ByteArray(7) { (0xB1 + it).toByte() }
    private val nonce6 = ByteArray(7) { (0xC1 + it).toByte() }
    private val kEnc = ByteArray(16) { (0x10 + it).toByte() }
    private val ivEnc = ByteArray(8) { (0x30 + it).toByte() }
    private val session = Libre3DataPlaneSession(kEnc, ivEnc)
    private var liveMgdl = 98
    var disconnectAtChallengeCommand: Int? = null
    var kAuth: ByteArray? = null
    var appCertificate: ByteArray? = null
    val commands = mutableListOf<Int>()
    val cccds = mutableListOf<UUID>()
    val controls = mutableListOf<ByteArray>()
    private val certWrites = mutableListOf<ByteArray>()
    private val challengeWrites = mutableListOf<ByteArray>()
    private var inbound = 1

    /** Discoveries that still find none of the sensor's services. */
    var emptyDiscoveries = 0
    var disconnectBeforeWriteAck = 0
    var failWriteStart = false
    var disconnectAfterCertificate: Int? = null
    var disconnectAfterChallenge = false
    val priorityRequests = mutableListOf<Int>()
    var failPriorityRequest = false
    var errorData = 0
    var refreshes = 0
    /** Every GATT the connect path created (Libre3SimDeviceShadow). */
    val created: MutableList<BluetoothGatt> = Collections.synchronizedList(mutableListOf())
    /** False: requests are recorded and left unanswered. */
    @Volatile var answerControls = true
    var holdControlAck = false
    /** Every GATT the driver closed. */
    val closed: MutableSet<BluetoothGatt> = Collections.newSetFromMap(java.util.IdentityHashMap())
    fun discover() { hidden = emptyDiscoveries > 0; if (hidden) emptyDiscoveries-- }
    private var hidden = false
    fun service(id: UUID): BluetoothGattService? = services[id].takeUnless { hidden }

    val services: Map<UUID, BluetoothGattService> = mapOf(
        Libre3Gatt.DATA_SERVICE to service(Libre3Gatt.DATA_SERVICE, Libre3Gatt.DATA_NOTIFY_ORDER),
        Libre3Gatt.SECURITY_SERVICE to service(Libre3Gatt.SECURITY_SERVICE, Libre3Gatt.SECURITY_NOTIFY_ORDER),
    )

    private fun service(id: UUID, chars: List<UUID>) = BluetoothGattService(id, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
        chars.forEach { c ->
            addCharacteristic(BluetoothGattCharacteristic(c,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_WRITE).apply {
                addDescriptor(BluetoothGattDescriptor(Libre3Gatt.CCCD, BluetoothGattDescriptor.PERMISSION_WRITE))
            })
        }
    }

    private fun characteristic(id: UUID) = services.values.firstNotNullOf { it.getCharacteristic(id) }

    fun reconnect(nextLife: Int, mgdl: Int) {
        life = nextLife
        liveMgdl = mgdl
        commands.clear(); cccds.clear(); controls.clear(); certWrites.clear(); challengeWrites.clear()
    }

    private fun notify(id: UUID, value: ByteArray) {
        val ch = characteristic(id)
        events += { driver.onCharacteristicChanged(gatt, ch, value) }
    }

    /** Security messages arrive as `seq || up to 19 bytes`. */
    private fun notifyMessage(id: UUID, message: ByteArray) =
        (message.indices step 19).forEachIndexed { seq, off ->
            notify(id, byteArrayOf(seq.toByte()) + message.copyOfRange(off, minOf(off + 19, message.size)))
        }

    private fun reassemble(frags: List<ByteArray>) = frags.fold(ByteArray(0)) { acc, f -> acc + f.copyOfRange(2, 20) }

    private fun raw32(v: BigInteger) = v.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it }

    private fun certificate(): ByteArray {
        val body = byteArrayOf(0x01) + ByteArray(10) { it.toByte() } + Libre3P256.encode(static.public as ECPublicKey)
        val der = Signature.getInstance("SHA256withECDSA").run { initSign(signing.private); update(body); sign() }
        var i = 2
        val rLen = der[i + 1].toInt(); val r = BigInteger(1, der.copyOfRange(i + 2, i + 2 + rLen)); i += 2 + rLen
        val sLen = der[i + 1].toInt(); val s = BigInteger(1, der.copyOfRange(i + 2, i + 2 + sLen))
        return body + raw32(r) + raw32(s)
    }

    fun onCccd(id: UUID, gattDescriptor: BluetoothGattDescriptor) {
        cccds += id
        events += { driver.onDescriptorWrite(gatt, gattDescriptor, BluetoothGatt.GATT_SUCCESS) }
        // The sensor streams once the last data CCCD is freshly enabled.
        if (id == Libre3Gatt.PATCH_STATUS) {
            sendGlucose(life, liveMgdl)
            sendStatus()
        }
    }

    fun sendStatus(currentLife: Int = life) {
        val status = Libre3Bytes.parseHex("9d280000e0000704e4381300")!!
        Libre3Bytes.putU16le(status, 2, errorData)
        Libre3Bytes.putU16le(status, 8, currentLife)
        notify(Libre3Gatt.PATCH_STATUS, session.encryptInbound(Libre3Channel.PATCH_STATUS, status, inbound++))
    }

    fun sendGlucose(lifeCount: Int, mgdl: Int) {
        val p = Libre3Bytes.parseHex("e3386200d6ff0000f023d1386c000b62006c00200a9e03113d03100000")!!
        Libre3Bytes.putU16le(p, 0, lifeCount)
        Libre3Bytes.putU16le(p, 2, mgdl)
        Libre3Bytes.putU16le(p, 10, (lifeCount - 18) / 5 * 5) // committed history, on the 5-minute grid
        Libre3Bytes.putU16le(p, 15, mgdl)
        val frame = session.encryptInbound(Libre3Channel.GLUCOSE_DATA, p, inbound++)
        notify(Libre3Gatt.GLUCOSE_DATA, frame.copyOfRange(0, 15))
        notify(Libre3Gatt.GLUCOSE_DATA, frame.copyOfRange(15, frame.size))
    }

    fun onWrite(id: UUID, value: ByteArray) {
        if (disconnectBeforeWriteAck > 0 && --disconnectBeforeWriteAck == 0) {
            events += { driver.onConnectionStateChange(gatt, 19, BluetoothProfile.STATE_DISCONNECTED) }
            return
        }
        val ch = characteristic(id)
        if (id == Libre3Gatt.SEC_COMMAND_RESPONSE && value.singleOrNull()?.toInt() == 0x08) {
            disconnectAtChallengeCommand?.let { status ->
                events += { driver.onConnectionStateChange(gatt, status, BluetoothProfile.STATE_DISCONNECTED) }
                return
            }
        }
        if (id != Libre3Gatt.PATCH_CONTROL || !holdControlAck) {
            events += { driver.onCharacteristicWrite(gatt, ch, BluetoothGatt.GATT_SUCCESS) }
        }
        when (id) {
            Libre3Gatt.SEC_CERT_DATA -> certWrites += value
            Libre3Gatt.SEC_CHALLENGE_DATA -> challengeWrites += value
            Libre3Gatt.SEC_COMMAND_RESPONSE -> onCommand(value[0].toInt() and 0xFF)
            Libre3Gatt.PATCH_CONTROL -> onControl(value)
            else -> error("write to ${id}")
        }
    }

    private fun onCommand(cmd: Int) {
        commands += cmd
        val response = Libre3Gatt.SEC_COMMAND_RESPONSE
        when (cmd) {
            0x01, 0x02, 0x0D -> certWrites.clear()
            0x03 -> {
                appCertificate = reassemble(certWrites).copyOf(162)
                certWrites.clear()
                disconnectAfterCertificate?.let { status ->
                    events += { driver.onConnectionStateChange(gatt, status, BluetoothProfile.STATE_DISCONNECTED) }
                    return
                }
                notify(response, byteArrayOf(0x04))
            }
            0x09 -> {
                notify(response, byteArrayOf(0x0A, 140.toByte()))
                notifyMessage(Libre3Gatt.SEC_CERT_DATA, certificate())
            }
            0x0E -> {
                val phoneEphemeral = reassemble(certWrites).copyOf(65)
                val ze = Libre3P256.ecdh(ephemeral.private as ECPrivateKey, Libre3P256.publicKey(phoneEphemeral))
                val zs = Libre3P256.ecdh(static.private as ECPrivateKey, Libre3P256.publicKey(appStaticPub))
                kAuth = Libre3Auth.deriveAuthKey(ze, zs)
                notify(response, byteArrayOf(0x0F, 65))
                notifyMessage(Libre3Gatt.SEC_CERT_DATA, Libre3P256.encode(ephemeral.public as ECPublicKey))
            }
            0x11 -> {
                challengeWrites.clear()
                notify(response, byteArrayOf(0x08, 23))
                notifyMessage(Libre3Gatt.SEC_CHALLENGE_DATA, r1 + nonce5)
            }
            0x08 -> {
                if (disconnectAfterChallenge) {
                    events += { driver.onConnectionStateChange(gatt, 19, BluetoothProfile.STATE_DISCONNECTED) }
                    return
                }
                val key = kAuth ?: error("phase 5 before any kAuth")
                val pt = Libre3AesCcm(key).decrypt(nonce5, reassemble(challengeWrites).copyOf(40), 4)
                check(pt.copyOfRange(0, 16).contentEquals(r1)) { "R1 not echoed" }
                check(pt.copyOfRange(32, 36).contentEquals(pin)) { "BLE PIN mismatch" }
                val r2 = pt.copyOfRange(16, 32)
                notify(response, byteArrayOf(0x08, 67))
                notifyMessage(Libre3Gatt.SEC_CHALLENGE_DATA, Libre3AesCcm(key).encrypt(nonce6, r2 + r1 + kEnc + ivEnc, 4) + nonce6)
            }
            else -> error("unknown security command %02x".format(cmd))
        }
    }

    fun acknowledgeControl() {
        driver.onCharacteristicWrite(gatt, characteristic(Libre3Gatt.PATCH_CONTROL), BluetoothGatt.GATT_SUCCESS)
    }

    private fun onControl(frame: ByteArray) {
        val seq = Libre3Bytes.u16le(frame, frame.size - 2)
        val plaintext = Libre3AesCcm(kEnc).decrypt(session.nonce(seq, 0), frame.copyOf(frame.size - 2), 4)
        controls += plaintext
        if (!answerControls) return
        when (plaintext[1].toInt()) {
            0x01 -> for (minute in listOf(life - 2, life - 1)) sendClinical(minute)
            0x00 -> sendHistory((life - 45) / 5 * 5)
        }
        completeControl()
    }

    fun sendClinical(minute: Int) {
        val rec = ByteArray(Libre3ClinicalRecord.SIZE)
        Libre3Bytes.putU16le(rec, 0, minute)
        Libre3Bytes.putU16le(rec, 10, 100 + (life - minute))
        Libre3Bytes.putU16le(rec, 12, 100)
        notify(Libre3Gatt.CLINICAL_DATA, session.encryptInbound(Libre3Channel.CLINICAL_DATA, rec, inbound++))
    }

    fun sendHistory(first: Int) {
        val page = ByteArray(14)
        Libre3Bytes.putU16le(page, 0, first)
        for (i in 0 until 6) Libre3Bytes.putU16le(page, 2 + i * 2, 110 + i)
        notify(Libre3Gatt.HISTORIC_DATA, session.encryptInbound(Libre3Channel.HISTORIC_DATA, page, inbound++))
    }

    fun completeControl() {
        notify(Libre3Gatt.PATCH_CONTROL, session.encryptInbound(Libre3Channel.PATCH_CONTROL, ByteArray(7), inbound++))
    }
}

/** The connect path's GATT: what Android's connectGatt returns, recorded by the simulated sensor. */
@Implements(BluetoothDevice::class)
class Libre3SimDeviceShadow : org.robolectric.shadows.ShadowBluetoothDevice() {
    @Implementation
    public override fun connectGatt(context: Context, autoConnect: Boolean, callback: android.bluetooth.BluetoothGattCallback, transport: Int): BluetoothGatt =
        Shadow.newInstanceOf(BluetoothGatt::class.java).also { Libre3SimGattShadow.sim?.created?.add(it) }
}

/** The driver's BluetoothGatt, wired to [Libre3SimGattShadow.sim] instead of a radio. */
@Implements(value = BluetoothGatt::class, callThroughByDefault = false)
class Libre3SimGattShadow {
    companion object {
        @Volatile var sim: SimulatedLibre3Sensor? = null
    }

    @RealObject private lateinit var real: BluetoothGatt

    @Implementation fun getService(uuid: UUID): BluetoothGattService? = sim?.service(uuid)
    @Implementation fun discoverServices(): Boolean {
        val s = sim ?: return false
        s.discover()
        s.events += { s.driver.onServicesDiscovered(real, BluetoothGatt.GATT_SUCCESS) }
        return true
    }
    @Implementation fun refresh(): Boolean { sim?.let { it.refreshes++ }; return true }
    @Implementation fun setCharacteristicNotification(c: BluetoothGattCharacteristic, enable: Boolean): Boolean = true
    @Implementation fun writeDescriptor(d: BluetoothGattDescriptor): Boolean {
        sim?.onCccd(d.characteristic.uuid, d) ?: return false
        return true
    }
    @Suppress("DEPRECATION")
    @Implementation fun writeCharacteristic(c: BluetoothGattCharacteristic): Boolean {
        if (sim?.failWriteStart == true) return false
        sim?.onWrite(c.uuid, c.value.copyOf()) ?: return false
        return true
    }
    @Implementation fun getDevice(): BluetoothDevice = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("CC:22:DF:B8:F9:58")
    @Implementation fun connect(): Boolean = true
    @Implementation fun disconnect() {}
    @Implementation fun close() { sim?.closed?.add(real) }
    @Implementation fun readRemoteRssi(): Boolean = true
    @Implementation fun requestConnectionPriority(priority: Int): Boolean {
        val sensor = sim ?: return false
        sensor.priorityRequests += priority
        if (sensor.failPriorityRequest) throw SecurityException()
        return true
    }
}

/** Robolectric has no AndroidKeyStore; this stands in for it with ordinary in-memory AES keys. */
object FakeAndroidKeyStore {
    val keys = ConcurrentHashMap<String, Key>()
    val reads = java.util.concurrent.atomic.AtomicInteger()

    class Store : KeyStoreSpi() {
        override fun engineGetKey(alias: String, password: CharArray?): Key? = keys[alias].also { reads.incrementAndGet() }
        override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
        override fun engineGetCertificate(alias: String?): Certificate? = null
        override fun engineGetCreationDate(alias: String?): Date? = null
        override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<out Certificate>?) { keys[alias] = key }
        override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) = throw UnsupportedOperationException()
        override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = throw UnsupportedOperationException()
        override fun engineDeleteEntry(alias: String) { keys.remove(alias) }
        override fun engineAliases(): Enumeration<String> = Collections.enumeration(keys.keys.toList())
        override fun engineContainsAlias(alias: String): Boolean = keys.containsKey(alias)
        override fun engineSize(): Int = keys.size
        override fun engineIsKeyEntry(alias: String): Boolean = keys.containsKey(alias)
        override fun engineIsCertificateEntry(alias: String?): Boolean = false
        override fun engineGetCertificateAlias(cert: Certificate?): String? = null
        override fun engineStore(stream: OutputStream?, password: CharArray?) {}
        override fun engineLoad(stream: InputStream?, password: CharArray?) {}
    }

    class Generator : KeyGeneratorSpi() {
        private var alias = ""
        override fun engineInit(random: SecureRandom?) {}
        override fun engineInit(params: AlgorithmParameterSpec?, random: SecureRandom?) {
            alias = (params as KeyGenParameterSpec).keystoreAlias
        }
        override fun engineInit(keysize: Int, random: SecureRandom?) {}
        override fun engineGenerateKey(): SecretKey =
            SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES").also { keys[alias] = it }
    }

    class Provider : @Suppress("DEPRECATION") java.security.Provider("AndroidKeyStore", 1.0, "in-memory AndroidKeyStore for tests") {
        init {
            put("KeyStore.AndroidKeyStore", Store::class.java.name)
            put("KeyGenerator.AES", Generator::class.java.name)
        }
    }
}
