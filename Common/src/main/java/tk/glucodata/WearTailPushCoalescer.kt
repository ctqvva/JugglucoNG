package tk.glucodata

/** Coalesce live history work without losing the source lanes or extending their freshness. */
internal class WearTailPushCoalescer(private val intervalMs: Long, private val maxBatch: Int) {
    init { require(maxBatch > 0) }
    // Distinct attempt identity also fences completion against a replaced wire
    // generation (including a lower second accepted after wall-clock correction).
    class Attempt internal constructor(val serial: String, val wireSec: Long, val includeRoster: Boolean)
    data class Wake(val attempts: List<Attempt>, val delayMs: Long? = null) {
        val sensors: List<String> get() = attempts.map { it.serial }
    }
    private class Offer(val serial: String, val wireSec: Long, val deadline: Long) {
        var pending = true
        var includeRoster = true
        var inFlight: Attempt? = null
    }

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
        val previous = offers[key]
        if (previous != null && previous.wireSec <= WearLiveTimeWindow.latestAllowedMs(nowMs) / 1000L &&
            sampleSec <= previous.wireSec
        ) return null
        val replacement = Offer(sensor, sampleSec, elapsedMs + freshForMs - (nowMs - sampleMs))
        if (previous != null && previous.deadline >= elapsedMs && (previous.pending || previous.inFlight != null)) {
            // A newer reading supersedes the wire generation, not its place
            // in the queue. Otherwise a fast sensor can perpetually displace
            // another active lane before the latter reaches the radio.
            replacement.includeRoster = previous.includeRoster
        } else {
            offers.remove(key)
        }
        offers[key] = replacement
        if (offers.size > 32) offers.remove(offers.keys.first())
        return scheduleIfNeeded(elapsedMs)
    }

    private fun scheduleIfNeeded(elapsedMs: Long): Long? {
        val at = maxOf(nextAtMs, elapsedMs)
        if (wakeScheduled || offers.values.none { it.pending && it.deadline >= at }) return null
        wakeScheduled = true
        return (nextAtMs - elapsedMs).coerceAtLeast(0L)
    }

    /** A deep history send may satisfy the pending tail between chunks. */
    @Synchronized
    fun takeReady(elapsedMs: Long): List<Attempt> {
        if (elapsedMs < nextAtMs) return emptyList()
        val ready = offers.values.filter { it.pending && it.deadline >= elapsedMs }.take(maxBatch)
        if (ready.isEmpty()) return emptyList()
        nextAtMs = elapsedMs + intervalMs
        return ready.map {
            it.pending = false
            Attempt(it.serial, it.wireSec, it.includeRoster).also { attempt -> it.inFlight = attempt }
        }
    }

    @Synchronized
    fun isCurrent(attempt: Attempt, elapsedMs: Long): Boolean =
        offers[attempt.serial.lowercase(java.util.Locale.ROOT)]?.let {
            it.inFlight === attempt && it.deadline >= elapsedMs
        } == true

    /** Rotate a lane only when its exact current generation reaches service.
     * Reserving primary capacity must not count an omitted lane as attempted. */
    @Synchronized
    fun beginTransport(attempt: Attempt, elapsedMs: Long): Boolean {
        val key = attempt.serial.lowercase(java.util.Locale.ROOT)
        val item = offers[key] ?: return false
        if (item.inFlight !== attempt || item.deadline < elapsedMs) return false
        offers.remove(key)
        offers[key] = item
        return true
    }

    /**
     * Completion is a transport result, never a peer storage acknowledgement.
     * Retain unsent lanes until their original deadline. Duplicates cannot
     * extend it, and an old attempt cannot clear a newer accepted sample.
     */
    @Synchronized
    fun complete(
        attempted: List<Attempt>, settled: Set<Attempt>, rosterServed: Boolean, elapsedMs: Long,
    ): Long? {
        attempted.forEach { attempt ->
            val key = attempt.serial.lowercase(java.util.Locale.ROOT)
            val item = offers[key] ?: return@forEach
            if (item.inFlight !== attempt) return@forEach
            item.inFlight = null
            if (attempt !in settled && item.deadline >= elapsedMs) {
                item.pending = true
                item.includeRoster = item.includeRoster && !rosterServed
            }
        }
        return scheduleIfNeeded(elapsedMs)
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
