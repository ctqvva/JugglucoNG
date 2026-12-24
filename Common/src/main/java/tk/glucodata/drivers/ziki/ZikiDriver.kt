// ZikiDriver.kt — managed-driver contract for the BioeCare/Ziki patch.
//
// The patch has no native backing: this driver owns BLE, the ADC->glucose
// conversion, Room history and the native mirror. A sensor code is the six
// hexadecimal characters printed on the patch (BECGMCARE_<code> on air).

package tk.glucodata.drivers.ziki

import android.content.Context
import tk.glucodata.R
import tk.glucodata.SensorIdentity
import tk.glucodata.drivers.ManagedBluetoothSensorDriver
import tk.glucodata.drivers.ManagedSensorCurrentSnapshot
import tk.glucodata.drivers.ManagedSensorStatusText
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.ManagedSensorUiSnapshot

data class ZikiCurrentSnapshot(
    val timeMillis: Long,
    val glucoseMmol: Float,
    val adc: Int,
    val index: Int,
)

interface ZikiDriver : ManagedBluetoothSensorDriver {

    override fun canConnectWithoutDataptr(): Boolean = true
    override fun managesLiveRoomStorage(): Boolean = true
    override fun hasNativeSensorBacking(): Boolean = false
    override fun shouldUseNativeHistorySync(): Boolean = false
    override fun shouldUseSharedCurrentSensorHandoffOnTerminate(): Boolean = false

    fun getSensorCode(): String
    fun getDeviceAddress(): String
    fun getConnectionStatus(): String
    fun isConnected(): Boolean
    fun isHistorySyncing(): Boolean
    fun getBatteryMillivolts(): Int
    fun getRssi(): Int
    fun getStartTimeMs(): Long
    fun getCalibrationK(): Float
    fun getCalibrationB(): Float
    fun getLastReading(): ZikiCurrentSnapshot?

    override fun getManagedCurrentSnapshot(maxAgeMillis: Long): ManagedSensorCurrentSnapshot? {
        val reading = runCatching { getLastReading() }.getOrNull() ?: return null
        if (reading.timeMillis <= 0L) return null
        if (maxAgeMillis > 0L && System.currentTimeMillis() - reading.timeMillis > maxAgeMillis) return null
        val display = if (tk.glucodata.Applic.unit == 1) {
            reading.glucoseMmol
        } else {
            reading.glucoseMmol * ZikiFormula.MGDL_PER_MMOL
        }
        return ManagedSensorCurrentSnapshot(
            timeMillis = reading.timeMillis,
            glucoseValue = display,
            rawGlucoseValue = Float.NaN,
            rate = Float.NaN,
            sensorGen = ZikiBleManager.SENSOR_GEN,
        )
    }

    override fun getManagedUiSnapshot(activeSensorId: String?): ManagedSensorUiSnapshot? {
        val code = runCatching { getSensorCode() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return null
        val active = activeSensorId?.trim()?.takeIf { it.isNotEmpty() }
        val startMs = runCatching { getStartTimeMs() }.getOrDefault(0L)
        val nowMs = System.currentTimeMillis()
        val connected = runCatching { isConnected() }.getOrDefault(false)
        val status = runCatching { getConnectionStatus() }.getOrDefault("")
        val k = runCatching { getCalibrationK() }.getOrDefault(ZikiConstants.DEFAULT_K)
        val b = runCatching { getCalibrationB() }.getOrDefault(ZikiConstants.DEFAULT_B)
        val last = runCatching { getLastReading() }.getOrNull()
        return ManagedSensorUiSnapshot(
            serial = code,
            displayName = "Ziki CGM $code",
            deviceAddress = runCatching { getDeviceAddress() }.getOrDefault("")
                .ifBlank { "Unknown" },
            uiFamily = ManagedSensorUiFamily.ZIKI,
            connectionStatus = status,
            detailedStatus = status,
            showConnectionStatusInDetails = true,
            startTimeMs = startMs,
            officialEndMs = if (startMs > 0L) {
                startMs + ZikiConstants.SENSOR_LIFETIME_DAYS * 24L * 60L * 60L * 1000L
            } else {
                0L
            },
            expectedEndMs = if (startMs > 0L) {
                startMs + ZikiConstants.SENSOR_LIFETIME_DAYS * 24L * 60L * 60L * 1000L
            } else {
                0L
            },
            isUiEnabled = true,
            isActive = active != null && SensorIdentity.matches(code, active),
            rssi = runCatching { getRssi() }.getOrDefault(9999),
            viewMode = viewMode,
            supportsDisplayModes = false,
            supportsManualCalibration = false,
            isVendorConnected = connected,
            batteryMillivolts = runCatching { getBatteryMillivolts() }.getOrDefault(0),
            sensorAgeHours = if (startMs > 0L) {
                ((nowMs - startMs).coerceAtLeast(0L) / 3_600_000L).toInt()
            } else {
                -1
            },
            sensorRemainingHours = -1,
            isSensorExpired = false,
            vendorModel = "CGM",
            vendorBrand = "ZIKI",
            vendorFirmware = "",
            sensorDetailTelemetry = buildString {
                append("K=").append(k)
                append(" B=").append(b)
                if (last != null) {
                    append(" · ADC=").append(last.adc)
                    append(" · index=").append(last.index)
                }
            },
            catchingUp = runCatching { isHistorySyncing() }.getOrDefault(false),
            readsOverBluetooth = true,
        )
    }

    override fun removeManagedPersistence(context: Context) {
        ZikiPersistence.clear(context)
    }

    /** Localized phase label shared by the card and the wizard. */
    fun statusText(phase: ZikiBleManager.Phase, syncing: Boolean): String = when {
        syncing -> ManagedSensorStatusText.get(R.string.syncing, "Syncing…")
        else -> when (phase) {
            ZikiBleManager.Phase.IDLE ->
                ManagedSensorStatusText.get(R.string.status_disconnected, "Disconnected")
            ZikiBleManager.Phase.CONNECTING ->
                ManagedSensorStatusText.get(R.string.connecting, "Connecting…")
            ZikiBleManager.Phase.DISCOVERING ->
                ManagedSensorStatusText.get(R.string.connecting, "Connecting…")
            ZikiBleManager.Phase.SUBSCRIBING ->
                ManagedSensorStatusText.get(R.string.connecting, "Connecting…")
            ZikiBleManager.Phase.SYNCING -> ManagedSensorStatusText.get(R.string.syncing, "Syncing…")
            ZikiBleManager.Phase.STREAMING ->
                ManagedSensorStatusText.get(R.string.status_connected, "Connected")
            ZikiBleManager.Phase.ERROR ->
                ManagedSensorStatusText.get(R.string.error, "Error")
        }
    }
}
