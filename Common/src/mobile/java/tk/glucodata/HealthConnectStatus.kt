package tk.glucodata

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import kotlinx.coroutines.CancellationException

enum class HealthConnectSdkState {
    UNSUPPORTED,
    UNAVAILABLE,
    UPDATE_REQUIRED,
    AVAILABLE,
}

enum class HealthConnectConnectionStatus {
    UNAVAILABLE,
    UPDATE_REQUIRED,
    NOT_CONNECTED,
    PERMISSIONS_NEEDED,
    CONNECTED,
}

/**
 * Captures which Health Connect integrations were active before the user switched the
 * master toggle off, so switching it back on restores that exact set unless the user
 * manually toggled an integration in the meantime.
 */
data class HealthConnectPauseSnapshot(
    val glucoseExport: Boolean = false,
    val activityImport: Boolean = false,
    val weightImport: Boolean = false,
    val bloodPressureImport: Boolean = false,
    val heartRateImport: Boolean = false,
    val restingHeartRateImport: Boolean = false,
) {
    val isEmpty: Boolean
        get() = !glucoseExport && !activityImport && !weightImport &&
            !bloodPressureImport && !heartRateImport && !restingHeartRateImport

    fun encode(): String = buildList {
        if (glucoseExport) add(KEY_GLUCOSE)
        if (activityImport) add(KEY_ACTIVITY)
        if (weightImport) add(KEY_WEIGHT)
        if (bloodPressureImport) add(KEY_BLOOD_PRESSURE)
        if (heartRateImport) add(KEY_HEART_RATE)
        if (restingHeartRateImport) add(KEY_RESTING_HEART_RATE)
    }.joinToString(",")

    companion object {
        private const val KEY_GLUCOSE = "glucose"
        private const val KEY_ACTIVITY = "activity"
        private const val KEY_WEIGHT = "weight"
        private const val KEY_BLOOD_PRESSURE = "blood_pressure"
        private const val KEY_HEART_RATE = "heart_rate"
        private const val KEY_RESTING_HEART_RATE = "resting_heart_rate"

        fun decode(raw: String?): HealthConnectPauseSnapshot? {
            if (raw.isNullOrBlank()) return null
            val tokens = raw.split(',').mapTo(mutableSetOf()) { it.trim() }
            val snapshot = HealthConnectPauseSnapshot(
                glucoseExport = KEY_GLUCOSE in tokens,
                activityImport = KEY_ACTIVITY in tokens,
                weightImport = KEY_WEIGHT in tokens,
                bloodPressureImport = KEY_BLOOD_PRESSURE in tokens,
                heartRateImport = KEY_HEART_RATE in tokens,
                restingHeartRateImport = KEY_RESTING_HEART_RATE in tokens,
            )
            return snapshot.takeUnless { it.isEmpty }
        }
    }
}

