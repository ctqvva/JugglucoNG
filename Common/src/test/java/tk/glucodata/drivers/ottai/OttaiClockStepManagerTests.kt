package tk.glucodata.drivers.ottai

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tk.glucodata.Applic
import tk.glucodata.SuperGattCallback

/** Live dating and publication across a phone clock step, through the manager. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OttaiRemovalTestApplication::class, shadows = [OttaiRemovalNatives::class])
class OttaiClockStepManagerTests {
    private val start = 1_793_223_480_000L
    private val minute = 60_000L
    private lateinit var manager: OttaiBleManager

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication() as Applic
        Applic.app = context
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().clear().commit()
        OttaiRemovalNatives.reset()
        manager = OttaiBleManager("70D07EDCB416", 0L)
        set("materials", OttaiRegistry.DeviceMaterials("", "x", "", start, "E1.1.4", 0))
    }

    @After
    fun tearDown() {
        field(SuperGattCallback::class.java, "stop").setBoolean(manager, true)
        manager.close()
    }

    @Test
    fun liveResumesAfterAForwardClockStepOnceTwoCountersAgree() {
        anchoredAt(lastDataNo = 100)
        val step = 3_600_000L
        assertFalse(bool(emit(101, start + 101 * minute + 4_000L + step)!!, "publishCurrent"))
        assertEquals(start, get("streamStartTimeMs"))
        val arrival = start + 102 * minute + 4_000L + step
        val second = emit(102, arrival)!!
        assertEquals(arrival, long(second, "sampleMs"))
        assertTrue(bool(second, "publishCurrent"))
        assertTrue(bool(second, "persist"))
        assertEquals(arrival - 102 * minute, get("streamStartTimeMs"))
        // History now dates on the new clock too.
        assertEquals(arrival - 2 * minute, invoke("resolveSampleTimeMs", reading(100), false, 0L))
    }

    @Test
    fun liveIsPublishedAgainRightAfterABackwardClockStep() {
        anchoredAt(lastDataNo = 100)
        assertTrue(bool(emit(101, start + 101 * minute + 4_000L)!!, "publishCurrent"))
        val step = -3_600_000L
        val arrival = start + 102 * minute + 4_000L + step
        val first = emit(102, arrival)!!
        assertEquals(arrival, long(first, "sampleMs"))
        assertTrue(bool(first, "publishCurrent"))
        assertTrue(bool(first, "persist"))
        val next = start + 103 * minute + 4_000L + step
        emit(103, next)
        assertEquals(next - 103 * minute, get("streamStartTimeMs"))
    }

    @Test
    fun aForwardClockStepInsideWarmupDoesNotSkipIt() {
        anchoredAt(lastDataNo = 3)
        val step = 3_600_000L
        assertNull(emit(4, start + 4 * minute + 4_000L + step))
        // The second counter re-anchors on the new clock; the record is still in warmup.
        assertNull(emit(5, start + 5 * minute + 4_000L + step))
        assertEquals(start + step + 4_000L, get("streamStartTimeMs"))
        // A warmup minute read later as history is dated on the new clock and still refused.
        val missed = reading(6)
        assertNull(invoke("emitReading", missed, false, 0L, listOf(missed), 0, false))
        // Warmup ends where it would have without the step.
        assertNull(emit(9, start + 9 * minute + 4_000L + step))
        assertTrue(bool(emit(10, start + 10 * minute + 4_000L + step)!!, "publishCurrent"))
    }

    @Test
    fun aStartFromTheCloudIsNotMovedByTheCorrectionOfAWrongClock() {
        // A two-day-old sensor whose start came from the cloud; the phone booted 30 days behind.
        val behind = 30L * 24 * 60 * minute
        set("streamStartTimeMs", start - behind)
        set("streamStartReliable", true)
        set("lastDataNo", 2880)
        assertNull(emit(2881, start + 2881 * minute + 4_000L))
        val arrival = start + 2882 * minute + 4_000L
        val resumed = emit(2882, arrival)!!
        assertEquals(arrival, long(resumed, "sampleMs"))
        assertTrue(bool(resumed, "publishCurrent"))
    }

    private fun anchoredAt(lastDataNo: Int) {
        set("streamStartTimeMs", start)
        set("streamStartReliable", true)
        set("lastDataNo", lastDataNo)
    }

    private fun emit(n: Int, arrival: Long): Any? {
        val r = reading(n)
        return invoke("emitReading", r, true, arrival, listOf(r), 0, false)
    }

    private fun reading(n: Int) = OttaiReading(
        OttaiRecord(n, 0, n * 60, 13_411, 33.8, ByteArray(12)), 7.2, start + n * minute, true,
    )

    private fun long(emitted: Any, name: String) = emitted.javaClass.getDeclaredField(name).apply { isAccessible = true }.getLong(emitted)
    private fun bool(emitted: Any, name: String) = emitted.javaClass.getDeclaredField(name).apply { isAccessible = true }.getBoolean(emitted)
    private fun field(type: Class<*>, name: String) = type.getDeclaredField(name).apply { isAccessible = true }
    // Trailing parameters the caller leaves out (optional callbacks) are passed as null.
    private fun invoke(name: String, vararg args: Any): Any? {
        val method = OttaiBleManager::class.java.declaredMethods.single { it.name == name }.apply { isAccessible = true }
        return method.invoke(manager, *args, *arrayOfNulls<Any>(method.parameterCount - args.size))
    }
    private fun set(name: String, value: Any) = field(OttaiBleManager::class.java, name).set(manager, value)
    private fun get(name: String): Any? = field(OttaiBleManager::class.java, name).get(manager)
}
