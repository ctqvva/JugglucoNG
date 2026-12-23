package tk.glucodata.ui.viewmodel

import android.os.SystemClock
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import tk.glucodata.Applic
import tk.glucodata.BleErrorEvent
import tk.glucodata.BleErrorHistory
import tk.glucodata.Libre2GattCallback
import tk.glucodata.MessageSender
import tk.glucodata.MultiSensorSelection
import tk.glucodata.VendorCalibrationRelay
import tk.glucodata.NativeSensorTermination
import tk.glucodata.persistedBleErrorStillRelevant
import tk.glucodata.SensorBluetooth
import tk.glucodata.SensorIdentity
import tk.glucodata.SensorHandoffUiState
import tk.glucodata.SensorOwnershipRuntime
import tk.glucodata.SensorTypeName
import tk.glucodata.SensorVendor
import tk.glucodata.SensorVisuals
import tk.glucodata.SuperGattCallback
import tk.glucodata.Natives
import tk.glucodata.UiRefreshBus
import tk.glucodata.bluediag
import tk.glucodata.drivers.ManagedBluetoothSensorDriver
import tk.glucodata.drivers.ManagedCalibration
import tk.glucodata.drivers.ManagedSensorCalibrationSource
import tk.glucodata.drivers.ManagedSensorIdentityRegistry
import tk.glucodata.drivers.ManagedSensorMaintenanceDriver
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.ManagedSensorUiSignals
import tk.glucodata.drivers.ManagedSensorUiSnapshot
import tk.glucodata.drivers.ManagedSensorViewModeStore
import tk.glucodata.drivers.anytime.AnytimeDriver
import tk.glucodata.drivers.mq.MQBootstrapClient
import tk.glucodata.drivers.mq.MQDriver
import tk.glucodata.drivers.mq.MQRegistry
import tk.glucodata.ui.LegacySensorStatusText
import tk.glucodata.ui.classifyLegacySensorStatus
import tk.glucodata.ui.util.getLegacyWarmupStatus

/**
 * Color palette for sensors - M3 Expressive style.
 * Colors are assigned deterministically based on sensor serial hash.
 */
object SensorColors {
    fun getColor(serial: String): Color = Color(SensorVisuals.colorArgb(serial))

    fun getColorIndex(serial: String): Int = SensorVisuals.colorIndex(serial)
}

data class SensorInfo(
    val serial: String,
    val displayName: String,
    val deviceAddress: String,
    val connectionStatus: String,
    val connectionStatusAtMs: Long = 0L,
    val starttime: String,
    val streaming: Boolean,
    val paused: Boolean? = null,
    val rssi: Int,
    val dataptr: Long,
    val officialEnd: String,
    val expectedEnd: String,
    val viewMode: Int,
    val autoResetDays: Int,
    val isSibionics: Boolean,
    val isSibionics2: Boolean,
    val isAidex: Boolean,
    val isMq: Boolean = false,
    val startMs: Long,
    val officialEndMs: Long,
    val expectedEndMs: Long,
    val customCalEnabled: Boolean,
    val customCalIndex: Int,
    val customCalAutoReset: Boolean,
    val algorithmSensitivity: Float = Float.NaN,
    val automaticAlgorithmSensitivity: Float = Float.NaN,
    val hasAlgorithmSensitivityOverride: Boolean = false,
    val supportsDisplayModes: Boolean = false,
    val supportsManualCalibration: Boolean = false,
    val supportsHardwareReset: Boolean = false,
    val supportsClearCalibration: Boolean = false,
    val sensorDetailTelemetry: String = "",
    val factoryCalibrationInstalled: Boolean? = null,  // iCan: F6 marker (null = not yet reported)
    val detailedStatus: String = "",
    val isActive: Boolean = false,  // True if this is the primary data source
    val isVendorPaired: Boolean = false,  // AiDex: has saved vendor pairing keys
    val vendorCalibrations: List<VendorCalibrationInfo> = emptyList(),  // Vendor calibration records/events
    val isVendorConnected: Boolean = false,  // AiDex: vendor BLE stack actively connected
    /** Local GATT or relay to the watch while it owns the sensor link. */
    val canApplyVendorCalibration: Boolean = false,
    val batteryMillivolts: Int = 0,  // Sensor battery voltage in mV (0 = not yet received)
    val batteryPercent: Int = -1,  // Sensor battery percentage (-1 = not yet received)
    val isSensorExpired: Boolean = false,  // AiDex: sensor has reported itself as expired
    // Edit 58a/58b/58c: Parsed sensor metadata from vendor protocol
    val sensorRemainingHours: Int = -1,  // AiDex: hours remaining (-1 = unknown)
    val sensorAgeHours: Int = -1,  // AiDex: sensor age in hours (-1 = unknown)
    val vendorFirmware: String = "",  // AiDex: firmware version from GET_DEVICE_INFO
    val vendorHardware: String = "",  // AiDex: hardware version from GET_DEVICE_INFO
    val vendorModel: String = "",  // AiDex: model name from GET_DEVICE_INFO (e.g. "GX-01S")
    val vendorBrand: String = "",  // AiDex: advertised rebrand for the badge (e.g. "LUMI"), blank = family
    val isIcan: Boolean = false,
    val isAnytime: Boolean = false,  // Anytime/Yuwell: vendor reports battery as percent + voltage
    val isMedtrum: Boolean = false,  // Medtrum EasySense: manual calibration via the patch's 0x40 command
    val vendor: SensorVendor = SensorVendor.UNKNOWN,
    val sensorType: SensorTypeName = SensorTypeName.UNKNOWN,
    /** Libre 1/2: the two lanes are the Stream and the sensor's own History. */
    val hasLibreHistoryLane: Boolean = false,
    // Edit 59: Reset compensation state
    val resetCompensationActive: Boolean = false,  // AiDex: whether initialization bias compensation is active
    val resetCompensationStatus: String = "",  // AiDex: human-readable compensation status (e.g. "Phase 1: ×1.176 (23h left)")
    val isSelectedForDisplay: Boolean = false,
    val assignedColorArgb: Int = SensorVisuals.colorArgb(serial),
    val handoffUiState: SensorHandoffUiState = SensorHandoffUiState.NONE,
    val sensorIndex: Int = -1,
    val isCloneSource: Boolean = false,
    /** A mirrored sensor this phone took over and reads itself; it can be handed back. */
    val isCloneTakenOver: Boolean = false,
    /** A Clone record this phone has a driver for, so taking it over can actually read it. */
    val canTakeOverClone: Boolean = false,
    val dexcomBluetoothSlot: Int = 0,  // Dexcom G7: authentication slot 1-3, 0 = not a Dexcom callback
    val dexcomPairingCode: String = "",  // Dexcom G7: the 4-digit sensor code, blank = not stored
    /** Libre 2: last quality/error code reported by the sensor algorithm, 0 = none. */
    val sensorErrorCode: Int = 0,
) {
    /** Get the assigned color for this sensor */
    val color: Color get() = Color(assignedColorArgb)
}

/** UI-friendly calibration record/event from a managed sensor. */
data class VendorCalibrationInfo(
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
    val outputGlucoseMgDl: Int = 0
)

/** A known local Libre 2 transport takes precedence over persisted sensor flags. */
internal fun isLegacySensorReceiving(
    isPaused: Boolean,
    localGattConnected: Boolean?,
    nativeStatus: String,
    streamingEnabled: Boolean,
): Boolean = !isPaused && (localGattConnected ?: (nativeStatus.isNotEmpty() || streamingEnabled))


class SensorViewModel : ViewModel() {
    private companion object {
        private val sibionicsFreshRestartSeq = java.util.concurrent.atomic.AtomicLong(1L)
        private val sibionicsCustomToggleSeq = java.util.concurrent.atomic.AtomicLong(1L)
        private val sibionicsDisableSeq = java.util.concurrent.atomic.AtomicLong(1L)

        /** Refresh cadence while the list is actually moving. */
        private const val ACTIVE_POLL_INTERVAL_MS = 2000L
        /** How often the open Sensors screen asks each link for its signal level. */
        private const val RSSI_REQUEST_INTERVAL_MS = 10_000L

        /** Refresh cadence once the list has been static for a while. */
        private const val IDLE_POLL_INTERVAL_MS = 5000L

        /** Consecutive unchanged ticks before backing off to [IDLE_POLL_INTERVAL_MS]. */
        private const val IDLE_POLL_AFTER_TICKS = 3
    }

    private val _sensors = MutableStateFlow<List<SensorInfo>>(emptyList())
    val sensors = _sensors.asStateFlow()

    // Polling job - only active when screen is visible
    private var pollingJob: Job? = null
    private var lastDeviceSyncElapsedMs: Long = 0L

    private fun findGatt(serial: String): SuperGattCallback? {
        val gatts = SensorBluetooth.mygatts() ?: return null
        return gatts.firstOrNull { it.SerialNumber == serial }
            ?: gatts.firstOrNull { SensorIdentity.matches(it.SerialNumber, serial) }
            ?: gatts.firstOrNull {
                (it as? ManagedBluetoothSensorDriver)?.matchesManagedSensorId(serial) == true
            }
    }

    private fun normalizePublishedSensor(sensor: SensorInfo): SensorInfo {
        val resolved = SensorIdentity.resolveAppSensorId(sensor.serial) ?: sensor.serial
        // resolveAppSensorId can hand back an id the registry was never written
        // under, so the raw serial the callback carries has to count too.
        val clone = tk.glucodata.CloneSensorRegistry.isCloneSensor(resolved) ||
            tk.glucodata.CloneSensorRegistry.isCloneSensor(sensor.serial)
        val takenOver = !clone && tk.glucodata.CloneSensorRegistry.isReceptionEnabled() &&
            (tk.glucodata.CloneSensorRegistry.isTakenOver(resolved) ||
                tk.glucodata.CloneSensorRegistry.isTakenOver(sensor.serial))
        return sensor.copy(
            serial = resolved,
            isCloneSource = clone,
            isCloneTakenOver = takenOver,
            canTakeOverClone = clone && (
                tk.glucodata.CloneSensorRegistry.canTakeOver(resolved) ||
                    tk.glucodata.CloneSensorRegistry.canTakeOver(sensor.serial)
                ),
        )
    }

    private fun sensorPriority(sensor: SensorInfo): Int {
        var score = 0
        if (sensor.isActive) score += 10_000
        if (sensor.streaming) score += 5_000
        if (sensor.dataptr != 0L) score += 2_000
        if (sensor.deviceAddress != "Unknown") score += 500
        if (sensor.vendorModel.isNotBlank()) score += 200
        if (sensor.vendorFirmware.isNotBlank()) score += 200
        if (sensor.startMs > 0L) score += 100
        if (sensor.detailedStatus.isNotBlank()) score += 50
        if (sensor.connectionStatus.isNotBlank()) score += 20
        if (sensor.vendor != SensorVendor.UNKNOWN) score += 10
        return score
    }

