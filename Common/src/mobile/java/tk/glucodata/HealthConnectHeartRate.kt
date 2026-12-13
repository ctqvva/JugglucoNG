package tk.glucodata

import android.content.Context
import android.os.Build
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.request.AggregateGroupByDurationRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Duration
import java.time.Instant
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
