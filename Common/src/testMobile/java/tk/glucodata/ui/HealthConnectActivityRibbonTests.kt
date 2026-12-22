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
import tk.glucodata.healthConnectExerciseLabel
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalIntensity

class HealthConnectActivityRibbonTests {
    @Test fun onlyChartRoutesRequestActivityRefresh() {
        for (route in listOf("dashboard", "journal", "history", "settings/journal/history")) {
            assertTrue(activityChartRouteVisible(route))
        }
        for (route in listOf(null, "settings", "stats", "sensors", "settings/journal")) {
            org.junit.Assert.assertFalse(activityChartRouteVisible(route))
        }
    }

    @Test fun loggedEffortUsesDistinctSymbolsWithoutChangingImportedExerciseType() {
        assertEquals("DirectionsWalkFilled", activityChipIcon(null, JournalIntensity.LIGHT).name)
        assertEquals("SpeedFilled", activityChipIcon(null, JournalIntensity.MODERATE).name)
        assertEquals("DirectionsRunFilled", activityChipIcon(null, JournalIntensity.INTENSE).name)
        assertEquals("DirectionsBikeFilled", activityChipIcon(
            ExerciseSessionRecord.EXERCISE_TYPE_BIKING, JournalIntensity.INTENSE,
        ).name)
    }

    @Test fun overlappingActivityIntervalsConnectToNearestChipInsteadOfCrossingAtTheirStarts() {
        // The layout can place the later short interval to the left of the earlier long one.
        val short = activityConnectorX(461f, 478f, 287f, 414f, 2f)
        val long = activityConnectorX(415f, 503f, 438f, 566f, 2f)
        assertEquals(461f to 412f, short)
        assertEquals(502f to 502f, long)
        assertTrue(short.first < long.first && short.second < long.second)
    }

    @Test fun contiguousStepsFormARunWithoutConnectingMissingBuckets() {
        val first = StepRibbonBucket(0L, 60_000L, 12L)
        val next = StepRibbonBucket(60_000L, 120_000L, 70L)
        val later = StepRibbonBucket(180_000L, 240_000L, 130L)
        assertEquals(listOf(listOf(first, next), listOf(later)), stepRibbonRuns(listOf(later, next, first)))
        assertTrue(stepRibbonHeight(first.stepsPerMinute) < stepRibbonHeight(next.stepsPerMinute))
        assertTrue(stepRibbonHeight(next.stepsPerMinute) < stepRibbonHeight(later.stepsPerMinute))
    }

    @Test fun journalExerciseStartsInTheRibbonAndProviderMetadataKeepsItsPosition() {
        val local = ribbonJournalEntry(120_000L)
        val provider = RibbonExercise(
            119_999L, 3_260_000L, local.sourceRecordId!!, "Walking", "Park walk", "52 min",
            exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_WALKING,
        )

        val before = mergeRibbonExercises(emptyList(), listOf(local), "Workout") { "$it min" }.single()
        val after = mergeRibbonExercises(listOf(provider), listOf(local), "Workout") { "$it min" }.single()
        assertEquals("Workout · 52 min", before.label)
        assertEquals("Park walk · 52 min", after.label)
        assertEquals(before, after.copy(typeLabel = before.typeLabel, title = before.title, exerciseType = null))
        assertEquals(local.id, before.entryId)
        assertEquals("DirectionsWalkFilled", exerciseRibbonIcon(after.exerciseType).name)
    }

    @Test fun providerRefreshKeepsLocallyEditedTitleTimeAndDuration() {
        val edited = ribbonJournalEntry(300_000L).copy(
            title = "Walk with Sam", durationMinutes = 23, originSource = JournalEntrySource.MANUAL,
        )
        val provider = RibbonExercise(0L, 3_120_000L, edited.sourceRecordId!!, "Walking", "Park walk", "52 min")
        val workout = mergeRibbonExercises(listOf(provider), listOf(edited), "Workout") { "$it min" }.single()

        assertEquals("Walk with Sam · 23 min", workout.label)
        assertEquals(edited.timestamp, workout.start)
        assertEquals(edited.timestamp + 23 * 60_000L, workout.end)
        assertEquals(edited.id, workout.entryId)
    }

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
        val now = center + 2 * day
        val close = activityStepDays(center, 3 * 3_600_000L, now)
        val wide = activityStepDays(center, 3 * day, now)
        assertEquals(close, activityStepDays(center + 5 * 3_600_000L, 3 * 3_600_000L, now))
        assertEquals(1L, close.first().bucketMinutes)
        assertEquals(60L, wide.first().bucketMinutes)
        assertTrue(wide.minOf { it.start } <= center - 3 * day / 2)
        assertTrue(wide.maxOf { it.end } >= center + 3 * day / 2)
    }

    @Test fun recognizedExercisesHaveTypeSpecificTitles() {
        assertEquals(R.string.activity_ribbon_walking, healthConnectExerciseLabel(ExerciseSessionRecord.EXERCISE_TYPE_WALKING))
        assertEquals(R.string.activity_ribbon_cycling, healthConnectExerciseLabel(ExerciseSessionRecord.EXERCISE_TYPE_BIKING))
        assertEquals(R.string.activity_ribbon_swimming, healthConnectExerciseLabel(ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL))
        assertEquals(R.string.activity_ribbon_strength, healthConnectExerciseLabel(ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING))
    }
}

internal fun ribbonJournalEntry(start: Long) = JournalEntry(
    id = 42L,
    timestamp = start,
    sensorSerial = null,
    type = JournalEntryType.ACTIVITY,
    title = "Health activity",
    note = null,
    amount = null,
    glucoseValueMgDl = null,
    durationMinutes = 52,
    intensity = null,
    insulinPresetId = null,
    foodId = null,
    proteinGrams = null,
    fatGrams = null,
    source = JournalEntrySource.HEALTH_CONNECT,
    sourceRecordId = "health_connect:exercise:park",
    createdAt = start,
    updatedAt = start,
)
