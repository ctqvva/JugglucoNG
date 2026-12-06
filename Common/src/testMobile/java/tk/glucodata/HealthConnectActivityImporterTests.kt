package tk.glucodata

import android.app.Application
import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.response.ChangesResponse
import androidx.health.connect.client.response.ReadRecordsResponse
import java.lang.reflect.Proxy
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.data.HistoryDatabase
import tk.glucodata.data.journal.JournalEntryInput
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalIntensity
import tk.glucodata.data.journal.JournalRepository
import tk.glucodata.data.journal.JournalRepository.ActivityWrite

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HealthConnectActivityImporterTests {
    private val now = Instant.parse("2026-12-06T09:00:00Z")
    private val prefs = RuntimeEnvironment.getApplication()
        .getSharedPreferences("health-activity-test", Context.MODE_PRIVATE)

    @Test fun activityPermissionsAreIndependentOfGlucoseAndRespectBackgroundSupport() {
        val steps = HealthPermission.getReadPermission(StepsRecord::class)
        val exercise = HealthPermission.getReadPermission(ExerciseSessionRecord::class)
        val background = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
        val write = HealthConnection.WRITE_GLUCOSE

        val activityOnly = healthConnectActivityPermissions(setOf(steps, background), true)
        assertTrue(activityOnly.steps)
        assertTrue(activityOnly.canReadInBackground)
        assertEquals(setOf(exercise), activityOnly.missing)

        val unsupported = healthConnectActivityPermissions(setOf(steps, background), false)
        assertFalse(unsupported.canReadInBackground)
        assertEquals(setOf(exercise), unsupported.missing)

        val writeOnly = healthConnectActivityPermissions(setOf(write, background), true)
        assertFalse(writeOnly.canReadInBackground)
        assertEquals(setOf(steps, exercise), writeOnly.missing)
    }

    @Test fun firstImportPaginatesAndSubsequentImportUsesChangesWithoutGlucoseGrant() = runBlocking {
        val backend = client { method, arg ->
            when (method) {
                "getChangesToken" -> {
                    assertEquals(setOf(StepsRecord::class), (arg as ChangesTokenRequest).recordTypes)
                    "before-backfill"
                }
                "readRecords" -> when ((arg as ReadRecordsRequest<*>).pageToken) {
                    null -> ReadRecordsResponse(listOf(steps("a", 400)), "second")
                    "second" -> ReadRecordsResponse(listOf(steps("b", 500), steps("small", 249)), "")
                    else -> error("Unexpected read cursor")
                }
                "getChanges" -> when (arg) {
                    "before-backfill" -> ChangesResponse(listOf(UpsertionChange(steps("a", 450))), "next", false, false)
                    "next" -> ChangesResponse(listOf(DeletionChange("b")), "after-delete", false, false)
                    else -> error("Unexpected changes cursor")
                }
                else -> error("Unexpected Health Connect operation $method")
            }
        }
        val importer = HealthConnectActivityImporter(backend, prefs)
        val grants = healthConnectActivityPermissions(
            setOf(HealthPermission.getReadPermission(StepsRecord::class)), supportsBackground = false,
        )
        val writes = mutableListOf<Pair<String?, Boolean>>()
        val write: suspend (JournalEntryInput, Boolean) -> ActivityWrite = { entry, backfill ->
            writes += entry.sourceRecordId to backfill
            if (backfill) ActivityWrite.INSERTED else ActivityWrite.UPDATED
        }

        val first = importer.sync(grants, { true }, write, now)
        assertEquals(ActivityImportCounts(steps = 4, inserted = 2, updated = 1, filtered = 1), first)
        assertEquals(
            listOf("health_connect:steps:a" to true, "health_connect:steps:b" to true, "health_connect:steps:a" to false),
            writes,
        )

        val second = importer.sync(grants, { true }, write, now)
        assertEquals(ActivityImportCounts(deleted = 1), second)
        assertEquals(3, writes.size)
    }

    @Test fun expiredCursorBackfillsAndCancellationDoesNotAdvanceTheNewCursor() = runBlocking {
        val key = "health_connect_steps_changes_token"
        prefs.edit().putString(key, "expired").apply()
        val calls = mutableListOf<String>()
        val backend = client { method, arg ->
            calls += method
            when (method) {
                "getChanges" -> when (arg) {
                    "expired" -> ChangesResponse(emptyList(), "", false, true)
                    "recovered" -> ChangesResponse(listOf(UpsertionChange(steps("new", 450))), "next", false, false)
                    else -> error("Unexpected changes cursor")
                }
                "getChangesToken" -> "recovered"
                "readRecords" -> ReadRecordsResponse(listOf(steps("earlier", 500)), null)
                else -> error("Unexpected Health Connect operation $method")
            }
        }
        val importer = HealthConnectActivityImporter(backend, prefs)
        val grants = healthConnectActivityPermissions(
            setOf(HealthPermission.getReadPermission(StepsRecord::class)), supportsBackground = false,
        )
        var enabled = true
        try {
            importer.sync(grants, { enabled }, { _, _ ->
                enabled = false
                ActivityWrite.INSERTED
            }, now)
            throw AssertionError("Expected the disabled importer to stop")
        } catch (_: CancellationException) {
            assertEquals("expired", prefs.getString(key, null))
        }
        assertEquals(listOf("getChanges", "getChangesToken", "readRecords"), calls)

        val result = importer.sync(grants, { true }, { _, backfill ->
            if (backfill) ActivityWrite.UNCHANGED else ActivityWrite.INSERTED
        }, now)
        assertEquals(ActivityImportCounts(steps = 2, inserted = 1, unchanged = 1), result)
        assertEquals("next", prefs.getString(key, null))
    }

    @Test
    @Config(application = JournalTestApplication::class, shadows = [JournalWakeNatives::class])
    fun localEditsSurviveProviderUpdatesReplayAndExpiredCursorBackfill() = runBlocking {
        val previousApp = Applic.app
        Applic.app = RuntimeEnvironment.getApplication() as JournalTestApplication
        try {
            val repository = JournalRepository()
            val dao = HistoryDatabase.getInstance(Applic.app).journalDao()
            val key = "health_connect_steps_changes_token"
            val editedKey = "health_connect:steps:edited"
            val untouchedKey = "health_connect:steps:untouched"
            var token = "initial"
            var count = 400L
            val backend = client { method, arg ->
                when (method) {
                    "getChangesToken" -> token
                    "readRecords" -> ReadRecordsResponse(
                        listOf(steps("edited", count), steps("untouched", count)), null,
                    )
                    "getChanges" -> when (arg) {
                        "initial" -> ChangesResponse(emptyList(), "update", false, false)
                        "expired" -> ChangesResponse(emptyList(), "", false, true)
                        "update", "recovered" -> ChangesResponse(
                            listOf(
                                UpsertionChange(steps("edited", count)),
                                UpsertionChange(steps("untouched", count)),
                            ),
                            "next", false, false,
                        )
                        else -> error("Unexpected changes cursor: $arg")
                    }
                    else -> error("Unexpected Health Connect operation $method")
                }
            }
            val importer = HealthConnectActivityImporter(backend, prefs)
            val grants = healthConnectActivityPermissions(
                setOf(HealthPermission.getReadPermission(StepsRecord::class)), supportsBackground = false,
            )
            suspend fun sync() = importer.sync(grants, { true }, repository::upsertHealthConnectActivity, now)

            assertEquals(ActivityImportCounts(steps = 2, inserted = 2), sync())
            val original = checkNotNull(dao.getEntryBySourceRecordId(editedKey))
            val untouched = checkNotNull(dao.getEntryBySourceRecordId(untouchedKey))
            // This is the shape the journal editor saves: a local input by row ID.
            repository.upsertEntry(
                JournalEntryInput(
                    id = original.id,
                    timestamp = original.timestamp + 60_000L,
                    type = JournalEntryType.ACTIVITY,
                    title = "Walk home",
                    note = "Local note",
                    durationMinutes = 23,
                    intensity = JournalIntensity.LIGHT,
                )
            )
            val edited = checkNotNull(dao.getEntryById(original.id))
            assertEquals(editedKey, edited.sourceRecordId)
            assertEquals(original.recoveryId, edited.recoveryId)
            assertEquals(JournalEntrySource.HEALTH_CONNECT.storageValue, edited.source)
            assertEquals(JournalEntrySource.MANUAL.storageValue, edited.originSource)
            assertEquals("Walk home", edited.title)
            assertEquals("Local note", edited.note)

            count = 500L
            assertEquals(ActivityImportCounts(steps = 2, updated = 1, unchanged = 1), sync())
            prefs.edit().putString(key, "update").apply()
            assertEquals(ActivityImportCounts(steps = 2, unchanged = 2), sync())

            prefs.edit().putString(key, "expired").apply()
            token = "recovered"
            count = 600L
            assertEquals(ActivityImportCounts(steps = 4, updated = 1, unchanged = 3), sync())
            assertEquals("next", prefs.getString(key, null))
            assertEquals(edited, dao.getEntryBySourceRecordId(editedKey))
            val updated = checkNotNull(dao.getEntryBySourceRecordId(untouchedKey))
            assertEquals(untouched.id, updated.id)
            assertEquals(600f, updated.amount)
            assertEquals(2, dao.getEntries().size)
        } finally {
            Applic.app = previousApp
        }
    }

    class JournalTestApplication : Applic() {
        override fun onCreate() = Unit
    }

    @Implements(Natives::class)
    class JournalWakeNatives {
        companion object {
            @JvmStatic
            @Implementation
            fun wakebackup() = Unit
        }
    }

    private fun steps(id: String, count: Long) = StepsRecord(
        startTime = now.minusSeconds(600),
        startZoneOffset = null,
        endTime = now.minusSeconds(300),
        endZoneOffset = null,
        count = count,
        metadata = Metadata.unknownRecordingMethodWithId(id),
    )

    private fun client(handle: (String, Any?) -> Any): HealthConnectClient =
        Proxy.newProxyInstance(HealthConnectClient::class.java.classLoader, arrayOf(HealthConnectClient::class.java)) {
            _, method, args -> handle(method.name, args?.firstOrNull())
        } as HealthConnectClient
}
