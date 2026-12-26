package tk.glucodata

import java.nio.ByteBuffer
import java.util.UUID

/** A read-only query within the existing lease. It can recover a lost
 * advancing receipt, but neither a query nor its delivery extends the lease. */
internal class OwnershipLeaseCheck(private val nonce: () -> Long = { UUID.randomUUID().mostSignificantBits }) {
    data class Scope(val node: String, val generation: Long, val sample: Long, val until: Long,
        val recordedGeneration: Long? = null)
    data class Frame(val lane: String, val generation: Long, val baseline: Long, val token: Long, val answer: Long = 0L, val ageMs: Long = 0L)
    data class Plan(val checkAt: Long, val send: Frame? = null)
    private data class Pending(val scope: Scope, val query: Frame, val sentAt: Long)
    private val pending = mutableMapOf<String, Pending>()
    fun retain(keys: Set<String>) { pending.keys.retainAll(keys) }

    // One targeted round trip just before the hard deadline, never one per
    // normal sample: the next normal reading cancels the old scheduled check.
    fun plan(key: String, lane: String, scope: Scope?, now: Long): Plan {
        if (scope == null || scope.until <= now) {
            pending.remove(key)
            return Plan(now)
        }
        val at = scope.until - LEAD_MS
        if (at > now) {
            pending.remove(key)
            return Plan(at)
        }
        if (pending[key]?.scope == scope) return Plan(now)
        val query = Frame(lane, scope.generation, scope.sample, nonce())
        pending[key] = Pending(scope, query, now)
        return Plan(now, query)
    }

    /** The caller re-reads current route, retirement state and source evidence.
     * A late answer must never revive an expired, returned or superseded lease. */
    fun observedAt(key: String, node: String, frame: Frame, current: Scope?, now: Long, cadence: Long): Long? {
        val expected = pending[key] ?: return null
        if (current != expected.scope || now !in expected.sentAt until current.until || node != current.node ||
            frame.copy(answer = 0L, ageMs = 0L) != expected.query || frame.answer / 1000L <= current.sample / 1000L ||
            frame.ageMs !in 0L until cadence) return null
        // Sender and receiver boot clocks are unrelated. Backdate by the
        // sender's measured receipt age AND the entire round trip rather than
        // issuing a new full lease just because a delayed answer arrived now.
        val seen = expected.sentAt - frame.ageMs
        return seen.takeIf { it >= 0L && it > current.until - cadence && now - it in 0L until cadence }
    }

    companion object {
        const val LEAD_MS = 15_000L
        // Previous /sync2/own decoders accept version 1 only. They silently
        // ignore this optional v2 query; their fallback deadline is unchanged.
        private const val VERSION: Byte = 2
        fun encode(frame: Frame): ByteArray {
            val name = frame.lane.toByteArray(Charsets.UTF_8)
            return ByteBuffer.allocate(42 + name.size).put(VERSION).put(name.size.toByte()).put(name)
                .putLong(frame.generation).putLong(frame.baseline).putLong(frame.token).putLong(frame.answer).putLong(frame.ageMs).array()
        }
        fun decode(data: ByteArray?): Frame? {
            if (data == null || data.size !in 43..297 || data[0] != VERSION) return null
            val len = data[1].toInt() and 0xff
            if (len + 42 != data.size) return null
            val src = ByteBuffer.wrap(data, 2 + len, 40)
            val lane = data.copyOfRange(2, 2 + len).toString(Charsets.UTF_8)
            return Frame(lane, src.long, src.long, src.long, src.long, src.long).takeIf {
                it.generation >= 0L && it.baseline > 0L && it.ageMs >= 0L && ((it.answer == 0L && it.ageMs == 0L) || it.answer / 1000L > it.baseline / 1000L)
            }
        }
    }
}
