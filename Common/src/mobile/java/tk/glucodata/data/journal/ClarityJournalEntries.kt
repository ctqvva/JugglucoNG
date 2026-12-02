// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata.data.journal

import androidx.room.withTransaction
import kotlinx.coroutines.runBlocking
import tk.glucodata.Applic
import tk.glucodata.ClarityJournalBridge
import tk.glucodata.JournalEnabled
import tk.glucodata.Log
import tk.glucodata.data.HistoryDatabase

/**
 * Reads a consistent Room snapshot of Journal entries for native Dexcom Clarity uploads.
 *
 * Returns `null` when the Journal feature is disabled or the database cannot be read so
 * Clarity never treats an unavailable source as an empty inventory and deletes events.
 */
object ClarityJournalEntries : ClarityJournalBridge {
    private const val LOG_ID = "ClarityJournal"

    override fun isEnabled(): Boolean = try {
        val app = Applic.app ?: return false
        JournalEnabled.isOn(app)
    } catch (t: Throwable) {
        Log.e(LOG_ID, "isEnabled failed: ${t.javaClass.name}")
        false
    }

    override fun snapshot(sinceSeconds: Long): String? = try {
        val app = Applic.app ?: return null
        if (!JournalEnabled.isOn(app)) return null
        val sinceMillis = if (sinceSeconds <= 0L) 0L else {
            if (sinceSeconds > Long.MAX_VALUE / 1000L) Long.MAX_VALUE else sinceSeconds * 1000L
        }
        val db = HistoryDatabase.getInstance(app)
        val dao = db.journalDao()
        runBlocking {
            db.withTransaction {
                val olderKeys = dao.getEntryKeysBefore(sinceMillis)
                    .mapNotNull { ClarityJournalTransfer.stableKey(it.id, it.recoveryId) }
                val entries = dao.getEntriesSince(sinceMillis)
                val presets = if (entries.any { it.insulinPresetId != null }) {
                    dao.getInsulinPresets().associateBy { it.id }
                } else {
                    emptyMap()
                }
                ClarityJournalTransfer.encodeSnapshot(olderKeys, entries, presets)
            }
        }
    } catch (t: Throwable) {
        Log.e(LOG_ID, "snapshot failed: ${t.javaClass.name}")
        null
    }
}
