// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata

/**
 * Registration seam for [ClarityJournalBridge].
 *
 * Keeps the JNI contract on [ClarityJournal] free of reflective class lookups so R8 can
 * safely minify mobile classes while still wiring the journal snapshot into native Clarity.
 */
object ClarityJournalAccess {
    private const val TAG = "ClarityJournal"

    @Volatile
    private var bridge: ClarityJournalBridge? = null

    @JvmStatic
    fun register(bridge: ClarityJournalBridge) {
        this.bridge = bridge
    }

    /** Registration-completeness check (verified by BridgeRegistrationTest). */
    @JvmStatic
    fun isRegistered(): Boolean = bridge != null

    @JvmStatic
    fun isEnabled(): Boolean =
        runCatching { bridge?.isEnabled() }
            .onFailure { Log.e(TAG, "isEnabled failed: ${it.javaClass.name}") }
            .getOrNull() ?: false

    @JvmStatic
    fun snapshot(sinceSeconds: Long): String? =
        runCatching { bridge?.snapshot(sinceSeconds) }
            .onFailure { Log.e(TAG, "snapshot failed: ${it.javaClass.name}") }
            .getOrNull()
}
