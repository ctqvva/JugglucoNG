package tk.glucodata.drivers.futan

import android.content.Context
import tk.glucodata.Log
import tk.glucodata.Natives
import tk.glucodata.SensorBluetooth

object FutanRegistry {

    private const val TAG = "FutanRegistry"

    @JvmStatic
    fun addSensor(
        context: Context,
        sn: String,
        authKeyHex: String,
        mac: String,
        activationMs: Long? = null,
        calibration: FutanCalibration? = null,
    ): String? {
        if (!FutanPersistence.isValidSn(sn) || !FutanPersistence.isValidAuthKeyHex(authKeyHex) || mac.isBlank()) {
            Log.w(TAG, "addSensor: invalid arguments")
            return null
        }
        val sensorId = FutanPersistence.canonicalSensorId(sn)
        val previous = FutanPersistence.getSerialNumber(context)
        if (previous.isNotBlank() && previous.equals(sensorId, ignoreCase = true).not()) {
            FutanPersistence.setLastBtAddress(context, "")
            FutanPersistence.setLastIndex(context, -1)
            FutanPersistence.clearCalibration(context)
            if (activationMs == null) FutanPersistence.setSensorStartMs(context, 0L)
            runCatching { Natives.finishSensorById(previous) }
                .onFailure { Log.stack(TAG, "addSensor(finishSensorById)", it) }
        }
        FutanPersistence.setSerialNumber(context, sensorId)
        FutanPersistence.setAuthKeyHex(context, authKeyHex)
        FutanPersistence.setLastBtAddress(context, mac)
        if (calibration != null) {
            FutanPersistence.setCalibration(context, calibration)
        } else {
            FutanPersistence.setCalibrationFromSn(context, sensorId)
        }
        if (activationMs != null) FutanPersistence.setSensorStartMs(context, activationMs)

        retireOtherDrivers(sensorId)
        val blue = SensorBluetooth.blueone ?: return sensorId
        val existing = findDriver(sensorId)
        val callback = existing ?: FutanBleManager(sensorId, 0L).also { manager ->
            manager.mActiveDeviceAddress = mac
            SensorBluetooth.gattcallbacks.add(manager)
            runCatching { Natives.setmaxsensors(SensorBluetooth.gattcallbacks.size) }
        }
        if (SensorBluetooth.blueone === blue) {
            if (existing != null && (existing.isAuthRejected() || existing.isDeviceRejected())) {
                existing.softReconnect()
            } else {
                callback.connectDevice(0L)
            }
        }
        return sensorId
    }

    @JvmStatic
    fun findDriver(sensorId: String): FutanBleManager? =
        SensorBluetooth.gattcallbacks.firstNotNullOfOrNull { callback ->
            (callback as? FutanBleManager)?.takeIf { it.matchesManagedSensorId(sensorId) }
        }

    private fun retireOtherDrivers(sensorId: String) {
        SensorBluetooth.gattcallbacks
            .filterIsInstance<FutanBleManager>()
            .filterNot { it.matchesManagedSensorId(sensorId) }
            .forEach { stale ->
                runCatching { stale.terminateManagedSensor(wipeData = false) }
                    .onFailure { Log.stack(TAG, "retireOtherDrivers", it) }
                SensorBluetooth.gattcallbacks.remove(stale)
            }
    }
}
