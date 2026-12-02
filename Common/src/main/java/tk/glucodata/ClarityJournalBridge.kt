// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata

/**
 * Mobile-only bridge that supplies Dexcom Clarity with a snapshot of the Room Journal.
 *
 * Registered from mobile `Specific.registerBridges`; wear builds register nothing so
 * [ClarityJournalAccess.snapshot] returns `null` (absent source — never treated as an
 * empty inventory).
 */
interface ClarityJournalBridge {
    /**
     * Returns an ASCII JSON snapshot `{"ids":[...],"events":[...]}` of journal entries at
     * or after [sinceSeconds] (epoch seconds) together with the complete set of retained
     * journal entry IDs, or `null` if the journal is disabled or unavailable.
     */
    fun snapshot(sinceSeconds: Long): String?
}
