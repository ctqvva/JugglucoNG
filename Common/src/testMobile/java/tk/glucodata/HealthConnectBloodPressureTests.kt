package tk.glucodata

import android.app.Application
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.response.ReadRecordsResponse
import androidx.health.connect.client.units.Pressure
import java.lang.reflect.Proxy
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.ui.ActivityChartHistory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HealthConnectBloodPressureTests {
    private val now = Instant.parse("2026-12-22T09:00:00Z")

    @Test
    fun bloodPressurePermissionIsIsolatedFromActivityAndWeightPermissions() {
        val missing = healthConnectActivityPermissions(
            emptySet(), supportsBackground = true, activityEnabled = true, weightEnabled = true,
        ).missing
        assertFalse(HealthConnectBloodPressure.readPermission in missing)
        assertEquals(
            HealthPermission.getReadPermission(BloodPressureRecord::class),
            HealthConnectBloodPressure.readPermission,
        )
        assertFalse(BloodPressureAccess(sdkAvailable = false, granted = false).permissionNeeded)
        assertTrue(BloodPressureAccess(sdkAvailable = true, granted = false).permissionNeeded)
        assertFalse(BloodPressureAccess(sdkAvailable = true, granted = true).permissionNeeded)
    }

    @Test
    fun readsPaginatesFiltersDeduplicatesAndAttributesBloodPressureRecords() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val t1 = now.minusSeconds(3600)
        val t2 = now.minusSeconds(1800)

        // Empty case returns empty list.
        val emptyClient = client { _, _ -> ReadRecordsResponse(emptyList<BloodPressureRecord>(), null) }
        assertTrue(readBloodPressureSamples(emptyClient, app, now.minusSeconds(7200).toEpochMilli(), now.toEpochMilli()).isEmpty())

        // Paginated read with valid, duplicate, and implausible (100/100 and 80/120) records.
        val page1 = listOf(
            bp("bp-2", t2, 131.6, 84.4, "com.beurer.healthmanagerpro"),
            bp("bp-bad-equal", t1, 100.0, 100.0, "com.beurer.healthmanagerpro"),
            bp("bp-bad-inverted", t1, 80.0, 120.0, "com.beurer.healthmanagerpro"),
        )
        val page2 = listOf(
            bp("bp-1", t1, 124.2, 79.8, "com.beurer.healthmanagerpro"),
            // Updated duplicate with same recordId replaces earlier page copy rather than duplicating.
            bp("bp-2", t2, 129.0, 82.0, "com.beurer.healthmanagerpro"),
        )
        val pagedClient = client { method, arg ->
            assertEquals("readRecords", method)
            val req = arg as ReadRecordsRequest<*>
            assertEquals(BloodPressureRecord::class, req.recordType)
            when (req.pageToken) {
                null -> ReadRecordsResponse(page1, "page-2")
                "page-2" -> ReadRecordsResponse(page2, null)
                else -> error("Unexpected pageToken ${req.pageToken}")
            }
        }
        val samples = readBloodPressureSamples(
            pagedClient,
            app,
            now.minusSeconds(7200).toEpochMilli(),
            now.toEpochMilli(),
            resolveOriginLabel = { pkg -> if (pkg == "com.beurer.healthmanagerpro") "HealthManager Pro" else null },
        )
        assertEquals(2, samples.size)
        assertEquals("bp-1", samples[0].recordId)
        assertEquals(124, samples[0].systolicMmHg)
        assertEquals(80, samples[0].diastolicMmHg)
        assertEquals("HealthManager Pro", samples[0].originLabel)

        assertEquals("bp-2", samples[1].recordId)
        assertEquals(129, samples[1].systolicMmHg)
        assertEquals(82, samples[1].diastolicMmHg)

        // Read-only JournalEntry uses negative synthetic IDs and preserves source attribution.
        val entry1 = samples[0].toReadOnlyJournalEntry("Blood pressure")
        val entry2 = samples[1].toReadOnlyJournalEntry("Blood pressure")
        assertTrue(entry1.id < 0L)
        assertTrue(entry2.id < 0L)
        assertNotEquals(entry1.id, entry2.id)
        assertEquals(JournalEntryType.BLOOD_PRESSURE, entry1.type)
        assertEquals(JournalEntrySource.HEALTH_CONNECT, entry1.source)
        assertEquals("HealthManager Pro", entry1.title)
        assertEquals(124, entry1.systolicMmHg)
        assertEquals(80, entry1.diastolicMmHg)

        val roomEntry = JournalEntry(
            id = 42L,
            timestamp = t1.plusSeconds(600).toEpochMilli(),
            sensorSerial = null,
            type = JournalEntryType.NOTE,
            title = "Note",
            note = null,
            amount = null,
            glucoseValueMgDl = null,
            durationMinutes = null,
            intensity = null,
            insulinPresetId = null,
            foodId = null,
            proteinGrams = null,
            fatGrams = null,
            source = JournalEntrySource.MANUAL,
            sourceRecordId = null,
            createdAt = t1.plusSeconds(600).toEpochMilli(),
            updatedAt = t1.plusSeconds(600).toEpochMilli(),
        )
        val merged = mergeJournalEntriesWithBloodPressure(listOf(roomEntry), samples, "Blood pressure")
        assertEquals(listOf(entry1.id, 42L, entry2.id), merged.map { it.id })
    }

    @Test
    fun activityChartHistoryExpandsBloodPressureRangeForOlderViewports() {
        val history = ActivityChartHistory()
        val nowMs = now.toEpochMilli()
        val defaultRange = history.currentBloodPressureRange(nowMs)
        assertEquals(nowMs - 30L * 86_400_000L, defaultRange.first)
        assertEquals(nowMs, defaultRange.second)

        val sixtyDaysAgo = nowMs - 60L * 86_400_000L
        history.requestBloodPressureRange(sixtyDaysAgo, nowMs - 55L * 86_400_000L)
        val expanded = history.currentBloodPressureRange(nowMs)
        assertEquals(sixtyDaysAgo, expanded.first)
        assertEquals(nowMs, expanded.second)
    }

    private fun bp(id: String, time: Instant, systolic: Double, diastolic: Double, originPackage: String): BloodPressureRecord {
        val meta = Metadata.unknownRecordingMethodWithId(id).also {
            Metadata::class.java.getDeclaredField("dataOrigin").apply {
                isAccessible = true
                set(it, DataOrigin(originPackage))
            }
        }
        return BloodPressureRecord(
            time = time,
            zoneOffset = null,
            systolic = Pressure.millimetersOfMercury(systolic),
            diastolic = Pressure.millimetersOfMercury(diastolic),
            metadata = meta,
        )
    }

    private fun client(handle: (String, Any?) -> Any): HealthConnectClient =
        Proxy.newProxyInstance(
            HealthConnectClient::class.java.classLoader,
            arrayOf(HealthConnectClient::class.java),
        ) { _, method, args -> handle(method.name, args?.firstOrNull()) } as HealthConnectClient
}
