package tk.glucodata

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The phone asks a watch for the tail of its trace.log.
 *
 * A standalone watch uploads over LTE far from any adb host, so its log was
 * unreadable exactly when a standalone upload went wrong — which is the one
 * place this fork needs diagnostics. The tail rides the same data layer the
 * readings do, on demand only: a schedule would wake the watch to move bytes
 * nobody asked for.
 *
 * Wire format (big-endian), version 1:
 *  request (phone→watch, SYNC2_LOGTAIL_REQ): [u8 ver][u16 maxKb]
 *  part    (watch→phone, SYNC2_LOGTAIL):     [u8 ver][u8 flags][bytes...]
 *   flags bit0 = final part; bit1 = the tail starts mid-file, so its first
 *   line may be cut. Parts are awaited sends, so they arrive in order, and
 *   the phone assembles them keyed by node: two watches never interleave in
 *   one buffer.
 */
object WearLogTail {
    private const val LOG_ID = "WearLogTail"
    private const val VERSION = 1
    private const val FLAG_FINAL = 1
    private const val FLAG_TRUNCATED = 2
    private const val PART_HEADER = 2

    /** Matches the phone's own log console tail; a minute of logging is ~10 KB. */
    internal const val DEFAULT_MAX_KB = 50
    internal const val MAX_MAX_KB = 100

    /**
     * One awaited 24 KB send costs about as much as the handshake it rides in;
     * larger payloads through the data layer start failing silently.
     */
    internal const val PART_BYTES = 24 * 1024

    /** How long the phone waits for the final part before giving up on the watch. */
    private const val ANSWER_TIMEOUT_MS = 20_000L

