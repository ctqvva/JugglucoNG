package tk.glucodata

import android.content.Context
import android.os.Build
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant
import kotlin.math.roundToInt
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType

/**
 * Blood pressure is read live and read-only from Health Connect, following the same ownership
 * model as [HealthConnectHeartRate]: Health Connect remains the single source of truth, so
 * corrections and deletions in the source app (e.g. HealthManager Pro) appear on refresh
 * without keeping a second mutable copy in Room.
 */
object HealthConnectBloodPressure {
    val readPermission: String = HealthPermission.getReadPermission(BloodPressureRecord::class)

    suspend fun access(context: Context): BloodPressureAccess {
        if (Build.VERSION.SDK_INT < 28 ||
            HealthConnectClient.getSdkStatus(context) != HealthConnectClient.SDK_AVAILABLE
        ) return BloodPressureAccess(sdkAvailable = false, granted = false)
        val client = HealthConnectClient.getOrCreate(context.applicationContext)
        return BloodPressureAccess(
            sdkAvailable = true,
            granted = readPermission in client.permissionController.getGrantedPermissions(),
        )
    }

    /** Launching the Health Connect contract can throw where its provider is missing; never let it crash. */
    fun request(activity: MainActivity?) {
        try {
            activity?.permHealth?.request(setOf(readPermission))
        } catch (failure: Exception) {
            Log.i("HealthConnectBP", "permission request failed: ${failure.javaClass.simpleName}")
        }
    }
}

/** Whether Health Connect is available and whether blood pressure may be read from it. */
data class BloodPressureAccess(val sdkAvailable: Boolean, val granted: Boolean) {
    val permissionNeeded: Boolean get() = sdkAvailable && !granted
}

internal data class HealthConnectBloodPressureSample(
    val recordId: String,
    val timeMillis: Long,
    val systolicMmHg: Int,
    val diastolicMmHg: Int,
    val originPackage: String?,
    val originLabel: String?,
    val pulseBpm: Int? = null,
)

internal fun BloodPressureRecord.toHealthConnectBloodPressureSample(
    context: Context,
    resolveOriginLabel: (String) -> String? = { pkg -> resolveBloodPressureOriginLabel(context, pkg) },
): HealthConnectBloodPressureSample? {
    val timestamp = time.toEpochMilli()
    if (timestamp <= 0L) return null
    val systolic = systolic.inMillimetersOfMercury.roundToInt()
    val diastolic = diastolic.inMillimetersOfMercury.roundToInt()
    if (systolic !in 40..300 || diastolic !in 20..200 || diastolic >= systolic) return null
    val recordId = metadata.id.trim().ifBlank { "$timestamp:$systolic:$diastolic" }
    val originPackage = metadata.dataOrigin.packageName.trim().takeIf { it.isNotEmpty() }
    val originLabel = originPackage?.let(resolveOriginLabel)?.takeIf { it.isNotBlank() }
    return HealthConnectBloodPressureSample(
        recordId = recordId,
        timeMillis = timestamp,
        systolicMmHg = systolic,
        diastolicMmHg = diastolic,
        originPackage = originPackage,
        originLabel = originLabel,
    )
}

internal suspend fun readBloodPressureSamples(
    client: HealthConnectClient,
    context: Context,
    startMillis: Long,
    endMillis: Long,
    resolveOriginLabel: (String) -> String? = { pkg -> resolveBloodPressureOriginLabel(context, pkg) },
): List<HealthConnectBloodPressureSample> {
    if (endMillis <= startMillis) return emptyList()
    val byId = linkedMapOf<String, HealthConnectBloodPressureSample>()
    var pageToken: String? = null
    do {
        val page = client.readRecords(
            ReadRecordsRequest(
                BloodPressureRecord::class,
                TimeRangeFilter.between(Instant.ofEpochMilli(startMillis), Instant.ofEpochMilli(endMillis)),
                pageToken = pageToken,
            )
        )
        for (record in page.records) {
            val sample = record.toHealthConnectBloodPressureSample(context, resolveOriginLabel) ?: continue
            byId[sample.recordId] = sample
        }
        val nextPage = page.pageToken?.takeIf(String::isNotEmpty)
        if (nextPage == pageToken) break
        pageToken = nextPage
    } while (pageToken != null)
    return byId.values.sortedBy { it.timeMillis }
}

/**
 * Deterministic negative ID for read-only Health Connect blood pressure entries so they
 * never collide with positive Room auto-increment journal entry IDs.
 */
internal fun syntheticBloodPressureEntryId(recordId: String): Long {
    var hash = -0x340d631b7bdddcdbL // 64-bit FNV-1a offset basis
    for (ch in recordId) {
        hash = hash xor ch.code.toLong()
        hash *= 0x100000001b3L
    }
    val positive = (hash and Long.MAX_VALUE).coerceAtLeast(1L)
    return -positive
}

internal fun HealthConnectBloodPressureSample.toReadOnlyJournalEntry(fallbackTitle: String): JournalEntry =
    JournalEntry(
        id = syntheticBloodPressureEntryId(recordId),
        timestamp = timeMillis,
        sensorSerial = null,
        type = JournalEntryType.BLOOD_PRESSURE,
        title = originLabel?.takeIf { it.isNotBlank() } ?: fallbackTitle,
        note = null,
        amount = null,
        glucoseValueMgDl = null,
        durationMinutes = null,
        intensity = null,
        insulinPresetId = null,
        foodId = null,
        proteinGrams = null,
        fatGrams = null,
        source = JournalEntrySource.HEALTH_CONNECT,
        sourceRecordId = "health_connect:blood_pressure:$recordId",
        createdAt = timeMillis,
        updatedAt = timeMillis,
        originSource = JournalEntrySource.HEALTH_CONNECT,
        systolicMmHg = systolicMmHg,
        diastolicMmHg = diastolicMmHg,
        pulseBpm = pulseBpm,
    )

internal fun mergeJournalEntriesWithBloodPressure(
    entries: List<JournalEntry>,
    bloodPressure: List<HealthConnectBloodPressureSample>,
    fallbackTitle: String,
): List<JournalEntry> {
    if (bloodPressure.isEmpty()) return entries
    val bpEntries = bloodPressure.map { it.toReadOnlyJournalEntry(fallbackTitle) }
    if (entries.isEmpty()) return bpEntries
    return (entries + bpEntries).sortedBy { it.timestamp }
}

private fun resolveBloodPressureOriginLabel(context: Context, packageName: String): String? =
    runCatching {
        val pm = context.packageManager ?: return null
        val info = pm.getApplicationInfo(packageName, 0)
        pm.getApplicationLabel(info)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()
