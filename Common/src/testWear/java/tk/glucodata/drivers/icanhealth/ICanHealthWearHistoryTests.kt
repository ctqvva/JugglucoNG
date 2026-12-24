package tk.glucodata.drivers.icanhealth

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import android.os.Handler
import java.time.Duration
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import tk.glucodata.Applic
import tk.glucodata.Natives
import tk.glucodata.SuperGattCallback

/** The watch has no Room: whether history is stored is the native store's answer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ICanRebindApplication::class,
    shadows = [ICanWearHistoryNatives::class, ICanRebindGatt::class])
class ICanHealthWearHistoryTests {
    private val sensor = "7BF00099C663AABB"
    private val startMs = (System.currentTimeMillis() / 1000L - 3600L) * 1000L
    private lateinit var context: Applic
    private lateinit var manager: ICanHealthBleManager
    private lateinit var gatt: BluetoothGatt
    private lateinit var handler: Handler

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication() as Applic
        Applic.app = context
        prefs().edit().clear()
            .putInt(ICanHealthConstants.PREF_HISTORY_TZ_REPAIR_PREFIX + sensor,
                ICanHealthConstants.HISTORY_TIMEZONE_REPAIR_GENERATION)
            .commit()
        ICanWearHistoryNatives.reset()
        manager = ICanHealthBleManager(sensor, 0L)
        handler = get("historyWorker") as Handler
        shadowOf(handler.looper).pause()
        gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }
            .set(manager, gatt)
    }

    @After fun tearDown() {
        manager.destroy()
        ICanWearHistoryNatives.reset()
    }

    @Test fun aBatchTheNativeStoreRefusesIsKeptAndRetried() {
        ICanWearHistoryNatives.refuses = { true }
        transfer(3, 6, 9)
        assertTrue(unsaved())
        assertEquals(0, get("glucoseHistoryImportedRecordCount"))
        assertEquals(-1, get("persistedCoveredSequence"))
        assertEquals(-1, prefs().getInt(ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX + sensor, -1))

        ICanWearHistoryNatives.refuses = { false }
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(31))
        assertFalse(unsaved())
        assertEquals(listOf(3, 6, 9).map(::secondsOf), ICanWearHistoryNatives.rows.toList())
        assertEquals(9, get("persistedCoveredSequence"))
    }

    @Test fun anAcceptedBatchIsWrittenOnceAndCounted() {
        transfer(3, 6, 9)
        assertFalse(unsaved())
        assertEquals(3, get("glucoseHistoryImportedRecordCount"))
        assertEquals(3, ICanWearHistoryNatives.calls)
    }

    @Test fun recordsRefusedBeforeTheStoreRecoversAreNotLost() {
        ICanWearHistoryNatives.refuses = { ICanWearHistoryNatives.calls <= 2 }
        transfer(3, 6, 9)
        assertFalse(unsaved())
        assertEquals(listOf(3, 6, 9).map(::secondsOf), ICanWearHistoryNatives.rows.sorted())
    }

    @Test fun aPartiallyRefusedNativeBatchKeepsTheMissingRecordForLocalRetry() {
        ICanWearHistoryNatives.refuses = { it == secondsOf(6) }
        transfer(3, 6, 9)
        assertTrue(unsaved())
        assertEquals(listOf(3, 9).map(::secondsOf), ICanWearHistoryNatives.rows.toList())
        assertEquals(9, get("persistedCoveredSequence"))
        ICanWearHistoryNatives.refuses = { false }
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(31))
        assertFalse(unsaved())
        assertEquals(listOf(3, 6, 9).map(::secondsOf), ICanWearHistoryNatives.rows.sorted())
    }

    @Test fun repeatedNativeRefusalStopsLocalRetriesAndLeavesLaterHistoryWritable() {
        ICanWearHistoryNatives.refuses = { it == secondsOf(6) }
        transfer(3, 6, 9)
        assertTrue(unsaved())
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(31))
        assertTrue(unsaved())
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(61))
        assertFalse(unsaved())
        assertTrue(6 in (get("missingHistory") as Map<*, *>))
        assertEquals(listOf(3, 9).map(::secondsOf), ICanWearHistoryNatives.rows.toList())
        val calls = ICanWearHistoryNatives.calls
        shadowOf(handler.looper).idleFor(Duration.ofMinutes(10))
        assertEquals(calls, ICanWearHistoryNatives.calls)
        transfer(12, 15)
        assertFalse(unsaved())
        assertEquals(listOf(3, 9, 12, 15).map(::secondsOf), ICanWearHistoryNatives.rows.toList())
    }

    @Test fun storedNativeReadingsExposeAnInteriorGapAfterRestart() {
        val tail = 480
        val observedAt = System.currentTimeMillis()
        val anchor = observedAt - observedAt % 1_000L
        ICanWearHistoryNatives.rows += listOf(anchor / 1_000L - 540L, anchor / 1_000L)
        set("persistedCoveredSequence", tail)
        set("persistedCoveredTimestampMs", anchor)
        set("currentSequenceNumber", tail)
        set("currentSequenceObservedAtMs", observedAt)
        set("sessionStartEpochMs", anchor - tail * 60_000L)
        assertEquals(tail - 6, queryForStart())
    }

    @Test fun reacquiredWatchRecognizesThePhonesAlternatePhaseWithoutInventingCoverage() {
        val sequence = 480
        val now = System.currentTimeMillis()
        val edge = (now / 1_000L - 540L) * 1_000L
        val peerPhase = edge + 180_000L + 68_000L
        val peerTail = edge + 540_000L
        val imported = listOf(edge, peerPhase, peerTail).map { it / 1_000L }
        ICanWearHistoryNatives.rows += imported
        set("persistedCoveredSequence", sequence)
        set("persistedCoveredTimestampMs", edge)
        set("currentSequenceNumber", sequence + 9)
        set("currentSequenceObservedAtMs", now)
        set("sessionStartEpochMs", edge - sequence * 60_000L + 68_000L)

        assertEquals(sequence + 6, queryForStart())
        assertEquals(setOf(sequence, sequence + 3, sequence + 9), get("coveredHistorySequences"))
        // Inspection must not add or rewrite native readings. Returned history
        // for the missing sequence will be dated on the established cadence.
        assertEquals(imported, ICanWearHistoryNatives.rows.toList())
        val resolve = manager.javaClass.getDeclaredMethod("resolveHistoryTimestampMs", Int::class.java, Long::class.java)
            .apply { isAccessible = true }
        assertEquals(edge + 360_000L, resolve.invoke(manager, sequence + 6, now))
        assertNull(resolve.invoke(manager, sequence + 12, now))
    }

    @Test fun anEmptyNativeStoreAllowsTheInitialPull() {
        val observed = System.currentTimeMillis()
        set("currentSequenceNumber", 480)
        set("currentSequenceObservedAtMs", observed)
        set("sessionStartEpochMs", observed - 480 * 60_000L)
        assertEquals(3, queryForStart())
        assertEquals(true, get("historyCoverageChecked"))
    }

    @Test fun anEmptyNativeStoreCanRecoverThePersistedEdge() {
        val observed = System.currentTimeMillis()
        set("persistedCoveredSequence", 480)
        set("persistedCoveredTimestampMs", observed)
        set("currentSequenceNumber", 480)
        set("currentSequenceObservedAtMs", observed)
        set("sessionStartEpochMs", observed - 480 * 60_000L)
        assertEquals(480, queryForStart())
    }

    private fun queryForStart(): Any? {
        manager.javaClass.getDeclaredMethod("startHistoryCoverageQuery", BluetoothGatt::class.java)
            .apply { isAccessible = true }.invoke(manager, gatt)
        shadowOf(handler.looper).idle()
        return manager.javaClass.getDeclaredMethod("resolveAutomaticGlucoseHistoryStartSequence")
            .apply { isAccessible = true }.invoke(manager)
    }

    @Test fun aPendingTimezoneRepairLeavesTheReadingsAroundTheBatchAlone() {
        prefs().edit().remove(ICanHealthConstants.PREF_HISTORY_TZ_REPAIR_PREFIX + sensor).commit()
        set("historyTzRepairLoadedSensorId", null)
        val older = secondsOf(-60)
        val newer = secondsOf(100)
        ICanWearHistoryNatives.rows += listOf(older, newer)
        val sequences = (1..30).map { it * 3 }.toIntArray()
        transfer(*sequences)
        assertEquals(0, ICanWearHistoryNatives.rebases)
        assertEquals(listOf(older) + sequences.map(::secondsOf) + newer, ICanWearHistoryNatives.rows.sorted())
        assertEquals(sequences.size, ICanWearHistoryNatives.calls)
        assertEquals(30, get("glucoseHistoryImportedRecordCount"))
        assertEquals("not repaired, so not marked so", 0,
            prefs().getInt(ICanHealthConstants.PREF_HISTORY_TZ_REPAIR_PREFIX + sensor, 0))
    }

    @Test fun aSessionOlderThanTheMirrorWindowIsNotClearedByABackfill() {
        ICanWearHistoryNatives.startMs = startMs - Duration.ofDays(20).toMillis()
        val older = secondsOf(-600)
        ICanWearHistoryNatives.rows += older
        transfer(3, 6, 9)
        assertEquals(0, ICanWearHistoryNatives.rebases)
        assertEquals(listOf(older) + listOf(3, 6, 9).map(::secondsOf), ICanWearHistoryNatives.rows.sorted())
    }

    @Test fun liveWritePastDay15DoesNotClearHistoryThroughAShortAlias() {
        val originMs = startMs - Duration.ofDays(16).toMillis()
        val mirrored = secondsOf(-600)
        ICanWearHistoryNatives.startMs = originMs
        ICanWearHistoryNatives.rows += mirrored
        val alias = checkNotNull(ICanHealthConstants.nativeLookupSensorAlias(sensor))
        ICanWearHistoryNatives.activeName = alias
        val prepare = manager.javaClass.getDeclaredMethod(
            "prepareNativeMirrorWindow", String::class.java, Long::class.java, Boolean::class.java,
        ).apply { isAccessible = true }

        ICanWearHistoryNatives.capacity = 28 * 1440
        assertEquals(originMs / 1000, prepare.invoke(manager, alias, secondsOf(0), true))
        assertEquals(alias, ICanWearHistoryNatives.capacityName)

        ICanWearHistoryNatives.capacity = 0
        assertEquals(originMs / 1000, prepare.invoke(manager, alias, secondsOf(3), true))
        assertEquals(0, ICanWearHistoryNatives.rebases)
        assertEquals(listOf(mirrored), ICanWearHistoryNatives.rows.toList())
    }

    @Suppress("DEPRECATION")
    private fun transfer(vararg sequences: Int) {
        set("historyBackfillRequested", true)
        set("historyBackfillPhase", Class.forName(manager.javaClass.name + "\$HistoryBackfillPhase").enumConstants!!
            .first { (it as Enum<*>).name == "GLUCOSE" })
        val record = manager.javaClass.getDeclaredMethod("recordHistoryBackfillSample", Int::class.java,
            Long::class.java, Float::class.java, Float::class.java, Float::class.java).apply { isAccessible = true }
        sequences.forEach { record.invoke(manager, it, secondsOf(it) * 1000L, 100f, Float.NaN, Float.NaN) }
        val racp = BluetoothGattCharacteristic(ICanHealthConstants.RACP, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
        racp.value = byteArrayOf(0x06, 0x00, 0xF1.toByte(), ICanHealthConstants.RACP_RESULT_SUCCESS.toByte())
        manager.onCharacteristicChanged(gatt, racp)
        shadowOf(handler.looper).idle()
    }

    private fun secondsOf(sequence: Int) = startMs / 1000L + sequence * 60L

    private fun unsaved() = (get("historyImport") as ICanHealthHistoryImport).hasUnsaved()

    private fun prefs() = context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)

    private fun get(name: String): Any? = manager.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(manager)

    private fun set(name: String, value: Any?) = manager.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.set(manager, value)
}

@Implements(value = Natives::class, callThroughByDefault = false)
class ICanWearHistoryNatives {
    companion object {
        var refuses: (Long) -> Boolean = { false }
        var calls = 0
        var rebases = 0
        var startMs = 0L
        var capacity = 0
        var capacityName: String? = null
        var activeName = "7BF00099C663AABB"
        val rows = LinkedHashSet<Long>()

        fun reset() {
            refuses = { false }
            calls = 0
            rebases = 0
            startMs = 0L
            capacity = 0
            capacityName = null
            activeName = "7BF00099C663AABB"
            rows.clear()
        }

        @JvmStatic @Implementation fun getGlucoseHistoryForSensor(name: String, start: Long): LongArray? =
            rows.filter { it > start }.flatMap { listOf(it, 1000L, 0L) }.toLongArray().takeIf { it.isNotEmpty() }
        @JvmStatic @Implementation fun __staticInitializer__() {}

        @JvmStatic @Implementation fun activeSensors(): Array<String> = arrayOf(activeName)

        @JvmStatic @Implementation fun getSensorStreamCapacity(name: String): Int {
            capacityName = name
            return capacity
        }

        @JvmStatic @Implementation fun str2sensorptr(name: String?): Long = 1L

        @JvmStatic @Implementation fun getSensorStartmsecFromSensorptr(sensorptr: Long): Long = startMs

        @JvmStatic @Implementation fun rebaseDirectStreamWindow(sensorId: String?, startTimeSec: Long) {
            rebases++
            rows.clear()
        }

        @JvmStatic @Implementation fun addGlucoseStreamWithTemp(
            time: Long, glucose: Float, temperatureC: Float, sensorId: String?,
        ): Boolean {
            calls++
            return !refuses(time) && run { rows.add(time); true }
        }
    }
}
