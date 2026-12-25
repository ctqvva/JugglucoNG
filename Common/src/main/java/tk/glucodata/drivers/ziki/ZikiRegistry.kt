// ZikiRegistry.kt — persist a Ziki patch and start its managed driver.
//
// Mirrors MedtrumRegistry: write the record first so the identity adapter
// resurrects the driver on every later app start, then reuse-or-create the
// callback and ask it to connect.

package tk.glucodata.drivers.ziki

import android.content.Context
import java.util.Locale
import tk.glucodata.Log
import tk.glucodata.Natives
import tk.glucodata.SensorBluetooth
import tk.glucodata.SensorIdentity

object ZikiRegistry {

    private const val TAG = "ZikiRegistry"

    @JvmStatic
    fun addSensor(context: Context, rawCode: String): String? =
        addSensor(context, rawCode, null, null)

    @JvmStatic
    fun addSensor(
        context: Context,
        rawCode: String,
        calibrationK: Float?,
        calibrationB: Float?,
    ): String? {
        val code = ZikiConstants.normalizeSensorCode(rawCode) ?: run {
            Log.w(TAG, "addSensor: invalid code '$rawCode'")
            return null
        }
        val previous = ZikiPersistence.sensorCode(context)
        // Stop the old driver before the shared keys are rewritten: its handler
        // thread can still write the history cursor or calibration after us.
        retireOtherDrivers(code)
        if (previous != null && previous != code) {
            Log.i(TAG, "Replacing Ziki patch $previous with $code")
            ZikiPersistence.setLastAddress(context, "")
            ZikiPersistence.setHistoryCursor(context, 0)
            // Finish the previous mirror by id so it does not come back as a generic
            // Libre callback after the user removed the patch.
            runCatching { Natives.finishSensorById(previous) }
                .onFailure { Log.stack(TAG, "addSensor(finishSensorById)", it) }
        }
        ZikiPersistence.setSensorCode(context, code)
        retireAliasRecords(code)
        val calibrationPair = if (calibrationK != null && calibrationB != null &&
            ZikiFormula.isPlausibleCalibration(calibrationK, calibrationB)
        ) {
            calibrationK to calibrationB
        } else {
            null
        }
        if (calibrationPair != null) {
            ZikiPersistence.setCalibration(context, calibrationPair.first, calibrationPair.second)
        } else if (calibrationK == null && calibrationB == null) {
            // Explicit blank pair: clear any saved calibration and restore built-in defaults.
            ZikiPersistence.resetCalibration(context)
        }

        val blue = SensorBluetooth.blueone ?: return code
        val existing = findDriver(code)
        val callback = existing ?: ZikiBleManager(code, 0L).also {
            it.mActiveDeviceAddress = ZikiPersistence.lastAddress(context).takeIf(String::isNotBlank)
            SensorBluetooth.gattcallbacks.add(it)
            runCatching { Natives.setmaxsensors(SensorBluetooth.gattcallbacks.size) }
        }
        if (SensorBluetooth.blueone === blue) {
            if (existing != null) {
                when {
                    calibrationPair != null ->
                        existing.applyCalibration(calibrationPair.first, calibrationPair.second)
                    calibrationK == null && calibrationB == null ->
                        existing.applyCalibration(ZikiConstants.DEFAULT_K, ZikiConstants.DEFAULT_B)
                }
                Log.i(TAG, "Retrying existing Ziki driver for $code")
                existing.softReconnect()
            } else {
                callback.connectDevice(0)
            }
        }
        return code
    }

    /** The running driver for this code, if SensorBluetooth holds one. */
    @JvmStatic
    fun findDriver(code: String): ZikiBleManager? =
        SensorBluetooth.gattcallbacks.firstNotNullOfOrNull { callback ->
            (callback as? ZikiBleManager)?.takeIf {
                ZikiConstants.codesMatch(it.getSensorCode(), code) ||
                    SensorIdentity.matches(it.SerialNumber, code)
            }
        }

    /**
     * Earlier builds and the vendor app can leave a native record under the
     * broadcast-name form (`BECGMCARE_<code>`) beside the canonical code, which the
     * sensor list then shows twice. Finish the alias records so the canonical
     * entry is the only visible one.
     */
    private fun retireAliasRecords(code: String) {
        val aliases = buildList {
            add(ZikiConstants.broadcastName(code))
            add(ZikiConstants.broadcastName(code).lowercase(Locale.ROOT))
        }.distinct().filterNot { it.equals(code, ignoreCase = true) }
        aliases.forEach { alias ->
            runCatching {
                if (!Natives.sensorFinishedById(alias) && Natives.finishSensorById(alias)) {
                    Log.i(TAG, "Finished native alias record $alias for $code")
                }
            }.onFailure { Log.stack(TAG, "retireAliasRecords($alias)", it) }
        }
    }

    private fun retireOtherDrivers(code: String) {
        SensorBluetooth.gattcallbacks
            .filterIsInstance<ZikiBleManager>()
            .filterNot { ZikiConstants.codesMatch(it.getSensorCode(), code) }
            .forEach { stale ->
                Log.i(TAG, "Retiring Ziki driver ${stale.getSensorCode()} for $code")
                runCatching { stale.terminateManagedSensor(wipeData = false) }
                    .onFailure { Log.stack(TAG, "retireOtherDrivers", it) }
                SensorBluetooth.gattcallbacks.remove(stale)
            }
    }
}