    sealed interface State {
        data object Idle : State
        data object Requesting : State
        data class Received(val nodeId: String, val text: String, val truncated: Boolean, val bytes: Int) : State
        data object NoAnswer : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val serve = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "WearLogTail").apply { isDaemon = true }
    }
    private val parts = ConcurrentHashMap<String, StringBuilder>()
    private val answerGeneration = AtomicBoolean(false)

    // ------------------------------------------------------------- phone side

    /** Phone: asks every reachable watch for its log tail. */
    @JvmStatic
    fun request(maxKb: Int = DEFAULT_MAX_KB) {
        if (Applic.isWearable) return
        parts.clear()
        _state.value = State.Requesting
        // Nothing in the data layer reports "no node answered", so the request
        // arms its own timeout; a late tail after it still lands in the console.
        if (answerGeneration.compareAndSet(false, true)) {
            scheduleTimeout()
        }
        serve.execute {
            runCatching {
                val payload = encodeRequest(maxKb.coerceIn(1, MAX_MAX_KB))
                if (!MessageSender.sendSyncMessageAwait(WearMessagePath.SYNC2_LOGTAIL_REQ, payload, timeoutSeconds = 10L)) {
                    Log.w(LOG_ID, "logtail request could not leave: no wear transport")
                }
            }.onFailure { Log.stack(LOG_ID, "request", it) }
        }
    }

    private fun scheduleTimeout() {
        serve.schedule({
            if (answerGeneration.compareAndSet(true, false) && _state.value is State.Requesting) {
                _state.value = State.NoAnswer
            }
        }, ANSWER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    /** Phone: assembles one part; the final one publishes the tail. */
    @JvmStatic
    fun onPart(nodeId: String, data: ByteArray?) {
        if (Applic.isWearable) return
        val payload = decodePart(data) ?: run {
            Log.w(LOG_ID, "unusable logtail part from $nodeId")
            return
        }
        val builder = parts.getOrPut(nodeId) { StringBuilder() }
        builder.append(payload.text)
        if (!payload.final) return
        answerGeneration.set(false)
        parts.remove(nodeId)
        // A tail cut mid-file has a partial first line; the phone's own console
        // does the same with its in-file notice.
        val text = if (payload.truncated) builder.toString().lines().drop(1).joinToString("\n")
        else builder.toString()
        val received = State.Received(
            nodeId = nodeId,
            text = text,
            truncated = payload.truncated,
            bytes = text.toByteArray(StandardCharsets.UTF_8).size,
        )
        Log.i(LOG_ID, "watch log tail received from $nodeId: ${received.bytes} bytes")
        _state.value = received
    }

    internal data class Part(val final: Boolean, val truncated: Boolean, val text: String)

    internal fun decodePart(data: ByteArray?): Part? {
        if (data == null || data.size < PART_HEADER) return null
        if (data[0].toInt() != VERSION) return null
        val flags = data[1].toInt() and 0xFF
        return Part(
            final = flags and FLAG_FINAL != 0,
            truncated = flags and FLAG_TRUNCATED != 0,
            text = String(data, PART_HEADER, data.size - PART_HEADER, StandardCharsets.UTF_8),
        )
    }

    internal fun encodeRequest(maxKb: Int): ByteArray =
        ByteBuffer.allocate(3).put(VERSION.toByte()).putShort(maxKb.toShort()).array()

    internal fun decodeRequest(data: ByteArray?): Int? {
        if (data == null || data.size != 3) return null
        if (data[0].toInt() != VERSION) return null
        val maxKb = ByteBuffer.wrap(data, 1, 2).short.toInt()
        return maxKb.takeIf { it in 1..MAX_MAX_KB }
    }

    // ------------------------------------------------------------- watch side

    /** Watch: reads the tail and serves it back to the asking phone. */
    @JvmStatic
    fun onRequest(nodeId: String, data: ByteArray?) {
        if (!Applic.isWearable) return
        val maxKb = decodeRequest(data) ?: run {
            Log.w(LOG_ID, "unusable logtail request from $nodeId")
            return
        }
        serve.execute {
            runCatching { serveTail(nodeId, maxKb) }
                .onFailure { Log.stack(LOG_ID, "serveTail($nodeId)", it) }
        }
    }

    internal fun traceLogFile(): File? = Applic.app?.let { File(it.filesDir, "logs/trace.log") }

    /** The last [maxBytes] bytes of the log; empty when there is nothing to read. */
    internal fun readTail(file: File, maxBytes: Int): ByteArray {
        if (maxBytes <= 0) return ByteArray(0)
        val size = file.length()
        if (size <= 0L) return ByteArray(0)
        val start = (size - maxBytes).coerceAtLeast(0L)
        return RandomAccessFile(file, "r").use { handle ->
            handle.seek(start)
            val buffer = ByteArray((size - start).toInt())
            handle.readFully(buffer)
            buffer
        }
    }

    private fun serveTail(nodeId: String, maxKb: Int) {
        val file = traceLogFile()
        if (file == null || !file.exists() || file.length() == 0L) {
            // An empty final part is still an answer: it says the watch heard
            // the request and keeps no log, so the phone must not wait out its
            // timeout on it.
            sendFinal(nodeId, ByteArray(0), truncated = false)
            return
        }
        val content = readTail(file, maxKb * 1024)
        val truncated = content.size.toLong() < file.length()
        var offset = 0
        var index = 0
        while (offset < content.size) {
            val length = minOf(PART_BYTES, content.size - offset)
            val final = offset + length >= content.size
            val part = encodePart(content, offset, length, final, truncated && final)
            if (!MessageSender.sendToNodeAwait(nodeId, WearMessagePath.SYNC2_LOGTAIL, part, timeoutSeconds = 10L)) {
                Log.w(LOG_ID, "logtail part $index did not reach $nodeId; tail not served")
                return
            }
            offset += length
            index++
        }
        if (index == 0) sendFinal(nodeId, ByteArray(0), truncated = false)
    }

    private fun sendFinal(nodeId: String, content: ByteArray, truncated: Boolean) {
        MessageSender.sendToNodeAwait(
            nodeId,
            WearMessagePath.SYNC2_LOGTAIL,
            encodePart(content, 0, content.size, final = true, truncated = truncated),
            timeoutSeconds = 10L,
        )
    }

    internal fun encodePart(
        content: ByteArray,
        offset: Int,
        length: Int,
        final: Boolean,
        truncated: Boolean,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(PART_HEADER + length)
        buffer.put(VERSION.toByte())
        var flags = 0
        if (final) flags = flags or FLAG_FINAL
        if (truncated) flags = flags or FLAG_TRUNCATED
        buffer.put(flags.toByte())
        if (length > 0) buffer.put(content, offset, length)
        return buffer.array()
    }
}
