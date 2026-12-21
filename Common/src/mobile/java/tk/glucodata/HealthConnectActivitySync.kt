package tk.glucodata

import android.content.Context
import android.os.Build
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.lifecycle.lifecycleScope
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import tk.glucodata.data.journal.JournalHumanProfile
import tk.glucodata.data.journal.JournalRepository

internal object HealthConnectActivitySync {
    private const val TAG = "HealthConnectActivity"
    private const val PREFS = "tk.glucodata_preferences"
    private const val ENABLED = "dashboard_journal_health_connect_activity_enabled"
    private const val WEIGHT_ENABLED = "dashboard_journal_health_connect_weight_enabled"
    private const val BLOOD_PRESSURE_ENABLED = "dashboard_journal_health_connect_blood_pressure_enabled"
    private const val RESTING_HEART_RATE_ENABLED = "dashboard_journal_health_connect_resting_heart_rate_enabled"
    private const val WORK = "health_connect_activity_import"
    private const val INTERVAL_MINUTES = 15L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val importLock = Mutex()
    private var foregroundJob: Job? = null
    private var foregroundActivity: MainActivity? = null

    enum class Trigger { ENABLED, FOREGROUND, PERMISSION_RESULT, PERIODIC }

    private fun preferences(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context) = preferences(context).getBoolean(ENABLED, false)

    fun isWeightEnabled(context: Context) = preferences(context).getBoolean(WEIGHT_ENABLED, false)

    fun isBloodPressureEnabled(context: Context) = preferences(context).getBoolean(BLOOD_PRESSURE_ENABLED, false)

    fun isRestingHeartRateEnabled(context: Context) =
        preferences(context).getBoolean(RESTING_HEART_RATE_ENABLED, false)

    fun setRestingHeartRateEnabled(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(RESTING_HEART_RATE_ENABLED, enabled).apply()
    }

    fun isAnyEnabled(context: Context) =
        isEnabled(context) || isWeightEnabled(context) || isBloodPressureEnabled(context)

