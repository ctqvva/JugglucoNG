package tk.glucodata

import java.util.concurrent.ConcurrentHashMap

/**
 * Process-local connection gate for sensors deliberately released to a peer.
 *
 * The driver pause bit is user-facing state and can be cleared by UI or driver
 * recovery code. Ownership release is a different contract: until arbitration
 * resumes the sensor, every path towards connectGatt must remain closed.
 */
internal class SensorOwnershipReleaseState(
    private val keyOf: (String) -> String,
) {
    private val released = ConcurrentHashMap<String, Boolean>()

    fun release(serial: String) = releaseKey(keyOf(serial))
    fun resume(serial: String) = resumeKey(keyOf(serial))
    fun isReleased(serial: String): Boolean = isReleasedKey(keyOf(serial))

    // Receipt acceptance computes canonical identity before acquiring its
    // short transition lock, so it never calls driver/registry code under it.
    fun releaseKey(key: String) { released[key] = true }
    fun resumeKey(key: String) { released.remove(key) }
    fun isReleasedKey(key: String): Boolean = released[key] == true

    fun releasedSerials(): Set<String> = released.keys.toSet()
}
