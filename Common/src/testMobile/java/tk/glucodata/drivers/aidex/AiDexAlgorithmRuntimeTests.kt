package tk.glucodata.drivers.aidex

import android.content.Context
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.os.Handler
import android.net.Uri
import java.lang.reflect.Proxy
import java.util.ArrayDeque
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.*
import tk.glucodata.drivers.ManagedSensorRuntime
import tk.glucodata.drivers.aidex.native.ble.AiDexBleManager
import tk.glucodata.drivers.aidex.native.protocol.AiDexKeyExchange
import tk.glucodata.drivers.aidex.native.protocol.AiDexOpcodes
import tk.glucodata.drivers.aidex.native.protocol.AiDexPairingMaterialRegistry
import tk.glucodata.drivers.aidex.native.crypto.Crc16CcittFalse
import tk.glucodata.data.calibration.CalibrationDatabase
import tk.glucodata.data.calibration.CalibrationEntity
import tk.glucodata.data.calibration.CalibrationManager
import tk.glucodata.data.SettingsExporter
import tk.glucodata.data.ExportPackageExporter
import tk.glucodata.data.HistoryDatabase
import tk.glucodata.data.HistoryReading
import tk.glucodata.data.AiDexHistoryImport
import tk.glucodata.data.calibration.MobileCalibrationProvider
import org.json.JSONArray
import org.json.JSONObject

