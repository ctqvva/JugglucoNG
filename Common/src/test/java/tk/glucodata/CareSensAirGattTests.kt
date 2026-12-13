package tk.glucodata

import android.app.AlarmManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowBluetoothDevice
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.util.ReflectionHelpers
import tk.glucodata.drivers.caresens.CareSensAirEngine
import tk.glucodata.drivers.caresens.CareSensAirFactoryConfig
import tk.glucodata.drivers.caresens.CareSensAirJournal
import tk.glucodata.drivers.caresens.CareSensAirOutput
import tk.glucodata.drivers.caresens.CareSensAirProtocol
import tk.glucodata.drivers.caresens.CareSensAirVersion
import tk.glucodata.drivers.caresens.littleEndian
import tk.glucodata.drivers.caresens.wireBytes

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = CareSensTestApplication::class,
    shadows = [CareSensNativeShadow::class, CareSensGattShadow::class, CareSensLiveShadow::class,
        CareSensDeviceShadow::class, CareSensRoomShadow::class],
)
class CareSensAirGattTests {
    @get:Rule val folder = TemporaryFolder()
    private val retryDelays = LinkedBlockingQueue<Long>()
    private val reconnects = LinkedBlockingQueue<CareSensAirGattCallback>()
    private val automaticPeer = AtomicReference<Peer?>()
    private val handshakePauses = AtomicInteger()
    @Volatile private var clockOffset = 0L
    private val worker = object : ScheduledThreadPoolExecutor(1) {
        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            val millis = unit.toMillis(delay)
            if (millis == 100L) handshakePauses.incrementAndGet()
            val retry = millis in setOf(5_000L, 10_000L, 20_000L, 40_000L, 80_000L, 60_000L, 300_000L)
                || millis in 100_000L..299_000L
            if (retry) retryDelays.add(millis)
            return super.schedule(command, if (retry && millis != 5_000L) 80 else millis, TimeUnit.MILLISECONDS)
        }
    }
    private var engineOpens = 0
    @Volatile private var failingSequence: Int? = null
    @Volatile private var beforeCompute: (Int) -> Unit = {}
    private lateinit var directory: File
    private lateinit var driver: CareSensAirGattCallback
    private lateinit var peer: Peer

    @Before
    fun setUp() {
        Applic.app = RuntimeEnvironment.getApplication() as Applic
        SystemClock.setCurrentTimeMillis(1_709_726_400_000L)
        CareSensNativeShadow.qrSerial = "SYNTHETIC123"
        CareSensNativeShadow.address = null
        CareSensNativeShadow.alarmClock = false
        CareSensNativeShadow.start = 0L
        CareSensNativeShadow.existingStart = 0L
        CareSensNativeShadow.existingTail = 0
        CareSensNativeShadow.errors.clear()
        CareSensNativeShadow.checkpoint = null
        CareSensNativeShadow.writes.clear()
        CareSensNativeShadow.historyWrites.clear()
        CareSensLiveShadow.deliveries.clear()
        CareSensLiveShadow.reportLocalReadings = false
        CareSensRoomShadow.windows.clear()
        directory = folder.newFolder()
        driver = newDriver()
        peer = Peer()
    }

    @After
    fun tearDown() {
        SensorBluetooth.gattcallbacks.remove(driver)
        SensorBluetooth.blueone = null
        driver.free()
        worker.shutdownNow()
        worker.awaitTermination(3, TimeUnit.SECONDS)
    }

    @Test
    fun normalSensorSelectionAuthenticatesWithFullQrSerialFromShortCallbackName() {
        driver.free()
        driver = SensorBluetooth().getGattCallback("YNTHETIC123", 1L) as CareSensAirGattCallback
        peer = Peer(bonded = true)
        peer.register(unused = true, serial = "SYNTHETIC123\u0000")
        peer.authenticate()
        peer.expectWrite(wireBytes("c00200000000"))
        assertEquals(ADDRESS, CareSensNativeShadow.address)
    }

    @Test
    fun shortCallbackNameAloneCannotVerifyATransmitter() {
        peer.connect()
        peer.verify("YNTHETIC123")
        peer.expectEvent("close")
        assertNull(CareSensNativeShadow.address)
        assertTrue(driver.matchDeviceName("CSAir C123", ADDRESS))
    }

    @Test
    fun missingQrSerialDoesNotRejectOrBindTheCandidate() {
        CareSensNativeShadow.qrSerial = null
        peer.connect()
        peer.verify("SYNTHETIC123")
        peer.expectEvent("close")
        assertNull(CareSensNativeShadow.address)
        assertTrue(driver.matchDeviceName("CSAir C123", ADDRESS))
    }

    @Test
    fun activationPairsAndPublishesAndRestartRequestsOnlyMissingRecords() {
        peer.connect()
        peer.verify("SYNTHETIC123")
        drain()
        assertEquals(ADDRESS, CareSensNativeShadow.address)
        peer.software()
        peer.subscribe("c4dec61c")
        peer.expectWrite(CareSensAirProtocol.registerApp(true))
        peer.notify("c4dec61c", CareSensAirProtocol.registerApp(false))
        drain()
        assertTrue(driver.pairingRequest())
        assertArrayEquals(PIN, Shadows.shadowOf(peer.device).pin)
        Shadows.shadowOf(peer.device).setBondState(BluetoothDevice.BOND_BONDED)
        driver.bonded()

        peer.startSensor()
        peer.notify("c4de9b74", wireBytes("c4010100"))
        peer.expectWrite(wireBytes("c501"))
        peer.reading(1)
        peer.expectEvent("close")
        assertEquals(listOf(Triple(1, 101, true)), CareSensNativeShadow.writes.toList())

        driver.free()
        driver = newDriver()
        peer = Peer(bonded = true)
        peer.connect()
        peer.verify("SYNTHETIC123")
        peer.software()
        peer.subscribe("c4dec61c")
        peer.expectWrite(CareSensAirProtocol.registerApp(false))
        peer.notify("c4dec61c", CareSensAirProtocol.registerApp(false))
        peer.authenticate()
        peer.expectWrite(wireBytes("c40101000000"))
        peer.notify("c4de9b74", wireBytes("c4010200"))
        peer.expectWrite(wireBytes("c501"))
        peer.reading(2)
        peer.reading(3)
        peer.expectEvent("close")
        assertEquals(
            listOf(Triple(1, 101, true), Triple(2, 102, false), Triple(3, 103, true)),
            CareSensNativeShadow.writes.toList(),
        )
    }

    @Test
    fun wireCommandsAcrossActivationAndRestartMatchLegacyProtocol() {
        fun receiveBatch(cursor: Int) {
            peer.notify("c4de9b74", wireBytes("c4010200"))
            peer.expectWrite(CareSensAirProtocol.requestRecordCount())
            peer.reading(cursor + 1)
            peer.reading(cursor + 2)
            peer.expectEvent("close")
        }
        peer = Peer(bonded = true)
        peer.register(unused = true)
        peer.authenticate()
        peer.expectWrite(wireBytes("c00200000000"))
        peer.startInfo()
        peer.expectWrite(wireBytes("c201"))
        peer.factory(full = true)
        peer.expectWrite(wireBytes("c40100000000"))
        receiveBatch(0)

        restartAtCursor(2)
        receiveBatch(2)
        assertEquals(listOf(1, 2, 3, 4), CareSensNativeShadow.writes.map { it.first })
    }

    @Test
    fun restartDeliversOnlyTheNewestPendingFreshReadingOnce() {
        peer = Peer(bonded = true)
        peer.register(unused = true)
        peer.startSensor()
        peer.notify("c4de9b74", wireBytes("c4010300"))
        peer.expectWrite(wireBytes("c501"))
        peer.reading(1, timestamp = System.currentTimeMillis() / 1_000 - 900)
        peer.reading(2)
        drain()
        assertEquals(listOf(Triple(1, 101, false)), CareSensNativeShadow.writes.toList())
        assertTrue(CareSensLiveShadow.deliveries.isEmpty())

        restartAtCursor(2)
        assertEquals(listOf(1_020L), CareSensLiveShadow.deliveries.toList())
        assertEquals(Triple(2, 102, true), CareSensNativeShadow.writes.last())

        restartAtCursor(2)
        assertEquals(listOf(1_020L), CareSensLiveShadow.deliveries.toList())
        assertEquals(Triple(2, 102, true), CareSensNativeShadow.writes.last())
    }

    @Test
    fun anExpiredPendingReadingRestoresAsHistory() {
        peer = Peer(bonded = true)
        peer.register(unused = true)
        peer.startSensor()
        peer.notify("c4de9b74", wireBytes("c4010200"))
        peer.expectWrite(wireBytes("c501"))
        peer.reading(1, timestamp = System.currentTimeMillis() / 1_000 - 900)
        drain()
        assertTrue(CareSensNativeShadow.writes.isEmpty())

        restartAtCursor(1)
        assertEquals(listOf(Triple(1, 101, false)), CareSensNativeShadow.writes.toList())
        assertTrue(CareSensLiveShadow.deliveries.isEmpty())
    }

    @Test
    fun interruptedPublicationRecoversTheDurableTailBeforeRequestingNewRecords() {
        peer = Peer(bonded = true)
        peer.register(unused = true)
        peer.startSensor()
        peer.notify("c4de9b74", wireBytes("c4010300"))
        peer.expectWrite(wireBytes("c501"))
        peer.reading(1)
        drain()
        val computing = CountDownLatch(1)
        val resume = CountDownLatch(1)
        beforeCompute = { sequence ->
            if (sequence == 2) {
                computing.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
            }
        }
        try {
            peer.reading(2)
            assertTrue(computing.await(5, TimeUnit.SECONDS))
            driver.closeGattTransport()
            peer.expectEvent("close")
        } finally {
            beforeCompute = {}
            resume.countDown()
        }
        drain()
        assertTrue(CareSensNativeShadow.writes.isEmpty())

        connectAtCursor(2)
        assertEquals(2, engineOpens)
        assertEquals(listOf(Triple(1, 101, false), Triple(2, 102, true)), CareSensNativeShadow.writes.toList())
        assertEquals(listOf(1_020L), CareSensLiveShadow.deliveries.toList())
    }

    @Test
    fun overdueEmptyBatchesRequestEarlierWithoutRewindingTheDurableCursor() {
        peer = Peer(bonded = true)
        peer.register(unused = true)
        peer.startSensor()
        peer.notify("c4de9b74", wireBytes("c4010300"))
        peer.expectWrite(wireBytes("c501"))
        val overdue = System.currentTimeMillis() / 1_000 - 900
        (1..3).forEach { peer.reading(it, overdue) }
        peer.expectEvent("close")

        fun emptyBatch() {
            peer.notify("c4de9b74", wireBytes("c4010000"))
            peer.expectWrite(wireBytes("c501"))
            peer.expectEvent("close")
        }
        connectAtCursor(3)
        emptyBatch()
        connectAtCursor(2)
        emptyBatch()
        connectAtCursor(1)
        emptyBatch()
        connectAtCursor(1)
        peer.notify("c4de9b74", wireBytes("c4010300"))
        peer.expectWrite(wireBytes("c501"))
        peer.reading(2, overdue)
        peer.reading(3, overdue)
        peer.reading(4)
        peer.expectEvent("close")
        assertEquals(listOf(1, 2, 3, 4), CareSensNativeShadow.writes.map { it.first })
        assertEquals(1, engineOpens)
        connectAtCursor(4)
        emptyBatch()
        connectAtCursor(4) // An empty reply before the next record is due is normal.
    }

    @Test
    fun aWithheldBatchTailPreventsRestartFromPublishingAnEarlierFreshReading() {
        peer = Peer(bonded = true)
        peer.register(unused = true)
        peer.startSensor()
        peer.notify("c4de9b74", wireBytes("c4010300"))
        peer.expectWrite(wireBytes("c501"))
        peer.reading(1)
        peer.reading(2, deviceError = 1)
        drain()

        restartAtCursor(2)
        assertTrue(CareSensLiveShadow.deliveries.isEmpty())
        assertEquals(listOf(Triple(1, 101, false)), CareSensNativeShadow.writes.toList())
    }

    @Test
    fun migrationWithoutCheckpointReplaysFromOneAndKeepsExistingReadings() {
        val start = System.currentTimeMillis() / 1_000 - 1_800
        CareSensNativeShadow.existingStart = start
        CareSensNativeShadow.existingTail = 2
        peer = Peer(bonded = true)
        peer.register(unused = false)
        peer.startSensor()
        peer.notify("c4de9b74", wireBytes("c4010400"))
        peer.expectWrite(wireBytes("c501"))
        peer.reading(1)
        peer.reading(1)
        peer.reading(3) // An incomplete replay must reconnect at 1, with neither publication nor history changes.
        peer.expectEvent("close")
        assertEquals(start, CareSensNativeShadow.start)
        assertTrue(CareSensNativeShadow.writes.isEmpty())

        peer = Peer(bonded = true)
        peer.register(unused = false)
        peer.authenticate()
        peer.expectWrite(CareSensAirProtocol.requestRecords(1))
        peer.notify("c4de9b74", wireBytes("c4010200"))
        peer.expectWrite(wireBytes("c501"))
        peer.reading(2)
        peer.reading(3)
        peer.expectEvent("close")
        assertEquals(listOf(Triple(3, 103, true)), CareSensNativeShadow.writes.toList())

        restartAtCursor(3)
        assertEquals(listOf(Triple(3, 103, true)), CareSensNativeShadow.writes.toList())
    }

    private fun restartAtCursor(cursor: Int) {
        driver.free()
        driver = newDriver()
        connectAtCursor(cursor)
    }

    private fun connectAtCursor(cursor: Int) {
        peer = Peer(bonded = true)
        peer.register(unused = false)
        peer.authenticate()
        peer.expectWrite(CareSensAirProtocol.requestRecords(cursor.toLong()))
    }

    @Test
    fun aSuffixMatchWithTheWrongSerialCannotBindOrPair() {
        peer.connect()
        assertTrue(driver.matchDeviceName("CSAir C123", ADDRESS))
        peer.verify("XYNTHETIC123")
        peer.expectEvent("close")
        assertNull(CareSensNativeShadow.address)
        assertNull(driver.mActiveBluetoothDevice)
        assertFalse(driver.matchDeviceName("CSAir C123", ADDRESS))
        assertEquals(false, driver.pairingRequest())
    }

    @Test
    fun failedKeyCheckRetiresTheBondForNextConnection() {
        peer = Peer(bonded = true)
        peer.register(unused = true)
        peer.authenticate(keyCheckResult = 0)
        peer.expectEvent("close")
        assertEquals(BluetoothDevice.BOND_NONE, peer.device.bondState)

        val reconnect = Peer()
        reconnect.register(unused = false)
        drain()
        assertTrue(driver.pairingRequest())
        assertArrayEquals(PIN, Shadows.shadowOf(reconnect.device).pin)
    }

    @Test
    fun rejectedUnusedRegistrationRetriesAsAnExistingSensor() {
        peer = Peer(bonded = true)
        peer.register(unused = true, status = 1)
        peer.expectEvent("close")
        assertFalse(File(directory, "registered").exists())

        peer = Peer(bonded = true)
        peer.register(unused = false)
        peer.startSensor()
        assertTrue(File(directory, "registered").exists())
    }

    @Test
    fun registrationAndBondedDataSubscriptionsUseTheLegacyPauses() {
        peer = Peer(bonded = true)
        peer.connect()
        peer.verify("SYNTHETIC123")
        peer.software()
        peer.subscribe("c4dec61c")
        peer.expectWrite(CareSensAirProtocol.registerApp(true))
        assertEquals(2, handshakePauses.get()) // One before subscribing and one before writing.
        peer.notify("c4dec61c", CareSensAirProtocol.registerApp(false))
        peer.subscribe("c4de9b74")
        assertEquals(3, handshakePauses.get())
    }

    @Test
    fun schedulesAutomaticRecoveryOnTheSameAddressAfterMissingService() {
        CareSensNativeShadow.address = ADDRESS
        val recovered = Peer(bonded = true)
        automaticPeer.set(recovered)
        peer = Peer(missing = "c4de9ee4")
        peer.connect(expected = "close")
        assertTrue(driver.matchDeviceName("CSAir C123", ADDRESS))
        assertEquals(ADDRESS, CareSensNativeShadow.address)

        // The simulated radio is started by the scheduled production reconnect, not by the test.
        assertEquals(driver, reconnects.poll(8, TimeUnit.SECONDS))
        assertTrue(alarms().scheduledAlarms.isEmpty())
        recovered.completeDiscovery()
        recovered.verify("SYNTHETIC123")
        recovered.software()
        recovered.subscribe("c4dec61c")
        assertEquals(ADDRESS, CareSensNativeShadow.address)
    }

    @Test
    fun alarmClockWakesForTheNextReadingAndTheBroadcastIsConsumedOnce() {
        enableReconnectAlarms()
        val stamp = System.currentTimeMillis() / 1_000
        peer = Peer(bonded = true)
        peer.register(unused = true)
        peer.startSensor()
        retryDelays.clear()
        peer.reading(1, stamp)
        peer.expectEvent("close")
        drain()
        val alarm = alarms().scheduledAlarms.single()
        assertEquals(AlarmManager.RTC_WAKEUP, alarm.type)
        assertEquals((stamp + 299) * 1_000, checkNotNull(alarm.alarmClockInfo).triggerTime)
        assertTrue(retryDelays.isEmpty())

        val broadcast = Shadows.shadowOf(alarm.operation).savedIntent
        val recovered = Peer(bonded = true)
        automaticPeer.set(recovered)
        alarms().fireAlarm(alarm)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(driver, reconnects.poll(5, TimeUnit.SECONDS))
        recovered.completeDiscovery()
        ConnectReceiver().onReceive(Applic.app, broadcast)
        drain()
        assertTrue(reconnects.isEmpty())
        assertTrue(alarms().scheduledAlarms.isEmpty())
    }

    @Test
    fun pausingAndRetiringCancelWakeAlarmsAndInvalidateTheirBroadcasts() {
        enableReconnectAlarms()
        fun failDiscovery() {
            peer = Peer(bonded = true, missing = "c4de9ee4")
            peer.connect(expected = "close")
            drain()
        }
        failDiscovery()
        val pausedAlarm = alarms().scheduledAlarms.single()
        driver.setPause(true)
        assertTrue(alarms().scheduledAlarms.isEmpty())
        driver.setPause(false)

        failDiscovery()
        val retiredAlarm = alarms().scheduledAlarms.single()
        ConnectReceiver().onReceive(Applic.app, Shadows.shadowOf(pausedAlarm.operation).savedIntent)
        drain()
        assertTrue(reconnects.isEmpty())
        assertEquals(retiredAlarm, alarms().scheduledAlarms.single())

        driver.discard()
        assertTrue(alarms().scheduledAlarms.isEmpty())
        ConnectReceiver().onReceive(Applic.app, Shadows.shadowOf(retiredAlarm.operation).savedIntent)
        drain()
        assertTrue(reconnects.isEmpty())
        SensorBluetooth.gattcallbacks.remove(driver)
        driver = newDriver()
    }

    @Test
    fun phoneAndWearOwnershipSurvivesPlannedGapExpiresOnLossAndReturnsOnReading() {
        enableReconnectAlarms()
        CareSensLiveShadow.reportLocalReadings = true
        val serial = driver.SerialNumber
        fun assertPeerShouldRead(shouldRead: Boolean) {
            val now = System.currentTimeMillis()
            val report = SensorOwnershipPolicy.PeerReport(SensorOwnershipRuntime.readsLocally(serial), 0L, now)
            for (peerIsPhone in listOf(true, false)) {
                assertEquals(shouldRead, SensorOwnershipPolicy.shouldReadLocally(
                    isPhone = peerIsPhone, intent = SensorOwnershipPolicy.Intent.TAKE,
                    localHasConnection = false, localLastReadingMs = 0L, peer = report,
                    nowMs = now, peerSilentAfterMs = 11 * 60_000L,
                ))
            }
        }
        peer = Peer(bonded = true)
        peer.register(unused = true)
        peer.startSensor()
        peer.reading(1)
        peer.expectEvent("close")
        drain()
        assertFalse(driver.hasLocallyConnectedGatt())
        assertPeerShouldRead(false)

        connectAtCursor(1)
        peer.disconnect()
        peer.expectEvent("close")
        drain()
        assertPeerShouldRead(false) // A brief transport loss does not transfer ownership.
        // Age the recorded proof without advancing the BLE or alarm clocks.
        val receipts = ReflectionHelpers.getStaticField<MutableMap<String, SensorOwnershipRuntime.LocalReadingReceipt>>(
            SensorOwnershipRuntime::class.java, "localReadingSeenAt",
        )
        val key = (SensorIdentity.canonicalSensorId(serial) ?: serial).lowercase()
        val receipt = checkNotNull(receipts[key])
        receipts[key] = receipt.copy(arrivalTimeMs = receipt.arrivalTimeMs - (11 * 60_000L + 1_000L))
        assertPeerShouldRead(true)

        connectAtCursor(1)
        // A transport alone is insufficient proof after the last reading becomes stale.
        assertPeerShouldRead(true)
        peer.reading(2)
        peer.expectEvent("close")
        drain()
        assertPeerShouldRead(false)

        val alarm = alarms().scheduledAlarms.single()
        val releaseState = ReflectionHelpers.getStaticField<SensorOwnershipReleaseState>(
            SensorOwnershipRuntime::class.java, "releaseState",
        )
        try {
            // The runtime records the release before pausing the callback.
            SensorOwnershipRuntime::class.java.getDeclaredMethod("release", String::class.java).apply {
                isAccessible = true
            }.invoke(SensorOwnershipRuntime, serial)
            assertTrue(driver.pauseRequested())
            assertPeerShouldRead(true)
            assertTrue(alarms().scheduledAlarms.isEmpty())
            ConnectReceiver().onReceive(Applic.app, Shadows.shadowOf(alarm.operation).savedIntent)
            drain()
            assertTrue(reconnects.isEmpty())
        } finally {
            releaseState.resume(serial)
        }
    }

    private fun enableReconnectAlarms() {
        CareSensNativeShadow.alarmClock = true
        SensorBluetooth.blueone = SensorBluetooth()
        SensorBluetooth.gattcallbacks.add(driver)
    }

    private fun alarms(): ShadowAlarmManager =
        Shadows.shadowOf(Applic.app.getSystemService(AlarmManager::class.java))

    @Test
    fun missingRegistrationAndFailedDiscoveryLeaveTheVerifiedAddressEligible() {
        peer = Peer(missing = "c4dec61c")
        peer.connect(expected = "close", discoveryStatus = BluetoothGatt.GATT_FAILURE)
        assertTrue(driver.matchDeviceName("CSAir C123", ADDRESS))

        peer = Peer(missing = "c4dec61c")
        peer.connect()
        peer.verify("SYNTHETIC123")
        peer.software()
        peer.expectEvent("close")
        assertTrue(driver.matchDeviceName("CSAir C123", ADDRESS))
        assertEquals(ADDRESS, CareSensNativeShadow.address)
    }

    @Test
    fun countDuplicateAndOutOfOrderFramesPreserveTheEstablishedSession() {
        peer = Peer(bonded = true)
        peer.register(unused = true)
        peer.startSensor()
        peer.notify("c4de9b74", wireBytes("c4010300"))
        peer.expectWrite(wireBytes("c501"))
        peer.notify("c4de9b74", wireBytes("c4010300"))
        drain()
        peer.expectNoWrite()
        peer.reading(1)
        peer.reading(3)
        peer.reading(3)
        peer.notify("c4de9ee4", wireBytes("cc02"))
        peer.reading(2)
        peer.expectEvent("close")
        assertEquals(listOf(Triple(1, 101, false), Triple(2, 102, false), Triple(3, 103, true)),
            CareSensNativeShadow.writes.toList())

        peer = Peer(bonded = true)
        peer.register(unused = false)
        peer.authenticate()
        peer.expectWrite(CareSensAirProtocol.requestRecords(3))
        peer.notify("c4de9b74", wireBytes("c4010100"))
        peer.expectWrite(wireBytes("c501"))
        retryDelays.clear()
        val queued = CountDownLatch(1)
        worker.execute { check(queued.await(5, TimeUnit.SECONDS)) }
        val received = System.currentTimeMillis() / 1_000
        try {
            peer.reading(4, received, deviceError = 1)
            clockOffset = 120_000
        } finally {
            queued.countDown()
        }
        peer.expectEvent("close")
        drain()
        assertEquals(listOf(received), CareSensNativeShadow.errors.toList())
        assertTrue(retryDelays.any { it in 175_000L..180_000L })
        assertEquals(3, CareSensNativeShadow.writes.size)
        assertEquals(listOf(1030L), CareSensLiveShadow.deliveries.toList())
        assertEquals("YNTHETIC123", CareSensRoomShadow.windows.single().first)
    }

    @Test
    fun persistentEstablishedGapAdvancesAfterRetry() {
        peer = Peer(bonded = true)
        peer.register(unused = true)
        peer.startSensor()
        peer.reading(1)
        peer.reading(4)
        peer.expectEvent("close")
        peer = Peer(bonded = true)
        peer.register(unused = false)
        peer.authenticate()
        peer.expectWrite(CareSensAirProtocol.requestRecords(1))
        peer.reading(4)
        peer.expectEvent("close")
        assertEquals(listOf(1, 4), CareSensNativeShadow.writes.map { it.first })
        assertEquals(102, CareSensNativeShadow.writes.last().second)

        assertTrue(driver.getinfo().contains("first missing records 2–3"))
    }

    @Test
    fun freshMidWearEnrollmentStartsAfterBoundedRetriesWithMovingRetention() {
        peer = Peer(bonded = true)
        peer.register(unused = true)
        peer.startSensor()
        peer.reading(10)
        peer.expectEvent("close")
        assertTrue(CareSensNativeShadow.writes.isEmpty())

        connectAtCursor(0)
        peer.reading(12)
        peer.reading(11)
        peer.expectEvent("close")
        assertEquals(listOf(Triple(11, 101, false), Triple(12, 102, true)), CareSensNativeShadow.writes.toList())
        assertTrue(driver.getinfo().contains("enrollment (first missing records 1–10)"))

        restartAtCursor(12)
        peer.reading(13)
        peer.expectEvent("close")
        assertEquals(Triple(13, 103, true), CareSensNativeShadow.writes.last())
        assertTrue(driver.getinfo().contains("enrollment (first missing records 1–10)"))
    }

    @Test
    fun migrationWithInvalidCheckpointAndTruncatedHistoryPreservesPublishedReadings() {
        CareSensNativeShadow.existingStart = System.currentTimeMillis() / 1_000 - 9_000
        CareSensNativeShadow.existingTail = 11
        CareSensNativeShadow.checkpoint = ByteArray(446)
        peer = Peer(bonded = true)
        peer.register(unused = false)
        peer.startSensor()
        peer.reading(10)
        peer.expectEvent("close")
        assertTrue(CareSensNativeShadow.writes.isEmpty())

        connectAtCursor(0)
        listOf(12, 11, 10).forEach { peer.reading(it) }
        peer.expectEvent("close")
        assertEquals(listOf(Triple(12, 103, true)), CareSensNativeShadow.writes.toList())
        assertEquals(listOf(12 to List(6) { 0 }), CareSensNativeShadow.historyWrites.toList())
        assertTrue(driver.getinfo().contains("migration (first missing records 1–9)"))

        restartAtCursor(12)
        assertTrue(driver.getinfo().contains("migration (first missing records 1–9)"))
        assertEquals(1, CareSensNativeShadow.writes.size)
        assertEquals(1, CareSensNativeShadow.historyWrites.size)
    }

    @Test
    fun aReportedSequenceResetKeepsTheCursorAndPublishedHistory() {
        peer = Peer(bonded = true)
        peer.register(unused = true)
        peer.startSensor()
        peer.reading(1)
        peer.expectEvent("close")

        connectAtCursor(1)
        peer.notify("c4de9ee4", wireBytes("cd02"))
        peer.expectEvent("close")
        assertTrue(driver.getinfo().contains("reported a sequence reset"))
        connectAtCursor(1)
        peer.reading(1)
        peer.expectEvent("close")
        assertEquals(listOf(Triple(1, 101, true)), CareSensNativeShadow.writes.toList())
        assertTrue(driver.getinfo().contains("reported a sequence reset"))
    }

    @Test
    fun unexpectedDisconnectKeepsUnpublishedTailAndEngineAcrossScheduledReconnect() {
        peer = Peer(bonded = true)
        peer.register(unused = true)
        peer.startSensor()
        peer.notify("c4de9b74", wireBytes("c4010200"))
        peer.expectWrite(wireBytes("c501"))
        peer.reading(1)
        drain()
        val recovered = Peer(bonded = true)
        automaticPeer.set(recovered)
        peer.disconnect()
        peer.expectEvent("close")
        assertEquals(driver, reconnects.poll(8, TimeUnit.SECONDS))
        recovered.completeDiscovery()
        recovered.verify("SYNTHETIC123")
        recovered.software()
        recovered.subscribe("c4dec61c")
        recovered.expectWrite(CareSensAirProtocol.registerApp(false))
        recovered.notify("c4dec61c", CareSensAirProtocol.registerApp(false))
        recovered.authenticate()
        recovered.expectWrite(CareSensAirProtocol.requestRecords(1))
        recovered.reading(2)
        recovered.expectEvent("close")
        assertEquals(1, engineOpens)
        assertEquals(listOf(Triple(1, 101, false), Triple(2, 102, true)), CareSensNativeShadow.writes.toList())
    }

    @Test
    fun corruptJournalRetriesAndLateRecoveryPreservesPublishedHistory() =
        verifyJournalRecovery { File(directory, "factory.v2").writeBytes(byteArrayOf(1)) }

    @Test
    fun corruptRecordMagicRecoversWithoutReplacingPublishedHistory() =
        verifyJournalRecovery { damageRecordHeader(0) }

    @Test
    fun corruptRecordBindingRecoversWithoutReplacingPublishedHistory() =
        verifyJournalRecovery { damageRecordHeader(Int.SIZE_BYTES.toLong()) }

    @Test
    fun outOfRangeRecordWithValidChecksumRecoversWithoutReplacingPublishedHistory() =
        verifyJournalRecovery { writeRecordJournal((CareSensAirFactoryConfig.MAX_SEQUENCE + 1).toInt()) }

    private fun damageRecordHeader(offset: Long) {
        writeRecordJournal(1)
        RandomAccessFile(File(directory, "records.v1"), "rw").use { file ->
            file.seek(offset)
            val value = file.readUnsignedByte()
            file.seek(offset)
            file.writeByte(value xor 1)
        }
    }

    private fun writeRecordJournal(sequence: Int) {
        val start = CareSensNativeShadow.existingStart
        val packed = ByteArray(446).apply { littleEndian().putInt(442, start.toInt()) }
        val config = CareSensAirJournal.Config(packed, ByteArray(0), IntArray(0), historyThrough = 9)
        val journal = CareSensAirJournal(directory, "kotlin-calibration-v1", driver.SerialNumber)
        journal.saveConfig(config)
        val timestamp = start + 300
        val frame = ByteArray(84).apply {
            this[0] = 0xC5.toByte()
            this[1] = 1
            littleEndian().putInt(12, sequence).putInt(16, timestamp.toInt())
        }
        journal.append(config, 0, CareSensAirJournal.Entry(frame, timestamp, timestamp))
    }

    private fun verifyJournalRecovery(damage: () -> Unit) {
        CareSensNativeShadow.existingStart = System.currentTimeMillis() / 1_000 - 9_000
        CareSensNativeShadow.existingTail = 9
        damage()
        val recovered = Peer(bonded = true)
        automaticPeer.set(recovered)
        peer = Peer(bonded = true)
        peer.connect()
        peer.verify("SYNTHETIC123")
        peer.software()
        peer.expectEvent("close")
        assertTrue(driver.getinfo().contains("damaged journal"))
        assertTrue(SensorTraceRing.snapshot().any {
            it.contains("E/CareSensAirManaged CareSens Air isolated a damaged journal")
        })
        assertTrue(directory.parentFile!!.listFiles()!!.any { it.name.startsWith("${directory.name}.corrupt-") })

        assertEquals(driver, reconnects.poll(8, TimeUnit.SECONDS))
        recovered.completeDiscovery()
        recovered.verify("SYNTHETIC123")
        recovered.software()
        recovered.subscribe("c4dec61c")
        recovered.expectWrite(CareSensAirProtocol.registerApp(false))
        recovered.notify("c4dec61c", CareSensAirProtocol.registerApp(false))
        recovered.startSensor()
        recovered.reading(9)
        recovered.expectEvent("close")
        assertTrue(CareSensNativeShadow.writes.isEmpty())

        connectAtCursor(0)
        peer.reading(9)
        peer.reading(10)
        peer.expectEvent("close")
        assertEquals(listOf(Triple(10, 102, true)), CareSensNativeShadow.writes.toList())
        assertEquals(listOf(10 to List(6) { 0 }), CareSensNativeShadow.historyWrites.toList())
        assertFalse(driver.getinfo().contains("damaged journal"))
        assertTrue(driver.getinfo().contains("journal recovery (first missing records 1–8)"))
        restartAtCursor(10)
        assertTrue(driver.getinfo().contains("journal recovery (first missing records 1–8)"))
    }

    @Test
    fun calculationFailureReportsTheCauseAndRetriesTheSameRecord() {
        peer = Peer(bonded = true)
        peer.register(unused = true)
        peer.startSensor()
        failingSequence = 1
        peer.reading(1)
        peer.expectEvent("close")
        assertTrue(driver.getinfo().contains("calculation failed"))
        assertFalse(driver.getinfo().contains("storage failed"))
        assertTrue(CareSensNativeShadow.writes.isEmpty())

        failingSequence = null
        connectAtCursor(0)
        peer.reading(1)
        peer.expectEvent("close")
        assertFalse(driver.getinfo().contains("calculation failed"))
        assertEquals(listOf(Triple(1, 101, true)), CareSensNativeShadow.writes.toList())
    }

    private fun newDriver() = CareSensAirGattCallback("YNTHETIC123", 1L, directory, {
        engineOpens++
        var processed = 0
        CareSensAirEngine { sequence, time, _, _ ->
            beforeCompute(sequence)
            check(sequence != failingSequence) { "synthetic calculation failure" }
            CareSensAirOutput(sequence, time, 100.0 + ++processed, 0.0, 0, 1,
                List(6) { if (it == 0) sequence - 1 else 0 }, List(6) { 101.0 })
        }
    }, worker, reconnectTransport = {
        reconnects.add(it)
        automaticPeer.getAndSet(null)?.beginConnection()
    }, wallClockMillis = { System.currentTimeMillis() + clockOffset })

    private fun drain() = worker.submit {}.get(5, TimeUnit.SECONDS)

    private inner class Peer(
        bonded: Boolean = false,
        address: String = ADDRESS,
        missing: String? = null,
        service: String = "c4de9a20",
    ) {
        private val callback = driver
        val device = ShadowBluetoothDevice.newInstance(address)
        private val gatt = ShadowBluetoothGatt.newInstance(device)
        private val radio = Shadow.extract<CareSensGattShadow>(gatt)
        private val characteristics = listOf("c4de8544", "c4de89ae", "c4dec61c", "c4de9b74", "c4de9ee4")
            .filterNot { it == missing }.associateWith { name ->
                BluetoothGattCharacteristic(uuid(name), BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).also {
                    it.addDescriptor(BluetoothGattDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"), 0))
                }
            }

        init {
            radio.peer = device
            val primary = BluetoothGattService(uuid(service), BluetoothGattService.SERVICE_TYPE_PRIMARY)
            characteristics.values.forEach { primary.addCharacteristic(it) }
            radio.discovered = listOf(primary)
            Shadows.shadowOf(device).setBondState(if (bonded) BluetoothDevice.BOND_BONDED else BluetoothDevice.BOND_NONE)
        }

        fun connect(expected: String = "read:c4de8544", discoveryStatus: Int = BluetoothGatt.GATT_SUCCESS) {
            beginConnection()
            completeDiscovery(expected, discoveryStatus)
        }

        fun beginConnection() {
            callback.setDevice(device)
            SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }.set(callback, gatt)
            callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        }

        fun completeDiscovery(expected: String = "read:c4de8544", discoveryStatus: Int = BluetoothGatt.GATT_SUCCESS) {
            expectEvent("mtu")
            callback.onMtuChanged(gatt, 512, 0)
            expectEvent("discover")
            callback.onServicesDiscovered(gatt, discoveryStatus)
            expectEvent(expected)
        }

        fun disconnect() = callback.onConnectionStateChange(gatt, 133, BluetoothProfile.STATE_DISCONNECTED)

        fun register(unused: Boolean, status: Byte = 0, serial: String = "SYNTHETIC123") {
            connect()
            verify(serial)
            software()
            subscribe("c4dec61c")
            expectWrite(CareSensAirProtocol.registerApp(unused))
            notify("c4dec61c", CareSensAirProtocol.registerApp(false).apply { this[lastIndex] = status })
        }

        fun startSensor() {
            authenticate()
            expectWrite(wireBytes("c00200000000"))
            startInfo()
            expectWrite(wireBytes("c201"))
            factory()
            expectWrite(wireBytes("c40100000000"))
        }

        fun startInfo() {
            val start = wireBytes("c002") + ByteArray(12)
            start.littleEndian().putFloat(2, 0.10067f).putFloat(6, 1.49594f).putInt(10, 1800)
            notify("c4de9ee4", start)
        }

        fun verify(serial: String) = read("c4de8544", serial)

        fun software() {
            expectEvent("read:c4de89ae")
            read("c4de89ae", "1.5")
        }

        fun authenticate(keyCheckResult: Byte = 1) {
            subscribe("c4de9b74")
            subscribe("c4de9ee4")
            expectWrite(checkNotNull(CareSensAirProtocol.authentication(CareSensAirVersion.V1_5, "SYNTHETIC123")))
            applicationInfo(keyCheckResult)
        }

        fun applicationInfo(keyCheckResult: Byte = 1) {
            val app = wireBytes("c001") + ByteArray(30)
            app.littleEndian().putInt(2, (System.currentTimeMillis() / 1_000).toInt()).putShort(11, 30_000)
            app[31] = keyCheckResult
            notify("c4de9ee4", app)
        }

        fun subscribe(channel: String) {
            expectEvent("subscribe:$channel")
            val descriptor = characteristics.getValue(channel).descriptors.single()
            callback.onDescriptorWrite(gatt, descriptor, 0)
        }

        fun factory(full: Boolean = false) {
            val data = ByteArray(if (full) 724 else 434)
            data.littleEndian().putFloat(5, 3.5f).putShort(55, 300)
                .putFloat(63, 500f).putFloat(67, 40f).put(71, 3)
            var crc = 0xFFFF
            for (byte in data) {
                crc = crc xor ((byte.toInt() and 0xFF) shl 8)
                repeat(8) { crc = ((crc shl 1) xor if ((crc and 0x8000) == 0) 0 else 0x1021) and 0xFFFF }
            }
            notify("c4de9ee4", wireBytes("c201") + data.copyOf(72))
            notify("c4de9ee4", wireBytes("c202") + data.copyOfRange(72, 229))
            notify("c4de9ee4", wireBytes("c202") + data.copyOfRange(229, 434))
            val checksum = byteArrayOf((crc ushr 8).toByte(), crc.toByte())
            if (full) {
                notify("c4de9ee4", wireBytes("c202") + data.copyOfRange(434, data.size) + checksum)
                notify("c4de9ee4", wireBytes("c203"))
            } else {
                notify("c4de9ee4", wireBytes("c203") + checksum)
            }
        }

        fun reading(sequence: Int, timestamp: Long = System.currentTimeMillis() / 1_000, deviceError: Byte = 0) {
            val raw = ByteArray(84)
            raw.littleEndian().put(0, 0xC5.toByte()).put(1, 1).put(2, deviceError)
                .putInt(12, sequence).putInt(16, timestamp.toInt())
                .putShort(22, 3_700)
            notify("c4de9b74", raw)
        }

        fun notify(channel: String, bytes: ByteArray) {
            val characteristic = characteristics.getValue(channel)
            characteristic.value = bytes
            callback.onCharacteristicChanged(gatt, characteristic, bytes)
        }

        fun expectWrite(bytes: ByteArray): ByteArray =
            checkNotNull(radio.writes.poll(5, TimeUnit.SECONDS)) { "No GATT write for ${bytes.toList()}" }
                .also { assertArrayEquals(bytes, it) }

        fun expectNoWrite() = assertNull(radio.writes.poll())

        fun expectEvent(name: String) {
            assertEquals(name, radio.events.poll(5, TimeUnit.SECONDS))
        }

        private fun read(channel: String, value: String) {
            val characteristic = characteristics.getValue(channel)
            val bytes = value.toByteArray(Charsets.US_ASCII)
            characteristic.value = bytes
            callback.onCharacteristicRead(gatt, characteristic, bytes, 0)
        }
    }

    private companion object {
        const val ADDRESS = "AA:BB:CC:DD:EE:80"
        val PIN = "123456".toByteArray(Charsets.US_ASCII)
        fun uuid(prefix: String): UUID = UUID.fromString("$prefix-5a9d-11e9-8647-d663bd873d93")
    }
}

