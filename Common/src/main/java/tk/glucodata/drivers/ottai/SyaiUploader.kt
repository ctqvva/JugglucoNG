package tk.glucodata.drivers.ottai

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.BitSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import tk.glucodata.Applic
import tk.glucodata.CalibrationAccess

internal enum class SyaiUploadStatus { WAITING, SENT, ERROR, UNBOUND }

internal class SyaiUploadTarget(val sensorId: String, private val account: String) {
    val key = OttaiCrypto.bytesToHex(MessageDigest.getInstance("SHA-256")
        .digest("$sensorId:$account".toByteArray()))

    fun matches(session: OttaiRegistry.CloudSession) =
        session.apiBase == OttaiConstants.API_BASE_SYAI &&
            session.profile == OttaiRegistry.SessionProfile.SYAI_PHONE &&
            account.isNotBlank() && session.userId == account && session.accessToken.isNotBlank()

    fun enabled(ctx: Context) = OttaiRegistry.uploadEnabled(ctx, sensorId, key) &&
        matches(OttaiRegistry.cloudSession(ctx))
}

/** One file per sensor and account. A record number is unique for the life of a sensor. */
internal class SyaiUploadQueue(saved: JSONObject? = null) {
    private val pending = linkedMapOf<Int, JSONObject>()
    private val sent = BitSet()

    init {
        if (saved != null) {
            require(saved.getInt("version") == 1)
            val ids = saved.getJSONArray("sent")
            repeat(ids.length()) { sent.set(ids.getInt(it).also { n -> require(n in 0..65535) }) }
            val rows = saved.getJSONArray("pending")
            repeat(rows.length()) { add(rows.getJSONObject(it)) }
        }
    }

    fun add(row: JSONObject) {
        val n = row.getInt("frontIdx")
        require(n in 0..65535)
        if (sent[n]) return
        // Older versions could freeze a positive value rounded down to zero.
        if (row.has(RESOLVED) && row.getDouble(RESOLVED) <= 0.0) row.remove(RESOLVED)
        if (pending[n]?.has(RESOLVED) != true) pending[n] = row
    }

    val hasPending get() = pending.isNotEmpty()

    fun batch() = pending.values.take(BATCH_SIZE)

    /** Freeze the projected value before the first POST. Legacy rows contain rounded stock mmol. */
    fun prepare(sensorId: String, isMmol: Boolean, project: (Float, Long, String) -> Float): List<JSONObject> {
        val scale = if (isMmol) 1f else 18f // Same stock mg/dL conversion as OttaiBleManager.
        // Limit the number sent, not the number examined. Even a full page of
        // unusable results must leave the following readings reachable.
        return pending.values.asSequence().mapNotNull { row ->
            if (!row.has(RESOLVED)) {
                val stock = row.getDouble("glucose").toFloat()
                val value = project(stock * scale, row.getLong("time"), sensorId)
                val rounded = tenth((value / scale).toDouble())
                if (!rounded.isFinite() || rounded <= 0.0) return@mapNotNull null
                row.put(RESOLVED, rounded)
            }
            val mmol = row.getDouble(RESOLVED)
            JSONObject(row.toString()).apply {
                remove(RESOLVED)
                put("glucose", mmol)
                put("cgmGlucose", mmol)
                put("adjGlucose", mmol)
            }
        }.take(BATCH_SIZE).toList()
    }

    fun acknowledge(batch: List<JSONObject>) {
        for (row in batch) {
            val n = row.getInt("frontIdx")
            pending.remove(n)
            sent.set(n)
        }
    }

    fun snapshot(): JSONObject {
        val ids = JSONArray()
        var n = sent.nextSetBit(0)
        while (n >= 0) {
            ids.put(n)
            n = sent.nextSetBit(n + 1)
        }
        return JSONObject().put("version", 1).put("sent", ids).put("pending", JSONArray(pending.values))
    }

    companion object {
        private const val BATCH_SIZE = 200
        private const val RESOLVED = "resolvedMmol"

        private fun tenth(value: Double) = kotlin.math.sign(value) *
            kotlin.math.floor(kotlin.math.abs(value) * 10 + 0.5) / 10

        fun entry(r: OttaiRecord, mmol: Float, sampleMs: Long, receivedAtMs: Long): JSONObject {
            val glucose = mmol.toDouble()
            return JSONObject().put("runSec", r.runtimeSec).put("voltage", r.voltage)
                .put("timeAppReceive", receivedAtMs).put("frontIdx", r.dataNo)
                .put("glucose", glucose).put("cgmGlucose", glucose).put("adjGlucose", glucose)
                .put("current", r.rawCurrent).put("time", sampleMs).put("glucoseStatus", 0)
                .put("alignId", JSONObject.NULL).put("temperature", tenth(r.temperatureC))
                .put("origin", JSONArray(r.recordBytes.map { it.toInt() and 255 })).put("dataType", 1)
        }

        fun body(deviceId: Int, version: String, batch: List<JSONObject>): JSONObject {
            val firmware = version.substringAfter('(', "").substringBeforeLast(')', "").trim()
                .ifEmpty { version.trim() }
            val rows = JSONArray()
            for (row in batch) {
                rows.put(row)
                val n = row.getInt("frontIdx")
                if (n != 0 && n % 5 == 0) {
                    rows.put(JSONObject(row.toString()).put("origin", JSONObject.NULL).put("dataType", 2))
                }
            }
            return JSONObject().put("deviceId", deviceId).put("embeddedSoftVersion", firmware).put("dataList", rows)
        }
    }
}