    @JvmStatic
    fun initialize(context: Context) {
        if (Build.VERSION.SDK_INT < 28 || !isAnyEnabled(context)) return
        scope.launch {
            try {
                val access = withContext(Dispatchers.IO) { readAccess(context) }
                if (access?.canReadInBackground == true) schedule(context, true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.i(TAG, "startup scheduling failed: ${failure.javaClass.simpleName}")
            }
        }
    }

    fun setEnabled(context: Context, activity: MainActivity?, enabled: Boolean) =
        setImportEnabled(context, activity, ENABLED, enabled)

    fun setWeightEnabled(context: Context, activity: MainActivity?, enabled: Boolean) =
        setImportEnabled(context, activity, WEIGHT_ENABLED, enabled)

    fun setBloodPressureEnabled(context: Context, activity: MainActivity?, enabled: Boolean) =
        setImportEnabled(context, activity, BLOOD_PRESSURE_ENABLED, enabled)

    private fun setImportEnabled(context: Context, activity: MainActivity?, key: String, enabled: Boolean) {
        preferences(context).edit().putBoolean(key, enabled).apply()
        if (!enabled) {
            if (!isAnyEnabled(context)) {
                foregroundJob?.cancel()
                schedule(context, false)
            }
        } else if (activity != null) {
            refresh(activity, Trigger.ENABLED)
        }
    }

    fun pause(activity: MainActivity) {
        if (foregroundActivity !== activity) return
        foregroundActivity = null
        foregroundJob?.cancel()
        foregroundJob = null
    }

    fun refresh(activity: MainActivity, trigger: Trigger) {
        if (Build.VERSION.SDK_INT < 28 || !isAnyEnabled(activity)) return
        foregroundJob?.cancel()
        foregroundActivity = activity
        foregroundJob = activity.lifecycleScope.launch {
            Log.i(TAG, "import started trigger=$trigger")
            try {
                val sdk = HealthConnectClient.getSdkStatus(activity)
                if (sdk != HealthConnectClient.SDK_AVAILABLE) {
                    schedule(activity, false)
                    Log.i(TAG, "import skipped trigger=$trigger sdk=$sdk")
                    if (trigger == Trigger.ENABLED &&
                        sdk == HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED
                    ) {
                        HealthConnection.openProviderStore(activity)
                    }
                    return@launch
                }
                val access = withContext(Dispatchers.IO) { readAccess(activity) } ?: return@launch
                schedule(activity, access.canReadInBackground)
                if (trigger == Trigger.ENABLED && access.missingPermissions.isNotEmpty()) {
                    activity.permHealth?.request(access.missingPermissions)
                    // The launcher result and the next foreground resume both refresh the grant set.
                    return@launch
                }
                withContext(Dispatchers.IO) { import(activity, access, trigger) }
            } catch (cancelled: CancellationException) {
                Log.i(TAG, "import cancelled trigger=$trigger")
                throw cancelled
            } catch (failure: Exception) {
                logFailure(trigger, failure)
            }
        }
    }

    private fun schedule(context: Context, allowed: Boolean) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        if (!allowed || !isAnyEnabled(context)) {
            workManager.cancelUniqueWork(WORK)
            return
        }
        val request = PeriodicWorkRequestBuilder<HealthConnectActivityWorker>(INTERVAL_MINUTES, TimeUnit.MINUTES)
            .setInitialDelay(INTERVAL_MINUTES, TimeUnit.MINUTES)
            .build()
        workManager.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    private suspend fun readAccess(context: Context): ActivityAccess? {
        if (Build.VERSION.SDK_INT < 28 ||
            HealthConnectClient.getSdkStatus(context) != HealthConnectClient.SDK_AVAILABLE
        ) return null
        val client = HealthConnectClient.getOrCreate(context.applicationContext)
        val supportsBackground = client.features.getFeatureStatus(
            HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND
        ) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
        return ActivityAccess(
            client,
            healthConnectActivityPermissions(
                client.permissionController.getGrantedPermissions(), supportsBackground,
                isEnabled(context), isWeightEnabled(context), isBloodPressureEnabled(context),
            ),
        )
    }

    private class ActivityAccess(val client: HealthConnectClient, val permissions: ActivityPermissions) {
        val missingPermissions get() = permissions.missing
        val canReadInBackground get() = permissions.canReadInBackground
    }

    suspend fun runPeriodic(context: Context) {
        val trigger = Trigger.PERIODIC
        Log.i(TAG, "import started trigger=$trigger")
        if (!isAnyEnabled(context)) {
            Log.i(TAG, "import skipped trigger=$trigger disabled")
            return
        }
        val access = readAccess(context)
        if (access == null) {
            Log.i(TAG, "import skipped trigger=$trigger SDK unavailable")
            return
        }
        import(context, access, trigger)
    }

    private suspend fun import(context: Context, access: ActivityAccess, trigger: Trigger) {
        importLock.withLock {
            if (!isAnyEnabled(context)) return
            // A run may have waited behind another importer. Check current grants before reading.
            val granted = access.client.permissionController.getGrantedPermissions()
            val permissions = healthConnectActivityPermissions(
                granted,
                access.permissions.supportsBackground,
                isEnabled(context), isWeightEnabled(context), isBloodPressureEnabled(context),
            )
            val hasRestingHrPermission = HealthConnectRestingHeartRate.readPermission in granted
            Log.i(TAG, "permissions trigger=$trigger exercise=${permissions.exercise} " +
                "steps=${permissions.steps} weight=${permissions.weight} " +
                "bloodPressure=${permissions.bloodPressure} background=${permissions.background}")
            if (!permissions.exercise && !permissions.steps && !permissions.weight && !permissions.bloodPressure) return
            if (trigger == Trigger.PERIODIC && !permissions.canReadInBackground) return

            val repository = JournalRepository()
            val importer = HealthConnectActivityImporter(context, access.client, preferences(context))
            // Activity and weight are independent imports: a failure in one must
            // not block the other. The first failure is rethrown after both have
            // run so the periodic worker keeps its bounded retry; callers log it.
            var firstFailure: Exception? = null
            var cancellation: CancellationException? = null
            if (isEnabled(context) && (permissions.exercise || permissions.steps)) {
                try {
                    val counts = importer.sync(
                        permissions,
                        isEnabled = { isEnabled(context) },
                        write = repository::upsertHealthConnectActivity,
                    )
                    Log.i(TAG, "import finished trigger=$trigger exercise=${counts.exercise} steps=${counts.steps} " +
                        "inserted=${counts.inserted} updated=${counts.updated} unchanged=${counts.unchanged} " +
                        "filtered=${counts.filtered} deletedAtSource=${counts.deleted}")
                    if (permissions.exercise) {
                        importer.repairLegacyExerciseTitles(
                            isEnabled = { isEnabled(context) },
                            hasLegacyTitles = repository::hasLegacyHealthConnectExerciseTitles,
                            rename = repository::renameLegacyHealthConnectExercise,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    // The importer also throws this when its import was disabled
                    // mid-run; only a real coroutine cancellation propagates, and
                    // only after the weight import below has had its turn.
                    if (!currentCoroutineContext().isActive) cancellation = cancelled
                } catch (failure: Exception) {
                    if (firstFailure == null) firstFailure = failure
                }
            }
            if (isWeightEnabled(context) && permissions.weight) {
                try {
                    val updated = importer.syncLatestWeight(
                        isEnabled = { isWeightEnabled(context) },
                        write = { kg -> JournalHumanProfile.setBodyWeightKg(context, kg) },
                    )
                    Log.i(TAG, "weight import finished trigger=$trigger updated=$updated")
                    // The settings screen reads the weight from DashboardViewModel state;
                    // without this it would keep showing (and could re-save) the old value.
                    if (updated) UiRefreshBus.requestDataRefresh()
                } catch (cancelled: CancellationException) {
                    if (!currentCoroutineContext().isActive) cancellation = cancelled
                } catch (failure: Exception) {
                    if (firstFailure == null) firstFailure = failure
                }
            }
            if (isBloodPressureEnabled(context) && permissions.bloodPressure) {
                try {
                    val counts = importer.syncBloodPressure(
                        isEnabled = { isBloodPressureEnabled(context) },
                        write = repository::upsertHealthConnectBloodPressure,
                        deleteUntouched = repository::deleteUntouchedHealthConnectBloodPressure,
                        reconcileWindow = repository::reconcileUntouchedHealthConnectBloodPressure,
                        pulseForRecord = { bp ->
                            if (!hasRestingHrPermission || !isRestingHeartRateEnabled(context)) {
                                BloodPressurePulseLookup.PreserveExisting
                            } else {
                                try {
                                    val bpm = findMatchingRestingPulse(access.client, bp)
                                    if (!isRestingHeartRateEnabled(context)) {
                                        BloodPressurePulseLookup.PreserveExisting
                                    } else if (bpm != null) {
                                        BloodPressurePulseLookup.Matched(bpm)
                                    } else {
                                        BloodPressurePulseLookup.None
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    BloodPressurePulseLookup.PreserveExisting
                                }
                            }
                        },
                    )
                    val pairedExisting = if (hasRestingHrPermission &&
                        isBloodPressureEnabled(context) &&
                        isRestingHeartRateEnabled(context)
                    ) {
                        try {
                            importer.backfillMissingBloodPressurePulses(
                                isEnabled = {
                                    isBloodPressureEnabled(context) && isRestingHeartRateEnabled(context)
                                },
                                missingPulseRecordIds = repository::untouchedHealthConnectBloodPressureMissingPulse,
                                write = repository::upsertHealthConnectBloodPressure,
                            )
                        } catch (cancelled: CancellationException) {
                            if (!currentCoroutineContext().isActive) throw cancelled
                            0
                        } catch (_: Exception) {
                            0
                        }
                    } else {
                        0
                    }
                    if (pairedExisting > 0) UiRefreshBus.requestDataRefresh()
                    Log.i(TAG, "blood pressure import finished trigger=$trigger records=${counts.records} " +
                        "inserted=${counts.inserted} updated=${counts.updated} unchanged=${counts.unchanged} " +
                        "filtered=${counts.filtered} deleted=${counts.deleted} pairedExisting=$pairedExisting")
                } catch (cancelled: CancellationException) {
                    if (!currentCoroutineContext().isActive) cancellation = cancelled
                } catch (failure: Exception) {
                    if (firstFailure == null) firstFailure = failure
                }
            }
            cancellation?.let { throw it }
            firstFailure?.let { throw it }
        }
    }

    fun logFailure(trigger: Trigger, failure: Exception) {
        Log.i(TAG, "import failed trigger=$trigger reason=${failure.javaClass.simpleName}")
    }
}

internal data class ActivityPermissions(
    val exercise: Boolean,
    val steps: Boolean,
    val weight: Boolean,
    val bloodPressure: Boolean,
    val background: Boolean,
    val supportsBackground: Boolean,
    val missing: Set<String>,
) {
    val canReadInBackground get() = background && (exercise || steps || weight || bloodPressure)
}

internal fun healthConnectActivityPermissions(
    granted: Set<String>,
    supportsBackground: Boolean,
    activityEnabled: Boolean = true,
    weightEnabled: Boolean = false,
    bloodPressureEnabled: Boolean = false,
): ActivityPermissions {
    val exercise = HealthPermission.getReadPermission(ExerciseSessionRecord::class)
    val steps = HealthPermission.getReadPermission(StepsRecord::class)
    val weight = HealthPermission.getReadPermission(WeightRecord::class)
    val bloodPressure = HealthPermission.getReadPermission(BloodPressureRecord::class)
    val background = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
    val reads = buildSet {
        if (activityEnabled) { add(exercise); add(steps) }
        if (weightEnabled) add(weight)
        if (bloodPressureEnabled) add(bloodPressure)
    }
    val requested = if (supportsBackground && reads.isNotEmpty()) reads + background else reads
    return ActivityPermissions(
        activityEnabled && exercise in granted,
        activityEnabled && steps in granted,
        weightEnabled && weight in granted,
        bloodPressureEnabled && bloodPressure in granted,
        supportsBackground && background in granted,
        supportsBackground,
        requested - granted,
    )
}

class HealthConnectActivityWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        HealthConnectActivitySync.runPeriodic(applicationContext)
        Result.success()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        HealthConnectActivitySync.logFailure(HealthConnectActivitySync.Trigger.PERIODIC, failure)
        // Permission races wait for the next regular run. Bound retries for provider failures.
        if (failure !is SecurityException && runAttemptCount < 2) Result.retry() else Result.success()
    }
}
