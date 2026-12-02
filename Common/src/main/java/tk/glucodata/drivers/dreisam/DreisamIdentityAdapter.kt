package tk.glucodata.drivers.dreisam

import android.content.Context
import tk.glucodata.Applic
import tk.glucodata.SuperGattCallback
import tk.glucodata.drivers.ManagedSensorIdentityAdapter
import tk.glucodata.drivers.ManagedSensorUiFamily

object DreisamIdentityAdapter : ManagedSensorIdentityAdapter {
    override val uiFamily = ManagedSensorUiFamily.DREISAM

    private fun config() = if (Applic.isWearable) null else Applic.app?.let(DreisamRegistry::load)

    override fun matchesCallbackId(callbackId: String?, sensorId: String): Boolean {
        val candidate = callbackId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val other = sensorId.trim().takeIf { it.isNotEmpty() } ?: return false
        if (candidate.equals(other, ignoreCase = true)) return true
        val current = config() ?: return false
        return candidate.equals(current.sensorId, ignoreCase = true) &&
            other.equals(current.sensorId, ignoreCase = true)
    }

    override fun resolveCanonicalSensorId(sensorId: String?): String? {
        val raw = sensorId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val current = config() ?: return null
        return current.sensorId.takeIf { it.equals(raw, ignoreCase = true) }
    }

    override fun resolveStableStorageSensorId(sensorId: String?): String? = resolveCanonicalSensorId(sensorId)

    override fun resolveCallbackDataptr(sensorId: String?): Long? =
        resolveCanonicalSensorId(sensorId)?.let { 0L }

    override fun hasPersistedManagedRecord(sensorId: String?): Boolean {
        val current = config() ?: return false
        return current.code.isNotBlank() && current.sensorId.equals(sensorId?.trim(), ignoreCase = true)
    }

    override fun persistedSensorIds(context: Context): List<String> =
        if (Applic.isWearable) emptyList() else DreisamRegistry.persistedSensorIds(context)

    override fun createManagedCallback(context: Context, sensorId: String, dataptr: Long): SuperGattCallback? =
        if (Applic.isWearable) null else DreisamRegistry.createRestoredCallback(context, sensorId, dataptr)

    override fun removePersistedSensor(context: Context, sensorId: String?) {
        val current = DreisamRegistry.load(context)
        if (current.sensorId.equals(sensorId?.trim(), ignoreCase = true)) {
            DreisamRegistry.removeActiveSensor(context)
        }
    }

    override fun isExternallyManagedBleSensor(sensorId: String?): Boolean =
        resolveCanonicalSensorId(sensorId) != null

    override fun hasNativeSensorBacking(sensorId: String?): Boolean? =
        resolveCanonicalSensorId(sensorId)?.let { false }

    override fun shouldUseNativeHistorySync(sensorId: String?): Boolean? =
        resolveCanonicalSensorId(sensorId)?.let { false }
}
