package tk.glucodata

import android.app.Application
import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Pressure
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

        val weight = HealthPermission.getReadPermission(WeightRecord::class)
        val weightOnly = healthConnectActivityPermissions(
            setOf(weight, background), true, activityEnabled = false, weightEnabled = true,
        )
        assertTrue(weightOnly.weight)
        assertFalse(weightOnly.exercise)
        assertFalse(weightOnly.steps)
        assertTrue(weightOnly.canReadInBackground)
        assertEquals(emptySet<String>(), weightOnly.missing)

        val weightMissing = healthConnectActivityPermissions(
            emptySet(), false, activityEnabled = false, weightEnabled = true,
        )
        assertFalse(weightMissing.weight)
        assertEquals(setOf(weight), weightMissing.missing)

        val bp = HealthPermission.getReadPermission(BloodPressureRecord::class)
        val bpOnly = healthConnectActivityPermissions(
            setOf(bp, background), true, activityEnabled = false, weightEnabled = false, bloodPressureEnabled = true,
        )
        assertTrue(bpOnly.bloodPressure)
        assertFalse(bpOnly.steps)
        assertFalse(bpOnly.weight)
        assertTrue(bpOnly.canReadInBackground)
        assertEquals(emptySet<String>(), bpOnly.missing)

        val bpMissing = healthConnectActivityPermissions(
            emptySet(), false, activityEnabled = false, weightEnabled = false, bloodPressureEnabled = true,
        )
        assertFalse(bpMissing.bloodPressure)
        assertEquals(setOf(bp), bpMissing.missing)
    }

    @Test fun bloodPressureImportsDeduplicatesUpdatesDeletesAndHandlesEmpty() = runBlocking {
        var records = emptyList<BloodPressureRecord>()
        var changes: List<androidx.health.connect.client.changes.Change> = emptyList()
        var nextToken = "bp-t1"
        val backend = client { method, arg ->
            when (method) {
                "getChangesToken" -> {
                    assertEquals(setOf(BloodPressureRecord::class), (arg as ChangesTokenRequest).recordTypes)
                    "bp-initial"
                }
                "readRecords" -> ReadRecordsResponse(records, null)
                "getChanges" -> ChangesResponse(changes, nextToken, hasMore = false, changesTokenExpired = false)
                else -> error("Unexpected Health Connect operation $method")
            }
        }
        val importer = HealthConnectActivityImporter(RuntimeEnvironment.getApplication(), backend, prefs)
        val stored = linkedMapOf<String, JournalEntryInput>()
        val manuallyEdited = mutableSetOf<String>()

        suspend fun write(
            input: JournalEntryInput,
            updateOnly: Boolean,
            preserveExistingPulse: Boolean,
        ): ActivityWrite {
            val key = input.sourceRecordId!!
            val existing = stored[key]
            if (updateOnly && existing == null) return ActivityWrite.UNCHANGED
            if (existing != null && key in manuallyEdited) return ActivityWrite.UNCHANGED
            val effective = if (preserveExistingPulse && existing != null) {
                input.copy(pulseBpm = existing.pulseBpm)
            } else {
                input
            }
            if (existing == effective) return ActivityWrite.UNCHANGED
            stored[key] = effective
            return if (existing == null) ActivityWrite.INSERTED else ActivityWrite.UPDATED
        }

        suspend fun deleteUntouched(key: String): Boolean {
            if (key in manuallyEdited) return false
            return stored.remove(key) != null
        }

        // Empty case: no records imported, cursor advances cleanly.
        val emptyCounts = importer.syncBloodPressure({ true }, ::write, ::deleteUntouched, now = now)
        assertEquals(0, emptyCounts.records)
        assertEquals(0, emptyCounts.inserted)
        assertTrue(stored.isEmpty())

        // Upsert valid + implausible records: valid stored, implausible filtered.
        val valid = bloodPressure("bp-1", now.minusSeconds(1800), 128.4, 81.6)
        val implausible = bloodPressure("bp-bad", now.minusSeconds(1200), 80.0, 120.0)
        changes = listOf(UpsertionChange(valid), UpsertionChange(implausible))
        nextToken = "bp-t2"
        val first = importer.syncBloodPressure({ true }, ::write, ::deleteUntouched, now = now)
        assertEquals(1, first.inserted)
        assertEquals(1, first.filtered)
        val saved = stored[healthConnectBloodPressureRecordId("bp-1")]!!
        assertEquals(128, saved.systolicMmHg)
        assertEquals(82, saved.diastolicMmHg)
        assertEquals(JournalEntryType.BLOOD_PRESSURE, saved.type)

        // Repeated sync of same record does not duplicate.
        nextToken = "bp-t3"
        val duplicate = importer.syncBloodPressure({ true }, ::write, ::deleteUntouched, now = now)
        assertEquals(0, duplicate.inserted)
        assertEquals(0, duplicate.updated)
        assertEquals(1, duplicate.unchanged)
        assertEquals(1, stored.size)

        // Updated record in Health Connect updates untouched local row.
        changes = listOf(UpsertionChange(bloodPressure("bp-1", now.minusSeconds(1800), 132.0, 84.0)))
        nextToken = "bp-t4"
        val updated = importer.syncBloodPressure({ true }, ::write, ::deleteUntouched, now = now)
        assertEquals(1, updated.updated)
        assertEquals(132, stored[healthConnectBloodPressureRecordId("bp-1")]!!.systolicMmHg)

        // Deletion in Health Connect removes untouched row, but protects manually edited rows.
        changes = listOf(
            UpsertionChange(bloodPressure("bp-manual", now.minusSeconds(600), 120.0, 80.0)),
        )
        nextToken = "bp-t5"
        importer.syncBloodPressure({ true }, ::write, ::deleteUntouched, now = now)
        manuallyEdited += healthConnectBloodPressureRecordId("bp-manual")

        changes = listOf(DeletionChange("bp-1"), DeletionChange("bp-manual"))
        nextToken = "bp-t6"
        val deleted = importer.syncBloodPressure({ true }, ::write, ::deleteUntouched, now = now)
        assertEquals(1, deleted.deleted)
        assertFalse(healthConnectBloodPressureRecordId("bp-1") in stored)
        assertTrue(healthConnectBloodPressureRecordId("bp-manual") in stored)
    }

    @Test
    @Config(application = JournalTestApplication::class, shadows = [JournalWakeNatives::class])
    fun bloodPressureTokenRecoveryAndOlderCorrectionsProtectLocalEdits() = runBlocking {
        val previousApp = Applic.app
        Applic.app = RuntimeEnvironment.getApplication() as JournalTestApplication
        val dao = HistoryDatabase.getInstance(Applic.app).journalDao()
        val testKeys = listOf(
            healthConnectBloodPressureRecordId("bp-refresh"),
            healthConnectBloodPressureRecordId("bp-manual-edit"),
            healthConnectBloodPressureRecordId("bp-removed"),
            healthConnectBloodPressureRecordId("bp-old-existing"),
            healthConnectBloodPressureRecordId("bp-old-unseen"),
        )
        try {
            val repository = JournalRepository()
            val recentTime = now.minusSeconds(3600)
            val oldTime = now.minusSeconds(45L * 24 * 3600)

            fun bpInput(id: String, time: Instant, sys: Int, dia: Int) = JournalEntryInput(
                timestamp = time.toEpochMilli(),
                type = JournalEntryType.BLOOD_PRESSURE,
                title = "Blood pressure",
                systolicMmHg = sys,
                diastolicMmHg = dia,
                source = JournalEntrySource.HEALTH_CONNECT,
                originSource = JournalEntrySource.HEALTH_CONNECT,
                sourceRecordId = healthConnectBloodPressureRecordId(id),
            )

            // Seed local Health Connect BP rows: one untouched, one manually edited, one to be removed,
            // and one older than the 30-day window.
            repository.upsertHealthConnectBloodPressure(bpInput("bp-refresh", recentTime, 120, 80))
            repository.upsertHealthConnectBloodPressure(bpInput("bp-manual-edit", recentTime.plusSeconds(60), 122, 82))
            val manualRow = checkNotNull(dao.getEntryBySourceRecordId(healthConnectBloodPressureRecordId("bp-manual-edit")))
            repository.upsertEntry(
                JournalEntryInput(
                    id = manualRow.id,
                    timestamp = manualRow.timestamp,
                    type = JournalEntryType.BLOOD_PRESSURE,
                    title = manualRow.title,
                    systolicMmHg = 118,
                    diastolicMmHg = 76,
                    pulseBpm = 64,
                    source = JournalEntrySource.MANUAL,
                )
            )
            repository.upsertHealthConnectBloodPressure(bpInput("bp-removed", recentTime.plusSeconds(120), 125, 83))
            repository.upsertHealthConnectBloodPressure(bpInput("bp-old-existing", oldTime, 130, 85))

            prefs.edit().putString("health_connect_blood_pressure_changes_token", "expired").apply()
            val backend = client { method, arg ->
                when (method) {
                    "getChangesToken" -> "recovered"
                    "readRecords" -> ReadRecordsResponse(
                        listOf(
                            bloodPressure("bp-refresh", recentTime, 135.0, 88.0),
                            bloodPressure("bp-manual-edit", recentTime.plusSeconds(60), 150.0, 95.0),
                        ),
                        null,
                    )
                    "getChanges" -> when (arg) {
                        "expired" -> ChangesResponse(emptyList(), "", false, changesTokenExpired = true)
                        "recovered" -> ChangesResponse(
                            listOf(
                                UpsertionChange(bloodPressure("bp-old-existing", oldTime, 126.0, 81.0)),
                                UpsertionChange(bloodPressure("bp-old-unseen", oldTime, 140.0, 90.0)),
                            ),
                            "bp-next",
                            hasMore = false,
                            changesTokenExpired = false,
                        )
                        else -> error("Unexpected cursor: $arg")
                    }
                    else -> error("Unexpected Health Connect operation $method")
                }
            }
            val importer = HealthConnectActivityImporter(Applic.app, backend, prefs)
            val counts = importer.syncBloodPressure(
                isEnabled = { true },
                write = repository::upsertHealthConnectBloodPressure,
                deleteUntouched = repository::deleteUntouchedHealthConnectBloodPressure,
                reconcileWindow = repository::reconcileUntouchedHealthConnectBloodPressure,
                now = now,
            )

            // Untouched in-window row was refreshed; manually edited row stayed local; missing in-window row was deleted.
            assertEquals(135, dao.getEntryBySourceRecordId(healthConnectBloodPressureRecordId("bp-refresh"))?.systolicMmHg)
            assertEquals(88, dao.getEntryBySourceRecordId(healthConnectBloodPressureRecordId("bp-refresh"))?.diastolicMmHg)
            assertEquals(118, dao.getEntryBySourceRecordId(healthConnectBloodPressureRecordId("bp-manual-edit"))?.systolicMmHg)
            assertEquals(null, dao.getEntryBySourceRecordId(healthConnectBloodPressureRecordId("bp-removed")))
            // Older >30d row survived window reconciliation AND received its UpsertionChange correction.
            assertEquals(126, dao.getEntryBySourceRecordId(healthConnectBloodPressureRecordId("bp-old-existing"))?.systolicMmHg)
            assertEquals(81, dao.getEntryBySourceRecordId(healthConnectBloodPressureRecordId("bp-old-existing"))?.diastolicMmHg)
            // Unseen >30d UpsertionChange was not inserted.
            assertEquals(null, dao.getEntryBySourceRecordId(healthConnectBloodPressureRecordId("bp-old-unseen")))
            assertEquals(1, counts.deleted)
            assertEquals(2, counts.updated)
            assertEquals("bp-next", prefs.getString("health_connect_blood_pressure_changes_token", null))
        } finally {
            try {
                dao.getEntriesBySourceRecordIds(testKeys).forEach { dao.deleteEntryById(it.id) }
            } finally {
                Applic.app = previousApp
            }
        }
    }

    @Test
    @Config(application = JournalTestApplication::class, shadows = [JournalWakeNatives::class])
    fun bloodPressurePulseLookupPreservesOnFailureAndBackfillsLaterArrivingPulse() = runBlocking {
        val previousApp = Applic.app
        Applic.app = RuntimeEnvironment.getApplication() as JournalTestApplication
        val dao = HistoryDatabase.getInstance(Applic.app).journalDao()
        val testKeys = listOf(
            healthConnectBloodPressureRecordId("bp-preserve"),
            healthConnectBloodPressureRecordId("bp-late-pulse"),
        )
        try {
            val repository = JournalRepository()
            val t1 = now.minusSeconds(3600)
            val t2 = now.minusSeconds(1800)

            // 1. Existing BP row with saved pulse=68 receives a provider update while pulse lookup
            // reports PreserveExisting (e.g., transient read error or Resting HR turned off):
            // systolic updates to 134 while pulseBpm=68 is preserved instead of erased.
            repository.upsertHealthConnectBloodPressure(
                JournalEntryInput(
                    timestamp = t1.toEpochMilli(),
                    type = JournalEntryType.BLOOD_PRESSURE,
                    title = "Beurer",
                    systolicMmHg = 128,
                    diastolicMmHg = 82,
                    pulseBpm = 68,
                    source = JournalEntrySource.HEALTH_CONNECT,
                    originSource = JournalEntrySource.HEALTH_CONNECT,
                    sourceRecordId = healthConnectBloodPressureRecordId("bp-preserve"),
                )
            )
            // 2. Existing untouched BP row initially imported without a pulse (e.g., BP enabled before Resting HR
            // or RestingHeartRateRecord arrived later).
            repository.upsertHealthConnectBloodPressure(
                JournalEntryInput(
                    timestamp = t2.toEpochMilli(),
                    type = JournalEntryType.BLOOD_PRESSURE,
                    title = "Beurer",
                    systolicMmHg = 122,
                    diastolicMmHg = 78,
                    pulseBpm = null,
                    source = JournalEntrySource.HEALTH_CONNECT,
                    originSource = JournalEntrySource.HEALTH_CONNECT,
                    sourceRecordId = healthConnectBloodPressureRecordId("bp-late-pulse"),
                )
            )

            fun metadataWithOrigin(id: String, originPackage: String): Metadata =
                Metadata.unknownRecordingMethodWithId(id).also { meta ->
                    Metadata::class.java.getDeclaredField("dataOrigin").apply {
                        isAccessible = true
                        set(meta, DataOrigin(originPackage))
                    }
                }
            val bpLateRecord = BloodPressureRecord(
                time = t2,
                zoneOffset = null,
                systolic = Pressure.millimetersOfMercury(122.0),
                diastolic = Pressure.millimetersOfMercury(78.0),
                metadata = metadataWithOrigin("bp-late-pulse", "com.beurer.healthmanagerpro"),
            )
            val rhrLateRecord = RestingHeartRateRecord(
                time = t2.plusSeconds(10),
                zoneOffset = null,
                beatsPerMinute = 71L,
                metadata = metadataWithOrigin("rhr-late-pulse", "com.beurer.healthmanagerpro"),
            )
            var rhrRecords = listOf(rhrLateRecord)
            val backend = client { method, arg ->
                when (method) {
                    "getChangesToken" -> "t1"
                    "getChanges" -> ChangesResponse(
                        listOf(UpsertionChange(bloodPressure("bp-preserve", t1, 134.0, 84.0))),
                        "t2",
                        hasMore = false,
                        changesTokenExpired = false,
                    )
                    "readRecords" -> {
                        val req = arg as ReadRecordsRequest<*>
                        when (req.recordType) {
                            BloodPressureRecord::class -> ReadRecordsResponse(listOf(bpLateRecord), null)
                            RestingHeartRateRecord::class -> ReadRecordsResponse(rhrRecords, null)
                            else -> ReadRecordsResponse(emptyList(), null)
                        }
                    }
                    else -> error("Unexpected Health Connect operation $method")
                }
            }
            prefs.edit().putString("health_connect_blood_pressure_changes_token", "t1").apply()
            val importer = HealthConnectActivityImporter(Applic.app, backend, prefs)

            importer.syncBloodPressure(
                isEnabled = { true },
                write = repository::upsertHealthConnectBloodPressure,
                deleteUntouched = repository::deleteUntouchedHealthConnectBloodPressure,
                reconcileWindow = repository::reconcileUntouchedHealthConnectBloodPressure,
                pulseForRecord = { BloodPressurePulseLookup.PreserveExisting },
                now = now,
            )
            val preserved = checkNotNull(dao.getEntryBySourceRecordId(healthConnectBloodPressureRecordId("bp-preserve")))
            assertEquals(134, preserved.systolicMmHg)
            assertEquals(68, preserved.pulseBpm)

            val pairedCount = importer.reconcileBloodPressurePulses(
                isEnabled = { true },
                untouchedRecordIds = repository::untouchedHealthConnectBloodPressureRecords,
                write = repository::upsertHealthConnectBloodPressure,
                now = now,
            )
            assertEquals(1, pairedCount)
            assertEquals(71, dao.getEntryBySourceRecordId(healthConnectBloodPressureRecordId("bp-late-pulse"))?.pulseBpm)

            // Corrected RestingHeartRateRecord updates the paired pulse even when BloodPressureRecord is unchanged.
            rhrRecords = listOf(
                RestingHeartRateRecord(
                    time = t2.plusSeconds(10),
                    zoneOffset = null,
                    beatsPerMinute = 74L,
                    metadata = metadataWithOrigin("rhr-late-pulse", "com.beurer.healthmanagerpro"),
                )
            )
            assertEquals(
                1,
                importer.reconcileBloodPressurePulses(
                    isEnabled = { true },
                    untouchedRecordIds = repository::untouchedHealthConnectBloodPressureRecords,
                    write = repository::upsertHealthConnectBloodPressure,
                    now = now,
                ),
            )
            assertEquals(74, dao.getEntryBySourceRecordId(healthConnectBloodPressureRecordId("bp-late-pulse"))?.pulseBpm)

            // Deleted RestingHeartRateRecord clears the paired pulse on the untouched BP row.
            rhrRecords = emptyList()
            assertEquals(
                1,
                importer.reconcileBloodPressurePulses(
                    isEnabled = { true },
                    untouchedRecordIds = repository::untouchedHealthConnectBloodPressureRecords,
                    write = repository::upsertHealthConnectBloodPressure,
                    now = now,
                ),
            )
            assertEquals(null, dao.getEntryBySourceRecordId(healthConnectBloodPressureRecordId("bp-late-pulse"))?.pulseBpm)
        } finally {
            try {
                dao.getEntriesBySourceRecordIds(testKeys).forEach { dao.deleteEntryById(it.id) }
            } finally {
                Applic.app = previousApp
            }
        }
    }

    @Test fun latestWeightIsImportedOnceAndNewerWeighInReplacesIt() = runBlocking {
        var record = weight("first", now.minusSeconds(3600), 80.0)
        val backend = client { method, arg ->
            when (method) {
                "readRecords" -> {
                    val request = arg as ReadRecordsRequest<*>
                    assertEquals(WeightRecord::class, request.recordType)
                    assertFalse(request.ascendingOrder)
                    assertEquals(1, request.pageSize)
                    ReadRecordsResponse(listOf(record), null)
                }
                else -> error("Unexpected Health Connect operation $method")
            }
        }
        val importer = HealthConnectActivityImporter(RuntimeEnvironment.getApplication(), backend, prefs)
        val written = mutableListOf<Float>()

        assertTrue(importer.syncLatestWeight({ true }, { written += it }, now))
        assertEquals(listOf(80f), written)
        // The same weigh-in must not overwrite a manual edit on the next run.
        assertFalse(importer.syncLatestWeight({ true }, { written += it }, now))
        assertEquals(listOf(80f), written)

        record = weight("second", now.minusSeconds(60), 79.5)
        assertTrue(importer.syncLatestWeight({ true }, { written += it }, now))
        assertEquals(listOf(80f, 79.5f), written)

        record = weight("implausible", now, 5.0)
        assertFalse(importer.syncLatestWeight({ true }, { written += it }, now))
        assertEquals(listOf(80f, 79.5f), written)
    }

    @Test fun weightImportSkipsStaleRecord() = runBlocking {
        var record = weight("stale", now.minusSeconds(31L * 24 * 3600), 80.0)
        val backend = client { method, _ ->
            when (method) {
                "readRecords" -> ReadRecordsResponse(listOf(record), null)
                else -> error("Unexpected Health Connect operation $method")
            }
        }
        val importer = HealthConnectActivityImporter(RuntimeEnvironment.getApplication(), backend, prefs)
        val written = mutableListOf<Float>()

        // First enable: a stale newest record must not overwrite a manual weight.
        assertFalse(importer.syncLatestWeight({ true }, { written += it }, now))
        assertEquals(emptyList<Float>(), written)

        // Import a weigh-in while it is fresh, then disable/re-enable much later:
        // a stale record newer than the watermark is still skipped.
        val earlier = now.minusSeconds(40L * 24 * 3600)
        record = weight("first", earlier, 80.0)
        assertTrue(importer.syncLatestWeight({ true }, { written += it }, earlier.plusSeconds(3600)))
        record = weight("stale-newer", now.minusSeconds(31L * 24 * 3600), 81.0)
        assertFalse(importer.syncLatestWeight({ true }, { written += it }, now))
        assertEquals(listOf(80f), written)

        record = weight("fresh", now.minusSeconds(3600), 79.5)
        assertTrue(importer.syncLatestWeight({ true }, { written += it }, now))
        assertEquals(listOf(80f, 79.5f), written)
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
        val importer = HealthConnectActivityImporter(RuntimeEnvironment.getApplication(), backend, prefs)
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
        val importer = HealthConnectActivityImporter(RuntimeEnvironment.getApplication(), backend, prefs)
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
            val importer = HealthConnectActivityImporter(RuntimeEnvironment.getApplication(), backend, prefs)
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

    @Test
    @Config(application = JournalTestApplication::class, shadows = [JournalWakeNatives::class], qualifiers = "en")
    fun exerciseNamesUseTheProviderTypeAndRepairOnlyUntouchedLegacyRows() = runBlocking {
        val previousApp = Applic.app
        Applic.app = RuntimeEnvironment.getApplication() as JournalTestApplication
        val dao = HistoryDatabase.getInstance(Applic.app).journalDao()
        val testRecords = listOf("walk", "edited", "named", "swim", "new", "deleted")
            .map { "health_connect:exercise:$it" }
        try {
            val repository = JournalRepository()
            suspend fun legacy(id: String, title: String = LEGACY_HEALTH_CONNECT_EXERCISE_TITLE) {
                repository.upsertHealthConnectActivity(
                    JournalEntryInput(
                        timestamp = now.minusSeconds(600).toEpochMilli(),
                        type = JournalEntryType.ACTIVITY, title = title, note = "Existing note",
                        durationMinutes = 42, intensity = JournalIntensity.LIGHT,
                        source = JournalEntrySource.HEALTH_CONNECT, sourceRecordId = "health_connect:exercise:$id",
                    ),
                    backfill = true,
                )
            }
            legacy("walk")
            legacy("edited")
            legacy("named", "My ride")
            val old = checkNotNull(dao.getEntryBySourceRecordId("health_connect:exercise:walk"))
            val edited = checkNotNull(dao.getEntryBySourceRecordId("health_connect:exercise:edited"))
            repository.upsertEntry(
                JournalEntryInput(
                    id = edited.id, timestamp = edited.timestamp, type = JournalEntryType.ACTIVITY,
                    title = edited.title, note = "User-edited note", durationMinutes = 33,
                )
            )
            val saved = dao.getEntryById(edited.id)
            var pages = 0
            val backend = client { method, _ ->
                when (method) {
                    "readRecords" -> {
                        pages++
                        ReadRecordsResponse(
                            listOf(
                                exercise("walk", ExerciseSessionRecord.EXERCISE_TYPE_WALKING),
                                exercise("edited", ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL),
                                exercise("named", ExerciseSessionRecord.EXERCISE_TYPE_BIKING),
                                exercise("deleted", ExerciseSessionRecord.EXERCISE_TYPE_WALKING),
                            ), null,
                        )
                    }
                    "getChanges" -> ChangesResponse(
                        listOf(
                            UpsertionChange(exercise("swim", ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL)),
                            UpsertionChange(exercise("new", ExerciseSessionRecord.EXERCISE_TYPE_WALKING, "Park loop")),
                        ), "next", false, false,
                    )
                    else -> error("Unexpected Health Connect operation $method")
                }
            }
            val importer = HealthConnectActivityImporter(Applic.app, backend, prefs)
            val grants = healthConnectActivityPermissions(
                setOf(HealthPermission.getReadPermission(ExerciseSessionRecord::class)), supportsBackground = false,
            )
            prefs.edit().putString("health_connect_exercise_changes_token", "existing").apply()
            assertEquals(2, importer.sync(grants, { true }, repository::upsertHealthConnectActivity, now).inserted)
            repeat(2) {
                importer.repairLegacyExerciseTitles(
                    { true }, repository::hasLegacyHealthConnectExerciseTitles, repository::renameLegacyHealthConnectExercise, now,
                )
            }
            assertEquals(1, pages)
            val renamed = checkNotNull(dao.getEntryById(old.id))
            assertTrue(renamed.updatedAt > old.updatedAt)
            assertEquals(old.copy(title = "Walking", updatedAt = renamed.updatedAt), renamed)
            assertEquals("Swimming", dao.getEntryBySourceRecordId("health_connect:exercise:swim")?.title)
            assertEquals("Park loop", dao.getEntryBySourceRecordId("health_connect:exercise:new")?.title)
            assertEquals("My ride", dao.getEntryBySourceRecordId("health_connect:exercise:named")?.title)
            assertEquals(saved, dao.getEntryById(edited.id))
            assertEquals(null, dao.getEntryBySourceRecordId("health_connect:exercise:deleted"))
        } finally {
            try {
                dao.getEntriesBySourceRecordIds(testRecords).forEach { dao.deleteEntryById(it.id) }
            } finally {
                Applic.app = previousApp
            }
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

    private fun bloodPressure(id: String, time: Instant, systolic: Double, diastolic: Double) = BloodPressureRecord(
        time = time,
        zoneOffset = null,
        systolic = Pressure.millimetersOfMercury(systolic),
        diastolic = Pressure.millimetersOfMercury(diastolic),
        metadata = Metadata.unknownRecordingMethodWithId(id),
    )

    private fun weight(id: String, time: Instant, kg: Double) = WeightRecord(
        time = time,
        zoneOffset = null,
        weight = Mass.kilograms(kg),
        metadata = Metadata.unknownRecordingMethodWithId(id),
    )

    private fun exercise(id: String, type: Int, title: String? = null) = ExerciseSessionRecord(
        startTime = now.minusSeconds(600),
        startZoneOffset = null,
        endTime = now.minusSeconds(300),
        endZoneOffset = null,
        exerciseType = type,
        title = title,
        metadata = Metadata.unknownRecordingMethodWithId(id),
    )

    private fun client(handle: (String, Any?) -> Any): HealthConnectClient =
        Proxy.newProxyInstance(HealthConnectClient::class.java.classLoader, arrayOf(HealthConnectClient::class.java)) {
            _, method, args -> handle(method.name, args?.firstOrNull())
        } as HealthConnectClient
}
