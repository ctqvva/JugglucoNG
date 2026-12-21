package tk.glucodata

import android.content.Context
import android.content.SharedPreferences
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Duration
import java.time.Instant
import kotlin.math.roundToInt
import kotlin.reflect.KClass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import tk.glucodata.data.journal.JournalEntryInput
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalHumanProfile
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

internal data class BloodPressureImportCounts(
    var records: Int = 0,
    var inserted: Int = 0,
    var updated: Int = 0,
    var unchanged: Int = 0,
    var filtered: Int = 0,
    var deleted: Int = 0,
)

/**
 * Outcome of looking up a same-origin cuff pulse for a [BloodPressureRecord].
 * [PreserveExisting] distinguishes a failed lookup or disabled resting-heart-rate setting
 * from a confirmed [None], preventing transient errors from erasing a previously saved pulse.
 */
internal sealed interface BloodPressurePulseLookup {
    data class Matched(val bpm: Int) : BloodPressurePulseLookup
    data object None : BloodPressurePulseLookup
    data object PreserveExisting : BloodPressurePulseLookup
}

internal class HealthConnectActivityImporter(
    private val context: Context,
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
                    record.toJournalActivity(context)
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
            forEachRecord(type, timeRange, ::checkEnabled) { save(it, backfill = true) }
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

    /**
     * Copies the newest Health Connect weight into the journal body weight. Only a record
     * newer than the last imported one is applied, so a manual edit is never overwritten by
     * re-reading the same weigh-in; the next weigh-in takes over again.
     */
    suspend fun syncLatestWeight(
        isEnabled: () -> Boolean,
        write: (Float) -> Unit,
        now: Instant = Instant.now(),
    ): Boolean {
        suspend fun checkEnabled() {
            currentCoroutineContext().ensureActive()
            if (!isEnabled()) throw CancellationException("Health Connect weight import disabled")
        }
        checkEnabled()
        val page = client.readRecords(
            ReadRecordsRequest(
                WeightRecord::class,
                TimeRangeFilter.before(now),
                ascendingOrder = false,
                pageSize = 1,
            )
        )
        val record = page.records.firstOrNull() ?: return false
        val kg = record.weight.inKilograms.toFloat()
        if (!kg.isFinite() ||
            kg !in JournalHumanProfile.MIN_BODY_WEIGHT_KG..JournalHumanProfile.MAX_BODY_WEIGHT_KG
        ) return false
        val recordTime = record.time.toEpochMilli()
        val lastImported = preferences.getLong(LAST_WEIGHT_RECORD_TIME, 0L)
        if (recordTime <= lastImported) return false
        // A stale newest record must not overwrite a current manual weight, on first
        // enable or after a disable/re-enable gap. The next weigh-in will be fresh.
        if (record.time.isBefore(now.minus(Duration.ofDays(WEIGHT_IMPORT_MAX_AGE_DAYS)))) return false
        checkEnabled()
        write(kg)
        preferences.edit().putLong(LAST_WEIGHT_RECORD_TIME, recordTime).apply()
        return true
    }

    /**
     * Imports [BloodPressureRecord] entries into the journal with ChangesToken pagination.
     * Untouched Health Connect blood pressure rows are updated on upsertion (including
     * corrections to previously imported rows older than the 30-day backfill window and
     * token-expiry recovery) and removed on source deletion; locally edited rows remain
     * protected by [JournalRepository].
     */
    suspend fun syncBloodPressure(
        isEnabled: () -> Boolean,
        write: suspend (JournalEntryInput, Boolean, Boolean) -> ActivityWrite,
        deleteUntouched: suspend (String) -> Boolean,
        reconcileWindow: suspend (Long, Long, Set<String>) -> Int = { _, _, _ -> 0 },
        pulseForRecord: suspend (BloodPressureRecord) -> BloodPressurePulseLookup = { BloodPressurePulseLookup.PreserveExisting },
        now: Instant = Instant.now(),
    ): BloodPressureImportCounts {
        val counts = BloodPressureImportCounts()
        val start = now.minus(Duration.ofDays(BLOOD_PRESSURE_BACKFILL_DAYS))
        val startMillis = start.toEpochMilli()
        val nowMillis = now.toEpochMilli()
        val timeRange = TimeRangeFilter.between(start, now)

        suspend fun checkEnabled() {
            currentCoroutineContext().ensureActive()
            if (!isEnabled()) throw CancellationException("Health Connect blood pressure import disabled")
        }

        suspend fun save(record: BloodPressureRecord, isBackfill: Boolean): String? {
            checkEnabled()
            counts.records++
            val pulseLookup = pulseForRecord(record)
            val pulse = (pulseLookup as? BloodPressurePulseLookup.Matched)?.bpm?.takeIf { it in 25..250 }
            val preserveExistingPulse = pulseLookup is BloodPressurePulseLookup.PreserveExisting
            val entry = record.toJournalBloodPressure(context, pulse)
            if (entry == null) {
                counts.filtered++
                return null
            }
            val outsideWindow = entry.timestamp < startMillis
            if (outsideWindow && isBackfill) {
                counts.filtered++
                return null
            }
            // Outside the 30-day window on an UpsertionChange: only update an already-imported
            // untouched row so corrections to older readings apply without pulling ancient history.
            when (write(entry, outsideWindow, preserveExistingPulse)) {
                ActivityWrite.INSERTED -> counts.inserted++
                ActivityWrite.UPDATED -> counts.updated++
                ActivityWrite.UNCHANGED -> if (outsideWindow) counts.filtered++ else counts.unchanged++
            }
            return entry.sourceRecordId
        }

        suspend fun backfill(): String {
            val token = client.getChangesToken(ChangesTokenRequest(setOf(BloodPressureRecord::class)))
            val seenRecordIds = mutableSetOf<String>()
            forEachRecord(BloodPressureRecord::class, timeRange, ::checkEnabled) { record ->
                save(record, isBackfill = true)?.let(seenRecordIds::add)
            }
            checkEnabled()
            counts.deleted += reconcileWindow(startMillis, nowMillis, seenRecordIds)
            return token
        }

        checkEnabled()
        val savedToken = preferences.getString(BLOOD_PRESSURE_CHANGES_TOKEN, null)
        var token = savedToken ?: backfill()
        var mayRecover = savedToken != null
        while (true) {
            checkEnabled()
            val page = client.getChanges(token)
            if (page.changesTokenExpired) {
                check(mayRecover) { "New Health Connect blood pressure cursor expired" }
                token = backfill()
                mayRecover = false
                continue
            }
            for (change in page.changes) {
                when (change) {
                    is UpsertionChange -> {
                        val bp = change.record as? BloodPressureRecord ?: continue
                        save(bp, isBackfill = false)
                    }
                    is DeletionChange -> {
                        checkEnabled()
                        if (change.recordId.isNotBlank() &&
                            deleteUntouched(healthConnectBloodPressureRecordId(change.recordId))
                        ) {
                            counts.deleted++
                        }
                    }
                }
            }
            checkEnabled()
            val nextToken = page.nextChangesToken
            check(nextToken.isNotEmpty() && (!page.hasMore || nextToken != token)) {
                "Health Connect blood pressure cursor did not advance"
            }
            if (nextToken != preferences.getString(BLOOD_PRESSURE_CHANGES_TOKEN, null)) {
                preferences.edit().putString(BLOOD_PRESSURE_CHANGES_TOKEN, nextToken).apply()
            }
            if (!page.hasMore) return counts
            token = nextToken
        }
    }

    /**
     * Pairs same-origin cuff pulses onto recent untouched Health Connect blood-pressure rows
     * that currently lack a pulse (for example when Blood pressure was enabled before Resting
     * heart rate, or when the companion [RestingHeartRateRecord] arrived after the BP record).
     */
    suspend fun backfillMissingBloodPressurePulses(
        isEnabled: () -> Boolean,
        missingPulseRecordIds: suspend (Long, Long) -> Map<String, Long>,
        write: suspend (JournalEntryInput, Boolean, Boolean) -> ActivityWrite,
        now: Instant = Instant.now(),
    ): Int {
        suspend fun checkEnabled() {
            currentCoroutineContext().ensureActive()
            if (!isEnabled()) throw CancellationException("Health Connect resting pulse pairing disabled")
        }

        checkEnabled()
        val startMillis = now.minus(Duration.ofDays(BLOOD_PRESSURE_BACKFILL_DAYS)).toEpochMilli()
        val nowMillis = now.toEpochMilli()
        val missingById = missingPulseRecordIds(startMillis, nowMillis)
        if (missingById.isEmpty()) return 0

        val minTs = missingById.values.min()
        val maxTs = missingById.values.max()
        val matchedRecords = mutableListOf<BloodPressureRecord>()
        forEachRecord(
            BloodPressureRecord::class,
            TimeRangeFilter.between(Instant.ofEpochMilli(minTs - 1_000L), Instant.ofEpochMilli(maxTs + 1_000L)),
            ::checkEnabled,
        ) { record ->
            val id = record.metadata.id.trim()
            if (id.isNotEmpty() && healthConnectBloodPressureRecordId(id) in missingById) {
                matchedRecords += record
            }
        }
        if (matchedRecords.isEmpty()) return 0

        val candidates = mutableListOf<RestingPulseCandidate>()
        forEachRecord(
            RestingHeartRateRecord::class,
            TimeRangeFilter.between(
                Instant.ofEpochMilli(minTs - 60_000L),
                Instant.ofEpochMilli(maxTs + 60_000L),
            ),
            ::checkEnabled,
        ) { record ->
            candidates += RestingPulseCandidate(
                timeMillis = record.time.toEpochMilli(),
                bpm = record.beatsPerMinute.toInt(),
                originPackage = record.metadata.dataOrigin.packageName,
            )
        }
        if (candidates.isEmpty()) return 0

        var updated = 0
        for (bp in matchedRecords) {
            checkEnabled()
            val bpm = matchRestingPulseForBloodPressure(
                bp.time.toEpochMilli(),
                bp.metadata.dataOrigin.packageName,
                candidates,
            ) ?: continue
            val entry = bp.toJournalBloodPressure(context, bpm) ?: continue
            checkEnabled()
            if (write(entry, true, false) == ActivityWrite.UPDATED) {
                updated++
            }
        }
        return updated
    }

    suspend fun repairLegacyExerciseTitles(
        isEnabled: () -> Boolean,
        hasLegacyTitles: suspend (since: Long) -> Boolean,
        rename: suspend (recordId: String, title: String) -> Unit,
        now: Instant = Instant.now(),
    ) {
        val key = "health_connect_exercise_titles_repaired"
        if (preferences.getBoolean(key, false)) return
        val start = now.minus(Duration.ofDays(14))
        suspend fun checkEnabled() {
            currentCoroutineContext().ensureActive()
            if (!isEnabled()) throw CancellationException("Health Connect activity import disabled")
        }
        if (hasLegacyTitles(start.toEpochMilli())) {
            forEachRecord(ExerciseSessionRecord::class, TimeRangeFilter.between(start, now), ::checkEnabled) { session ->
                checkEnabled()
                val title = session.healthConnectExerciseTitle(context)
                if (title != LEGACY_HEALTH_CONNECT_EXERCISE_TITLE) {
                    rename(session.stableId("exercise", session.startTime, session.endTime), title)
                }
            }
        }
        checkEnabled()
        preferences.edit().putBoolean(key, true).apply()
    }

    private suspend fun <T : Record> forEachRecord(
        type: KClass<T>,
        range: TimeRangeFilter,
        checkEnabled: suspend () -> Unit,
        action: suspend (T) -> Unit,
    ) {
        var pageToken: String? = null
        do {
            checkEnabled()
            val page = client.readRecords(ReadRecordsRequest(type, range, pageToken = pageToken))
            page.records.forEach { action(it) }
            val nextPage = page.pageToken?.takeIf(String::isNotEmpty)
            check(nextPage == null || nextPage != pageToken) { "Health Connect read cursor did not advance" }
            pageToken = nextPage
        } while (pageToken != null)
    }
}

