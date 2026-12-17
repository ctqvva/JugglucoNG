package tk.glucodata.drivers.ottai

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tk.glucodata.Applic
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.SensorIdentity

/**
 * Native poll time is a realtime high-water mark, so history dated from a provisional anchor
 * must not reach it. Wear has no Room history to retime it later, so the deferred records have
 * to come back through the hole ledger once a reliable anchor exists instead of being lost.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OttaiRemovalTestApplication::class, shadows = [OttaiRemovalNatives::class])
class OttaiDeferredHistoryMirrorTests {
    private val sensorId = "AB1238871A25"

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        Applic.app = context as Applic
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().clear().commit()
        SensorIdentity.invalidateCaches()
        OttaiRemovalNatives.reset()
        HistoryRepositoryAccess::class.java.getDeclaredField("bridge").apply { isAccessible = true }
            .set(HistoryRepositoryAccess, null)
    }

    @Test
    fun historyDeferredBeforeAReliableAnchorIsRequestedAgain() {
        val manager = OttaiBleManager(sensorId, 0L)
        try {
            set(manager, "materials", OttaiRegistry.DeviceMaterials("", "", "", 0L, "", 0))
            val writesBefore = OttaiRemovalNatives.nativeWrites

            invoke(manager, "mirrorHistoryIntoNative", sensorId, listOf(reading()))

            assertEquals("provisional history must not reach native storage", writesBefore, OttaiRemovalNatives.nativeWrites)
            assertTrue(holeRanges(manager).none { 1 in it.first until it.second })

            set(manager, "streamStartTimeMs", 120_000L)
            set(manager, "streamStartReliable", true)
            invoke(manager, "mirrorLiveReadingIntoNative", sensorId, reading())

            assertTrue("deferred records must return to the hole ledger", waitForHole(manager, 1))
        } finally {
            manager.close()
        }
    }

    private fun waitForHole(manager: OttaiBleManager, dataNo: Int): Boolean {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (holeRanges(manager).any { dataNo in it.first until it.second }) return true
            Thread.sleep(20L)
        }
        return false
    }

    private fun holeRanges(manager: OttaiBleManager): List<Pair<Int, Int>> {
        val lock = OttaiBleManager::class.java.getDeclaredField("historyHolesLock")
            .apply { isAccessible = true }.get(manager)
        val holes = OttaiBleManager::class.java.getDeclaredField("historyHoles")
            .apply { isAccessible = true }
        return synchronized(lock) {
            @Suppress("UNCHECKED_CAST")
            (holes.get(manager) as List<OttaiBleManager.HistoryHole>).map { it.start to it.endExclusive }
        }
    }

    private fun reading(): Any {
        val type = OttaiBleManager::class.java.declaredClasses.single { it.simpleName == "EmittedReading" }
        return type.declaredConstructors.single().apply { isAccessible = true }
            .newInstance(120_000L, 110f, 110f, true, true, true, true, 180_000L, 1, 30f)
    }

    private fun invoke(manager: OttaiBleManager, name: String, vararg args: Any) {
        OttaiBleManager::class.java.declaredMethods.single { it.name == name }
            .apply { isAccessible = true }.invoke(manager, *args)
    }

    private fun set(manager: OttaiBleManager, name: String, value: Any) {
        OttaiBleManager::class.java.getDeclaredField(name).apply { isAccessible = true }.set(manager, value)
    }
}