    private fun mergeDuplicateSensorInfo(existing: SensorInfo, candidate: SensorInfo): SensorInfo {
        val existingScore = sensorPriority(existing)
        val candidateScore = sensorPriority(candidate)
        return when {
            candidateScore > existingScore -> candidate
            candidateScore < existingScore -> existing
            candidate.detailedStatus.length > existing.detailedStatus.length -> candidate
            candidate.connectionStatus.length > existing.connectionStatus.length -> candidate
            candidate.displayName.length > existing.displayName.length -> candidate
            else -> existing
        }
    }

    private fun dedupePublishedSensors(sensors: List<SensorInfo>): List<SensorInfo> {
        if (sensors.size < 2) {
            return sensors.map(::normalizePublishedSensor)
        }
        val deduped = LinkedHashMap<String, SensorInfo>()
        sensors.forEach { original ->
            val sensor = normalizePublishedSensor(original)
            val existing = deduped[sensor.serial]
            if (existing == null) {
                deduped[sensor.serial] = sensor
            } else {
                android.util.Log.w(
                    "SensorViewModel",
                    "Deduping duplicate published sensor ${sensor.serial} (${existing.displayName} / ${sensor.displayName})"
                )
                deduped[sensor.serial] = mergeDuplicateSensorInfo(existing, sensor)
            }
        }
        return deduped.values.toList()
    }

    private fun assignVisibleSensorColors(sensors: List<SensorInfo>): List<SensorInfo> {
        val assignedColors = SensorVisuals.distinctColorArgbs(sensors.map { it.serial })
        return sensors.mapIndexed { index, sensor ->
            sensor.copy(assignedColorArgb = assignedColors[index])
        }
    }

    init {
        // Initial refresh with device sync — only time we need to call updateDevices() automatically
        refreshSensorsWithDeviceSync()
    }

    /**
     * Start real-time polling when Sensors screen becomes visible.
     * Call this from LaunchedEffect in SensorScreen.
     */
    fun startPolling() {
        // Cancel any existing job first
        pollingJob?.cancel()
        pollingJob = viewModelScope.launch {
            // Re-entering the Sensors screen should resync the callback/device list once.
            // ViewModels survive tab switches, and follower/mirror sensors can appear while
            // the existing VM is alive. Without this, the screen can keep a stale callback
            // snapshot until full app restart.
            val now = SystemClock.elapsedRealtime()
            if (now - lastDeviceSyncElapsedMs > 1500L) {
                refreshSensorsWithDeviceSync()
            } else {
                refreshSensors()
            }
            // Ticks are awaited rather than fired-and-forgotten so a slow refresh can never
            // stack up behind the next one. Idle ticks (nothing in the published list moved)
            // back off toward IDLE_POLL_INTERVAL_MS; any real change snaps straight back to
            // the responsive interval, so a visible screen still feels live.
            var idleTicks = 0
            var lastRssiRequestElapsedMs = 0L
            while (true) {
                // The card's signal bars: asked of the phone's controller only while the
                // screen is open, and the answer is picked up by a later refresh.
                val elapsedNow = SystemClock.elapsedRealtime()
                if (elapsedNow - lastRssiRequestElapsedMs >= RSSI_REQUEST_INTERVAL_MS) {
                    lastRssiRequestElapsedMs = elapsedNow
                    runCatching { SensorBluetooth.mygatts()?.forEach { it.requestRssi() } }
                }
                val deviceListDirty = ManagedSensorUiSignals.consumeDeviceListDirty()
                if (deviceListDirty) {
                    lastDeviceSyncElapsedMs = SystemClock.elapsedRealtime()
                }
                val changed = refreshSensorsSuspend(syncDeviceList = deviceListDirty)
                // A dirty signal is an explicit "state moved" hint, so it resets the back-off
                // even when the rebuilt list happens to compare equal.
                idleTicks = if (changed || deviceListDirty) 0 else (idleTicks + 1)
                val interval = if (idleTicks >= IDLE_POLL_AFTER_TICKS) {
                    IDLE_POLL_INTERVAL_MS
                } else {
                    ACTIVE_POLL_INTERVAL_MS
                }
                kotlinx.coroutines.delay(interval)
            }
        }
    }