private fun ExerciseSessionRecord.toJournalActivity(context: Context): JournalEntryInput {
    val duration = activityMinutes(startTime, endTime)
    return JournalEntryInput(
        timestamp = startTime.toEpochMilli(),
        type = JournalEntryType.ACTIVITY,
        title = healthConnectExerciseTitle(context),
        note = notes,
        durationMinutes = duration,
        intensity = inferredHealthConnectWorkoutIntensity(duration),
        source = JournalEntrySource.HEALTH_CONNECT,
        sourceRecordId = stableId("exercise", startTime, endTime),
    )
}

/** Used by the forecast's imported entry, not evidence that the user chose an effort. */
internal fun inferredHealthConnectWorkoutIntensity(durationMinutes: Int): JournalIntensity = when {
    durationMinutes >= 75 -> JournalIntensity.INTENSE
    durationMinutes >= 25 -> JournalIntensity.MODERATE
    else -> JournalIntensity.LIGHT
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

internal fun healthConnectBloodPressureRecordId(recordId: String): String =
    "health_connect:blood_pressure:$recordId"

internal fun resolveHealthConnectOriginLabel(context: Context, packageName: String?): String? {
    val pkg = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return try {
        val pm = context.packageManager
        val appInfo = pm.getApplicationInfo(pkg, 0)
        pm.getApplicationLabel(appInfo).toString().trim().takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }
}

private fun BloodPressureRecord.toJournalBloodPressure(
    context: Context,
    pulseBpm: Int?,
): JournalEntryInput? {
    val systolicRaw = systolic.inMillimetersOfMercury
    val diastolicRaw = diastolic.inMillimetersOfMercury
    if (!systolicRaw.isFinite() || !diastolicRaw.isFinite()) return null
    val systolicVal = systolicRaw.roundToInt()
    val diastolicVal = diastolicRaw.roundToInt()
    if (systolicVal !in 40..300 || diastolicVal !in 20..200 || systolicVal <= diastolicVal) return null
    val recordKey = metadata.id.takeIf { it.isNotBlank() } ?: time.toEpochMilli().toString()
    val originLabel = resolveHealthConnectOriginLabel(context, metadata.dataOrigin.packageName)
    return JournalEntryInput(
        timestamp = time.toEpochMilli(),
        type = JournalEntryType.BLOOD_PRESSURE,
        title = context.getString(R.string.journal_type_blood_pressure),
        note = originLabel,
        systolicMmHg = systolicVal,
        diastolicMmHg = diastolicVal,
        pulseBpm = pulseBpm,
        source = JournalEntrySource.HEALTH_CONNECT,
        sourceRecordId = healthConnectBloodPressureRecordId(recordKey),
    )
}

private const val LAST_WEIGHT_RECORD_TIME = "health_connect_weight_last_record_time"
private const val WEIGHT_IMPORT_MAX_AGE_DAYS = 30L
private const val BLOOD_PRESSURE_CHANGES_TOKEN = "health_connect_blood_pressure_changes_token"
private const val BLOOD_PRESSURE_BACKFILL_DAYS = 30L
