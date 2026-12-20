package tk.glucodata.drivers.ottai

import android.content.Context
import java.lang.reflect.Proxy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.Applic
import tk.glucodata.HealthConnect
import tk.glucodata.HealthConnectAccess
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.HistoryRepositoryBridge
import tk.glucodata.MainActivity
import tk.glucodata.Natives
import tk.glucodata.SuperGattCallback

/** Accepted live readings reach Health Connect, and only once native holds them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OttaiRemovalTestApplication::class,
    shadows = [OttaiHealthConnectNatives::class])
class OttaiHealthConnectExportTests {
    private val sensor = "70D07EDCB416"
    private val start = 1_793_223_480_000L
    private val minute = 60_000L
    private lateinit var manager: OttaiBleManager
    private var oldBridge: Any? = null
    private var oldHealth: Any? = null
    private var nativeStores = true
    private val exports = mutableListOf<Pair<Long, String>>()
    private val events = mutableListOf<String>()

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication() as Applic
        Applic.app = context
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().clear().commit()
        manager = OttaiBleManager(sensor, 0L)
        set("materials", OttaiRegistry.DeviceMaterials("", "x", "", start, "E1.1.4", 0))
        set("nativeGlucoseMirror", OttaiNativeGlucoseMirror({ seconds, _, _, _ -> events += "native $seconds"; nativeStores }, { _, _ -> }))
        oldBridge = field(HistoryRepositoryAccess::class.java, "bridge").get(HistoryRepositoryAccess)
        HistoryRepositoryAccess.register(Proxy.newProxyInstance(
            HistoryRepositoryBridge::class.java.classLoader, arrayOf(HistoryRepositoryBridge::class.java),
        ) { _, _, _ -> null } as HistoryRepositoryBridge)
        oldHealth = field(HealthConnectAccess::class.java, "bridge").get(HealthConnectAccess)
        HealthConnectAccess.register(object : HealthConnect {
            override fun start(activity: MainActivity) {}
            override fun stop() {}
            override fun writeAll(sensorPtr: Long, sensorName: String) {
                exports += sensorPtr to sensorName
                events += "export"
            }
        })
    }

    @After
    fun tearDown() {
        field(HistoryRepositoryAccess::class.java, "bridge").set(HistoryRepositoryAccess, oldBridge)
        field(HealthConnectAccess::class.java, "bridge").set(HealthConnectAccess, oldHealth)
        field(SuperGattCallback::class.java, "stop").setBoolean(manager, true)
        manager.close()
    }

    @Test
    fun anAcceptedLiveReadingIsExportedToHealthConnect() {
        storeLive(101)
        // The pointer comes from the id lookup: Ottai callbacks keep no dataptr. The watch never exports.
        val expected = if (Applic.isWearable) emptyList() else listOf(OttaiHealthConnectNatives.SENSOR_PTR to sensor)
        assertEquals(expected, exports)
    }

    @Test
    fun finalHistoryExportsWithoutALiveCallback() {
        set("streamStartTimeMs", start)
        set("streamStartReliable", true)
        set("commandStatus", 4)
        val r = reading(101)
        val history = invoke("emitReading", r, false, start + 101 * minute + 2_000L, listOf(r), 0, false)!!
        invoke("storeDecodedReadings", listOf(history), false)
        assertEquals(if (Applic.isWearable) 0 else 1, exports.size)
    }

    @Test
    fun aReadingNativeDidNotStoreClaimsNoExport() {
        nativeStores = false
        storeLive(101)
        assertEquals(emptyList<Pair<Long, String>>(), exports)
    }

    @Test
    fun aLiveReadingThatHistoryStoredFirstIsExportedOnceNativeHasIt() {
        if (Applic.isWearable) return // The watch never exports.
        historyStoresTheLiveReadingFirst()
        assertEquals(listOf("native ${(start + 101 * minute) / 1000L}", "export"), events)
        // Read again it is published no more, and asks for no export.
        val again = invoke("emitReading", reading(101), true, start + 101 * minute + 9_000L, listOf(reading(101)), 0, false)!!
        invoke("storeDecodedReadings", listOf(again), true)
        idle()
        assertEquals(1, exports.size)
    }

    @Test
    fun aLiveReadingThatHistoryFailedToPutInNativeClaimsNoExport() {
        if (Applic.isWearable) return // The watch never exports.
        nativeStores = false
        historyStoresTheLiveReadingFirst()
        assertEquals(listOf("native ${(start + 101 * minute) / 1000L}"), events)
    }

    @Test
    fun aLiveReadingWhoseHistoryBatchNativeTookOnlyInPartClaimsNoExport() {
        if (Applic.isWearable) return // The watch never exports.
        // Native took one row of two (a short map); the batch count does not say which.
        var took = 1
        set("nativeGlucoseMirror", OttaiNativeGlucoseMirror({ _, _, _, _ -> true }, { _, _ -> }, { s, _, _, _ -> events += "batch ${s.size}"; took }))
        historyStoresTheLiveReadingFirst(listOf(100, 101))
        assertEquals(listOf("batch 2"), events)
        // The whole batch taken, the live reading is exported.
        events.clear()
        took = 2
        historyStoresTheLiveReadingFirst(listOf(102, 103))
        assertEquals(listOf("batch 2", "export"), events)
    }

    private fun idle() = org.robolectric.Shadows.shadowOf((field(OttaiBleManager::class.java, "handler").get(manager) as android.os.Handler).looper).idle()

    private fun historyStoresTheLiveReadingFirst(historyDataNos: List<Int> = listOf(101)) {
        val n = historyDataNos.last()
        set("streamStartTimeMs", start)
        set("streamStartReliable", true)
        set("lastDataNo", n - 1)
        // The history frame carrying n is decoded before the live read of it and stored on the
        // driver's handler, as finishHistoryFrame does.
        val looper = org.robolectric.Shadows.shadowOf((field(OttaiBleManager::class.java, "handler").get(manager) as android.os.Handler).looper)
        looper.pause()
        val frame = historyDataNos.map(::reading)
        val history = frame.mapIndexed { i, r -> invoke("emitReading", r, false, start + n * minute + 2_000L, frame, i, false)!! }
        (field(OttaiBleManager::class.java, "handler").get(manager) as android.os.Handler)
            .post { invoke("storeDecodedReadings", history, false) }
        val live = invoke("emitReading", reading(n), true, start + n * minute + 4_000L, listOf(reading(n)), 0, false)!!
        invoke("storeDecodedReadings", listOf(live), true)
        looper.idle()
        looper.unPause()
    }

    private fun reading(n: Int) = OttaiReading(OttaiRecord(n, 0, n * 60, 13_411, 33.8, ByteArray(12)), 7.2, start + n * minute, true)

    private fun storeLive(n: Int) {
        set("streamStartTimeMs", start)
        set("streamStartReliable", true)
        set("lastDataNo", n - 1)
        val r = reading(n)
        val emitted = invoke("emitReading", r, true, start + n * minute + 4_000L, listOf(r), 0, false)!!
        invoke("storeDecodedReadings", listOf(emitted), true)
    }

    private fun field(type: Class<*>, name: String) = type.getDeclaredField(name).apply { isAccessible = true }
    // Trailing parameters the caller leaves out (optional callbacks) are passed as null.
    private fun invoke(name: String, vararg args: Any): Any? {
        val method = OttaiBleManager::class.java.declaredMethods.single { it.name == name }.apply { isAccessible = true }
        return method.invoke(manager, *args, *arrayOfNulls<Any>(method.parameterCount - args.size))
    }
    private fun set(name: String, value: Any) = field(OttaiBleManager::class.java, name).set(manager, value)
}

@Implements(value = Natives::class, callThroughByDefault = false)
class OttaiHealthConnectNatives {
    companion object {
        const val SENSOR_PTR = 42L

        @JvmStatic @Implementation
        fun __staticInitializer__() {}

        @JvmStatic @Implementation
        fun gethealthConnect(): Boolean = true

        @JvmStatic @Implementation
        fun str2sensorptr(sensorId: String): Long = if (sensorId == "70D07EDCB416") SENSOR_PTR else 0L
    }
}
