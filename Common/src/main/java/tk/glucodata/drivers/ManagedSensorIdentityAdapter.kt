package tk.glucodata.drivers

import android.content.Context
import tk.glucodata.SuperGattCallback

/**
 * Vendor-specific identity adapter for managed BLE sensors.
 *
 * Shared code should not know vendor id formats, provisional ids, or native aliases.
 * It should ask these adapters instead.
 */
interface ManagedSensorIdentityAdapter {

    /**
     * Which family this adapter's sensors belong to. Lets shared code name a
     * sensor from its persisted record alone, with no live driver to ask.
     */
    val uiFamily: ManagedSensorUiFamily

    fun matchesCallbackId(callbackId: String?, sensorId: String): Boolean = false

    fun resolveCanonicalSensorId(sensorId: String?): String? = null

    /**
     * The sensor whose calibrations [sensorId] shares, when an older driver kept the same physical
     * sensor under a separate record. Only calibrations follow it: storage, history and removal
     * still treat the two records as different sensors. Must depend on the id alone: calibration
     * results are cached, and pairing or forgetting a sensor does not drop them.
     */
    fun resolveCalibrationOwnerId(sensorId: String?): String? = null

    /**
     * Log-safe replacement when [sensorId] embeds credentials that must not appear in cleartext
     * shared logs. Return null when [sensorId] is already safe to log.
     */
    fun resolveLogSafeSensorId(sensorId: String?): String? = null

    /**
     * Stable, non-reversible identifier for external history/backup exports when [sensorId]
     * carries credentials that must not leave the device. Adapters overriding this should also
     * override [resolveCalibrationOwnerId] so restored calibrations and enablement keyed by the
     * export-safe id still apply to the physical sensor.
     */
    fun resolveExportSafeSensorId(sensorId: String?): String? = null

    /** Whether this is a logical export alias rather than a local pairing identifier. */
    fun isExportAlias(sensorId: String): Boolean = false

    /**
     * Applies a phone-mirrored update interval on the sensor-owning device when
     * [exportSafeSensorId] matches an active sensor managed by this adapter.
     */
    fun applyMirroredUpdateInterval(
        context: Context,
        exportSafeSensorId: String,
        intervalSeconds: Int,
    ): Boolean = false

    fun resolveStableStorageSensorId(sensorId: String?): String? = resolveCanonicalSensorId(sensorId)

    fun resolveNativeSensorName(sensorId: String?): String? = null

    /**
     * Optional driver-owned callback dataptr resolution.
     *
     * Return null to let shared code use its legacy native-stream lookup.
     * Return 0 when the managed callback should be restored without a native
     * stream dataptr and the driver owns any native-shell interaction itself.
     */
    fun resolveCallbackDataptr(sensorId: String?): Long? = null

    fun hasPersistedManagedRecord(sensorId: String?): Boolean = false

    fun persistedSensorIds(context: Context): List<String> = emptyList()

    fun createManagedCallback(context: Context, sensorId: String, dataptr: Long): SuperGattCallback? = null

    fun removePersistedSensor(context: Context, sensorId: String?) {}

    fun resolveNativeHistorySensorNames(sensorId: String?): List<String> = emptyList()

    fun isExternallyManagedBleSensor(sensorId: String?): Boolean = false

    fun usesNativeDirectStreamShell(sensorId: String?): Boolean = false

    fun hasNativeSensorBacking(sensorId: String?): Boolean? = null

    fun shouldUseNativeHistorySync(sensorId: String?): Boolean? = null
}
