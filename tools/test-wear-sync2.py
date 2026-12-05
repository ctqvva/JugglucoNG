#!/usr/bin/env python3
"""Execute production WearSync2 chunk ingestion and backlog requests with deterministic fakes.

JNI, Room scheduling and device transport are outside this test. The fake native
writer models the minute-derived cursor that caused issue #593. The request
scenarios run the production request encoding and the phone's choice between a
full serve and the tail, including a watch that must have the full horizon (#862).
The managed handover replay runs the production history reader, chunk encoder
and ingestion in both directions, switching deterministic phone/watch fakes.
It is not a BLE/Data Layer test or two live Android runtimes.
Requires kotlinc and java on PATH.
"""
from pathlib import Path
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1]
source = (root / 'Common/src/main/java/tk/glucodata/WearSync2.kt').read_text()


def method(signature, source=source):
    start = source.index(signature)
    brace = source.index('{', start)
    depth, end = 1, brace + 1
    while depth:
        if source[end] == '{':
            depth += 1
        elif source[end] == '}':
            depth -= 1
        end += 1
    return source[start:end]


kotlin = r'''
package tk.glucodata
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.TreeMap
import java.util.UUID
import tk.glucodata.wear.WearHistoryRepair

object Applic { var isWearable = false; var app: FakeApp? = null }
class FakeApp {
    val values = mutableMapOf<String, Any>()
    fun getSharedPreferences(name: String, mode: Int) = this
    fun getString(key: String, default: String?) = values[key] as? String ?: default
    fun getLong(key: String, default: Long) = values[key] as? Long ?: default
    fun getInt(key: String, default: Int) = values[key] as? Int ?: default
    fun edit() = this
    fun putString(key: String, value: String) = apply { values[key] = value }
    fun putLong(key: String, value: Long) = apply { values[key] = value }
    fun putInt(key: String, value: Int) = apply { values[key] = value }
    fun commit() = true
}
object Libre3Persistence {
    fun historyGrid(context: Any, serial: String) = 0L
    fun acceptsPeerHistory(context: Any, serial: String, peerZeroMs: Long) = true
}
object SensorIdentity {
    var managed = false
    fun usesNativeDirectStreamShell(serial: String) = managed
    fun canonicalSensorId(serial: String) = serial
    fun resolveAppSensorId(serial: String?) = serial
    fun resolveMainSensor(): String? = null
    fun shouldUseNativeHistorySync(serial: String) = true
    fun resolveNativeHistorySensorNames(serial: String) = listOf(serial)
}
object SensorOwnershipRuntime {
    var local = false
    fun readsLocally(serial: String) = local
}
object VirtualGlucoseSensorBridge {
    data class Reading(val timestampMs: Long, val storageGlucoseMgdl: Float)
}
object Natives {
    val start = 1_780_000_000L
    var snapshot: LongArray? = longArrayOf(2, 0, start * 1000, 0, 0, 0)
    var snapshotReads = 0
    var shellWrites = 0
    var batches = 0
    var pollcount = 19
    var lastId = 2903
    var nativeTimes = longArrayOf()
    var nativeValues = floatArrayOf()
    var nativeRaws = floatArrayOf()
    var nativeSerial = ""
    var backfillBatches = 0
    var importOrigin = 0L
    val watchHistory = sortedMapOf<Long, Pair<Float, Float>>()
    fun activeSensors() = arrayOf("SIBI:0111801JGS9")
    fun getGlucoseHistoryForSensor(serial: String, start: Long): LongArray = watchHistory
        .filterKeys { it > start }.flatMap { (t, v) -> listOf(t, (v.first * 10).toLong(), (v.second * 10).toLong()) }
        .toLongArray()
    fun getSensorUiSnapshot(serial: String): LongArray? {
        snapshotReads++
        return snapshot
    }
    fun lastglucosetime() = if (Applic.isWearable) watchHistory.keys.lastOrNull() ?: 0L else 0L
    fun ensureSensorShell(serial: String, start: Long) { shellWrites++ }
    fun addGlucoseStreamBatchWithRawTemp(
        times: LongArray, values: FloatArray, raws: FloatArray,
        temps: FloatArray, serial: String,
    ): Int {
        batches++
        nativeTimes = times
        nativeValues = values
        nativeRaws = raws
        nativeSerial = serial
        for (time in times) {
            val id = ((time - start) / 60).toInt()
            if (id >= pollcount) pollcount = id + 1
            lastId = maxOf(lastId, id)
        }
        if (Applic.isWearable) for (i in times.indices) watchHistory[times[i]] = values[i] * 10f to raws[i]
        return times.size
    }
    fun importWearGlucoseStreamBatchWithRawTemp(
        times: LongArray, values: FloatArray, raws: FloatArray,
        temps: FloatArray, serial: String, localOwner: Boolean,
        sourceOrigin: Long, repairOnly: Boolean,
    ): Int {
        backfillBatches++
        importOrigin = sourceOrigin
        var stored = 0
        for (i in times.indices) {
            // Slot atomicity and origin handling run against the production C++
            // writer in test-resolved-glucose.py; this models its gap-only result.
            if (watchHistory.putIfAbsent(times[i], values[i] * 10f to raws[i]) == null) stored++
        }
        return stored
    }
    fun acceptBle(id: Int): Boolean {
        if (id <= lastId) return false
        lastId = id
        pollcount++
        return true
    }
}
object HistorySyncAccess {
    var historyTimes = longArrayOf()
    var historyValues = floatArrayOf()
    var historyRaws = floatArrayOf()
    var historySerial = ""
    var currentTime = 0L
    var currentValue = 0f
    var currentRaw = 0f
    fun storeSensorHistoryBatchAsync(
        serial: String, times: LongArray, values: FloatArray, raws: FloatArray,
    ) {
        historySerial = serial
        historyTimes = times
        historyValues = values
        historyRaws = raws
        HistoryRepositoryAccess.phoneHistory = times.indices.map {
            GlucosePoint(times[it], values[it], raws[it])
        }
    }
    fun storeCurrentReadingAsync(time: Long, value: Float, raw: Float, rate: Float, serial: String) {
        check(serial == historySerial)
        currentTime = time
        currentValue = value
        currentRaw = raw
    }
}
object WearSensorSelectionSync {
    var selected = ""
    fun alignCurrentSensor(fallback: String) { selected = fallback }
}
object UiRefreshBus {
    var refreshes = 0
    fun requestDataRefresh() { refreshes++ }
}
object NightscoutUploadWake {
    var wakes = 0
    var lastTimestamp = 0L
    fun afterLiveNativeWrite(source: String, timestampMillis: Long) {
        check(source == "wear-sync2")
        wakes++
        lastTimestamp = timestampMillis
    }
}
object Log {
    const val doLog = false
    fun i(tag: String, message: String) {}
    fun w(tag: String, message: String, error: Throwable? = null) {}
    fun stack(tag: String, message: String, error: Throwable): Nothing = throw AssertionError(message, error)
}
object WearMessagePath { const val SYNC2_REQ = "/sync2/req"; const val SYNC2_CHUNK = "/sync2/chunk" }
object GlucoseValuePlausibility { fun isPlausibleMgdl(value: Float) = value in 20f..900f }
data class GlucosePoint(
    val timestamp: Long, val value: Float, val rawValue: Float,
    var sealedDisplayValue: Float = 0f, var sealedDisplayViewMode: Int = -1,
)
object CalibrationAccess { fun shouldFreezeDisplayedValues() = true }
object WearSealedDisplayStore {
    data class Entry(val displayMgdl: Float, val viewMode: Int)
    var coverage: Set<Long>? = null
    fun lookup(serial: String?, time: Long): Entry? = null
    fun applyChunk(
        serial: String, fromMinute: Long, toMinute: Long, freezeEnabled: Boolean,
        sealedByMinute: Map<Long, Entry>, persistNow: Boolean, coveredMinutes: Set<Long>?,
    ): Boolean {
        coverage = coveredMinutes
        return false
    }
}
object HistoryRepositoryAccess {
    var phoneHistory = emptyList<GlucosePoint>()
    fun getHistoryForSensor(serial: String, start: Long, mmol: Boolean): List<GlucosePoint>? =
        if (Applic.isWearable) null else phoneHistory.filter { it.timestamp > start }
}
object MessageSender {
    data class Node(val id: String)
    val nodes = setOf(Node("phone"))
    fun getMessageSender() = this
    var sent: ByteArray? = null
    val chunks = ArrayList<ByteArray>()
    fun sendSyncMessage(path: String, data: ByteArray): Boolean { check(path == WearMessagePath.SYNC2_REQ); sent = data; return true }
    fun sendSyncMessageAwait(path: String, data: ByteArray, timeoutSeconds: Long): Boolean {
        check(path == WearMessagePath.SYNC2_CHUNK)
        chunks += data
        return true
    }
    fun sendHistoryRepairTo(node: String, path: String, data: ByteArray): Boolean {
        return if (path == WearMessagePath.SYNC2_REQ) sendSyncMessage(path, data)
        else sendSyncMessageAwait(path, data, 5)
    }
}
object WearSync2 {
    private const val LOG_ID = "WearSync2"
    private const val VERSION = 1
    private const val doLog = false
    private const val BACKFILL_HORIZON_SEC = 14L * 24L * 3600L
    private const val INCREMENTAL_OVERLAP_SEC = 15L * 60L
    private const val DEEP_SERVE_MIN_INTERVAL_MS = 30L * 60L * 1000L
    private const val MAX_TRIPLES_PER_CHUNK = 360
    private const val TAIL_TRIPLES = 8
    private const val LIBRE3_GRID_TRAILER = 0x4C33475A
    private const val SEALED_DISPLAY_TRAILER = 0x53445631
    private const val SEALED_FLAG_FREEZE_ENABLED = 1
    private const val SEALED_ENTRY_BYTES = 7
    private const val SOURCE_ORIGIN_TRAILER = 0x4F524731
    private const val REPAIR_TICKET_TRAILER = 0x48525431
    const val TAIL = -1L
    private val lastDeepServeMs = AtomicLong(0L)
    private val lastServedChunkCount = AtomicLong(0L)
    private val lastServedMs = AtomicLong(0L)
    private val pendingSealSyncFromSec = AtomicLong(Long.MAX_VALUE)
    private val liveTailPending = AtomicBoolean(false)
    private var pendingRepair: Pair<String, WearHistoryRepair.Exchange>? = null
    private val repairScheduled = AtomicBoolean(false)
    private fun repairPrefs() = Applic.app
    private fun sendCalibration(serial: String, node: String? = null) = true
    private fun repairSerials(window: WearHistoryRepair.Window) = Natives.activeSensors().toList()
    private fun isRemovedForRepair(serial: String) = removed
    val served = ArrayList<Long>()
    private fun serveSince(fromSec: Long, allowTailInterleave: Boolean = false) = served.add(fromSec)
    fun serveOneSensor(serial: String) = serveSensorSince(serial, 0L)
    private fun tailStartSec(): Long = TAIL
    private object executor { fun execute(action: () -> Unit) = action() }
    var enabled = true
    var removed = false
    var exchangedAt = 0L
    private fun wearCompanionEnabled() = enabled
    private fun existingSensorNameFor(serial: String) =
        if (serial == "full-alias") "3038HVEAD0D" else serial
    private fun shouldIgnoreRemovedSensor(serial: String) = removed
    private fun emitExchangeOutputsForSyncedReading(serial: String, time: Long, value: Float) {
        exchangedAt = time
    }
'''
kotlin += method('private fun isLibre2NativeSensor(') + '\n'
kotlin += method('fun onChunk(') + '\n'
kotlin += method('internal fun handleChunkNow(') + '\n'
kotlin += method('internal fun applySealedTrailerFromChunk(') + '\n'
kotlin += method('private fun peerShellOrigin(') + '\n'
kotlin += method('fun onRequest(') + '\n'
kotlin += method('private fun sanitizeFrom(') + '\n'
kotlin += method('private fun allowDeepServe(') + '\n'
kotlin += method('fun requestSync(') + '\n'
kotlin += method('internal fun incrementalFromSec(') + '\n'
kotlin += method('private class RepairReply(') + '\n'
kotlin += method('private fun serveRepair(') + '\n'
kotlin += method('internal fun onPhoneProtocol(') + '\n'
kotlin += method('private fun scheduleRepairFor(') + '\n'
kotlin += source[source.index('    private fun loadRepairProgress('):source.index('    private fun isLibre2NativeSensor(')]
kotlin += method('private fun serveSensorSince(') + '\n'
kotlin += method('private fun sendChunk(') + '\n'
# Keep the production data classes, overloads and trailer decoders in the same object.
kotlin += source[source.index('    internal data class SealedWireEntry('):source.index('    private fun sendChunk(')]
kotlin += source[source.index('    internal fun encodeChunk('):source.index('    /** Canonical storage name')] + '\n}\n'
kotlin += (root / 'Common/src/main/java/tk/glucodata/NotificationHistorySource.kt').read_text().replace(
    'package tk.glucodata', '').replace('import android.util.Log', '').replace('import java.util.TreeMap', '')