class CareSensTestApplication : Applic() {
    override fun onCreate() {}
}

@Implements(BluetoothDevice::class)
class CareSensDeviceShadow : ShadowBluetoothDevice() {
    @Implementation
    override fun removeBond(): Boolean {
        // Robolectric's default shadow clears the createBond flag only.
        setBondState(BluetoothDevice.BOND_NONE)
        return true
    }
}

@Implements(SuperGattCallback::class)
class CareSensLiveShadow {
    @RealObject private lateinit var callback: SuperGattCallback

    @Implementation
    fun handleGlucoseResult(response: Long, timestampMillis: Long) {
        if (reportLocalReadings) callback.markLocalReadingAccepted(timestampMillis)
        deliveries.add(response)
    }

    companion object {
        @Volatile var reportLocalReadings = false
        val deliveries = LinkedBlockingQueue<Long>()
    }
}

@Implements(HistorySyncBridgeAccess::class)
class CareSensRoomShadow {
    companion object {
        val windows = LinkedBlockingQueue<Pair<String, Long>>()
        @JvmStatic @Implementation
        fun syncSensorWindowFromNative(serial: String, startTimeMs: Long) {
            windows.add(serial to startTimeMs)
        }
    }
}

@Implements(value = BluetoothGatt::class, callThroughByDefault = false)
class CareSensGattShadow {
    lateinit var peer: BluetoothDevice
    lateinit var discovered: List<BluetoothGattService>
    val writes = LinkedBlockingQueue<ByteArray>()
    val events = LinkedBlockingQueue<String>()

