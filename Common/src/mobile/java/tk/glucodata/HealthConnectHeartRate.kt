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
import tk.glucodata.ui.HeartRateBucket
import tk.glucodata.ui.heartRateBucket

/**
 * Heart rate is read only for the chart and asked for on its own. It is never part of
 * [healthConnectActivityPermissions], so denying it leaves steps, workouts and the glucose
 * export as they are.
 */
object HealthConnectHeartRate {
    val readPermission: String = HealthPermission.getReadPermission(HeartRateRecord::class)

    suspend fun isGranted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 28 ||
            HealthConnectClient.getSdkStatus(context) != HealthConnectClient.SDK_AVAILABLE
        ) return false
        val client = HealthConnectClient.getOrCreate(context.applicationContext)
        return readPermission in client.permissionController.getGrantedPermissions()
    }

    fun request(activity: MainActivity?) {
        activity?.permHealth?.request(setOf(readPermission))
    }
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
