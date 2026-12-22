package tk.glucodata

import android.content.Context
import android.os.Build
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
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
    val recordId: String,
    val timeMillis: Long,
    val bpm: Int,
    val originPackage: String?,
)

/**
 * One-to-one cuff pulse pairing across nearby blood pressure and resting heart rate records
 * from the same originating app within [maxDeltaMillis] (e.g. Beurer / Omron cuff pulse).
 *
 * Candidate pairs are assigned greedily by smallest timestamp delta first so an exact match
 * (delta = 0) takes priority, one resting pulse can never be attributed to two blood pressure
 * measurements, and any unmatched measurement stays without a pulse (`pulseBpm = null`).
 */
internal fun pairRestingPulsesToBloodPressure(
    bloodPressure: List<HealthConnectBloodPressureSample>,
    restingCandidates: List<RestingPulseCandidate>,
    maxDeltaMillis: Long = 60_000L,
): List<HealthConnectBloodPressureSample> {
    if (bloodPressure.isEmpty()) return emptyList()
    if (restingCandidates.isEmpty()) {
        return if (bloodPressure.any { it.pulseBpm != null }) {
            bloodPressure.map { it.copy(pulseBpm = null) }
        } else {
            bloodPressure
        }
    }

    data class PairCandidate(val bpIndex: Int, val rhrIndex: Int, val delta: Long)

    val validCandidates = restingCandidates.withIndex().filter { (_, rhr) ->
        rhr.bpm in 25..250 && !rhr.originPackage.isNullOrBlank()
    }
    if (validCandidates.isEmpty()) {
        return if (bloodPressure.any { it.pulseBpm != null }) {
            bloodPressure.map { it.copy(pulseBpm = null) }
        } else {
            bloodPressure
        }
    }

    val pairs = mutableListOf<PairCandidate>()
    for ((bpIndex, bp) in bloodPressure.withIndex()) {
        val bpOrigin = bp.originPackage?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        for ((rhrIndex, rhr) in validCandidates) {
            if (rhr.originPackage?.trim() != bpOrigin) continue
            val delta = abs(rhr.timeMillis - bp.timeMillis)
            if (delta <= maxDeltaMillis) {
                pairs += PairCandidate(bpIndex, rhrIndex, delta)
            }
        }
    }
    if (pairs.isEmpty()) {
        return if (bloodPressure.any { it.pulseBpm != null }) {
            bloodPressure.map { it.copy(pulseBpm = null) }
        } else {
            bloodPressure
        }
    }

    pairs.sortWith(
        compareBy<PairCandidate>(
            { it.delta },
            { bloodPressure[it.bpIndex].timeMillis },
            { restingCandidates[it.rhrIndex].timeMillis },
            { bloodPressure[it.bpIndex].recordId },
            { restingCandidates[it.rhrIndex].recordId },
        )
    )

    val matchedPulseByBpIndex = IntArray(bloodPressure.size) { -1 }
    val usedRhr = BooleanArray(restingCandidates.size)
    for (pair in pairs) {
        if (matchedPulseByBpIndex[pair.bpIndex] >= 0 || usedRhr[pair.rhrIndex]) continue
        matchedPulseByBpIndex[pair.bpIndex] = restingCandidates[pair.rhrIndex].bpm
        usedRhr[pair.rhrIndex] = true
    }

    return bloodPressure.mapIndexed { index, bp ->
        val paired = matchedPulseByBpIndex[index].takeIf { it >= 0 }
        if (bp.pulseBpm == paired) bp else bp.copy(pulseBpm = paired)
    }
}

internal suspend fun readRestingHeartRateCandidates(
    client: HealthConnectClient,
    start: Long,
    end: Long,
): List<RestingPulseCandidate> {
    if (end <= start) return emptyList()
    val byId = linkedMapOf<String, RestingPulseCandidate>()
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
            if (bpm !in 25..250) continue
            val timeMillis = record.time.toEpochMilli()
            if (timeMillis <= 0L) continue
            val origin = record.metadata.dataOrigin.packageName.trim().takeIf { it.isNotEmpty() }
            val recordId = record.metadata.id.trim().ifBlank { "$timeMillis:$bpm:${origin.orEmpty()}" }
            byId[recordId] = RestingPulseCandidate(recordId, timeMillis, bpm, origin)
        }
        val nextPage = page.pageToken?.takeIf(String::isNotEmpty)
        if (nextPage == pageToken) break
        pageToken = nextPage
    } while (pageToken != null)
    return byId.values.sortedBy { it.timeMillis }
}

internal suspend fun readRestingHeartRateSamples(
    client: HealthConnectClient,
    start: Long,
    end: Long,
): List<HeartRateSample> =
    readRestingHeartRateCandidates(client, start, end).map { HeartRateSample(it.timeMillis, it.bpm) }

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
