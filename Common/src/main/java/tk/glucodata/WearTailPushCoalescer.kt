package tk.glucodata

/** Coalesce live history work without losing the source lanes or extending their freshness. */
internal class WearTailPushCoalescer(private val intervalMs: Long, private val maxBatch: Int) {
    init { require(maxBatch > 0) }
    data class Wake(val sensors: List<String>, val delayMs: Long? = null)
    private data class Offer(val serial: String, val wireSec: Long, var pendingUntil: Long)

    private val offers = LinkedHashMap<String, Offer>()
    private var nextAtMs = 0L
    private var wakeScheduled = false

    /** Returns the delay for a new executor task, or null when no new task is needed. */
    @Synchronized
    fun offer(sensor: String, sampleMs: Long, nowMs: Long, elapsedMs: Long, freshForMs: Long): Long? {
        if (sensor.isBlank() || !WearLiveTimeWindow.isFresh(sampleMs, nowMs, freshForMs)) return null
        val sampleSec = sampleMs / 1000L
        // The wire truncates milliseconds. A repeated callback for the same sample
        // must not schedule another tail, including an accepted clock-skewed end.
        // After a larger wall-clock rollback the prior end may be beyond the
        // live window; do not make that a permanent gate.
        val key = sensor.lowercase(java.util.Locale.ROOT)
        val previous = offers[key]?.wireSec
        if (previous != null && previous <= WearLiveTimeWindow.latestAllowedMs(nowMs) / 1000L &&
            sampleSec <= previous
        ) return null
        offers.remove(key)
        offers[key] = Offer(sensor, sampleSec, elapsedMs + freshForMs - (nowMs - sampleMs))
        if (offers.size > 32) offers.remove(offers.keys.first())
        return scheduleIfNeeded(elapsedMs)
    }

    private fun scheduleIfNeeded(elapsedMs: Long): Long? {
        if (wakeScheduled || offers.values.none { it.pendingUntil >= elapsedMs }) return null
        wakeScheduled = true
        return (nextAtMs - elapsedMs).coerceAtLeast(0L)
    }

    /** A deep history send may satisfy the pending tail between chunks. */
    @Synchronized
    fun takeReady(elapsedMs: Long): List<String> {
        if (elapsedMs < nextAtMs) return emptyList()
        val ready = offers.values.filter { it.pendingUntil >= elapsedMs }.take(maxBatch)
        if (ready.isEmpty()) return emptyList()
        ready.forEach { it.pendingUntil = -1L }
        nextAtMs = elapsedMs + intervalMs
        return ready.map { it.serial }
    }

    /** A scheduled task may find its tail already sent by an interleaved history transfer. */
    @Synchronized
    fun wake(elapsedMs: Long): Wake {
        wakeScheduled = false
        val ready = takeReady(elapsedMs)
        return Wake(ready, scheduleIfNeeded(elapsedMs))
    }

    @Synchronized
    fun lastOfferForTests(sensor: String): Long = offers[sensor.lowercase(java.util.Locale.ROOT)]?.wireSec ?: 0L

    @Synchronized
    fun clearForTests() {
        offers.clear()
        nextAtMs = 0L
        wakeScheduled = false
    }
}
