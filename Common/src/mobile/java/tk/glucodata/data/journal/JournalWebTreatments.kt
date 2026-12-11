package tk.glucodata.data.journal

import android.content.Context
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
        val types = candidateTypes(query)
        if (types.isEmpty()) return null

        return runBlocking(Dispatchers.IO) {
            val dao = HistoryDatabase.getInstance(app).journalDao()
            val presets = dao.getInsulinPresets().associateBy { it.id }
            val foods = dao.getFoods().associateBy { it.id }
            // Each SELECT has its own short read lifetime. Do not hold Room's
            // transaction executor (also used for glucose writes) across pages
            // or JSON serialization. A multi-page read is best-effort while
            // entries are edited; the next poll sees the current database.
            val documents = collectDocuments(
                query,
                loadPage = { cursor, limit ->
                    if (query.descending) {
                        dao.getWebTreatmentsNewest(
                            query.startMillis, query.endExclusiveMillis, types, cursor.timestamp, cursor.id, limit
                        )
                    } else {
                        dao.getWebTreatmentsOldest(
                            query.startMillis, query.endExclusiveMillis, types, cursor.timestamp, cursor.id, limit
                        )
                    }
                },
                serialize = { entry ->
                    document(
                        entry, entry.insulinPresetId?.let { presets[it] }, entry.foodId?.let { foods[it] },
                        query.useMmol, query.useV3
                    )
                }
            )
            if (documents.isEmpty()) null else merge(legacy, documents, query)
        }
    }

    /** Narrow candidate rows in SQL; the serializer is still the final event-type authority. */
    internal fun candidateTypes(query: WebTreatmentQuery): List<String> {
        val eventTypes = when (query.eventType) {
            null -> JournalEntryType.entries
            "Note" -> listOf(JournalEntryType.NOTE, JournalEntryType.INSULIN) // Basal injections are Notes.
            "Correction Bolus" -> listOf(JournalEntryType.INSULIN)
            "Carb Correction", "Meal Bolus" -> listOf(JournalEntryType.CARBS)
            "BG Check" -> listOf(JournalEntryType.FINGERSTICK)
            "Exercise" -> listOf(JournalEntryType.ACTIVITY)
            "Temp Basal" -> listOf(JournalEntryType.TEMP_BASAL)
            else -> emptyList()
        }
        return eventTypes.filter {
            (!query.carbs || it == JournalEntryType.CARBS) &&
                (!query.insulin || it == JournalEntryType.INSULIN)
        }.map { it.storageValue }
    }

    internal data class Cursor(val timestamp: Long, val id: Long)

    /**
     * Keyset pagination, with a fixed page size even when most candidates are
     * rejected by serialization. Including the ID avoids skipping entries
     * with identical timestamps. An edit moving a row across the cursor must
     * not make the same local entry appear twice in a single response.
     */
    internal suspend fun collectDocuments(
        query: WebTreatmentQuery,
        loadPage: suspend (Cursor, Int) -> List<JournalEntryEntity>,
        serialize: (JournalEntryEntity) -> JSONObject?
    ): List<JSONObject> {
        val result = ArrayList<JSONObject>()
        val seen = HashSet<Long>()
        var cursor = if (query.descending) Cursor(query.endExclusiveMillis, Long.MIN_VALUE)
            else Cursor(query.startMillis, Long.MIN_VALUE)
        val pageSize = if (query.eventType != null || query.carbs || query.insulin) PAGE_SIZE
            else minOf(PAGE_SIZE, maxOf(32, query.count))

        while (result.size < query.count) {
            val page = loadPage(cursor, pageSize)
            if (page.isEmpty()) break
            for (entry in page) {
                val document = serialize(entry) ?: continue
                if (matches(document, query) && seen.add(entry.id)) {
                    result.add(document)
                    if (result.size == query.count) return result
                }
            }
            if (page.size < pageSize) break
            val last = page.last()
            cursor = Cursor(last.timestamp, last.id)
        }
        return result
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
