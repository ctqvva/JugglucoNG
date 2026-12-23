package tk.glucodata.drivers

import tk.glucodata.Log
import tk.glucodata.SensorBluetooth
import tk.glucodata.SuperGattCallback
import tk.glucodata.drivers.aidex.AiDexDriver

// Vendor fingerstick calibration against whichever locally connected driver
// supports it. Used on-device and when a /calibrate message arrives from the
// peer that owns the UI but not the BLE link.
object ManagedCalibration {
    private const val LOG_ID = "ManagedCalibration"

    @JvmStatic
    fun isLocalVendorConnected(gatt: SuperGattCallback): Boolean {
        (gatt as? AiDexDriver)?.let { driver ->
            return runCatching { driver.isVendorConnected() }.getOrDefault(false)
        }
        val snapshotConnected = (gatt as? ManagedBluetoothSensorDriver)?.let { driver ->
            runCatching { driver.getManagedUiSnapshot()?.isVendorConnected }.getOrNull()
        }
        if (snapshotConnected != null) return snapshotConnected
        return gatt.mActiveBluetoothDevice != null
    }

    @JvmStatic
    fun findCalibratableDriver(): SuperGattCallback? = runCatching {
        SensorBluetooth.mygatts()?.firstOrNull { gatt ->
            gatt is ManagedSensorMaintenanceDriver &&
                (gatt as? ManagedBluetoothSensorDriver)?.supportsManualCalibration() == true &&
                isLocalVendorConnected(gatt)
        }
    }.getOrNull()

    /** @param glucoseMgDl fingerstick value in mg/dL. Blocking; call off the main thread. */
    @JvmStatic
    fun applyFingerstickCalibration(glucoseMgDl: Int): Boolean {
        if (glucoseMgDl < 20 || glucoseMgDl > 600) {
            Log.e(LOG_ID, "rejecting out-of-range calibration value")
            return false
        }
        val driver = findCalibratableDriver() ?: run {
            Log.i(LOG_ID, "no calibratable driver connected")
            return false
        }
        val ok = runCatching {
            (driver as ManagedSensorMaintenanceDriver).calibrateSensor(glucoseMgDl)
        }.getOrDefault(false)
        Log.i(LOG_ID, "calibrateSensor -> $ok")
        return ok
    }
}
