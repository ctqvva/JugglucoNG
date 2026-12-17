package tk.glucodata.drivers.ottai

import android.bluetooth.BluetoothGatt
import android.content.Context
import java.lang.reflect.Proxy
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
    // Rows that were in the future when the user deleted them: the plain lookup returns them too.
    private var deletedInFuture = longArrayOf()
    private var deletedLookups = 0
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
                // Only rows in the range asked for, as the store gives them.
                "getHistoryTimestampsForSensorBlocking" -> stored.inRange(args!!)
                "getDeletedHistoryTimestampsForSensorBlocking" -> deleted?.let { it + deletedInFuture }?.inRange(args!!)
                "getDeletedPastHistoryTimestampsForSensorBlocking" -> {
                    deletedLookups++
                    deleted?.inRange(args!!)
                }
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
    fun aDeletedRecordStaysDeletedWhenTheAnchorMovesForwardAcrossAMinuteBoundary() =
        deletedRecordAfterTheAnchorMoves(start + 59_000L, 3_000L)

    @Test
    fun aDeletedRecordStaysDeletedWhenTheAnchorMovesBackAcrossAMinuteBoundary() =
        deletedRecordAfterTheAnchorMoves(start + 1_000L, -3_000L)

    private fun deletedRecordAfterTheAnchorMoves(anchorMs: Long, moveMs: Long) {
        // Past warmup however it is judged (by the counter or by the clock).
        store(anchorMs, 20..24)
        // The user deletes record 22 alone.
        deleted = longArrayOf(anchorMs + 22 * minute)
        // Moved, the anchor dates a neighbour in the minute record 22 was stored in.
        val moved = anchorMs + moveMs
        assertEquals(listOf(20, 21, 23, 24).map { moved + it * minute }, store(moved, 20..24))
    }

    @Test
    fun aReconnectAfterTheAnchorMovedForwardAsksOnlyForWhatWasNeverStored() =
        diffAfterTheAnchorMoves(start + 59_000L, 3_000L)

    @Test
    fun aReconnectAfterTheAnchorMovedBackAsksOnlyForWhatWasNeverStored() =
        diffAfterTheAnchorMoves(start + 1_000L, -3_000L)

    private fun diffAfterTheAnchorMoves(anchorMs: Long, moveMs: Long) {
        val rows = storedEarlier(anchorMs, 0 until 22)
        // Record 12 deleted, record 15 never stored.
        deleted = longArrayOf(rows[12])
        stored = rows.filterIndexed { n, _ -> n != 12 && n != 15 }.toLongArray()
        streaming(anchorMs + moveMs)
        invoke("requestRoomBackfillAfterLive", 22, -1, true)
        assertEquals(listOf(15 to 1), OttaiRecoveryGatt.requests)
        // Nothing else is put on the ledger for later.
        assertEquals("HistoryHole(start=15, endExclusive=16, attempts=0)", (get("historyHoles") as Collection<*>).joinToString())
    }

    @Test
    fun rowsAnAnchorAnHourEarlierDatedAreNotDownloadedAgain() {
        // A phone clock step moved the anchor an hour forward; the rows stored before it stay put.
        stored = storedEarlier(start, 0 until 40).toLongArray()
        streaming(start + 3_600_000L)
        invoke("requestRoomBackfillAfterLive", 40, -1, true)
        assertTrue(OttaiRecoveryGatt.requests.isEmpty())
    }

    @Test
    fun aDiffWaitsForTheFirstLiveRecordAfterAnActivation() {
        // Rows of the activation before; this one restarted the counter.
        stored = storedEarlier(start, 0 until 40).toLongArray()
        invoke("markActivationCommandSent")
        val restarted = System.currentTimeMillis()
        streaming(restarted)
        invoke("requestRoomBackfillAfterLive", 40, -1, true)
        // The old rows would count as this counter's 0..39: nothing is asked for, nor settled.
        assertTrue(OttaiRecoveryGatt.requests.isEmpty())
        assertFalse(get("roomBackfillChecked") as Boolean)
        assertTrue(get("historyDiffRetryPending") as Boolean)
        // The first live record shows the restart; the diff then asks for this counter's records.
        storeLive(restarted, 41)
        invoke("requestRoomBackfillAfterLive", 41, -1, true)
        assertEquals(0, OttaiRecoveryGatt.requests.firstOrNull()?.first)
    }

    @Test
    fun anEndedSensorSettlesAnActivationByItsConfirmedStartAndDiffs() {
        stored = storedEarlier(start, 0 until 40).toLongArray()
        invoke("markActivationCommandSent")
        val restarted = System.currentTimeMillis()
        // Ended before any live record was stored. An anchor from the provisional start assumes
        // the restart it would have to show: the activation stays pending and nothing is asked.
        streaming(restarted)
        set("commandStatus", 4)
        invoke("requestRoomBackfillAfterLive", 40, -1, true)
        assertTrue((get("datingJournal") as OttaiDatingJournal).activationPending())
        assertTrue(OttaiRecoveryGatt.requests.isEmpty())
        // A start a live read confirmed after the activation shows the counter restarted, so the
        // old rows are not this counter's 0..39.
        set("materials", OttaiRegistry.DeviceMaterials("", "x", "", restarted, "E1.1.4", 0))
        invoke("requestRoomBackfillAfterLive", 40, -1, true)
        assertFalse((get("datingJournal") as OttaiDatingJournal).activationPending())
        assertEquals(0, OttaiRecoveryGatt.requests.firstOrNull()?.first)
    }

    @Test
    fun clearedHistoryIsNotDownloadedAgainAfterTheAnchorMoves() {
        deleted = storedEarlier(start + 20_000L, 0 until 22).toLongArray()
        streaming(start + 60_000L)
        invoke("requestRoomBackfillAfterLive", 22, -1, true)
        assertTrue(OttaiRecoveryGatt.requests.isEmpty())
        assertTrue(get("roomBackfillChecked") as Boolean)
    }

    @Test
    fun clearedHistoryIsNotStoredAgainAfterTheAnchorMoves() {
        deleted = store(start + 20_000L, 10..30).toLongArray()
        assertTrue(store(start + 60_000L, 10..30).isEmpty())
    }

    @Test
    fun aDeletionTwoStartsCouldHaveDatedHidesNoReading() {
        // Two sessions dated the same rows a minute apart: one row could have held either record.
        store(start, 10..14)
        store(start + minute, 10..14)
        deleted = longArrayOf(start + 12 * minute)
        val reread = start + 30_000L
        assertEquals((10..14).map { reread + it * minute }, store(reread, 10..14))
    }

    @Test
    fun aDeletionOlderThanTheJournalHidesNoReading() {
        deleted = longArrayOf(start + 12 * minute + 2_345L)
        assertEquals((10..14).map { start + it * minute }, store(start, 10..14))
    }

    @Test
    fun aFailedDeletedLookupStillBackfills() {
        // Journaled, so the deleted rows are looked up; the lookup fails, and nothing is stored.
        storedEarlier(start, 0 until 22)
        deleted = null
        streaming(start)
        invoke("requestRoomBackfillAfterLive", 22, -1, true)
        assertTrue(deletedLookups > 0)
        assertEquals(listOf(0 to 22), OttaiRecoveryGatt.requests)
    }

    @Test
    fun aRowThatWasInTheFutureWhenDeletedHidesNoReading() {
        // An older build dated it from a wrong start; it sits on this start's grid by chance.
        store(start, 10..14)
        deletedInFuture = longArrayOf(start + 12 * minute)
        assertEquals((10..14).map { start + it * minute }, store(start, 10..14))
    }

    @Test
    fun deletionsHoldAcrossADisconnectAndReconnect() {
        store(start + 59_000L, 10..14)
        deleted = longArrayOf(start + 59_000L + 12 * minute)
        OttaiRegistry.removeSensor(RuntimeEnvironment.getApplication(), sensor)
        field(SuperGattCallback::class.java, "stop").setBoolean(manager, true)
        manager.close()
        manager = OttaiBleManager(sensor, 0L)
        manager.restoreFromPersistence(RuntimeEnvironment.getApplication())
        val moved = start + 62_000L
        assertEquals(listOf(10, 11, 13, 14).map { moved + it * minute }, store(moved, 10..14))
    }

    @Test
    fun aNewActivationMapsNoEarlierDeletionOntoItsRecords() {
        store(start, 10..14)
        deleted = longArrayOf(start + 12 * minute)
        // Activated again (the driver reads the real clock); the counter restarted, as its first live
        // record shows: record 12 of this activation is a new reading.
        invoke("markActivationCommandSent")
        // The counter starts once the activation is acknowledged.
        val restarted = System.currentTimeMillis()
        // A history chunk of the old records, stored after the activation was written, tells nothing.
        // (Numbers this test does not read again: a record refused here would be refused again by
        // its number and raw value, and reading(n) gives the new counter the same ones.)
        store(start, 15..16)
        // Past warmup however it is judged (by the counter or by the clock from the activation).
        storeLive(restarted, 10)
        assertEquals((11..14).map { restarted + it * minute }, store(restarted, 11..14))
    }

    @Test
    fun anActivationOnASensorThatCountsOnKeepsItsDeletions() {
        store(start, 10..14)
        deleted = longArrayOf(start + 12 * minute)
        invoke("markActivationCommandSent")
        // The mark outlives a restart of the app.
        assertTrue(OttaiRegistry.loadDatingJournal(RuntimeEnvironment.getApplication(), sensor).orEmpty().startsWith("A:"))
        // The counter went on; the anchor moved a little. Its first live record stored comes past the
        // activation's warmup however it is judged, and the live anchor confirms the old start.
        val moved = start + 3_000L
        storeLive(moved, ((System.currentTimeMillis() - moved) / minute).toInt() + 11)
        set("materials", OttaiRegistry.DeviceMaterials("", "x", "", moved, "E1.1.4", 0))
        assertEquals(listOf(10, 11, 13, 14).map { moved + it * minute }, store(moved, 10..14))
    }

    @Test
    fun aCounterThatWentOnMapsNothingThroughTheProvisionalStart() {
        // Rows of this activation, started 100 minutes ago; 30..34 never stored.
        val old = (System.currentTimeMillis() / minute - 100) * minute
        val rows = storedEarlier(old, 0 until 40)
        stored = rows.filterIndexed { n, _ -> n !in 30..34 }.toLongArray()
        invoke("markActivationCommandSent")
        // A hole retry before the first live record dates 30..34 from the provisional start (half a
        // minute off the old start's grid, so only the journal can map those rows).
        val provisional = (System.currentTimeMillis() / minute) * minute + 30_000L
        stored += store(provisional, 30..34)
        // The counter went on: its first live record settles the activation, and the rows the
        // provisional start dated hold no record. (It comes past the activation's warmup however it
        // is judged, and after those rows: without the clock-step change, which drops a display
        // mark in the future, a live record dated before a stored history row is not stored.)
        val live = ((provisional - old) / minute).toInt() + 40
        storeLive(old, live)
        assertFalse((get("datingJournal") as OttaiDatingJournal).activationPending())
        streaming(old)
        invoke("requestRoomBackfillAfterLive", live + 1, -1, true)
        assertEquals(30, OttaiRecoveryGatt.requests.firstOrNull()?.first)
    }

    @Test
    fun aCounterThatWentOnKeepsAStartAPhoneClockSetBackLeftAfterTheActivation() {
        // Records 10..19 dated before the phone clock was set back an hour, 20..39 after it.
        val step = 3_600_000L
        val journal = OttaiDatingJournal().apply {
            for (n in 10..19) note(n, start + n * minute)
            for (n in 20..39) note(n, start - step + n * minute)
        }
        // Activated at record 40 on the stepped clock, which puts the old clock's start after it.
        val activation = start - step + 40 * minute + 30_000L
        assertTrue(journal.noteActivation(activation))
        // A hole retry meanwhile dates 25 from the provisional start (the activation time).
        journal.note(25, activation + 25 * minute + 20_000L)
        // The counter went on: the provisional start goes, both of its own starts stay.
        assertTrue(journal.settleActivation(41, start - step + 41 * minute + 4_000L))
        assertEquals(12, journal.dataNoOf(start + 12 * minute))
        assertEquals(25, journal.dataNoOf(start - step + 25 * minute))
        assertNull(journal.dataNoOf(activation + 25 * minute + 20_000L))
    }

    @Test
    fun aCounterThatWentOnMapsNothingThroughAProvisionalStartJournaledSinceItsActivation() {
        val activation = start + 40 * minute
        // A second activation 8 minutes later moves the provisional start; cgm-info can move it
        // hours earlier.
        for (provisional in listOf(activation + 8 * minute, activation - 120 * minute)) {
            val journal = OttaiDatingJournal().apply { for (n in 0..39) note(n, start + n * minute) }
            assertTrue(journal.noteActivation(activation))
            assertFalse(journal.noteActivation(activation + 8 * minute))
            // A hole retry dates 30 from the provisional start before the first live record; a
            // live read the anchor dated 3 s off the counter's start is journaled too.
            journal.note(30, provisional + 30 * minute + 20_000L)
            journal.note(40, start + 40 * minute + 3_000L)
            // The marks outlive a restart of the app.
            val restored = OttaiDatingJournal.parse(journal.serialize())
            // The counter went on: the provisional start goes, the counter's own stay.
            assertTrue(restored.settleActivation(41, start + 41 * minute + 4_000L))
            assertNull(restored.dataNoOf(provisional + 30 * minute + 20_000L))
            assertEquals(30, restored.dataNoOf(start + 30 * minute))
            assertEquals(40, restored.dataNoOf(start + 40 * minute + 3_000L))
            // Settled, nothing is marked any more.
            assertFalse(restored.serialize().contains(":A"))
        }
        // A start marked without a pending activation (a tampered journal) is an ordinary one.
        val tampered = OttaiDatingJournal.parse("${start - 3_600_000L}:0:9:A")
        assertTrue(tampered.noteActivation(activation))
        assertTrue(tampered.settleActivation(41, start + 41 * minute + 4_000L))
        assertEquals(5, tampered.dataNoOf(start - 3_600_000L + 5 * minute))
    }

    @Test
    fun anActivationIsSettledByTheFirstLiveRecordEvenAfterARestartOfTheApp() {
        val activation = start + 25 * minute
        val journal = { OttaiDatingJournal().apply { for (n in 0..20) note(n, start + n * minute) } }
        val restarted = OttaiDatingJournal.parse(journal().apply { assertTrue(noteActivation(activation)) }.serialize())
        // Counted from the activation: started over, even when its first stored record (30, the app
        // was away) is past every record of the old activation.
        assertTrue(restarted.settleActivation(30, activation + 30 * minute + 40_000L))
        assertNull(restarted.dataNoOf(start + 12 * minute))
        // A counter that started a little before the activation was acknowledged started over too.
        val early = OttaiDatingJournal.parse(journal().apply { noteActivation(activation) }.serialize())
        assertTrue(early.settleActivation(10, activation + 8 * minute))
        assertNull(early.dataNoOf(start + 12 * minute))
        val counting = OttaiDatingJournal.parse(journal().apply { noteActivation(activation) }.serialize())
        // Counted from the old start: it went on.
        assertTrue(counting.settleActivation(26, start + 26 * minute + 4_000L))
        assertEquals(12, counting.dataNoOf(start + 12 * minute))
        // History of the restarted counter, stored before its first live record, keeps its start.
        val meanwhile = journal().apply { noteActivation(activation); note(15, activation + 15 * minute) }
        assertTrue(meanwhile.settleActivation(30, activation + 30 * minute + 4_000L))
        assertEquals(15, meanwhile.dataNoOf(activation + 15 * minute))
        assertNull(meanwhile.dataNoOf(start + 12 * minute))
        // Activated again during warmup (the second one left the counter going): the restart at the
        // first still shows.
        val twice = journal().apply { assertTrue(noteActivation(activation)); assertFalse(noteActivation(activation + 8 * minute)) }
        assertTrue(twice.settleActivation(10, activation + 10 * minute + 20_000L))
        assertNull(twice.dataNoOf(start + 12 * minute))
        // Even a session as short as warmup allows (its first record stored, then activated again)
        // started long enough before the activation to tell it from a restart.
        val short = OttaiDatingJournal().apply { note(10, start + 10 * minute); assertTrue(noteActivation(start + 11 * minute)) }
        assertTrue(short.settleActivation(12, start + 12 * minute + 4_000L))
        assertEquals(10, short.dataNoOf(start + 10 * minute))
        // Settled once; a later live record changes nothing.
        assertFalse(counting.settleActivation(3, activation + 3 * minute))
        // An older build reads the journal without the activation.
        assertEquals(12, OttaiDatingJournal.parse(journal().apply { noteActivation(activation) }.serialize()
            .split(';').filter { it.split(':').size == 3 }.joinToString(";")).dataNoOf(start + 12 * minute))
    }

    @Test
    fun anchorJitterAndCreepDoNotCrowdOutAnEarlierSession() {
        val journal = OttaiDatingJournal()
        for (n in 0..9) journal.note(n, start + n * minute)
        // Each later record is dated a millisecond later than the start before it.
        for (i in 1..OttaiDatingJournal.MAX_EPOCHS + 50) journal.note(9 + i, start + (9 + i) * minute + i)
        assertEquals(5, journal.dataNoOf(start + 5 * minute))
    }

    @Test
    fun theJournalSurvivesARestart() {
        store(start + 59_000L, 10..14)
        deleted = longArrayOf(start + 59_000L + 12 * minute)
        field(SuperGattCallback::class.java, "stop").setBoolean(manager, true)
        manager.close()
        manager = OttaiBleManager(sensor, 0L)
        manager.restoreFromPersistence(RuntimeEnvironment.getApplication())
        val moved = start + 62_000L
        assertEquals(listOf(10, 11, 13, 14).map { moved + it * minute }, store(moved, 10..14))
    }

    @Test
    fun theStartInUseOutlivesTheOnesEvicted() {
        val journal = OttaiDatingJournal()
        journal.note(10, start + 10 * minute)
        for (i in 1..OttaiDatingJournal.MAX_EPOCHS) {
            journal.note(11, start + 11 * minute + i * 10_000L)
            journal.note(11 + i, start + (11 + i) * minute)
        }
        assertEquals(10, journal.dataNoOf(start + 10 * minute))
        // The first one-row start was evicted, the latest kept.
        assertNull(journal.dataNoOf(start + 11 * minute + 10_000L))
        assertEquals(11, journal.dataNoOf(start + 11 * minute + OttaiDatingJournal.MAX_EPOCHS * 10_000L))
        assertEquals(journal.serialize(), OttaiDatingJournal.parse(journal.serialize()).serialize())
    }

    /** Records [dataNos] read as history with the anchor at [anchorMs], and the rows stored. */
    private fun store(anchorMs: Long, dataNos: IntRange): List<Long> {
        set("streamStartTimeMs", anchorMs)
        submitted.clear()
        // A record refused before the store (warmup) is not stored.
        val history = dataNos.mapNotNull { n -> invoke("emitReading", reading(n), false, 0L, listOf(reading(n)), 0, false) }
        invoke("storeDecodedReadings", history, false)
        return submitted.toList()
    }

    /** Live record [n], on time against [anchorMs]. */
    private fun storeLive(anchorMs: Long, n: Int) {
        set("streamStartTimeMs", anchorMs)
        set("streamStartReliable", true)
        set("lastDataNo", n - 1)
        val arrival = anchorMs + n * minute + 4_000L
        val live = invoke("emitReading", reading(n), true, arrival, listOf(reading(n)), 0, false)!!
        invoke("storeDecodedReadings", listOf(live), true)
    }

    /** Rows stored for [dataNos] in an earlier session that dated them from [anchorMs]. */
    private fun storedEarlier(anchorMs: Long, dataNos: IntRange): List<Long> {
        val journal = get("datingJournal") as OttaiDatingJournal
        return dataNos.map { n -> (anchorMs + n * minute).also { journal.note(n, it) } }
    }

    private fun LongArray.inRange(args: Array<Any?>) = filter { it in (args[1] as Long)..(args[2] as Long) }.toLongArray()

    private fun streaming(anchorMs: Long) {
        set("streamStartTimeMs", anchorMs)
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