data class HealthConnectPermissionState(
    val sdkState: HealthConnectSdkState,
    val writeGlucoseGranted: Boolean = false,
    val readStepsGranted: Boolean = false,
    val readExerciseGranted: Boolean = false,
    val readWeightGranted: Boolean = false,
    val readBloodPressureGranted: Boolean = false,
    val readHeartRateGranted: Boolean = false,
    val readRestingHeartRateGranted: Boolean = false,
    val readBackgroundGranted: Boolean = false,
    val supportsBackgroundRead: Boolean = false,
) {
    val isAvailable: Boolean
        get() = sdkState == HealthConnectSdkState.AVAILABLE

    val activityGranted: Boolean
        get() = readStepsGranted || readExerciseGranted

    val grantedCount: Int
        get() = listOf(
            writeGlucoseGranted,
            readStepsGranted,
            readExerciseGranted,
            readWeightGranted,
            readBloodPressureGranted,
            readHeartRateGranted,
            readRestingHeartRateGranted,
            supportsBackgroundRead && readBackgroundGranted,
        ).count { it }

    val totalKnownPermissions: Int
        get() = if (supportsBackgroundRead) 8 else 7

    /**
     * Core permissions missing for currently enabled integrations. Optional background read
     * is excluded here so a user who granted foreground access is not flagged as missing
     * required permissions.
     */
    fun missingRequiredPermissions(
        glucoseExport: Boolean,
        activityImport: Boolean,
        weightImport: Boolean = false,
        bloodPressureImport: Boolean = false,
        heartRateImport: Boolean = false,
        restingHeartRateImport: Boolean = false,
    ): Set<String> {
        if (!isAvailable) return emptySet()
        return buildSet {
            if (glucoseExport && !writeGlucoseGranted) add(HealthConnection.WRITE_GLUCOSE)
            if (activityImport && !activityGranted) {
                add(HealthConnectStatus.READ_STEPS)
                add(HealthConnectStatus.READ_EXERCISE)
            }
            if (weightImport && !readWeightGranted) add(HealthConnectStatus.READ_WEIGHT)
            if (bloodPressureImport && !readBloodPressureGranted) add(HealthConnectStatus.READ_BLOOD_PRESSURE)
            if (heartRateImport && !readHeartRateGranted) add(HealthConnectHeartRate.readPermission)
            if (restingHeartRateImport && !readRestingHeartRateGranted) {
                add(HealthConnectRestingHeartRate.readPermission)
            }
        }
    }

    /**
     * Permissions to request when the user taps the recovery CTA: every missing required
     * permission for enabled integrations, plus background read when a background-synced
     * import (activity, weight, or blood pressure) is missing its core permission and the
     * device supports it.
     */
    fun permissionsToRequest(
        glucoseExport: Boolean,
        activityImport: Boolean,
        weightImport: Boolean = false,
        bloodPressureImport: Boolean = false,
        heartRateImport: Boolean = false,
        restingHeartRateImport: Boolean = false,
    ): Set<String> {
        val missing = missingRequiredPermissions(
            glucoseExport, activityImport, weightImport, bloodPressureImport,
            heartRateImport, restingHeartRateImport,
        )
        if (missing.isEmpty()) return emptySet()
        val needsSyncBackground = (activityImport && !activityGranted) ||
            (weightImport && !readWeightGranted) ||
            (bloodPressureImport && !readBloodPressureGranted)
        return buildSet {
            addAll(missing)
            if (needsSyncBackground && supportsBackgroundRead && !readBackgroundGranted) {
                add(HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)
            }
        }
    }

    fun connectionStatus(
        glucoseExport: Boolean,
        activityImport: Boolean,
        weightImport: Boolean = false,
        bloodPressureImport: Boolean = false,
        heartRateImport: Boolean = false,
        restingHeartRateImport: Boolean = false,
    ): HealthConnectConnectionStatus = when {
        sdkState == HealthConnectSdkState.UPDATE_REQUIRED -> HealthConnectConnectionStatus.UPDATE_REQUIRED
        sdkState != HealthConnectSdkState.AVAILABLE -> HealthConnectConnectionStatus.UNAVAILABLE
        missingRequiredPermissions(
            glucoseExport, activityImport, weightImport, bloodPressureImport,
            heartRateImport, restingHeartRateImport,
        ).isNotEmpty() -> HealthConnectConnectionStatus.PERMISSIONS_NEEDED
        glucoseExport || activityImport || weightImport || bloodPressureImport ||
            heartRateImport || restingHeartRateImport -> HealthConnectConnectionStatus.CONNECTED
        else -> HealthConnectConnectionStatus.NOT_CONNECTED
    }

    companion object {
        fun fromGrantedPermissions(
            sdkState: HealthConnectSdkState,
            granted: Set<String>,
            supportsBackgroundRead: Boolean,
        ): HealthConnectPermissionState {
            if (sdkState != HealthConnectSdkState.AVAILABLE) {
                return HealthConnectPermissionState(sdkState = sdkState)
            }
            return HealthConnectPermissionState(
                sdkState = sdkState,
                writeGlucoseGranted = HealthConnection.WRITE_GLUCOSE in granted,
                readStepsGranted = HealthConnectStatus.READ_STEPS in granted,
                readExerciseGranted = HealthConnectStatus.READ_EXERCISE in granted,
                readWeightGranted = HealthConnectStatus.READ_WEIGHT in granted,
                readBloodPressureGranted = HealthConnectStatus.READ_BLOOD_PRESSURE in granted,
                readHeartRateGranted = HealthConnectHeartRate.readPermission in granted,
                readRestingHeartRateGranted = HealthConnectRestingHeartRate.readPermission in granted,
                readBackgroundGranted = supportsBackgroundRead &&
                    HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in granted,
                supportsBackgroundRead = supportsBackgroundRead,
            )
        }
    }
}

