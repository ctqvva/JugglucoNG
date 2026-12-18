package tk.glucodata

import androidx.health.connect.client.records.metadata.Metadata
import tk.glucodata.drivers.ManagedSensorUiFamily

/** Idempotent Libre 3 and Ottai replay: one client record per native minute slot. */
object HealthConnectRecordMetadata {
    /** Pairing removal keeps native history, so it must also keep that history's client IDs. */
    internal fun prefixForSensor(sensorPtr: Long, sensorName: String, startSeconds: Long): String? =
        when (Natives.getSensorManagedFamilyFromSensorptr(sensorPtr)) {
            ManagedSensorUiFamily.LIBRE3.nativeCode -> "libre3:$sensorName:$startSeconds:"
            ManagedSensorUiFamily.OTTAI.nativeCode -> "ottai:$sensorName:"
            else -> null
        }

    // Replayed slots must supersede the prior version even after a clock rollback or restart.
    @Synchronized
    internal fun exportVersion(prefix: String?): Long {
        val now = System.currentTimeMillis()
        if (prefix?.startsWith("ottai:") != true) return now
        val prefs = checkNotNull(Applic.app).getSharedPreferences("health_export", android.content.Context.MODE_PRIVATE)
        val version = maxOf(now, prefs.getLong("ottai_version", 0L) + 1L)
        check(prefs.edit().putLong("ottai_version", version).commit())
        return version
    }

    @JvmStatic
    fun forReading(base: Metadata, prefix: String?, startSeconds: Long, timeSeconds: Long, version: Long): Metadata {
        if (prefix == null) return base
        // Ottai's initial start estimate can move. A stored minute keeps its identity.
        val slot = if (prefix.startsWith("ottai:")) timeSeconds / 60L else (timeSeconds - startSeconds) / 60L
        return Metadata.unknownRecordingMethod(
            device = base.device,
            clientRecordId = prefix + slot,
            clientRecordVersion = version,
        )
    }
}
