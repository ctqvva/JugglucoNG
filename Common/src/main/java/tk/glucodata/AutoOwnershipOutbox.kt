package tk.glucodata

/** An Auto ownership word is a latest-state message, not a queued history item.
 * Retain a separate delivery result for each discovered node/lane. Only a
 * changed word or an overdue heartbeat starts a bounded retry series; a failed
 * attempt must not consume the successful-send heartbeat. Transport success is
 * not peer acquisition evidence. The supplied worker is never the arbiter. */
internal class AutoOwnershipOutbox(
    private val now: () -> Long,
    private val schedule: (delayMs: Long, work: () -> Unit) -> Unit,
    private val send: (node: String, data: ByteArray) -> Boolean,
) {
    private data class Target(val node: String, val lane: String)
    private class Pending(val state: Pair<Boolean, Boolean>, var payload: ByteArray) {
        var attempts = 0
        var running = true
        var deliveredAt: Long? = null
    }
    private val entries = mutableMapOf<Target, Pending>()
    private val retryDelaysMs = longArrayOf(1_000L, 5_000L, 15_000L)

    @Synchronized fun retain(nodes: Set<String>, lanes: Set<String>) {
        entries.keys.removeAll { it.node !in nodes || it.lane !in lanes }
    }

    @Synchronized fun forgetNodes(nodes: Set<String>) {
        entries.keys.removeAll { it.node in nodes }
    }

    @Synchronized fun clear() { entries.clear() }

    @Synchronized fun offer(node: String, lane: String, state: Pair<Boolean, Boolean>, payload: ByteArray, heartbeatMs: Long) {
        val target = Target(node, lane)
        val previous = entries[target]
        if (previous?.state == state) {
            // Retry the latest timestamp even if the boolean did not change.
            previous.payload = payload
            if (previous.running || previous.deliveredAt?.let { now() - it in 0 until heartbeatMs } == true) return
        }
        val pending = Pending(state, payload)
        entries[target] = pending
        schedule(0) { deliver(target, pending) }
    }

    private fun deliver(target: Target, pending: Pending) {
        val payload = synchronized(this) {
            if (entries[target] !== pending) return
            pending.attempts++
            pending.payload
        }
        val sent = runCatching { send(target.node, payload) }.getOrDefault(false)
        synchronized(this) {
            if (entries[target] !== pending) return // superseded during the transport call
            if (sent) {
                pending.deliveredAt = now()
                pending.running = false
            } else {
                val delay = retryDelaysMs.getOrNull(pending.attempts - 1)
                if (delay == null) pending.running = false // next routine tick retries latest word
                else schedule(delay) { deliver(target, pending) }
            }
        }
    }
}
