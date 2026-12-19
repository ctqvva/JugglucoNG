// JugglucoNG — AiDex CGM3 (G9) driver
// Cgm3Registry.kt — Persist a G9 transmitter and start or reuse its BLE manager.

package tk.glucodata.drivers.aidex.cgm3

import android.content.Context
import tk.glucodata.Log
import tk.glucodata.Natives
import tk.glucodata.SensorBluetooth
import tk.glucodata.SensorIdentity
import tk.glucodata.SuperGattCallback

object Cgm3Registry {

    private const val TAG = "Cgm3Registry"

    @JvmStatic
    fun createBleManager(serial: String, dataptr: Long): SuperGattCallback {
        val canonical = Cgm3SerialIdentity.canonicalFromSerialOrName(serial) ?: serial
        Log.i(TAG, "Creating Cgm3BleManager for $canonical")
        return Cgm3BleManager(canonical, 0L)
    }

    @JvmStatic
    fun addSensor(
        context: Context,
        serialOrName: String,
        btAddress: String? = null,
        advertisedName: String? = null,
    ): String? {
        val canonical = Cgm3SerialIdentity.canonicalFromSerialOrName(serialOrName)
            ?: btAddress?.takeIf { it.isNotBlank() }?.let(Cgm3SerialIdentity::fallbackCanonicalFromAddress)
            ?: run {
                Log.w(TAG, "addSensor: invalid transmitter identity '$serialOrName'")
                return null
            }
        Cgm3Persistence.saveSensor(context, canonical, btAddress, advertisedName)
        Log.i(TAG, "Persisted G9 transmitter $canonical (addr=${btAddress.orEmpty()} adv=${advertisedName.orEmpty()})")

        val blue = SensorBluetooth.blueone ?: return canonical
        val existing = findDriver(canonical)
        val callback = existing ?: Cgm3BleManager(canonical, 0L).also { cb ->
            if (!btAddress.isNullOrBlank()) {
                cb.mActiveDeviceAddress = btAddress.trim()
            }
            SensorBluetooth.gattcallbacks.add(cb)
            runCatching { Natives.setmaxsensors(SensorBluetooth.gattcallbacks.size) }
        }
        if (!btAddress.isNullOrBlank()) {
            callback.mActiveDeviceAddress = btAddress.trim()
        }
        if (SensorBluetooth.blueone === blue) {
            if (existing != null) {
                existing.softReconnect()
            } else {
                callback.connectDevice(0)
            }
        }
        return canonical
    }

    @JvmStatic
    fun findDriver(sensorId: String): Cgm3BleManager? =
        SensorBluetooth.gattcallbacks.firstNotNullOfOrNull { callback ->
            (callback as? Cgm3BleManager)?.takeIf {
                SensorIdentity.matches(it.SerialNumber, sensorId) || it.matchesManagedSensorId(sensorId)
            }
        }
}
