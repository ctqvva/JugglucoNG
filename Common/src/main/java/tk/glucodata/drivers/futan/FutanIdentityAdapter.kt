package tk.glucodata.drivers.futan

import android.content.Context
import java.util.Locale
import tk.glucodata.Applic
import tk.glucodata.SuperGattCallback
import tk.glucodata.drivers.ManagedSensorIdentityAdapter
import tk.glucodata.drivers.ManagedSensorUiFamily

object FutanIdentityAdapter : ManagedSensorIdentityAdapter {

    override val uiFamily: ManagedSensorUiFamily = ManagedSensorUiFamily.FUTAN

    private fun owned(sensorId: String?): Boolean {
        val normalized = sensorId?.trim().takeIf { !it.isNullOrEmpty() } ?: return false
        val stored = Applic.app?.let { FutanPersistence.getSerialNumber(it) }.orEmpty()
        return stored.equals(normalized, ignoreCase = true)
    }

    override fun matchesCallbackId(callbackId: String?, sensorId: String): Boolean =
        callbackId?.trim()?.equals(sensorId.trim(), ignoreCase = true) == true

    override fun resolveCanonicalSensorId(sensorId: String?): String? =
        sensorId?.trim()?.takeIf { FutanPersistence.isValidSn(it) }

    override fun resolveCalibrationOwnerId(sensorId: String?): String? {
        val candidate = sensorId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (FutanLogRedaction.isExportAlias(candidate)) return candidate.uppercase(Locale.ROOT)
        if (FutanLogRedaction.isFutanIdentifier(candidate)) return FutanLogRedaction.exportAlias(candidate)
        return null
    }

    override fun resolveLogSafeSensorId(sensorId: String?): String? =
        if (FutanLogRedaction.isFutanIdentifier(sensorId)) FutanLogRedaction.REDACTED_SERIAL else null

    override fun resolveExportSafeSensorId(sensorId: String?): String? =
        if (FutanLogRedaction.isFutanIdentifier(sensorId)) FutanLogRedaction.exportAlias(sensorId) else null

    override fun isExportAlias(sensorId: String): Boolean = FutanLogRedaction.isExportAlias(sensorId)

    override fun applyMirroredUpdateInterval(
        context: Context,
        exportSafeSensorId: String,
        intervalSeconds: Int,
    ): Boolean = FutanRegistry.applyMirroredUpdateInterval(context, exportSafeSensorId, intervalSeconds)

    override fun hasPersistedManagedRecord(sensorId: String?): Boolean = owned(sensorId)

    override fun persistedSensorIds(context: Context): List<String> =
        FutanPersistence.getSerialNumber(context).let { if (it.isBlank()) emptyList() else listOf(it) }

    override fun resolveCallbackDataptr(sensorId: String?): Long? = if (owned(sensorId)) 0L else null

    override fun createManagedCallback(
        context: Context,
        sensorId: String,
        dataptr: Long,
    ): SuperGattCallback? {
        if (!owned(sensorId)) return null
        return FutanBleManager(sensorId, 0L).also {
            it.mActiveDeviceAddress = FutanPersistence.getLastBtAddress(context)
                .takeIf { address -> address.isNotBlank() }
        }
    }

    override fun removePersistedSensor(context: Context, sensorId: String?) {
        val stored = FutanPersistence.getSerialNumber(context)
        if (stored.isNotBlank() && stored.equals(sensorId?.trim(), ignoreCase = true)) {
            FutanPersistence.clear(context)
        }
    }

    override fun isExternallyManagedBleSensor(sensorId: String?): Boolean = owned(sensorId)

    override fun usesNativeDirectStreamShell(sensorId: String?): Boolean = owned(sensorId)

    override fun hasNativeSensorBacking(sensorId: String?): Boolean? = if (owned(sensorId)) false else null

    override fun shouldUseNativeHistorySync(sensorId: String?): Boolean? = if (owned(sensorId)) false else null
}
