// ZikiIdentityAdapter.kt — identity seam for the managed Ziki patch.

package tk.glucodata.drivers.ziki

import android.content.Context
import tk.glucodata.Applic
import tk.glucodata.SuperGattCallback
import tk.glucodata.drivers.ManagedSensorIdentityAdapter
import tk.glucodata.drivers.ManagedSensorUiFamily

object ZikiIdentityAdapter : ManagedSensorIdentityAdapter {

    override val uiFamily: ManagedSensorUiFamily = ManagedSensorUiFamily.ZIKI

    override fun matchesCallbackId(callbackId: String?, sensorId: String): Boolean =
        ZikiConstants.codesMatch(callbackId, sensorId)

    override fun resolveCanonicalSensorId(sensorId: String?): String? {
        val normalized = ZikiConstants.normalizeSensorCode(sensorId) ?: return null
        val context = Applic.app ?: return normalized
        return normalized.takeIf {
            ZikiPersistence.sensorCode(context)?.equals(it, ignoreCase = true) == true
        }
    }

    override fun resolveNativeSensorName(sensorId: String?): String? =
        if (hasPersistedManagedRecord(sensorId)) ZikiConstants.normalizeSensorCode(sensorId) else null

    override fun resolveCallbackDataptr(sensorId: String?): Long? =
        if (hasPersistedManagedRecord(sensorId)) 0L else null

    override fun hasPersistedManagedRecord(sensorId: String?): Boolean {
        val context = Applic.app ?: return false
        val stored = ZikiPersistence.sensorCode(context) ?: return false
        return ZikiConstants.codesMatch(stored, sensorId)
    }

    override fun persistedSensorIds(context: Context): List<String> =
        ZikiPersistence.sensorCode(context)?.let(::listOf).orEmpty()

    override fun createManagedCallback(
        context: Context,
        sensorId: String,
        dataptr: Long,
    ): SuperGattCallback? {
        if (!hasPersistedManagedRecord(sensorId)) return null
        val code = ZikiPersistence.sensorCode(context) ?: return null
        return ZikiBleManager(code, 0L).also {
            it.mActiveDeviceAddress = ZikiPersistence.lastAddress(context).takeIf(String::isNotBlank)
        }
    }

    override fun removePersistedSensor(context: Context, sensorId: String?) {
        val stored = ZikiPersistence.sensorCode(context) ?: return
        if (ZikiConstants.codesMatch(stored, sensorId)) {
            ZikiPersistence.clear(context)
        }
    }

    override fun isExternallyManagedBleSensor(sensorId: String?): Boolean =
        hasPersistedManagedRecord(sensorId)

    override fun usesNativeDirectStreamShell(sensorId: String?): Boolean =
        hasPersistedManagedRecord(sensorId)

    override fun hasNativeSensorBacking(sensorId: String?): Boolean? =
        if (hasPersistedManagedRecord(sensorId)) false else null

    override fun shouldUseNativeHistorySync(sensorId: String?): Boolean? =
        if (hasPersistedManagedRecord(sensorId)) false else null
}
