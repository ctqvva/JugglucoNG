package tk.glucodata

/**
 * Executor-confined retry for failed Wear estimate writes, not a second history
 * store. Only packets for the same sensor need to wait behind a failed write.
 */
internal class DeferredWearHistoryChunks(
    private val ingest: (ByteArray, String?) -> Boolean,
    private val replayFromPeer: () -> Unit,
    private val sameSensor: (String, String) -> Boolean = { a, b -> a == b },
    private val canReplayUnretained: () -> Boolean = { true },
    private val byteLimit: Int = 4 * 1024 * 1024,
) {
    private data class Chunk(val bytes: ByteArray, val peer: String?)
    private class Lane {
        val chunks = ArrayDeque<Chunk>()
        var needsReplay = false
    }

    private val lanes = LinkedHashMap<String, Lane>()
    private var pendingBytes = 0

    /** Returns false when this sensor needs another retry. */
    fun offer(sensor: String, bytes: ByteArray, peer: String?): Boolean {
        val key = if (sensor in lanes) sensor else lanes.keys.firstOrNull { sameSensor(it, sensor) } ?: sensor
        val lane = lanes[key] ?: run {
            if (ingest(bytes, peer)) return true
            Lane().also { lanes[key] = it }
        }
        // Keep a single budget across all lanes. After overflow, don't retain a
        // later packet ahead of the skipped range; request that range from the peer.
        if (!lane.needsReplay && bytes.size <= byteLimit - pendingBytes) {
            lane.chunks.addLast(Chunk(bytes, peer))
            pendingBytes += bytes.size
        } else {
            lane.needsReplay = true
        }
        return false
    }

    /** Must run while the aliases of this sensor still resolve to one another. */
    fun discardSensor(sensor: String) {
        val itr = lanes.iterator()
        while (itr.hasNext()) {
            val (key, lane) = itr.next()
            if (key != sensor && !sameSensor(key, sensor)) continue
            pendingBytes -= lane.chunks.sumOf { it.bytes.size }
            itr.remove()
        }
    }

    fun drain(): Boolean {
        var replay = false
        var unretainedReady: Boolean? = null
        val itr = lanes.iterator()
        while (itr.hasNext()) {
            val lane = itr.next().value
            val hadRetainedHead = lane.chunks.isNotEmpty()
            while (lane.chunks.isNotEmpty()) {
                val chunk = lane.chunks.first()
                if (!ingest(chunk.bytes, chunk.peer)) break
                lane.chunks.removeFirst()
                pendingBytes -= chunk.bytes.size
            }
            if (lane.chunks.isNotEmpty()) continue
            // A sensor whose very first blocked packet didn't fit has no retained
            // head to prove persistence recovered. Check once before requesting it.
            if (lane.needsReplay && !hadRetainedHead) {
                val ready = unretainedReady ?: canReplayUnretained().also { unretainedReady = it }
                if (!ready) continue
            }
            replay = replay || lane.needsReplay
            itr.remove()
        }
        if (replay) replayFromPeer()
        return lanes.isEmpty()
    }
}
