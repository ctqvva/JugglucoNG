package tk.glucodata

/**
 * Ordered, executor-confined retry for a failed estimate write, not a second
 * history store. Later packets must not advance native history ahead of it.
 */
internal class DeferredWearHistoryChunks(
    private val ingest: (ByteArray, String?) -> Boolean,
    private val replayFromPeer: () -> Unit,
    private val byteLimit: Int = 4 * 1024 * 1024,
) {
    private data class Chunk(val bytes: ByteArray, val peer: String?)
    private val pending = ArrayDeque<Chunk>()
    private var pendingBytes = 0
    private var needsPeerReplay = false

    /** Returns false when a retry is needed. */
    fun offer(bytes: ByteArray, peer: String?): Boolean {
        if (pending.isEmpty() && ingest(bytes, peer)) return true
        // Always retain the first blocked packet; it gates advancement. If a
        // long outage exceeds the budget, ask again through the normal peer
        // protocol only after recovering all retained packets.
        if (pending.isEmpty() || (!needsPeerReplay && bytes.size <= byteLimit - pendingBytes)) {
            pending.addLast(Chunk(bytes, peer))
            pendingBytes += bytes.size
        } else {
            needsPeerReplay = true
        }
        return false
    }

    fun drain(): Boolean {
        while (pending.isNotEmpty()) {
            val chunk = pending.first()
            if (!ingest(chunk.bytes, chunk.peer)) return false
            pending.removeFirst()
            pendingBytes -= chunk.bytes.size
        }
        if (needsPeerReplay) {
            needsPeerReplay = false
            replayFromPeer()
        }
        return true
    }
}