object HealthConnectStatus {
    private const val LOG_ID = "HealthConnectStatus"
    private const val ACTION_MANAGE_HEALTH_PERMISSIONS = "android.health.connect.action.MANAGE_HEALTH_PERMISSIONS"

    internal val READ_STEPS: String by lazy { HealthPermission.getReadPermission(StepsRecord::class) }
    internal val READ_EXERCISE: String by lazy { HealthPermission.getReadPermission(ExerciseSessionRecord::class) }
    internal val READ_WEIGHT: String by lazy { HealthPermission.getReadPermission(WeightRecord::class) }
    internal val READ_BLOOD_PRESSURE: String by lazy { HealthPermission.getReadPermission(BloodPressureRecord::class) }

    val isSupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

    suspend fun readPermissionState(context: Context): HealthConnectPermissionState {
        if (!isSupported) return HealthConnectPermissionState(HealthConnectSdkState.UNSUPPORTED)
        return try {
            when (HealthConnectClient.getSdkStatus(context)) {
                HealthConnectClient.SDK_AVAILABLE -> {
                    val client = HealthConnectClient.getOrCreate(context.applicationContext)
                    val granted = client.permissionController.getGrantedPermissions()
                    val supportsBackground = client.features.getFeatureStatus(
                        HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND
                    ) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
                    HealthConnectPermissionState.fromGrantedPermissions(
                        sdkState = HealthConnectSdkState.AVAILABLE,
                        granted = granted,
                        supportsBackgroundRead = supportsBackground,
                    )
                }
                HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED ->
                    HealthConnectPermissionState(HealthConnectSdkState.UPDATE_REQUIRED)
                else -> HealthConnectPermissionState(HealthConnectSdkState.UNAVAILABLE)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.i(LOG_ID, "status check failed: ${failure.javaClass.simpleName}")
            HealthConnectPermissionState(HealthConnectSdkState.UNAVAILABLE)
        }
    }

    /** Launches the Health Connect permission sheet for [permissions] without crashing if unavailable. */
    fun requestPermissions(activity: MainActivity?, permissions: Set<String>): Boolean {
        if (activity == null || permissions.isEmpty()) return false
        return try {
            val requester = activity.permHealth ?: return false
            requester.request(permissions)
            true
        } catch (failure: Exception) {
            Log.i(LOG_ID, "permission request failed: ${failure.javaClass.simpleName}")
            false
        }
    }

    /** Opens JugglucoNG's Health Connect permission screen when available, falling back to Health Connect settings. */
    fun openPermissions(context: Context): Boolean {
        if (!isSupported) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val manageIntent = Intent(ACTION_MANAGE_HEALTH_PERMISSIONS)
                .putExtra(Intent.EXTRA_PACKAGE_NAME, context.packageName)
            if (tryStartActivity(context, manageIntent)) return true
        }
        return openSettings(context)
    }

    /** Opens the system Health Connect settings screen, or the Play Store update sheet when required. */
    fun openSettings(context: Context): Boolean {
        if (!isSupported) return false
        val settingsIntent = Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)
        if (tryStartActivity(context, settingsIntent)) return true
        val activity = context as? MainActivity
        if (activity != null &&
            HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED
        ) {
            HealthConnection.openProviderStore(activity)
            return true
        }
        return false
    }

    fun openProviderStore(activity: MainActivity?) {
        activity?.let(HealthConnection::openProviderStore)
    }

    private fun tryStartActivity(context: Context, intent: Intent): Boolean {
        val launchIntent = if (context !is Activity) {
            Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            intent
        }
        return try {
            context.startActivity(launchIntent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (failure: SecurityException) {
            Log.i(LOG_ID, "unable to launch ${intent.action}: ${failure.javaClass.simpleName}")
            false
        }
    }
}