kotlin += method('fun resolveLocalOwnershipProof(', (root / 'Common/src/main/java/tk/glucodata/SensorOwnershipRuntime.kt').read_text())
merge_source = (root / 'Common/src/main/java/tk/glucodata/drivers/libre3/Libre3BackfillMerge.kt').read_text()
kotlin += '\n' + merge_source[merge_source.index('internal object Libre3BackfillMerge'):] + '\n'
kotlin += r'''
fun chunk(serial: String = "3038HVEAD0D"): ByteArray {
    val name = serial.toByteArray()
    val buf = ByteBuffer.allocate(5 + name.size + 8 * 16)
    buf.put(1).put(1).putShort(8).put(name.size.toByte()).put(name)
    for (i in 0 until 8) {
        buf.putLong(Natives.start + (2918 + i) * 60L)
        buf.putInt(1280 + i * 10).putInt(1200 + i * 10)
    }
    return buf.array()
}
fun assertPhoneImport() {
    check(HistorySyncAccess.historySerial == "3038HVEAD0D")
    check(HistorySyncAccess.historyTimes.size == 8)
    check(HistorySyncAccess.historyTimes.first() == (Natives.start + 2918 * 60L) * 1000)
    check(HistorySyncAccess.historyValues.contentEquals(FloatArray(8) { 128f + it }))
    check(HistorySyncAccess.historyRaws.contentEquals(FloatArray(8) { 120f + it }))
    val newest = (Natives.start + 2925 * 60L) * 1000
    check(HistorySyncAccess.currentTime == newest)
    check(HistorySyncAccess.currentValue == 135f && HistorySyncAccess.currentRaw == 127f)
    check(WearSync2.exchangedAt == newest)
    check(WearSensorSelectionSync.selected == "3038HVEAD0D" && UiRefreshBus.refreshes == 1)
}
fun main(args: Array<String>) {
    val scenario = args.single()
    when (scenario) {
        "phone-libre2", "phone-alias" -> {
            WearSync2.onChunk(chunk(if (scenario == "phone-alias") "full-alias" else "3038HVEAD0D"))
            check(Natives.shellWrites == 0 && Natives.batches == 0)
            check(Natives.pollcount == 19 && Natives.lastId == 2903)
            check(NightscoutUploadWake.wakes == 0)
            assertPhoneImport()
            // Returning from the watch must not suppress valid BLE IDs 2913..2925.
            for (id in 2913..2926) check(Natives.acceptBle(id))
        }
        "watch-libre2", "phone-libre3", "phone-sibionics", "phone-managed",
        "phone-managed-family", "phone-unknown", "phone-short-snapshot" -> {
            when (scenario) {
                "watch-libre2" -> Applic.isWearable = true
                "phone-libre3" -> Natives.snapshot!![0] = 3
                "phone-sibionics" -> Natives.snapshot!![0] = 0x10
                "phone-managed" -> SensorIdentity.managed = true
                "phone-managed-family" -> Natives.snapshot!![5] = 1
                "phone-unknown" -> Natives.snapshot = null
                "phone-short-snapshot" -> Natives.snapshot = longArrayOf(2, 0)
            }
            WearSync2.onChunk(chunk())
            check(Natives.shellWrites == 1 && Natives.batches == 1)
            check(Natives.nativeSerial == "3038HVEAD0D")
            check(Natives.nativeTimes.size == 8)
            check(Natives.nativeValues.contentEquals(FloatArray(8) { (1280 + it * 10) / 100f }))
            check(Natives.nativeRaws.contentEquals(FloatArray(8) { 120f + it }))
            check(Natives.pollcount == 2926 && Natives.lastId == 2925)
            if (Applic.isWearable) {
                check(Natives.snapshotReads == 0 && HistorySyncAccess.historyTimes.isEmpty())
                check(NightscoutUploadWake.wakes == 0)
            } else {
                assertPhoneImport()
                val newest = (Natives.start + 2925 * 60L) * 1000
                check(NightscoutUploadWake.wakes == 1 && NightscoutUploadWake.lastTimestamp == newest)
            }
        }
        "local-owner", "phone-managed-owner", "watch-native-owner", "removed", "companion-disabled" -> {
            when (scenario) {
                "local-owner" -> SensorOwnershipRuntime.local = true
                "phone-managed-owner" -> { SensorOwnershipRuntime.local = true; SensorIdentity.managed = true }
                "watch-native-owner" -> { SensorOwnershipRuntime.local = true; Applic.isWearable = true }
                "removed" -> WearSync2.removed = true
                "companion-disabled" -> WearSync2.enabled = false
            }
            WearSync2.onChunk(chunk())
            check(Natives.snapshotReads == 0 && Natives.shellWrites == 0 && Natives.batches == 0)
            check(HistorySyncAccess.historyTimes.isEmpty() && UiRefreshBus.refreshes == 0)
            check(Natives.backfillBatches == 0 && NightscoutUploadWake.wakes == 0)
        }
        "managed-watch-handover", "managed-watch-disconnect", "managed-watch-stale" -> {
            val serial = "SIBI:0111801JGS9"
            SensorIdentity.managed = true
            // Phone owns the sensor and serves the real source-lane wire format.
            HistoryRepositoryAccess.phoneHistory = (0 until 8).map { i ->
                GlucosePoint((Natives.start + (2918 + i) * 60L) * 1000L, 128f + i, 120f + i)
            }
            WearSync2.serveOneSensor(serial)
            val phoneChunk = MessageSender.chunks.single()
            MessageSender.chunks.clear()
            // It takes over before the phone chunk lands and receives a local
            // reading. The old guard discarded all seven missing older rows.
            Applic.isWearable = true
            SensorOwnershipRuntime.local = true
            val localTime = Natives.start + 2925 * 60L
            Natives.watchHistory[localTime] = 171f to 161f
            if (scenario != "managed-watch-handover") {
                val now = 1_800_000_000_000L
                SensorOwnershipRuntime.local = resolveLocalOwnershipProof(
                    released = false,
                    gattConnected = scenario == "managed-watch-stale",
                    connectsPerReading = false,
                    lastLocalReadingSeenAtMs = if (scenario == "managed-watch-stale") now - 21 * 60_000L else now,
                    nowMs = now,
                    perReadingFreshMs = 11 * 60_000L,
                    connectedStaleMs = 20 * 60_000L,
                )
                check(!SensorOwnershipRuntime.local)
            }
            WearSensorSelectionSync.selected = "another-selected-sensor"
            WearSync2.onChunk(phoneChunk)
            check(Natives.backfillBatches == 1 && Natives.batches == 0 && Natives.shellWrites == 0)
            check(Natives.importOrigin == 0L) // Source origin does not restrict ordinary managed imports.
            val chart = NotificationHistorySource.getDisplayHistory(0L, false, serial)
            check(chart.size == 8 && chart.first().value == 128f)
            check(chart.last().value == 171f && chart.last().rawValue == 161f)
            if (SensorOwnershipRuntime.local) check(WearSensorSelectionSync.selected == "another-selected-sensor")
            check(HistorySyncAccess.currentTime == 0L && WearSync2.exchangedAt == 0L)
            // Replayed backfill preserves the local value as well.
            WearSync2.onChunk(phoneChunk)
            check(Natives.watchHistory.size == 8 && Natives.watchHistory[localTime]!!.first == 171f)
            SensorOwnershipRuntime.local = true // reconnect after the delayed/replayed chunk
            // Another BLE reading is stored by the watch, served through the
            // same production history reader and encoder, then displayed and
            // forwarded by the phone after it has stood down.
            Natives.watchHistory[localTime + 60L] = 172f to 162f
            WearSync2.serveOneSensor(serial)
            val watchChunk = MessageSender.chunks.single()
            Applic.isWearable = false
            SensorOwnershipRuntime.local = false
            WearSync2.onChunk(watchChunk)
            val phoneChart = NotificationHistorySource.getDisplayHistory(0L, false, serial)
            check(phoneChart.size == 9 && phoneChart.last().value == 172f)
            check(HistorySyncAccess.currentTime == (localTime + 60L) * 1000L)
            check(HistorySyncAccess.currentValue == 172f && WearSync2.exchangedAt == (localTime + 60L) * 1000L)
            check(NightscoutUploadWake.wakes == 1 && NightscoutUploadWake.lastTimestamp == (localTime + 60L) * 1000L)
        }
        "request-encoding" -> {
            WearSync2.requestSync(deep = true)
            var sent = MessageSender.sent!!
            check(sent.size == 10 && sent[0] == 1.toByte() && sent[9] == 0.toByte())
            val horizon = ByteBuffer.wrap(sent, 1, 8).long
            check(horizon < System.currentTimeMillis() / 1000L - 13L * 24L * 3600L)
            WearSync2.requestSync(deep = true, force = true)
            sent = MessageSender.sent!!
            check(sent.size == 10 && sent[9] == 1.toByte())
        }
        "request-serving" -> {
            fun request(fromSec: Long, force: Int?): ByteArray {
                val buf = ByteBuffer.allocate(if (force == null) 9 else 10)
                buf.put(1).putLong(fromSec)
                if (force != null) buf.put(force.toByte())
                return buf.array()
            }
            val horizon = System.currentTimeMillis() / 1000L - 14L * 24L * 3600L
            WearSync2.onRequest(request(horizon, null))
            check(WearSync2.served.size == 1 && WearSync2.served.last() != WearSync2.TAIL)
            // Within the spacing between full serves only the tail goes, whether
            // the request is the older nine-byte form or says not to force.
            WearSync2.onRequest(request(horizon, null))
            check(WearSync2.served.size == 2 && WearSync2.served.last() == WearSync2.TAIL)
            WearSync2.onRequest(request(horizon, 0))
            check(WearSync2.served.size == 3 && WearSync2.served.last() == WearSync2.TAIL)
            // A watch that threw its copy away gets the full horizon at once...
            WearSync2.onRequest(request(horizon, 1))
            check(WearSync2.served.size == 4 && WearSync2.served.last() != WearSync2.TAIL)
            // ...and that counts as the latest full serve.
            WearSync2.onRequest(request(horizon, null))
            check(WearSync2.served.size == 5 && WearSync2.served.last() == WearSync2.TAIL)
            // A forced request for a short range is just served from there.
            val recent = System.currentTimeMillis() / 1000L - 3600L
            WearSync2.onRequest(request(recent, 1))
            check(WearSync2.served.size == 6 && WearSync2.served.last() == recent)
            // Unusable requests serve nothing.
            WearSync2.onRequest(null)
            WearSync2.onRequest(byteArrayOf(2) + ByteArray(9))
            WearSync2.onRequest(byteArrayOf(1, 0, 0))
            check(WearSync2.served.size == 6)
        }
        "legacy-watch-correction", "libre3-fill-in-correction" -> {
            val libre3 = scenario == "libre3-fill-in-correction"
            val serial = if (libre3) "0D1234ABC" else "3038HVEAD0D"
            val time = Natives.start + 7200
            val correctedTime = if (libre3) {
                val fillIn = time * 1000
                val clinical = VirtualGlucoseSensorBridge.Reading(fillIn + 1000, 112f)
                val plan = Libre3BackfillMerge.plan(listOf(clinical), longArrayOf(fillIn), setOf(fillIn), 2000)
                check(plan.consumedFillers == setOf(fillIn))
                check(plan.replacing.single().storageGlucoseMgdl == 112f)
                plan.replacing.single().timestampMs / 1000
            } else time
            // Before upgrading this watch only mirrored, so its native store is
            // populated but there is no provenance sidecar or local managed driver.
            Applic.isWearable = true
            Natives.watchHistory[time] = 149f to 141f
            val corrected = WearSync2.encodeChunk(
                serial, longArrayOf(correctedTime, 1120, 1070), 0, 1, true,
                if (libre3) Natives.start * 1000 else 0L,
                true, true, intArrayOf(1230), byteArrayOf(0),
                sourceOrigin = Natives.start, advertiseRepair = true,
            )
            WearSync2.onChunk(corrected, "phone")
            check(Natives.watchHistory == mapOf(time to (112f to 107f))) {
                "ordinary correction was routed through gap-only storage"
            }
            check(Natives.batches == 1 && Natives.backfillBatches == 0)
            check(WearSealedDisplayStore.coverage == null) // Ordinary seal updates still cover a span.
        }
        "fresh-watch-origin" -> {
            Applic.isWearable = true
            Natives.snapshot = null
            val time = System.currentTimeMillis() / 1000L - 60
            val sourceOrigin = time - 7200
            val tail = WearSync2.encodeChunk(
                "0D1234ABC", longArrayOf(time, 1120, 1070), 0, 1, true, 0L,
                true, true, null, null, sourceOrigin = sourceOrigin,
            )
            WearSync2.onChunk(tail, "phone")
            check(Natives.backfillBatches == 1 && Natives.importOrigin == sourceOrigin)
            check(Natives.watchHistory[time] == (112f to 107f))
        }
        "history-repair" -> {
            val now = System.currentTimeMillis() / 1000L
            val serial = Natives.activeSensors().single()
            val before = now - 14_400
            val missing = now - 10_800
            val intervening = missing + 60
            val lateLocal = missing + 120
            val newest = now - 180
            Natives.snapshot = longArrayOf(2, 0, (before - 60) * 1000, 0, 0, 0)
            SensorIdentity.managed = true
            val application = FakeApp()
            Applic.app = application
            Applic.isWearable = true
            Natives.watchHistory[before] = 100f to 90f
            Natives.watchHistory[intervening] = 110f to 101f
            val tail = WearSync2.encodeChunk(
                serial, longArrayOf(newest, 1280, 1220), 0, 1, true, 0L,
                true, true, null, null, advertiseRepair = true,
            )
            WearSync2.onChunk(tail, "phone")
            val repairRequest = MessageSender.sent!!
            WearSync2.requestSync()
            check(ByteBuffer.wrap(MessageSender.sent!!, 1, 8).long > missing)

            WearSync2.onPhoneProtocol("phone", "v:1\n${WearHistoryRepair.CAPABILITY}".toByteArray())
            check(MessageSender.sent!!.size == 10) // No duplicate repair during the pace window.
            val exchange = WearHistoryRepair.decode(ByteBuffer.wrap(repairRequest, 10, repairRequest.size - 10))!!
            check(missing in exchange.window && exchange.stamps[serial] == setOf(before, intervening))
            check(application.getInt("attempts", 0) == 1)

            Applic.isWearable = false
            HistoryRepositoryAccess.phoneHistory = listOf(
                GlucosePoint(before * 1000, 100f, 90f),
                GlucosePoint(missing * 1000, 116f, 107f, 125f, 0),
                GlucosePoint(intervening * 1000, 110f, 101f),
                GlucosePoint(lateLocal * 1000, 130f, 124f),
                GlucosePoint(newest * 1000, 128f, 122f),
            )
            check(WearSync2.onRequest(repairRequest, "watch"))
            val (samples, receipt) = MessageSender.chunks
            check(MessageSender.chunks.size == 2)

            Applic.isWearable = true
            // The watch took over and filled a requested slot while the reply
            // was in flight. The repair may only fill the other missing slot.
            SensorOwnershipRuntime.local = true
            Natives.watchHistory[lateLocal] = 139f to 132f
            WearSync2.onChunk(receipt, "phone") // Data Layer completion alone is insufficient.
            check(application.getLong("end", 0) == exchange.window.end)
            check(missing !in Natives.watchHistory)
            WearSync2.onChunk(samples, "wrong-phone")
            check(missing !in Natives.watchHistory)
            WearSync2.onChunk(samples, "phone")
            check(Natives.watchHistory[missing] == (116f to 107f))
            check(Natives.watchHistory[lateLocal] == (139f to 132f))
            check(WearSealedDisplayStore.coverage == setOf(missing / 60, lateLocal / 60))
            WearSync2.onChunk(receipt, "phone")
            check(application.getLong("end", 0) == exchange.window.start)
            check(application.getInt("attempts", -1) == 0)
        }
        else -> error(scenario)
    }
    println("PASS $scenario")
}
'''

scenarios = [
    'phone-libre2', 'phone-alias', 'watch-libre2', 'phone-libre3',
    'phone-sibionics', 'phone-managed', 'phone-managed-family', 'phone-unknown',
    'phone-short-snapshot', 'local-owner', 'phone-managed-owner', 'watch-native-owner',
    'managed-watch-handover', 'managed-watch-disconnect', 'managed-watch-stale', 'removed', 'companion-disabled',
    'request-encoding', 'request-serving', 'legacy-watch-correction', 'libre3-fill-in-correction', 'fresh-watch-origin',
    'history-repair',
]
with tempfile.TemporaryDirectory(prefix='wear-sync2-test-') as directory:
    temp = Path(directory)
    (temp / 'Replay.kt').write_text(kotlin)
    subprocess.run([
        'kotlinc', str(temp / 'Replay.kt'),
        str(root / 'Common/src/main/java/tk/glucodata/wear/WearHistoryRepair.kt'),
        '-nowarn', '-include-runtime',
        '-d', str(temp / 'replay.jar'),
    ], check=True)
    for scenario in scenarios:
        subprocess.run(['java', '-jar', str(temp / 'replay.jar'), scenario], check=True)
