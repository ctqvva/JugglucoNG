package tk.glucodata.drivers.ottai

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.content.Context
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import tk.glucodata.Applic
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.SuperGattCallback

/** Replays the Nov 5 width flip through decryption, persistence and the live poll callback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OttaiRemovalTestApplication::class,
    shadows = [OttaiRemovalNatives::class, OttaiRecordWidthGatt::class])
class OttaiRecordWidthTests {
    private val sensor = "70D07EDCB416"
    private val key = "00".repeat(16)
    private lateinit var manager: OttaiBleManager
    private lateinit var gatt: BluetoothGatt
    private val context: Applic get() = RuntimeEnvironment.getApplication() as Applic
    private val bridgeField = HistoryRepositoryAccess::class.java.getDeclaredField("bridge").apply { isAccessible = true }
    private var oldBridge: Any? = null

    // Exact decrypted page from the supplied trace: [5335,5352), 17 records and 7 pad bytes.
    private val lowCurrentPage = hex(
        "00000000d7140000" +
            "ce0344e0898a13660cc60344e0798b13740cae0344e0698c137e0c870344e0598d13890c" +
            "870344e0498e13920c870344e0398f139b0c6f0344e0299013a30c770344e0199113ac0c" +
            "7f0344e0099213b50c770344e0f99213bd0c770344e0e99313c80c6f0344e0d99413cd0c" +
            "7f0344e0c99513d60c870344e0b99613d50c9f0344e0a99713c50cbe0344e0999813bd0c" +
            "dd0344e0899913b50c" + "00".repeat(7),
    )
    private val liveNotify = hex("000000002458ffff1f3c34e115ba47c50b" + "00".repeat(7))

    @Before
    fun setUp() {
        // A mobile-only test can leave the Room bridge registered. Without one a history batch is
        // taken at once, as on the watch, so the hole ledger does not race a real write.
        oldBridge = bridgeField.get(HistoryRepositoryAccess)
        bridgeField.set(HistoryRepositoryAccess, null)
        Applic.app = context
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().clear().commit()
        OttaiRemovalNatives.reset()
        OttaiRecordWidthGatt.reads = 0
        manager = OttaiBleManager(sensor, 0L)
        // Leave the formula empty: these tests exercise framing without publishing glucose.
        set("materials", OttaiRegistry.DeviceMaterials("", "", "", 0L, "E1.1.4(V1.7.S2530.1)", 0))
        set("sessionKeyHex", key)
        set("phase", OttaiBleManager::class.java.declaredClasses.single { it.simpleName == "Phase" }
            .enumConstants!!.single { it.toString() == "STREAMING" })
        gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }.set(manager, gatt)
    }

    @After
    fun tearDown() {
        bridgeField.set(HistoryRepositoryAccess, oldBridge)
        SuperGattCallback::class.java.getDeclaredField("stop").apply { isAccessible = true }.setBoolean(manager, true)
        manager.close()
    }

    @Test
    fun lowCurrentHistoryDoesNotProveEightByteRecords() {
        assertEquals(168, lowCurrentPage.size)
        assertEquals(0 to 4, OttaiParser.recordSizeEvidence(lowCurrentPage))
        assertNull(OttaiParser.contentRecordSize(lowCurrentPage))
        for (version in listOf("", "E1.1.4(V1.7.S2530.1)")) {
            val records = OttaiParser.frameRecords(lowCurrentPage, version, learned = 9).map(OttaiParser::parseRecord)
            assertEquals(17, records.size)
            assertEquals((5335..5351).toList(), records.map { it.dataNo })
            assertEquals(listOf(974, 966, 942), records.take(3).map { it.rawCurrent })
            assertEquals(989, records.last().rawCurrent)
        }
    }

    @Test
    fun liveReadThenLowCurrentHistoryKeepsTheNextLiveSampleAndPersistedWidth() {
        // A decisive nine-record read repairs an old persisted eight-byte choice.
        set("learnedRecordSize", 8)
        OttaiRegistry.saveRecordSize(context, sensor, 8)
        val read = hex("000000001858ffff" + "1f3c34e115ba47c50b".repeat(9) + "00".repeat(7))
        deliver(read, live = true, source = "read")
        assertEquals(9, get("learnedRecordSize"))
        deliver(lowCurrentPage, live = false, source = "notify")
        assertEquals(9, get("learnedRecordSize"))
        assertEquals(9, OttaiRegistry.loadRecordSize(context, sensor))
        notify(liveNotify)
        val records = OttaiParser.frameRecords(liveNotify, "", get("learnedRecordSize") as Int)
        assertEquals(1, records.size)
        assertEquals(22564, OttaiParser.parseRecord(records.single()).dataNo)
        assertTrue(get("lastLiveNotifyAtMs") as Long > 0L)
    }

    @Test
    fun misframedHistoryRestoresUnknownWidthInMemoryAndPreferences() {
        set("materials", (get("materials") as OttaiRegistry.DeviceMaterials).copy(deviceVersion = "E1.2.3"))
        // No content evidence, but the version seeds nine before the impossible frame is judged.
        val badPage = hex("000000000a000000" + "000000000000001027".repeat(8))
        assertNull(OttaiParser.contentRecordSize(badPage))
        val readings = OttaiParser.frameRecords(badPage, "E1.2.3").map { OttaiParser.toReading(it, "", emptyList(), 0L) }
        assertTrue(OttaiOutputFilter.isMisframedFrame(readings))
        deliver(badPage, live = false, source = "notify")
        assertEquals(0, get("learnedRecordSize"))
        assertEquals(0, OttaiRegistry.loadRecordSize(context, sensor))
    }

    @Test
    fun unreadableNotificationsDoNotSuppressTheFallbackPoll() {
        set("learnedRecordSize", 8)
        set("lastLiveNotifyAtMs", 1L)
        notify(liveNotify) // Wrong width: records.last() is padding, with runtime/current zero.
        assertEquals(1L, get("lastLiveNotifyAtMs"))
        (get("livePollRunnable") as Runnable).run()
        assertEquals(1, OttaiRecordWidthGatt.reads)
    }

    @Test
    fun earlyPaddingAndEmptyOrUndecryptableNotificationsDoNotSuppressPolling() {
        set("learnedRecordSize", 8)
        val early = liveNotify.copyOf().also { it[4] = 60; it[5] = 0 }
        val readings = OttaiParser.frameRecords(early, "", 8).map { OttaiParser.toReading(it, "", emptyList(), 0L) }
        assertTrue(readings.last().valid) // Runtime zero is still within the two-hour sanity skew.
        notify(early)
        notify(ByteArray(8))
        notifyCipher(ByteArray(15))
        assertEquals(0L, get("lastLiveNotifyAtMs"))
        (get("livePollRunnable") as Runnable).run()
        assertEquals(1, OttaiRecordWidthGatt.reads)
    }

    @Test
    fun decodedLowCurrentNotifySuppressesPollingButAReadDoesNot() {
        set("learnedRecordSize", 9)
        val low = hex("000000002458ffffce0344e0898a13660c" + "00".repeat(7))
        deliver(low, live = true, source = "read")
        assertEquals(0L, get("lastLiveNotifyAtMs"))
        notify(low) // The later raw-current output gate must not control notification health.
        assertTrue(get("lastLiveNotifyAtMs") as Long > 0L)
        (get("livePollRunnable") as Runnable).run()
        assertEquals(0, OttaiRecordWidthGatt.reads)
    }

    @Test
    fun historyArrivingWithoutAMethodIsDeferredNotCharged() {
        // The real [5335,5352) page, with no method loaded: every record arrives, none can be
        // judged. The window completes, and its records stay on the ledger with no attempt spent.
        set("learnedRecordSize", 9) // the page's real width; at 8 it is (correctly) misframed
        OttaiBleManager.HistoryWindowProgress(5335, 5352).also { set("historyWindow", it) }
        deliver(lowCurrentPage, live = false, source = "notify")
        assertNull(get("historyWindow"))
        assertEquals(listOf(OttaiBleManager.HistoryHole(5335, 5352, 0)), get("historyHoles"))
    }

    @Test
    fun aFrameIsSettledAgainstTheRequestInFlightWhenItArrived() {
        set("learnedRecordSize", 9)
        set("historyWindow", OttaiBleManager.HistoryWindowProgress(5335, 5352))
        val replacement = OttaiBleManager.HistoryWindowProgress(5335, 5352)
        deliver(lowCurrentPage, live = false, source = "notify") { set("historyWindow", replacement) }
        assertSame(replacement, get("historyWindow"))
        assertEquals(-1, replacement.bestDataNo)
        // An undecodable answer to the old request must not give up the new one either.
        set("historyWindow", OttaiBleManager.HistoryWindowProgress(5335, 5352))
        deliver(ByteArray(8), live = false, source = "notify") { set("historyWindow", replacement) }
        assertSame(replacement, get("historyWindow"))
    }

    @Test
    fun aColdSlotOfALiveReadAtAGuessedWidthIsNotPublished() {
        // 2026-09-26 shape: 8-byte records, a learned width of 9, a low-current stretch. Read at
        // 9, the last slot takes the next record's current (900) for its temperature: 9.00 C.
        val front = 4320
        val page = eightBytePage(front, 7, raw = 900, centi = 3100)
        assertNull(OttaiParser.contentRecordSize(page))
        val slot = OttaiParser.parseRecord(OttaiParser.frameRecords(page, "", learned = 9).last())
        assertEquals(9.0, slot.temperatureC, 0.001)
        assertTrue(slot.rawCurrent >= OttaiOutputFilter.MIN_RAW_CURRENT)
        set("learnedRecordSize", 9)
        useFormula(sensorMinutes = front + 6)
        deliver(page, live = true, source = "read")
        assertEquals(-1, get("lastDataNo"))
    }

    @Test
    fun aColdReadingIsKeptFromANotifyAndFromAFrameCutAtItsWidth() {
        val front = 4320
        useFormula(sensorMinutes = front + 12)
        // One record: nothing to misframe.
        deliver(eightBytePage(front, 1, raw = 12_000, centi = 900), live = true, source = "notify")
        assertEquals(front, get("lastDataNo"))
        // A polled read of 9-byte records.
        deliver(nineBytePage(front + 1, 9, raw = 12_000, centi = 900), live = true, source = "read")
        assertEquals(front + 9, get("lastDataNo"))
        // The two-record answer to a hole retry after a short gap proves no width by its content.
        val pair = nineBytePage(front + 10, 2, raw = 12_000, centi = 900)
        assertNull(OttaiParser.contentRecordSize(pair))
        set("historyWindow", OttaiBleManager.HistoryWindowProgress(front + 10, front + 12))
        deliver(pair, live = false, source = "notify")
        assertEquals(front + 11, get("lastDataNo"))
        assertNull(get("historyWindow"))
        // Only the live gap the polled read left is still on the ledger.
        assertEquals(listOf(OttaiBleManager.HistoryHole(front + 1, front + 9, 0)), get("historyHoles"))
    }

    @Test
    fun aHistoryFrameCutAtALearnedWrongWidthIsLeftForARetry() {
        val front = 4320
        useFormula(sensorMinutes = front + 12)
        set("learnedRecordSize", 9)
        set("historyWindow", OttaiBleManager.HistoryWindowProgress(front, front + 6))
        deliver(eightBytePage(front, 7, raw = 900, centi = 3100), live = false, source = "notify")
        assertEquals(-1, get("lastDataNo"))
        assertNull(get("historyWindow"))
        // Neither its cold slots nor the ones it rejects are settled: the window stays a hole.
        assertEquals(listOf(OttaiBleManager.HistoryHole(front, front + 6, 1)), get("historyHoles"))
    }

    @Test
    fun aNotifyRefusedForItsWidthDoesNotHoldThePollDown() {
        // Read at a learned 9, the last slot of this 8-byte page decodes a valid 9.00 C record.
        val front = 4320
        set("learnedRecordSize", 9)
        useFormula(sensorMinutes = front + 6)
        notify(eightBytePage(front, 7, raw = 900, centi = 3100))
        assertEquals(-1, get("lastDataNo"))
        assertEquals(0L, get("lastLiveNotifyAtMs"))
        (get("livePollRunnable") as Runnable).run()
        assertEquals(1, OttaiRecordWidthGatt.reads)
    }

    @Test
    fun aColdFrameCutAtItsWidthKeepsItsReadingsBesideLowCurrentRecords() {
        // Half the records fail the vendor gate on current; the frame still holds together.
        val front = 4320
        useFormula(sensorMinutes = front + 6)
        set("historyWindow", OttaiBleManager.HistoryWindowProgress(front, front + 4))
        deliver(nineBytePage(front, listOf(950, 12_000, 950, 12_500), centi = 900), live = false, source = "notify")
        assertEquals(front + 3, get("lastDataNo"))
        assertNull(get("historyWindow"))
        assertEquals(emptyList<Any>(), get("historyHoles"))
    }

    @Test
    fun olderHistoryCannotEvictEvidenceForAColdLiveNotify() {
        val front = 4320
        set("learnedRecordSize", 9)
        useFormula(sensorMinutes = front + 12)
        deliver(nineBytePage(front, 9, raw = 12_000, centi = 900), live = true, source = "read")
        repeat(4) { page ->
            val start = front - 200 + page * 18
            set("historyWindow", OttaiBleManager.HistoryWindowProgress(start, start + 18))
            deliver(nineBytePage(start, 18, raw = 12_000, centi = 3100), live = false, source = "notify")
        }
        notify(nineByteNotify(front + 9, raw = 12_000, centi = 905))
        assertEquals(front + 9, get("lastDataNo"))
        assertTrue(get("lastLiveNotifyAtMs") as Long > 0L)
    }

    @Test
    fun aSingleColdRecordIsBelievedOnlyWhenItContinuesAFramedOne() {
        val front = 4320
        set("learnedRecordSize", 9)
        useFormula(sensorMinutes = front + 12)
        // One 9-byte record and its padding: nothing in the frame shows its width.
        notify(nineByteNotify(front + 9, raw = 12_000, centi = 900))
        assertEquals(-1, get("lastDataNo"))
        assertEquals(0L, get("lastLiveNotifyAtMs"))
        // The polled read that shows it.
        deliver(nineBytePage(front, 9, raw = 12_000, centi = 900), live = true, source = "read")
        assertEquals(front + 8, get("lastDataNo"))
        notify(nineByteNotify(front + 9, raw = 12_000, centi = 905))
        assertEquals(front + 9, get("lastDataNo"))
        assertTrue(get("lastLiveNotifyAtMs") as Long > 0L)
        // A record that jumps away from it is not, nor one too far from any framed record.
        notify(nineByteNotify(front + 10, raw = 12_000, centi = 1_400))
        notify(nineByteNotify(front + 20, raw = 12_000, centi = 905))
        assertEquals(front + 9, get("lastDataNo"))
        // Exactly 3 C below the only framed record in reach is still a continuation (9.05 - 6.05
        // is more than 3.0 in doubles).
        notify(nineByteNotify(front + 14, raw = 12_000, centi = 605))
        assertEquals(front + 14, get("lastDataNo"))
    }

    @Test
    fun aShortFrameOfNineByteRecordsAtALearnedEightIsLeftForARetry() {
        // Too few valid records to prove its own width, so it is cut at the learned 8; the second
        // slot fails the runtime sanity check for being cut wrong, which settles nothing.
        val front = 4320
        set("learnedRecordSize", 8)
        useFormula(sensorMinutes = front + 6)
        val page = nineBytePage(front, 2, raw = 900, centi = 900)
        assertNull(OttaiParser.contentRecordSize(page))
        assertFalse(OttaiParser.frameRecords(page, "", learned = 8).map(OttaiParser::parseRecord)
            .map { OttaiParser.isRecordSane(it) }.all { it })
        set("historyWindow", OttaiBleManager.HistoryWindowProgress(front, front + 2))
        deliver(page, live = false, source = "notify")
        assertEquals(listOf(OttaiBleManager.HistoryHole(front, front + 2, 1)), get("historyHoles"))
    }

    @Test
    fun paddingAfterTheLastRecordDoesNotMakeAColdFrameDoubtful() {
        val front = 4320
        useFormula(sensorMinutes = front + 6)
        deliver(eightBytePage(front, 3, raw = 12_000, centi = 900) + ByteArray(8), live = false, source = "notify")
        assertEquals(front + 2, get("lastDataNo"))
    }

    @Test
    fun aFrameThatWinsTheWrongWidthWithThreeInFourValidIsStillDoubtful() {
        val front = 3295
        useFormula(sensorMinutes = front + 12)
        // Read at 9, this low-current page of 8-byte records gives one hot slot and three cold
        // ones that pass the vendor gate, enough for its content to claim width 9.
        val page = eightBytePage(front, 5, raw = 900, centi = 3100)
        assertEquals(9, OttaiParser.contentRecordSize(page))
        // Four slots at width 9.
        set("historyWindow", OttaiBleManager.HistoryWindowProgress(front, front + 4))
        deliver(page, live = false, source = "notify")
        assertEquals(-1, get("lastDataNo"))
        assertNull(get("historyWindow"))
        assertEquals(listOf(OttaiBleManager.HistoryHole(front, front + 4, 1)), get("historyHoles"))
    }

    @Test
    fun aFrameCutAtTheWrongWidthThatPassesTheVendorGateIsStillDoubtful() {
        // The owner's case: read at 9, five of six slots pass the vendor gate (more than three in
        // four), and the slot at 1136 reads 12.9 C, a cold record the old count let through.
        val front = 1132
        useFormula(sensorMinutes = front + 12)
        val page = eightBytePage(front, listOf(900, 900, 900, 900, 1030, 0x0405, 900), centi = 3100)
        assertEquals(9, OttaiParser.contentRecordSize(page))
        set("historyWindow", OttaiBleManager.HistoryWindowProgress(front, front + 6))
        deliver(page, live = false, source = "notify")
        // Its cold slots (1133 at 2.9 C, 1136 at 12.9 C, 1137 at 9.0 C) are neither stored nor
        // settled. (A warm slot that passes the gate, 1134 here, is stored as before this check.)
        @Suppress("UNCHECKED_CAST")
        val held = (get("historyHoles") as List<OttaiBleManager.HistoryHole>).flatMap { it.start until it.endExclusive }
        assertTrue(held.containsAll(listOf(front + 1, front + 4, front + 5)))
    }

    @Test
    fun aHistoryAnswerOfPaddingOnlyIsSettledAtOnce() {
        // Nothing in it can be cut wrong, so it is judged as before: no record, nothing to retry.
        val front = 4320
        set("learnedRecordSize", 8)
        useFormula(sensorMinutes = front + 6)
        set("historyWindow", OttaiBleManager.HistoryWindowProgress(front, front + 2))
        deliver(header(front) + ByteArray(16), live = false, source = "notify")
        assertEquals(-1, get("lastDataNo"))
        assertEquals(emptyList<Any>(), get("historyHoles"))
    }

    @Test
    fun aFastColdDropInALongFrameIsStored() {
        // Into cold water: 4 C a minute, below the 15 C the width doubt guards.
        val front = 4320
        set("learnedRecordSize", 9)
        useFormula(sensorMinutes = front + 6)
        deliver(nineBytePage(front, List(5) { 12_000 }, listOf(1700, 1300, 900, 900, 900)), live = false, source = "notify")
        assertEquals(front + 4, get("lastDataNo"))
    }

    private fun useFormula(sensorMinutes: Int) = set("materials", OttaiRegistry.DeviceMaterials("",
        OttaiMethodDefaults.STANDARD_14_COEFF_METHOD,
        "0.1,0.5,18.5,0.0000,-0.0017,0.5010,0.1098,0.015,0.95,0.8,1.1,0.05,172800,1",
        System.currentTimeMillis() - sensorMinutes * 60_000L, "E1.1.4(V1.7.S2530.1)", 0))

    private fun header(front: Int) = byteArrayOf(0, 0, 0, 0, (front and 0xFF).toByte(), (front shr 8).toByte(), 0, 0)
    private fun le(value: Int) = byteArrayOf((value and 0xFF).toByte(), (value shr 8).toByte())

    /** 8-byte records: voltage, runtime (3 bytes), current, temperature (centi-C). */
    private fun eightBytePage(front: Int, count: Int, raw: Int, centi: Int) = eightBytePage(front, List(count) { raw }, centi)
    private fun eightBytePage(front: Int, raws: List<Int>, centi: Int) = java.io.ByteArrayOutputStream().apply {
        write(header(front))
        raws.forEachIndexed { i, raw ->
            val runtime = (front + i) * 60 + 13
            write(byteArrayOf(0x1E, (runtime shr 16).toByte(), runtime.toByte(), (runtime shr 8).toByte()))
            write(le(raw)); write(le(centi))
        }
    }.toByteArray()

    /** 9-byte records as in the low-current fixture: current, four bytes, voltage, temperature. */
    private fun nineBytePage(front: Int, count: Int, raw: Int, centi: Int) = nineBytePage(front, List(count) { raw }, centi)
    private fun nineBytePage(front: Int, raws: List<Int>, centi: Int) = nineBytePage(front, raws, List(raws.size) { centi })
    private fun nineBytePage(front: Int, raws: List<Int>, centis: List<Int>) = java.io.ByteArrayOutputStream().apply {
        write(header(front))
        raws.forEachIndexed { i, raw ->
            write(le(raw)); write(byteArrayOf(0x44, 0xE0.toByte(), 0x89.toByte(), 0x8A.toByte(), 0x13)); write(le(centis[i]))
        }
    }.toByteArray()

    /** A live notify of a 9-byte sensor: one record and seven bytes of padding. */
    private fun nineByteNotify(dataNo: Int, raw: Int, centi: Int) = nineBytePage(dataNo, 1, raw, centi) + ByteArray(7)

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun deliver(payload: ByteArray, live: Boolean, source: String, beforeHandler: () -> Unit = {}) {
        // A history frame is stored and settled on the driver's handler, held here until it is due.
        val looper = org.robolectric.Shadows.shadowOf((get("handler") as android.os.Handler).looper)
        looper.pause()
        OttaiBleManager::class.java.getDeclaredMethod("handleGlucosePayload", ByteArray::class.java,
            Boolean::class.javaPrimitiveType, String::class.java).apply { isAccessible = true }
            .invoke(manager, OttaiCrypto.encryptPayload(payload, key)!!, live, source)
        beforeHandler()
        looper.idle()
        looper.unPause()
    }
    private fun notify(payload: ByteArray) = notifyCipher(OttaiCrypto.encryptPayload(payload, key)!!)
    private fun notifyCipher(cipher: ByteArray) {
        val characteristic = BluetoothGattCharacteristic(OttaiConstants.CHAR_GLUCOSE_LIVE,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).apply { value = cipher }
        manager.onCharacteristicChanged(gatt, characteristic)
    }
    private fun set(name: String, value: Any) = OttaiBleManager::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(manager, value)
    private fun get(name: String): Any? = OttaiBleManager::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(manager)
}

@Implements(value = BluetoothGatt::class, callThroughByDefault = false)
class OttaiRecordWidthGatt {
    @Implementation
    fun getService(uuid: UUID): BluetoothGattService? = if (uuid == OttaiConstants.SERVICE_CGM) {
        BluetoothGattService(uuid, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
            addCharacteristic(BluetoothGattCharacteristic(OttaiConstants.CHAR_GLUCOSE_LIVE,
                BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ))
        }
    } else null

    @Implementation
    fun readCharacteristic(characteristic: BluetoothGattCharacteristic): Boolean {
        reads++
        return true
    }

    companion object { var reads = 0 }
}
