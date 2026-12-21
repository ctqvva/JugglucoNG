package tk.glucodata.data

import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.Executor
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.data.food.FoodLibrary
import tk.glucodata.data.food.FoodLibraryDatabase
import tk.glucodata.data.food.FoodRestoreRecovery
import tk.glucodata.data.journal.JournalEntryEntity
import tk.glucodata.data.food.recordFoodRestoreCommit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class SettingsJournalRestoreTests {
    private lateinit var context: Context
    private lateinit var history: HistoryDatabase
    private lateinit var foods: FoodLibraryDatabase
    private val journal get() = history.journalDao()
    private val details get() = foods.foodDetailsDao()

    @Volatile
    private var onHistoryQuery: ((String) -> Unit)? = null

    @Before
    fun open() = runBlocking {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        history = Room.inMemoryDatabaseBuilder(context, HistoryDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryCallback(RoomDatabase.QueryCallback { sql, _ -> onHistoryQuery?.invoke(sql) }, Executor { it.run() })
            .build()
        foods = Room.inMemoryDatabaseBuilder(context, FoodLibraryDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        setSingleton(HistoryDatabase::class.java, "INSTANCE", history)
        setSingleton(FoodLibraryDatabase::class.java, "instance", foods)
        SettingsExporter.importPayload(context, payload(10)).getOrThrow()
        Unit
    }

    @After
    fun close() {
        setSingleton(HistoryDatabase::class.java, "INSTANCE", null)
        setSingleton(FoodLibraryDatabase::class.java, "instance", null)
        history.close()
        foods.close()
    }

    @Test
    fun malformedJournalIsRejectedBeforeAnySettingsOrJournalWrites() = runBlocking {
        val before = snapshot()
        val prefs = context.getSharedPreferences("restore_test", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putBoolean("preserve", true).commit())
        val backup = payload(20)
        backup.getJSONObject("journalData").getJSONArray("entries").put("malformed record")

        assertTrue(runCatching { SettingsExporter.validatePayload(backup) }.isFailure)
        val file = File.createTempFile("settings-restore", ".json", context.cacheDir)
        try {
            file.writeText(backup.toString())
            assertTrue(SettingsExporter.importFromJson(context, Uri.fromFile(file)).isFailure)
        } finally {
            file.delete()
        }
        assertEquals(before, snapshot())
        assertTrue(prefs.getBoolean("preserve", false))
    }

    @Test
    fun malformedOptionalFieldsAndDuplicateIdentityAreRejected() = runBlocking {
        val before = snapshot()
        val invalidJournals: List<(JSONObject) -> Unit> = listOf(
            { it.getJSONArray("entries").getJSONObject(0).put("amount", "invalid") },
            { it.put("cloneTombstones", JSONObject()) },
            { it.getJSONArray("foodDetails").getJSONObject(0).put("foodId", 0) },
            { it.getJSONArray("entries").put(entry(21).put("sourceRecordId", "entry-20")) }
        )
        for (makeInvalid in invalidJournals) {
            val backup = payload(20)
            makeInvalid(backup.getJSONObject("journalData"))
            assertTrue(SettingsExporter.importPayload(context, backup).isFailure)
            assertEquals(before, snapshot())
        }
    }

    @Test
    fun insertionFailureRollsBackAllJournalTablesAndFoodDetails() = runBlocking {
        val before = snapshot()
        val prefs = context.getSharedPreferences("restore_test", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putString("value", "before").commit())
        val native = File(context.filesDir, "settings.dat").apply { writeText("before") }
        history.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER fail_entry_insert BEFORE INSERT ON journal_entries WHEN NEW.id = 21
            BEGIN SELECT RAISE(ABORT, 'journal insert failed'); END
            """.trimIndent()
        )
        val backup = payloadWithSettings(20)
        backup.getJSONObject("journalData").getJSONArray("entries").put(entry(21))

        val failure = SettingsExporter.importPayload(context, backup).exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("journal insert failed"))
        assertEquals(before, snapshot())
        assertEquals("before", prefs.getString("value", null))
        assertEquals("before", native.readText())
        assertFalse(hasStagedRestore())
    }

    @Test
    fun cancellationAfterDeletingEntriesCompletesTheEntireWritePhase() = runBlocking {
        val restoring = async(start = CoroutineStart.LAZY) { SettingsExporter.importPayload(context, payloadWithSettings(20)) }
        onHistoryQuery = { sql ->
            // The preceding entry delete has executed when Room issues the preset delete.
            if (sql == "DELETE FROM journal_insulin_presets") restoring.cancel()
        }
        restoring.join()
        onHistoryQuery = null

        assertTrue(restoring.isCancelled)
        assertEquals(20L, journal.getEntries().single().id)
        assertEquals(20L, journal.getInsulinPresets().single().id)
        assertEquals(120L, journal.getCloneJournalTombstones().single().entryId)
        assertEquals(20L, journal.getFoods().single().id)
        assertEquals(20L, details.getAll().single().foodId)
        assertEquals("after", context.getSharedPreferences("restore_test", Context.MODE_PRIVATE).getString("value", null))
        assertEquals("after", File(context.filesDir, "settings.dat").readText())
        assertFalse(hasStagedRestore())
    }

    @Test
    fun foodDetailsFailureLeavesExistingJournalAndFoodLibraryIntact() = runBlocking {
        val before = snapshot()
        foods.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER fail_food_insert BEFORE INSERT ON food_details WHEN NEW.foodId = 20
            BEGIN SELECT RAISE(ABORT, 'food details insert failed'); END
            """.trimIndent()
        )

        val failure = SettingsExporter.importPayload(context, payload(20)).exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("food details insert failed"))
        assertEquals(before, snapshot())
        assertFalse(hasStagedRestore())
    }

    @Test
    fun successfulRestoreCompletesBothDatabasesAndLegacyRestoreKeepsFoods() = runBlocking {
        val summary = SettingsExporter.importPayload(context, payload(20)).getOrThrow()
        assertEquals(1, summary.journalEntries)
        assertEquals(1, summary.journalInsulinPresets)
        assertEquals(1, summary.journalFoods)
        assertEquals(20L, journal.getEntries().single().id)
        assertEquals(20L, journal.getInsulinPresets().single().id)
        assertEquals(120L, journal.getCloneJournalTombstones().single().entryId)
        assertEquals(20L, journal.getFoods().single().id)
        assertEquals(20L, details.getAll().single().foodId)
        assertFalse(hasStagedRestore())

        val legacy = payload(30).put("schemaVersion", 2)
        legacy.getJSONObject("journalData").apply {
            remove("foods")
            remove("foodDetails")
            remove("cloneTombstones")
        }
        assertEquals(0, SettingsExporter.importPayload(context, legacy).getOrThrow().journalFoods)
        assertEquals(30L, journal.getEntries().single().id)
        assertEquals(20L, journal.getFoods().single().id)
        assertEquals(20L, details.getAll().single().foodId)
    }

    @Test
    fun interruptedRestoreRecoversFromTheDurableJournalCommit() = runBlocking {
        // Preserve the exact previously stored values, including legacy portion shorthand.
        val original = details.getAll().single().copy(portions = "piece:100:original")
        details.upsert(original)
        val replacement = original.copy(referenceGrams = 200f)
        val recovery = FoodRestoreRecovery(history, foods)

        recovery.stage("before-commit", listOf(replacement))
        assertEquals(listOf(original), FoodLibrary(history, foods).snapshot().second)
        assertFalse(hasStagedRestore())

        recovery.stage("after-commit", listOf(replacement))
        history.withTransaction {
            // The core food rows can be identical before and after a successful restore.
            history.recordFoodRestoreCommit("after-commit")
        }
        val (rows, recoveredDetails) = FoodLibrary(history, foods).snapshot()
        assertEquals(10L, rows.single().id)
        assertEquals(listOf(replacement), recoveredDetails)
        assertFalse(hasStagedRestore())
    }

    @Test
    fun deeplyNestedBackupReturnsFailureWithoutWriting() = runBlocking {
        val before = snapshot()
        val file = File.createTempFile("settings-restore", ".json", context.cacheDir)
        try {
            file.writeText("{\"data\":" + "[".repeat(200_000) + "0" + "]".repeat(200_000) + "}")
            assertTrue(SettingsExporter.importFromJson(context, Uri.fromFile(file)).isFailure)
            assertEquals(before, snapshot())
        } finally {
            file.delete()
        }
    }

    @Test
    fun interruptedRestoreKeepsReleasedRoomVersionsAndCanReopenBothFiles() = runBlocking {
        val historyName = "restore-compatibility-history.db"
        val foodName = "restore-compatibility-food.db"
        suspend fun withDatabases(block: suspend (HistoryDatabase, FoodLibraryDatabase) -> Unit) {
            val fileHistory = Room.databaseBuilder(context, HistoryDatabase::class.java, historyName)
                .allowMainThreadQueries().build()
            val fileFood = Room.databaseBuilder(context, FoodLibraryDatabase::class.java, foodName)
                .allowMainThreadQueries().build()
            try {
                block(fileHistory, fileFood)
            } finally {
                fileFood.close()
                fileHistory.close()
            }
        }
        val currentDetail = details.getAll().single()
        withDatabases { fileHistory, fileFood ->
            FoodRestoreRecovery(fileHistory, fileFood).stage("committed", listOf(currentDetail))
            fileHistory.withTransaction {
                fileHistory.journalDao().insertFoods(journal.getFoods())
                fileHistory.recordFoodRestoreCommit("committed")
            }
        }
        withDatabases { reopenedHistory, reopenedFood ->
            assertEquals(33, reopenedHistory.openHelper.writableDatabase.version)
            assertEquals(2, reopenedFood.openHelper.writableDatabase.version)
            assertEquals(listOf(currentDetail), FoodLibrary(reopenedHistory, reopenedFood).snapshot().second)
        }
    }

    @Test
    fun bloodPressureMeasurementsRoundTripThroughSettingsExportAndImport() = runBlocking {
        journal.upsertEntry(
            JournalEntryEntity(
                id = 2,
                timestamp = 2_000L,
                sensorSerial = null,
                entryType = "blood_pressure",
                title = "Beurer",
                note = null,
                amount = null,
                glucoseValueMgDl = null,
                durationMinutes = null,
                intensity = null,
                insulinPresetId = null,
                source = "health_connect",
                originSource = "health_connect",
                sourceRecordId = "health_connect:blood_pressure:bp-1",
                recoveryId = "22222222222222222222222222222222",
                createdAt = 2_000L,
                updatedAt = 2_000L,
                systolicMmHg = 128,
                diastolicMmHg = 82,
                pulseBpm = 68,
            )
        )
        val file = File(context.cacheDir, "settings-bp-roundtrip.json")
        try {
            assertTrue(SettingsExporter.exportToJson(context, Uri.fromFile(file)).isSuccess)
            journal.deleteAllEntries()
            assertTrue(SettingsExporter.importFromJson(context, Uri.fromFile(file)).isSuccess)
            val restored = journal.getEntries().first { it.entryType == "blood_pressure" }
            assertEquals(128, restored.systolicMmHg)
            assertEquals(82, restored.diastolicMmHg)
            assertEquals(68, restored.pulseBpm)
        } finally {
            file.delete()
        }
    }

    private fun hasStagedRestore(): Boolean = foods.openHelper.writableDatabase.query(
        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'settings_food_restore_stage'"
    ).use { it.moveToFirst() }

    private suspend fun snapshot(): List<List<Any>> = listOf(
        journal.getEntries(),
        journal.getInsulinPresets(),
        journal.getCloneJournalTombstones(),
        journal.getFoods(),
        details.getAll()
    )

    private fun payload(id: Int): JSONObject {
        val journal = JSONObject()
            .put("entries", JSONArray().put(entry(id)))
            .put("insulinPresets", JSONArray().put(JSONObject()
                .put("id", id).put("displayName", "Insulin $id")
                .put("onsetMinutes", 15).put("durationMinutes", 300).put("accentColor", 0)))
            .put("foods", JSONArray().put(JSONObject()
                .put("id", id).put("displayName", "Food $id").put("carbsGrams", 20)))
            .put("foodDetails", JSONArray().put(JSONObject()
                .put("foodId", id).put("referenceGrams", 100).put("brand", "Brand $id")))
            .put("cloneTombstones", JSONArray().put(JSONObject().put("entryId", id + 100).put("deletedAt", 3)))
        return JSONObject()
            .put("schema", SettingsExporter.SCHEMA)
            .put("schemaVersion", 4)
            .put("sharedPreferences", JSONObject())
            .put("nativeSettingsFiles", JSONObject())
            .put("journalData", journal)
    }

    private fun payloadWithSettings(id: Int) = payload(id)
        .put("sharedPreferences", JSONObject().put("restore_test", JSONObject().put("values", JSONObject()
            .put("value", JSONObject().put("type", "string").put("value", "after")))))
        .put("nativeSettingsFiles", JSONObject().put("settings.dat", JSONObject()
            .put("base64", Base64.encodeToString("after".toByteArray(), Base64.NO_WRAP))))

    private fun entry(id: Int) = JSONObject()
        .put("id", id).put("timestamp", 1).put("entryType", "note")
        .put("title", "Note $id").put("sourceRecordId", "entry-$id")

    private fun setSingleton(type: Class<*>, field: String, database: RoomDatabase?) {
        type.getDeclaredField(field).apply { isAccessible = true }.set(null, database)
    }
}
