package tk.glucodata.drivers.futan

import android.bluetooth.BluetoothAdapter
import android.content.Context
import tk.glucodata.Applic
import tk.glucodata.Log
import tk.glucodata.Natives
import tk.glucodata.SensorBluetooth
import tk.glucodata.UiRefreshBus
import tk.glucodata.WearPrefsSync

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
        val sensorCandidate = FutanPersistence.canonicalSensorId(sn)
        if (!FutanPersistence.isValidSn(sn) || !FutanPersistence.isValidAuthKeyHex(authKeyHex) || mac.isBlank()) {
            Log.w(TAG, "addSensor: invalid arguments")
            return null
        }
        // Some serial shapes carry no calibration tail at all (the global family does not).
        // The sensor still connects and reports, so onboarding must not be blocked by it.
        if (FutanCalibration.fromSn(sensorCandidate) == null) {
            Log.w(TAG, "addSensor: no calibration derived; readings stay unpublished")
        }
        val sensorId = sensorCandidate
        val previous = FutanPersistence.getSerialNumber(context)
        val replacing = previous.isNotBlank() && !previous.equals(sensorId, ignoreCase = true)

        retireOtherDrivers(sensorId)
        if (replacing) {
            runCatching { Natives.finishSensorById(previous) }
                .onFailure { Log.stack(TAG, "addSensor(finishSensorById)", it) }
            FutanPersistence.setLastBtAddress(context, "")
            FutanPersistence.setLastIndex(context, -1)
            FutanPersistence.clearCalibration(context)
            if (activationMs == null) FutanPersistence.setSensorStartMs(context, 0L)
        }
        FutanPersistence.setSerialNumber(context, sensorId)
        FutanPersistence.setAuthKeyHex(context, authKeyHex)
        FutanPersistence.setLastBtAddress(context, mac)
        if (calibration != null) {
            FutanPersistence.setCalibration(context, calibration)
        } else if (FutanCalibration.fromSn(sensorId) != null) {
            FutanPersistence.setCalibrationFromSn(context, sensorId)
        }
        // else: this family carries no decimal calibration tail, so the coefficients
        // learned from the portable serial number must not be wiped by re-saving.
        if (activationMs != null) FutanPersistence.setSensorStartMs(context, activationMs)

        val blue = SensorBluetooth.blueone ?: return sensorId
        val existing = findDriver(sensorId)
        if (existing != null && applyCorrectedAddress(existing, mac)) {
            existing.softReconnect()
            return sensorId
        }
        val callback = existing ?: FutanBleManager(sensorId, 0L).also { manager ->
            manager.mActiveDeviceAddress = mac
            manager.mActiveBluetoothDevice = BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(mac)
            SensorBluetooth.gattcallbacks.add(manager)
            runCatching { Natives.setmaxsensors(SensorBluetooth.gattcallbacks.size) }
        }
        if (SensorBluetooth.blueone === blue) {
            if (existing != null && (existing.isAuthRejected() || existing.isDeviceRejected())) {
                existing.softReconnect()
            } else if (!callback.connectDevice(0L)) {
                existing?.softReconnect()
            }
        }
        return sensorId
    }

    private fun applyCorrectedAddress(manager: FutanBleManager, mac: String): Boolean {
        if (manager.getDeviceAddress().equals(mac, ignoreCase = true)) return false
        manager.mActiveDeviceAddress = mac
        manager.mActiveBluetoothDevice = BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(mac)
        return true
    }

    @JvmStatic
    fun findDriver(sensorId: String): FutanBleManager? =
        SensorBluetooth.gattcallbacks.firstNotNullOfOrNull { callback ->
            (callback as? FutanBleManager)?.takeIf { it.matchesManagedSensorId(sensorId) }
        }

    @JvmStatic
    fun setUpdateInterval(
        context: Context,
        sensorId: String,
        interval: FutanUpdateInterval,
    ): Boolean {
        if (!FutanPersistence.setUpdateIntervalForSensor(context, sensorId, interval)) {
            return false
        }
        findDriver(sensorId)?.setUpdateInterval(interval)
        if (!Applic.isWearable) {
            WearPrefsSync.recordMirroredSensorInterval(context, sensorId, interval.seconds)
            runCatching { WearPrefsSync.push() }
                .onFailure { Log.stack(TAG, "setUpdateInterval(WearPrefsSync.push)", it) }
        }
        UiRefreshBus.requestStatusRefresh()
        return true
    }

    /**
     * Applies a phone-mirrored update interval on the sensor-owning device when the export-safe
     * sensor alias matches this device's active Futan sensor.
     */
    @JvmStatic
    fun applyMirroredUpdateInterval(
        context: Context,
        exportSafeSensorId: String,
        intervalSeconds: Int,
    ): Boolean {
        val interval = FutanUpdateInterval.entries.firstOrNull { it.seconds == intervalSeconds } ?: return false
        val activeSn = FutanPersistence.getSerialNumber(context).trim()
        if (activeSn.isEmpty()) return false
        if (!FutanLogRedaction.exportAlias(activeSn).equals(exportSafeSensorId.trim(), ignoreCase = true)) {
            return false
        }
        val driver = findDriver(activeSn)
        val current = FutanPersistence.getUpdateInterval(context)
        if (current == interval && (driver == null || driver.getUpdateInterval() == interval)) {
            return false
        }
        if (!FutanPersistence.setUpdateIntervalForSensor(context, activeSn, interval)) {
            return false
        }
        driver?.setUpdateInterval(interval)
        UiRefreshBus.requestStatusRefresh()
        return true
    }

    @JvmStatic
    fun retireOtherDrivers(sensorId: String) {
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
