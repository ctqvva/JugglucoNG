package tk.glucodata.drivers.ottai

/**
 * Detects a stale or rotated BLE AES-ECB session key on Ottai live payloads.
 *
 * Android multiplexes multiple apps onto one physical BLE GATT link to the same sensor.
 * If another app (such as the vendor Ottai app) re-authenticates with the sensor, the
 * sensor rotates its active AES-128-ECB session key without disconnecting JugglucoNG.
 * Subsequent live notifications decrypt to random `dataNo` values (block 0) paired with
 * a constant garbage block 1 — which must neither disable `dataNoCeiling` nor be emitted
 * as glucose readings.
 */
internal class OttaiLiveSessionKeyMonitor(
    private val maxForwardJitter: Int = DEFAULT_MAX_FORWARD_JITTER,
    private val maxBackwardJitter: Int = MAX_BACKWARD_JITTER,
    private val staleKeyThreshold: Int = STALE_KEY_INCOHERENT_FRAMES,
) {
    internal enum class Verdict {
        /** Counter is consistent with the live stream (or corroborated after a real jump). */
        COHERENT,
        /** Counter jumped incoherently; hold off emitting this frame until corroborated. */
        INCOHERENT,
        /** Repeated incoherent jumps prove the BLE AES session key is stale/mismatched. */
        STALE_SESSION_KEY,
    }

    private var anchorDataNo: Int = -1
    private var anchorAtMs: Long = 0L
    private var pendingDataNo: Int = -1
    private var pendingAtMs: Long = 0L
    private var incoherentStreak: Int = 0

    @Synchronized
    fun resetForNewSession() {
        anchorDataNo = -1
        anchorAtMs = 0L
        pendingDataNo = -1
        pendingAtMs = 0L
        incoherentStreak = 0
    }

    @Synchronized
    fun observe(
        latestDataNo: Int,
        nowMs: Long,
        knownAcceptedDataNo: Int = -1,
        knownAcceptedAtMs: Long = 0L,
    ): Verdict {
        val refDataNo = if (anchorDataNo >= 0) anchorDataNo else knownAcceptedDataNo
        val refAtMs = if (anchorDataNo >= 0) anchorAtMs else knownAcceptedAtMs

        if (refDataNo < 0) {
            anchorDataNo = latestDataNo
            anchorAtMs = nowMs
            pendingDataNo = -1
            pendingAtMs = 0L
            incoherentStreak = 0
            return Verdict.COHERENT
        }

        if (isStepPlausible(refDataNo, refAtMs, latestDataNo, nowMs, minDelta = -maxBackwardJitter)) {
            anchorDataNo = latestDataNo
            anchorAtMs = nowMs
            pendingDataNo = -1
            pendingAtMs = 0L
            incoherentStreak = 0
            return Verdict.COHERENT
        }

        // An identical replay (for example a live poll re-reading the same corrupt buffer) is
        // neither independent corroboration nor a fresh incoherent frame.
        if (pendingDataNo >= 0 && latestDataNo == pendingDataNo) {
            return Verdict.INCOHERENT
        }

        // A genuinely re-indexed or resumed stream (for example a sensor counter reset to 0, 1, 2
        // or a large phone clock jump) disagrees with the old anchor once, then advances cleanly
        // on the next frame. Wrong-key AES-ECB decryptions scatter randomly across 0..65535.
        if (pendingDataNo >= 0 && isStepPlausible(pendingDataNo, pendingAtMs, latestDataNo, nowMs, minDelta = 1)) {
            anchorDataNo = latestDataNo
            anchorAtMs = nowMs
            pendingDataNo = -1
            pendingAtMs = 0L
            incoherentStreak = 0
            return Verdict.COHERENT
        }

        pendingDataNo = latestDataNo
        pendingAtMs = nowMs
        incoherentStreak++
        return if (incoherentStreak >= staleKeyThreshold) Verdict.STALE_SESSION_KEY else Verdict.INCOHERENT
    }

    private fun isStepPlausible(
        prevDataNo: Int,
        prevAtMs: Long,
        curDataNo: Int,
        nowMs: Long,
        minDelta: Int,
    ): Boolean {
        val delta = curDataNo - prevDataNo
        if (delta < minDelta) return false
        if (delta <= maxForwardJitter) return true
        if (prevAtMs <= 0L || nowMs <= prevAtMs) return false
        val elapsedMinutes = ((nowMs - prevAtMs) / RECORD_INTERVAL_MS)
        if (elapsedMinutes !in 1L..MAX_OFFLINE_ELAPSED_MINUTES) return false
        val expected = elapsedMinutes.toInt()
        return delta in (expected - maxForwardJitter)..(expected + maxForwardJitter)
    }

    companion object {
        private const val RECORD_INTERVAL_MS = 60_000L
        private const val MAX_OFFLINE_ELAPSED_MINUTES = 65_535L
        const val DEFAULT_MAX_FORWARD_JITTER = 120
        const val MAX_BACKWARD_JITTER = 15
        const val STALE_KEY_INCOHERENT_FRAMES = 3

        /**
         * Whether two consecutive ceiling-dropped frames agree on a plausible counter region.
         * A genuinely stale activeTime ceiling drops a coherent stream (N, N+1, N+2...);
         * wrong-key AES-ECB garbage jumps randomly across 0..65535 and must never disable the ceiling.
         */
        fun isCoherentCeilingDrop(
            previousDataNo: Int,
            currentDataNo: Int,
            live: Boolean,
            maxAhead: Int = DEFAULT_MAX_FORWARD_JITTER,
        ): Boolean {
            if (previousDataNo < 0) return true
            val delta = currentDataNo - previousDataNo
            return if (live) delta in 0..maxAhead else delta in -maxAhead..maxAhead
        }

        /** Bounded backoff before re-authenticating after repeated stale-key detections. */
        fun staleKeyReconnectDelayMs(attempt: Int): Long = when {
            attempt <= 1 -> 2_000L
            attempt == 2 -> 30_000L
            attempt == 3 -> 120_000L
            else -> 300_000L
        }

        /** Remaining monotonic backoff wait before automatic reconnect may run, or 0 if elapsed. */
        fun remainingBackoffMs(notBeforeElapsedMs: Long, nowElapsedMs: Long): Long =
            if (notBeforeElapsedMs > 0L && nowElapsedMs < notBeforeElapsedMs) {
                notBeforeElapsedMs - nowElapsedMs
            } else {
                0L
            }
    }
}
