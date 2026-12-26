package tk.glucodata

/** A bounded trailing-edge throttle for live tail requests. A tail covers all lanes. */
internal class WearTailPushCoalescer(private val intervalMs: Long) {
    data class Wake(val send: Boolean, val delayMs: Long? = null)

    private val offeredWireSeconds = LinkedHashMap<String, Long>()
    private var nextAtMs = 0L
    private var pendingUntilMs = -1L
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
        val previous = offeredWireSeconds[sensor]
        if (previous != null && previous <= WearLiveTimeWindow.latestAllowedMs(nowMs) / 1000L &&
            sampleSec <= previous
        ) return null
        offeredWireSeconds.remove(sensor)
        offeredWireSeconds[sensor] = sampleSec
        if (offeredWireSeconds.size > 32) offeredWireSeconds.remove(offeredWireSeconds.keys.first())
        pendingUntilMs = maxOf(pendingUntilMs, elapsedMs + freshForMs - (nowMs - sampleMs))
        return scheduleIfNeeded(elapsedMs)
    }

    private fun scheduleIfNeeded(elapsedMs: Long): Long? {
        if (wakeScheduled || pendingUntilMs < elapsedMs) return null
        wakeScheduled = true
        return (nextAtMs - elapsedMs).coerceAtLeast(0L)
    }

    /** A deep history send may satisfy the pending tail between chunks. */
    @Synchronized
    fun takeReady(elapsedMs: Long): Boolean {
        if (pendingUntilMs < elapsedMs) {
            pendingUntilMs = -1L
            return false
        }
        if (elapsedMs < nextAtMs) return false
        pendingUntilMs = -1L
        nextAtMs = elapsedMs + intervalMs
        return true
    }

    /** A scheduled task may find its tail already sent by an interleaved history transfer. */
    @Synchronized
    fun wake(elapsedMs: Long): Wake {
        wakeScheduled = false
        if (takeReady(elapsedMs)) return Wake(send = true)
        return Wake(send = false, delayMs = scheduleIfNeeded(elapsedMs))
    }

    @Synchronized
    fun lastOfferForTests(sensor: String): Long = offeredWireSeconds[sensor] ?: 0L

    @Synchronized
    fun clearForTests() {
        offeredWireSeconds.clear()
        nextAtMs = 0L
        pendingUntilMs = -1L
        wakeScheduled = false
    }
}