internal object SyaiUploader {
    private val workers = mutableMapOf<String, Worker>()

    @Synchronized
    private fun worker(ctx: Context, target: SyaiUploadTarget) =
        workers.getOrPut(target.key) { Worker(ctx.applicationContext, target) }

    fun status(ctx: Context, target: SyaiUploadTarget): StateFlow<SyaiUploadStatus> = worker(ctx, target).status

    fun resume(ctx: Context, id: String) {
        OttaiRegistry.uploadTarget(ctx, id)?.let { worker(ctx, it).wake() }
    }

    fun enqueue(ctx: Context, id: String?, r: OttaiRecord, mmol: Float, sampleMs: Long, receivedAtMs: Long) {
        // Upload failures must never interrupt the local delivery path.
        try {
            val target = OttaiRegistry.uploadTarget(ctx, id ?: return) ?: return
            worker(ctx, target).offer(SyaiUploadQueue.entry(r, mmol, sampleMs, receivedAtMs))
        } catch (_: Exception) {
            tk.glucodata.Log.w("SyaiUploader", "Could not queue reading")
        }
    }

    // Only the serial dispatcher touches the outbox. Disk writes can continue during network I/O.
    private class Worker(val ctx: Context, val target: SyaiUploadTarget) {
        val status = MutableStateFlow(SyaiUploadStatus.WAITING)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
        // The channel carries wakeups only. A replay can replace a pending counter,
        // but cannot displace another counter, even while the disk is unavailable.
        private val incoming = linkedMapOf<Int, JSONObject>()
        private val arrivals = Channel<Unit>(Channel.CONFLATED)
        private val file = AtomicFile(File(ctx.noBackupFilesDir, "syai-${target.key}.json"))
        private var store: SyaiUploadQueue? = null
        private var scheduled = false
        private var calibrationRetry: Job? = null
        private var retry = 60_000L
        private var dirty = false

        init {
            scope.launch {
                for (signal in arrivals) {
                    if (synchronized(incoming) { incoming.size > 1 }) delay(100)
                    val rows = synchronized(incoming) {
                        incoming.values.toList().also { incoming.clear() }
                    }
                    if (rows.isEmpty()) continue
                    while (true) {
                        try {
                            val queue = load()
                            rows.forEach(queue::add)
                            dirty = true
                            save(queue)
                            schedule(3000)
                            break
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            status.value = SyaiUploadStatus.ERROR
                            delay(60_000)
                        }
                    }
                }
            }
        }

        fun wake() { scope.launch { schedule(3000) } }

        fun offer(row: JSONObject) {
            val counter = row.getInt("frontIdx")
            require(counter in 0..65535)
            synchronized(incoming) { incoming[counter] = row }
            arrivals.trySend(Unit)
        }

        private fun load(): SyaiUploadQueue = store ?: try {
            SyaiUploadQueue(JSONObject(file.readFully().toString(Charsets.UTF_8)))
        } catch (_: FileNotFoundException) {
            SyaiUploadQueue()
        }.also { store = it }

        private fun save(queue: SyaiUploadQueue) {
            if (!dirty) return
            val stream = file.startWrite()
            try {
                stream.write(queue.snapshot().toString().toByteArray())
                file.finishWrite(stream)
                dirty = false
            } catch (e: Exception) {
                file.failWrite(stream)
                throw e
            }
        }

        private fun schedule(wait: Long) {
            if (scheduled) return
            calibrationRetry?.cancel()
            calibrationRetry = null
            scheduled = true
            scope.launch {
                delay(wait)
                var next = 0L
                try {
                    if (!target.enabled(ctx)) return@launch
                    val queue = load()
                    save(queue)
                    if (!queue.hasPending) return@launch
                    val unit = Applic.unit
                    val batch = queue.prepare(target.sensorId, unit == 1) { stock, timestamp, sensor ->
                        check(Applic.unit == unit)
                        val result = CalibrationAccess.resolveStockForUpload(stock, timestamp, sensor)
                        check(Applic.unit == unit)
                        result
                    }
                    if (batch.isEmpty()) {
                        // Allow new samples to wake the worker before this recheck.
                        status.value = SyaiUploadStatus.ERROR
                        calibrationRetry = scope.launch {
                            delay(900_000L)
                            calibrationRetry = null
                            schedule(0)
                        }
                        return@launch
                    }
                    dirty = true
                    save(queue)
                    val result = withContext(Dispatchers.IO) { OttaiCloudClient.uploadSyai(ctx, target, batch) }
                    status.value = result
                    if (result == SyaiUploadStatus.SENT) {
                        queue.acknowledge(batch)
                        dirty = true
                        save(queue)
                        retry = 60_000L
                        if (queue.hasPending) next = 500
                    } else next = retry
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    status.value = SyaiUploadStatus.ERROR
                    next = retry
                } finally {
                    scheduled = false
                    if (next == retry) retry = minOf(retry * 2, 900_000L)
                    if (next > 0) schedule(next)
                }
            }
        }
    }
}
