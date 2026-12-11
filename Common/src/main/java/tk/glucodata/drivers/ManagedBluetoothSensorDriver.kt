package tk.glucodata.drivers

import android.content.Context

data class ManagedSensorCurrentSnapshot(
    val timeMillis: Long,
    /** Glucose in the user's current display unit (mmol/L or mg/dL). */
    val glucoseValue: Float,
    val rawGlucoseValue: Float = Float.NaN,
    val calibratedGlucoseValue: Float = Float.NaN,
    val rate: Float = Float.NaN,
    val sensorGen: Int = 0,
)

data class ManagedSensorCalibrationRecord(
    val index: Int,
    val referenceGlucoseMgDl: Int,
    val timeOffsetMinutes: Int,
    val timestampMs: Long,
    val cf: Float,
    val offset: Float,
    val isValid: Boolean,
    val source: ManagedSensorCalibrationSource = ManagedSensorCalibrationSource.GENERIC,
    val appliedGlucoseId: Int = 0,
    val appliedAtMs: Long = 0L,
    val outputGlucoseMgDl: Int = 0,
)

enum class ManagedSensorCalibrationSource {
    GENERIC,
    AIDEX,
    ANYTIME,
}

enum class ManagedSensorUiFamily(
    /**
     * What the native info block stores for this family (four bits, 0 = unknown;
     * 8-15 use the fourth bit; older builds see code & 7, so 9 aliases MQ).
     * Fixed here rather than taken from ordinal(), because the value is on disk
     * and travels to other phones over Clone: reordering the enum must not
     * relabel anyone's sensor.
     */
    val nativeCode: Int,
) {
    GENERIC(0),
    MQ(1),
    AIDEX(2),
    ICAN(3),
    ANYTIME(4),
    OTTAI(5),
    SIBIONICS(6),
    NIGHTSCOUT(7),
    MEDTRUM(8),
    LIBRE3(9);

    companion object {
        fun fromNativeCode(code: Int): ManagedSensorUiFamily =
            entries.firstOrNull { it.nativeCode == code } ?: GENERIC
    }
}

data class ManagedSensorUiSnapshot(
    val serial: String,
    val displayName: String,
    val deviceAddress: String,
    val uiFamily: ManagedSensorUiFamily = ManagedSensorUiFamily.GENERIC,
    val connectionStatus: String = "",
    val detailedStatus: String = "",
    val subtitleStatus: String = "",
    val showConnectionStatusInDetails: Boolean = true,
    val startTimeMs: Long = 0L,
    val officialEndMs: Long = 0L,
    val expectedEndMs: Long = 0L,
    val isUiEnabled: Boolean = true,
    val isActive: Boolean = false,
    val rssi: Int = 0,
    val dataptr: Long = 0L,
    val viewMode: Int = 0,
    val autoResetDays: Int = 300,
    val customAlgorithmEnabled: Boolean = false,
    val customAlgorithmMode: Int = if (customAlgorithmEnabled) 2 else 0,
    val algorithmSensitivity: Float = Float.NaN,
    val automaticAlgorithmSensitivity: Float = Float.NaN,
    val hasAlgorithmSensitivityOverride: Boolean = false,
    val supportsDisplayModes: Boolean = false,
    val supportsManualCalibration: Boolean = false,
    val supportsHardwareReset: Boolean = false,
    val supportsClearCalibration: Boolean = false,
    /** Vendor has an on-demand self-test that measures the raw electrode current. */
    val supportsSelfTest: Boolean = false,
    val sensorDetailTelemetry: String = "",
    /** Factory calibration installed on the sensor; null when not yet reported. */
    val factoryCalibrationInstalled: Boolean? = null,
    val isVendorPaired: Boolean = false,
    val vendorCalibrations: List<ManagedSensorCalibrationRecord> = emptyList(),
    val isVendorConnected: Boolean = false,
    val batteryMillivolts: Int = 0,
    val batteryPercent: Int = -1,
    val isSensorExpired: Boolean = false,
    val sensorRemainingHours: Int = -1,
    val sensorAgeHours: Int = -1,
    val vendorFirmware: String = "",
    val vendorHardware: String = "",
    val vendorModel: String = "",
    /** Badge brand when it differs from the family's own ("LUMI" for a Lumiflex AiDex). */
    val vendorBrand: String = "",
    val resetCompensationActive: Boolean = false,
    val resetCompensationStatus: String = "",
    /** A backlog is being fetched: readings are arriving, only older than "now". */
    val catchingUp: Boolean = false,
    /** False for a cloud follower sharing a Bluetooth family (MQ via Glutec Cloud). */
    val readsOverBluetooth: Boolean = true,
)

