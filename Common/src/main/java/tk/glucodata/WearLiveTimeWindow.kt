package tk.glucodata

/** Allow ordinary peer/sensor clock drift without making future history a live reading. */
internal object WearLiveTimeWindow {
    private const val FUTURE_SKEW_MS = 15_000L

    fun latestAllowedMs(nowMs: Long): Long = nowMs + FUTURE_SKEW_MS

    fun isFresh(sampleMs: Long, nowMs: Long, freshForMs: Long): Boolean =
        sampleMs > 0L && freshForMs > 0L && nowMs - sampleMs in -FUTURE_SKEW_MS..freshForMs
}
