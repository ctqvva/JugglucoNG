package tk.glucodata

import android.content.Context
import android.os.Build
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.request.AggregateGroupByDurationRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Duration
import java.time.Instant
import kotlin.math.abs
import androidx.health.connect.client.request.ReadRecordsRequest
import tk.glucodata.ui.HeartRateBucket
import tk.glucodata.ui.HeartRateSample
import tk.glucodata.ui.newestHeartRateSample
import tk.glucodata.ui.heartRateBucket

/**
 * Heart rate is read only for the chart and asked for on its own. It is never part of
 * [healthConnectActivityPermissions], so denying it leaves steps, workouts and the glucose
 * export as they are.
 */
object HealthConnectHeartRate {
    val readPermission: String = HealthPermission.getReadPermission(HeartRateRecord::class)

    suspend fun access(context: Context): HeartRateAccess {
        if (Build.VERSION.SDK_INT < 28 ||
            HealthConnectClient.getSdkStatus(context) != HealthConnectClient.SDK_AVAILABLE
        ) return HeartRateAccess(sdkAvailable = false, granted = false)
        val client = HealthConnectClient.getOrCreate(context.applicationContext)
        return HeartRateAccess(sdkAvailable = true, granted = readPermission in client.permissionController.getGrantedPermissions())
    }

    /** Launching the Health Connect contract can throw where its provider is missing; never let it crash. */
    fun request(activity: MainActivity?) {
        try {
            activity?.permHealth?.request(setOf(readPermission))
        } catch (failure: Exception) {
            Log.i("HealthConnectHeartRate", "permission request failed: ${failure.javaClass.simpleName}")
        }
    }
}

/**
 * Resting heart rate / cuff pulse (`RestingHeartRateRecord`) is requested independently from
 * continuous `HeartRateRecord` and activity permissions so denying it leaves all other
 * Health Connect integrations intact.
 */
object HealthConnectRestingHeartRate {
    val readPermission: String = HealthPermission.getReadPermission(RestingHeartRateRecord::class)

    suspend fun access(context: Context): HeartRateAccess {
        if (Build.VERSION.SDK_INT < 28 ||
            HealthConnectClient.getSdkStatus(context) != HealthConnectClient.SDK_AVAILABLE
        ) return HeartRateAccess(sdkAvailable = false, granted = false)
        val client = HealthConnectClient.getOrCreate(context.applicationContext)
        return HeartRateAccess(sdkAvailable = true, granted = readPermission in client.permissionController.getGrantedPermissions())
    }

    fun request(activity: MainActivity?) {
        try {
            activity?.permHealth?.request(setOf(readPermission))
        } catch (failure: Exception) {
            Log.i("HealthConnectRestingHR", "permission request failed: ${failure.javaClass.simpleName}")
        }
    }
}

internal data class RestingPulseCandidate(
    val timeMillis: Long,
    val bpm: Int,
    val originPackage: String?,
)

/**
 * Pairs a [RestingHeartRateRecord] pulse with a [BloodPressureRecord] only when both share
 * the same originating app and fall within [maxDeltaMillis] (e.g. Beurer / Omron cuff pulse).
 */
internal fun matchRestingPulseForBloodPressure(
    bpTimeMillis: Long,
    bpOriginPackage: String?,
    candidates: List<RestingPulseCandidate>,
    maxDeltaMillis: Long = 60_000L,
): Int? {
    val origin = bpOriginPackage?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return candidates
        .asSequence()
        .filter { it.bpm in 25..250 }
        .filter { it.originPackage?.trim() == origin }
        .map { it to abs(it.timeMillis - bpTimeMillis) }
        .filter { (_, delta) -> delta <= maxDeltaMillis }
        .minByOrNull { (_, delta) -> delta }
        ?.first
        ?.bpm
}

