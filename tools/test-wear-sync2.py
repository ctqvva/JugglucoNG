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
import java.security.MessageDigest
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.TreeMap
import java.util.UUID
import tk.glucodata.wear.WearHistoryRepair
import tk.glucodata.data.calibration.CalibrationTuning

object Applic {
    var isWearable = false
    var app: FakeApp? = null
    val unit = 0
    fun getHandler() = FakeHandler
}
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
object ReplayClock {
    var nowMillis = System.currentTimeMillis()
    private val scheduled = mutableListOf<Pair<Long, FutureTask<Unit>>>()
    fun schedule(action: () -> Unit, delay: Long, unit: TimeUnit): FutureTask<Unit> {
        return FutureTask<Unit> { action() }.also { scheduled += nowMillis + unit.toMillis(delay) to it }
    }
    fun advance(seconds: Long) {
        nowMillis += seconds * 1000L
        val due = scheduled.filter { it.first <= nowMillis }.sortedBy { it.first }
        scheduled.removeAll(due.toSet())
        due.forEach { (_, task) -> task.run(); if (!task.isCancelled) task.get() }
    }
}
object Libre3Persistence {
    fun historyGrid(context: Any, serial: String) = 0L
    fun acceptsPeerHistory(context: Any, serial: String, peerZeroMs: Long) = true
}
object AiDexManagedSensorIdentityAdapter {
    /* AIDEX ID */
    private const val PREFIX = "X-"
    private fun normalized(sensorId: String?) = sensorId?.trim()?.takeIf { it.isNotEmpty() }
}
object SensorIdentity {
    var managed = false
    fun usesNativeDirectStreamShell(serial: String) = managed
    fun canonicalSensorId(serial: String) = serial
    fun isUsableSensorId(serial: String) = serial.isNotBlank()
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
    var batches = 0
    var pollcount = 19
    var lastId = 2903
    var nativeTimes = longArrayOf()
    var nativeValues = floatArrayOf()
    var nativeRaws = floatArrayOf()
    var nativeSerial = ""
    var importOrigin = 0L
    var watchOrigin = 0L
    var temporaryOrigin = false
    var watchLocalHistory = false
    var activeSensor = "SIBI:0111801JGS9"
    var fullNames = emptyMap<String, String>()
    val watchHistory = sortedMapOf<Long, Pair<Float, Float>>()
    fun activeSensors() = arrayOf(activeSensor)
    fun wearHistorySensors(start: Long, end: Long) = emptyArray<String>()
    fun resolveFullSensorName(serial: String) = fullNames[serial]
    fun getGlucoseHistoryForSensor(serial: String, start: Long): LongArray = watchHistory
        .filterKeys { it > start }.flatMap { (t, v) -> listOf(t, (v.first * 10).toLong(), (v.second * 10).toLong()) }
        .toLongArray()
    fun getSensorUiSnapshot(serial: String): LongArray? {
        snapshotReads++
        return snapshot
    }
    fun getWearStreamOrigin(serial: String): Long = when {
        temporaryOrigin -> 0L
        Applic.isWearable && watchOrigin > 0L -> watchOrigin
        else -> (snapshot?.getOrNull(2) ?: 0L) / 1000L
    }
    fun lastglucosetime() = if (Applic.isWearable) watchHistory.keys.lastOrNull() ?: 0L else 0L
    fun importWearGlucoseStreamBatchWithRawTemp(
        times: LongArray, values: FloatArray, raws: FloatArray,
        temps: FloatArray, serial: String, localOwner: Boolean,
        sourceOrigin: Long, repairOnly: Boolean,
    ): Int {
        batches++
        importOrigin = sourceOrigin
        nativeTimes = times
        nativeValues = values
        nativeRaws = raws
        nativeSerial = serial
        if (Applic.isWearable && watchOrigin == 0L) {
            watchOrigin = getWearStreamOrigin(serial)
            if (watchOrigin == 0L) watchOrigin = sourceOrigin
            temporaryOrigin = false
        }
        val origin = if (Applic.isWearable) watchOrigin else start
        var stored = 0
        for ((i, time) in times.withIndex()) {
            if (time < origin) continue
            if (Applic.isWearable) {
                val slot = (time - origin) / 60L
                val occupied = watchHistory.keys.firstOrNull { (it - origin) / 60L == slot }
                if (occupied != null && (localOwner || watchLocalHistory || repairOnly)) continue
                if (occupied != null) watchHistory.remove(occupied)
                watchHistory[time] = values[i] * 10f to raws[i]
            }
            val id = ((time - start) / 60).toInt()
            if (id >= pollcount) pollcount = id + 1
            lastId = maxOf(lastId, id)
            stored++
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
object SystemClock { var now = 0L; fun elapsedRealtime() = now }
object FakeHandler {
    var task: Runnable? = null
    var due = 0L
    fun postDelayed(action: Runnable, delay: Long): Boolean {
        check(task == null)
        task = action
        due = SystemClock.now + delay
        return true
    }
    fun removeCallbacks(action: Runnable) { if (task == action) task = null }
    fun finish() {
        val action = checkNotNull(task)
        task = null
        SystemClock.now = due
        action.run()
    }
}
object GlucoseValueRefreshAccess {
    var updates = 0
    fun get() = this
    fun updateAll() { updates++ }
}
object UiRefreshBus {
    var refreshes = 0
    internal fun requestSyncedDataRefresh() {
        refreshes++
        if (Applic.isWearable) refreshWearSurfaces(WearRefresh.SYNC)
    }
/* SURFACE_REFRESH */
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
enum class WearMessagePath { SYNC2_REQ, SYNC2_CHUNK, SYNC2_CAL }
object GlucoseValuePlausibility { fun isPlausibleMgdl(value: Float) = value in 20f..900f }
data class GlucosePoint(
    val timestamp: Long, val value: Float, val rawValue: Float,
    var sealedDisplayValue: Float = 0f, var sealedDisplayViewMode: Int = -1,
)
object CalibrationAccess {
    fun shouldFreezeDisplayedValues() = true
    fun isCalibrationStateLoaded() = true
    fun shouldHideInitialWhenCalibrated() = true
    fun shouldOverwriteSensorValues() = false
    fun tuningForMode(raw: Boolean) = CalibrationTuning.DEFAULT.copy(applyToPast = raw)
}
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
    var reachable = true
    val nodes get() = if (reachable) setOf(Node(if (Applic.isWearable) "phone" else "watch")) else emptySet()
    private val messagesender = this
    fun getMessageSender() = this
    fun peerUnreachable() = false
    fun isWearTransportAvailable() = true
    fun outgoingAllowed() = Applic.isWearable || WearSync2.enabled
    var sent: ByteArray? = null
    val chunks = ArrayList<ByteArray>()
    val repairRequests = ArrayList<ByteArray>()
    var deliverRequests = true
    val calibrations = ArrayList<Pair<String?, WearCalibrationPayload>>()
    var afterSend: ((WearMessagePath) -> Unit)? = null
    fun sendSyncMessage(path: WearMessagePath, data: ByteArray): Boolean {
        when (path) {
            WearMessagePath.SYNC2_REQ -> sent = data
            WearMessagePath.SYNC2_CAL -> calibrations += null to WearCalibrationPayload.decode(data)!!
            else -> error(path)
        }
        return true
    }
    fun sendSyncMessageAwait(path: WearMessagePath, data: ByteArray, timeoutSeconds: Long): Boolean {
        check(path == WearMessagePath.SYNC2_CHUNK)
        chunks += data
        return true
    }
    fun nameSendMessageResult(node: String, path: WearMessagePath, data: ByteArray, timeoutSeconds: Long): Boolean {
        when (path) {
            WearMessagePath.SYNC2_REQ -> { sent = data; repairRequests += data }
            WearMessagePath.SYNC2_CHUNK -> chunks += data
            WearMessagePath.SYNC2_CAL -> calibrations += node to WearCalibrationPayload.decode(data)!!
        }
        afterSend?.invoke(path)
        return path != WearMessagePath.SYNC2_REQ || deliverRequests
    }
/* REPAIR_TRANSPORT */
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
    private var repairPeer: String? = null
    private var repairContinuation: FutureTask<Unit>? = null
    private val repairScheduled = AtomicBoolean(false)
    private val calibrationWireRevision = AtomicLong(0L)
    private const val MGDL_PER_MMOL = 18.0182
    private fun repairPrefs() = Applic.app
    private fun integratesUserCalibration(serial: String, isRawMode: Boolean) = !isRawMode
    private fun canonicalAnchors(serial: String, isRawMode: Boolean) =
        doubleArrayOf(if (isRawMode) 90.0 else 100.0, 115.0, 1234.0)
    private fun canonicalIntegrationAnchors(serial: String, isRawMode: Boolean) =
        if (isRawMode) doubleArrayOf() else doubleArrayOf(102.0, 115.0, 1234.0)
    private const val MAX_SERVED_SENSORS = WearHistoryRepair.MAX_SENSORS
    private fun serveSerials() = Natives.activeSensors().toList()
    private fun isRemovedForRepair(serial: String) = removed
    val served = ArrayList<Long>()
    private fun serveSince(fromSec: Long, allowTailInterleave: Boolean = false) = served.add(fromSec)
    fun serveOneSensor(serial: String) = serveSensorSince(serial, 0L)
    private fun tailStartSec(): Long = TAIL
    private object executor {
        fun execute(action: () -> Unit) = action()
        fun schedule(action: () -> Unit, delay: Long, unit: TimeUnit) = ReplayClock.schedule(action, delay, unit)
    }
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
sender = (root / 'Common/src/main/java/tk/glucodata/MessageSender.kt').read_text()
refresh = (root / 'Common/src/main/java/tk/glucodata/UiRefreshBus.kt').read_text()
kotlin = kotlin.replace('/* REPAIR_TRANSPORT */', method('internal fun sendHistoryRepairTo(', sender))
aidex_identity = (root / 'Common/src/main/java/tk/glucodata/drivers/aidex/AiDexManagedSensorIdentityAdapter.kt').read_text()
kotlin = kotlin.replace('/* AIDEX ID */', method('fun isManagedSensorId(', aidex_identity).strip())
kotlin = kotlin.replace('/* SURFACE_REFRESH */',
    refresh[refresh.index('    private enum class WearRefresh'):refresh.index('    private fun requestDataRefresh(')] +
    refresh[refresh.index('    // Keep the existing spacing'):refresh.index('    @JvmStatic\n    fun requestStatusRefresh(')])
kotlin += method('private fun sendCalibration(') + '\n'
kotlin += source[source.index('    internal fun calibrationPayload('):source.index('    private fun integratesUserCalibration(')]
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
kotlin += source[source.index('    private fun repairSerials('):source.index('    private fun isRemovedForRepair(')]
kotlin += method('private fun serveRepair(') + '\n'
kotlin += source[source.index('    internal fun onPhoneProtocol('):source.index('    private fun isLibre2NativeSensor(')].replace(
    '    private fun repairPrefs() = Applic.app?.getSharedPreferences("wear_history_repair", 0)\n', '')
kotlin += method('private fun serveSensorSince(') + '\n'
kotlin += method('private fun sendChunk(') + '\n'
# Keep the production data classes, overloads and trailer decoders in the same object.
kotlin += source[source.index('    internal data class SealedWireEntry('):source.index('    private fun sendChunk(')]
kotlin += source[source.index('    internal fun encodeChunk('):source.index('    /** Canonical storage name')] + '\n}\n'
forecast = (root / 'Common/src/main/java/tk/glucodata/data/prediction/WearForecastTransport.kt').read_text()
kotlin += method('internal fun calibrationKey(', forecast) + '\n'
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
private fun decodeRepair(request: ByteArray): WearHistoryRepair.Exchange =
    WearHistoryRepair.decode(ByteBuffer.wrap(request, 10, request.size - 10))!!

fun main(args: Array<String>) {
    val scenario = args.single()
    when (scenario) {
        "phone-libre2", "phone-alias" -> {
            WearSync2.onChunk(chunk(if (scenario == "phone-alias") "full-alias" else "3038HVEAD0D"))
            check(Natives.batches == 0)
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
            check(Natives.batches == 1)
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
        "phone-native-rejection" -> {
            Natives.snapshot!![0] = 3
            val beforeOrigin = Natives.start - 60L
            WearSync2.onChunk(WearSync2.encodeChunk(
                "0D1234ABC", longArrayOf(beforeOrigin, 1120, 1070), 0, 1, true, 0L,
                false, false, null, null,
            ))
            check(Natives.batches == 1 && NightscoutUploadWake.wakes == 0)
            check(HistorySyncAccess.currentTime == beforeOrigin * 1000L)
            check(HistorySyncAccess.currentValue == 112f && UiRefreshBus.refreshes == 1)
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
            check(Natives.snapshotReads == 0 && Natives.batches == 0)
            check(HistorySyncAccess.historyTimes.isEmpty() && UiRefreshBus.refreshes == 0)
            check(NightscoutUploadWake.wakes == 0)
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
            Natives.watchLocalHistory = true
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
            check(Natives.batches == 1 && Natives.watchOrigin == Natives.start)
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
            check(Natives.batches == 1 && Natives.watchOrigin == Natives.start)
            check(WearSealedDisplayStore.coverage == null) // Ordinary seal updates still cover a span.
        }
        "fresh-watch-origin", "older-peer-partial-backfill" -> {
            Applic.isWearable = true
            Natives.snapshot = null
            val time = System.currentTimeMillis() / 1000L - 60
            val hint = if (scenario == "fresh-watch-origin") time - 7200 else 0L
            val serial = "0D1234ABC"
            val tail = WearSync2.encodeChunk(
                serial, longArrayOf(time - 9000, 0, 0, time, 1120, 1070), 0, 2, true, 0L,
                true, true, null, null, sourceOrigin = hint,
            )
            WearSync2.onChunk(tail, "phone")
            val origin = Natives.watchOrigin
            check(Natives.batches == 1 && Natives.nativeTimes.contentEquals(longArrayOf(time)))
            if (hint > 0) check(origin == hint) // The invalid first triple cannot discard the hint.
            else check(origin < time - 259_200L && (time - origin) % 300L == 0L)
            check(Natives.watchHistory == mapOf(time to (112f to 107f)))

            // Only the first ordinary backfill chunk arrives. Its old first
            // sample must not rebase the store or overwrite slot zero or the tail.
            val beforeOrigin = origin - 1
            val earlier = origin + 60
            val backfill = WearSync2.encodeChunk(
                serial, longArrayOf(beforeOrigin, 1510, 1500, origin, 1190, 1050, earlier, 1240, 1090),
                0, 3, false, 0L, true, true, null, null,
            )
            WearSync2.onChunk(backfill, "phone")
            check(Natives.watchOrigin == origin)
            check(Natives.watchHistory == mapOf(origin to (119f to 105f), earlier to (124f to 109f), time to (112f to 107f)))
            check(GlucoseValueRefreshAccess.updates == 1)
            FakeHandler.finish()
            check(GlucoseValueRefreshAccess.updates == 2) // Trailing refresh even with no final chunk.
        }
        "history-repair", "disable-repair-after-calibration", "disable-repair-before-receipt" -> {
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
            val exchange = decodeRepair(repairRequest)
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
            WearSync2.serveOneSensor(serial)
            val (broadcastTarget, ordinaryCalibration) = MessageSender.calibrations.single()
            check(broadcastTarget == null)
            MessageSender.chunks.clear()
            MessageSender.afterSend = { path ->
                if ((scenario == "disable-repair-after-calibration" && path == WearMessagePath.SYNC2_CAL) ||
                    (scenario == "disable-repair-before-receipt" && path == WearMessagePath.SYNC2_CHUNK)
                ) WearSync2.enabled = false
            }
            check(WearSync2.onRequest(repairRequest, "watch"))
            val (repairTarget, repairCalibration) = MessageSender.calibrations.last()
            check(repairTarget == "watch" && repairCalibration.revision > ordinaryCalibration.revision)
            check(ordinaryCalibration.copy(revision = repairCalibration.revision) == repairCalibration)
            check(calibrationKey(repairCalibration) == calibrationKey(WearSync2.calibrationPayload(serial, 0L)))
            if (scenario != "history-repair") {
                val chunkCount = if (scenario == "disable-repair-after-calibration") 0 else 1
                check(MessageSender.chunks.size == chunkCount)
                check(application.getInt("attempts", 0) == 1 && application.getLong("end", 0) == exchange.window.end)
                println("PASS $scenario")
                return
            }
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
            val refreshes = UiRefreshBus.refreshes
            WearSync2.onChunk(samples, "phone")
            check(UiRefreshBus.refreshes == refreshes) // Duplicate repair with unchanged seals.
            check(GlucoseValueRefreshAccess.updates == 1)
            FakeHandler.finish()
            check(GlucoseValueRefreshAccess.updates == 2)
            WearSync2.onChunk(receipt, "phone")
            check(application.getLong("end", 0) == exchange.window.start)
            check(application.getInt("attempts", -1) == 0)
            ReplayClock.advance(59)
            check(MessageSender.repairRequests.size == 1)
            ReplayClock.advance(1)
            check(MessageSender.repairRequests.size == 2)
            val next = decodeRepair(MessageSender.repairRequests.last())
            check(next.window.end == exchange.window.start && next.ticket != exchange.ticket)
            check(application.getInt("attempts", -1) == 1)
        }
        "temporary-origin", "authoritative-origin" -> {
            val now = System.currentTimeMillis() / 1000L
            val serial = "SIBI:0111801JGS9"
            val missing = now - 7200
            val phoneOrigin = missing - 60
            val temporary = scenario == "temporary-origin"
            val shellSnapshot = longArrayOf(0x10, 0, now * 1000L, 0, 0, 0)
            Applic.app = FakeApp()
            Applic.isWearable = true
            Natives.activeSensor = serial
            Natives.snapshot = shellSnapshot
            Natives.temporaryOrigin = temporary
            WearSync2.onPhoneProtocol("phone", WearProtocol.handshake())
            val request = MessageSender.repairRequests.single()
            val exchange = decodeRepair(request)
            check(missing in exchange.window)
            check(exchange.firstWritable[serial] == if (temporary) null else exchange.window.end + 1)

            Applic.isWearable = false
            Natives.snapshot = longArrayOf(0x10, 0, phoneOrigin * 1000, 0, 0, 0)
            Natives.temporaryOrigin = false
            HistoryRepositoryAccess.phoneHistory = listOf(GlucosePoint(missing * 1000, 112f, 104f))
            check(WearSync2.onRequest(request, "watch"))
            check(MessageSender.chunks.size == if (temporary) 2 else 1)
            Applic.isWearable = true
            Natives.snapshot = shellSnapshot
            Natives.temporaryOrigin = temporary
            MessageSender.chunks.forEach { WearSync2.onChunk(it, "phone") }
            if (temporary) {
                check(Natives.watchOrigin == phoneOrigin)
                check(Natives.watchHistory == mapOf(missing to (112f to 104f)))
            } else {
                check(Natives.watchHistory.isEmpty())
            }
        }
        "aidex-ordinary-without-repair" -> {
            val now = System.currentTimeMillis() / 1000L
            val missing = now - 7_200
            val app = FakeApp()
            val alias = "2222258CUW"
            Applic.app = app
            Applic.isWearable = true
            Natives.activeSensor = alias
            Natives.fullNames = mapOf(alias to "X-$alias")
            Natives.snapshot = longArrayOf(0x30, 0, now * 1000L, 0, 0, 0)
            Natives.temporaryOrigin = true
            WearSync2.onPhoneProtocol("phone", WearProtocol.handshake())
            val request = MessageSender.repairRequests.single()
            val exchange = decodeRepair(request)
            check(exchange.stamps.isEmpty() && exchange.firstWritable.isEmpty())

            Applic.isWearable = false
            HistoryRepositoryAccess.phoneHistory = listOf(GlucosePoint(missing * 1000, 112f, 104f))
            check(WearSync2.onRequest(request, "watch"))
            check(MessageSender.chunks.size == 1 && MessageSender.calibrations.isEmpty()) // Receipt only.

            Applic.isWearable = true
            // An earlier peer may still send AiDex data and seals under a valid repair ticket.
            val repair = WearSync2.encodeChunk(
                alias, longArrayOf(missing, 1120, 1040), 0, 1, true, 0L,
                true, true, intArrayOf(1120), byteArrayOf(0), repairTicket = exchange.ticket,
            )
            WearSync2.onChunk(repair, "phone")
            check(Natives.batches == 0 && WearSealedDisplayStore.coverage == null)
            val olderReceipt = WearHistoryRepair.encode(exchange.copy(stamps = mapOf(alias to setOf(missing))))
            WearSync2.onChunk(byteArrayOf(1, WearHistoryRepair.FLAG_RECEIPT.toByte(), 0, 0, 0) + olderReceipt, "phone")
            check(app.getLong("end", 0) == exchange.window.start)

            val tail = WearSync2.encodeChunk(
                alias, longArrayOf(missing, 1120, 1040), 0, 1, true, 0L,
                true, true, null, null, sourceOrigin = missing - 60,
            )
            WearSync2.onChunk(tail, "phone")
            check(Natives.batches == 1 && Natives.watchHistory == mapOf(missing to (112f to 104f)))
        }
        "repair-transport-retry", "repair-disconnect", "repair-watch-disabled", "repair-capability-revoked" -> {
            val app = FakeApp()
            Applic.app = app
            Applic.isWearable = true
            SensorIdentity.managed = true
            SensorOwnershipRuntime.local = true
            MessageSender.deliverRequests = false
            WearSync2.onPhoneProtocol("phone", WearProtocol.handshake())
            val first = decodeRepair(MessageSender.repairRequests.single())
            val newlyStored = first.window.end - 60
            Natives.watchHistory[newlyStored] = 125f to 117f
            when (scenario) {
                "repair-disconnect" -> {
                    MessageSender.reachable = false
                    WearSync2.onRepairPeersChanged(emptySet())
                }
                "repair-watch-disabled" -> WearSync2.enabled = false
                "repair-capability-revoked" -> WearSync2.onPhoneProtocol("phone", WearProtocol.versionLine().toByteArray())
            }
            ReplayClock.advance(599)
            check(MessageSender.repairRequests.size == 1 && app.getInt("attempts", -1) == 1)
            ReplayClock.advance(1)
            if (scenario == "repair-transport-retry") {
                check(MessageSender.repairRequests.size == 2)
                val second = decodeRepair(MessageSender.repairRequests.last())
                check(second.window == first.window && second.ticket != first.ticket)
                check(second.stamps.values.single() == setOf(newlyStored))
                check(app.getInt("attempts", -1) == 2)
                ReplayClock.advance(600)
                check(MessageSender.repairRequests.size == 3 && app.getInt("attempts", -1) == 3)
                ReplayClock.advance(600)
                check(app.getLong("end", 0) == first.window.start)
                ReplayClock.advance(59)
                check(MessageSender.repairRequests.size == 3)
                ReplayClock.advance(1)
                check(MessageSender.repairRequests.size == 4 && app.getInt("attempts", -1) == 1)
                check(decodeRepair(MessageSender.repairRequests.last()).window.end == first.window.start)
            } else {
                check(MessageSender.repairRequests.size == 1 && app.getInt("attempts", -1) == 1)
                MessageSender.reachable = true
                WearSync2.enabled = true
                WearSync2.onRepairPeersChanged(setOf("phone"))
                ReplayClock.advance(600)
                check(MessageSender.repairRequests.size == 1)
                WearSync2.onPhoneProtocol("phone", WearProtocol.handshake())
                check(MessageSender.repairRequests.size == 2)
                check(decodeRepair(MessageSender.repairRequests.last()).window == first.window)
                check(app.getInt("attempts", -1) == 2)
            }
        }
        "repair-resume-and-finish-sweep" -> {
            val now = System.currentTimeMillis() / 1000L
            val end = now - 900
            val app = FakeApp().putString("phone", "phone").putLong("end", end)
                .putInt("remaining", 1).putLong("retryAt", now + 30).putInt("attempts", 1)
            Applic.app = app
            Applic.isWearable = true
            WearSync2.onPhoneProtocol("phone", WearProtocol.handshake())
            ReplayClock.advance(29)
            check(MessageSender.repairRequests.isEmpty())
            ReplayClock.advance(1)
            val request = MessageSender.repairRequests.single()
            check(decodeRepair(request).window.end == end && app.getInt("attempts", -1) == 2)
            Applic.isWearable = false
            check(WearSync2.onRequest(request, "watch"))
            Applic.isWearable = true
            WearSync2.onChunk(MessageSender.chunks.single(), "phone")
            check(app.getInt("remaining", -1) == 0)
            ReplayClock.advance(7 * 3600L)
            check(MessageSender.repairRequests.size == 1)
        }
        else -> error(scenario)
    }
    println("PASS $scenario")
}
'''

scenarios = [
    'phone-libre2', 'phone-alias', 'watch-libre2', 'phone-libre3',
    'phone-sibionics', 'phone-managed', 'phone-managed-family', 'phone-unknown',
    'phone-short-snapshot', 'phone-native-rejection', 'local-owner', 'phone-managed-owner', 'watch-native-owner',
    'managed-watch-handover', 'managed-watch-disconnect', 'managed-watch-stale', 'removed', 'companion-disabled',
    'request-encoding', 'request-serving', 'legacy-watch-correction', 'libre3-fill-in-correction', 'fresh-watch-origin',
    'older-peer-partial-backfill', 'history-repair', 'disable-repair-after-calibration', 'disable-repair-before-receipt',
    'temporary-origin', 'authoritative-origin', 'aidex-ordinary-without-repair', 'repair-transport-retry', 'repair-disconnect',
    'repair-watch-disabled', 'repair-capability-revoked', 'repair-resume-and-finish-sweep',
]
with tempfile.TemporaryDirectory(prefix='wear-sync2-test-') as directory:
    temp = Path(directory)
    (temp / 'Replay.kt').write_text(kotlin.replace('System.currentTimeMillis()', 'ReplayClock.nowMillis').replace(
        'var nowMillis = ReplayClock.nowMillis', 'var nowMillis = System.currentTimeMillis()'))
    subprocess.run([
        'kotlinc', str(temp / 'Replay.kt'),
        str(root / 'Common/src/main/java/tk/glucodata/wear/WearHistoryRepair.kt'),
        str(root / 'Common/src/main/java/tk/glucodata/WearProtocol.kt'),
        str(root / 'Common/src/main/java/tk/glucodata/WearCalibrationPayload.kt'),
        str(root / 'Common/src/main/java/tk/glucodata/data/calibration/CalibrationMath.kt'),
        '-nowarn', '-include-runtime',
        '-d', str(temp / 'replay.jar'),
    ], check=True)
    for scenario in scenarios:
        subprocess.run(['java', '-jar', str(temp / 'replay.jar'), scenario], check=True)
