package tk.glucodata

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSystem
import tk.glucodata.data.DeletedHistoryReading
import tk.glucodata.data.HistoryDatabase
import tk.glucodata.data.HistoryRepository
import tk.glucodata.data.MobileHistoryRepositoryBridge

/** Exercise decode -> real Room write -> exchange resolver -> public intent, not just a dispatch mock. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = WearSyncedExchangeTests.TestApplication::class,
    shadows = [WearSyncedExchangeTests.NativeInputs::class, WearSyncedExchangeTests.CompanionOn::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class WearSyncedExchangeTests {
    class TestApplication : Applic() {
        override fun onCreate() {}
    }

    @Implements(value = GoogleServices::class, callThroughByDefault = true)
    class CompanionOn {
        companion object {
            @JvmStatic @Implementation fun isPlayServicesAvailable(context: Context?): Boolean = true
        }
    }

    @Implements(value = Natives::class, callThroughByDefault = false)
    class NativeInputs {
        companion object {
            var primary: String? = null
            var sensors = emptyArray<String>()
            var nativeHeadSec = 0L // Simulate an unchanged phone cache even after a watch import.
            var nativeHistory: LongArray? = null
            @JvmStatic @Implementation fun getGlucoseHistoryForSensor(serial: String, fromSec: Long): LongArray? =
                nativeHistory?.toList()?.chunked(3)?.filter { it.first() > fromSec }?.flatten()?.toLongArray()
            val imports = mutableListOf<String>()
            val wakes = mutableListOf<Long>()
            @JvmStatic @Implementation fun getSoundType() = 0
            @JvmStatic @Implementation fun lastsensorname(): String? = primary
            @JvmStatic @Implementation fun activeSensors(): Array<String> = sensors
            @JvmStatic @Implementation fun lastglucoseForSensor(serial: String): strGlucose? =
                nativeHeadSec.takeIf { it > 0L }?.let { strGlucose(it, "88", serial, 0f, 0, 0) }
            @JvmStatic @Implementation fun getJugglucobroadcast() = true
            @JvmStatic @Implementation fun glucodataRecepters() = arrayOf("test.exchange.receiver")
            @JvmStatic @Implementation fun getuseuploader() = true
            @JvmStatic @Implementation fun wakeNightscoutForLiveReading(source: String, timestamp: Long): Boolean {
                wakes += timestamp
                return true
            }
            @JvmStatic @Implementation fun importWearGlucoseStreamBatchWithRawTemp(
                times: LongArray, glucose: FloatArray, raws: FloatArray, temps: FloatArray, serial: String,
                localOwner: Boolean, sourceOrigin: Long, repairOnly: Boolean,
            ): Int { imports += serial; return times.size }
        }
    }

    private val a = "TESTPRIMARY"
    private val b = "TESTSECONDARY"
    private val app get() = RuntimeEnvironment.getApplication() as TestApplication
    private val dao get() = HistoryDatabase.getInstance(app).historyDao()
    private val bridgeField = HistoryRepositoryAccess::class.java.getDeclaredField("bridge").apply { isAccessible = true }
    private var oldBridge: Any? = null
    private var oldApp: Applic? = null
    private var oldFormat: String? = null
    private var oldUnit = 0
    private val numdata = mutableListOf<Pair<String, Long>>()
    private var now = 0L

    @Before fun setup() {
        oldApp = Applic.app; oldFormat = Notify.pureglucoseformat; oldUnit = Applic.unit
        oldBridge = bridgeField.get(null)
        Applic.app = app
        Applic.unit = 0
        Notify.pureglucoseformat = "%.1f"
        HistoryRepositoryAccess.register(MobileHistoryRepositoryBridge)
        NativeInputs.primary = a; NativeInputs.sensors = arrayOf(a, b)
        NativeInputs.nativeHeadSec = 0L; NativeInputs.nativeHistory = null; NativeInputs.imports.clear(); NativeInputs.wakes.clear()
        now = System.currentTimeMillis() / 60_000L * 60L
        ManagedCurrentSensor.invalidate(); SensorIdentity.invalidateCaches()
        app.packageManager.setComponentEnabledSetting(ComponentName(app, "tk.glucodata.MessageReceiver"),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        runBlocking(Dispatchers.IO) { dao.deleteAllReadings(); dao.deleteAllDeletedReadings() }
        app.numdata = object : NumberDataHub by NumberDataAccess.get() {
            override fun sendglucose(ident: String, tim: Long, glu: Float, rate: Float, off: Int) {
                // Capture only when the exact row is really present at dispatch time.
                val durable = runBlocking(Dispatchers.IO) { dao.getSensorReadingsAtTimestamps(roomId(ident), listOf(tim * 1000L)) }
                if (durable.size == 1) numdata += ident to tim
            }
        }
        JugglucoSend.setreceivers()
    }

    @After fun reset() {
        flush()
        bridgeField.set(null, oldBridge)
        NativeInputs.primary = null; NativeInputs.sensors = emptyArray(); NativeInputs.nativeHeadSec = 0L
        ManagedCurrentSensor.invalidate(); SensorIdentity.invalidateCaches()
        Notify.pureglucoseformat = oldFormat; Applic.unit = oldUnit; Applic.app = oldApp
    }

    private fun flush() = runBlocking { HistoryRepository.batchWriter.flushPending() }
    private fun roomId(id: String) = SensorIdentity.resolveRoomStorageSensorId(id) ?: id
    private fun stored(id: String) = runBlocking(Dispatchers.IO) { dao.getReadingsSinceForSensor(roomId(id), 0) }
    private fun events() = shadowOf(app).broadcastIntents.filter { it.action == JugglucoSend.ACTION }
        .map { Triple(it.getStringExtra("glucodata.Minute.SerialNumber"), it.getLongExtra("glucodata.Minute.Time", 0L) / 1000L,
            it.getIntExtra("glucodata.Minute.mgdl", 0)) }

    private fun receive(id: String, vararg points: Pair<Long, Int>, marker: Boolean = true,
                        final: Boolean = true, local: Boolean = false) {
        val triples = points.flatMap { (t, value10) -> listOf(t, value10.toLong(), 850L) }.toLongArray()
        val chunk = WearSync2.encodeChunk(id, triples, 0, points.size, final, 0L,
            false, false, null, null, watchLiveEnd = marker)
        if (!final && marker) chunk[1] = (chunk[1].toInt() or 16).toByte() // malformed partial marker
        WearSync2.handleChunkNow(chunk, readsLocallyOverride = local)
    }

    @Test fun secondaryWatchTailStoresBothLanesButOnlySelectedPrimaryReachesExchange() {
        NativeInputs.nativeHeadSec = now - 5 * 60 // old local current must not replace the committed event
        receive(b, now - 240L to 1010)
        receive(a, now - 180L to 1230)
        assertEquals(listOf(Triple(a, now - 180L, 123)), events())
        NativeInputs.primary = b
        SensorIdentity.invalidateCaches()
        receive(a, now - 120L to 1470)
        Applic.unit = 1 // mg/dL -> mmol/L -> public mg/dL payload still denotes the same measurement.
        receive(b, now - 60L to 1260)
        assertEquals(listOf(Triple(a, now - 180L, 123), Triple(b, now - 60L, 126)), events())
        assertEquals(listOf(a to now - 180L, b to now - 60L), numdata)
        assertEquals(listOf(123f, 147f), stored(a).map { it.value })
        assertEquals(listOf(101f, 126f), stored(b).map { it.value })
        assertEquals(listOf(b, a, a, b), NativeInputs.imports)
        assertEquals(4, NativeInputs.wakes.size)
    }

    @Test fun legacyPartialStaleFutureAndOwnEchoAreNotLiveEvenForTheSelectedPrimary() {
        receive(a, now - 720L to 1110) // delayed, still annotated
        receive(a, now - 240L to 1120, marker = false) // old peer or ordinary backfill
        receive(a, now - 180L to 1130, final = false)  // malformed wire partial claiming live
        NativeInputs.nativeHeadSec = now - 120L
        receive(a, now - 120L to 1140) // own native sample preceding its Room write
        receive(a, now - 60L to 1150, local = true)
        receive(a, now + 900L to 1160)
        flush()
        assertTrue(events().isEmpty()); assertTrue(numdata.isEmpty())
        assertEquals(listOf(111f, 112f, 113f, 114f, 116f), stored(a).map { it.value })
        assertEquals(5, NativeInputs.wakes.size)
    }

    @Test fun exactCommittedEndWinsOnceAndAStoredHistoryRowDoesNotBecomeLiveOnReplay() {
        val t = now - 60L
        receive(a, t to 1270)
        receive(a, t to 1270)
        receive(a, t - 60 to 1130) // fresh by wall clock, but older than the committed lane head
        receive(a, now to 1280, marker = false)
        flush()
        receive(a, now to 1280) // same persisted row; no in-memory-only publication watermark
        assertEquals(listOf(Triple(a, t, 127)), events())
        assertEquals(listOf(a to t), numdata)
        assertEquals(listOf(113f, 127f, 128f), stored(a).map { it.value })
        assertEquals(null, WearSync2.watchReadingArrivalMs(a, now * 1000L))
    }

    @Test fun futureHistoryCannotSuppressFreshReadingsAfterClockCorrection() {
        val future = now + 900L
        receive(a, future to 1100, marker = false)
        flush() // The future row survives restart; do not delete or publish it.
        receive(a, now - 120L to 1120)
        receive(a, now - 120L to 1120) // The real in-time committed frontier still rejects replay.

        // A subsequent future history submission may still be in the writer queue instead.
        receive(a, future + 60L to 1140, marker = false)
        receive(a, now - 60L to 1150)
        flush()
        assertEquals(listOf(Triple(a, now - 120L, 112), Triple(a, now - 60L, 115)), events())
        assertEquals(listOf(a to now - 120L, a to now - 60L), numdata)
        assertEquals(listOf(112f, 115f, 110f, 114f), stored(a).map { it.value })
    }

    @Test fun futureNativeHeadDoesNotHideAnOwnEchoOrBlockTheNextFreshReading() {
        val future = now + 900L
        NativeInputs.nativeHeadSec = future
        receive(a, now - 180L to 1110) // Native reported a tip but its rows are unavailable: history only.
        NativeInputs.nativeHistory = longArrayOf(now - 120L, 1120, 850, future, 1100, 850)
        receive(a, now - 120L to 1120) // Actual same-second native row, despite the future tip.
        receive(a, now - 60L to 1150)  // First genuinely newer row in the current timeline.
        flush()
        assertEquals(listOf(Triple(a, now - 60L, 115)), events())
        assertEquals(listOf(a to now - 60L), numdata)
    }

    // Put the phone five seconds before the next minute. A watch only a few
    // seconds ahead can then have an accepted reading in the *next* Room bucket.
    private fun setClockNearMinuteBoundary() {
        val wallMs = now * 1000L + 55_000L
        SystemClock.setCurrentTimeMillis(wallMs)
        assertEquals(wallMs, ShadowSystem.currentTimeMillis())
    }

    @Config(instrumentedPackages = ["tk.glucodata.WearSync2", "tk.glucodata.data.HistoryRepository"])
    @Test fun watchAheadBySecondsPublishesOnlyFreshCommittedPrimaryEnds() {
        setClockNearMinuteBoundary()
        receive(a, now + 60L to 1230) // Watch leads by 5s, at the next minute.
        receive(a, now + 60L to 1230) // Duplicate even though the timestamp remains ahead.
        receive(b, now + 70L to 1260) // 15s ahead: boundary accepted; secondary transport only.
        assertEquals(listOf(Triple(a, now + 60L, 123)), events())
        assertEquals(listOf(a to now + 60L), numdata)
        assertEquals(listOf((now + 60L) * 1000L), stored(a).map { it.timestamp })
        assertEquals(listOf((now + 70L) * 1000L), stored(b).map { it.timestamp })
        assertNotNull(WearSync2.watchReadingArrivalMs(a, (now + 60L) * 1000L))
        assertNotNull(WearSync2.watchReadingArrivalMs(b, (now + 70L) * 1000L))
    }

    @Config(instrumentedPackages = ["tk.glucodata.WearSync2", "tk.glucodata.data.HistoryRepository"])
    @Test fun beyondSkewBoundRemainsHistoryOnly() {
        setClockNearMinuteBoundary()
        receive(a, now + 71L to 1230) // 16s ahead, beyond the +15s bound.
        flush()
        assertTrue(events().isEmpty()); assertTrue(numdata.isEmpty())
        assertEquals(listOf((now + 71L) * 1000L), stored(a).map { it.timestamp })
        assertNull(WearSync2.watchReadingArrivalMs(a, (now + 71L) * 1000L))
    }

    @Config(instrumentedPackages = ["tk.glucodata.WearSync2", "tk.glucodata.data.HistoryRepository"])
    @Test fun toleratedAheadNativeTipIsNotIgnoredAsFutureHistory() {
        setClockNearMinuteBoundary()
        NativeInputs.nativeHeadSec = now + 65L
        NativeInputs.nativeHistory = longArrayOf(now + 65L, 1230, 850)
        receive(a, now + 54L to 1120) // Earlier than the accepted future-skewed tip.
        flush()
        assertTrue(events().isEmpty()); assertTrue(numdata.isEmpty())
        assertEquals(listOf((now + 54L) * 1000L), stored(a).map { it.timestamp })
    }

    @Config(instrumentedPackages = ["tk.glucodata.WearSync2", "tk.glucodata.data.HistoryRepository"])
    @Test fun aMateriallyFutureNativeTipDoesNotHideAToleratedAheadIntermediateRow() {
        setClockNearMinuteBoundary()
        NativeInputs.nativeHeadSec = now + 900L
        NativeInputs.nativeHistory = longArrayOf(now + 65L, 1230, 850, now + 900L, 1400, 850)
        receive(a, now + 54L to 1120)
        flush()
        assertTrue(events().isEmpty()); assertTrue(numdata.isEmpty())
    }

    @Config(instrumentedPackages = ["tk.glucodata.WearSync2", "tk.glucodata.data.HistoryRepository"])
    @Test fun toleratedAheadRoomTipBlocksAnOlderEndAcrossMinuteBoundary() {
        setClockNearMinuteBoundary()
        receive(a, now + 65L to 1230, marker = false)
        flush() // The newer, in-tolerance history point has already reached Room.
        receive(a, now + 54L to 1120)
        assertTrue(events().isEmpty()); assertTrue(numdata.isEmpty())
        assertEquals(listOf(112f, 123f), stored(a).map { it.value })
    }

    @Config(instrumentedPackages = ["tk.glucodata.WearSync2", "tk.glucodata.data.HistoryRepository"])
    @Test fun toleratedAheadQueuedTipBlocksAnOlderEndAcrossMinuteBoundary() {
        setClockNearMinuteBoundary()
        receive(a, now + 65L to 1230, marker = false)
        receive(a, now + 54L to 1120) // Newer history may still be queued.
        flush()
        assertTrue(events().isEmpty()); assertTrue(numdata.isEmpty())
        assertEquals(listOf(112f, 123f), stored(a).map { it.value })
    }

    @Test fun newerQueuedHistoryDoesNotLetAnOlderAnnotatedEventOvertakeIt() {
        // Libre 2 can be Room-only on the phone: the native slot cannot enforce ordering.
        receive(a, now to 1200, marker = false)
        receive(a, now - 60L to 1120)
        flush()
        assertTrue(events().isEmpty()); assertTrue(numdata.isEmpty())
        assertEquals(listOf(112f, 120f), stored(a).map { it.value })
    }

    @Test fun anotherSavedRowDoesNotProveTheDroppedFinalRow() {
        runBlocking(Dispatchers.IO) {
            dao.insertDeletedReadings(listOf(DeletedHistoryReading(now * 1000L, a, System.currentTimeMillis())))
        }
        receive(a, now - 180L to 1140, now to 1210) // older saved, exact end tombstoned
        receive(a, now - 120L to 1150, now - 120L to 0) // rejected end shares preceding timestamp
        flush()
        assertTrue(events().isEmpty()); assertTrue(numdata.isEmpty())
        assertEquals(listOf(114f, 115f), stored(a).map { it.value })
        assertEquals(2, NativeInputs.wakes.size)
    }

    @Test fun rolledBackWriteRetriesAsHistoryWithoutPublishing() {
        val db = HistoryDatabase.getInstance(app).openHelper.writableDatabase
        db.execSQL("CREATE TRIGGER reject_watch_end BEFORE INSERT ON history_readings " +
            "WHEN NEW.timestamp = ${now * 1000L} BEGIN SELECT RAISE(ABORT, 'forced write failure'); END")
        try {
            receive(a, now - 60L to 1300, now to 1320)
            assertTrue(stored(a).isEmpty()) // Room actually rolled the whole transaction back.
            assertTrue(events().isEmpty()); assertTrue(numdata.isEmpty())
        } finally {
            db.execSQL("DROP TRIGGER reject_watch_end")
        }
        flush()
        assertTrue(events().isEmpty()); assertTrue(numdata.isEmpty())
        assertEquals(listOf(130f, 132f), stored(a).map { it.value })
    }
}
