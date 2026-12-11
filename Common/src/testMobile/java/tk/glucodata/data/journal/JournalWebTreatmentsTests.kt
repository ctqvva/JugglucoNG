package tk.glucodata.data.journal

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import tk.glucodata.WebTreatmentQuery
import java.nio.ByteBuffer

class JournalWebTreatmentsTests {
    private fun query(descending: Boolean = true, count: Int = 2) =
        WebTreatmentQuery(1000, 10000, count, descending, false, false, false, true, null)

    private fun row(id: String, date: Long, modified: Long = date) =
        JSONObject().put("identifier", id).put("date", date).put("srvModified", modified)

    private fun entry() = JournalEntryEntity(
        id = 5, timestamp = 2000, sensorSerial = null, entryType = JournalEntryType.INSULIN.storageValue,
        title = "Rapid insulin", note = "測試 💉", amount = 2f, glucoseValueMgDl = null,
        durationMinutes = null, intensity = null, insulinPresetId = null, source = "manual",
        sourceRecordId = null, recoveryId = "stable-id", createdAt = 2000, updatedAt = 3000
    )

    @Test
    fun mergesInBothDirectionsWithOneCombinedLimit() {
        val legacy = JSONArray().put(row("legacy", 4000, 4500)).put(row("older", 1500))
            .toString().toByteArray()
        val journal = listOf(row("journal", 3000, 8000), row("newest", 5000))
        for ((descending, expected) in listOf(
            true to listOf("newest", "legacy"), false to listOf("older", "journal")
        )) {
            val response = ByteBuffer.wrap(JournalWebTreatments.merge(legacy, journal, query(descending)))
            val modified = response.long
            val body = ByteArray(response.remaining()).also { response.get(it) }
            val rows = JSONArray(body.toString(Charsets.UTF_8))
            assertEquals(expected, (0 until rows.length()).map { rows.getJSONObject(it).getString("identifier") })
            assertEquals(if (descending) 5000L else 8000L, modified)
        }
    }

    @Test
    fun respectsTypeAndExclusiveEnd() {
        val insulin = row("insulin", 3000).put("insulin", 2).put("eventType", "Correction Bolus")
        assertTrue(JournalWebTreatments.matches(insulin, query().copy(insulin = true)))
        assertFalse(JournalWebTreatments.matches(insulin, query().copy(carbs = true)))
        assertFalse(JournalWebTreatments.matches(insulin, query().copy(endExclusiveMillis = 3000)))
        assertTrue(JournalWebTreatments.matches(insulin, query().copy(eventType = "Correction Bolus")))
        assertFalse(JournalWebTreatments.matches(insulin, query().copy(eventType = "Meal Bolus")))
    }

    @Test
    fun noteCandidatesIncludeBasalInsulinButExcludeAapsTempBasals() {
        val note = query().copy(eventType = "Note")
        assertEquals(listOf("note", "insulin"), JournalWebTreatments.candidateTypes(note))
        assertEquals(listOf("insulin"), JournalWebTreatments.candidateTypes(note.copy(insulin = true)))
        assertTrue(JournalWebTreatments.candidateTypes(note.copy(carbs = true)).isEmpty())
        assertTrue(JournalWebTreatments.candidateTypes(query().copy(insulin = true, carbs = true)).isEmpty())
        assertTrue(JournalWebTreatments.candidateTypes(query().copy(eventType = "Unknown")).isEmpty())
    }

    @Test
    fun rareEventUsesFullKeysetPagesAndDoesNotSkipTimestampTies() = runBlocking {
        // All 513 entries share one timestamp. Only the last one in each
        // traversal matches Note; count=1 must not trigger one query per row.
        val entries = (1L..513L).map { id -> entry().copy(id = id) }
        for (descending in listOf(false, true)) {
            val target = if (descending) 1L else 513L
            val cursors = mutableListOf<JournalWebTreatments.Cursor>()
            val documents = JournalWebTreatments.collectDocuments(
                query(descending, 1).copy(eventType = "Note"),
                loadPage = { cursor, limit ->
                    assertEquals(256, limit)
                    cursors.add(cursor)
                    val sorted = if (descending) entries.asReversed() else entries
                    sorted.filter {
                        if (descending) it.timestamp < cursor.timestamp ||
                            (it.timestamp == cursor.timestamp && it.id < cursor.id)
                        else it.timestamp > cursor.timestamp ||
                            (it.timestamp == cursor.timestamp && it.id > cursor.id)
                    }.take(limit)
                },
                serialize = { e ->
                    row(e.id.toString(), e.timestamp).put("eventType", if (e.id == target) "Note" else "Correction Bolus")
                }
            )
            assertEquals(3, cursors.size)
            assertEquals(listOf(if (descending) 258L else 256L, if (descending) 2L else 512L),
                cursors.drop(1).map { it.id })
            assertEquals(target.toString(), documents.single().getString("identifier"))
        }
    }

    @Test
    fun identicalDosesFromDifferentEntriesAreNotCollapsed() {
        val first = JournalWebTreatments.document(entry(), null, null, false, false)!!
        val second = JournalWebTreatments.document(entry().copy(id = 6, recoveryId = "other-id"), null, null, false, false)!!
        val response = ByteBuffer.wrap(JournalWebTreatments.merge("[]".toByteArray(), listOf(first, second), query()))
        response.long
        val bytes = ByteArray(response.remaining()).also { response.get(it) }
        val rows = JSONArray(bytes.toString(Charsets.UTF_8))
        assertEquals(2, rows.length())
        assertNotEquals(rows.getJSONObject(0).getString("_id"), rows.getJSONObject(1).getString("_id"))
    }

    @Test
    fun serializationUsesStableIdentityAndUtf8() {
        val original = entry()
        val first = JournalWebTreatments.document(original, null, null, false, true)!!
        val edited = JournalWebTreatments.document(original.copy(timestamp = 4000, amount = 3f, updatedAt = 5000),
            null, null, false, true)!!
        assertEquals(first.getString("identifier"), edited.getString("identifier"))
        assertEquals(4000L, edited.getLong("date"))
        assertEquals(3.0, edited.getDouble("insulin"), 0.0)
        assertEquals(5000L, edited.getLong("srvModified"))
        val response = ByteBuffer.wrap(JournalWebTreatments.merge("[]".toByteArray(), listOf(edited), query()))
        response.long
        val bytes = ByteArray(response.remaining()).also { response.get(it) }
        assertTrue(JSONArray(bytes.toString(Charsets.UTF_8)).getJSONObject(0).getString("notes").contains("測試 💉"))
    }
}
