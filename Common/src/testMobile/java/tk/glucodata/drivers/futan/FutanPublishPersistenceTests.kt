package tk.glucodata.drivers.futan

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tk.glucodata.CalibrationAccess
import tk.glucodata.CalibrationProvider
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.HistoryRepositoryBridge
import tk.glucodata.ManagedSensorHandoff
import tk.glucodata.drivers.ManagedSensorUiFamily
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets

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
        deletedLegacyHistory: MutableList<String>? = null,
    ) = FutanAppSink(
        context = context,
        serial = serial,
        family = ManagedSensorUiFamily.FUTAN,
        publishLive = { _, timestampMs, _ -> publishedLive?.add(timestampMs) },
        deleteLegacyStockHistory = { sensorId -> deletedLegacyHistory?.add(sensorId) },
    )

    private class RecordingCalibrationProvider(
        var archiveSucceeds: Boolean = true,
    ) : CalibrationProvider {
        val declaredBoundaries = mutableListOf<Triple<String, String, Long>>()
        val archivedSensors = mutableListOf<Triple<String, String, Long>>()
        var clearAllCalls = 0
        var deleteAtCalls = 0

        override fun hasActiveCalibration(isRawMode: Boolean, sensorId: String?): Boolean = false

        override fun getCalibratedValue(
            value: Float,
            timestamp: Long,
            isRawMode: Boolean,
            emitDiagnostics: Boolean,
            sensorId: String?,
        ): Float = value

        override fun declareSessionBoundary(sensorId: String, archiveId: String, cutoffMs: Long) {
            declaredBoundaries += Triple(sensorId, archiveId, cutoffMs)
        }

        override fun archiveSensorCalibrationsBlocking(
            sensorId: String,
            archiveId: String,
            cutoffMs: Long,
        ): Boolean {
            archivedSensors += Triple(sensorId, archiveId, cutoffMs)
            return archiveSucceeds
        }

        override fun clearAllBlocking(): Boolean {
            clearAllCalls++
            return true
        }

        override fun deleteCalibrationAtBlocking(timestamp: Long): Boolean {
            deleteAtCalls++
            return true
        }
    }

    @Test
    fun missingSnapshotForcesFullHistoryReplay() {
        val context = context()
        FutanPersistence.setAlgorithmSchemaVersion(context, FutanPersistence.ALGORITHM_SCHEMA_VERSION)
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
    fun legacyPreV2116InstallationArchivesCalibrationsClearsCorruptStockHistoryAndReplaysFromOrderZero() {
        val context = context()
        val prefs = context.getSharedPreferences(FutanPersistence.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString("futan_alg_state_v1", "Q1NBMQ==")
            .putString("futan_alg_state_sn", serial)
            .putInt("futan_last_index", 250)
            .putInt("futan_persisted_order", 250)
            .remove("futan_alg_schema_version")
            .commit()
        assertTrue(FutanPersistence.hasLegacyPreV2116State(context))

        val provider = RecordingCalibrationProvider(archiveSucceeds = true)
        val deletedHistory = mutableListOf<String>()
        CalibrationAccess.register(provider)
        try {
            val upgraded = sink(context, deletedLegacyHistory = deletedHistory)
            assertEquals(-1, upgraded.processedOrder())
            assertEquals(-1, upgraded.persistedOrder())
        } finally {
            CalibrationAccess.unregisterForTests()
        }

        // User-entered calibrations MUST be archived (never deleted)
        assertEquals(0, provider.clearAllCalls)
        assertEquals(0, provider.deleteAtCalls)
        assertEquals(1, provider.declaredBoundaries.size)
        assertEquals(1, provider.archivedSensors.size)
        assertEquals(serial, provider.archivedSensors.single().first)
        assertTrue(provider.archivedSensors.single().second.startsWith("${serial}_pre_v2116_"))

        // Corrupted pre-V2.1.16 stock history MUST be cleared for chronological reconstruction
        assertEquals(listOf(serial), deletedHistory)
        assertFalse(prefs.contains("futan_alg_state_v1"))
        assertEquals(FutanPersistence.ALGORITHM_SCHEMA_VERSION, FutanPersistence.getAlgorithmSchemaVersion(context))
        assertEquals(-1, FutanPersistence.getProcessedOrder(context))
        assertEquals(-1, FutanPersistence.getPersistedOrder(context))
        assertNull(FutanPersistence.loadPendingCalibrationArchive(context))
    }

    @Test
    fun deferredCalibrationArchiveRetriesOnceProviderRegisters() {
        val context = context()
        val prefs = context.getSharedPreferences(FutanPersistence.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString("futan_alg_state_v1", "Q1NBMQ==")
            .putInt("futan_last_index", 100)
            .remove("futan_alg_schema_version")
            .commit()

        CalibrationAccess.unregisterForTests()
        val deletedHistory = mutableListOf<String>()
        val upgraded = sink(context, deletedLegacyHistory = deletedHistory)
        assertEquals(listOf(serial), deletedHistory)
        assertEquals(-1, upgraded.processedOrder())
        assertNotNull("pending archive must persist until provider registers", FutanPersistence.loadPendingCalibrationArchive(context))

        val provider = RecordingCalibrationProvider(archiveSucceeds = true)
        CalibrationAccess.register(provider)
        try {
            upgraded.reloadFromPersistence()
        } finally {
            CalibrationAccess.unregisterForTests()
        }

        assertEquals(1, provider.declaredBoundaries.size)
        assertEquals(1, provider.archivedSensors.size)
        assertEquals(0, provider.clearAllCalls)
        assertNull(FutanPersistence.loadPendingCalibrationArchive(context))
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

        // Compare saved V2.1.16 state against uninterrupted 0..49 algorithm replay
        val reference = FutanAlgorithm()
        for (order in 0..49) {
            FutanPublish.map(records[order], 0.681f, 0.468f, FutanAlgorithm.VENDOR_P, reference)
        }
        val saved = FutanPersistence.loadAlgorithmState(context, serial)!!
        assertEquals(49, saved.lastOrder)
        assertEquals(reference.snapshot().kalmanX, saved.snapshot.kalmanX, 0f)
        assertEquals(reference.snapshot().kalmanP, saved.snapshot.kalmanP, 0f)
        assertEquals(reference.snapshot().mjAhat, saved.snapshot.mjAhat, 0f)
        assertEquals(reference.snapshot().mjPsi, saved.snapshot.mjPsi, 0f)
        assertTrue(reference.snapshot().maBuf1.contentEquals(saved.snapshot.maBuf1))
    }

    @Test
    fun processRestartAndPermanentGapRecoveryDrainBufferedLiveConsistently() {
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

        // Once sensor explicitly confirms 450..869 is unrecoverable, onGapUnrecoverable advances
        // cursor atomically and immediately publishes buffered live 870!
        val drainedAfterGap = afterRestart.onGapUnrecoverable(450, 869)
        assertEquals(listOf(870), drainedAfterGap.map { it.record.order })
        assertEquals(870, afterRestart.processedOrder())
        assertEquals(870, afterRestart.persistedOrder())
        assertEquals(870, FutanPersistence.getProcessedOrder(context))
        assertEquals(870, FutanPersistence.getPersistedOrder(context))

        // Restarting after permanent gap keeps consistent persisted cursor 870
        val afterGapRestart = sink(context)
        assertEquals(870, afterGapRestart.processedOrder())
        assertEquals(870, afterGapRestart.persistedOrder())
    }

    @Test
    fun phoneWatchHandoffTransfersV2StateAndTakeoverReloadsBitIdentically() {
        val context = context()
        FutanPersistence.setCalibration(context, 0.681f, 0.468f)
        FutanPersistence.setAuthKeyHex(context, "0102030405060708")
        FutanPersistence.setLastBtAddress(context, "AA:BB:CC:DD:EE:FF")
        val history = loadCapturedRecords().filter { it.isHistory }

        // Phone processes 0..30
        val phoneSink = sink(context)
        for (order in 0..30) phoneSink.onRecord(history[order])
        assertEquals(30, phoneSink.processedOrder())
        assertEquals(30, phoneSink.persistedOrder())

        // Snapshot FUTAN_PREFS as a ManagedSensorHandoff v1 payload (same encoding used phone<->watch)
        val exportedEntries = JSONArray()
        val prefs = context.getSharedPreferences(FutanPersistence.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.all.forEach { (k, v) ->
            val obj = JSONObject().put("prefs", FutanPersistence.PREFS_NAME).put("key", k)
            when (v) {
                is String -> obj.put("type", "string").put("value", v)
                is Int -> obj.put("type", "int").put("value", v)
                is Long -> obj.put("type", "long").put("value", v)
                is Float -> obj.put("type", "float").put("value", v.toDouble())
                is Boolean -> obj.put("type", "boolean").put("value", v)
            }
            exportedEntries.put(obj)
        }
        val payload = JSONObject()
            .put("version", 1)
            .put("takeover", true)
            .put("managedSensorId", serial)
            .put("refresh", false)
            .put("entries", exportedEntries)
            .toString()
            .toByteArray(StandardCharsets.UTF_8)

        // Wipe local prefs to simulate fresh watch receiving handoff
        FutanPersistence.clear(context)
        assertTrue(ManagedSensorHandoff.applyIncoming(context, payload))

        // Watch sink resumes from order 30 and processes 31..49
        val watchSink = sink(context)
        assertEquals(30, watchSink.processedOrder())
        assertEquals(30, watchSink.persistedOrder())
        for (order in 31..49) watchSink.onRecord(history[order])
        assertEquals(49, watchSink.processedOrder())

        // Existing phoneSink (which was still at order 30 in memory) takes back over via reloadFromPersistence()
        phoneSink.reloadFromPersistence()
        assertEquals(49, phoneSink.processedOrder())
        assertEquals(49, phoneSink.persistedOrder())

        // Verify bit-identical state to uninterrupted 0..49 replay
        val reference = FutanAlgorithm()
        for (order in 0..49) {
            FutanPublish.map(history[order], 0.681f, 0.468f, FutanAlgorithm.VENDOR_P, reference)
        }
        val saved = FutanPersistence.loadAlgorithmState(context, serial)!!
        assertEquals(49, saved.lastOrder)
        assertEquals(reference.snapshot().kalmanX, saved.snapshot.kalmanX, 0f)
        assertEquals(reference.snapshot().mjAhat, saved.snapshot.mjAhat, 0f)
        assertTrue(reference.snapshot().mhBuf2.contentEquals(saved.snapshot.mhBuf2))
    }

    @Test
    fun legacyV1HandoffPayloadIsRejectedAndTriggersCleanV2Reconstruction() {
        val context = context()
        val legacyEntries = JSONArray()
            .put(JSONObject().put("prefs", FutanPersistence.PREFS_NAME).put("key", "futan_sn").put("type", "string").put("value", serial))
            .put(JSONObject().put("prefs", FutanPersistence.PREFS_NAME).put("key", "futan_alg_state_v1").put("type", "string").put("value", "Q1NBMQ=="))
            .put(JSONObject().put("prefs", FutanPersistence.PREFS_NAME).put("key", "futan_last_index").put("type", "int").put("value", 120))
        val payload = JSONObject()
            .put("version", 1)
            .put("takeover", true)
            .put("managedSensorId", serial)
            .put("refresh", false)
            .put("entries", legacyEntries)
            .toString()
            .toByteArray(StandardCharsets.UTF_8)

        assertTrue(ManagedSensorHandoff.applyIncoming(context, payload))

        val deletedHistory = mutableListOf<String>()
        val provider = RecordingCalibrationProvider(archiveSucceeds = true)
        CalibrationAccess.register(provider)
        try {
            val receiverSink = sink(context, deletedLegacyHistory = deletedHistory)
            assertEquals(-1, receiverSink.processedOrder())
            assertEquals(-1, receiverSink.persistedOrder())
        } finally {
            CalibrationAccess.unregisterForTests()
        }

        assertEquals(listOf(serial), deletedHistory)
        assertEquals(1, provider.archivedSensors.size)
        assertEquals(0, provider.clearAllCalls)
        assertEquals(FutanPersistence.ALGORITHM_SCHEMA_VERSION, FutanPersistence.getAlgorithmSchemaVersion(context))
    }

    @Test
    fun failedLegacyHistoryDeletionDefersSchemaUpgradeAndBlocksPublishingUntilSucceeded() {
        val context = context()
        FutanPersistence.setCalibration(context, 0.681f, 0.468f)
        val prefs = context.getSharedPreferences(FutanPersistence.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString("futan_alg_state_v1", "Q1NBMQ==")
            .putInt("futan_last_index", 100)
            .remove("futan_alg_schema_version")
            .commit()

        var failDelete = true
        var deleteAttempts = 0
        val upgraded = FutanAppSink(
            context = context,
            serial = serial,
            family = ManagedSensorUiFamily.FUTAN,
            publishLive = { _, _, _ -> },
            deleteLegacyStockHistory = {
                deleteAttempts++
                if (failDelete) throw IllegalStateException("db busy")
            },
        )
        assertEquals(1, deleteAttempts)
        assertTrue("legacy state must remain pending when delete fails", FutanPersistence.hasLegacyPreV2116State(context))
        assertEquals(0, FutanPersistence.getAlgorithmSchemaVersion(context))

        val records = loadCapturedRecords().filter { it.isHistory }
        assertFalse(upgraded.onRecord(records[0]))
        assertEquals(-1, upgraded.processedOrder())
        assertEquals(2, deleteAttempts)

        // Once DB delete succeeds, schema upgrades cleanly and replay from order 0 proceeds
        failDelete = false
        upgraded.onRecord(records[0])
        assertEquals(3, deleteAttempts)
        assertEquals(FutanPersistence.ALGORITHM_SCHEMA_VERSION, FutanPersistence.getAlgorithmSchemaVersion(context))
        assertEquals(0, upgraded.processedOrder())
    }

    @Test
    fun aFailedProductionDeletionDefersTheSchemaUpgradeUntilItSucceeds() {
        val context = context()
        val prefs = context.getSharedPreferences(FutanPersistence.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString("futan_alg_state_v1", "Q1NBMQ==")
            .putInt("futan_last_index", 100)
            .remove("futan_alg_schema_version")
            .commit()

        var failDelete = true
        val bridgeField = HistoryRepositoryAccess::class.java.getDeclaredField("bridge").apply { isAccessible = true }
        val oldBridge = bridgeField.get(HistoryRepositoryAccess)
        HistoryRepositoryAccess.register(Proxy.newProxyInstance(
            HistoryRepositoryBridge::class.java.classLoader,
            arrayOf(HistoryRepositoryBridge::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "deleteReadingsForSensorAfterBlocking" ->
                    if (failDelete) throw IllegalStateException("db busy") else 3
                else -> null
            }
        } as HistoryRepositoryBridge)
        try {
            val upgraded = FutanAppSink(
                context = context,
                serial = serial,
                family = ManagedSensorUiFamily.FUTAN,
                publishLive = { _, _, _ -> },
            )
            assertTrue(
                "legacy state must survive a failed production delete",
                FutanPersistence.hasLegacyPreV2116State(context),
            )
            assertEquals(0, FutanPersistence.getAlgorithmSchemaVersion(context))

            failDelete = false
            upgraded.reloadFromPersistence()
            assertFalse(FutanPersistence.hasLegacyPreV2116State(context))
            assertEquals(
                FutanPersistence.ALGORITHM_SCHEMA_VERSION,
                FutanPersistence.getAlgorithmSchemaVersion(context),
            )
        } finally {
            bridgeField.set(HistoryRepositoryAccess, oldBridge)
        }
    }

    @Test
    fun rejectedJournalWriteDoesNotAdvanceCursorsOrClearPendingReading() {
        val context = context()
        val records = loadCapturedRecords()
        var acceptHistory = true
        val storedOrders = mutableListOf<Long>()
        val s = FutanAppSink(
            context = context,
            serial = serial,
            family = ManagedSensorUiFamily.FUTAN,
            publishLive = { _, _, _ -> },
            deleteLegacyStockHistory = {},
            storeHistoryBatch = { _, times, _, _ ->
                if (!acceptHistory) false else {
                    storedOrders += times[0]
                    true
                }
            },
        )
        // Replay warm-up orders 0..11 so order 12 is the first published reading
        for (i in 0..11) s.onRecord(records[i])
        assertEquals(11, s.processedOrder())
        assertEquals(-1, s.persistedOrder())

        // Reject journal write for live order 12
        acceptHistory = false
        val live12 = records[12].copy(isHistory = false)
        assertFalse(s.onRecord(live12))
        assertEquals(11, s.processedOrder())
        assertEquals(-1, s.persistedOrder())
        assertNotNull("pending reading must stay until durable acceptance", FutanPersistence.loadPendingReading(context))

        // Once journal accepts, retry succeeds, cursors advance, and pending reading clears
        acceptHistory = true
        assertTrue(s.flushPending().any { it.record.order == 12 })
        assertEquals(12, s.processedOrder())
        assertEquals(12, s.persistedOrder())
        assertNull(FutanPersistence.loadPendingReading(context))
        assertEquals(1, storedOrders.size)
    }

    @Test
    fun pendingReadingRecoveryRetainsPendingEntryUntilJournalAccepts() {
        val context = context()
        val records = loadCapturedRecords()
        val initial = sink(context)
        for (i in 0..12) initial.onRecord(records[i])
        assertEquals(12, initial.processedOrder())

        // Simulate a crash where algorithm snapshot reached 12, persistedOrder stayed at -1, and pending reading 12 remained
        FutanPersistence.setPersistedOrder(context, -1)
        val pending = FutanPersistence.PendingReading(serial, 12, records[12].record.timestampMs, 95f)
        assertTrue(FutanPersistence.savePendingReading(context, pending))

        var acceptRecovery = false
        val recovered = FutanAppSink(
            context = context,
            serial = serial,
            family = ManagedSensorUiFamily.FUTAN,
            publishLive = { _, _, _ -> },
            deleteLegacyStockHistory = {},
            storeHistoryBatch = { _, _, _, _ -> acceptRecovery },
        )
        assertEquals(-1, recovered.persistedOrder())
        assertNotNull("pending reading must stay when recovery journal rejects", FutanPersistence.loadPendingReading(context))

        acceptRecovery = true
        recovered.reloadFromPersistence()
        assertEquals(12, recovered.persistedOrder())
        assertNull(FutanPersistence.loadPendingReading(context))
    }

    @Test
    fun staleSensorSinkCannotUseNewSensorCalibrationOrOverwriteSingleSlotPrefs() {
        val context = context()
        val records = loadCapturedRecords()
        val oldSink = sink(context)
        oldSink.onRecord(records[0])
        assertEquals(0, oldSink.processedOrder())

        // Switch single-slot preferences to a different Futan sensor with different calibration
        val otherSerial = "CB999906810468"
        FutanPersistence.setSerialNumber(context, otherSerial)
        FutanPersistence.setCalibration(context, FutanCalibration("06810468", 0.681f, 0.468f))
        assertEquals(-1, FutanPersistence.getLastIndex(context))

        // Old sink must not read new calibration or advance the new sensor's slot
        assertNull(FutanPersistence.effectiveCalibration(context, serial))
        assertFalse(FutanPersistence.setCalibrationForSensor(context, serial, FutanCalibration("15000200", 1.5f, 0.2f)))
        assertFalse(oldSink.onRecord(records[1]))
        assertEquals(otherSerial, FutanPersistence.getSerialNumber(context))
        assertEquals(-1, FutanPersistence.getLastIndex(context))
        assertEquals(0.681f, FutanPersistence.getCalibrationK(context), 1e-4f)
    }
}