internal suspend fun findMatchingRestingPulse(
    client: HealthConnectClient,
    record: BloodPressureRecord,
    maxDeltaMillis: Long = 60_000L,
): Int? {
    val origin = record.metadata.dataOrigin.packageName.trim().takeIf { it.isNotEmpty() } ?: return null
    val start = record.time.minusMillis(maxDeltaMillis)
    val end = record.time.plusMillis(maxDeltaMillis)
    val candidates = mutableListOf<RestingPulseCandidate>()
    var pageToken: String? = null
    do {
        val page = client.readRecords(
            ReadRecordsRequest(
                RestingHeartRateRecord::class,
                TimeRangeFilter.between(start, end),
                pageToken = pageToken,
            )
        )
        for (rhr in page.records) {
            candidates += RestingPulseCandidate(
                timeMillis = rhr.time.toEpochMilli(),
                bpm = rhr.beatsPerMinute.toInt(),
                originPackage = rhr.metadata.dataOrigin.packageName,
            )
        }
        val nextPage = page.pageToken?.takeIf(String::isNotEmpty)
        if (nextPage == pageToken) break
        pageToken = nextPage
    } while (pageToken != null)
    return matchRestingPulseForBloodPressure(record.time.toEpochMilli(), origin, candidates, maxDeltaMillis)
}

internal suspend fun readRestingHeartRateSamples(
    client: HealthConnectClient,
    start: Long,
    end: Long,
): List<HeartRateSample> {
    if (end <= start) return emptyList()
    val samples = mutableListOf<HeartRateSample>()
    var pageToken: String? = null
    do {
        val page = client.readRecords(
            ReadRecordsRequest(
                RestingHeartRateRecord::class,
                TimeRangeFilter.between(Instant.ofEpochMilli(start), Instant.ofEpochMilli(end)),
                pageToken = pageToken,
            )
        )
        for (record in page.records) {
            val bpm = record.beatsPerMinute.toInt()
            if (bpm in 25..250) {
                samples += HeartRateSample(record.time.toEpochMilli(), bpm)
            }
        }
        val nextPage = page.pageToken?.takeIf(String::isNotEmpty)
        if (nextPage == pageToken) break
        pageToken = nextPage
    } while (pageToken != null)
    return samples.sortedBy { it.time }
}

/** Whether Health Connect is there at all, and whether heart rate may be read from it. */
data class HeartRateAccess(val sdkAvailable: Boolean, val granted: Boolean) {
    /** Without Health Connect there is nothing the user can allow. */
    val permissionNeeded: Boolean get() = sdkAvailable && !granted

    fun shouldRequest(view: tk.glucodata.ui.HeartRateChartView): Boolean =
        view != tk.glucodata.ui.HeartRateChartView.OFF && permissionNeeded
}

/** The newest measured sample of the last day, for the chart header. */
internal suspend fun readNewestHeartRateSample(client: HealthConnectClient, now: Long): HeartRateSample? {
    val records = client.readRecords(
        ReadRecordsRequest(
            HeartRateRecord::class,
            TimeRangeFilter.between(Instant.ofEpochMilli(now - 86_400_000L), Instant.ofEpochMilli(now)),
            ascendingOrder = false,
            pageSize = 5,
        ),
    ).records
    return newestHeartRateSample(records.flatMap { record ->
        record.samples.map { HeartRateSample(it.time.toEpochMilli(), it.beatsPerMinute.toInt()) }
    })
}

/** Average, minimum and maximum per bucket; aggregation merges every app that writes heart rate. */
internal suspend fun readHeartRateBuckets(
    client: HealthConnectClient, start: Long, end: Long, bucketMinutes: Long,
): List<HeartRateBucket> = client.aggregateGroupByDuration(
    AggregateGroupByDurationRequest(
        metrics = setOf(HeartRateRecord.BPM_AVG, HeartRateRecord.BPM_MIN, HeartRateRecord.BPM_MAX),
        timeRangeFilter = TimeRangeFilter.between(Instant.ofEpochMilli(start), Instant.ofEpochMilli(end)),
        timeRangeSlicer = Duration.ofMinutes(bucketMinutes),
    ),
).mapNotNull { bucket ->
    heartRateBucket(
        maxOf(start, bucket.startTime.toEpochMilli()), minOf(end, bucket.endTime.toEpochMilli()),
        bucket.result[HeartRateRecord.BPM_AVG],
        bucket.result[HeartRateRecord.BPM_MIN],
        bucket.result[HeartRateRecord.BPM_MAX],
    )
}
