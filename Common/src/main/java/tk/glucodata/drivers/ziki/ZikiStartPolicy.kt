// ZikiStartPolicy.kt — which of the two start-time estimates to trust.
//
// Flash can contain factory/pre-activation samples, so a start derived from the
// flash count alone may be weeks too old. The live index counts the active
// session. Both estimates are candidates; the policy keeps the later plausible
// one so a reconnect cannot walk the date backwards.

package tk.glucodata.drivers.ziki

object ZikiStartPolicy {
    private const val HOUR_MS = 60L * 60L * 1000L
    private const val LIFETIME_MS =
        ZikiConstants.SENSOR_LIFETIME_DAYS * 24L * HOUR_MS

    /**
     * Returns [candidateMs] when it should replace the stored start, or null when
     * it is implausible or older than the estimate already stored.
     *
     * A candidate derived from the live index is authoritative: the index counts
     * minutes of actual wear, so it may legitimately sit outside the rated 15-day
     * window when a patch outlives its rating, and it always replaces an earlier
     * (e.g. inflated flash-derived) estimate. Flash-derived candidates still obey
     * the lifetime window and the later-wins rule.
     */
    fun selectStartMs(
        storedStartMs: Long,
        candidateMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        fromLiveIndex: Boolean = false,
    ): Long? {
        if (candidateMs <= 0L) return null
        if (!fromLiveIndex && nowMs > 0L && candidateMs < nowMs - LIFETIME_MS) return null
        if (!fromLiveIndex &&
            storedStartMs > 0L &&
            candidateMs <= storedStartMs + HOUR_MS
        ) {
            return null
        }
        return candidateMs
    }

    fun lifetimeMs(): Long = LIFETIME_MS
}