/** Actual Android runtime/manager; JNI, crypto and final side effects/history Room are replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = AiDexAlgorithmRuntimeTests.TestApplication::class,
    shadows = [AiDexAlgorithmRuntimeTests.NativeInputs::class,
        AiDexAlgorithmRuntimeTests.PublicationSink::class, AiDexAlgorithmRuntimeTests.RefreshSink::class,
        AiDexAlgorithmRuntimeTests.DecryptedFrames::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class AiDexAlgorithmRuntimeTests {
    class TestApplication : Applic() { override fun onCreate() = Unit }

    @Implements(AiDexKeyExchange::class)
    class DecryptedFrames {
        companion object {
            var complete = false
            val encryptedOpcodes = ArrayList<Int>()
        }
        @Implementation fun decrypt(data: ByteArray): ByteArray = data.copyOf()
        @Implementation fun isComplete(): Boolean = complete
        @Implementation fun encrypt(data: ByteArray): ByteArray? {
            encryptedOpcodes += data[0].toInt() and 0xFF
            return null // Observe command attempts without real keys or a GATT queue.
        }
    }

    @Implements(Natives::class)
    class NativeInputs {
        companion object {
            var start = 0L
            var historyWrites = 0
            var failHistoryWriteAt = 0
            var duringHistoryWrite: () -> Unit = {}
            var historyWritesWhenFreed = -1
            var glucoseHistory: LongArray? = null
            @JvmStatic @Implementation fun getDeviceAddress(pointer: Long, fresh: Boolean): String? = null
            @JvmStatic @Implementation fun getSensorStartmsec(pointer: Long): Long = start
            @JvmStatic @Implementation fun getSensorUiSnapshot(serial: String): LongArray? = null
            @JvmStatic @Implementation fun getGlucoseHistoryForSensor(serial: String, startSec: Long): LongArray? = glucoseHistory
            @JvmStatic @Implementation fun freedataptr(pointer: Long) { historyWritesWhenFreed = historyWrites }
            @JvmStatic @Implementation fun aidexStoreHistoryData(pointer: Long, time: Long, glucose: Float, raw: Float) {
                historyWrites++
                duringHistoryWrite()
                check(historyWrites != failHistoryWriteAt) { "native history write failed" }
            }
        }
    }

    @Implements(UiRefreshBus::class)
    class RefreshSink {
        companion object {
            var statusRefreshes = 0
            @JvmStatic @Implementation fun requestDataRefresh() = Unit
            @JvmStatic @Implementation fun requestStatusRefresh() { statusRefreshes++ }
        }
    }

    @Implements(SuperGattCallback::class)
    class PublicationSink {
        @org.robolectric.annotation.RealObject private lateinit var actual: SuperGattCallback
        @Implementation fun completeManagedLiveReading(time: Long) = Unit
        @Implementation fun markLocalReadingAccepted(time: Long) {
            if (admitReceipts) org.robolectric.shadow.api.Shadow.directlyOn<Any?, SuperGattCallback>(
                actual, SuperGattCallback::class.java, "markLocalReadingAccepted",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType!!, time))
        }
        companion object {
            var admitReceipts = false
            var rate = Float.NaN
            var startMs = 0L
            var current: CurrentGlucoseSource.Snapshot? = null
            @JvmStatic @Implementation
            fun processExternalCurrentReading(serial: String, reading: LiveReadingLanes, rate: Float, time: Long, generation: Int) {
                processExternalCurrentReading(serial, reading, rate, time, generation, 0L)
            }
            @JvmStatic @Implementation
            fun processExternalCurrentReading(serial: String, reading: LiveReadingLanes, rate: Float, time: Long, generation: Int, start: Long) {
                this.rate = rate
                startMs = start
                // Exercise the actual managed-before-callback preference used by exports.
                current = CurrentGlucoseSource.getFresh(300_000L, serial)
            }
        }
    }

    private class QueuedExecutor : AbstractExecutorService() {
        val pending = ArrayDeque<Runnable>()
        private var stopped = false
        override fun execute(command: Runnable) { check(!stopped); pending.addLast(command) }
        fun runNext() { check(pending.isNotEmpty()); pending.removeFirst().run() }
        override fun shutdown() { stopped = true }
        override fun shutdownNow(): MutableList<Runnable> { stopped = true; return pending.toMutableList().also { pending.clear() } }
        override fun isShutdown() = stopped
        override fun isTerminated() = stopped && pending.isEmpty()
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = isTerminated
    }

    private val serial = "X-222227QA01"
    private lateinit var driver: AiDexBleManager
    private lateinit var runtime: AiDexAlgorithmRuntime
    private lateinit var executor: QueuedExecutor
    private val room = sortedMapOf<Long, Float>()
    private val roomRaw = sortedMapOf<Long, Float>()
    private val queuedRoomWrites = ArrayList<() -> Unit>()
    private var references = DoubleArray(0)
    private var rawFit = 1L
    private var autoFit = 1L
    private var revision = 0L
    private var completionNotifications = 0
    private var roomWrites = 0
    private var roomAttempts = 0
    private var roomAccepts = true
    private var roomReadsFail = false
    private var lastRoomBatch = LongArray(0)
    private var seriesTransform: ((FloatArray, LongArray) -> FloatArray)? = null
    private val sourceHistoryRequests = ArrayList<Long?>()
    private var beforeRoomWrite: () -> Unit = {}
    private var previousApp: Applic? = null
    private var previousUnit = 0
    private var previousHistoryBridge: Any? = null
    private var previousCalibrationProvider: Any? = null
    private val historyField = HistoryRepositoryAccess::class.java.getDeclaredField("bridge").apply { isAccessible = true }
    private val calibrationField = CalibrationAccess::class.java.getDeclaredField("provider").apply { isAccessible = true }

    @Before fun setUp() {
        previousApp = Applic.app
        previousUnit = Applic.unit
        previousHistoryBridge = historyField.get(null)
        previousCalibrationProvider = calibrationField.get(null)
        Applic.app = RuntimeEnvironment.getApplication() as TestApplication
        Applic.unit = 0
        DecryptedFrames.complete = false
        DecryptedFrames.encryptedOpcodes.clear()
        Applic.app.getSharedPreferences("AiDexNativePrefs", Context.MODE_PRIVATE).edit().clear().commit()
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().clear().commit()
        AiDexSourceJournalBackup.file(Applic.app.filesDir, serial).parentFile!!.deleteRecursively()
        NativeInputs.start = System.currentTimeMillis() - 180_000L
        NativeInputs.historyWrites = 0
        NativeInputs.failHistoryWriteAt = 0
        NativeInputs.duringHistoryWrite = {}
        NativeInputs.historyWritesWhenFreed = -1
        NativeInputs.glucoseHistory = null
        roomAccepts = true
        roomReadsFail = false
        RefreshSink.statusRefreshes = 0
        SensorBluetooth.gattcallbacks.clear()
        ManagedCurrentSensor.clear()
        Applic.app.getSharedPreferences("calibration_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { CalibrationDatabase.getInstance(Applic.app).calibrationDao().deleteAll() }
        runBlocking {
            HistoryDatabase.getInstance(Applic.app).historyDao().deleteAllReadings()
            HistoryDatabase.getInstance(Applic.app).readingUncertaintyDao().deleteAll()
        }
        CalibrationManager.init(Applic.app)
        runBlocking { CalibrationManager.loadCalibrations() }
        clearIntegratedFitCaches()
        driver = AiDexBleManager(serial, 0L, 4)
        SensorBluetooth.gattcallbacks.add(driver)
        SensorIdentity.invalidateCaches()
        HistoryRepositoryAccess.register(Proxy.newProxyInstance(HistoryRepositoryBridge::class.java.classLoader,
            arrayOf(HistoryRepositoryBridge::class.java)) { _, method, args ->
            when (method.name) {
                "getHistoryForNotificationForSensor",
                "getHistoryForSensorBlocking",
                -> if (roomReadsFail) null else room.map { (time, value) ->
                    val unit = if (args!![2] as Boolean) 18.0182f else 1f
                    GlucosePoint(time, value / unit, (roomRaw[time] ?: 0f) / unit)
                }
                "getHistoryTimestampsForSensorBlocking" -> room.keys.toLongArray()
                "storeHistoryBatchBlocking" -> {
                    roomAttempts++
                    beforeRoomWrite()
                    if (!roomAccepts) return@newProxyInstance false
                    val times = args!![1] as LongArray
                    val values = args[2] as FloatArray
                    lastRoomBatch = times.copyOf()
                    val raws = args[3] as FloatArray
                    times.indices.forEach { room[times[it]] = values[it]; roomRaw[times[it]] = raws[it] }
                    roomWrites++
                    true
                }
                "storeCurrentReadingAsync" -> {
                    val time = args!![0] as Long
                    val value = args[1] as Float
                    // Deliberately delayed until after a Stock replay, reproducing
                    // the old unowned IO coroutine's harmful execution order.
                    queuedRoomWrites += { room[time] = value }
                    null
                }
                else -> error("Unexpected history operation: ${method.name}")
            }
        } as HistoryRepositoryBridge)
        CalibrationAccess.register(object : CalibrationProvider {
            override fun hasActiveCalibration(isRawMode: Boolean, sensorId: String?) = references.isNotEmpty()
            override fun getCalibratedValue(value: Float, timestamp: Long, isRawMode: Boolean, emitDiagnostics: Boolean, sensorId: String?) = value + 40f
            override fun getActiveCalibrationAnchors(sensorId: String?, isRawMode: Boolean) = if (isRawMode) DoubleArray(0) else references
            override fun getIntegratedCalibrationFingerprint(sensorId: String?, isRawMode: Boolean) = if (isRawMode) rawFit else autoFit
            override fun getIntegratedCalibratedSeries(values: FloatArray, timestamps: LongArray, isRawMode: Boolean, sensorId: String?) =
                seriesTransform?.invoke(values, timestamps) ?: FloatArray(values.size) { values[it] + 40f / if (Applic.unit == 1) 18.0182f else 1f }
            override fun notifyExternalCalibrationPipelineChanged() {
                completionNotifications++
                runtime.calibrationChanged(++revision)
            }
        })
        installRuntime()
        PublicationSink.rate = Float.NaN
        PublicationSink.current = null
    }

    private fun installRuntime(nativePointer: () -> Long = { 0L }) {
        executor = QueuedExecutor()
        val store = AiDexBleManager::class.java.getDeclaredMethod("storeAlgorithmLive", AiDexAlgorithmReading::class.java,
            AiDexAlgorithmReading::class.java, Int::class.javaPrimitiveType).apply { isAccessible = true }
        val publish = AiDexBleManager::class.java.getDeclaredMethod("publishAlgorithmReading", AiDexAlgorithmReading::class.java,
            Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        runtime = AiDexAlgorithmRuntime(Applic.app, serial, nativePointer, { false }, { NativeInputs.start }, { false },
            storeLive = { row, previous -> store.invoke(driver, row, previous, Natives.AIDEX_TREND_UNKNOWN) as AiDexAlgorithmReading },
            publish = { row, live -> publish.invoke(driver, row, live); Unit }, worker = executor,
            requestSourceHistory = { sourceHistoryRequests += it })
        AiDexBleManager::class.java.getDeclaredField("algorithmRuntime\$delegate").apply { isAccessible = true }
            .set(driver, lazyOf(runtime))
    }

    @After fun tearDown() {
        if (::runtime.isInitialized) runtime.close()
        historyField.set(null, previousHistoryBridge)
        calibrationField.set(null, previousCalibrationProvider)
        SensorBluetooth.gattcallbacks.clear()
        ManagedCurrentSensor.clear()
        SensorIdentity.invalidateCaches()
        Applic.unit = previousUnit
        Applic.app = previousApp
    }

    private fun sample(index: Int, factory: Float = 100f, raw: Float = Float.NaN) =
        runtime.source(NativeInputs.start + index * 60_000L, factory, raw, Float.NaN, AiDexSourceSample.LIVE)

    private fun choose(mode: Int) { assertTrue(runtime.select(mode)); executor.runNext() }

    private fun historyField(name: String) = AiDexBleManager::class.java.getDeclaredField(name).apply { isAccessible = true }
    /** The real response path: a CRC-validated frame, its trailer included. */
    private fun historyResponse(frame: ByteArray) {
        val crc = Crc16CcittFalse.checksum(frame)
        AiDexBleManager::class.java.getDeclaredMethod("handleF002Response", ByteArray::class.java, BluetoothGatt::class.java)
            .apply { isAccessible = true }.invoke(driver, frame + byteArrayOf(crc.toByte(), (crc shr 8).toByte()), newGatt())
    }
    private fun prepareHistoryPage() {
        driver.dataptr = 1L
        SuperGattCallback::class.java.getDeclaredField("sensorstartmsec").apply { isAccessible = true }.setLong(driver, NativeInputs.start)
        historyField("hasAuthoritativeSessionStart").setBoolean(driver, true)
        historyField("historyRawNextIndex").setInt(driver, 4) // 0x23 already downloaded through the end.
        historyField("historyBriefNextIndex").setInt(driver, 2)
        historyField("historyNewestOffset").setInt(driver, 4)
        historyField("historyDownloading").setBoolean(driver, true)
        @Suppress("UNCHECKED_CAST")
        val cache = historyField("calibratedGlucoseCache").get(driver) as MutableMap<Int, Int>
        cache.putAll(mapOf(2 to 105, 3 to 110))
    }
    private fun briefPage() = byteArrayOf(AiDexOpcodes.GET_HISTORIES.toByte(), 0, 2, 0,
        0xE8.toByte(), 3, 0, 0, 1, 0xE8.toByte(), 3, 0, 0, 1)

    @Test fun failedAdaptiveBackfillRefetchesFactoryPageAfterDriverRecreation() {
        runtime.record(listOf(sample(1)))
        choose(8)
        val journal = AiDexSourceJournalBackup.file(Applic.app.filesDir, serial)
        val saved = journal.readBytes()
        assertTrue(journal.delete())
        assertTrue(journal.mkdir()) // Force journal I/O failure, with no Room rows for this page.
        prepareHistoryPage()
        historyField("historyNewestOffset").setInt(driver, 3) // Raw cursor 4 is already caught up.
        historyResponse(briefPage())
        assertFalse(historyField("historyDownloading").getBoolean(driver))
        assertEquals(2, historyField("historyBriefNextIndex").getInt(driver))
        assertEquals(2, historyField("historyRawNextIndex").getInt(driver))
        assertFalse(room.containsKey(sample(2).timestampMs))
        assertFalse(room.containsKey(sample(3).timestampMs))
        assertEquals(0, NativeInputs.historyWrites)

        runtime.close()
        driver.dataptr = 0L
        assertTrue(journal.delete())
        journal.writeBytes(saved)
        driver = AiDexBleManager(serial, 0L, 4) // Load persisted cursors with an empty factory cache.
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.gattcallbacks.add(driver)
        installRuntime()
        executor.runNext() // Reconstruct Adaptive continuation from the saved minute.
        driver.dataptr = 1L
        SuperGattCallback::class.java.getDeclaredField("sensorstartmsec").apply { isAccessible = true }.setLong(driver, NativeInputs.start)
        historyField("hasAuthoritativeSessionStart").setBoolean(driver, true)
        historyResponse(byteArrayOf(AiDexOpcodes.GET_HISTORY_RANGE.toByte(), 0, 1, 0, 1, 0, 3, 0))
        assertEquals(2, historyField("historyRawNextIndex").getInt(driver))
        assertEquals("DOWNLOADING_CALIBRATED", historyField("historyPhase").get(driver).toString())
        historyResponse(byteArrayOf(AiDexOpcodes.GET_HISTORIES_RAW.toByte(), 0, 2, 0, 105, 0, 110, 0))
        historyResponse(briefPage())
        assertEquals(4, historyField("historyBriefNextIndex").getInt(driver))
        executor.runNext()
        for ((offset, factory) in listOf(2 to 105f, 3 to 110f)) {
            val time = sample(offset).timestampMs
            assertEquals(factory, runtime.controller.journal.atMinute(time / 60_000L)!!.factoryMgDl, 0f)
            assertNotNull(room[time])
        }
        assertEquals(0, NativeInputs.historyWrites) // Adaptive remains the only history writer.
        driver.dataptr = 0L
    }

    @Test fun stockBackfillStillStoresFactoryHistoryWhenJournalingFails() {
        val journal = AiDexSourceJournalBackup.file(Applic.app.filesDir, serial)
        assertTrue(journal.parentFile!!.mkdirs() || journal.parentFile!!.isDirectory)
        assertTrue(journal.mkdir())
        prepareHistoryPage()
        historyResponse(briefPage())
        assertEquals(4, historyField("historyBriefNextIndex").getInt(driver))
        assertTrue(historyField("historyDownloading").getBoolean(driver))
        assertEquals(2, NativeInputs.historyWrites)
        // No journal can refill an interrupted download's buffer, so Room has the rows already.
        assertEquals(105f, room[historyTime(2)]!!, 0f)
        assertEquals(110f, room[historyTime(3)]!!, 0f)
        driver.dataptr = 0L
    }

    @Test fun stockPageNeitherJournaledNorInRoomStaysPending() {
        val journal = AiDexSourceJournalBackup.file(Applic.app.filesDir, serial)
        assertTrue(journal.parentFile!!.mkdirs() || journal.parentFile!!.isDirectory)
        assertTrue(journal.mkdir())
        roomAccepts = false
        prepareHistoryPage()
        historyResponse(briefPage())
        assertPageKept()
        assertTrue(room.isEmpty())
        driver.dataptr = 0L
    }

    private fun historyTime(offset: Int) = NativeInputs.start + offset * 60_000L
    private fun setSensorStart(start: Long) =
        SuperGattCallback::class.java.getDeclaredField("sensorstartmsec").apply { isAccessible = true }.setLong(driver, start)

    private fun assertPageKept() {
        assertFalse(historyField("historyDownloading").getBoolean(driver))
        assertEquals(2, historyField("historyBriefNextIndex").getInt(driver))
        assertEquals(2, historyField("historyRawNextIndex").getInt(driver))
    }

    /** A new driver has only the persisted cursors, and none of the factory cache. */
    private fun reconnectWithRecreatedDriver() {
        runtime.close()
        driver.dataptr = 0L
        driver = AiDexBleManager(serial, 0L, 4)
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.gattcallbacks.add(driver)
        installRuntime()
        while (executor.pending.isNotEmpty()) executor.runNext()
        driver.dataptr = 1L
        setSensorStart(NativeInputs.start)
        historyField("hasAuthoritativeSessionStart").setBoolean(driver, true)
    }

    private fun downloadRowsTwoAndThree() {
        historyResponse(byteArrayOf(AiDexOpcodes.GET_HISTORY_RANGE.toByte(), 0, 1, 0, 1, 0, 3, 0))
        assertEquals("DOWNLOADING_CALIBRATED", historyField("historyPhase").get(driver).toString())
        historyResponse(byteArrayOf(AiDexOpcodes.GET_HISTORIES_RAW.toByte(), 0, 2, 0, 105, 0, 110, 0))
        historyResponse(briefPage())
        assertEquals(4, historyField("historyBriefNextIndex").getInt(driver))
        while (executor.pending.isNotEmpty()) executor.runNext()
        assertEquals(105f, room[historyTime(2)]!!, 0f)
        assertEquals(110f, room[historyTime(3)]!!, 0f)
        driver.dataptr = 0L
    }

    @Test fun historyPageWaitsForAMissingSensorStart() {
        prepareHistoryPage()
        historyField("historyNewestOffset").setInt(driver, 3)
        historyField("hasAuthoritativeSessionStart").setBoolean(driver, false)
        setSensorStart(0L)
        historyResponse(briefPage())
        assertPageKept()
        assertEquals(0, NativeInputs.historyWrites)
        assertTrue(runtime.controller.journal.snapshot().isEmpty())

        // Same connection: the start arrives, and the next download stores the page.
        historyField("hasAuthoritativeSessionStart").setBoolean(driver, true)
        setSensorStart(NativeInputs.start)
        downloadRowsTwoAndThree()
    }

    @Test fun historyPageWaitsForAMissingNativePointerAcrossReconnect() {
        prepareHistoryPage()
        historyField("historyNewestOffset").setInt(driver, 3)
        driver.dataptr = 0L
        historyResponse(briefPage())
        assertPageKept()
        assertTrue(room.isEmpty())
        assertTrue(runtime.controller.journal.snapshot().isEmpty())

        reconnectWithRecreatedDriver()
        assertEquals(2, historyField("historyBriefNextIndex").getInt(driver))
        downloadRowsTwoAndThree()
        assertEquals(2, NativeInputs.historyWrites)
    }

    @Test fun partlyWrittenHistoryPageIsFetchedAgainAfterReconnect() {
        prepareHistoryPage()
        historyField("historyNewestOffset").setInt(driver, 3)
        NativeInputs.failHistoryWriteAt = 2
        historyResponse(briefPage())
        assertPageKept()
        assertEquals(2, NativeInputs.historyWrites)

        NativeInputs.failHistoryWriteAt = 0
        reconnectWithRecreatedDriver()
        downloadRowsTwoAndThree()
        assertEquals(4, NativeInputs.historyWrites) // The whole page, the written row included.
    }

    @Test fun pageStoredBeforeAFailedOneStillReachesRoom() {
        prepareHistoryPage()
        historyResponse(briefPage())
        assertEquals(4, historyField("historyBriefNextIndex").getInt(driver))
        assertTrue(room.isEmpty()) // Buffered for the end of the download.
        @Suppress("UNCHECKED_CAST")
        (historyField("calibratedGlucoseCache").get(driver) as MutableMap<Int, Int>)[4] = 115
        driver.dataptr = 0L
        historyResponse(byteArrayOf(AiDexOpcodes.GET_HISTORIES.toByte(), 0, 4, 0, 0xE8.toByte(), 3, 0, 0, 1))
        assertEquals(4, historyField("historyBriefNextIndex").getInt(driver))
        while (executor.pending.isNotEmpty()) executor.runNext()
        assertEquals(setOf(historyTime(2), historyTime(3)), room.keys.toSet())
        assertFalse(runtime.failed)
    }

    @Test fun disconnectDuringADownloadKeepsStoredRowsAndRefetchesTheLostFactoryCache() {
        prepareHistoryPage()
        historyField("historyRawNextIndex").setInt(driver, 5)
        @Suppress("UNCHECKED_CAST")
        (historyField("calibratedGlucoseCache").get(driver) as MutableMap<Int, Int>)[4] = 115
        historyResponse(briefPage())
        AiDexBleManager::class.java.getDeclaredMethod("resetConnectionRuntimeState", String::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(driver, "disconnect", false)
        while (executor.pending.isNotEmpty()) executor.runNext()
        assertEquals(setOf(historyTime(2), historyTime(3)), room.keys.toSet())
        // Reconnecting within the same minute: 0x23 is refetched rather than skipped as caught up.
        historyResponse(byteArrayOf(AiDexOpcodes.GET_HISTORY_RANGE.toByte(), 0, 1, 0, 1, 0, 4, 0))
        assertEquals(4, historyField("historyRawNextIndex").getInt(driver))
        assertEquals("DOWNLOADING_CALIBRATED", historyField("historyPhase").get(driver).toString())
        driver.dataptr = 0L
    }

    private fun restartWithCaughtUpRawCursor(brief: Int) {
        Applic.app.getSharedPreferences("AiDexNativePrefs", Context.MODE_PRIVATE).edit()
            .putInt("historyRawNextIndex_$serial", 4).putInt("historyBriefNextIndex_$serial", brief).commit()
        reconnectWithRecreatedDriver()
        historyResponse(byteArrayOf(AiDexOpcodes.GET_HISTORY_RANGE.toByte(), 0, 1, 0, 1, 0, 3, 0))
        assertEquals("DOWNLOADING_CALIBRATED", historyField("historyPhase").get(driver).toString())
    }

    @Test fun restartAfterTheLastFactoryPageOfAFirstDownloadFetchesItAgain() {
        restartWithCaughtUpRawCursor(brief = 0)
        assertEquals(1, historyField("historyRawNextIndex").getInt(driver))
        assertEquals(1, historyField("historyBriefNextIndex").getInt(driver))
        downloadRowsTwoAndThree()
    }

    @Test fun restartBetweenFactoryAndRawPagesFetchesTheFactoryPageAgain() {
        restartWithCaughtUpRawCursor(brief = 2)
        assertEquals(2, historyField("historyRawNextIndex").getInt(driver))
        downloadRowsTwoAndThree()
    }

    private fun rangeTo(newest: Int) = historyResponse(byteArrayOf(AiDexOpcodes.GET_HISTORY_RANGE.toByte(), 0, 1, 0, 1, 0, newest.toByte(), 0))
    private fun rawPage(start: Int, vararg glucose: Int) = byteArrayOf(AiDexOpcodes.GET_HISTORIES_RAW.toByte(), 0, start.toByte(), 0) +
        glucose.flatMap { listOf(it.toByte(), (it shr 8).toByte()) }
    private fun briefRows(start: Int, vararg valid: Boolean) = byteArrayOf(AiDexOpcodes.GET_HISTORIES.toByte(), 0, start.toByte(), 0) +
        valid.flatMap { if (it) listOf<Byte>(0xE8.toByte(), 3, 0, 0, 1) else listOf<Byte>(0, 0, 0, 0, 0) }

    @Test fun factoryPageCrcIsNotAnotherReading() {
        prepareHistoryPage()
        @Suppress("UNCHECKED_CAST")
        val cache = historyField("calibratedGlucoseCache").get(driver) as MutableMap<Int, Int>
        cache.clear()
        historyField("historyRawNextIndex").setInt(driver, 2)
        historyField("historyNewestOffset").setInt(driver, 6)
        historyResponse(rawPage(2, 105, 100))
        assertEquals(mapOf(2 to 105, 3 to 100), cache)
        assertEquals(4, historyField("historyRawNextIndex").getInt(driver)) // The real minute 4 is next.
        driver.dataptr = 0L
    }

    @Test fun emptyFactoryPageStillMovesOnToRawHistory() {
        prepareHistoryPage()
        historyField("historyRawNextIndex").setInt(driver, 4)
        historyField("historyPhase").set(driver, historyField("historyPhase").type.enumConstants!!.first { it.toString() == "DOWNLOADING_CALIBRATED" })
        historyResponse(rawPage(4))
        assertEquals("DOWNLOADING_RAW", historyField("historyPhase").get(driver).toString())
        assertEquals(4, historyField("historyRawNextIndex").getInt(driver))
        driver.dataptr = 0L
    }

    /** Minute 4 has raw data and a 0x23 sentinel, so it is stored with minute 3's factory glucose. */
    private fun resumeAtTheSentinelRow() = resumeAtTheRow(factoryGlucose = 1023, stored = 110f)

    private fun failAtTheSentinelRow() {
        NativeInputs.start = System.currentTimeMillis() - 600_000L
        prepareHistoryPage()
        historyField("historyRawNextIndex").setInt(driver, 5)
        historyResponse(briefPage())
        driver.dataptr = 0L // Fails before the row is journaled, so only the retry can store it.
        historyResponse(briefRows(4, true))
        assertEquals(4, historyField("historyBriefNextIndex").getInt(driver))
        assertEquals(4, historyField("historyRawNextIndex").getInt(driver))
        driver.dataptr = 1L
    }

    @Test fun retriedRowKeepsThePrecedingFactoryGlucoseAfterReconnect() {
        failAtTheSentinelRow()
        disconnect()
        resumeAtTheSentinelRow()
    }

    @Test fun retriedRowKeepsThePrecedingFactoryGlucoseAfterRestart() {
        failAtTheSentinelRow()
        reconnectWithRecreatedDriver()
        resumeAtTheSentinelRow()
    }

    @Test fun precedingFactoryGlucoseIsNotUsedAtAnotherCursorOrAfterCompletion() {
        failAtTheSentinelRow()
        historyField("historyBriefNextIndex").setInt(driver, 3) // Repair rewound past it.
        rangeTo(4)
        assertNull(historyField("lastCalibratedGlucoseFallback").get(driver))
        historyField("historyBriefNextIndex").setInt(driver, 4)
        rangeTo(4)
        assertEquals(110, historyField("lastCalibratedGlucoseFallback").get(driver))
        historyField("historyBriefNextIndex").setInt(driver, 5) // Caught up.
        AiDexBleManager::class.java.getDeclaredMethod("onHistoryDownloadComplete").apply { isAccessible = true }.invoke(driver)
        historyField("historyBriefNextIndex").setInt(driver, 4)
        rangeTo(4)
        assertNull(historyField("lastCalibratedGlucoseFallback").get(driver))
        driver.dataptr = 0L
    }

    @Test fun pageOfAllZeroRowsDoesNotHideLaterReadings() {
        NativeInputs.start = System.currentTimeMillis() - 600_000L
        prepareHistoryPage()
        historyField("historyNewestOffset").setInt(driver, 5)
        historyField("historyRawNextIndex").setInt(driver, 6)
        @Suppress("UNCHECKED_CAST")
        (historyField("calibratedGlucoseCache").get(driver) as MutableMap<Int, Int>).putAll(mapOf(4 to 115, 5 to 120))
        historyResponse(briefRows(2, false, false))
        assertTrue(historyField("historyDownloading").getBoolean(driver))
        assertEquals(4, historyField("historyBriefNextIndex").getInt(driver))
        historyResponse(briefRows(4, true, true))
        assertFalse(historyField("historyDownloading").getBoolean(driver))
        assertEquals(6, historyField("historyBriefNextIndex").getInt(driver))
        assertEquals(setOf(historyTime(4), historyTime(5)), room.keys.toSet())
        driver.dataptr = 0L
    }

    /** Minutes 2 and 3 are stored; minute 4, the newest, has no raw data yet. */
    private fun endAtAnAllZeroRow(factoryGlucose: Int?) {
        NativeInputs.start = System.currentTimeMillis() - 600_000L
        prepareHistoryPage()
        historyField("historyRawNextIndex").setInt(driver, 5)
        @Suppress("UNCHECKED_CAST")
        if (factoryGlucose != null) (historyField("calibratedGlucoseCache").get(driver) as MutableMap<Int, Int>)[4] = factoryGlucose
        historyResponse(briefPage())
        historyResponse(briefRows(4, false))
        assertFalse(historyField("historyDownloading").getBoolean(driver))
        assertEquals(4, historyField("historyBriefNextIndex").getInt(driver))
        while (executor.pending.isNotEmpty()) executor.runNext()
        assertEquals(setOf(historyTime(2), historyTime(3)), room.keys.toSet())
    }

    private fun resumeAtTheRow(factoryGlucose: Int, stored: Float) {
        rangeTo(4)
        assertEquals("DOWNLOADING_CALIBRATED", historyField("historyPhase").get(driver).toString())
        historyResponse(rawPage(4, factoryGlucose))
        historyResponse(briefRows(4, true))
        assertEquals(5, historyField("historyBriefNextIndex").getInt(driver))
        while (executor.pending.isNotEmpty()) executor.runNext()
        assertEquals(stored, room[historyTime(4)]!!, 0f)
        driver.dataptr = 0L
    }

    private fun disconnect() = AiDexBleManager::class.java
        .getDeclaredMethod("resetConnectionRuntimeState", String::class.java, Boolean::class.javaPrimitiveType)
        .apply { isAccessible = true }.invoke(driver, "disconnect", false)

    @Test fun rowThatWasAllZeroAtTheEndIsStoredOnTheNextDownload() {
        endAtAnAllZeroRow(factoryGlucose = 115)
        resumeAtTheRow(factoryGlucose = 115, stored = 115f)
    }

    @Test fun rowThatWasAllZeroAtTheEndIsStoredAfterReconnect() {
        endAtAnAllZeroRow(factoryGlucose = 115)
        disconnect()
        resumeAtTheRow(factoryGlucose = 115, stored = 115f)
    }

    @Test fun rowThatWasAllZeroAtTheEndKeepsItsFallbackAfterReconnect() {
        endAtAnAllZeroRow(factoryGlucose = null)
        disconnect()
        resumeAtTheRow(factoryGlucose = 1023, stored = 110f)
    }

    @Test fun rowThatWasAllZeroAtTheEndKeepsItsFallbackAfterRestart() {
        endAtAnAllZeroRow(factoryGlucose = null)
        reconnectWithRecreatedDriver()
        resumeAtTheRow(factoryGlucose = 1023, stored = 110f)
    }

    @Test fun rawPageWithoutRowsEndsTheDownloadWhereItIs() {
        prepareHistoryPage()
        historyResponse(byteArrayOf(AiDexOpcodes.GET_HISTORIES.toByte(), 0, 2, 0, 0))
        assertFalse(historyField("historyDownloading").getBoolean(driver))
        assertEquals(2, historyField("historyBriefNextIndex").getInt(driver))
        assertEquals(2, historyField("historyRawNextIndex").getInt(driver))
        driver.dataptr = 0L
    }

    private val free = SuperGattCallback::class.java.getDeclaredMethod("free").apply { isAccessible = true }

    private fun tearDownDuringTheFirstHistoryWrite(): Thread {
        val teardown = Thread { free.invoke(driver) }
        NativeInputs.duringHistoryWrite = {
            if (teardown.state == Thread.State.NEW) {
                teardown.start()
                // Either it waits for the page, or it is done and the rest writes to freed memory.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (teardown.state != Thread.State.BLOCKED && teardown.isAlive && System.nanoTime() < deadline) Thread.sleep(1)
            }
        }
        return teardown
    }

    private fun assertFreedAfterTwoHistoryWrites(teardown: Thread) {
        teardown.join(10_000L)
        assertFalse(teardown.isAlive)
        assertEquals(2, NativeInputs.historyWrites)
        assertEquals(2, NativeInputs.historyWritesWhenFreed)
        assertEquals(0L, driver.dataptr)
    }

    @Test fun teardownWaitsForTheHistoryPageBeingWritten() {
        prepareHistoryPage()
        val teardown = tearDownDuringTheFirstHistoryWrite()
        historyResponse(briefPage())
        assertFreedAfterTwoHistoryWrites(teardown)
    }

    /** The runtime as the manager itself builds it, native access and worker thread included. */
    private fun useTheManagersOwnRuntime() {
        runtime.close()
        driver = AiDexBleManager(serial, 1L, 4)
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.gattcallbacks.add(driver)
        @Suppress("UNCHECKED_CAST")
        runtime = (historyField("algorithmRuntime\$delegate").get(driver) as Lazy<AiDexAlgorithmRuntime>).value
        awaitReplay()
        runtime.record(listOf(sample(1), sample(2)))
    }

    private fun awaitReplay() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (runtime.isRebuilding() && System.nanoTime() < deadline) Thread.sleep(1)
        assertFalse(runtime.isRebuilding())
    }

    @Test fun teardownWaitsForTheReplayBeingMirrored() {
        useTheManagersOwnRuntime()
        val teardown = tearDownDuringTheFirstHistoryWrite()
        assertTrue(runtime.select(8))
        awaitReplay()
        assertFreedAfterTwoHistoryWrites(teardown)
        assertFalse(runtime.failed)
    }

    @Test fun replayDoesNotMirrorIntoAWrapperFreedSinceItStarted() {
        useTheManagersOwnRuntime()
        beforeRoomWrite = { free.invoke(driver) }
        assertTrue(runtime.select(8))
        awaitReplay()
        assertEquals(2, room.size)
        assertEquals(0, NativeInputs.historyWrites)
        assertTrue(runtime.failed) // The mirror is owed, not done.
    }

    @Test fun discardedHistoryRowsAdvanceWithoutAnyStore() {
        prepareHistoryPage()
        driver.dataptr = 0L
        @Suppress("UNCHECKED_CAST")
        (historyField("calibratedGlucoseCache").get(driver) as MutableMap<Int, Int>).clear() // 0x23 held sentinels only.
        historyResponse(briefPage())
        assertEquals(4, historyField("historyBriefNextIndex").getInt(driver))
        assertTrue(historyField("historyDownloading").getBoolean(driver))
        assertTrue(room.isEmpty())
    }

    @Test fun aRowPastTheAnnouncedRangeStaysAheadOfBothCursors() {
        prepareHistoryPage()
        historyField("historyNewestOffset").setInt(driver, 2)
        historyResponse(byteArrayOf(AiDexOpcodes.GET_HISTORIES_RAW.toByte(), 0, 2, 0, 105, 0, 110, 0))
        historyResponse(briefPage())
        assertEquals(3, historyField("historyRawNextIndex").getInt(driver))
        assertEquals(3, historyField("historyBriefNextIndex").getInt(driver))
        assertEquals(1, NativeInputs.historyWrites)
        driver.dataptr = 0L
    }

    @Test fun aClosedSensorNeverMovesItsCursor() {
        prepareHistoryPage()
        runtime.close()
        historyResponse(briefPage())
        assertEquals(2, historyField("historyBriefNextIndex").getInt(driver))
        driver.dataptr = 0L
    }

    @Test fun stockReleaseGapIsRefetchedBeforePendingStockRestoration() {
        runtime.record(listOf(sample(1), sample(2)))
        choose(9)
        val missed = sample(3, 105f).copy(origin = AiDexSourceSample.HISTORY)
        runtime.close()
        room[missed.timestampMs] = 110f // Stock release wrote Auto without our journal.
        installRuntime()
        executor.runNext()
        assertEquals(listOf(missed.timestampMs), sourceHistoryRequests)
        assertNull(runtime.controller.journal.atMinute(missed.minute))
        assertEquals(1, roomWrites)
        assertTrue(runtime.isRebuilding())
        assertFalse(runtime.failed)

        // Live/UI triggers neither recompute/commit history nor repeat downloads.
        val incoming = sample(4, 115f)
        assertTrue(runtime.live(incoming))
        assertEquals(155f, room[incoming.timestampMs]!!, 0f)
        executor.runNext()
        choose(0)
        assertEquals(1, sourceHistoryRequests.size)
        assertEquals(2, roomWrites)
        assertTrue(driver.integratesUserCalibration(false))

        runtime.record(listOf(missed)) // Authentic 0x23/0x24 recovery.
        runtime.historyComplete()
        executor.runNext()
        assertEquals(listOf(missed.timestampMs, null), sourceHistoryRequests)
        assertEquals(105f, room[missed.timestampMs]!!, 0f)
        assertEquals(115f, room[incoming.timestampMs]!!, 0f)
        assertEquals(AiDexAlgorithmSelection.STOCK, runtime.controller.appliedSelection)
        assertEquals(incoming.timestampMs, runtime.latestPublished!!.source.timestampMs)
        assertFalse(driver.integratesUserCalibration(false))
        assertFalse(runtime.isRebuilding())
        assertFalse(runtime.failed)
        assertTrue(executor.pending.isEmpty())
    }

    @Test fun incompleteRecoveryStopsRetryingAndRestartRequestsOriginalsAgain() {
        runtime.record(listOf(sample(1)))
        choose(9)
        val missed = sample(2, 110f)
        runtime.close()
        room[missed.timestampMs] = 110f
        installRuntime()
        executor.runNext()
        runtime.historyComplete() // Timeout/expired raw page did not fill the hole.
        executor.runNext()
        assertTrue(runtime.failed)
        assertFalse(runtime.isRebuilding())
        repeat(3) { runtime.requestReplay(); executor.runNext() }
        assertEquals(listOf(missed.timestampMs), sourceHistoryRequests)
        assertEquals(1, roomWrites)
        assertTrue(executor.pending.isEmpty())

        runtime.close()
        installRuntime()
        executor.runNext()
        assertEquals(listOf(missed.timestampMs, missed.timestampMs), sourceHistoryRequests)
        runtime.sourceHistoryUnavailable(missed.timestampMs)
        assertTrue(runtime.failed)
        assertFalse(runtime.isRebuilding())
        runtime.record(listOf(missed.copy(origin = AiDexSourceSample.HISTORY)))
        runtime.historyComplete()
        executor.runNext()
        assertFalse(runtime.failed)
        assertEquals(150f, room[missed.timestampMs]!!, 0f)
        assertTrue(driver.integratesUserCalibration(false))
        assertTrue(executor.pending.isEmpty())
    }

    @Test fun emptyJournalAfterRestoreAlsoRequestsAuthenticFactoryHistory() {
        runtime.record(listOf(sample(1)))
        choose(9)
        val original = runtime.controller.journal.first()!!
        runtime.close()
        AiDexSourceJournalBackup.file(Applic.app.filesDir, serial).delete()
        installRuntime()
        executor.runNext()
        assertEquals(listOf(original.timestampMs), sourceHistoryRequests)
        assertTrue(runtime.controller.journal.snapshot().isEmpty())
        assertEquals(140f, room[original.timestampMs]!!, 0f)
        assertEquals(1, roomWrites)
    }

    @Test fun managerRepairSurvivesInFlightRangeAndRewindsBothDownloadCursors() {
        fun field(name: String) = AiDexBleManager::class.java.getDeclaredField(name).apply { isAccessible = true }
        val request = AiDexBleManager::class.java.getDeclaredMethod("requestOriginalHistoryRecovery", Long::class.javaObjectType)
            .apply { isAccessible = true }
        val range = AiDexBleManager::class.java.getDeclaredMethod("handleHistoryRangeResponse", ByteArray::class.java)
            .apply { isAccessible = true }
        val complete = AiDexBleManager::class.java.getDeclaredMethod("onHistoryDownloadComplete").apply { isAccessible = true }
        val handler = field("handler").get(driver) as Handler
        field("hasAuthoritativeSessionStart").setBoolean(driver, true)
        field("historyRawNextIndex").setInt(driver, 2)
        field("historyBriefNextIndex").setInt(driver, 2)
        field("phase").set(driver, AiDexBleManager.Phase.STREAMING)
        DecryptedFrames.complete = true
        val bytes = byteArrayOf(AiDexOpcodes.GET_HISTORY_RANGE.toByte(), 0, 1, 0, 1, 0, 2, 0)
        range.invoke(driver, bytes) // Ordinary download was planned before recovery.
        val missingTime = sample(1).timestampMs
        request.invoke(driver, missingTime)
        Shadows.shadowOf(handler.looper).idle()
        assertEquals(missingTime, field("sourceHistoryRepairTime").get(driver))
        assertNull(field("activeHistoryRepairTime").get(driver))
        assertEquals(0, DecryptedFrames.encryptedOpcodes.count { it == AiDexOpcodes.GET_HISTORY_RANGE })
        complete.invoke(driver)
        Shadows.shadowOf(handler.looper).idle()
        assertEquals(1, DecryptedFrames.encryptedOpcodes.count { it == AiDexOpcodes.GET_HISTORY_RANGE })
        range.invoke(driver, bytes) // Next range/reconnect incorporates the retained repair.
        assertEquals(1, field("historyRawNextIndex").getInt(driver))
        assertEquals(1, field("historyBriefNextIndex").getInt(driver))
        assertEquals(missingTime, field("activeHistoryRepairTime").get(driver))
        request.invoke(driver, null)
        Shadows.shadowOf(handler.looper).idle()
        assertNull(field("sourceHistoryRepairTime").get(driver))
        runtime.close()
        request.invoke(driver, missingTime)
        Shadows.shadowOf(handler.looper).idle()
        assertNull(field("sourceHistoryRepairTime").get(driver))
    }

    @Test fun pendingRepairDoesNotRetryQuarantinedPreResetHistory() {
        fun field(name: String) = AiDexBleManager::class.java.getDeclaredField(name).apply { isAccessible = true }
        field("sourceHistoryRepairTime").set(driver, sample(1).timestampMs)
        field("postResetRequestedAtMs").setLong(driver, System.currentTimeMillis())
        field("phase").set(driver, AiDexBleManager.Phase.STREAMING)
        DecryptedFrames.complete = true
        AiDexBleManager::class.java.getDeclaredMethod("handleHistoryRangeResponse", ByteArray::class.java)
            .apply { isAccessible = true }.invoke(driver,
                byteArrayOf(AiDexOpcodes.GET_HISTORY_RANGE.toByte(), 0, 1, 0, 1, 0, 40, 0))
        val handler = field("handler").get(driver) as Handler
        Shadows.shadowOf(handler.looper).idle()
        assertEquals(0, DecryptedFrames.encryptedOpcodes.count { it == AiDexOpcodes.GET_HISTORY_RANGE })
        assertEquals(41, field("historyRawNextIndex").getInt(driver))
    }

    @Test fun completionRevisionDoesNotScheduleAnotherCalibratedReplay() {
        runtime.record(listOf(sample(0), sample(1)))
        choose(9)
        assertEquals(1, completionNotifications)
        assertEquals(1, roomWrites)
        assertFalse(runtime.controller.needsReplay())
        assertFalse(runtime.isRebuilding())
        assertTrue(executor.pending.isEmpty())
        runtime.calibrationChanged(++revision) // another cache-only invalidation
        assertTrue(executor.pending.isEmpty())
        assertEquals(1, roomWrites)
    }

    @Test fun internalCalibrationDoesNotConsumeHiddenManualRawReferences() {
        runBlocking {
            CalibrationDatabase.getInstance(Applic.app).calibrationDao().insert(
                CalibrationEntity(timestamp = NativeInputs.start + 120 * 60_000L, sensorId = serial,
                    sensorValue = 100f, sensorValueRaw = 100f, userValue = 130f, isRawMode = true))
            CalibrationManager.loadCalibrations()
        }
        CalibrationAccess.register(MobileCalibrationProvider)
        CalibrationManager.setEnabledForMode(false, false, serial)
        assertTrue(CalibrationManager.getVisibleCalibrations(false, serial).isEmpty())
        assertEquals(1, CalibrationManager.getVisibleCalibrations(true, serial).size)
        runtime.record((0..200).map { sample(it, raw = 100f) })
        choose(8)
        val withoutInternalCalibration = room.toMap()
        choose(9)
        assertEquals("The Auto reference set is empty even though Raw has a manual calibration",
            withoutInternalCalibration, room)
        CalibrationManager.setEnabledForMode(false, true, serial)
        executor.runNext()
        assertEquals("An enabled Auto lane with no Auto points also has no correction", withoutInternalCalibration, room)
        CalibrationManager.setEnabledForMode(false, false, serial)
        executor.runNext()
        assertEquals(withoutInternalCalibration, room)
        assertTrue(CalibrationManager.isEnabledForMode(true, serial))
        runtime.close()
        installRuntime()
        executor.runNext()
        assertEquals("Restart must not resurrect Raw references into Auto", withoutInternalCalibration, room)
    }

    @Test fun autoReferenceEnablementControlsTheInternalModelWithoutRawOrOtherSensorLeakage() {
        val dao = CalibrationDatabase.getInstance(Applic.app).calibrationDao()
        var auto = CalibrationEntity(timestamp = NativeInputs.start + 150 * 60_000L, sensorId = serial,
            sensorValue = 100f, sensorValueRaw = 100f, userValue = 120f, isEnabled = false)
        runBlocking {
            dao.insert(CalibrationEntity(timestamp = NativeInputs.start + 120 * 60_000L, sensorId = serial,
                sensorValue = 100f, sensorValueRaw = 100f, userValue = 140f, isRawMode = true))
            dao.insert(CalibrationEntity(timestamp = NativeInputs.start + 110 * 60_000L, sensorId = "X-OTHER",
                sensorValue = 100f, sensorValueRaw = 100f, userValue = 160f))
            dao.insert(auto)
            auto = dao.getAllSync().single { it.sensorId == serial && !it.isRawMode }
            CalibrationManager.loadCalibrations()
        }
        CalibrationAccess.register(MobileCalibrationProvider)
        runtime.record((0..200).map { sample(it, raw = 100f) })
        choose(8)
        val baseline = room.toMap()
        choose(9)
        assertEquals("Disabled Auto points and other sensor points are not references", baseline, room)

        runBlocking { dao.update(auto.copy(isEnabled = true)); CalibrationManager.loadCalibrations() }
        executor.runNext()
        assertEquals(baseline.filterKeys { it < auto.timestamp }, room.filterKeys { it < auto.timestamp })
        assertTrue(room.getValue(sample(151).timestampMs) > baseline.getValue(sample(151).timestampMs) + 10f)
        val corrected = room.toMap()
        CalibrationManager.setEnabledForMode(false, false, serial)
        executor.runNext()
        assertEquals("The Auto disable control must undo internal correction too", baseline, room)
        CalibrationManager.setEnabledForMode(false, true, serial)
        executor.runNext()
        assertEquals(corrected, room)
        runBlocking { dao.update(auto.copy(isEnabled = false)); CalibrationManager.loadCalibrations() }
        executor.runNext()
        assertEquals(baseline, room)

        runBlocking {
            val raw = dao.getAllSync().single { it.sensorId == serial && it.isRawMode }
            dao.update(raw.copy(userValue = 150f))
            CalibrationManager.loadCalibrations()
        }
        assertTrue("Editing an unrelated Raw reference must not rebuild Auto", executor.pending.isEmpty())
        assertEquals(baseline, room)
    }

    @Test fun journalFingersticksSharedWithAutoRemainEligibleWhenRawIsDisabled() {
        runBlocking {
            CalibrationDatabase.getInstance(Applic.app).calibrationDao().insert(
                CalibrationEntity(timestamp = NativeInputs.start + 120 * 60_000L, sensorId = serial,
                    sensorValue = 100f, sensorValueRaw = 100f, userValue = 130f,
                    isRawMode = true, journalEntryId = 123L))
            CalibrationManager.loadCalibrations()
        }
        CalibrationManager.setEnabledForMode(true, false, serial)
        CalibrationAccess.register(MobileCalibrationProvider)
        assertEquals(1, CalibrationManager.getVisibleCalibrations(false, serial).size)
        runtime.record((0..200).map { sample(it, raw = 100f) })
        choose(9)
        assertTrue(room.getValue(sample(121).timestampMs) > 120f)
    }

    @Test fun historyMergeUsesTheSameAutoReferenceEligibilityAsLiveReplay() {
        runBlocking {
            CalibrationDatabase.getInstance(Applic.app).calibrationDao().insert(
                CalibrationEntity(timestamp = NativeInputs.start + 120 * 60_000L, sensorId = serial,
                    sensorValue = 100f, sensorValueRaw = 100f, userValue = 130f, isRawMode = true))
            CalibrationManager.loadCalibrations()
        }
        CalibrationAccess.register(MobileCalibrationProvider)
        runtime.record((0..200).map { sample(it, raw = 100f) })
        choose(9)
        val source = sample(160, raw = 100f)
        importPackage(packageSettings(stockSettingsPreferences()),
            JSONArray().put(backupReading(source, 100f)), backupSources(source))
        val imported = runBlocking { HistoryDatabase.getInstance(Applic.app).historyDao()
            .getSensorReadingsAtTimestamps(serial, listOf(source.timestampMs)).single() }
        assertEquals(100f, imported.value, 0.001f)
    }

    @Test fun genericNativeSyncIsDisabledForLiveAndRetainedAiDexInEveryMode() {
        assertFalse(driver.shouldUseNativeHistorySync())
        assertFalse(SensorIdentity.shouldUseNativeHistorySync(serial))
        runtime.record(listOf(sample(1)))
        choose(9)
        assertFalse(SensorIdentity.shouldUseNativeHistorySync(serial))
        choose(0)
        assertFalse(SensorIdentity.shouldUseNativeHistorySync(serial))
        removeKeepingHistory()
        assertFalse(SensorIdentity.shouldUseNativeHistorySync(serial))
        assertFalse(SensorIdentity.shouldUseNativeHistorySync(serial.removePrefix("X-")))
        assertEquals(serial, SensorIdentity.resolveRoomStorageSensorId(serial.removePrefix("X-")))
    }

    // On a Clone receiver only native storage gets the sender's readings, so Room
    // must be fed from it even though the (paused) AiDEX callback is registered.
    @Test fun mirroredAiDexOnAReceiverSyncsNativeHistory() {
        assertFalse(SensorIdentity.shouldUseNativeHistorySync(serial))
        assertTrue(CloneSensorRegistry.markCloneSensor(serial, CloneTransport.LOCAL_ICE.code, "test-connection"))
        assertTrue(SensorIdentity.shouldUseNativeHistorySync(serial))
        assertTrue(SensorIdentity.shouldUseNativeHistorySync(serial.removePrefix("X-")))
    }

    @Test fun irrecoverableOriginalMinuteNeverStopsNewFactoryReadingsOrPublication() {
        runtime.record(listOf(sample(1)))
        choose(9)
        val lost = sample(2)
        room[lost.timestampMs] = 100f
        runtime.close()
        installRuntime()
        executor.runNext()
        runtime.sourceHistoryUnavailable(lost.timestampMs)
        choose(0) // Historical ownership stays calibrated while Stock is pending.
        assertTrue(runtime.failed)
        for (index in 3..5) {
            val source = sample(index, 110f + index)
            assertTrue(runtime.live(source))
            executor.runNext()
            assertEquals(source.timestampMs, runtime.latestPublished!!.source.timestampMs)
            assertEquals(source.factoryMgDl + 40f, room[source.timestampMs]!!, 0f)
            assertNull(runtime.latestPublished!!.uncertainty)
            assertTrue(driver.integratesUserCalibration(false))
        }
        assertTrue(executor.pending.isEmpty())
        assertNull(runtime.controller.journal.atMinute(lost.minute))
    }

    @Test fun stockRestartOwnsMissingFactoryHistoryBeforeFirstAdaptiveSelection() {
        runtime.record(listOf(sample(1)))
        Applic.app.getSharedPreferences("AiDexNativePrefs", Context.MODE_PRIVATE).edit()
            .putBoolean("algorithmSourceBootstrapped_$serial", true).commit()
        val collectedByStockRelease = sample(2, 110f)
        room[collectedByStockRelease.timestampMs] = 110f
        runtime.close()
        installRuntime()
        executor.runNext()
        assertEquals(110f, runtime.controller.journal.atMinute(collectedByStockRelease.minute)!!.factoryMgDl, 0f)
        assertEquals(100f, room[sample(1).timestampMs]!!, 0f)
        choose(9)
        assertEquals(150f, room[collectedByStockRelease.timestampMs]!!, 0f)
    }

    private fun stockSettingsPreferences() = JSONObject().put("AiDexNativePrefs", JSONObject().put("values",
        JSONObject().put("algorithmMode_$serial", JSONObject().put("type", "int").put("value", 0))
            .put("algorithmAppliedMode_$serial", JSONObject().put("type", "int").put("value", 0))
            .put("algorithmEverAdaptive_$serial", JSONObject().put("type", "boolean").put("value", false))))

    @Test fun stockSettingsImportPreservesRetainedInternallyCalibratedHistoryOwnership() {
        saveRealAutoReference()
        runtime.record(listOf(sample(1)))
        choose(9)
        val last = room.entries.last()
        removeKeepingHistory()
        SettingsExporter.importSharedPreferences(Applic.app, stockSettingsPreferences())
        val prefs = Applic.app.getSharedPreferences("AiDexNativePrefs", Context.MODE_PRIVATE)
        assertEquals(0, prefs.getInt("algorithmMode_$serial", -1))
        assertEquals(9, prefs.getInt("algorithmAppliedMode_$serial", -1))
        assertTrue(prefs.getBoolean("algorithmEverAdaptive_$serial", false))
        assertTrue(ManagedSensorRuntime.integratesUserCalibration(serial, false))
        assertEquals(140f, CalibrationManager.getCalibratedValue(last.value, last.key, false, false, serial), 0f)
        assertEquals(140f, room[last.key]!!, 0f)
    }

    private fun packageSettings(preferences: JSONObject) = JSONObject()
        .put("schema", SettingsExporter.SCHEMA).put("schemaVersion", 1)
        .put("sharedPreferences", preferences).put("nativeSettingsFiles", JSONObject())

    private fun packagePayload(settings: JSONObject, readings: JSONArray?, journals: JSONObject? = null): JSONObject {
        val payload = JSONObject().put("schema", ExportPackageExporter.SCHEMA).put("schemaVersion", 1)
            .put("settings", settings)
        if (readings != null) payload.put("history", JSONObject().put("readings", readings)
            .put("journalEntries", JSONArray()).put("journalInsulinPresets", JSONArray()).put("journalFoods", JSONArray()))
        if (journals != null) payload.getJSONObject("history").put("sensorSourceJournals", journals)
        return payload
    }

    private fun importPackage(settings: JSONObject, readings: JSONArray?, journals: JSONObject? = null) = runBlocking {
        val payload = packagePayload(settings, readings, journals)
        val file = java.io.File(Applic.app.cacheDir, "aidex-restore.json").apply { writeText(payload.toString()) }
        try { ExportPackageExporter.importFromJson(Applic.app, Uri.fromFile(file)).getOrThrow() }
        finally { file.delete() }
    }

    private fun backupSources(vararg sources: AiDexSourceSample): JSONObject {
        val file = java.io.File(Applic.app.cacheDir, "aidex-source-fixture.bin")
        file.delete()
        val bytes = try { AiDexSampleJournal(file).apply { appendAll(sources.toList()) }.bytes() } finally { file.delete() }
        val path = AiDexSourceJournalBackup.file(Applic.app.filesDir, serial).relativeTo(Applic.app.filesDir).invariantSeparatorsPath
        return JSONObject().put(path, JSONObject().put("byteCount", bytes.size)
            .put("base64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)))
    }

    private fun backupReading(source: AiDexSourceSample, value: Float, sensor: String = serial) = JSONObject()
        .put("timestamp", source.timestampMs).put("sensorSerial", sensor).put("valueMgDl", value).put("rawValueMgDl", 100f)

    private fun putRetained(source: AiDexSourceSample, value: Float) = runBlocking {
        HistoryDatabase.getInstance(Applic.app).historyDao().insertAll(listOf(
            HistoryReading(timestamp = source.timestampMs, sensorSerial = serial, value = value, rawValue = 100f, rate = null)))
    }

    private fun retainedRows() = runBlocking { HistoryDatabase.getInstance(Applic.app).historyDao().getReadingsSinceForSensor(serial, 0L) }

    @Test fun olderStockBackupKeepsNewerCalibratedRowsAndRebuildsIncomingFromBackupOriginals() {
        saveRealAutoReference()
        val late = sample(10)
        runtime.record(listOf(sample(0), late))
        choose(9)
        putRetained(late, 180f)
        removeKeepingHistory()
        val early = sample(1)
        runBlocking { HistoryDatabase.getInstance(Applic.app).readingUncertaintyDao().insertAll(listOf(
            tk.glucodata.data.ReadingUncertainty(serial, late.minute * 60_000L, 170f, 190f, 0.9f, null, null),
            tk.glucodata.data.ReadingUncertainty(serial, early.minute * 60_000L, 90f, 110f, 0.9f, null, null))) }
        importPackage(packageSettings(stockSettingsPreferences()), JSONArray().put(backupReading(early, 100f)), backupSources(early))
        val rows = retainedRows()
        assertEquals(listOf(early.timestampMs, late.timestampMs), rows.map { it.timestamp })
        assertEquals(140f, rows.first().value, 0.001f)
        assertEquals(180f, rows.last().value, 0f)
        val prefs = Applic.app.getSharedPreferences("AiDexNativePrefs", 0)
        assertEquals(0, prefs.getInt("algorithmMode_$serial", -1))
        assertEquals(9, prefs.getInt("algorithmAppliedMode_$serial", -1))
        for (row in rows) assertEquals(row.value, CalibrationManager.getCalibratedValue(row.value, row.timestamp, false, false, serial), 0f)
        assertNotNull(AiDexSampleJournal(AiDexSourceJournalBackup.file(Applic.app.filesDir, serial)).atMinute(early.minute))
        val intervals = runBlocking { HistoryDatabase.getInstance(Applic.app).readingUncertaintyDao().getForSensors(listOf(serial), 0L) }
        assertEquals(listOf(late.minute * 60_000L), intervals.map { it.timestamp })
        assertEquals(170f, intervals.single().lowerMgdl, 0f)
    }

    @Test fun adaptiveBackupOverLocalStockRebuildsIncomingFactoryValuesBeforeGenericCorrection() {
        saveRealAutoReference()
        val late = sample(10, 120f)
        runtime.record(listOf(sample(0), late))
        choose(0)
        putRetained(late, 120f)
        removeKeepingHistory()
        val preferences = stockSettingsPreferences()
        val values = preferences.getJSONObject("AiDexNativePrefs").getJSONObject("values")
        values.getJSONObject("algorithmMode_$serial").put("value", 9)
        values.getJSONObject("algorithmAppliedMode_$serial").put("value", 9)
        val early = sample(1)
        importPackage(packageSettings(preferences), JSONArray().put(backupReading(early, 200f)), backupSources(early))
        val rows = retainedRows()
        assertEquals(100f, rows.first().value, 0f)
        assertEquals(120f, rows.last().value, 0f)
        assertEquals(0, Applic.app.getSharedPreferences("AiDexNativePrefs", 0).getInt("algorithmAppliedMode_$serial", -1))
        assertEquals(140f, CalibrationManager.getCalibratedValue(rows.first().value, early.timestampMs, false, false, serial), 0.001f)
    }

    @Test fun conflictingImportWithoutOriginalsFailsBeforeChangingSettingsOrHistory() {
        val late = sample(10)
        runtime.record(listOf(late))
        choose(9)
        putRetained(late, 180f)
        removeKeepingHistory()
        val result = runCatching { importPackage(packageSettings(stockSettingsPreferences()), JSONArray().put(backupReading(sample(1), 100f))) }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("original factory/raw minute"))
        val prefs = Applic.app.getSharedPreferences("AiDexNativePrefs", 0)
        assertEquals(9, prefs.getInt("algorithmMode_$serial", -1))
        assertEquals(9, prefs.getInt("algorithmAppliedMode_$serial", -1))
        assertEquals(listOf(180f), retainedRows().map { it.value })
    }

    @Test fun anotherSensorsBackupReadingCannotReplaceRetainedAiDexOwnership() {
        val late = sample(10)
        runtime.record(listOf(late))
        choose(9)
        putRetained(late, 180f)
        removeKeepingHistory()
        importPackage(packageSettings(stockSettingsPreferences()), JSONArray().put(backupReading(sample(1), 100f, "OTHER-SENSOR")))
        assertEquals(9, Applic.app.getSharedPreferences("AiDexNativePrefs", 0).getInt("algorithmAppliedMode_$serial", -1))
        assertEquals(listOf(180f), retainedRows().map { it.value })
    }

    @Test fun aNewAiDexSensorAdoptsBackupOwnershipWithoutChangingARetainedSensorsMode() {
        val late = sample(10)
        runtime.record(listOf(late))
        choose(9)
        putRetained(late, 180f)
        removeKeepingHistory()
        val other = "X-222227NEW1"
        val preferences = stockSettingsPreferences()
        val values = preferences.getJSONObject("AiDexNativePrefs").getJSONObject("values")
        for (key in listOf("algorithmMode", "algorithmAppliedMode")) values.put("${key}_$other", JSONObject().put("type", "int").put("value", 9))
        importPackage(packageSettings(preferences), JSONArray().put(backupReading(sample(1), 140f, other)))
        val prefs = Applic.app.getSharedPreferences("AiDexNativePrefs", 0)
        assertEquals(9, prefs.getInt("algorithmAppliedMode_$serial", -1))
        assertEquals(9, prefs.getInt("algorithmAppliedMode_$other", -1))
        assertEquals(listOf(180f), retainedRows().map { it.value })
        assertTrue(ManagedSensorRuntime.integratesUserCalibration(other, false))
    }

    @Test fun historyOnlyMergeUsesTheSameOwnershipAndOriginalRebuildPolicy() {
        saveRealAutoReference()
        val late = sample(10)
        runtime.record(listOf(sample(0), late))
        choose(9)
        putRetained(late, 180f)
        removeKeepingHistory()
        val early = sample(1)
        val payload = packagePayload(packageSettings(stockSettingsPreferences()), JSONArray().put(backupReading(early, 100f)), backupSources(early))
        val file = java.io.File(Applic.app.cacheDir, "aidex-history-only.json").apply { writeText(payload.toString()) }
        try { assertEquals(1, runBlocking { ExportPackageExporter.importHistoryFromPackage(Applic.app, Uri.fromFile(file)).getOrThrow() }!!.readings) }
        finally { file.delete() }
        assertEquals(listOf(140f, 180f), retainedRows().map { it.value })
        assertEquals(9, Applic.app.getSharedPreferences("AiDexNativePrefs", 0).getInt("algorithmMode_$serial", -1))
    }

    @Test fun staleImportPlanCannotOverwriteALaterStockOwnershipCommit() {
        runtime.record(listOf(sample(0)))
        choose(9)
        val plan = runBlocking { AiDexHistoryImport.prepare(Applic.app,
            packagePayload(packageSettings(stockSettingsPreferences()), JSONArray()), mapOf(serial to 1), listOf(driver)) }
        choose(0)
        assertTrue(runCatching { driver.withHistoryImportLock { plan.establishOwnership(listOf(driver)) } }.isFailure)
        assertEquals(0, Applic.app.getSharedPreferences("AiDexNativePrefs", 0).getInt("algorithmAppliedMode_$serial", -1))
    }

    @Test fun revisedOriginalsInvalidateAComputedConflictImportWhileLaterLiveMinutesDoNot() {
        val original = sample(0)
        runtime.record(listOf(original))
        choose(9)
        val plan = runBlocking { AiDexHistoryImport.prepare(Applic.app,
            packagePayload(packageSettings(stockSettingsPreferences()), JSONArray()), mapOf(serial to 1), listOf(driver)) }
        runtime.record(listOf(sample(1)))
        driver.withHistoryImportLock { plan.checkOwnership(listOf(driver)) }
        runtime.record(listOf(original.copy(factoryMgDl = 110f)))
        assertTrue(runCatching { driver.withHistoryImportLock { plan.checkOwnership(listOf(driver)) } }.isFailure)
        assertEquals(9, Applic.app.getSharedPreferences("AiDexNativePrefs", 0).getInt("algorithmAppliedMode_$serial", -1))
    }

    @Test fun aSettingsImportThatRerunsCalibrationMigrationStillRestoresConflictingHistory() {
        saveRealAutoReference()
        runtime.record(listOf(sample(0), sample(10)))
        choose(9) // The connected sensor applies calibrated Adaptive.
        assertTrue(CalibrationManager.isEnabledForMode(true, serial))
        // An older backup: Stock, global Raw calibration off, enablement not yet
        // migrated. Restoring it reruns the migration for the current sensor.
        val preferences = stockSettingsPreferences().put("calibration_prefs", JSONObject().put("values", JSONObject()
            .put("calibration_enabled_raw", JSONObject().put("type", "boolean").put("value", false))))
        val early = sample(1)
        val summary = importPackage(packageSettings(preferences), JSONArray().put(backupReading(early, 100f)), backupSources(early))
        assertEquals(1, summary.historyReadings)
        assertEquals(1, runBlocking { HistoryDatabase.getInstance(Applic.app).historyDao()
            .getSensorReadingsAtTimestamps(serial, listOf(early.timestampMs)) }.size)
    }

    @Test fun aReferenceEditDuringPreflightInvalidatesTheRebuiltImportRows() {
        saveRealAutoReference()
        runtime.record(listOf(sample(0)))
        choose(9)
        val plan = runBlocking { AiDexHistoryImport.prepare(Applic.app,
            packagePayload(packageSettings(stockSettingsPreferences()), JSONArray()), mapOf(serial to 1), listOf(driver)) }
        plan.rebuildConflicts()
        driver.withHistoryImportLock { plan.checkOwnership(listOf(driver)) }
        // The driver can commit rows corrected by the new reference before the
        // import writes; rows fitted to the old one must not replace them.
        runBlocking {
            CalibrationDatabase.getInstance(Applic.app).calibrationDao().insert(
                CalibrationEntity(timestamp = NativeInputs.start + 60_000L, sensorId = serial,
                    sensorValue = 100f, sensorValueRaw = 100f, userValue = 120f))
            CalibrationManager.loadCalibrations()
        }
        val failure = runCatching { driver.withHistoryImportLock { plan.checkOwnership(listOf(driver)) } }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("calibration changed"))
    }

    @Test fun aBackupWithSeveralRevisionsOfAMinutePlansWhatRestoreWillWrite() {
        runtime.record(listOf(sample(0)))
        choose(9)
        val broadcast = sample(5, 100f).copy(origin = AiDexSourceSample.BROADCAST)
        val history = sample(5, 104f, raw = 95f).copy(origin = AiDexSourceSample.HISTORY)
        val fixture = java.io.File(Applic.app.cacheDir, "aidex-revisions.bin").apply { delete() }
        // Two appends keep both revisions in the exported bytes, in order.
        val exported = try {
            AiDexSampleJournal(fixture).apply { appendAll(listOf(broadcast)); appendAll(listOf(history)) }.bytes()
        } finally { fixture.delete() }
        assertEquals(2, AiDexSampleJournal.decode(exported).size)
        val sourcePath = AiDexSourceJournalBackup.file(Applic.app.filesDir, serial).relativeTo(Applic.app.filesDir).invariantSeparatorsPath
        val sources = JSONObject().put(sourcePath, JSONObject().put("byteCount", exported.size)
            .put("base64", android.util.Base64.encodeToString(exported, android.util.Base64.NO_WRAP)))
        val plan = runBlocking { AiDexHistoryImport.prepare(Applic.app,
            packagePayload(packageSettings(stockSettingsPreferences()), JSONArray(), sources), mapOf(serial to 1), listOf(driver)) }
        val path = sources.keys().next()
        val bytes = android.util.Base64.decode(sources.getJSONObject(path).getString("base64"), android.util.Base64.DEFAULT)
        AiDexSourceJournalBackup.restore(Applic.app.filesDir, path, bytes)
        // The plan folded the backup like the restore did, so ownership still checks.
        driver.withHistoryImportLock { plan.checkOwnership(listOf(driver)) }
        assertEquals(104f, runtime.controller.journal.atMinute(history.minute)!!.factoryMgDl, 0f)
    }

    @Test fun streamedFullBackupRestoresAppliedOwnershipOnACleanDevice() {
        val time = sample(1).timestampMs
        runtime.close()
        SensorBluetooth.gattcallbacks.clear()
        val preferences = stockSettingsPreferences()
        val values = preferences.getJSONObject("AiDexNativePrefs").getJSONObject("values")
        values.getJSONObject("algorithmMode_$serial").put("value", 9)
        values.getJSONObject("algorithmAppliedMode_$serial").put("value", 9)
        values.getJSONObject("algorithmEverAdaptive_$serial").put("value", true)
        val readings = JSONArray().put(JSONObject().put("timestamp", time).put("sensorSerial", serial)
            .put("valueMgDl", 140f).put("rawValueMgDl", 100f))
        val summary = importPackage(packageSettings(preferences), readings)
        assertEquals(1, summary.historyReadings)
        assertEquals(9, Applic.app.getSharedPreferences("AiDexNativePrefs", Context.MODE_PRIVATE)
            .getInt("algorithmAppliedMode_$serial", -1))
        val restored = runBlocking { HistoryDatabase.getInstance(Applic.app).historyDao()
            .getSensorReadingsAtTimestamps(serial, listOf(time)).single() }
        saveRealAutoReference()
        assertTrue(ManagedSensorRuntime.integratesUserCalibration(serial, false))
        assertEquals(140f, restored.value, 0f)
        assertEquals(restored.value, CalibrationManager.getCalibratedValue(restored.value, time, false, false, serial), 0f)
    }

    @Test fun packageWithNoGlucoseReadingsPreservesLocalAppliedOwnership() {
        runtime.record(listOf(sample(1)))
        choose(9)
        removeKeepingHistory()
        for (readings in listOf(null, JSONArray())) {
            val summary = importPackage(packageSettings(stockSettingsPreferences()), readings)
            assertEquals(0, summary.historyReadings)
            val prefs = Applic.app.getSharedPreferences("AiDexNativePrefs", Context.MODE_PRIVATE)
            assertEquals(0, prefs.getInt("algorithmMode_$serial", -1))
            assertEquals(9, prefs.getInt("algorithmAppliedMode_$serial", -1))
            assertTrue(prefs.getBoolean("algorithmEverAdaptive_$serial", false))
        }
    }

    private fun clearIntegratedFitCaches() {
        for (name in listOf("integratedBaselineCache", "integratedContextCache")) {
            val cache = CalibrationManager::class.java.getDeclaredField(name).apply { isAccessible = true }.get(null) as MutableMap<*, *>
            synchronized(cache) { cache.clear() }
        }
    }

    @Test fun blockedRestartSeedsAvailableFactoryAnchorsForRealIntegratedFallbackCalibration() {
        val anchor = sample(0)
        runtime.record(listOf(anchor))
        choose(9)
        val lost = sample(5)
        room[lost.timestampMs] = 100f
        runtime.close()
        runBlocking { CalibrationDatabase.getInstance(Applic.app).calibrationDao().insert(
            CalibrationEntity(timestamp = anchor.timestampMs, sensorId = serial,
                sensorValue = 200f, sensorValueRaw = 100f, userValue = 140f, sensorValueStock = 0f)) }
        CalibrationAccess.register(MobileCalibrationProvider)
        runBlocking { CalibrationManager.loadCalibrations() }
        assertTrue(CalibrationManager.hasCalibrationPointsForMode(false, serial))
        val fresh = sample(20, 110f)
        clearIntegratedFitCaches()
        CalibrationManager.seedIntegratedCalibrationBaseline(floatArrayOf(100f), longArrayOf(anchor.timestampMs), false, serial)
        val expected = CalibrationManager.getIntegratedCalibratedSeries(floatArrayOf(110f), longArrayOf(fresh.timestampMs), false, serial).single()
        clearIntegratedFitCaches()
        val wrong = CalibrationManager.getIntegratedCalibratedSeries(floatArrayOf(110f), longArrayOf(fresh.timestampMs), false, serial).single()
        assertTrue("Unknown Stock must materially change this fit", kotlin.math.abs(expected - wrong) > 1f)
        clearIntegratedFitCaches() // Simulate process recreation with only the journal available.
        installRuntime()
        executor.runNext()
        runtime.sourceHistoryUnavailable(lost.timestampMs)
        choose(0) // Retained calibrated ownership stays active while Stock is pending.
        assertTrue(runtime.failed)
        assertTrue(runtime.live(fresh))
        assertEquals(expected, room[fresh.timestampMs]!!, 0.001f)
        assertEquals(AiDexAlgorithmSelection.ADAPTIVE_V2_CALIBRATED, runtime.controller.appliedSelection)
        assertNull(runtime.controller.journal.atMinute(lost.minute))
        assertNull(runtime.latestPublished!!.uncertainty)
        executor.runNext()
        assertTrue(executor.pending.isEmpty())
    }

    @Test fun failedStockLiveRoomWriteIsRepairedFromItsJournalWithoutGenericSync() {
        beforeRoomWrite = { if (roomAttempts == 1) error("busy database") }
        val source = sample(1)
        assertTrue(runtime.live(source))
        assertFalse(room.containsKey(source.timestampMs))
        assertNotNull(runtime.controller.journal.atMinute(source.minute))
        assertEquals(source.timestampMs, runtime.latestPublished!!.source.timestampMs)
        assertEquals(1, executor.pending.size)
        executor.runNext()
        assertEquals(100f, room[source.timestampMs]!!, 0f)
        assertEquals(2, roomAttempts)
        assertEquals(AiDexAlgorithmSelection.STOCK, runtime.controller.appliedSelection)
        assertFalse(driver.shouldUseNativeHistorySync())
        assertTrue(executor.pending.isEmpty())
    }

    @Test fun aReadingDeletedFromHistoryIsNotAStockRepairFailure() {
        // Real Room: a deleted reading leaves a tombstone, and its minute stays in the journal.
        val dao = HistoryDatabase.getInstance(Applic.app).historyDao()
        runBlocking { dao.deleteAllDeletedReadings() }
        HistoryRepositoryAccess.register(tk.glucodata.data.MobileHistoryRepositoryBridge)
        try {
            val kept = sample(1, 101f)
            val deleted = sample(2, 102f)
            assertTrue(runtime.live(kept))
            assertTrue(runtime.live(deleted))
            assertNotNull(runBlocking { tk.glucodata.data.HistoryRepository(Applic.app).deleteReading(deleted.timestampMs, serial) })
            // A reconnect backfills an older minute; its batch is in Room before completion.
            val backfilled = sample(0, 100f).copy(origin = AiDexSourceSample.HISTORY)
            runtime.record(listOf(backfilled))
            assertTrue(HistorySyncAccess.storeSensorHistoryBatchBlocking(serial, longArrayOf(backfilled.timestampMs),
                floatArrayOf(backfilled.factoryMgDl), floatArrayOf(0f)))
            runtime.historyComplete()
            executor.runNext()
            assertFalse(runtime.failed)
            assertNotEquals(Applic.app.getString(R.string.aidex_algorithm_failed), driver.getDetailedBleStatus())
            assertFalse(runtime.controller.needsReplay())
            val stored = HistoryRepositoryAccess.getHistoryForSensor(serial, 0L, false)!!.map { it.timestamp }
            assertEquals(listOf(backfilled.timestampMs, kept.timestampMs), stored) // the deletion stands
            // The next reading does not retry a repair that has nothing to do.
            assertTrue(runtime.live(sample(3, 103f)))
            assertTrue(executor.pending.isEmpty())
        } finally {
            runBlocking { dao.deleteAllDeletedReadings() }
        }
    }

    @Test fun importedHistoryDoesNotPolluteJournalOrBlockAdaptiveReplay() {
        val dao = HistoryDatabase.getInstance(Applic.app).historyDao()
        runBlocking { dao.deleteAllDeletedReadings() }
        HistoryRepositoryAccess.register(tk.glucodata.data.MobileHistoryRepositoryBridge)
        try {
            val own = sample(1, 105f, raw = 104f)
            val olderImportedMs = own.timestampMs - 24 * 60 * 60_000L
            val unknownMs = own.timestampMs - 12 * 60 * 60_000L
            runBlocking {
                dao.insertAll(
                    listOf(
                        tk.glucodata.data.HistoryReading(
                            timestamp = olderImportedMs,
                            sensorSerial = tk.glucodata.data.HistoryRepository.IMPORTED_SENSOR_SERIAL,
                            value = 130f,
                            rawValue = 0f,
                            rate = null,
                        ),
                        tk.glucodata.data.HistoryReading(
                            timestamp = unknownMs,
                            sensorSerial = "unknown",
                            value = 140f,
                            rawValue = 0f,
                            rate = null,
                        ),
                    )
                )
            }
            assertTrue(runtime.live(own))
            runtime.close()
            installRuntime()
            executor.runNext()

            // Bootstrap and Stock repair see only this sensor's own rows, never imported/unknown history.
            assertEquals(listOf(own.minute), runtime.controller.journal.snapshot().map { it.minute })
            assertEquals(listOf(own.timestampMs), HistoryRepositoryAccess.getSensorOnlyHistory(serial, 0L, false)!!.map { it.timestamp })
            assertEquals(3, HistoryRepositoryAccess.getHistoryForSensor(serial, 0L, false)!!.size)

            // Switch to Adaptive (sets everAdaptive), then add another imported row and switch back to Stock.
            choose(8)
            assertFalse(runtime.failed)
            val lateImportedMs = own.timestampMs - 6 * 60 * 60_000L
            runBlocking {
                dao.insertAll(
                    listOf(
                        tk.glucodata.data.HistoryReading(
                            timestamp = lateImportedMs,
                            sensorSerial = tk.glucodata.data.HistoryRepository.IMPORTED_SENSOR_SERIAL,
                            value = 150f,
                            rawValue = 0f,
                            rate = null,
                        ),
                    )
                )
            }
            choose(0)
            assertFalse(runtime.failed)
            assertTrue(sourceHistoryRequests.isEmpty())
            assertEquals(AiDexAlgorithmSelection.STOCK, runtime.controller.appliedSelection)
            assertNotEquals(Applic.app.getString(R.string.aidex_algorithm_failed), driver.getDetailedBleStatus())
            assertEquals(listOf(own.minute), runtime.controller.journal.snapshot().map { it.minute })
        } finally {
            runBlocking { dao.deleteAllDeletedReadings() }
        }
    }

    @Test fun upgradePrunesLegacyImportedBootstrapEntriesBeforeStockRepair() {
        val dao = HistoryDatabase.getInstance(Applic.app).historyDao()
        runBlocking { dao.deleteAllDeletedReadings() }
        HistoryRepositoryAccess.register(tk.glucodata.data.MobileHistoryRepositoryBridge)
        try {
            val ownBootstrapped = sample(1, 105f, raw = 104f).copy(origin = AiDexSourceSample.BOOTSTRAP)
            val ownUnstoredHistory = sample(2, 108f, raw = 107f).copy(origin = AiDexSourceSample.HISTORY)
            val legacyImportedMs = ownBootstrapped.timestampMs - 24 * 60 * 60_000L
            val legacyUnknownMs = ownBootstrapped.timestampMs - 12 * 60 * 60_000L
            runBlocking {
                dao.insertAll(
                    listOf(
                        tk.glucodata.data.HistoryReading(
                            timestamp = legacyImportedMs,
                            sensorSerial = tk.glucodata.data.HistoryRepository.IMPORTED_SENSOR_SERIAL,
                            value = 130f,
                            rawValue = 0f,
                            rate = null,
                        ),
                        tk.glucodata.data.HistoryReading(
                            timestamp = legacyUnknownMs,
                            sensorSerial = "unknown",
                            value = 140f,
                            rawValue = 0f,
                            rate = null,
                        ),
                        tk.glucodata.data.HistoryReading(
                            timestamp = ownBootstrapped.timestampMs,
                            sensorSerial = serial,
                            value = ownBootstrapped.factoryMgDl,
                            rawValue = ownBootstrapped.rawMgDl,
                            rate = null,
                        ),
                    )
                )
            }
            // Simulate a Stock-only sensor upgraded from a build whose display-based
            // bootstrap() saved imported/unknown rows into the journal as BOOTSTRAP.
            runtime.record(
                listOf(
                    AiDexSourceSample(legacyImportedMs, legacyImportedMs, 130f, Float.NaN, Float.NaN, AiDexSourceSample.BOOTSTRAP),
                    AiDexSourceSample(legacyUnknownMs, legacyImportedMs, 140f, Float.NaN, Float.NaN, AiDexSourceSample.BOOTSTRAP),
                    ownBootstrapped,
                    ownUnstoredHistory,
                )
            )
            driver.dataptr = 1L
            NativeInputs.glucoseHistory = LongArray(0)
            runtime.close()
            installRuntime { driver.dataptr }
            executor.runNext()

            assertFalse(runtime.failed)
            assertFalse(runtime.controller.needsReplay())
            // Legacy imported/unknown BOOTSTRAP entries are pruned; real sensor BOOTSTRAP and HISTORY entries remain.
            assertEquals(
                listOf(ownBootstrapped.minute, ownUnstoredHistory.minute),
                runtime.controller.journal.snapshot().map { it.minute },
            )
            // reconcileStock() repairs only this sensor's missing HISTORY row and never copies imports under serial.
            assertEquals(
                listOf(ownBootstrapped.timestampMs, ownUnstoredHistory.timestampMs),
                HistoryRepositoryAccess.getSensorOnlyHistory(serial, 0L, false)!!.map { it.timestamp },
            )
            // Original imported/unknown rows stay untouched in Room under their own serials.
            assertEquals(4, HistoryRepositoryAccess.getHistoryForSensor(serial, 0L, false)!!.size)
        } finally {
            driver.dataptr = 0L
            runBlocking { dao.deleteAllDeletedReadings() }
        }
    }

    @Test fun upgradeWithUnavailableNativePointerFailsClosedWithoutErasingBootstrapEntries() {
        val dao = HistoryDatabase.getInstance(Applic.app).historyDao()
        runBlocking { dao.deleteAllDeletedReadings() }
        HistoryRepositoryAccess.register(tk.glucodata.data.MobileHistoryRepositoryBridge)
        try {
            val nativeOnly = sample(1, 106f, raw = 105f).copy(origin = AiDexSourceSample.BOOTSTRAP)
            val legacyImportedMs = nativeOnly.timestampMs - 24 * 60 * 60_000L
            runBlocking {
                dao.insertAll(
                    listOf(
                        tk.glucodata.data.HistoryReading(
                            timestamp = legacyImportedMs,
                            sensorSerial = tk.glucodata.data.HistoryRepository.IMPORTED_SENSOR_SERIAL,
                            value = 130f,
                            rawValue = 0f,
                            rate = null,
                        ),
                    )
                )
            }
            runtime.record(
                listOf(
                    AiDexSourceSample(legacyImportedMs, legacyImportedMs, 130f, Float.NaN, Float.NaN, AiDexSourceSample.BOOTSTRAP),
                    nativeOnly,
                )
            )
            // Native pointer unavailable on startup: neither erase the native-only BOOTSTRAP
            // entry nor copy the legacy import into Room under this sensor's serial.
            driver.dataptr = 0L
            runtime.close()
            installRuntime { driver.dataptr }
            executor.runNext()

            assertTrue(runtime.failed)
            assertEquals(
                listOf(legacyImportedMs / 60_000L, nativeOnly.minute),
                runtime.controller.journal.snapshot().map { it.minute },
            )
            assertTrue(HistoryRepositoryAccess.getSensorOnlyHistory(serial, 0L, false)!!.isEmpty())

            // Once native history is readable, keep the native-only minute, prune the import,
            // and repair only the native-only minute into Room.
            driver.dataptr = 1L
            NativeInputs.glucoseHistory = longArrayOf(
                nativeOnly.timestampMs / 1000L,
                (nativeOnly.factoryMgDl * 10f).toLong(),
                (nativeOnly.rawMgDl * 10f).toLong(),
            )
            runtime.requestRoomRepair()
            executor.runNext()

            assertFalse(runtime.failed)
            assertEquals(listOf(nativeOnly.minute), runtime.controller.journal.snapshot().map { it.minute })
            assertEquals(
                listOf(nativeOnly.timestampMs),
                HistoryRepositoryAccess.getSensorOnlyHistory(serial, 0L, false)!!.map { it.timestamp },
            )
        } finally {
            driver.dataptr = 0L
            runBlocking { dao.deleteAllDeletedReadings() }
        }
    }

    @Test fun upgradeReplacesCollidingImportedBootstrapEntriesWithGenuineSensorValues() {
        val dao = HistoryDatabase.getInstance(Applic.app).historyDao()
        runBlocking { dao.deleteAllDeletedReadings() }
        HistoryRepositoryAccess.register(tk.glucodata.data.MobileHistoryRepositoryBridge)
        try {
            val genuineAutoCollision = sample(1, 105f, raw = 104f).copy(origin = AiDexSourceSample.BOOTSTRAP)
            val genuineRawCollision = sample(2, 112f, raw = 98f).copy(origin = AiDexSourceSample.BOOTSTRAP)
            runBlocking {
                dao.insertAll(
                    listOf(
                        tk.glucodata.data.HistoryReading(
                            timestamp = genuineAutoCollision.timestampMs,
                            sensorSerial = serial,
                            value = genuineAutoCollision.factoryMgDl,
                            rawValue = genuineAutoCollision.rawMgDl,
                            rate = null,
                        ),
                        tk.glucodata.data.HistoryReading(
                            timestamp = genuineRawCollision.timestampMs,
                            sensorSerial = serial,
                            value = genuineRawCollision.factoryMgDl,
                            rawValue = genuineRawCollision.rawMgDl,
                            rate = null,
                        ),
                    )
                )
            }
            // Legacy display-based bootstrap() wrote imported values into the journal
            // on the exact same minutes as genuine sensor readings (one with different
            // factory glucose, one with identical factory glucose but different raw).
            runtime.record(
                listOf(
                    genuineAutoCollision.copy(factoryMgDl = 150f, rawMgDl = 150f),
                    genuineRawCollision.copy(factoryMgDl = 112f, rawMgDl = 112f),
                )
            )
            driver.dataptr = 1L
            NativeInputs.glucoseHistory = LongArray(0)
            runtime.close()
            installRuntime { driver.dataptr }
            executor.runNext()

            assertFalse(runtime.failed)
            assertFalse(runtime.controller.needsReplay())
            // Both colliding legacy BOOTSTRAP entries were pruned and re-bootstrapped from
            // sensor-only history, so reconcileStock() kept the genuine Room readings intact.
            val journal = runtime.controller.journal.snapshot().associateBy { it.minute }
            assertEquals(105f, journal[genuineAutoCollision.minute]!!.factoryMgDl, 0f)
            assertEquals(104f, journal[genuineAutoCollision.minute]!!.rawMgDl, 0f)
            assertEquals(112f, journal[genuineRawCollision.minute]!!.factoryMgDl, 0f)
            assertEquals(98f, journal[genuineRawCollision.minute]!!.rawMgDl, 0f)
            val stored = HistoryRepositoryAccess.getSensorOnlyHistory(serial, 0L, false)!!.associateBy { it.timestamp }
            assertEquals(105f, stored[genuineAutoCollision.timestampMs]!!.value, 0f)
            assertEquals(104f, stored[genuineAutoCollision.timestampMs]!!.rawValue, 0f)
            assertEquals(112f, stored[genuineRawCollision.timestampMs]!!.value, 0f)
            assertEquals(98f, stored[genuineRawCollision.timestampMs]!!.rawValue, 0f)
        } finally {
            driver.dataptr = 0L
            runBlocking { dao.deleteAllDeletedReadings() }
        }
    }

    @Test fun stockRepairFailsClosedWithoutFullReplayWhenRoomReadFails() {
        val held = sample(1, 105f)
        runtime.record(listOf(held))
        room[held.timestampMs] = held.factoryMgDl
        // First settle bootstrap so this exercises reconcileStock()'s own Room read failure path.
        runtime.requestRoomRepair()
        executor.runNext()
        assertFalse(runtime.failed)

        roomReadsFail = true
        runtime.requestRoomRepair()
        executor.runNext()
        assertTrue(runtime.failed)
        assertEquals(0, roomAttempts)
        assertEquals(0, NativeInputs.historyWrites)
        assertTrue(runtime.controller.needsReplay())
        assertTrue(executor.pending.isEmpty())

        roomReadsFail = false
        val fresh = sample(2, 110f)
        assertTrue(runtime.live(fresh))
        executor.runNext()
        assertFalse(runtime.failed)
        assertFalse(runtime.controller.needsReplay())
        assertEquals(1, roomAttempts) // Only the live write; matching history was not rewritten.
    }

    @Test fun firstAdaptiveSwitchFailsClosedWhenBootstrapRoomReadFails() {
        val roomOnly = sample(0, 102f, raw = 101f)
        val live = sample(1, 105f, raw = 104f)
        room[roomOnly.timestampMs] = roomOnly.factoryMgDl
        roomRaw[roomOnly.timestampMs] = roomOnly.rawMgDl
        assertTrue(runtime.live(live))
        val writesBefore = roomWrites

        roomReadsFail = true
        assertTrue(runtime.select(8))
        executor.runNext()
        assertTrue(runtime.failed)
        assertEquals(AiDexAlgorithmSelection.STOCK, runtime.controller.appliedSelection)
        assertEquals(writesBefore, roomWrites)

        roomReadsFail = false
        assertTrue(runtime.live(sample(2, 110f, raw = 109f)))
        executor.runNext()
        assertFalse(runtime.failed)
        assertEquals(AiDexAlgorithmSelection.ADAPTIVE_V2, runtime.controller.appliedSelection)
        assertNotNull(runtime.controller.journal.atMinute(roomOnly.minute))
    }

    @Test fun adaptiveSourceRecoveryFailsClosedWhenRoomReadFails() {
        val first = sample(1, 105f, raw = 104f)
        assertTrue(runtime.live(first))
        choose(8)
        assertEquals(AiDexAlgorithmSelection.ADAPTIVE_V2, runtime.controller.appliedSelection)
        val writesBefore = roomWrites

        roomReadsFail = true
        assertTrue(runtime.select(0))
        executor.runNext()
        assertTrue(runtime.failed)
        assertTrue(sourceHistoryRequests.isEmpty())
        assertEquals(AiDexAlgorithmSelection.ADAPTIVE_V2, runtime.controller.appliedSelection)
        assertEquals(writesBefore, roomWrites)

        roomReadsFail = false
        assertTrue(runtime.live(sample(2, 110f, raw = 109f)))
        executor.runNext()
        assertFalse(runtime.failed)
        assertEquals(AiDexAlgorithmSelection.STOCK, runtime.controller.appliedSelection)
    }

    @Test fun stockRepairWritesOnlyMissingOrStaleRows() {
        val held = (0..4).map { sample(it, 100f + it) }
        runtime.record(held)
        held.forEach { room[it.timestampMs] = it.factoryMgDl }
        room.remove(held[2].timestampMs)
        room[held[3].timestampMs] = 50f // a failed write left an older number
        runtime.requestRoomRepair()
        executor.runNext()
        assertEquals(1, roomAttempts)
        assertArrayEquals(longArrayOf(held[2].timestampMs, held[3].timestampMs), lastRoomBatch)
        assertEquals(103f, room[held[3].timestampMs]!!, 0f)
        assertFalse(runtime.failed)
        // Nothing left to repair: another Stock replay writes nothing at all.
        runtime.requestRoomRepair()
        executor.runNext()
        assertEquals(1, roomAttempts)
        assertTrue(executor.pending.isEmpty())
    }

    @Test fun stockRepairRestoresARawLaneWhoseAutoAlreadyMatches() {
        // Backfill added Raw to a rawless minute and its Room write failed:
        // Auto matches the journal, Raw does not exist yet.
        val upgraded = sample(3, 105f, raw = 98f)
        runtime.record(listOf(sample(3, 105f)))
        runtime.record(listOf(upgraded))
        room[upgraded.timestampMs] = 105f
        runtime.requestRoomRepair()
        executor.runNext()
        assertArrayEquals(longArrayOf(upgraded.timestampMs), lastRoomBatch)
        assertEquals(98f, roomRaw[upgraded.timestampMs]!!, 0f)
        runtime.requestRoomRepair()
        executor.runNext()
        assertEquals(1, roomAttempts)
    }

    @Test fun stockStartupReplayDoesNotRewriteMatchingHistory() {
        val held = (0..30).map { sample(it, 100f + it % 5) }
        runtime.record(held)
        held.forEach { room[it.timestampMs] = it.factoryMgDl }
        runtime.close()
        installRuntime() // A journal makes startup schedule its owned replay.
        assertEquals(1, executor.pending.size)
        executor.runNext()
        assertEquals(0, roomAttempts) // Stock already owns these numbers; nothing is replaced.
        assertFalse(runtime.controller.needsReplay())
        assertFalse(runtime.failed)
    }

    @Test fun stockStartupJournalFailureRetriesAfterLiveReadingAndClearsStatus() {
        val held = sample(0, 105f)
        runtime.record(listOf(held))
        room[held.timestampMs] = held.factoryMgDl
        runtime.close()
        installRuntime()
        val journal = AiDexSourceJournalBackup.file(Applic.app.filesDir, serial)
        val original = journal.readBytes()
        assertTrue(journal.delete())
        assertTrue(journal.mkdir()) // A journal read throws during startup bootstrap.
        executor.runNext()
        assertTrue(runtime.failed)
        assertEquals(Applic.app.getString(R.string.aidex_algorithm_failed), driver.getDetailedBleStatus())
        assertTrue(runtime.controller.needsReplay())
        assertTrue(executor.pending.isEmpty()) // No immediate retry loop on an I/O failure.

        assertTrue(journal.delete())
        journal.writeBytes(original)
        val fresh = sample(1, 110f)
        assertTrue(runtime.live(fresh))
        assertEquals(110f, room[fresh.timestampMs]!!, 0f)
        assertEquals(1, executor.pending.size)
        val refreshes = RefreshSink.statusRefreshes
        executor.runNext()
        assertFalse(runtime.failed)
        assertFalse(runtime.controller.needsReplay())
        assertNotEquals(Applic.app.getString(R.string.aidex_algorithm_failed), driver.getDetailedBleStatus())
        assertTrue(RefreshSink.statusRefreshes > refreshes)
        assertEquals(1, roomAttempts) // Only the fresh reading was written.
        assertEquals(105f, room[held.timestampMs]!!, 0f)
        assertEquals(fresh.timestampMs, runtime.latestPublished!!.source.timestampMs)
        assertTrue(executor.pending.isEmpty())
    }

    @Test fun journalFailureStillStoresAndPublishesTheReading() {
        val journal = AiDexSourceJournalBackup.file(Applic.app.filesDir, serial)
        assertTrue(journal.parentFile!!.mkdirs() || journal.parentFile!!.isDirectory)
        assertTrue(journal.mkdir()) // Unwritable: every append fails with an I/O error.
        val live = sample(1, 123f)
        assertTrue(runtime.live(live))
        assertEquals(123f, runtime.latestPublished!!.glucoseMgDl, 0f)
        assertEquals(123f, room[live.timestampMs]!!, 0f)
        assertEquals(live.timestampMs, PublicationSink.current!!.timeMillis)
        assertTrue(runtime.journalUnavailable)
    }

    @Test fun directLiveRateNeverSpansADropout() {
        NativeInputs.start = System.currentTimeMillis() - 3_600_000L
        assertTrue(runtime.live(sample(1, 100f)))
        assertTrue(runtime.live(sample(2, 104f)))
        assertEquals(4f, PublicationSink.rate, 0.001f)
        assertTrue(runtime.live(sample(40, 160f))) // after a 38-minute dropout
        assertEquals(0f, PublicationSink.rate, 0f) // unknown, as the trendless native result was
        assertTrue(runtime.live(sample(41, 162f)))
        assertEquals(2f, PublicationSink.rate, 0.001f)
    }

    @Test fun persistentRoomFailureRetriesThreeTimesThenWaitsForAnotherLiveEvent() {
        beforeRoomWrite = { error("database unavailable") }
        val first = sample(1)
        assertTrue(runtime.live(first))
        executor.runNext()
        assertEquals(4, roomAttempts) // One live attempt, at most three owned replays.
        assertTrue(runtime.failed)
        assertTrue(executor.pending.isEmpty())
        assertEquals(first.timestampMs, runtime.latestPublished!!.source.timestampMs)
        beforeRoomWrite = {}
        val second = sample(2, 110f)
        assertTrue(runtime.live(second))
        executor.runNext()
        assertEquals(100f, room[first.timestampMs]!!, 0f)
        assertEquals(110f, room[second.timestampMs]!!, 0f)
        assertFalse(runtime.failed)
        assertTrue(executor.pending.isEmpty())
    }

    @Test fun queuedRoomRepairUsesALaterStockChoiceInsteadOfAnOldAdaptiveValue() {
        runtime.record(listOf(sample(0)))
        choose(9)
        beforeRoomWrite = { if (roomAttempts == 2) error("live write failed") }
        val live = sample(1)
        assertTrue(runtime.live(live))
        assertEquals(140f, runtime.latestPublished!!.glucoseMgDl, 0f)
        choose(0) // The queued repair observes the current selection under the same lock.
        assertEquals(100f, room[live.timestampMs]!!, 0f)
        assertEquals(AiDexAlgorithmSelection.STOCK, runtime.controller.appliedSelection)
        assertFalse(driver.integratesUserCalibration(false))
        assertTrue(executor.pending.isEmpty())
    }

    @Test fun failedDuplicateLiveWriteAfterReplayCommitDoesNotStartARepairLoop() {
        runtime.record(listOf(sample(0, raw = 100f)))
        choose(8)
        val original = sample(1, raw = 100f)
        assertTrue(runtime.live(original))
        beforeRoomWrite = { if (roomAttempts == 4) error("duplicate live write failed") }
        assertFalse(runtime.live(original.copy(rawMgDl = 110f)))
        executor.runNext()
        assertEquals(4, roomAttempts) // Initial, live, replay batch, redundant deferred live.
        assertEquals(runtime.latestPublished!!.glucoseMgDl, room[original.timestampMs]!!, 0f)
        assertFalse(runtime.failed)
        assertFalse(runtime.controller.needsReplay())
        assertTrue(executor.pending.isEmpty())
    }

    @Test fun calibratedReplayFallbackFitUsesFactoryMinutesWithUsableRawToo() {
        // The estimator bootstraps its scale from a run of stable pairs.
        val context = AiDexAlgorithmContext(AiDexAlgorithmSelection.ADAPTIVE_V2_CALIBRATED)
        for (index in 0 until 20) context.process(sample(index, 100f, 100f), emptyList())
        val anchor = sample(20, 100f, 100f)
        val estimated = context.process(anchor, emptyList())
        assertNotNull(estimated.uncertainty)
        val fallbacks = listOf(sample(30, 120f), sample(31, 130f)).map { AiDexAlgorithmReading(it, it.factoryMgDl) }
        // A legacy reference stored Adaptive=200, unknown Stock, user=140.
        // Its usable-raw factory minute must be available to rebase the fit.
        seriesTransform = { values, times ->
            val position = times.indexOf(anchor.timestampMs)
            val stock = if (position >= 0) values[position] else 200f
            FloatArray(values.size) { values[it] * 140f / stock }
        }
        val method = AiDexAlgorithmRuntime::class.java.getDeclaredMethod("calibrateFallbacks", List::class.java,
            AiDexAlgorithmSelection::class.java).apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val rows = method.invoke(runtime, listOf(estimated) + fallbacks,
            AiDexAlgorithmSelection.ADAPTIVE_V2_CALIBRATED) as List<AiDexAlgorithmReading>
        assertEquals(estimated.glucoseMgDl, rows[0].glucoseMgDl, 0f)
        assertEquals(168f, rows[1].glucoseMgDl, 0f)
        assertEquals(182f, rows[2].glucoseMgDl, 0f)
    }

    @Test fun changedReferencesAndFallbackFitEachScheduleOneReplay() {
        runtime.record(listOf(sample(0)))
        choose(9)
        references = doubleArrayOf(100.0, 130.0, NativeInputs.start.toDouble())
        runtime.calibrationChanged(++revision)
        executor.runNext()
        assertTrue(executor.pending.isEmpty())
        autoFit++
        runtime.calibrationChanged(++revision)
        executor.runNext()
        assertEquals(3, completionNotifications)
        assertTrue(executor.pending.isEmpty())
    }

    @Test fun liveRoomWriteCannotOverwriteLaterStockRestoration() {
        runtime.record(listOf(sample(0)))
        choose(9)
        val live = sample(1)
        assertTrue(runtime.live(live))
        assertEquals(140f, room[live.timestampMs]!!, 0f)
        choose(0)
        queuedRoomWrites.forEach { it() }
        assertTrue("AiDex must not leave a queued live Room writer", queuedRoomWrites.isEmpty())
        assertEquals(100f, room[live.timestampMs]!!, 0f)
        assertFalse(driver.integratesUserCalibration(false))
        assertEquals("Stock receives the generic correction exactly once", 140f,
            CalibrationAccess.getCalibratedValue(room[live.timestampMs]!!, live.timestampMs, false, false, serial), 0f)
    }

    @Test fun publicationSeesTheIncomingManagedMinuteInsteadOfThePreviousMinute() {
        for (index in 0..2) {
            val sample = sample(index, 100f + index * 20)
            assertTrue(runtime.live(sample))
            val current = requireNotNull(PublicationSink.current)
            assertEquals("managed", current.source)
            assertEquals(sample.timestampMs, current.timeMillis)
            assertEquals(sample.factoryMgDl, current.numericValue, 0f)
        }
    }

    @Test fun acceptedBroadcastPacketCanStillCreateReceiptWithoutGattTransport() {
        // Exercise the real manufacturer-data parser and broadcast worker, not
        // a synthetic ownership report. Other publication side effects stay
        // shadowed, but the shared accepted-receipt call runs unshadowed.
        PublicationSink.admitReceipts = true
        try {
            val now = System.currentTimeMillis()
            NativeInputs.start = now - 180_000L
            SuperGattCallback::class.java.getDeclaredField("sensorstartmsec")
                .apply { isAccessible = true }.setLong(driver, NativeInputs.start)
            driver.reconnect.isBroadcastOnlyMode = true
            assertFalse(driver.hasLocallyConnectedGatt())
            // AD structure: length, manufacturer type+company, 3-minute
            // offset, trend and packed synthetic glucose, no GATT session.
            val scan = byteArrayOf(10, 0xFF.toByte(), 0, 0, 3, 0, 0, 0, 0, 110, 0)
            AiDexBleManager::class.java.getDeclaredMethod("parseScanRecord", ByteArray::class.java, Int::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(driver, scan, -65)
            executor.runNext()
            @Suppress("UNCHECKED_CAST")
            val receipts = SensorOwnershipRuntime::class.java.getDeclaredField("localReadingSeenAt")
                .apply { isAccessible = true }.get(SensorOwnershipRuntime) as Map<String, SensorOwnershipRuntime.LocalReadingReceipt>
            val accepted = requireNotNull(receipts.entries.singleOrNull { SensorIdentity.matches(it.key, serial) }?.value)
            assertTrue(SensorOwnershipRuntime.canRetryLocalReadingProof(serial, accepted.sampleTimeMs))
            driver.closeGattTransport() // normal transport close, not adapter OFF/ownership release
            assertFalse(driver.hasLocallyConnectedGatt())
            assertEquals(accepted, receipts.entries.singleOrNull { SensorIdentity.matches(it.key, serial) }?.value)
            assertTrue(SensorOwnershipRuntime.canRetryLocalReadingProof(serial, accepted.sampleTimeMs))
        } finally { PublicationSink.admitReceipts = false }
    }

    @Test fun firstBroadcastRateStaysMgdlPerMinuteInBothDisplayUnits() {
        val store = AiDexBleManager::class.java.getDeclaredMethod("storeAlgorithmLive", AiDexAlgorithmReading::class.java,
            AiDexAlgorithmReading::class.java, Int::class.javaPrimitiveType).apply { isAccessible = true }
        val sample = sample(1, 180.182f)
        assertTrue(runtime.live(sample) { row, previous -> store.invoke(driver, row, previous, 20) as AiDexAlgorithmReading })
        for (isMmol in listOf(false, true)) {
            Applic.unit = if (isMmol) 1 else 0
            val snapshot = requireNotNull(driver.getManagedCurrentSnapshot(300_000L))
            assertEquals(if (isMmol) 10f else 180.182f, snapshot.glucoseValue, 0.001f)
            assertEquals(2f, snapshot.rate, 0f)
            val publisher = AiDexBleManager::class.java.getDeclaredMethod("publishAlgorithmReading", AiDexAlgorithmReading::class.java,
                Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            publisher.invoke(driver, runtime.latestPublished, true)
            assertEquals(2f, PublicationSink.rate, 0f)
            assertEquals(2f, requireNotNull(PublicationSink.current).rate, 0f)
            assertEquals(NativeInputs.start, PublicationSink.startMs)
        }
    }

    @Test fun rejectedClearStorageReleasesPendingStockChoiceWithoutChangingStart() {
        runtime.record(listOf(sample(0), sample(1)))
        choose(9)
        val originalStart = NativeInputs.start
        runtime.resetRequested()
        choose(0) // queued replay exits while the reset is pending
        assertEquals(AiDexAlgorithmSelection.ADAPTIVE_V2_CALIBRATED, runtime.controller.appliedSelection)
        AiDexBleManager::class.java.getDeclaredMethod("handleClearStorageResponse", ByteArray::class.java)
            .apply { isAccessible = true }.invoke(driver, byteArrayOf(0xF3.toByte(), 0))
        executor.runNext()
        assertEquals(originalStart, NativeInputs.start)
        assertEquals(AiDexAlgorithmSelection.STOCK, runtime.controller.appliedSelection)
        assertFalse(runtime.controller.needsReplay())
        assertTrue(executor.pending.isEmpty())
        choose(8)
        assertEquals(AiDexAlgorithmSelection.ADAPTIVE_V2, runtime.controller.appliedSelection)
    }

    private fun removeKeepingHistory() {
        driver.terminateManagedSensor(false)
        driver.removeManagedPersistence(Applic.app)
        SensorBluetooth.gattcallbacks.remove(driver)
        SensorIdentity.invalidateCaches()
    }

    private fun saveRealAutoReference() = runBlocking {
        CalibrationDatabase.getInstance(Applic.app).calibrationDao().insert(
            CalibrationEntity(timestamp = NativeInputs.start, sensorId = serial,
                sensorValue = 100f, sensorValueRaw = 100f, userValue = 140f))
        CalibrationManager.loadCalibrations()
    }

    @Test fun removedCalibratedSensorKeepsAutoOwnershipForSingleAndSeriesCalibration() {
        saveRealAutoReference()
        runtime.record(listOf(sample(0), sample(1)))
        choose(9)
        val last = room.entries.last()
        assertEquals(140f, last.value, 0f)
        runtime.resetRequested()
        choose(0) // Requested Stock is still pending; retained values remain owned by mode 9.
        assertEquals(AiDexAlgorithmSelection.ADAPTIVE_V2_CALIBRATED, runtime.controller.appliedSelection)
        removeKeepingHistory()
        for (alias in listOf(serial, serial.removePrefix("X-"), serial.lowercase())) {
            assertTrue(ManagedSensorRuntime.integratesUserCalibration(alias, false))
            assertFalse(ManagedSensorRuntime.integratesUserCalibration(alias, true))
            assertEquals(last.value, CalibrationManager.getCalibratedValue(last.value, last.key, false, false, alias), 0f)
            assertNull(CalibrationManager.seriesCalibrator(false, alias))
        }
        assertEquals(last.value, room[last.key]!!, 0f)
    }

    @Test fun restoredStockHistoryRemainsEligibleForOneGenericCorrectionAfterRemoval() {
        saveRealAutoReference()
        runtime.record(listOf(sample(0), sample(1)))
        choose(9)
        choose(0)
        val last = room.entries.last()
        removeKeepingHistory()
        assertFalse(ManagedSensorRuntime.integratesUserCalibration(serial, false))
        assertEquals(100f, last.value, 0f)
        assertEquals(140f, CalibrationManager.getCalibratedValue(last.value, last.key, false, false, serial), 0.001f)
        assertNotNull(CalibrationManager.seriesCalibrator(false, serial))
    }

    private fun newGatt() = ShadowBluetoothGatt.newInstance(
        BluetoothAdapter.getDefaultAdapter().getRemoteDevice("00:11:22:33:44:55"))
    private fun currentGatt() = newGatt().also {
        SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }.set(driver, it)
    }

    private fun dataFrame() = ByteArray(17).also { data ->
        data[0] = 1
        data[4] = 2 // Native start + two minutes
        data[6] = 100 // Factory mg/dL
        data[8] = 0xE8.toByte(); data[9] = 3 // i1 = 10, raw proxy = 100 mg/dL
        val crc = Crc16CcittFalse.checksum(data.copyOfRange(0, 15))
        data[15] = crc.toByte(); data[16] = (crc shr 8).toByte()
    }

    private fun drainCallbackPosts() {
        val handler = AiDexBleManager::class.java.getDeclaredField("handler").apply { isAccessible = true }.get(driver) as Handler
        Shadows.shadowOf(handler.looper).idle()
    }

    @Test fun gattCallbackReturnsWhileRoomIsBusyAndOwnedWorkerProcessesItsCopiedFrameLater() {
        val enteredRoom = CountDownLatch(1)
        val releaseRoom = CountDownLatch(1)
        beforeRoomWrite = { enteredRoom.countDown(); check(releaseRoom.await(5, TimeUnit.SECONDS)) }
        runtime.enqueue { runtime.live(sample(0)) }
        val writer = Thread { executor.runNext() }.apply { start() }
        val callbacks = Executors.newSingleThreadExecutor()
        val frame = dataFrame()
        val characteristic = BluetoothGattCharacteristic(AiDexBleManager.CHAR_F003, 0, 0).apply { value = frame }
        val gatt = currentGatt()
        try {
            assertTrue(enteredRoom.await(2, TimeUnit.SECONDS))
            callbacks.submit { driver.onCharacteristicChanged(gatt, characteristic) }.get(1, TimeUnit.SECONDS)
            // Reuse/mutation of Android's buffer must not alter the queued frame.
            frame[6] = 200.toByte()
            drainCallbackPosts()
            assertEquals(1, executor.pending.size)
            assertEquals(0, roomWrites)
        } finally {
            releaseRoom.countDown()
            writer.join(3000)
            callbacks.shutdownNow()
        }
        executor.runNext()
        val expectedTime = NativeInputs.start + 120_000L
        assertEquals(100f, room[expectedTime]!!, 0f)
        assertEquals(expectedTime, requireNotNull(PublicationSink.current).timeMillis)
    }

    @Test fun queuedGattNotificationRechecksTheTransportBeforeProcessing() {
        val gatt = currentGatt()
        val characteristic = BluetoothGattCharacteristic(AiDexBleManager.CHAR_F003, 0, 0).apply { value = dataFrame() }
        driver.onCharacteristicChanged(gatt, characteristic)
        drainCallbackPosts()
        assertEquals(1, executor.pending.size)
        currentGatt() // Replace the transport after enqueueing, before execution.
        executor.runNext()
        assertEquals(0, roomWrites)
        assertTrue(runtime.controller.journal.snapshot().isEmpty())
        assertNull(PublicationSink.current)
    }

    @Test fun dequeuedWorkCannotWriteAfterRemovalClosesOwnership() {
        runtime.enqueue { runtime.live(sample(0)) }
        val held = executor.pending.removeFirst()
        runtime.close()
        held.run()
        assertEquals(0, roomWrites)
        assertTrue(runtime.controller.journal.snapshot().isEmpty())
        assertFalse(runtime.enqueue { error("must not execute") })
    }
}
