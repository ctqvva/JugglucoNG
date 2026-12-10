package tk.glucodata.drivers.futan

import android.content.Context
import tk.glucodata.drivers.ManagedBluetoothSensorDriver
import tk.glucodata.drivers.ManagedSensorMaintenanceDriver
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.ManagedSensorUiSnapshot

interface FutanDriver : ManagedBluetoothSensorDriver, ManagedSensorMaintenanceDriver {

    override fun canConnectWithoutDataptr(): Boolean = true
    override fun managesLiveRoomStorage(): Boolean = true
    override fun hasNativeSensorBacking(): Boolean = false
    override fun shouldUseNativeHistorySync(): Boolean = false
    override fun shouldUseSharedCurrentSensorHandoffOnTerminate(): Boolean = false

    fun getSerialNumber(): String
    fun getDeviceAddress(): String
    fun getConnectionStatus(): String = ""
    fun isConnected(): Boolean = false
    fun getBatteryPercent(): Int = -1
    fun getSensorStartMs(): Long = 0L
    fun getUpdateInterval(): FutanUpdateInterval = FutanUpdateInterval.DEFAULT
    fun setUpdateInterval(interval: FutanUpdateInterval) {}

    override fun getManagedUiSnapshot(activeSensorId: String?): ManagedSensorUiSnapshot? {
        val sn = getSerialNumber().takeIf { FutanPersistence.isValidSn(it) } ?: return null
        return ManagedSensorUiSnapshot(
            serial = sn,
            displayName = "Cofoe Futan",
            vendorModel = "CM01 series",
            deviceAddress = getDeviceAddress().ifBlank { "Unknown" },
            uiFamily = ManagedSensorUiFamily.FUTAN,
            connectionStatus = getConnectionStatus(),
            isActive = activeSensorId?.takeIf { it.isNotBlank() }?.let { it == sn } ?: false,
            isVendorConnected = isConnected(),
            startTimeMs = getSensorStartMs(),
            batteryPercent = getBatteryPercent(),
            viewMode = viewMode,
            updateIntervalSeconds = getUpdateInterval().seconds,
        )
    }

    override fun removeManagedPersistence(context: Context) {
        FutanPersistence.clear(context)
    }
}
