package tk.glucodata.ui.screens

import android.text.format.DateUtils
import tk.glucodata.Applic
import tk.glucodata.Natives
import tk.glucodata.SensorOwnershipRuntime
import tk.glucodata.WearICanLifecycle
import tk.glucodata.WearICanLifecycleStore
import tk.glucodata.NotificationHistorySource
import tk.glucodata.SensorDisplayName
import tk.glucodata.drivers.ManagedSensorRuntime
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.ManagedSensorUiSnapshot
import tk.glucodata.drivers.ManagedSensorStatusPolicy

internal data class WearSensorPresentation(
    val displayName: String,
    val connectionStatus: String,
    val detailedStatus: String,
    val dayValueText: String,
    val lifecycleProgress: Float?,
    val startTimeMs: Long,
    val lastReadingMs: Long,
    val rssi: Int?,
)

private const val DAY_MS = 24L * 60L * 60L * 1000L

internal data class WearSensorLifecycle(
    val startTimeMs: Long,
    val dayValueText: String,
    val progress: Float?,
)

internal fun resolveWearSensorLifecycle(
    managed: ManagedSensorUiSnapshot?,
    nativeSnapshot: LongArray?,
    nowMs: Long,
    mirroredICan: WearICanLifecycle? = null,
): WearSensorLifecycle {
    if (mirroredICan != null) {
        val ageHours = ((nowMs - mirroredICan.startMs).coerceAtLeast(0L) / DateUtils.HOUR_IN_MILLIS).toInt()
        val summary = ManagedSensorStatusPolicy.resolveLifecycleSummary(
            startTimeMs = mirroredICan.startMs, officialEndMs = 0L, expectedEndMs = mirroredICan.expectedEndMs,
            sensorAgeHours = ageHours, nowMs = nowMs,
        )
        return WearSensorLifecycle(mirroredICan.startMs, summary.daysText, summary.progress)
    }
    val startTime = managed?.startTimeMs?.takeIf { it > 0L }
        ?: nativeSnapshot?.getOrNull(2)?.takeIf { it > 0L } ?: 0L
    // Once iCan has published its lifetime, keep showing it while following
    // the phone. A fresh generic mirror has no trusted duration; its native
    // end estimate is based on shell defaults and must not be used here.
    val wearMinutes = nativeSnapshot?.getOrNull(6)?.takeIf {
        nativeSnapshot.getOrNull(5) == ManagedSensorUiFamily.ICAN.nativeCode.toLong() && it in 1440L..65_535L
    }
    val persistedExpectedEnd = if (startTime > 0L && wearMinutes != null) {
        startTime + wearMinutes * DateUtils.MINUTE_IN_MILLIS
    } else 0L
    val expectedEnd = managed?.expectedEndMs?.takeIf { it > startTime } ?: persistedExpectedEnd
    val officialEnd = managed?.officialEndMs ?: 0L
    val ageHours = managed?.sensorAgeHours ?: if (startTime > 0L && wearMinutes != null) {
        ((nowMs - startTime).coerceAtLeast(0L) / DateUtils.HOUR_IN_MILLIS).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    } else -1
    val remainingHours = managed?.sensorRemainingHours ?: -1
    val hasKnownTotal = startTime > 0L && (
        expectedEnd > startTime || officialEnd > startTime || (ageHours >= 0 && remainingHours >= 0)
    )
    if (!hasKnownTotal) {
        val day = ageHours.takeIf { it >= 0 }?.let { it / 24 + 1 }
            ?: startTime.takeIf { it > 0L }?.let { ((nowMs - it).coerceAtLeast(0L) / DAY_MS + 1L).toInt() }
        return WearSensorLifecycle(startTime, day?.toString().orEmpty(), null)
    }
    val lifecycle = ManagedSensorStatusPolicy.resolveLifecycleSummary(
        startTimeMs = startTime,
        officialEndMs = officialEnd,
        expectedEndMs = expectedEnd,
        sensorRemainingHours = remainingHours,
        sensorAgeHours = ageHours,
        nowMs = nowMs,
    )
    return WearSensorLifecycle(startTime, lifecycle.daysText, lifecycle.progress)
}

internal fun loadWearSensorPresentation(sensorId: String, nowMs: Long): WearSensorPresentation {
    val managed = runCatching { ManagedSensorRuntime.resolveUiSnapshot(sensorId, sensorId) }.getOrNull()
    val nativeSnapshot = if (managed == null) {
        runCatching { Natives.getSensorUiSnapshot(sensorId) }.getOrNull()
    } else null
    // A disconnected local driver can still expose its retained shell; the current
    // phone source is authoritative while the watch is following it.
    val mirroredICan = if (!SensorOwnershipRuntime.readsLocally(sensorId))
        WearICanLifecycleStore.lookup(Applic.app, sensorId) else null
    val lifecycle = resolveWearSensorLifecycle(managed, nativeSnapshot, nowMs, mirroredICan)
    val managedReading = runCatching {
        ManagedSensorRuntime.resolveCurrentSnapshot(sensorId, Long.MAX_VALUE)?.timeMillis
    }.getOrNull()?.takeIf { it > 0L }
    val lastReading = managedReading ?: runCatching {
        NotificationHistorySource.getDisplayHistory(
            nowMs - 30L * DateUtils.DAY_IN_MILLIS,
            false,
            sensorId,
        ).lastOrNull()?.timestamp
    }.getOrNull()?.takeIf { it > 0L } ?: 0L

    return WearSensorPresentation(
        displayName = SensorDisplayName.resolve(sensorId, managedSnapshot = managed),
        connectionStatus = managed?.connectionStatus?.trim().orEmpty(),
        detailedStatus = managed?.recoveryHint?.takeIf { it.isNotBlank() } ?: managed?.detailedStatus?.trim().orEmpty(),
        dayValueText = lifecycle.dayValueText,
        lifecycleProgress = lifecycle.progress,
        startTimeMs = lifecycle.startTimeMs,
        lastReadingMs = lastReading,
        // 9999 is SuperGattCallback's "no RSSI read yet" sentinel; only a real
        // dBm figure may be shown ("9999 dBm" reached the watch UI).
        rssi = managed?.rssi?.takeIf { it in -120..0 },
    )
}

internal fun compactReadingAge(timestampMs: Long, nowMs: Long): String? {
    if (timestampMs <= 0L) return null
    val minutes = ((nowMs - timestampMs).coerceAtLeast(0L) / DateUtils.MINUTE_IN_MILLIS)
    return if (minutes < 60L) "${minutes}m" else "${minutes / 60L}h"
}
