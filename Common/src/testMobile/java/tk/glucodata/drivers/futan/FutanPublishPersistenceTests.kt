package tk.glucodata.drivers.futan

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tk.glucodata.drivers.ManagedSensorUiFamily

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FutanPublishPersistenceTests {

    private val serial = "CB123412750817"

    private fun context(): Context {
        val context = ApplicationProvider.getApplicationContext<Context>()
        FutanPersistence.clear(context)
        FutanPersistence.setSerialNumber(context, serial)
        return context
    }

    private fun sink(
        context: Context,
        publishedLive: MutableList<Long>? = null,
    ) = FutanAppSink(
        context = context,
        serial = serial,
        family = ManagedSensorUiFamily.FUTAN,
        publishLive = { _, timestampMs, _ -> publishedLive?.add(timestampMs) },
    )

    @Test
    fun missingSnapshotForcesFullHistoryReplay() {
        val context = context()
        FutanPersistence.setLastIndex(context, 600)

        sink(context)

        assertEquals(-1, FutanPersistence.getLastIndex(context))
    }

    @Test
    fun corruptSnapshotForcesFullHistoryReplay() {
        val context = context()
        FutanPersistence.setLastIndex(context, 600)
        FutanPersistence.saveAlgorithmState(
            context,
            "CB123400050010",
            FutanAlgorithmStateCodec.SavedState(600, FutanAlgorithm().snapshot()),
        )

        sink(context)

        assertEquals(-1, FutanPersistence.getLastIndex(context))
    }

    @Test
    fun validSnapshotKeepsTheCursor() {
        val context = context()
        FutanPersistence.setLastIndex(context, 24)
        FutanPersistence.saveAlgorithmState(
            context,
            serial,
            FutanAlgorithmStateCodec.SavedState(24, FutanAlgorithm().snapshot()),
        )

        sink(context)

        assertEquals(24, FutanPersistence.getLastIndex(context))
    }

    @Test
    fun cursorAheadOfCommittedStateIsPulledBack() {
        val context = context()
        FutanPersistence.setLastIndex(context, 600)
        FutanPersistence.saveAlgorithmState(
            context,
            serial,
            FutanAlgorithmStateCodec.SavedState(24, FutanAlgorithm().snapshot()),
        )

        sink(context)

        assertEquals(24, FutanPersistence.getLastIndex(context))
    }

    @Test
    fun pendingReadingIsConsumedOnRestart() {
        val context = context()
        FutanPersistence.setLastIndex(context, 24)
        FutanPersistence.saveAlgorithmState(
            context,
            serial,
            FutanAlgorithmStateCodec.SavedState(24, FutanAlgorithm().snapshot()),
        )
        FutanPersistence.savePendingReading(
            context,
            FutanPersistence.PendingReading(serial, 24, 1_700_000_000_000L, 100f),
        )

        sink(context)

        assertNull(FutanPersistence.loadPendingReading(context))
    }

    private fun loadCapturedRecords(): List<FutanRawRecord> {
        val stream = javaClass.getResourceAsStream("/futan/captured-replay-506.json")
            ?: throw AssertionError("captured-replay-506.json missing")
        val arr = JSONObject(stream.bufferedReader().use { it.readText() }).getJSONArray("records")
        val baseMs = 1_700_000_000_000L
        return List(arr.length()) { i ->
            val obj = arr.getJSONObject(i)
            val order = obj.getInt("order")
            val adcJson = obj.getJSONArray("adc")
            FutanRawRecord(
                record = FutanProtocol.FutanRecord(
                    order = order,
                    state = obj.getInt("state"),
                    battery = 100,
                    temperatureC = obj.getDouble("temp").toFloat(),
                    adc = FloatArray(adcJson.length()) { adcJson.getDouble(it).toFloat() },
                    timestampMs = baseMs + order * 300_000L,
                ),
                isHistory = obj.getBoolean("isHistory"),
            )
        }
    }

    @Test
    fun warmupProcessedSeparatelyFromPersistedAndSurvivesProcessRestart() {
        val context = context()
        FutanPersistence.setCalibration(context, 0.681f, 0.468f)
        val records = loadCapturedRecords().filter { it.isHistory }

        val firstSink = sink(context)
        for (order in 0..11) {
            assertFalse("warm-up order $order must not publish as live reading", firstSink.onRecord(records[order]))
        }
        assertEquals(11, firstSink.processedOrder())
        assertEquals(-1, firstSink.persistedOrder())
        assertEquals(11, FutanPersistence.getProcessedOrder(context))
        assertEquals(-1, FutanPersistence.getPersistedOrder(context))

        // Simulate process restart with a brand-new FutanAppSink instance
        val restarted = sink(context)
        assertEquals(11, restarted.processedOrder())
        assertEquals(-1, restarted.persistedOrder())

        for (order in 12..49) {
            restarted.onRecord(records[order])
        }
        assertEquals(49, restarted.processedOrder())
        assertEquals(49, restarted.persistedOrder())
        assertEquals(49, FutanPersistence.getProcessedOrder(context))
        assertEquals(49, FutanPersistence.getPersistedOrder(context))

        // Compare saved state against uninterrupted 0..49 algorithm replay
        val reference = FutanAlgorithm()
        for (order in 0..49) {
            FutanPublish.map(records[order], 0.681f, 0.468f, 1.1f, reference)
        }
        val saved = FutanPersistence.loadAlgorithmState(context, serial)!!
        assertEquals(49, saved.lastOrder)
        assertEquals(reference.snapshot().kalmanX, saved.snapshot.kalmanX, 0f)
        assertEquals(reference.snapshot().kalmanP, saved.snapshot.kalmanP, 0f)
    }

    @Test
    fun processRestartAndGapRecoveryDrainBufferedLiveWithoutSkippingGap() {
        val context = context()
        FutanPersistence.setCalibration(context, 0.681f, 0.468f)
        val all = loadCapturedRecords()
        val history = all.filter { it.isHistory }
        val live870 = all.first { it.record.order == 870 }

        // Process 0..199, then simulate process restart
        val beforeRestart = sink(context)
        for (order in 0..199) beforeRestart.onRecord(history[order])
        assertEquals(199, beforeRestart.processedOrder())
        assertEquals(199, beforeRestart.persistedOrder())

        val publishedLive = mutableListOf<Long>()
        val afterRestart = sink(context, publishedLive)
        assertEquals(199, afterRestart.processedOrder())
        for (order in 200..447) afterRestart.onRecord(history[order])
        assertTrue("history records must not publish on live lane", publishedLive.isEmpty())

        // Buffer live 449 ahead of missing 448; filling 448 must drain 449 immediately
        val live449 = history[449].copy(isHistory = false)
        assertFalse(afterRestart.onRecord(live449))
        assertEquals(448..448, afterRestart.missingHistoryRange())
        assertTrue(publishedLive.isEmpty())

        afterRestart.onRecord(history[448])
        assertEquals(449, afterRestart.processedOrder())
        assertEquals(449, afterRestart.persistedOrder())
        assertNull(afterRestart.missingHistoryRange())
        assertEquals(listOf(live449.record.timestampMs), afterRestart.drainPublishedLiveTimestamps())
        assertEquals(listOf(live449.record.timestampMs), publishedLive)

        // Live 870 across unrecovered 450..869 gap must NOT advance processed/persisted cursors even on flush
        assertFalse(afterRestart.onRecord(live870))
        assertEquals(450..869, afterRestart.missingHistoryRange())
        assertTrue(afterRestart.flushPending().isEmpty())
        assertEquals(449, afterRestart.processedOrder())
        assertEquals(449, afterRestart.persistedOrder())
        assertEquals(449, FutanPersistence.getProcessedOrder(context))
        assertEquals(449, FutanPersistence.getPersistedOrder(context))
    }
}
