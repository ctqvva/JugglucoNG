package tk.glucodata.data.journal

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import tk.glucodata.Applic
import tk.glucodata.WebTreatmentQuery
import tk.glucodata.data.HistoryDatabase
import java.nio.ByteBuffer
import java.util.UUID

/** Read-only projection of the journal onto the local Nightscout-compatible server. */
internal object JournalWebTreatments {
    private const val PAGE_SIZE = 256
    private const val MAX_COUNT = 100_000

    // Called only by an authenticated native server worker, never on a UI or BLE thread.
    // Read the database on demand so additions, edits and deletions don't depend on CGM updates.
    fun read(legacy: ByteArray, query: WebTreatmentQuery): ByteArray? {
        val app = Applic.app ?: return null
        val prefs = app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("dashboard_journal_enabled", true)) return null
        if (query.count <= 0 || query.startMillis >= query.endExclusiveMillis) return null
        require(query.count <= MAX_COUNT)
        if (query.carbs && query.insulin) return null
        // Known Nightscout event names narrow the SQL scan before serializing.
        val eventEntryType = when (query.eventType) {
            null, "Note" -> null // A basal injection can also serialize as Note.
            "Correction Bolus" -> JournalEntryType.INSULIN.storageValue
            "Carb Correction", "Meal Bolus" -> JournalEntryType.CARBS.storageValue
            "BG Check" -> JournalEntryType.FINGERSTICK.storageValue
            "Exercise" -> JournalEntryType.ACTIVITY.storageValue
            "Temp Basal" -> JournalEntryType.TEMP_BASAL.storageValue
            else -> return null
        }

        return runBlocking(Dispatchers.IO) {
            val database = HistoryDatabase.getInstance(app)
            val documents = database.withTransaction {
                val dao = database.journalDao()
                val presets = dao.getInsulinPresets().associateBy { it.id }
                val foods = dao.getFoods().associateBy { it.id }
                val type = when {
                    query.carbs -> JournalEntryType.CARBS.storageValue
                    query.insulin -> JournalEntryType.INSULIN.storageValue
                    else -> eventEntryType
                }
                val result = ArrayList<JSONObject>()
                var offset = 0
                while (result.size < query.count) {
                    val limit = minOf(PAGE_SIZE, query.count - result.size)
                    val page = if (query.descending) {
                        dao.getWebTreatmentsNewest(query.startMillis, query.endExclusiveMillis, type, limit, offset)
                    } else {
                        dao.getWebTreatmentsOldest(query.startMillis, query.endExclusiveMillis, type, limit, offset)
                    }
                    if (page.isEmpty()) break
                    for (entry in page) {
                        val document = document(
                            entry, entry.insulinPresetId?.let { presets[it] }, entry.foodId?.let { foods[it] },
                            query.useMmol, query.useV3
                        ) ?: continue
                        if (matches(document, query)) result.add(document)
                    }
                    offset += page.size
                    if (page.size < limit) break
                }
                result
            }
            if (documents.isEmpty()) null else merge(legacy, documents, query)
        }
    }

    /** Stable across timestamp/amount edits and, where available, backup and Clone recovery. */
    internal fun identifier(entry: JournalEntryEntity): String {
        val identity = entry.recoveryId?.takeIf { it.isNotBlank() } ?: "local:${entry.id}"
        return UUID.nameUUIDFromBytes("glucy:local-treatment:$identity".toByteArray(Charsets.UTF_8)).toString()
    }

    internal fun document(
        entry: JournalEntryEntity,
        preset: JournalInsulinPresetEntity?,
        food: JournalFoodEntity?,
        useMmol: Boolean,
        useV3: Boolean
    ): JSONObject? {
        // Use the Nightscout serializer, including its basal-injection policy, instead
        // of presenting a long-acting injection as a rapid correction bolus.
        val json = JournalTreatmentTransfer.buildNightscoutTreatmentJson(entry, preset, food, useMmol)
            ?: return null
        val id = identifier(entry)
        json.put("_id", id)
        if (useV3) {
            json.put("identifier", id)
            json.put("srvCreated", entry.createdAt.takeIf { it > 0 } ?: entry.timestamp)
            json.put("srvModified", entry.updatedAt.takeIf { it > 0 } ?: entry.timestamp)
        }
        return json
    }

    internal fun matches(document: JSONObject, query: WebTreatmentQuery): Boolean {
        val time = document.optLong("date")
        return time >= query.startMillis && time < query.endExclusiveMillis &&
            (!query.carbs || !document.isNull("carbs")) &&
            (!query.insulin || !document.isNull("insulin")) &&
            (query.eventType == null || document.optString("eventType") == query.eventType)
    }

    /**
     * Both stores are read separately; do not mirror journal rows into native amounts.
     * Do not guess equivalence by timestamp or dose: two equal doses may be real.
     * The final limit applies to the combined, globally sorted result.
     */
    internal fun merge(legacy: ByteArray, journal: List<JSONObject>, query: WebTreatmentQuery): ByteArray {
        val nativeRows = JSONArray(legacy.toString(Charsets.UTF_8))
        val combined = ArrayList<JSONObject>(nativeRows.length() + journal.size)
        for (index in 0 until nativeRows.length()) combined.add(nativeRows.getJSONObject(index))
        combined.addAll(journal)
        val sorted = if (query.descending) combined.sortedByDescending { it.optLong("date") }
            else combined.sortedBy { it.optLong("date") }
        val result = JSONArray()
        var modified = 0L
        sorted.take(query.count).forEach {
            result.put(it)
            modified = maxOf(modified, it.optLong("srvModified", it.optLong("date")))
        }
        val body = result.toString().toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(Long.SIZE_BYTES + body.size).putLong(modified).put(body).array()
    }
}
