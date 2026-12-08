package tk.glucodata

import android.content.SharedPreferences
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Duration
import java.time.Instant
import kotlin.reflect.KClass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import tk.glucodata.data.journal.JournalEntryInput
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalIntensity
import tk.glucodata.data.journal.JournalRepository.ActivityWrite

internal data class ActivityImportCounts(
    var exercise: Int = 0,
    var steps: Int = 0,
    var inserted: Int = 0,
    var updated: Int = 0,
    var unchanged: Int = 0,
    var filtered: Int = 0,
    var deleted: Int = 0,
)

internal class HealthConnectActivityImporter(
    private val client: HealthConnectClient,
    private val preferences: SharedPreferences,
) {
    suspend fun sync(
        permissions: ActivityPermissions,
        isEnabled: () -> Boolean,
        write: suspend (JournalEntryInput, Boolean) -> ActivityWrite,
        now: Instant = Instant.now(),
    ): ActivityImportCounts {
        val counts = ActivityImportCounts()
        val start = now.minus(Duration.ofDays(14))
        val timeRange = TimeRangeFilter.between(start, now)

        suspend fun checkEnabled() {
            currentCoroutineContext().ensureActive()
            if (!isEnabled()) throw CancellationException("Health Connect activity import disabled")
        }

        suspend fun save(record: Record, backfill: Boolean) {
            checkEnabled()
            val entry = when (record) {
                is ExerciseSessionRecord -> {
                    counts.exercise++
                    record.toJournalActivity()
                }
                is StepsRecord -> {
                    counts.steps++
                    // Each entry affects the forecast. Keep the existing cutoff until step
                    // batches and overlapping exercise can be represented without inflating it.
                    record.takeIf { it.count >= 250L }?.toJournalActivity()
                }
                else -> null
            }
            if (entry == null || entry.timestamp < start.toEpochMilli()) {
                counts.filtered++
                return
            }
            when (write(entry, backfill)) {
                ActivityWrite.INSERTED -> counts.inserted++
                ActivityWrite.UPDATED -> counts.updated++
                ActivityWrite.UNCHANGED -> counts.unchanged++
            }
        }

        suspend fun <T : Record> backfill(type: KClass<T>): String {
            // Capture the cursor first so changes during the paginated backfill are replayed.
            val token = client.getChangesToken(ChangesTokenRequest(setOf(type)))
            var pageToken: String? = null
            do {
                checkEnabled()
                val page = client.readRecords(ReadRecordsRequest(type, timeRange, pageToken = pageToken))
                page.records.forEach { save(it, backfill = true) }
                val nextPage = page.pageToken?.takeIf { it.isNotEmpty() }
                check(nextPage == null || nextPage != pageToken) { "Health Connect read cursor did not advance" }
                pageToken = nextPage
            } while (pageToken != null)
            return token
        }

        suspend fun <T : Record> syncType(type: KClass<T>, tokenKey: String) {
            checkEnabled()
            val savedToken = preferences.getString(tokenKey, null)
            var token = savedToken ?: backfill(type)
            var mayRecover = savedToken != null
            while (true) {
                checkEnabled()
                val page = client.getChanges(token)
                if (page.changesTokenExpired) {
                    check(mayRecover) { "New Health Connect changes cursor expired" }
                    token = backfill(type)
                    mayRecover = false
                    continue
                }
                for (change in page.changes) {
                    when (change) {
                        is UpsertionChange -> save(change.record, backfill = false)
                        // A source deletion is not authorization to delete local journal data.
                        is DeletionChange -> counts.deleted++
                    }
                }
                checkEnabled()
                val nextToken = page.nextChangesToken
                check(nextToken.isNotEmpty() && (!page.hasMore || nextToken != token)) {
                    "Health Connect changes cursor did not advance"
                }
                if (nextToken != preferences.getString(tokenKey, null)) {
                    preferences.edit().putString(tokenKey, nextToken).apply()
                }
                if (!page.hasMore) return
                token = nextToken
            }
        }

        if (permissions.exercise) syncType(ExerciseSessionRecord::class, "health_connect_exercise_changes_token")
        if (permissions.steps) syncType(StepsRecord::class, "health_connect_steps_changes_token")
        return counts
    }
}

private fun ExerciseSessionRecord.toJournalActivity(): JournalEntryInput {
    val duration = activityMinutes(startTime, endTime)
    return JournalEntryInput(
        timestamp = startTime.toEpochMilli(),
        type = JournalEntryType.ACTIVITY,
        title = title?.takeIf { it.isNotBlank() } ?: "Health activity",
        note = notes,
        durationMinutes = duration,
        intensity = when {
            duration >= 75 -> JournalIntensity.INTENSE
            duration >= 25 -> JournalIntensity.MODERATE
            else -> JournalIntensity.LIGHT
        },
        source = JournalEntrySource.HEALTH_CONNECT,
        sourceRecordId = stableId("exercise", startTime, endTime),
    )
}

private fun StepsRecord.toJournalActivity(): JournalEntryInput {
    val duration = activityMinutes(startTime, endTime)
    val stepsPerMinute = count.toFloat() / duration
    return JournalEntryInput(
        timestamp = startTime.toEpochMilli(),
        type = JournalEntryType.ACTIVITY,
        title = "Steps",
        note = "$count steps",
        amount = count.toFloat(),
        durationMinutes = duration,
        intensity = when {
            stepsPerMinute >= 110f -> JournalIntensity.INTENSE
            stepsPerMinute >= 70f -> JournalIntensity.MODERATE
            else -> JournalIntensity.LIGHT
        },
        source = JournalEntrySource.HEALTH_CONNECT,
        sourceRecordId = stableId("steps", startTime, endTime),
    )
}

private fun activityMinutes(start: Instant, end: Instant) =
    ((end.toEpochMilli() - start.toEpochMilli()) / 60_000L).toInt().coerceAtLeast(1)

private fun Record.stableId(type: String, start: Instant, end: Instant): String {
    val id = metadata.id.takeIf { it.isNotBlank() } ?: "${start.toEpochMilli()}:${end.toEpochMilli()}"
    return "health_connect:$type:$id"
}
