// JugglucoNG — AiDex CGM3 (G9) driver
// Cgm3IdentityAdapter.kt — ManagedSensorIdentityAdapter for G9 transmitters (`G9-*`).
//
// Shares ManagedSensorUiFamily.AIDEX with AiDEX X so no disk-format or Clone
// enum change is needed, while owning only the `G9-` namespace.

package tk.glucodata.drivers.aidex.cgm3

import android.content.Context
import tk.glucodata.Applic
import tk.glucodata.SuperGattCallback
import tk.glucodata.drivers.ManagedSensorIdentityAdapter
import tk.glucodata.drivers.ManagedSensorUiFamily

object Cgm3IdentityAdapter : ManagedSensorIdentityAdapter {

    override val uiFamily: ManagedSensorUiFamily = ManagedSensorUiFamily.AIDEX

    private fun normalized(sensorId: String?): String? =
        sensorId?.trim()?.takeIf { it.isNotEmpty() }

    override fun matchesCallbackId(callbackId: String?, sensorId: String): Boolean {
        val normalizedCb = normalized(callbackId) ?: return false
        if (!Cgm3SerialIdentity.isCgm3SensorId(normalizedCb)) return false
        val normalizedTarget = normalized(sensorId) ?: return false
        return normalizedCb.equals(normalizedTarget, ignoreCase = true) ||
            Cgm3SerialIdentity.bareSerial(normalizedCb)
                .equals(Cgm3SerialIdentity.bareSerial(normalizedTarget), ignoreCase = true)
    }

    override fun resolveCanonicalSensorId(sensorId: String?): String? {
        val raw = normalized(sensorId) ?: return null
        if (Cgm3SerialIdentity.isCgm3SensorId(raw)) {
            return Cgm3SerialIdentity.canonicalFromSerialOrName(raw)
        }
        val context = Applic.app ?: return null
        return persistedSensorIds(context).firstOrNull { matchesCallbackId(it, raw) }
    }

    override fun resolveStableStorageSensorId(sensorId: String?): String? =
        resolveCanonicalSensorId(sensorId)

    override fun hasPersistedManagedRecord(sensorId: String?): Boolean {
        val raw = normalized(sensorId) ?: return false
        val context = Applic.app ?: return false
        return persistedSensorIds(context).any { matchesCallbackId(it, raw) }
    }

    override fun persistedSensorIds(context: Context): List<String> =
        Cgm3Persistence.persistedSensorIds(context)

    override fun resolveCallbackDataptr(sensorId: String?): Long? =
        if (hasPersistedManagedRecord(sensorId)) 0L else null

    override fun createManagedCallback(
        context: Context,
        sensorId: String,
        dataptr: Long,
    ): SuperGattCallback? {
        val canonical = resolveCanonicalSensorId(sensorId) ?: return null
        if (!Cgm3SerialIdentity.isCgm3SensorId(canonical)) return null
        return Cgm3Registry.createBleManager(canonical, 0L).also { cb ->
            val record = Cgm3Persistence.loadRecord(context, canonical)
            cb.mActiveDeviceAddress = record?.btAddress?.takeIf { it.isNotBlank() }
        }
    }

    override fun removePersistedSensor(context: Context, sensorId: String?) {
        val canonical = resolveCanonicalSensorId(sensorId) ?: return
        Cgm3Persistence.removeSensor(context, canonical)
    }

    override fun isExternallyManagedBleSensor(sensorId: String?): Boolean =
        Cgm3SerialIdentity.isCgm3SensorId(sensorId) || hasPersistedManagedRecord(sensorId)

    override fun usesNativeDirectStreamShell(sensorId: String?): Boolean =
        isExternallyManagedBleSensor(sensorId)

    override fun hasNativeSensorBacking(sensorId: String?): Boolean? =
        if (isExternallyManagedBleSensor(sensorId)) false else null

    override fun shouldUseNativeHistorySync(sensorId: String?): Boolean? =
        if (isExternallyManagedBleSensor(sensorId)) false else null
}