    /**
     * Stop polling when leaving Sensors screen.
     * Call this from DisposableEffect onDispose in SensorScreen.
     */
    fun stopPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }

    /**
     * Set the main active sensor (for notifications/xDrip).
     * Multi-sensor: No longer clears the Room DB. The new sensor's data is already
     * in Room (synced via HistorySync). The dashboard/chart will automatically
     * filter by the new main sensor serial. We just trigger a sync to ensure
     * the latest data is available.
     */
    fun setMain(serial: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val previous = SensorIdentity.resolveMainSensor()
                MultiSensorSelection.moveToFront(serial, _sensors.value.map { it.serial })
                SensorBluetooth.setCurrentSensorSelection(serial)
                if (!SensorIdentity.matches(previous, serial)) tk.glucodata.data.HistoryRepository.primaryChanged(serial)
                // Ensure this sensor's data is synced into Room (non-destructive)
                tk.glucodata.data.HistorySync.mergeFullSyncForSensor(serial)
                refreshSensorsWithDeviceSync()
                UiRefreshBus.requestDataRefresh()
            } catch (e: Exception) {
                android.util.Log.e("SensorVM", "Failed to set main sensor: ${e.message}")
            }
        }
    }

    /** Pins this sensor's colour everywhere it is drawn, or null to go back to automatic. */
    fun setSensorColor(serial: String, colorArgb: Int?) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                SensorVisuals.setColorOverride(serial, colorArgb)
                refreshSensorsWithDeviceSync()
                UiRefreshBus.requestDataRefresh()
            } catch (e: Exception) {
                android.util.Log.e("SensorVM", "Failed to set sensor color: ${e.message}")
            }
        }
    }

    fun toggleDisplaySelection(serial: String) {
        changeDisplaySelection("toggle display sensor") { available, primary ->
            if (available.none { SensorIdentity.matches(it, serial) }) return@changeDisplaySelection emptyList()
            MultiSensorSelection.toggle(serial, available, primary)
        }
    }

    fun toggleDashboardSensor(serial: String, dashboardIds: List<String>) {
        changeDisplaySelection("toggle dashboard sensor") { _, primary ->
            val selected = MultiSensorSelection.selectedAvailable(dashboardIds, primary)
            val order = MultiSensorSelection.dashboardOrder(dashboardIds, selected)
            val target = order.firstOrNull { SensorIdentity.matches(it, serial) }
                ?: return@changeDisplaySelection emptyList()
            val wasShown = selected.any { SensorIdentity.matches(it, target) }
            if (wasShown && selected.size == 1) return@changeDisplaySelection emptyList()
            val next = order.filter { id ->
                if (SensorIdentity.matches(id, target)) !wasShown
                else selected.any { SensorIdentity.matches(it, id) }
            }
            MultiSensorSelection.setDashboardOrder(order, selected = next)
            next
        }
    }

    fun moveDashboardSensor(serial: String, target: String, dashboardIds: List<String>) {
        changeDisplaySelection("reorder dashboard sensors") { _, primary ->
            val selected = MultiSensorSelection.selectedAvailable(dashboardIds, primary)
            val order = MultiSensorSelection.dashboardOrder(dashboardIds, selected).toMutableList()
            val from = order.indexOfFirst { SensorIdentity.matches(it, serial) }
            val to = order.indexOfFirst { SensorIdentity.matches(it, target) }
            if (from < 0 || to < 0 || from == to) return@changeDisplaySelection emptyList()
            order.add(to, order.removeAt(from))
            val next = order.filter { id -> selected.any { SensorIdentity.matches(it, id) } }
                .takeIf { it != selected }
            // Moving a hidden row does not change the main sensor or rebuild its history.
            MultiSensorSelection.setDashboardOrder(order, selected = next)
            next.orEmpty()
        }
    }

    private val displaySelectionMutex = kotlinx.coroutines.sync.Mutex()

    private fun changeDisplaySelection(
        action: String,
        update: (available: List<String>, primary: String?) -> List<String>
    ) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                displaySelectionMutex.withLock {
                    val available = _sensors.value.map { it.serial }
                    val currentPrimary = SensorIdentity.resolveMainSensor()
                    val primary = update(available, currentPrimary).firstOrNull()
                        ?: return@withLock
                    if (!SensorIdentity.matches(currentPrimary, primary)) {
                        SensorBluetooth.setCurrentSensorSelection(primary)
                        tk.glucodata.data.HistoryRepository.primaryChanged(primary)
                        tk.glucodata.data.HistorySync.mergeFullSyncForSensor(primary)
                    }
                    tk.glucodata.Notify.refreshAfterDisplaySourcesChanged()
                    refreshSensorsWithDeviceSync()
                    UiRefreshBus.requestDataRefresh()
                }
            } catch (e: Exception) {
                android.util.Log.e("SensorVM", "Failed to $action: ${e.message}")
            }
        }
    }

    fun refreshSensors() {
        refreshSensorsInternal(syncDeviceList = false)
    }

    /**
     * Edit 60c: Full refresh that also calls SensorBluetooth.updateDevices() to sync the
     * device list with native state. This is expensive (touches SharedPrefs, native sensors,
     * generates ~16 log lines per call) so it should only be called on actual state changes
     * (init, set main, remove sensor, etc.), NOT on the 2-second polling loop.
     */
    private fun refreshSensorsWithDeviceSync() {
        lastDeviceSyncElapsedMs = SystemClock.elapsedRealtime()
        refreshSensorsInternal(syncDeviceList = true)
    }

    private fun mapManagedSensorInfo(snapshot: ManagedSensorUiSnapshot): SensorInfo {
        val vendorCalibrations = snapshot.vendorCalibrations.map { record ->
            VendorCalibrationInfo(
                index = record.index,
                referenceGlucoseMgDl = record.referenceGlucoseMgDl,
                timeOffsetMinutes = record.timeOffsetMinutes,
                timestampMs = record.timestampMs,
                cf = record.cf,
                offset = record.offset,
                isValid = record.isValid,
                source = record.source,
                appliedGlucoseId = record.appliedGlucoseId,
                appliedAtMs = record.appliedAtMs,
                outputGlucoseMgDl = record.outputGlucoseMgDl
            )
        }
        val isAiDex = snapshot.uiFamily == ManagedSensorUiFamily.AIDEX
        val isMq = snapshot.uiFamily == ManagedSensorUiFamily.MQ
        val isIcan = snapshot.uiFamily == ManagedSensorUiFamily.ICAN
        val isAnytime = snapshot.uiFamily == ManagedSensorUiFamily.ANYTIME
        val isMedtrum = snapshot.uiFamily == ManagedSensorUiFamily.MEDTRUM
        val isSibionics = snapshot.uiFamily == ManagedSensorUiFamily.SIBIONICS
        val isSibionics2 = isSibionics && snapshot.vendorModel.equals("Sibionics 2", ignoreCase = true)
        val detailsConnectionStatus = if (snapshot.showConnectionStatusInDetails) {
            snapshot.connectionStatus
        } else {
            ""
        }
        val handoffUiState = SensorOwnershipRuntime.handoffUiState(snapshot.serial)
        val handoffStatus = when (handoffUiState) {
            SensorHandoffUiState.HANDING_TO_WATCH ->
                Applic.app.getString(tk.glucodata.R.string.wear_claim_state_requesting)
            SensorHandoffUiState.STREAMING_FROM_WATCH ->
                Applic.app.getString(tk.glucodata.R.string.status_watch_reading)
            SensorHandoffUiState.NONE -> null
        }
        val sensorIndex = runCatching {
            if (snapshot.dataptr != 0L) {
                Natives.getSensorIndexFromDataPtr(snapshot.dataptr)
            } else {
                Natives.getSensorIndex(snapshot.serial)
            }
        }.getOrDefault(-1)
        return SensorInfo(
            serial = snapshot.serial,
            displayName = tk.glucodata.SensorDisplayName.fromManagedSnapshot(snapshot),
            deviceAddress = snapshot.deviceAddress,
            connectionStatus = if (handoffUiState == SensorHandoffUiState.NONE) detailsConnectionStatus else "",
            starttime = if (snapshot.startTimeMs > 0) bluediag.datestr(snapshot.startTimeMs) else "",
            streaming = snapshot.isUiEnabled,
            rssi = snapshot.rssi,
            dataptr = snapshot.dataptr,
            officialEnd = if (snapshot.officialEndMs > 0) bluediag.datestr(snapshot.officialEndMs) else "",
            expectedEnd = if (snapshot.expectedEndMs > 0) bluediag.datestr(snapshot.expectedEndMs) else "",
            viewMode = snapshot.viewMode,
            autoResetDays = snapshot.autoResetDays,
            isSibionics = isSibionics,
            isSibionics2 = isSibionics2,
            isAidex = isAiDex,
            isMq = isMq,
            isIcan = isIcan,
            isAnytime = isAnytime,
            isMedtrum = isMedtrum,
            vendor = SensorVendor.fromManagedFamily(snapshot.uiFamily),
            sensorType = SensorTypeName.fromManagedFamily(snapshot.uiFamily, snapshot.vendorModel),
            startMs = snapshot.startTimeMs,
            officialEndMs = snapshot.officialEndMs,
            expectedEndMs = snapshot.expectedEndMs,
            customCalEnabled = snapshot.customAlgorithmEnabled,
            customCalIndex = snapshot.customAlgorithmMode,
            customCalAutoReset = false,
            algorithmSensitivity = snapshot.algorithmSensitivity,
            automaticAlgorithmSensitivity = snapshot.automaticAlgorithmSensitivity,
            hasAlgorithmSensitivityOverride = snapshot.hasAlgorithmSensitivityOverride,
            supportsDisplayModes = snapshot.supportsDisplayModes,
            supportsManualCalibration = snapshot.supportsManualCalibration,
            supportsHardwareReset = snapshot.supportsHardwareReset,
            supportsClearCalibration = snapshot.supportsClearCalibration,
            sensorDetailTelemetry = snapshot.sensorDetailTelemetry,
            factoryCalibrationInstalled = snapshot.factoryCalibrationInstalled,
            detailedStatus = handoffStatus ?: snapshot.subtitleStatus.ifBlank {
                snapshot.detailedStatus.ifBlank { snapshot.connectionStatus }
            },
            isActive = snapshot.isActive,
            isVendorPaired = snapshot.isVendorPaired,
            vendorCalibrations = vendorCalibrations,
            isVendorConnected = snapshot.isVendorConnected,
            canApplyVendorCalibration = VendorCalibrationRelay.canApplyVendorCalibration(
                supportsManualCalibration = snapshot.supportsManualCalibration,
                localVendorConnected = snapshot.isVendorConnected,
                handoffUiState = handoffUiState,
                wearTransportAvailable = MessageSender.isWearTransportAvailable(),
                hasMessageSender = MessageSender.getMessageSender() != null,
            ),
            batteryMillivolts = snapshot.batteryMillivolts,
            batteryPercent = snapshot.batteryPercent,
            isSensorExpired = snapshot.isSensorExpired,
            sensorRemainingHours = snapshot.sensorRemainingHours,
            sensorAgeHours = snapshot.sensorAgeHours,
            vendorFirmware = snapshot.vendorFirmware,
            vendorHardware = snapshot.vendorHardware,
            vendorModel = snapshot.vendorModel,
            vendorBrand = snapshot.vendorBrand,
            resetCompensationActive = snapshot.resetCompensationActive,
            resetCompensationStatus = snapshot.resetCompensationStatus,
            handoffUiState = handoffUiState,
            sensorIndex = sensorIndex,
        )
    }

    private fun refreshSensorsInternal(syncDeviceList: Boolean) {
        viewModelScope.launch { refreshSensorsSuspend(syncDeviceList) }
    }

    /**
     * Rebuild the published sensor list and return whether it actually changed.
     *
     * Runs on [kotlinx.coroutines.Dispatchers.Default]: per sensor this does a handful of JNI
     * calls, `SimpleDateFormat` work via [bluediag.datestr] and resource lookups, none of which
     * belong on the UI thread when the polling loop repeats them every couple of seconds.
     * Publishing to [_sensors] at the end is safe from any thread — `StateFlow` handles the
     * hand-off, and Compose collects it back on Main.
     *
     * The returned flag lets the polling loop back off while nothing is moving.
     */
    private suspend fun refreshSensorsSuspend(syncDeviceList: Boolean): Boolean =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val previous = _sensors.value
            if (syncDeviceList) {
                SensorBluetooth.updateDevices()
            }
            val gatts = SensorBluetooth.mygatts() ?: ArrayList()
            
            // Preserve the explicit current selection even if that sensor is not active.
            // A non-active sensor can still be a valid dashboard/history target.
            val activeSensors = try { Natives.activeSensors() } catch (_: Exception) { null }
            val activeSensorSerial = try {
                SensorIdentity.resolveMainSensor()
            } catch (e: Exception) {
                null
            }

            // Edit 56c: Build a set of active sensor serials for filtering.
            // Legacy sensors not in activeSensors() are finished — exclude them from the UI.
            // AiDex sensors (X- prefix) are managed via SharedPreferences, not activeSensors().
            val activeSet = activeSensors?.toHashSet() ?: HashSet()
            val persistedBleErrors = BleErrorHistory.events()

            val sensorList = gatts.mapNotNull { gatt ->
                try {
                    // Edit 56c: Skip finished legacy sensors (not in activeSensors list).
                    // AiDex sensors bypass this check since they're tracked in SharedPreferences.
                    val serial = gatt.SerialNumber ?: ""
                    if (!SensorIdentity.isUsableSensorId(serial)) {
                        android.util.Log.e("SensorVM", "Discarding callback with invalid sensor identity")
                        return@mapNotNull null
                    }
                    val managedOutsideNative =
                        gatt is ManagedBluetoothSensorDriver && gatt.isManagedOutsideNativeActiveSet()
                    if (!managedOutsideNative && serial.isNotEmpty() && !activeSet.contains(serial)) {
                        android.util.Log.d("SensorVM", "Edit 56c: Filtering out finished sensor $serial from UI")
                        return@mapNotNull null
                    }
                    
                    if (gatt is ManagedBluetoothSensorDriver) {
                        val snapshot = gatt.getManagedUiSnapshot(activeSensorSerial) ?: return@mapNotNull null
                        mapManagedSensorInfo(snapshot)
                    } else {
                        // LEGACY NATIVE SENSOR LOGIC
                        val officialEndMs = Natives.getSensorEndTime(gatt.dataptr, true)
                        val expectedEndMs = Natives.getSensorEndTime(gatt.dataptr, false)
                        val startMs = Natives.getSensorStartmsec(gatt.dataptr)
                        val nativeViewMode = Natives.getViewMode(gatt.dataptr)
                        var autoResetDays = Natives.getAutoResetDays(gatt.dataptr)
                        val isSi2 = Natives.isSibionics2(gatt.dataptr)
                        val isSi = Natives.isSibionics(gatt.dataptr)
                        val nativeSensorKind =
                            runCatching { Natives.getLibreVersion(gatt.dataptr) }.getOrDefault(-1)
                        // Native decides Libre 2 by elimination -- anything not flagged
                        // Sibionics, Dexcom, Accu-Chek or AiDex is Libre 2 -- so a shell a
                        // managed driver writes into is Libre 2 to the ladder, and a phone
                        // receiving it over Clone has no driver record to correct that.
                        // The driver that holds the sensor stamps its family into the info
                        // block, which travels with the sensor; that is the first word.
                        // A shell written before the stamp existed reads as no family, and
                        // for those the old rule stands: Libre 2 by elimination on a
                        // record this phone never paired with is not evidence of anything,
                        // so it claims nothing rather than claiming wrongly.
                        val nativeFamily = ManagedSensorUiFamily.fromNativeCode(
                            runCatching { Natives.getSensorManagedFamily(gatt.dataptr) }.getOrDefault(0)
                        )
                        val mirrored = tk.glucodata.CloneSensorRegistry.isCloneSensor(gatt.SerialNumber) ||
                            (gatt.mActiveDeviceAddress == null && !gatt.hasLocallyConnectedGatt())
                        val unknownVendor = mirrored &&
                            nativeSensorKind == tk.glucodata.SensorSourceResolver.SENSOR_KIND_LIBRE2
                        val sensorVendor = when {
                            nativeFamily != ManagedSensorUiFamily.GENERIC -> SensorVendor.fromManagedFamily(nativeFamily)
                            unknownVendor -> SensorVendor.UNKNOWN
                            else -> SensorVendor.fromNativeKind(nativeSensorKind)
                        }
                        val sensorType = when {
                            nativeFamily != ManagedSensorUiFamily.GENERIC -> SensorTypeName.fromManagedFamily(nativeFamily)
                            unknownVendor -> SensorTypeName.UNKNOWN
                            else -> SensorTypeName.fromNativeKind(nativeSensorKind, isSi2)
                        }
                        // Managed and legacy Sibionics 2 both default to 22 days, while preserving
                        // an explicit earlier reset target selected with the sensor-card stepper.
                        if (isSi2 && autoResetDays !in 1..22 && autoResetDays != 300) {
                            Natives.setAutoResetDays(gatt.dataptr, 22)
                            autoResetDays = 22
                        }
    
                        // Get custom calibration settings
                        val customSettings = Natives.getCustomCalibrationSettings(gatt.dataptr)
                        val customEnabled = (customSettings and 1L) != 0L
                        val customAutoReset = (customSettings and 2L) != 0L
                        val customIndex = ((customSettings ushr 8) and 0xFF).toInt()
    
                        // Get detailed status from native code
                        val nativeStatus = Natives.getsensortext(gatt.dataptr) ?: ""
                        val nativeStatusClass = classifyLegacySensorStatus(nativeStatus)
                        val sensorErrorActive = nativeStatusClass == LegacySensorStatusText.SensorError ||
                            nativeStatusClass == LegacySensorStatusText.ReplaceSensor
                        val sensorErrorCode = if (sensorErrorActive) {
                            runCatching { Natives.getSensorErrorCode(gatt.dataptr) }.getOrDefault(0)
                        } else {
                            0
                        }
                        val bleStatus = gatt.constatstatusstr ?: ""
                        val warmupStatus = getLegacyWarmupStatus(tk.glucodata.Applic.app, gatt.dataptr, nativeStatus)
                        
                        // Edit 85: Check `stop` (paused) state via SensorBluetooth helper.
                        // SuperGattCallback.stop is protected, not accessible from this package,
                        // so we use SensorBluetooth.isSensorPaused() as a same-package bridge.
                        // Libre 2's persisted streaming-enabled flag is sensor configuration,
                        // not evidence of a connection on this phone. Clone and watch delivery
                        // have their own status paths below and in SensorCard.
                        val isPaused = SensorBluetooth.isSensorPaused(gatt)
                        val isActivelyReceiving = isLegacySensorReceiving(
                            isPaused = isPaused,
                            localGattConnected = (gatt as? Libre2GattCallback)?.hasLocallyConnectedGatt(),
                            nativeStatus = nativeStatus,
                            streamingEnabled = gatt.streamingEnabled(),
                        )

                        // constatstatusstr records the LAST connection event
                        // ("Status=N", "Loss of signal", ...) and is never cleared
                        // when the link recovers, so any of those strings can stick
                        // around while readings flow. A reading newer than the event
                        // proves recovery: the recorded status is then history and
                        // only shown in the timestamped "Last BLE error" detail row.
                        val bleStatusOutdated = SensorBluetooth.connectionStatusOutdated(gatt)

                        fun mapBleStatus(status: String): String = when {
                            status == "Status=133" -> tk.glucodata.Applic.app.getString(tk.glucodata.R.string.status_connection_failed)
                            status.startsWith("Status=") ->
                                tk.glucodata.Applic.app.getString(tk.glucodata.R.string.status_disconnected) +
                                    " (" + status.removePrefix("Status=") + ")"
                            // Literals written by the GATT callbacks, localized at
                            // display time (they double as state markers in code).
                            status == "Loss of signal" -> tk.glucodata.Applic.app.getString(tk.glucodata.R.string.lossofsignal)
                            status == "resetdataptr" -> tk.glucodata.Applic.app.getString(tk.glucodata.R.string.status_disconnected)
                            else -> status
                        }

                        fun mapNativeStatus(status: String): String =
                            when (classifyLegacySensorStatus(status)) {
                                LegacySensorStatusText.SensorError ->
                                    tk.glucodata.Applic.app.getString(tk.glucodata.R.string.sensor_error)
                                LegacySensorStatusText.ReplaceSensor ->
                                    tk.glucodata.Applic.app.getString(tk.glucodata.R.string.sensor_replace)
                                LegacySensorStatusText.ScanSensor ->
                                    tk.glucodata.Applic.app.getString(tk.glucodata.R.string.sensor_scan_needed)
                                LegacySensorStatusText.SensorEnded ->
                                    tk.glucodata.Applic.app.getString(tk.glucodata.R.string.sensor_ended)
                                LegacySensorStatusText.WarmingUp ->
                                    tk.glucodata.Applic.app.getString(tk.glucodata.R.string.sensor_warming_up)
                                LegacySensorStatusText.Other -> status
                            }

                        // Handed to the watch: the driver here is paused and its
                        // last connection event ("Loss of signal") describes how
                        // this device stopped reading, not what is happening to
                        // the sensor — which the watch is reading perfectly well.
                        val handoffUiState = runCatching {
                            SensorOwnershipRuntime.handoffUiState(gatt.SerialNumber)
                        }.getOrDefault(SensorHandoffUiState.NONE)

                        val finalStatus = when {
                            handoffUiState == SensorHandoffUiState.HANDING_TO_WATCH ->
                                Applic.app.getString(tk.glucodata.R.string.wear_claim_state_requesting)
                            handoffUiState == SensorHandoffUiState.STREAMING_FROM_WATCH ->
                                Applic.app.getString(tk.glucodata.R.string.status_watch_reading)
                            warmupStatus != null -> warmupStatus
                            nativeStatus.isNotEmpty() -> mapNativeStatus(nativeStatus)
                            // Only when the sensor reports no status of its own: a dead link
                            // is then more useful than the last transport code.
                            bleStatus == "Loss of signal" && !bleStatusOutdated -> mapBleStatus(bleStatus)
                            // Pass through custom status strings from GATT callbacks (e.g., "Connected, waiting for data...", "Connected, raw values received")
                            bleStatus.isNotEmpty() && !bleStatus.startsWith("Status=") && !bleStatusOutdated -> mapBleStatus(bleStatus)
                            isActivelyReceiving -> tk.glucodata.Applic.app.getString(tk.glucodata.R.string.status_connected)
                            else -> tk.glucodata.Applic.app.getString(tk.glucodata.R.string.status_disconnected)
                        }

                        val displayStatus = finalStatus
                        val sensorSerial = SensorIdentity.resolveAppSensorId(gatt.SerialNumber)
                            ?: gatt.SerialNumber
                            ?: "Unknown"
                        val isGattFailure = bleStatus.startsWith("Status=") &&
                            bleStatus.removePrefix("Status=").toIntOrNull()?.let { it != 0 } != false
                        val liveError = when {
                            isGattFailure ||
                                (bleStatusOutdated && bleStatus.isNotEmpty() &&
                                    !bleStatus.startsWith("Status=") &&
                                    bleStatus != "Loss of signal") -> BleErrorEvent(
                                sensorId = sensorSerial,
                                status = bleStatus,
                                atMs = SensorBluetooth.connectionStatusChangedAt(gatt),
                            )
                            else -> null
                        }
                        // A newly constructed callback has no memory of the previous process.
                        // Once readings are flowing again, restore its latest retained failure so
                        // the one-hour card window survives an app or APK restart. A loss warning
                        // is never restored: it is a current-state signal, not history.
                        val displayedError = liveError
                            ?: persistedBleErrors.firstOrNull {
                                SensorIdentity.matches(it.sensorId, sensorSerial) &&
                                    persistedBleErrorStillRelevant(it.status)
                            }.takeIf { isActivelyReceiving }
                        val sensorIndex = Natives.getSensorIndexFromDataPtr(gatt.dataptr)
                        val currentViewMode = nativeViewMode
                        val isActiveSensor = activeSensorSerial != null && SensorIdentity.matches(sensorSerial, activeSensorSerial)
    
                        SensorInfo(
                            serial = sensorSerial,
                            // mygetDeviceName falls back to "?" when there is no bonded
                            // device behind the callback, which is every Clone record. That
                            // sentinel is not a name, so the serial stands in for it here the
                            // same way it does for a managed snapshot.
                            displayName = tk.glucodata.SensorDisplayName.fromCallback(gatt, sensorSerial),
                            deviceAddress = gatt.mActiveDeviceAddress ?: "Unknown",
                            connectionStatus = displayedError?.status?.let(::mapBleStatus).orEmpty(),
                            connectionStatusAtMs = displayedError?.atMs ?: 0L,
                            starttime = if (startMs > 0) tk.glucodata.bluediag.datestr(startMs) else "",
                            streaming = warmupStatus == null && isActivelyReceiving,
                            paused = isPaused,
                            rssi = gatt.readrssi,
                            dataptr = gatt.dataptr,
                            officialEnd = if(officialEndMs > 0) tk.glucodata.bluediag.datestr(officialEndMs) else "",
                            expectedEnd = if(expectedEndMs > 0) tk.glucodata.bluediag.datestr(expectedEndMs) else "",
                            viewMode = currentViewMode,
                            autoResetDays = autoResetDays,
                            isSibionics = isSi,
                            isSibionics2 = isSi2,
                            isAidex = false,
                            vendor = sensorVendor,
                            sensorType = sensorType,
                            // Asked of the native record, which a Clone receiver or an
                            // NFC-only Libre has even where the type above is unknown.
                            hasLibreHistoryLane = runCatching {
                                Natives.hasSensorHistoryLane(gatt.dataptr)
                            }.getOrDefault(false),
                            startMs = startMs,
                            officialEndMs = officialEndMs,
                            expectedEndMs = expectedEndMs,
                            customCalEnabled = customEnabled,
                            customCalIndex = customIndex,
                            customCalAutoReset = customAutoReset,
                            supportsDisplayModes = isSi,
                            supportsManualCalibration = false,
                            supportsHardwareReset = isSi,
                            detailedStatus = displayStatus,
                            isActive = isActiveSensor,
                            handoffUiState = handoffUiState,
                            sensorIndex = sensorIndex,
                            dexcomBluetoothSlot = (gatt as? tk.glucodata.DexGattCallback)?.authSlot ?: 0,
                            dexcomPairingCode = (gatt as? tk.glucodata.DexGattCallback)?.pairingCode.orEmpty(),
                            sensorErrorCode = sensorErrorCode,
                        )
                    }
                } catch (e: Exception) {
                    android.util.Log.e("SensorViewModel", "Error loading sensor ${gatt.SerialNumber}", e)
                    SensorInfo(
                        serial = gatt.SerialNumber ?: "Error",
                        displayName = tk.glucodata.SensorDisplayName.fromCallback(gatt, gatt.SerialNumber ?: "Error"),
                        deviceAddress = gatt.mActiveDeviceAddress ?: "Unknown",
                        connectionStatus = "Load Error",
                        starttime = "",
                        streaming = false,
                        rssi = 0,
                        dataptr = gatt.dataptr,
                        officialEnd = "",
                        expectedEnd = "",
                        viewMode = 0,
                        autoResetDays = 0,
                        isSibionics = false,
                        isSibionics2 = false,
                        isAidex = false,
                        isIcan = false,
                        startMs = 0L,
                        officialEndMs = 0L,
                        expectedEndMs = 0L,
                        customCalEnabled = false,
                        customCalIndex = 0,
                        customCalAutoReset = false,
                        supportsDisplayModes = false,
                        supportsManualCalibration = false,
                        detailedStatus = "Error: ${e.message}",
                        isActive = false
                    )
                }
            }
            val deduped = dedupePublishedSensors(sensorList)
            val selectedOrder = MultiSensorSelection.selectedAvailable(
                availableSensorIds = deduped.map { it.serial },
                primarySensorId = activeSensorSerial
            )
            val selectedSensors = deduped.map { sensor ->
                sensor.copy(
                    isSelectedForDisplay = selectedOrder.any { selected ->
                        SensorIdentity.matches(sensor.serial, selected)
                    }
                )
            }
            val sortedSensors = selectedSensors
                .withIndex()
                .sortedWith(
                    compareBy<IndexedValue<SensorInfo>> { indexed ->
                        selectedOrder.indexOfFirst { selected ->
                            SensorIdentity.matches(indexed.value.serial, selected)
                        }.takeIf { it >= 0 } ?: Int.MAX_VALUE
                    }.thenBy { indexed -> indexed.index }
                )
                .map { it.value }
            val published = assignVisibleSensorColors(sortedSensors)
            _sensors.value = published
            published != previous
        }

    fun setAutoResetDays(serial: String, days: Int) {
        val gatt = findGatt(serial)
        if (gatt != null) {
            if (gatt is ManagedSensorMaintenanceDriver && gatt.supportsAutoReset()) {
                gatt.setAutoResetDays(days)
            } else if (gatt.dataptr != 0L) {
                Natives.setAutoResetDays(gatt.dataptr, days)
            }
            refreshSensors()
        }
    }

    fun setSibionicsCustomAlgorithm(serial: String, enabled: Boolean) {
        val gatt = findGatt(serial) ?: return
        if (gatt is ManagedSensorMaintenanceDriver && gatt.supportsCustomAlgorithm()) {
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val success = runCatching { gatt.setCustomAlgorithmEnabled(enabled) }.getOrDefault(false)
                android.util.Log.i("SensorVM", "Managed Sibionics custom algorithm=$enabled result=$success serial=$serial")
                refreshSensors()
            }
            return
        }
        if (gatt.dataptr != 0L) {
            if (enabled) updateCustomCalibration(serial, true, 9, false)
            else disableCustomCalAndReplay(serial)
        }
    }

    fun setSibionicsAlgorithmMode(serial: String, mode: Int) {
        val gatt = findGatt(serial) ?: return
        if (gatt is ManagedSensorMaintenanceDriver && gatt.supportsCustomAlgorithm()) {
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val success = runCatching { gatt.setCustomAlgorithmMode(mode) }.getOrDefault(false)
                android.util.Log.i("SensorVM", "Managed Sibionics algorithm mode=$mode result=$success serial=$serial")
                refreshSensors()
            }
        }
    }

    fun setAiDexAlgorithmMode(serial: String, mode: Int) {
        val gatt = findGatt(serial) ?: return
        val driver = gatt as? tk.glucodata.drivers.aidex.AiDexDriver ?: return
        aiDexAlgorithmChoices.submit(gatt.SerialNumber) {
            val success = runCatching { driver.setCustomAlgorithmMode(mode) }.getOrDefault(false)
            android.util.Log.i("SensorVM", "AiDex algorithm mode=$mode result=$success serial=$serial")
            refreshSensors()
        }
    }

    private val aiDexAlgorithmChoices by lazy { OrderedSensorActions(viewModelScope) }

    fun setSibionicsAlgorithmSensitivity(serial: String, sensitivity: Float?) {
        val gatt = findGatt(serial) ?: return
        if (gatt is ManagedSensorMaintenanceDriver && gatt.supportsAlgorithmSensitivity()) {
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val success = runCatching {
                    gatt.setAlgorithmSensitivityOverride(sensitivity)
                }.getOrDefault(false)
                android.util.Log.i(
                    "SensorVM",
                    "Managed Sibionics sensitivity=$sensitivity result=$success serial=$serial",
                )
                refreshSensors()
            }
        }
    }

    fun restartSibionicsAlgorithm(serial: String) {
        val gatt = findGatt(serial) ?: return
        if (gatt is ManagedSensorMaintenanceDriver && gatt.supportsClearCalibrationAction()) {
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                gatt.clearSensorCalibration()
                refreshSensors()
            }
        } else if (gatt.dataptr != 0L) {
            localReplay(serial)
        }
    }

    private fun clearSibionicsTransmitterBinding(gatt: SuperGattCallback, reason: String) {
        val dataptr = gatt.dataptr
        if (dataptr == 0L) return
        try {
            if (!Natives.isSibionics(dataptr)) return
            Natives.siClearTransmitterBinding(dataptr)
            try {
                gatt.setDeviceAddress(null)
            } catch (_: Throwable) {}
            android.util.Log.i("SensorVM", "Cleared Sibionics transmitter binding for ${gatt.SerialNumber} ($reason)")
        } catch (t: Throwable) {
            android.util.Log.e("SensorVM", "clearSibionicsTransmitterBinding($reason) failed: ${t.message}")
        }
    }

    private fun wipeSibionicsDataIfNeeded(gatt: SuperGattCallback, reason: String) {
        val dataptr = gatt.dataptr
        if (dataptr == 0L) return
        try {
            if (!Natives.isSibionics(dataptr)) {
                android.util.Log.w(
                    "SensorVM",
                    "wipeSibionicsDataIfNeeded($reason): ${gatt.SerialNumber} is not Sibionics, skipping siWipeDataOnly"
                )
                return
            }
            Natives.siWipeDataOnly(dataptr)
            clearSibionicsTransmitterBinding(gatt, reason)
        } catch (t: Throwable) {
            android.util.Log.e("SensorVM", "wipeSibionicsDataIfNeeded($reason) failed: ${t.message}")
        }
    }

    private fun deleteStoredHistory(serial: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                tk.glucodata.data.HistoryRepository().deleteAllHistoryForSensor(serial)
                UiRefreshBus.requestDataRefresh()
            } catch (t: Throwable) {
                android.util.Log.e("SensorViewModel", "deleteStoredHistory($serial) failed: ${t.message}", t)
            }
        }
    }

    private fun forceDeleteSensorDirectory(serial: String) {
        if (serial.isEmpty()) {
            android.util.Log.w("SensorViewModel", "forceDeleteSensorDirectory called with empty serial")
            return
        }
        try {
            val sensorsDir = java.io.File(tk.glucodata.Applic.app.filesDir, "sensors")
            val sensorDir = java.io.File(sensorsDir, serial)
            if (sensorDir.exists()) {
                val success = sensorDir.deleteRecursively()
                android.util.Log.i("SensorViewModel", "Force deleting sensor dir $serial: $success")
            }
        } catch (e: Exception) {
            android.util.Log.e("SensorViewModel", "Failed to force delete sensor dir $serial", e)
        }
    }

    // Edit 76: Remove an AiDex sensor from SharedPrefs (reverted to Edit 56a inline implementation).
    private fun removeAiDexFromPrefs(serial: String) {
        try {
            val prefs = tk.glucodata.Applic.app.getSharedPreferences("tk.glucodata_preferences", android.content.Context.MODE_PRIVATE)
            val sensors = prefs.getStringSet("aidex_sensors", HashSet()) ?: return
            val updated = HashSet(sensors)
            val removed = updated.removeAll { it.startsWith("$serial|") || it == serial }
            if (removed) {
                prefs.edit().putStringSet("aidex_sensors", updated).commit()
                // aidex_sensors feeds AiDexManagedSensorIdentityAdapter.resolveCanonicalSensorId.
                tk.glucodata.SensorIdentity.invalidateCaches()
                android.util.Log.i("SensorVM", "Edit 56a: Removed $serial from aidex_sensors prefs")
            }
        } catch (t: Throwable) {
            android.util.Log.e("SensorVM", "Edit 56a: removeAiDexFromPrefs failed: ${t.message}")
        }
    }

    // Edit 56b: When terminating/forgetting the current lastsensorname, update it to
    // the next active sensor. Otherwise notification/UI state can keep targeting the
    // finished sensor on every refresh cycle.
    // Multi-sensor: No longer calls forceFullSync()/clearAllTables(). Data from the
    // departed sensor stays in Room (harmless — just won't be queried on the dashboard
    // since the dashboard filters by main sensor serial). The next sensor's data is
    // already synced.
    private fun switchAwayFromSensor(serial: String) {
        try {
            if (SensorIdentity.lostMainRole(serial)) {
                val next = SensorBluetooth.resolveReplacementSensorSerial(serial)
                if (next != null) {
                    SensorBluetooth.setCurrentSensorSelection(next)
                    android.util.Log.i("SensorVM", "Edit 56b: Switched current sensor from $serial to $next")
                    // Ensure the new main sensor's data is up-to-date in Room
                    try {
                        tk.glucodata.data.HistorySync.mergeFullSyncForSensor(next)
                    } catch (t2: Throwable) {
                        android.util.Log.e("SensorVM", "switchAwayFromSensor sync failed: ${t2.message}")
                    }
                } else {
                    // No other active sensor — set to empty to stop Notify from hitting getdataptr
                    SensorBluetooth.setCurrentSensorSelection("")
                    android.util.Log.i("SensorVM", "Edit 56b: Cleared current sensor (was $serial, no other active)")
                }
            }
        } catch (t: Throwable) {
            android.util.Log.e("SensorVM", "Edit 56b: switchAwayFromSensor failed: ${t.message}")
        }
    }

    private fun removeNativeSensor(serial: String): Boolean {
        val result = NativeSensorTermination.removeAndConfirm(serial)
        if (result != NativeSensorTermination.Result.CONFIRMED) {
            android.util.Log.e(
                "SensorViewModel",
                "Native termination of $serial was not confirmed: $result",
            )
        }
        return result == NativeSensorTermination.Result.CONFIRMED
    }

    // A sensor leaves the UI only after its durable source of truth has been removed. Bluetooth
    // transport shutdown is best-effort and cannot skip or masquerade as native termination.
    fun terminateSensor(serial: String, wipeData: Boolean = false): Boolean {
        var removed = false
        val gatt = findGatt(serial)
        if (gatt != null) {
            if (gatt is ManagedBluetoothSensorDriver) {
                try {
                    gatt.terminateManagedSensor(wipeData)
                    gatt.removeManagedPersistence(tk.glucodata.Applic.app)
                    switchAwayFromSensor(serial)
                    SensorBluetooth.sensorEnded(serial)
                    removed = true
                } catch (t: Throwable) {
                    android.util.Log.e("SensorViewModel", "terminateSensor($serial) managed removal failed: ${t.message}", t)
                }
            } else if (gatt is tk.glucodata.drivers.aidex.AiDexDriver) {
                try {
                    // AiDex: never call Sibionics wipe JNI here.
                    // If wipeData=true, forceDeleteSensorDirectory() below handles local AiDex files.
                    if (wipeData) {
                        android.util.Log.i("SensorVM", "terminateSensor AiDex wipeData requested: using AiDex-local cleanup only")
                    }
                    try { gatt.forgetVendor() } catch (t: Throwable) {
                        android.util.Log.e("SensorVM", "terminateSensor AiDex forgetVendor failed: ${t.message}")
                    }
                    try { gatt.close() } catch (t: Throwable) {
                        android.util.Log.e("SensorVM", "terminateSensor AiDex close failed: ${t.message}")
                    }
                    if (removeNativeSensor(gatt.SerialNumber ?: serial)) {
                        // Remove from SharedPreferences before sensorEnded so updateDevices()
                        // cannot reconstruct the callback.
                        removeAiDexFromPrefs(serial)
                        switchAwayFromSensor(serial)
                        SensorBluetooth.sensorEnded(serial)
                        removed = true
                    }
                } catch (t: Throwable) {
                    android.util.Log.e("SensorViewModel", "terminateSensor($serial) AiDex removal failed: ${t.message}", t)
                }
            } else {
                // Closing the GATT transport prevents a late notification from reactivating a
                // sensor after its native finished flag has been written. It deliberately keeps
                // dataptr alive until sensorEnded() runs after confirmation.
                try { gatt.setPause(true) } catch (t: Throwable) {
                    android.util.Log.e("SensorViewModel", "terminateSensor($serial) pause failed: ${t.message}", t)
                }
                try { gatt.closeGattTransport() } catch (t: Throwable) {
                    android.util.Log.e("SensorViewModel", "terminateSensor($serial) GATT close failed: ${t.message}", t)
                }
                try {
                    if (wipeData && gatt.dataptr != 0L) {
                        wipeSibionicsDataIfNeeded(gatt, "terminate/wipe")
                    }
                } catch (t: Throwable) {
                    android.util.Log.e("SensorViewModel", "terminateSensor($serial) data wipe failed: ${t.message}", t)
                }
                if (removeNativeSensor(gatt.SerialNumber ?: serial)) {
                    switchAwayFromSensor(serial)
                    SensorBluetooth.sensorEnded(serial)
                    removed = true
                }
            }
        } else {
            // A missing callback must not prevent a native sensor from being finished by name.
            // If no native record exists, clean up a possible orphaned managed record instead.
            try {
                val wasPersisted = ManagedSensorIdentityRegistry
                    .persistedSensorIds(tk.glucodata.Applic.app)
                    .any { SensorIdentity.matches(it, serial) }
                if (wasPersisted) {
                    ManagedSensorIdentityRegistry.removePersistedSensor(tk.glucodata.Applic.app, serial)
                    val stillPersisted = ManagedSensorIdentityRegistry.persistedSensorIds(tk.glucodata.Applic.app)
                        .any { SensorIdentity.matches(it, serial) }
                    if (!stillPersisted) {
                        switchAwayFromSensor(serial)
                        try { SensorBluetooth.sensorEnded(serial) } catch (_: Throwable) {}
                        removed = true
                    }
                } else if (removeNativeSensor(serial)) {
                    switchAwayFromSensor(serial)
                    try { SensorBluetooth.sensorEnded(serial) } catch (_: Throwable) {}
                    removed = true
                }
            } catch (t: Throwable) {
                android.util.Log.e("SensorViewModel", "terminateSensor($serial) callback-free removal failed: ${t.message}", t)
            }
        }

        // Delete local files and stored history only after the durable sensor record is
        // confirmed inactive. The chart and statistics read Room, not the native polls, so
        // without this the checkbox only ever cleared native counters.
        if (removed && wipeData) {
            forceDeleteSensorDirectory(serial)
            deleteStoredHistory(serial)
        }

        refreshSensorsWithDeviceSync()
        return removed
    }

    // Edit 54b: Also mark sensor finished in native so bluetoothactive() won't return it
    // and cause re-creation in updateDevicers(). Stop BLE processing first to prevent race.
    fun forgetSensor(serial: String): Boolean {
        val gatt = findGatt(serial)
        if (gatt != null && gatt !is ManagedBluetoothSensorDriver &&
            gatt !is tk.glucodata.drivers.aidex.AiDexDriver
        ) {
            clearSibionicsTransmitterBinding(gatt, "forget")
        }
        val removed = terminateSensor(serial, wipeData = false)
        if (removed) try { SensorBluetooth.startscan() } catch (_: Throwable) {}
        return removed
    }

    fun resetSensor(serial: String, enableBiasCompensation: Boolean = false) {
         val gatt = findGatt(serial)
         if (gatt != null) {
             if (gatt is tk.glucodata.drivers.aidex.AiDexDriver) {
                 // Route AiDex to multi-strategy reset (runs on IO thread)
                 resetAiDexSensor(serial, enableBiasCompensation)
             } else if (gatt is ManagedSensorMaintenanceDriver && gatt.supportsResetAction()) {
                 viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                     val success = runCatching { gatt.resetSensor() }.getOrDefault(false)
                     android.util.Log.i("SensorVM", "Managed resetSensor result: $success serial=$serial")
                     refreshSensors()
                 }
             } else {
                 Natives.setResetSibionics2(gatt.dataptr, true)
             }
         }
    }

    fun refreshSensorBattery(serial: String): Boolean {
        val driver = findGatt(serial) as? ManagedBluetoothSensorDriver ?: return false
        return runCatching { driver.requestBatteryRefresh() }
            .onFailure {
                android.util.Log.e("SensorVM", "Battery refresh failed to queue for $serial", it)
            }
            .getOrDefault(false)
    }

    fun requestAnytimeHistory(serial: String): Boolean {
        val driver = findGatt(serial) as? AnytimeDriver ?: return false
        return runCatching { driver.requestHistoryBackfill() }
            .onFailure {
                android.util.Log.e("SensorVM", "Anytime history request failed for $serial", it)
            }
            .getOrDefault(false)
            .also {
                UiRefreshBus.requestStatusRefresh()
                refreshSensors()
            }
    }

    fun clearCalibration(serial: String) {
        val gatt = findGatt(serial)
        if (gatt != null && gatt.dataptr != 0L) {
            try { Natives.siClearCalibration(gatt.dataptr) } catch (_: Throwable) {}
        }
    }

    fun clearManagedSensorCalibration(serial: String) {
        val gatt = findGatt(serial)
        if (gatt is ManagedSensorMaintenanceDriver && gatt.supportsClearCalibrationAction()) {
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val success = runCatching { gatt.clearSensorCalibration() }.getOrDefault(false)
                android.util.Log.i("SensorVM", "Managed clearSensorCalibration result: $success serial=$serial")
                refreshSensors()
            }
        }
    }

    fun localReplay(serial: String) {
        val gatt = findGatt(serial)
        if (gatt != null && gatt.dataptr != 0L) {
            try { Natives.siLocalReplay(gatt.dataptr) } catch (_: Throwable) {}
            // Force chart refresh — localReplay modifies polls[] in mmap,
            // Room DB needs sync to reflect the recalibrated values.
            // Multi-sensor: sync only this sensor, not destructive clearAllTables
            try { tk.glucodata.data.HistorySync.forceFullSyncForSensor(serial) } catch (_: Throwable) {}
            UiRefreshBus.requestStatusRefresh()
            refreshSensors()
        }
    }

    /**
     * Fresh-equivalent native restart for Sibionics:
     * rebind native algorithm state from persisted native files while preserving
     * current view mode (Auto/Raw/Auto+Raw/Raw+Auto).
     */
    fun restartSibionicsNativeFresh(serial: String) {
        val gatt = findGatt(serial) ?: return
        if (gatt.dataptr == 0L) return

        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val opId = sibionicsFreshRestartSeq.getAndIncrement()
            val preservedViewMode = try { Natives.getViewMode(gatt.dataptr) } catch (_: Throwable) { 0 }

            val ok = try {
                Natives.siRebindNativeContext(gatt.dataptr, preservedViewMode)
            } catch (t: Throwable) {
                android.util.Log.e("SensorVM", "SibNativeFresh[$opId] native rebind failed: ${t.message}")
                false
            }

            android.util.Log.i(
                "SensorVM",
                "SibNativeFresh[$opId] done ok=$ok preservedViewMode=$preservedViewMode fallbackPath=rebind-only"
            )
            if (ok) {
                try { tk.glucodata.data.HistorySync.forceFullSyncForSensor(serial) } catch (_: Throwable) {}
            }
            refreshSensors()
        }
    }

    fun clearAll(serial: String) {
        val gatt = findGatt(serial)
        if (gatt != null && gatt.dataptr != 0L) {
            try { tk.glucodata.data.HistorySync.markSensorReset(serial) } catch (_: Throwable) {}
            try { Natives.siClearAll(gatt.dataptr) } catch (_: Throwable) {}
        }
    }

    fun setCalibrationMode(serial: String, mode: Int) {
        val gatt = findGatt(serial)
        if (gatt != null) {
            val normalizedMode = ManagedSensorViewModeStore.sanitize(mode)
            ManagedSensorViewModeStore.write(Applic.app, serial, normalizedMode)
            if (gatt is ManagedBluetoothSensorDriver) {
                gatt.viewMode = normalizedMode
            }
            if (gatt.dataptr != 0L) {
                Natives.setViewMode(gatt.dataptr, normalizedMode)
            }
            UiRefreshBus.requestStatusRefresh()
            refreshSensors()
        }
    }

    fun updateCustomCalibration(serial: String, enabled: Boolean, index: Int, autoReset: Boolean) {
        val gatt = findGatt(serial)
        if (gatt != null && gatt.dataptr != 0L) {
            val opId = sibionicsCustomToggleSeq.getAndIncrement()
            val currentSettings = try { Natives.getCustomCalibrationSettings(gatt.dataptr) } catch (_: Throwable) { -1L }
            var currentEnabled = false
            var currentAutoReset = false
            var currentIndex = 0
            if (currentSettings >= 0L) {
                currentEnabled = (currentSettings and 1L) != 0L
                currentAutoReset = (currentSettings and 2L) != 0L
                currentIndex = ((currentSettings shr 8) and 0xFF).toInt()
                if (currentEnabled == enabled && currentAutoReset == autoReset && currentIndex == index) {
                    android.util.Log.d("SensorVM", "updateCustomCalibration[$opId]: unchanged ($serial), skipping native write")
                    refreshSensors()
                    return
                }
            }
            val offToOn = !currentEnabled && enabled
            Natives.setCustomCalibrationSettings(gatt.dataptr, enabled, index, autoReset)
            android.util.Log.i(
                "SensorVM",
                "updateCustomCalibration[$opId]: serial=$serial from(enabled=$currentEnabled,index=$currentIndex,autoReset=$currentAutoReset) " +
                    "to(enabled=$enabled,index=$index,autoReset=$autoReset) offToOn=$offToOn"
            )
            UiRefreshBus.requestStatusRefresh()
            refreshSensors()
        }
    }

    /**
     * Disable custom calibration and restore the last native snapshot when available.
     * Falls back to native rebind only; never falls back to destructive native replay.
     */
    fun disableCustomCalAndReplay(serial: String) {
        val gatt = findGatt(serial)
        if (gatt != null && gatt.dataptr != 0L) {
            val opId = sibionicsDisableSeq.getAndIncrement()
            val wasCustomEnabled = try {
                (Natives.getCustomCalibrationSettings(gatt.dataptr) and 1L) != 0L
            } catch (_: Throwable) {
                // Keep old behavior if settings read fails.
                true
            }
            val vmBefore = try { Natives.getViewMode(gatt.dataptr) } catch (_: Throwable) { -1 }
            if (wasCustomEnabled) {
                Natives.setCustomCalibrationSettings(gatt.dataptr, false, 0, false)
                val restoreOk = try { Natives.siRestoreOriginalPolls(gatt.dataptr) } catch (_: Throwable) { false }
                val vm = if (vmBefore in 0..3) vmBefore else 0
                val rebindOk = if (!restoreOk) {
                    try { Natives.siRebindNativeContext(gatt.dataptr, vm) } catch (_: Throwable) { false }
                } else {
                    false
                }
                val vmAfter = try { Natives.getViewMode(gatt.dataptr) } catch (_: Throwable) { -1 }
                android.util.Log.i(
                    "SensorVM",
                    "disableCustomCal[$opId]: serial=$serial wasCustomEnabled=1 restoreOk=$restoreOk rebindOk=$rebindOk viewMode=$vmBefore->$vmAfter"
                )
            } else {
                android.util.Log.i("SensorVM", "disableCustomCal[$opId]: serial=$serial wasCustomEnabled=0 fallbackPath=none")
            }
            try { tk.glucodata.data.HistorySync.forceFullSyncForSensor(serial) } catch (_: Throwable) {}
            UiRefreshBus.requestStatusRefresh()
            refreshSensors()
        }
    }

    // Edit 39d: AiDex-safe reconnect. For AiDex, restart vendor stack instead of
    // calling native resetbluetooth (SIGSEGV risk). For legacy sensors, use proven sequence.
    fun reconnectSensor(serial: String, wipeData: Boolean = false) {
        if (tk.glucodata.CloneSensorRegistry.isCloneSensor(serial)) {
            android.util.Log.w("SensorVM", "Ignoring local reconnect for Clone sensor $serial")
            return
        }
        val gatt = findGatt(serial)
        if (gatt != null) {
            viewModelScope.launch {
                if (gatt is ManagedBluetoothSensorDriver) {
                    if (wipeData) {
                        android.util.Log.w("SensorVM", "Managed reconnect requested with wipeData=true; using non-destructive reconnect")
                    }
                    gatt.softReconnect()
                } else if (gatt is tk.glucodata.drivers.aidex.AiDexDriver) {
                    // AiDex reconnect must be non-destructive: keep pairing keys/local sensor state.
                    // Using forgetVendor() here wipes pairing + removes from prefs, which can leave
                    // the sensor dead until a full app reset/re-add.
                    if (wipeData) {
                        android.util.Log.w("SensorVM", "AiDex reconnect requested with wipeData=true; running safe reconnect without destructive wipe")
                    }
                    if (gatt.dataptr != 0L) {
                        try { Natives.unfinishSensor(gatt.dataptr) } catch (t: Throwable) {
                            android.util.Log.e("SensorVM", "reconnectSensor AiDex unfinishSensor: ${t.message}")
                        }
                    }
                    try { gatt.softDisconnect() } catch (t: Throwable) {
                        android.util.Log.e("SensorVM", "reconnectSensor AiDex softDisconnect: ${t.message}")
                    }
                    kotlinx.coroutines.delay(250)
                    gatt.manualReconnectNow()
                } else {
                    if (wipeData && gatt.dataptr != 0L) {
                        wipeSibionicsDataIfNeeded(gatt, "reconnect/wipe")
                    }
                    gatt.setPause(true)
                    gatt.disconnect()
                    kotlinx.coroutines.delay(500)
                    if (gatt.dataptr != 0L) {
                        try { Natives.resetbluetooth(gatt.dataptr) } catch (_: Throwable) {}
                    }
                    gatt.setPause(false)
                    gatt.connectDevice(200)
                }
                refreshSensors()
            }
        }
    }

    /**
     * Drops the sensor's stored Bluetooth address and rescans without touching its data, so a
     * sensor stuck on a stale/wrong address can be re-discovered instead of deleted and re-added.
     */
    fun rePairSensor(serial: String) {
        if (tk.glucodata.CloneSensorRegistry.isCloneSensor(serial)) {
            android.util.Log.w("SensorVM", "Ignoring local re-pair for Clone sensor $serial")
            return
        }
        val gatt = findGatt(serial) ?: return
        val managed = gatt as? ManagedBluetoothSensorDriver
        if (managed == null) {
            reconnectSensor(serial)
            return
        }
        viewModelScope.launch {
            managed.rePairBinding()
            refreshSensors()
        }
    }

    /** Moves a Dexcom sensor to another authentication slot; it pairs again on the next connection. */
    fun setDexcomBluetoothSlot(serial: String, slot: Int) {
        if (tk.glucodata.CloneSensorRegistry.isCloneSensor(serial)) return
        val gatt = findGatt(serial) as? tk.glucodata.DexGattCallback ?: return
        if (gatt.authSlot == slot) return
        val wasPaused = SensorBluetooth.isSensorPaused(gatt)
        // Runs to the end here rather than in viewModelScope: leaving the screen mid-way
        // would cancel it with the sensor still paused. changeAuthSlot closes the old
        // session itself, so there is no disconnect to wait for.
        gatt.setPause(true)
        gatt.changeAuthSlot(slot)
        if (gatt.dataptr != 0L) {
            try { Natives.resetbluetooth(gatt.dataptr) } catch (_: Throwable) {}
        }
        // A sensor the user paused stays paused; it pairs on the new slot when resumed.
        if (!wasPaused) {
            gatt.setPause(false)
            gatt.connectDevice(200)
        }
        refreshSensors()
    }

    /**
     * Stops deferring to the Clone sender and connects to the sensor from this
     * phone. A transmitter that serves one phone at a time is only reached once
     * the sender lets go of it, the way a follower picked it up before Clone.
     */
    fun takeOverCloneSensor(serial: String) {
        if (!tk.glucodata.CloneSensorRegistry.takeOver(serial)) return
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // A mirrored record normally keeps its (paused) callback; rebuild the
            // roster in case it was never given one.
            if (findGatt(serial) == null) SensorBluetooth.updateDevices()
            reconnectSensor(serial)
        }
    }

    /** Undoes [takeOverCloneSensor]: Clone delivers the readings again and this phone lets go. */
    fun handBackCloneSensor(serial: String) {
        if (!tk.glucodata.CloneSensorRegistry.handBack(serial)) return
        disconnectSensor(serial)
    }

    fun returnSensorToPhone(serial: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            if (!tk.glucodata.WatchInterop.returnSensorToPhone(serial)) {
                android.util.Log.e("SensorVM", "Unable to return $serial from watch to phone")
            }
            UiRefreshBus.requestStatusRefresh()
            refreshSensors()
        }
    }

    fun wipeSensorData(serial: String) {
        val gatt = findGatt(serial)
        if (gatt != null && gatt.dataptr != 0L) {
            try {
                wipeSibionicsDataIfNeeded(gatt, "wipeData")
            } catch (t: Throwable) {
                android.util.Log.e("SensorVM", "wipeSensorData: ${t.message}")
            }
            // Edit 84: Only delete the sensor directory for AiDex sensors.
            // Legacy/Sibionics sensors don't use a per-sensor directory — their data
            // lives in the mmap'd native file, which siWipeDataOnly already handles.
            if (gatt is tk.glucodata.drivers.aidex.AiDexDriver) {
                forceDeleteSensorDirectory(serial)
            }
            refreshSensors()
        }
    }

    // Edit 39d: AiDex-safe disconnect. For AiDex, soft-stop the vendor stack and disconnect GATT
    // WITHOUT calling forgetVendor() (which destroys bond + keys, making reconnect impossible).
    // Preserve bond + keys so the Play button can reconnect later.
    // Edit 84: Legacy sensors restored to dev-latest behavior — non-destructive disconnect
    // (setPause + disconnect + resetbluetooth). Does NOT call finishSensor/sensorEnded, so
    // the sensor stays in the list and can be reconnected with reconnectSensor().
    // The old Edit 54c code called finishSensor+sensorEnded which permanently terminated
    // the sensor — this was the "pause button disconnected Sibionics" bug.
    fun disconnectSensor(serial: String) {
        android.util.Log.d("SensorViewModel", "disconnectSensor called for: $serial")
        val gatt = findGatt(serial)
        if (gatt != null) {
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                if (gatt is ManagedBluetoothSensorDriver) {
                    gatt.softDisconnect()
                } else if (gatt is tk.glucodata.drivers.aidex.AiDexDriver) {
                    // AiDex disconnect must stay non-destructive so Play can reconnect.
                    android.util.Log.d("SensorViewModel", "AiDex disconnect: soft-stopping vendor + GATT (non-destructive)")
                    try { gatt.softDisconnect() } catch (t: Throwable) {
                        android.util.Log.e("SensorVM", "disconnectSensor AiDex softDisconnect: ${t.message}")
                    }
                } else {
                    // Edit 84: Legacy sensors — non-destructive disconnect (dev-latest behavior).
                    // Does NOT call finishSensor/sensorEnded — sensor stays in the list.
                    // Use reconnectSensor() to bring it back.
                    android.util.Log.d("SensorViewModel", "Legacy disconnect: setPause + disconnect + resetbluetooth (non-destructive)")
                    gatt.setPause(true)
                    gatt.disconnect()
                    kotlinx.coroutines.delay(500)
                    if (gatt.dataptr != 0L) {
                        try { Natives.resetbluetooth(gatt.dataptr) } catch (_: Throwable) {}
                    }
                    // DON'T call finishSensor/sensorEnded — just refresh to show disconnected state
                }
                refreshSensors()
            }
        } else {
            android.util.Log.d("SensorViewModel", "Gatt not found for serial: $serial")
        }
    }

    fun sendAiDexMaintenanceCommand(serial: String, opCode: Int) {
        val gatt = findGatt(serial)
        if (gatt is tk.glucodata.drivers.aidex.AiDexDriver) {
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val success = gatt.sendMaintenanceCommand(opCode)
                if (success) {
                    refreshSensors()
                }
            }
        }
    }

    /**
     * Multi-strategy AiDex sensor reset: vendor native lib -> FF32 direct write -> BLE bond removal.
     * Must run on IO dispatcher (uses Thread.sleep internally).
     */
    fun resetAiDexSensor(serial: String, enableBiasCompensation: Boolean = false) {
        val gatt = findGatt(serial)
        if (gatt is tk.glucodata.drivers.aidex.AiDexDriver) {
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                // Edit 59d: Enable/disable bias compensation before reset
                if (enableBiasCompensation) {
                    gatt.enableResetCompensation()
                } else {
                    gatt.disableResetCompensation()
                }
                val success = gatt.resetSensor()
                android.util.Log.i("SensorVM", "AiDex resetSensor result: $success, biasCompensation=$enableBiasCompensation")
                refreshSensors()
            }
        }
    }

    /**
     * Disable AiDex initialization bias compensation for a sensor.
     */
    fun disableAiDexBiasCompensation(serial: String) {
        val gatt = findGatt(serial)
        if (gatt is tk.glucodata.drivers.aidex.AiDexDriver) {
            gatt.disableResetCompensation()
            viewModelScope.launch { refreshSensors() }
        }
    }

    /**
     * Edit 77: Manually enable AiDex initialization bias compensation for a sensor.
     * Use case: app was reinstalled while sensor was already in its post-reset compensation
     * window, so the persisted compensation state was lost. This lets the user re-enable it.
     */
    fun enableAiDexBiasCompensation(serial: String) {
        val gatt = findGatt(serial)
        if (gatt is tk.glucodata.drivers.aidex.AiDexDriver) {
            gatt.enableResetCompensation()
            viewModelScope.launch { refreshSensors() }
        }
    }

    /**
     * Multi-strategy AiDex start new sensor: vendor native lib -> FF32 direct write -> full reset fallback.
     * Must run on IO dispatcher (uses Thread.sleep internally).
     */
    fun startNewAiDexSensor(serial: String) {
        val gatt = findGatt(serial)
        if (gatt is tk.glucodata.drivers.aidex.AiDexDriver) {
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val success = gatt.startNewSensor()
                android.util.Log.i("SensorVM", "AiDex startNewSensor result: $success")
                refreshSensors()
            }
        }
    }

    /**
     * Send a manual calibration (finger-stick blood glucose) to the AiDex sensor.
     * @param glucoseMgDl glucose in mg/dL (integer)
     */
    fun calibrateAiDexSensor(serial: String, glucoseMgDl: Int) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val success = sendVendorFingerstickCalibration(serial, glucoseMgDl)
            android.util.Log.i("SensorVM", "AiDex vendor calibrate result: $success")
            refreshSensors()
        }
    }

    fun calibrateManagedSensor(serial: String, glucoseMgDl: Int) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val success = sendVendorFingerstickCalibration(serial, glucoseMgDl)
            android.util.Log.i("SensorVM", "Managed vendor calibrate($serial) result: $success")
            refreshSensors()
        }
    }

    private suspend fun sendVendorFingerstickCalibration(serial: String, glucoseMgDl: Int): Boolean {
        val info = _sensors.value.find { it.serial == serial }
        val gatt = findGatt(serial)
        val localConnected = gatt != null && ManagedCalibration.isLocalVendorConnected(gatt)
        if (gatt is ManagedSensorMaintenanceDriver && localConnected) {
            return gatt.calibrateSensor(glucoseMgDl)
        }
        val supportsManualCalibration = info?.supportsManualCalibration == true ||
            (gatt as? ManagedBluetoothSensorDriver)?.supportsManualCalibration() == true
        if (!localConnected &&
            VendorCalibrationRelay.canRelayToPeer(
                supportsManualCalibration = supportsManualCalibration,
                localVendorConnected = false,
                handoffUiState = SensorOwnershipRuntime.handoffUiState(serial),
                wearTransportAvailable = MessageSender.isWearTransportAvailable(),
                hasMessageSender = MessageSender.getMessageSender() != null,
            )
        ) {
            return VendorCalibrationRelay.relayToPeer(glucoseMgDl)
        }
        return false
    }

    fun fetchMqBootstrap(serial: String, qrCode: String?) {
        val context = Applic.app ?: return
        val gatt = findGatt(serial)
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            if (gatt is MQDriver) {
                val success = gatt.refreshVendorBootstrap(
                    context = context,
                    qrCode = qrCode,
                )
                android.util.Log.i("SensorVM", "MQ refreshVendorBootstrap($serial) result: $success")
                refreshSensors()
                return@launch
            }
            val record = MQRegistry.findRecord(context, serial) ?: return@launch
            val normalizedQr = qrCode?.trim().orEmpty().takeIf { it.isNotEmpty() }
                ?: MQRegistry.loadQrContent(context, record.sensorId)
            if (normalizedQr != null) {
                MQRegistry.saveQrContent(context, record.sensorId, normalizedQr)
            }
            val accountState = MQRegistry.loadAccountState(context)
            val result = MQBootstrapClient.fetchBestEffort(
                context = context,
                bleId = tk.glucodata.drivers.mq.MQVendorIdentity.bleId(record.displayName),
                qrCode = normalizedQr,
                authToken = accountState.authToken,
                credentials = accountState.credentials,
                allowContinueWearRestore = !MQRegistry.loadLocalResetPending(context, record.sensorId),
            )
            result.refreshedToken?.let { MQRegistry.saveAuthToken(context, it) }
            result.config?.let { MQRegistry.applyBootstrapConfig(context, record.sensorId, it) }
            tk.glucodata.drivers.mq.MQBootstrapHistory.import(record.sensorId, result.history)
            android.util.Log.i("SensorVM", "MQ refreshVendorBootstrap($serial) fallback result: ${result.config != null}")
            refreshSensors()
        }
    }

    /**
     * Unpair from the AiDex sensor: delete bond on sensor side, clear saved keys.
     */
    fun unpairAiDexSensor(serial: String) {
        val gatt = findGatt(serial)
        if (gatt is tk.glucodata.drivers.aidex.AiDexDriver) {
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val success = gatt.unpairSensor()
                android.util.Log.i("SensorVM", "AiDex unpairSensor result: $success")
                refreshSensors()
            }
        }
    }

    /**
     * AiDex "Disconnect" action.
     *
     * When [breakPairing] is true, first send the protocol unpair (deleteBond) to the
     * sensor — the same thing the "Unpair" button does — so the sensor is freed to pair
     * with another device, and only then do the normal local teardown + remove the
     * entry. When false, keep the sensor's pairing/keys (old disconnect behaviour).
     *
     * unpairSensor() only QUEUES the deleteBond (0xF2) write and returns immediately;
     * the sensor confirms it asynchronously and the driver then drops into broadcast-only
     * mode. We must wait for that BEFORE terminating — otherwise terminateSensor()'s
     * close() tears the GATT link down before deleteBond is delivered and the sensor
     * stays paired (the exact bug the "Unpair" button, which never terminates, avoids).
     */
    fun disconnectAiDexSensor(serial: String, breakPairing: Boolean) {
        val gatt = findGatt(serial)
        if (!breakPairing || gatt !is tk.glucodata.drivers.aidex.AiDexDriver) {
            terminateSensor(serial)
            return
        }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // Removal follows this unpair. The ACK would otherwise start a broadcast scan that
            // terminateSensor stops at once, and that start/stop leaves setup scans empty until
            // the process is restarted.
            gatt.suppressPostUnpairBroadcastScan()
            var removed = false
            try {
                val started = runCatching { gatt.unpairSensor() }.getOrElse {
                    android.util.Log.e("SensorVM", "disconnectAiDexSensor unpairSensor failed: ${it.message}")
                    false
                }
                // Wait (bounded) for the deleteBond to actually be delivered and the driver to
                // enter broadcast-only, so we don't kill the link mid-unpair.
                if (started) {
                    val deadlineMs = System.currentTimeMillis() + 8_000L
                    while (System.currentTimeMillis() < deadlineMs && !gatt.broadcastOnlyConnection) {
                        kotlinx.coroutines.delay(300L)
                    }
                    android.util.Log.i(
                        "SensorVM",
                        "AiDex disconnect (breakPairing): unpair settled=${gatt.broadcastOnlyConnection}"
                    )
                }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    terminateSensor(serial)
                }
                removed = true
            } finally {
                // Popping the sensors screen cancels this wait. The flag would otherwise keep
                // this manager from ever broadcast-scanning.
                if (!removed) gatt.releasePostUnpairBroadcastScanSuppression()
            }
        }
    }

    /**
     * Ottai Disconnect. Plain removal keeps the credentials and the account binding; only the
     * explicit [forgetAndUnbind] choice deletes the keys and releases the binding. A failed or
     * impossible unbind (signed out, offline) leaves the binding in place, and Ottai setup lists
     * it at the top with its own Unbind action.
     */
    fun disconnectOttaiSensor(serial: String, wipeData: Boolean, forgetAndUnbind: Boolean): Boolean {
        if (!forgetAndUnbind) return terminateSensor(serial, wipeData)
        // Resolve while the managed record still exists; removal turns it into a draft.
        val canonical = tk.glucodata.drivers.ottai.OttaiManagedSensorIdentityAdapter
            .resolveCanonicalSensorId(serial)
            ?: tk.glucodata.drivers.ottai.OttaiConstants.canonicalSensorId(serial)
        if (!terminateSensor(serial, wipeData)) return false
        val app = tk.glucodata.Applic.app ?: return true
        // Delete now, not after the unbind: that request can take up to 30 s, and the sensor sits
        // in Saved credentials meanwhile. Reconnecting it there makes it managed again, and
        // forgetCredentials refuses a managed sensor, so the keys would silently survive.
        // The unbind needs only the id and the account session, not the keys.
        tk.glucodata.drivers.ottai.OttaiRegistry.forgetCredentials(app, canonical)
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val released = tk.glucodata.drivers.ottai.OttaiConstants.looksLikeMac(canonical) &&
                tk.glucodata.drivers.ottai.OttaiRegistry.loadAccessToken(app).isNotBlank() &&
                runCatching {
                    tk.glucodata.drivers.ottai.OttaiCloudClient.unbindWithResult(app, canonical).released
                }.onFailure {
                    android.util.Log.w("SensorVM", "Ottai unbind $canonical failed: ${it.message}")
                }.getOrDefault(false)
            android.util.Log.i("SensorVM", "Ottai forget+unbind $canonical released=$released")
            if (!released) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        app,
                        app.getString(tk.glucodata.R.string.ottai_disconnect_unbind_failed),
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
        return true
    }

    /**
     * Force-forget the stored AiDex PAIR credential (manual Delete). For a key invalidated by
     * an unpair elsewhere, which can no longer build a session to unpair itself. Next connect
     * pairs fresh.
     */
    fun forgetAiDexPairKey(serial: String) {
        val gatt = findGatt(serial)
        if (gatt is tk.glucodata.drivers.aidex.AiDexDriver) {
            gatt.forgetSavedPairKey()
        } else {
            tk.glucodata.drivers.aidex.native.protocol.AiDexPairKeyVault
                .clearStoredKey(tk.glucodata.Applic.app, serial)
        }
        refreshSensors()
    }

    /**
     * Re-pair with the AiDex sensor: clear keys and restart vendor stack for fresh pairing.
     */
    fun rePairAiDexSensor(serial: String) {
        val gatt = findGatt(serial)
        if (gatt is tk.glucodata.drivers.aidex.AiDexDriver) {
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                gatt.rePairSensor()
                android.util.Log.i("SensorVM", "AiDex rePairSensor initiated")
                refreshSensors()
            }
        }
    }
}