    @Implementation fun getDevice(): BluetoothDevice = peer
    @Implementation fun getServices(): List<BluetoothGattService> = discovered
    @Implementation fun requestMtu(mtu: Int): Boolean = events.add("mtu")
    @Implementation fun discoverServices(): Boolean = events.add("discover")
    @Implementation fun readCharacteristic(characteristic: BluetoothGattCharacteristic): Boolean =
        events.add("read:${characteristic.uuid.toString().take(8)}")
    @Implementation fun writeDescriptor(descriptor: BluetoothGattDescriptor): Boolean =
        events.add("subscribe:${descriptor.characteristic.uuid.toString().take(8)}")
    @Implementation fun setCharacteristicNotification(ch: BluetoothGattCharacteristic, enabled: Boolean): Boolean = true
    @Implementation fun writeCharacteristic(ch: BluetoothGattCharacteristic, bytes: ByteArray, type: Int): Int {
        writes.add(bytes.copyOf())
        return BluetoothStatusCodes.SUCCESS
    }
    @Implementation fun writeCharacteristic(ch: BluetoothGattCharacteristic): Boolean =
        writes.add(ch.value.copyOf())
    @Implementation fun disconnect() {}
    @Implementation fun close() { events.add("close") }
}

@Implements(value = Natives::class, callThroughByDefault = false)
class CareSensNativeShadow {
    companion object {
        @Volatile var qrSerial: String? = null
        @Volatile var address: String? = null
        @Volatile var alarmClock = false
        @Volatile var start = 0L
        var existingStart = 0L
        var existingTail = 0
        var checkpoint: ByteArray? = null
        val errors = LinkedBlockingQueue<Long>()
        val writes = LinkedBlockingQueue<Triple<Int, Int, Boolean>>()
        val historyWrites = LinkedBlockingQueue<Pair<Int, List<Int>>>()

        @JvmStatic @Implementation fun __staticInitializer__() {}
        @JvmStatic @Implementation fun getalarmclock(): Boolean = alarmClock
        @JvmStatic @Implementation fun getLibreVersion(pointer: Long): Int =
            SensorSourceResolver.SENSOR_KIND_CARESENS_AIR
        @JvmStatic @Implementation fun getDeviceAddress(pointer: Long, scanned: Boolean): String? = address
        @JvmStatic @Implementation fun setDeviceAddress(pointer: Long, value: String?) { address = value }
        @JvmStatic @Implementation fun airGetQrSerial(pointer: Long): ByteArray? = qrSerial?.toByteArray()
        @JvmStatic @Implementation fun airGetPin(pointer: Long): ByteArray = "123456".toByteArray()
        @JvmStatic @Implementation
        fun airBuildManagedFactory(start: Long, eapp: Float, vref: Float, wire: ByteArray, chunks: IntArray): ByteArray =
            ByteArray(446).apply { littleEndian().putInt(442, start.toInt()) }
        @JvmStatic @Implementation fun airManagedReportError(pointer: Long, seconds: Long) { errors.add(seconds) }
        @JvmStatic @Implementation fun airManagedSaveHistory(pointer: Long, sequence: Int, timestamp: Long,
                                                             glucose: Double, ids: IntArray, values: DoubleArray) {
            historyWrites.add(sequence to ids.toList())
        }
        @JvmStatic @Implementation fun airManagedExistingStart(pointer: Long): Long = existingStart
        @JvmStatic @Implementation fun airManagedExistingTail(pointer: Long): Int = existingTail
        @JvmStatic @Implementation fun airManagedLegacyCheckpoint(pointer: Long): ByteArray? = checkpoint
        @JvmStatic @Implementation fun airManagedSetStart(pointer: Long, seconds: Long): Boolean {
            start = seconds
            return true
        }
        @JvmStatic @Implementation
        fun airManagedPublish(pointer: Long, sequence: Int, time: Long, glucose: Int, rate: Float, live: Boolean): Long {
            existingTail = maxOf(existingTail, sequence)
            writes.add(Triple(sequence, glucose, live))
            return if (live) glucose * 10L else 1L
        }
    }
}
