package tk.glucodata.ui

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.aggregate.AggregationResult
import androidx.health.connect.client.aggregate.AggregationResultGroupedByDuration
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateGroupByDurationRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.lang.reflect.Proxy
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.R

class HealthConnectActivityRibbonTests {
    @Test fun aggregatesProviderStepsWithoutTheJournalCutoffAndOmitsEmptyBuckets() = runBlocking {
        val start = Instant.parse("2026-12-06T09:00:00Z")
        val end = start.plusSeconds(150)
        val metric = StepsRecord.COUNT_TOTAL
        fun bucket(offset: Long, count: Long?) = AggregationResultGroupedByDuration(
            AggregationResult(count?.let { mapOf(metric.metricKey to it) }.orEmpty(), emptyMap(), emptySet()),
            start.plusSeconds(offset), start.plusSeconds(offset + 60), ZoneOffset.UTC,
        )
        val client = Proxy.newProxyInstance(HealthConnectClient::class.java.classLoader, arrayOf(HealthConnectClient::class.java)) {
            _, method, args ->
            assertEquals("aggregateGroupByDuration", method.name)
            assertEquals(
                AggregateGroupByDurationRequest(setOf(metric), TimeRangeFilter.between(start, end), Duration.ofMinutes(1)),
                args?.firstOrNull(),
            )
            listOf(bucket(0, 30), bucket(60, null), bucket(120, 45))
        } as HealthConnectClient

        val steps = readStepBuckets(client, start.toEpochMilli(), end.toEpochMilli(), bucketMinutes = 1)
        assertEquals(listOf(30L, 45L), steps.map { it.count })
        assertEquals(listOf(30.0, 90.0), steps.map { it.stepsPerMinute })
        assertEquals(end.toEpochMilli(), steps.last().end)
        assertNull(stepRibbonBucket(0L, 60_000L, 0))
    }

    @Test fun viewportUsesStablePaddedQueriesAndCoarserBucketsAtWideZoom() {
        val day = 86_400_000L
        val center = Instant.parse("2026-12-06T09:10:00Z").toEpochMilli()
        val close = activityRibbonWindow(center, 3 * 3_600_000L)
        val wide = activityRibbonWindow(center, 3 * day)
        assertEquals(close, activityRibbonWindow(center + 5 * 60_000L, 3 * 3_600_000L))
        assertEquals(1L, close.bucketMinutes)
        assertEquals(60L, wide.bucketMinutes)
        assertTrue(wide.start <= center - 3 * day / 2)
        assertTrue(wide.end >= center + 3 * day / 2)
    }

    @Test fun recognizedExercisesHaveTypeSpecificTitles() {
        assertEquals(R.string.activity_ribbon_walking, exerciseRibbonLabel(ExerciseSessionRecord.EXERCISE_TYPE_WALKING))
        assertEquals(R.string.activity_ribbon_cycling, exerciseRibbonLabel(ExerciseSessionRecord.EXERCISE_TYPE_BIKING))
        assertEquals(R.string.activity_ribbon_swimming, exerciseRibbonLabel(ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL))
        assertEquals(R.string.activity_ribbon_strength, exerciseRibbonLabel(ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING))
    }
}
