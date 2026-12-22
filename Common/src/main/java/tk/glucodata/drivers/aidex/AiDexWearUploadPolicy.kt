package tk.glucodata.drivers.aidex

/**
 * Which readings enter the optional Wear outbox: only those this device
 * received from the sensor itself and the native store accepted.
 *
 * Managed live readings carry directBle proof and origin LIVE. Broadcast-only
 * reception — the standalone fallback — has no managed link, so its origin
 * BROADCAST is admitted without one: the phone is gone in that mode, and the
 * offer() consumer only exists on a wear build anyway. Backfill (BOOTSTRAP,
 * HISTORY) stays out; the upload state machine admits it explicitly later.
 */
internal object AiDexWearUploadPolicy {
    fun shouldOffer(directBle: Boolean, origin: Int, nativeResult: Long?): Boolean =
        accepted(nativeResult) && when (origin) {
            AiDexSourceSample.LIVE -> directBle
            AiDexSourceSample.BROADCAST -> true
            else -> false
        }

    private fun accepted(nativeResult: Long?): Boolean =
        nativeResult != null && nativeResult != 0L && nativeResult != 1L
}
