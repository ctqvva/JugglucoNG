package tk.glucodata.drivers.ottai

import android.bluetooth.BluetoothGatt
import android.content.Context
import java.lang.reflect.Proxy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import tk.glucodata.Applic
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.HistoryRepositoryBridge
import tk.glucodata.HistoryWriteOutcome
import tk.glucodata.SuperGattCallback

/** Readings the user deleted, one by one or with Clear history, stay deleted. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OttaiRemovalTestApplication::class,
    shadows = [OttaiRemovalNatives::class, OttaiRecoveryGatt::class])
class OttaiDeletedReadingsTests {
    private val sensor = "70D07EDCB416"
    private val start = 1_793_223_480_000L
    private val minute = 60_000L
    private lateinit var manager: OttaiBleManager
    private var oldBridge: Any? = null
    private var stored = longArrayOf()
    private var deleted: LongArray? = longArrayOf()
    private val submitted = mutableListOf<Long>()

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication() as Applic
        Applic.app = context
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().clear().commit()
        OttaiRemovalNatives.reset()
        OttaiRecoveryGatt.requests.clear()
        manager = OttaiBleManager(sensor, 0L)
        set("materials", OttaiRegistry.DeviceMaterials("", "x", "", start, "E1.1.4", 0))
        oldBridge = field(HistoryRepositoryAccess::class.java, "bridge").get(HistoryRepositoryAccess)
        HistoryRepositoryAccess.register(Proxy.newProxyInstance(
            HistoryRepositoryBridge::class.java.classLoader, arrayOf(HistoryRepositoryBridge::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getHistoryTimestampsForSensorBlocking" -> stored
                "getDeletedHistoryTimestampsForSensorBlocking" -> deleted
                "storeHistoryBatchAsync" -> {
                    submitted += (args!![1] as LongArray).toList()
                    HistoryWriteOutcome.QUEUED
                }
                else -> null
            }
        } as HistoryRepositoryBridge)
    }

    @After
    fun tearDown() {
        field(HistoryRepositoryAccess::class.java, "bridge").set(HistoryRepositoryAccess, oldBridge)
        field(SuperGattCallback::class.java, "stop").setBoolean(manager, true)
        manager.close()
    }

    @Test
    fun deletedMinutesAreNotDownloadedAgain() {
        stored = (0 until 22).filter { it !in 11..15 }.map { start + it * minute }.toLongArray()
        // A re-read dates a record seconds away from the row the user deleted.
        deleted = (11..15).map { start + it * minute + 2_345L }.toLongArray()
        streaming()
        invoke("requestRoomBackfillAfterLive", 22, 22, true)
        assertTrue(OttaiRecoveryGatt.requests.isEmpty())
        assertTrue(get("roomBackfillChecked") as Boolean)
    }

    @Test
    fun clearedHistoryIsNotDownloadedAgain() {
        deleted = (0 until 22).map { start + it * minute }.toLongArray()
        streaming()
        invoke("requestRoomBackfillAfterLive", 22, 22, true)
        assertTrue(OttaiRecoveryGatt.requests.isEmpty())
    }

    @Test
    fun aFailedDeletedLookupStillBackfills() {
        deleted = null
        streaming()
        invoke("requestRoomBackfillAfterLive", 22, 22, true)
        assertEquals(listOf(0 to 22), OttaiRecoveryGatt.requests)
    }

    @Test
    fun aRedeliveredDeletedMinuteIsNotStored() {
        set("streamStartTimeMs", start + 7_000L)
        deleted = longArrayOf(start + 12 * minute)
        val history = (10..14).map { n -> invoke("emitReading", reading(n), false, 0L, listOf(reading(n)), 0, false)!! }
        invoke("storeDecodedReadings", history, false)
        assertEquals(listOf(10, 11, 13, 14).map { start + 7_000L + it * minute }, submitted)
    }

    private fun streaming() {
        set("streamStartTimeMs", start)
        set("phase", OttaiBleManager::class.java.declaredClasses.single { it.simpleName == "Phase" }
            .enumConstants!!.single { it.toString() == "STREAMING" })
        set("sessionKeyHex", "00".repeat(16))
        set("commandStatus", 3)
        field(SuperGattCallback::class.java, "mBluetoothGatt").set(manager, Shadow.newInstanceOf(BluetoothGatt::class.java))
    }

    private fun reading(n: Int) = OttaiReading(
        OttaiRecord(n, 0, n * 60, 13_411, 33.8, ByteArray(12)), 7.2, start + n * minute, true,
    )

    private fun field(type: Class<*>, name: String) = type.getDeclaredField(name).apply { isAccessible = true }
    // Trailing parameters the caller leaves out (optional callbacks) are passed as null.
    private fun invoke(name: String, vararg args: Any): Any? {
        val method = OttaiBleManager::class.java.declaredMethods.single { it.name == name }.apply { isAccessible = true }
        return method.invoke(manager, *args, *arrayOfNulls<Any>(method.parameterCount - args.size))
    }
    private fun set(name: String, value: Any) = field(OttaiBleManager::class.java, name).set(manager, value)
    private fun get(name: String): Any? = field(OttaiBleManager::class.java, name).get(manager)
}
