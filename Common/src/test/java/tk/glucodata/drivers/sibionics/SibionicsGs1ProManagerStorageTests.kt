package tk.glucodata.drivers.sibionics

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.Applic
import tk.glucodata.LiveReadingLanes
import tk.glucodata.Natives
import tk.glucodata.SuperGattCallback

/**
 * Manager-level failure-sequence tests (native storage substituted):
 * phone-clock rollback must not durably decide sensor records, historical
 * recovery must store without publishing stale values as live, and the
 * native view mode must track the Kotlin selection.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = SibionicsGs1ProManagerStorageTests.TestApplication::class,
    shadows = [SibionicsGs1ProManagerStorageTests.NativeSource::class,
        SibionicsGs1ProManagerStorageTests.SuperGattSource::class])
class SibionicsGs1ProManagerStorageTests {
    class TestApplication : Applic() { override fun onCreate() {} }

    @Implements(value = Natives::class, callThroughByDefault = false)
    class NativeSource {
        companion object {
            var mirrorCalls = 0
            var lastViewMode = -1
            var lastViewModeSerial: String? = null

            @JvmStatic @Implementation
            fun ensureSensorShellWithCapacity(name: String, startSec: Long, capacityMinutes: Int): Long = 1L

            @JvmStatic @Implementation
            fun ensureSensorShell(name: String, startSec: Long): Long = 1L

            @JvmStatic @Implementation
            fun setSensorManagedFamily(name: String, code: Int) {}

            @JvmStatic @Implementation
            fun setSensorViewMode(name: String, mode: Int) {
                lastViewModeSerial = name
                lastViewMode = mode
            }

            @JvmStatic @Implementation
            fun hasSensorStreamCapacity(name: String, minutes: Int): Boolean = true

            @JvmStatic @Implementation
            fun addGlucoseStreamBatchWithRawTemp(
                times: LongArray, glucoses: FloatArray, raws: FloatArray, temperatures: FloatArray, name: String,
            ): Int {
                mirrorCalls++
                return times.size
            }
        }
    }

    @Implements(value = SuperGattCallback::class, callThroughByDefault = true)
    class SuperGattSource {
        companion object {
            var processExternalCalls = 0

            @JvmStatic @Implementation
            fun processExternalCurrentReading(
                sensorSerial: String, reading: LiveReadingLanes, rate: Float,
                timmsec: Long, sensorgen: Int,
            ) {
                processExternalCalls++
            }
        }
    }

    private val serial = "SIBI:D22605TV9X"

    // Near wall-clock now (minute-aligned) so the live-publish freshness
    // guard evaluates against real time like production.
    private var anchorMs: Long = 0L
    private lateinit var manager: SibionicsGs1ProBleManager

    private fun enc(plain: Int) = plain xor 0x2CFC

    private fun rec(index: Int, currentPlain: Int = 120, displayPlain: Int = 0xFF01) =
        SibionicsV3Protocol.Message.GsRecord(
            index = index, reindex = 0, temp = 350, dump = 10073,
            current = enc(currentPlain), displayGlucose = displayPlain,
            algorithmGlucose = 0x2CFC, trend = 2, presentCstate = 0,
            algorithmCstate = 0, tstate = 0, dstate = 1, algorithmReserved = 1,
            ceVoltage = 10990, reVoltage = 11106,
        )

    private fun setField(name: String, value: Any?) {
        val f = SibionicsGs1ProBleManager::class.java.getDeclaredField(name)
        f.isAccessible = true
        f.set(manager, value)
    }

    private fun policy(): SibionicsGs1ProStoragePolicy {
        val f = SibionicsGs1ProBleManager::class.java.getDeclaredField("storagePolicy")
        f.isAccessible = true
        return f.get(manager) as SibionicsGs1ProStoragePolicy
    }

    private fun invokeStorePage(records: List<SibionicsV3Protocol.Message.GsRecord>, arrivalMs: Long) {
        val m = SibionicsGs1ProBleManager::class.java.getDeclaredMethod(
            "storePage",
            SibionicsGs1ProSession.Action.Page::class.java,
            Long::class.javaPrimitiveType,
        )
        m.isAccessible = true
        m.invoke(manager, SibionicsGs1ProSession.Action.Page(0x39, records), arrivalMs)
    }

    private fun awaitCondition(timeoutMs: Long = 60_000, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            Thread.sleep(10)
        }
        return cond()
    }

    @Before fun setUp() {
        val context = RuntimeEnvironment.getApplication() as TestApplication
        Applic.app = context
        context.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        NativeSource.mirrorCalls = 0
        SuperGattSource.processExternalCalls = 0
        NativeSource.lastViewMode = -1
        NativeSource.lastViewModeSerial = null
        anchorMs = System.currentTimeMillis() / 60_000L * 60_000L - 70 * 60_000L
        manager = SibionicsGs1ProBleManager(serial, 0L)
        setField("activationAnchorMs", anchorMs)
        setField("identityVerifiedForStorage", true)
        setField("storagePolicy", SibionicsGs1ProStoragePolicy(initialWatermark = 59))
    }

    @After fun tearDown() {
        runCatching { manager.close() }
    }

    @Test
    fun clockRollbackDoesNotDecideRecordsAndRecoveryStoresThem() {
        val records = listOf(
            rec(60, currentPlain = 120, displayPlain = 115),
            rec(61, currentPlain = 121),
            rec(62, currentPlain = 119),
            rec(63, currentPlain = 122),
            rec(64, currentPlain = 121),
        )
        val sample60 = anchorMs + 60 * 60_000L
        // Phone clock rolled back 3h: sample times look future-dated.
        invokeStorePage(records, sample60 - 3 * 3_600_000L)
        // Deterministic coordination: wait until the store task has run and
        // flagged the drift block, instead of a fixed sleep.
        assertTrue(awaitCondition {
            val f = SibionicsGs1ProBleManager::class.java.getDeclaredField("driftBlocked")
            f.isAccessible = true
            f.getBoolean(manager)
        })
        // Nothing stored, nothing decided: watermark stays at 59.
        assertEquals(0, NativeSource.mirrorCalls)
        assertEquals(59, policy().watermark)

        // Clock corrected: the same pages store and decide normally.
        invokeStorePage(records, sample60 + 5_000L)
        assertTrue(awaitCondition { policy().watermark == 64 })
        assertTrue(NativeSource.mirrorCalls > 0)
    }

    @Test
    fun historicalRecoveryStoresWithoutPublishingStaleCurrent() {
        val records = listOf(
            rec(60, currentPlain = 120, displayPlain = 115),
            rec(61, currentPlain = 121),
        )
        val sample61 = anchorMs + 61 * 60_000L
        // One hour old (within drift tolerance): stored, but not published
        // as the live current reading.
        invokeStorePage(records, sample61 + 3_600_000L)
        assertTrue(awaitCondition { NativeSource.mirrorCalls > 0 })
        Thread.sleep(200)
        assertEquals(0, SuperGattSource.processExternalCalls)
        val context = RuntimeEnvironment.getApplication()
        assertEquals(0L, SibionicsRegistry.loadGs1ProLatestReading(context, serial).timeMs)

        // A fresh record (sampled seconds ago) publishes normally afterwards.
        val fresh = listOf(rec(70, currentPlain = 122))
        invokeStorePage(fresh, anchorMs + 70 * 60_000L + 1_000L)
        assertTrue(awaitCondition {
            SibionicsRegistry.loadGs1ProLatestReading(context, serial).timeMs ==
                anchorMs + 70 * 60_000L
        })
        assertTrue(awaitCondition { SuperGattSource.processExternalCalls > 0 })
    }

    @Test
    fun viewModeSelectionSyncsToNativeShell() {
        manager.viewMode = 2
        assertEquals(serial, NativeSource.lastViewModeSerial)
        assertEquals(2, NativeSource.lastViewMode)
        // And mirror writes re-assert it (shell creation/restore path).
        NativeSource.lastViewMode = -1
        invokeStorePage(
            listOf(rec(60, currentPlain = 120, displayPlain = 115)),
            anchorMs + 60 * 60_000L + 1_000L,
        )
        assertTrue(awaitCondition { NativeSource.lastViewMode == 2 })
    }

    @Test
    fun progressPersistenceRoundTripsPendingCorrections() {
        // Save/load formats must match exactly (milli-unit ints): pending
        // correction values survive a restart unaltered.
        val context = RuntimeEnvironment.getApplication()
        val progress = SibionicsRegistry.Gs1ProProgress(
            watermark = 62,
            anchor = 60 to -24,
            pendingRevisions = mapOf(
                51 to (207f to 210f),
                52 to (null to 211.5f),
            ),
        )
        SibionicsRegistry.saveGs1ProProgress(context, serial, progress)
        val loaded = SibionicsRegistry.loadGs1ProProgress(context, serial)
        assertEquals(progress, loaded)
    }
}