/**
 * Minimal shared contract for BLE sensors whose identity and/or live data path
 * is owned by a Kotlin driver rather than the legacy native stack alone.
 *
 * This is intentionally small. It exists to keep shared app code generic when it
 * needs to answer a few cross-driver questions:
 * - does this callback own managed sensor identity matching?
 * - does this sensor currently have native backing?
 * - should generic native history sync run for it?
 * - can the driver provide a current reading before native state catches up?
 */
interface ManagedBluetoothSensorDriver {

    fun canConnectWithoutDataptr(): Boolean = false

    fun getDetailedBleStatus(): String = ""

    fun matchesManagedSensorId(sensorId: String?): Boolean = false

    fun hasNativeSensorBacking(): Boolean = true

    fun shouldUseNativeHistorySync(): Boolean = hasNativeSensorBacking()

    fun managesLiveRoomStorage(): Boolean = false

    /**
     * Whether this driver's readings may leave the device (alarms,
     * broadcasts, outbound integrations, automation). False while a
     * driver's readings are unvalidated; on-device presentation via this
     * snapshot is unaffected. Defaults to true for established drivers.
     */
    fun allowsExternalPublication(): Boolean = true

    fun getManagedCurrentSnapshot(maxAgeMillis: Long): ManagedSensorCurrentSnapshot? = null

    fun getManagedUiSnapshot(activeSensorId: String? = null): ManagedSensorUiSnapshot? = null

    fun isManagedOutsideNativeActiveSet(): Boolean = true

    fun shouldShowSearchingStatusWhenIdle(): Boolean = true

    fun softDisconnect() {}

    fun softReconnect() {}

    /**
     * Drops the stored Bluetooth address and rescans, keeping the sensor's data and native
     * backing. Drivers that cannot re-discover by scan fall back to a plain soft reconnect.
     */
    fun rePairBinding() { softReconnect() }

    /** Requests a fresh optional battery telemetry read without reconnecting. */
    fun requestBatteryRefresh(): Boolean = false

    /**
     * The system Bluetooth adapter became unavailable. Physical BLE drivers must
     * discard only their current transport/session state here; this is not a
     * sensor pause or terminal driver shutdown. Network-backed managed drivers
     * intentionally keep the no-op default.
     */
    fun onBluetoothAdapterUnavailable() {}

    fun terminateManagedSensor(wipeData: Boolean = false) {}

    fun shouldUseSharedCurrentSensorHandoffOnTerminate(): Boolean = true

    fun removeManagedPersistence(context: Context) {}

    var viewMode: Int

    fun supportsDisplayModes(): Boolean = false

    fun supportsManualCalibration(): Boolean = false

    /** True when this driver consumes calibration for the requested display mode. */
    fun integratesUserCalibration(isRawMode: Boolean): Boolean = false

    /** A replay changes Auto values even when calibration is disabled or Stock is restored. */
    fun rewritesAutoHistory(): Boolean = false

    /** Calibration points or policy changed; stateful managed models may rebuild locally. */
    fun onUserCalibrationRevisionChanged(revision: Long) {}

}
