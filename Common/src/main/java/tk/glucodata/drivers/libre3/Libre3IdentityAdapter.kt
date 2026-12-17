// Libre3IdentityAdapter.kt — managed identity seam for Kotlin-driven Libre 3 sensors.
//
// A managed Libre 3 is identified by its 9-character printed serial (e.g. "0D1234ABC"). The legacy
// native path names the same sensor "E07A-XX" + serial; the two never share a record, and this
// adapter deliberately does not claim the legacy name, so removing one can never remove the other.

package tk.glucodata.drivers.libre3

import android.content.Context
import tk.glucodata.Applic
import tk.glucodata.Natives
import tk.glucodata.SuperGattCallback
import tk.glucodata.drivers.ManagedSensorIdentityAdapter
import tk.glucodata.drivers.ManagedSensorUiFamily

object Libre3IdentityAdapter : ManagedSensorIdentityAdapter {

    /** Sensoren::shortsensorname_chars strips the first 5 chars from non-"X-" names. */
    private const val NATIVE_SHORT_PREFIX_LENGTH = 5
    private val MANAGED_SERIAL = Regex("[0-9A-Z]{9}", RegexOption.IGNORE_CASE)

    /** The legacy native record name for the same physical sensor (Sensoren::namelibre3). */
    fun legacyNativeName(serial: String): String = "E07A-XX$serial"

    /** The 11-character name native hands the legacy callback (getSensorName): "XX<serial>". */
    fun legacyShortName(serial: String): String = legacyNativeName(serial).takeLast(11)

    fun sameSensor(a: String?, b: String?): Boolean {
        val x = a?.trim().takeIf { !it.isNullOrEmpty() } ?: return false
        val y = b?.trim().takeIf { !it.isNullOrEmpty() } ?: return false
        return x.equals(y, ignoreCase = true)
    }

    /**
     * Native's mirror shell for a 9-char managed serial (e.g. "0D1234ABC") has short name
     * `name + 5` ("4ABC"). Only 4 chars remain, so another sensor could share the same suffix:
     * when native already resolves the short name to a different sensor, do not claim it.
     */
    internal fun isNativeShortForm(short: String?, serial: String?): Boolean {
        val s = short?.trim().takeIf { !it.isNullOrEmpty() } ?: return false
        val full = serial?.trim().takeIf { !it.isNullOrEmpty() } ?: return false
        if (!MANAGED_SERIAL.matches(full)) {
            return false
        }
        return s.equals(full.substring(NATIVE_SHORT_PREFIX_LENGTH), ignoreCase = true)
    }

    private fun isNativeAliasOf(short: String?, serial: String?): Boolean {
        if (!isNativeShortForm(short, serial)) return false
        val normalizedShort = short!!.trim()
        val normalizedSerial = serial!!.trim()
        val owner = runCatching { Natives.resolveFullSensorName(normalizedShort) }.getOrNull()?.trim()
        if (!owner.isNullOrEmpty()) {
            return owner.equals(normalizedSerial, ignoreCase = true)
        }
        val ctx = Applic.app ?: return false
        val matchingPersisted = Libre3Persistence.sensorIds(ctx).filter { isNativeShortForm(normalizedShort, it) }
        return matchingPersisted.size == 1 && matchingPersisted[0].equals(normalizedSerial, ignoreCase = true)
    }

    override val uiFamily: ManagedSensorUiFamily = ManagedSensorUiFamily.LIBRE3

    private fun stored(sensorId: String?): String? {
        val ctx = Applic.app ?: return null
        val id = sensorId?.trim().takeIf { !it.isNullOrEmpty() } ?: return null
        return Libre3Persistence.sensorIds(ctx).firstOrNull { it.equals(id, ignoreCase = true) }
    }

    /** The native mirror's shortened name, which must not become a generic callback of its own. */
    private fun storedAlias(sensorId: String?): String? {
        val ctx = Applic.app ?: return null
        val id = sensorId?.trim().takeIf { !it.isNullOrEmpty() } ?: return null
        return Libre3Persistence.sensorIds(ctx).firstOrNull { isNativeAliasOf(id, it) }
    }

    override fun matchesCallbackId(callbackId: String?, sensorId: String): Boolean =
        sameSensor(callbackId, sensorId) ||
            isNativeAliasOf(callbackId, sensorId) ||
            isNativeAliasOf(sensorId, callbackId)

    override fun resolveCanonicalSensorId(sensorId: String?): String? = stored(sensorId)

    private val LEGACY_NAME = Regex("(?:E07A-)?XX([0-9A-Z]{9})", RegexOption.IGNORE_CASE)

    /** The printed serial from a full or short legacy native name. */
    internal fun serialFromLegacyName(sensorId: String?): String? =
        sensorId?.trim()?.let { LEGACY_NAME.matchEntire(it) }?.groupValues?.get(1)?.uppercase()

    /**
     * Calibrations entered under the legacy record apply to the same serial here, in both spellings
     * the legacy driver handed out. By name alone, so they also hold for a forgotten sensor's
     * history, on a Clone receiver, and on a watch whose phone still names the old record.
     */
    override fun resolveCalibrationOwnerId(sensorId: String?): String? =
        serialFromLegacyName(sensorId)

    override fun hasPersistedManagedRecord(sensorId: String?): Boolean =
        stored(sensorId) != null || storedAlias(sensorId) != null

    override fun persistedSensorIds(context: Context): List<String> = Libre3Persistence.sensorIds(context)

    override fun resolveCallbackDataptr(sensorId: String?): Long? =
        if (hasPersistedManagedRecord(sensorId)) 0L else null

    override fun createManagedCallback(context: Context, sensorId: String, dataptr: Long): SuperGattCallback? {
        val id = Libre3Persistence.sensorIds(context).firstOrNull { it.equals(sensorId, ignoreCase = true) } ?: return null
        if (Libre3Persistence.loadSensor(context, id) == null) return null
        return Libre3BleManager(id)
    }

    override fun removePersistedSensor(context: Context, sensorId: String?) {
        val wanted = sensorId?.trim().takeIf { !it.isNullOrEmpty() } ?: return
        val id = Libre3Persistence.sensorIds(context).firstOrNull { it.equals(wanted, ignoreCase = true) } ?: return
        Libre3Persistence.removeSensor(context, id)
    }

    override fun isExternallyManagedBleSensor(sensorId: String?): Boolean = hasPersistedManagedRecord(sensorId)

    override fun usesNativeDirectStreamShell(sensorId: String?): Boolean = hasPersistedManagedRecord(sensorId)

    override fun hasNativeSensorBacking(sensorId: String?): Boolean? =
        if (hasPersistedManagedRecord(sensorId)) false else null

    override fun shouldUseNativeHistorySync(sensorId: String?): Boolean? =
        if (hasPersistedManagedRecord(sensorId)) false else null
}
