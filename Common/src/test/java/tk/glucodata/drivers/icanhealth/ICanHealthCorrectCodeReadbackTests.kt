package tk.glucodata.drivers.icanhealth

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.time.Duration
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSystemClock
import tk.glucodata.Applic
import tk.glucodata.Log
import tk.glucodata.SuperGattCallback

/** Real F2/F6 callbacks and GATT queue, with only the radio/native storage substituted. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ICanRebindApplication::class,
    shadows = [ICanRebindNatives::class, ICanCorrectCodeGatt::class])
class ICanHealthCorrectCodeReadbackTests {
    private val serial = "ABC0000005900"
    private lateinit var manager: ICanHealthBleManager
    private lateinit var gatt: BluetoothGatt
    private lateinit var radio: ICanCorrectCodeGatt
    private lateinit var characteristic: BluetoothGattCharacteristic
    private lateinit var handler: Handler
    private var originalTracing = false

    @Before fun setUp() {
        originalTracing = Log.doLog
        Applic.app = RuntimeEnvironment.getApplication() as Applic
        manager = ICanHealthBleManager(serial, 0L)
        gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        radio = Shadow.extract(gatt)
        SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }
            .set(manager, gatt)
        val service = BluetoothGattService(ICanHealthConstants.CGM_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        characteristic = BluetoothGattCharacteristic(ICanHealthConstants.CGM_SPECIFIC_OPS,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_INDICATE, 0)
        service.addCharacteristic(characteristic)
        radio.service = service
        set("cgmService", service)
        set("charSpecificOps", characteristic)
        set("isAuthenticated", true)
        set("postAuthSetupStarted", true)
        set("startCommandIssuedThisConnection", true)
        set("phase", ICanHealthBleManager.Phase.STREAMING)
        set("lastSensorInfoMarker", 0xffff)
        set("onboardingDeviceSn", serial)
        set("lastAuthChallenge", byteArrayOf(1, 2, 3, 4))
        handler = get("handler") as Handler
        shadowOf(handler.looper).pause()
    }

    @After fun tearDown() {
        manager.destroy()
        Log.doLog = originalTracing
    }

    @Test fun onlyTheFinalAckRequestsF6AndItsReplyUpdatesTheUiSnapshot() {
        armChain(index = 0)
        repeat(2) {
            notify(0x1c, 0xf2, 1)
            shadowOf(handler.looper).idleFor(Duration.ofMillis(250))
            assertEquals(0, readbackCount())
            manager.onCharacteristicWrite(gatt, characteristic, BluetoothGatt.GATT_SUCCESS)
            shadowOf(handler.looper).idle()
        }
        notify(0x1c, 0xf2, 1)
        shadowOf(handler.looper).idle()
        assertEquals(1, readbackCount())
        assertEquals("F6 0xFFFF", manager.getSensorDetailTelemetry())
        // Duplicate final acknowledgements must not request another readback.
        notify(0x1c, 0xf2, 1)
        shadowOf(handler.looper).idle()
        assertEquals(1, readbackCount())
        notify(0x1c, 0xf6, 1, 0x4e, 0x02)
        assertEquals("F6 0x024E (590), x13 0.590",
            manager.getManagedUiSnapshot(serial)!!.sensorDetailTelemetry)
        assertFalse(get("correctCodeChainActive") as Boolean)
    }

    @Test fun factoryCalibrationStateFollowsF6Marker() {
        assertEquals(false, manager.getManagedUiSnapshot(serial)!!.factoryCalibrationInstalled)
        notify(0x1c, 0xf6, 1, 0x4e, 0x02)
        assertEquals(true, manager.getManagedUiSnapshot(serial)!!.factoryCalibrationInstalled)
        notify(0x1c, 0xf6, 1, 0xff, 0xff)
        assertEquals(false, manager.getManagedUiSnapshot(serial)!!.factoryCalibrationInstalled)
    }

    @Test fun setupReadsStandardTelemetryAndStaysStreamingWithTracingEnabled() {
        val battery = telemetryService(ICanHealthConstants.BATTERY_SERVICE, ICanHealthConstants.BATTERY_LEVEL)
        val batteryLevel = battery.getCharacteristic(ICanHealthConstants.BATTERY_LEVEL)
            .apply { value = byteArrayOf(73) }
        val dis = BluetoothGattService(
            ICanHealthConstants.DEVICE_INFO_SERVICE,
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )
        val manufacturer = BluetoothGattCharacteristic(
            ICanHealthConstants.MANUFACTURER_NAME,
            BluetoothGattCharacteristic.PROPERTY_READ,
            0,
        ).apply { value = "Sinocare".toByteArray() }
        val hardware = BluetoothGattCharacteristic(
            ICanHealthConstants.HARDWARE_REVISION,
            BluetoothGattCharacteristic.PROPERTY_READ,
            0,
        ).apply { value = "HW-1".toByteArray() }
        dis.addCharacteristic(manufacturer)
        dis.addCharacteristic(hardware)

        val vendor = telemetryService(
            UUID.fromString("ec61a454-ed00-a5e8-b8f9-de9ec026ec51"),
            UUID.fromString("ec61a454-ed01-a5e8-b8f9-de9ec026ec51"),
        )
        radio.addService(battery)
        radio.addService(dis)
        radio.addService(vendor)
        set("disService", dis)
        Log.doLog = true
        startPostAuthSetup()
        manager.onCharacteristicRead(gatt, batteryLevel, BluetoothGatt.GATT_SUCCESS)
        manager.onCharacteristicRead(gatt, manufacturer, BluetoothGatt.GATT_SUCCESS)
        manager.onCharacteristicRead(gatt, hardware, BluetoothGatt.GATT_SUCCESS)

        assertEquals(listOf(batteryLevel.uuid, manufacturer.uuid, hardware.uuid), radio.reads)
        assertEquals(73, manager.getManagedUiSnapshot(serial)!!.batteryPercent)
        assertEquals("Sinocare", get("vendorManufacturer"))
        assertEquals("HW-1", get("vendorHardwareRevision"))
        assertEquals(ICanHealthBleManager.Phase.STREAMING, manager.phase)
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(11))
        assertFalse(radio.closed)
    }

    @Test fun anOptionalTimeoutRetiresGattAndSkipsOnlyThatReadOnReconnect() {
        val battery = telemetryService(ICanHealthConstants.BATTERY_SERVICE, ICanHealthConstants.BATTERY_LEVEL)
        val dis = telemetryService(ICanHealthConstants.DEVICE_INFO_SERVICE, ICanHealthConstants.MANUFACTURER_NAME)
        radio.addService(battery)
        radio.addService(dis)
        set("disService", dis)
        Log.doLog = false
        startPostAuthSetup()
        assertEquals(listOf(ICanHealthConstants.BATTERY_LEVEL), radio.reads)
        val retired = radio
        (get("gattOpTimeoutRunnable") as Runnable).run()
        assertTrue(retired.closed)

        replaceTransport()
        radio.addService(battery)
        radio.addService(dis)
        set("disService", dis)
        startPostAuthSetup()
        assertEquals(listOf(ICanHealthConstants.MANUFACTURER_NAME), radio.reads)
    }

    private fun startPostAuthSetup() {
        set("postAuthSetupStarted", false)
        manager.javaClass.getDeclaredMethod("startPostAuthSetup", String::class.java)
            .apply { isAccessible = true }.invoke(manager, "test")
    }

    private fun telemetryService(service: UUID, characteristic: UUID) =
        BluetoothGattService(service, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
            addCharacteristic(BluetoothGattCharacteristic(characteristic, BluetoothGattCharacteristic.PROPERTY_READ, 0))
        }

    @Test fun batteryLevelReadIsExposedInSnapshot() {
        val battery = BluetoothGattCharacteristic(
            ICanHealthConstants.BATTERY_LEVEL,
            BluetoothGattCharacteristic.PROPERTY_READ,
            0,
        )
        radio.service!!.addCharacteristic(battery)
        battery.value = byteArrayOf(73)

        manager.onCharacteristicRead(gatt, battery, BluetoothGatt.GATT_SUCCESS)

        assertEquals(73, manager.getManagedUiSnapshot(serial)!!.batteryPercent)
    }

    @Test fun anUnchangedF6ReplyDoesNotStartAnotherWriteChain() {
        val table = (1..25).joinToString(prefix = "{", postfix = "}") { "\"x$it\":1.0" }
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit()
            .putString(ICanHealthConstants.PREF_CGM_CODE_PREFIX + serial, table).commit()
        armChain()
        notify(0x1c, 0xf2, 1)
        shadowOf(handler.looper).idle()
        notify(0x1c, 0xf6, 1, 0xff, 0xff)
        manager.onCharacteristicWrite(gatt, characteristic, BluetoothGatt.GATT_SUCCESS)
        shadowOf(handler.looper).idle()
        assertFalse(get("correctCodeChainActive") as Boolean)
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(25))
        assertEquals("F6 0xFFFF", manager.getSensorDetailTelemetry())
        assertFalse(get("correctCodeChainActive") as Boolean)
        assertEquals(1, radio.writes.size)
        assertEquals(1, readbackCount())
    }

    @Test fun aRejectedChunkDoesNotRequestF6() {
        armChain()
        notify(0x1c, 0xf2, 0)
        shadowOf(handler.looper).idle()
        assertEquals(0, readbackCount())
        assertFalse(get("correctCodeChainActive") as Boolean)
    }

    @Test fun aNewGattCannotRetryAnExplicitRejectionBeforeItsDeadline() {
        cacheFactoryTable(serial)
        set("startCommandIssuedThisConnection", false)
        armChain(index = 0)
        notify(0x1c, 0xf2, 2)
        shadowOf(handler.looper).idle()

        manager.javaClass.getDeclaredMethod("resetConnectionAttemptState").apply { isAccessible = true }
            .invoke(manager)
        replaceTransport()
        set("startCommandIssuedThisConnection", false)
        notify(0x1c, 0xf6, 1, 0xff, 0xff)
        shadowOf(handler.looper).idleFor(Duration.ofMillis(59_999))
        assertTrue(radio.writes.isEmpty())
        shadowOf(handler.looper).idleFor(Duration.ofMillis(1))
        assertEquals(1, radio.writes.size)
        assertEquals(0xf2, radio.writes.single()[0].toInt() and 0xff)
    }

    @Test fun matchingCacheCommitUsesTheExistingQueueAndEligibleTime() {
        set("startCommandIssuedThisConnection", false)
        set("rawSerialFromDevice", "9ab99a990003000000000000")
        set("gattOpActive", true)
        assertFalse(scheduleCorrectCode())

        cacheFactoryTable("ABC0000005800")
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(4))
        assertFalse(get("correctCodeChainActive") as Boolean)

        cacheFactoryTable(serial)
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(handler.looper).idle()
        assertTrue(get("correctCodeChainActive") as Boolean)
        assertTrue(radio.writes.isEmpty())
        // A stale F2 reply while the new packet is only queued must not start backoff.
        notify(0x1c, 0xf2, 2)
        shadowOf(handler.looper).idle()
        assertTrue(get("correctCodeChainActive") as Boolean)
        manager.javaClass.getDeclaredMethod("finishGattOp").apply { isAccessible = true }.invoke(manager)
        val expected = ICanHealthCorrectCode.buildCorrectCodeChunks(
            (1..25).associate { "x$it" to 1f }, byteArrayOf(1, 2, 3, 4), serial, useNewKey = false,
        )!!
        assertArrayEquals(expected.first(), radio.writes.single())
    }

    @Test fun aCacheCommitFromTheOldConnectionCannotArmTheReplacement() {
        set("startCommandIssuedThisConnection", false)
        assertFalse(scheduleCorrectCode())
        cacheFactoryTable(serial)
        shadowOf(Looper.getMainLooper()).idle()

        manager.javaClass.getDeclaredMethod("resetConnectionAttemptState").apply { isAccessible = true }
            .invoke(manager)
        replaceTransport()
        set("startCommandIssuedThisConnection", false)
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(4))
        assertTrue(radio.writes.isEmpty())
        assertFalse(get("correctCodeChainActive") as Boolean)
    }

    @Test fun readbackWaitsForTheFinalGattWriteToFinish() {
        armChain(completeWrite = false)
        notify(0x1c, 0xf2, 1)
        shadowOf(handler.looper).idle()
        assertEquals(0, readbackCount())
        manager.onCharacteristicWrite(gatt, characteristic, BluetoothGatt.GATT_SUCCESS)
        shadowOf(handler.looper).idle()
        assertEquals(1, readbackCount())
    }

    @Test fun aFinalAckBeforeAFailedGattCompletionDoesNotRequestF6() {
        armChain(index = 1)
        notify(0x1c, 0xf2, 1)
        shadowOf(handler.looper).idleFor(Duration.ofMillis(250))
        // The real queue has dispatched the last F2, but Android has not completed it.
        assertEquals(1, radio.writes.size)
        notify(0x1c, 0xf2, 1)
        shadowOf(handler.looper).idle()
        assertEquals(0, readbackCount())
        manager.onCharacteristicWrite(gatt, characteristic, BluetoothGatt.GATT_FAILURE)
        shadowOf(handler.looper).idle()
        assertEquals(0, readbackCount())
        assertFalse(get("correctCodeChainActive") as Boolean)
    }

    @Test fun aFailedFinalWriteBeforeItsAckDoesNotRequestF6() {
        armChain(completeWrite = false)
        manager.onCharacteristicWrite(gatt, characteristic, BluetoothGatt.GATT_FAILURE)
        // Deliver the ack before the handler has processed the posted failure cleanup.
        notify(0x1c, 0xf2, 1)
        shadowOf(handler.looper).idle()
        assertEquals(0, readbackCount())
        assertFalse(get("correctCodeChainActive") as Boolean)
    }

    @Test fun anEarlyFinalAckStillTimesOutWithoutTheGattWriteCallback() {
        armChain(completeWrite = false)
        notify(0x1c, 0xf2, 1)
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(25))
        assertEquals(0, readbackCount())
        assertFalse(get("correctCodeChainActive") as Boolean)
    }

    @Test fun aTimedOutEarlierWriteCannotCompleteTheFinalChunkWithItsLateCallback() {
        armChain(index = 1, completeWrite = false)
        notify(0x1c, 0xf2, 1)
        shadowOf(handler.looper).idleFor(Duration.ofMillis(250))
        // The final chunk is queued behind the previous F2's outstanding GATT callback.
        assertTrue(radio.writes.isEmpty())
        (get("gattOpTimeoutRunnable") as Runnable).run()
        notify(0x1c, 0xf2, 1)
        shadowOf(handler.looper).idle()
        manager.onCharacteristicWrite(gatt, characteristic, BluetoothGatt.GATT_SUCCESS)
        shadowOf(handler.looper).idle()
        assertEquals(0, readbackCount())
        assertTrue("No queued chunk may be dispatched on the timed-out GATT", radio.writes.isEmpty())
        assertNull(SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt")
            .apply { isAccessible = true }.get(manager))
        assertNull(get("gattWriteInFlight"))
        assertTrue(radio.closed)
        assertFalse(get("correctCodeChainActive") as Boolean)
        assertEquals(ICanHealthBleManager.Phase.IDLE, manager.phase)
        assertTrue((get("scheduledReconnectAtMs") as Long) > System.currentTimeMillis())
    }

    @Test fun aLateFailureFromTheTimedOutGattCannotAbortAReplacementWrite() {
        armChain(index = 1, completeWrite = false)
        notify(0x1c, 0xf2, 1)
        shadowOf(handler.looper).idleFor(Duration.ofMillis(250))
        (get("gattOpTimeoutRunnable") as Runnable).run()
        val retiredGatt = gatt
        replaceTransport()
        armChain(completeWrite = false)
        notify(0x1c, 0xf2, 1)
        shadowOf(handler.looper).idle()
        manager.onCharacteristicWrite(retiredGatt, characteristic, BluetoothGatt.GATT_FAILURE)
        shadowOf(handler.looper).idle()
        assertTrue(get("correctCodeChainActive") as Boolean)
        assertEquals(0, readbackCount())
        manager.onCharacteristicWrite(gatt, characteristic, BluetoothGatt.GATT_SUCCESS)
        shadowOf(handler.looper).idle()
        assertEquals(1, readbackCount())
    }

    @Test fun anObsoleteTimeoutCannotRetireTheNextOperation() {
        armChain(index = 1, completeWrite = false)
        val obsoleteTimeout = get("gattOpTimeoutRunnable") as Runnable
        manager.onCharacteristicWrite(gatt, characteristic, BluetoothGatt.GATT_SUCCESS)
        shadowOf(handler.looper).idle()
        notify(0x1c, 0xf2, 1)
        shadowOf(handler.looper).idleFor(Duration.ofMillis(250))
        obsoleteTimeout.run()
        assertFalse(radio.closed)
        assertTrue(get("correctCodeChainActive") as Boolean)
        notify(0x1c, 0xf2, 1)
        shadowOf(handler.looper).idle()
        manager.onCharacteristicWrite(gatt, characteristic, BluetoothGatt.GATT_SUCCESS)
        shadowOf(handler.looper).idle()
        assertEquals(1, readbackCount())
    }

    @Test fun aTimedOutPausedConnectionDoesNotScheduleReconnect() {
        armChain(completeWrite = false)
        set("uiPaused", true)
        (get("gattOpTimeoutRunnable") as Runnable).run()
        assertTrue(radio.closed)
        assertEquals(0L, get("scheduledReconnectAtMs"))
        assertFalse(get("correctCodeChainActive") as Boolean)
    }

    @Test fun repeatedTimeoutsBackOffAcrossConnectionResetsAndRemainCapped() {
        val expectedDelays = listOf(8_000L, 30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L)
        for ((index, expected) in expectedDelays.withIndex()) {
            if (index > 0) replaceTransport()
            armChain(completeWrite = false)
            timeoutAndAssertRetryDelay(expected)
        }
    }

    @Test fun anIsolatedTimeoutAfterAQuietIntervalUsesTheQuickRetryAgain() {
        repeat(3) {
            if (it > 0) replaceTransport()
            armChain(completeWrite = false)
            (get("gattOpTimeoutRunnable") as Runnable).run()
        }
        ShadowSystemClock.advanceBy(Duration.ofMinutes(31))
        replaceTransport()
        armChain(completeWrite = false)
        timeoutAndAssertRetryDelay(8_000L)
    }

    @Test fun pausingBeforeThePostedAckDoesNotRequestF6() {
        armChain()
        notify(0x1c, 0xf2, 1)
        set("uiPaused", true)
        shadowOf(handler.looper).idle()
        assertEquals(0, readbackCount())
    }

    @Test fun aFailedChunkWriteDoesNotRequestF6() {
        armChain(index = 0)
        notify(0x1c, 0xf2, 1)
        shadowOf(handler.looper).idleFor(Duration.ofMillis(250))
        manager.onCharacteristicWrite(gatt, characteristic, BluetoothGatt.GATT_FAILURE)
        shadowOf(handler.looper).idle()
        assertFalse(get("correctCodeChainActive") as Boolean)
        assertEquals(0, readbackCount())
    }

    @Test fun disconnectBeforeThePostedAckCannotReadFromAReplacementGatt() {
        armChain()
        notify(0x1c, 0xf2, 1)
        manager.close()
        val replacement = Shadow.newInstanceOf(BluetoothGatt::class.java)
        SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }
            .set(manager, replacement)
        shadowOf(handler.looper).idle()
        assertEquals(0, readbackCount())
        val replacementRadio: ICanCorrectCodeGatt = Shadow.extract(replacement)
        assertTrue(replacementRadio.writes.isEmpty())
        // A late response from the retired connection must not change telemetry either.
        notify(0x1c, 0xf6, 1, 0x4e, 0x02)
        assertEquals("", manager.getSensorDetailTelemetry())
    }

    @Test fun aFailedReadbackWriteLeavesTheLastReportedMarkerAndDoesNotRetry() {
        armChain()
        radio.writeStarts = false
        notify(0x1c, 0xf2, 1)
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(25))
        assertEquals(1, readbackCount())
        assertFalse(get("correctCodeChainActive") as Boolean)
        assertEquals("F6 0xFFFF", manager.getSensorDetailTelemetry())
    }

    @Test fun aRepairChainAlsoReadsBackTheSensorsActualMarker() {
        armChain()
        set("correctCodeRepairChain", true)
        set("lastSensorInfoMarker", 580)
        notify(0x1c, 0xf2, 1)
        shadowOf(handler.looper).idle()
        assertEquals(1, readbackCount())
        notify(0x1c, 0xf6, 1, 0x4e, 0x02)
        assertEquals("F6 0x024E (590), x13 0.590", manager.getSensorDetailTelemetry())
    }

    private fun armChain(index: Int = 2, completeWrite: Boolean = true) {
        val chunks = List(3) { byteArrayOf(0xf2.toByte(), 0x10) + ByteArray(16) { it.toByte() } }
        set("correctCodeChainActive", true)
        set("correctCodeChunks", chunks)
        set("correctCodeNextChunk", index)
        set("correctCodePendingChunk", chunks[index])
        set("correctCodeFactorySerial", serial)
        set("correctCodeChallenge", byteArrayOf(1, 2, 3, 4))
        // Dispatch through the real queue so callbacks refer to the actual write operation.
        manager.javaClass.getDeclaredMethod("sendCorrectCodeChunk", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(manager, index)
        if (completeWrite) {
            manager.onCharacteristicWrite(gatt, characteristic, BluetoothGatt.GATT_SUCCESS)
            shadowOf(handler.looper).idle()
        }
        radio.writes.clear()
    }

    private fun cacheFactoryTable(factorySerial: String) {
        val table = (1..25).joinToString(prefix = "{", postfix = "}") { "\"x$it\":1.0" }
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit()
            .putString(ICanHealthConstants.PREF_CGM_CODE_PREFIX + factorySerial, table).commit()
    }

    private fun scheduleCorrectCode(): Boolean =
        manager.javaClass.getDeclaredMethod("scheduleCorrectCodeWrite", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(manager, false) as Boolean

    private fun replaceTransport() {
        val service = radio.service!!
        gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        radio = Shadow.extract(gatt)
        radio.service = service
        SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }
            .set(manager, gatt)
        set("cgmService", service)
        set("charSpecificOps", characteristic)
        set("isAuthenticated", true)
        set("postAuthSetupStarted", true)
        set("startCommandIssuedThisConnection", true)
        set("phase", ICanHealthBleManager.Phase.STREAMING)
        set("lastSensorInfoMarker", 0xffff)
        set("lastAuthChallenge", byteArrayOf(1, 2, 3, 4))
    }

    private fun timeoutAndAssertRetryDelay(expected: Long) {
        val before = System.currentTimeMillis()
        (get("gattOpTimeoutRunnable") as Runnable).run()
        val after = System.currentTimeMillis()
        val deadline = get("scheduledReconnectAtMs") as Long
        assertTrue("Expected a $expected ms retry, got a deadline in ${deadline - after} ms",
            deadline in (before + expected)..(after + expected))
    }

    @Suppress("DEPRECATION")
    private fun notify(vararg bytes: Int) {
        characteristic.value = bytes.map { it.toByte() }.toByteArray()
        manager.onCharacteristicChanged(gatt, characteristic)
    }

    private fun readbackCount() = radio.writes.count {
        it.contentEquals(ICanHealthConstants.CMD_REQUEST_SENSOR_INFO)
    }

    private fun get(name: String): Any? = manager.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(manager)

    private fun set(name: String, value: Any?) = manager.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.set(manager, value)
}

@Implements(value = BluetoothGatt::class, callThroughByDefault = false)
class ICanCorrectCodeGatt {
    var service: BluetoothGattService? = null
    val services = mutableListOf<BluetoothGattService>()
    val writes = mutableListOf<ByteArray>()
    val reads = mutableListOf<UUID>()
    var writeStarts = true
    var closed = false
    fun addService(service: BluetoothGattService) {
        services.add(service)
    }
    @Implementation fun getService(uuid: UUID): BluetoothGattService? =
        services.firstOrNull { it.uuid == uuid } ?: service?.takeIf { it.uuid == uuid }
    @Implementation fun readCharacteristic(characteristic: BluetoothGattCharacteristic): Boolean {
        reads += characteristic.uuid
        return true
    }
    @Implementation fun writeCharacteristic(characteristic: BluetoothGattCharacteristic): Boolean {
        writes.add(characteristic.value.copyOf())
        return writeStarts
    }
    @Implementation fun disconnect() {}
    @Implementation fun close() { closed = true }
}
