package tk.glucodata

import java.nio.ByteBuffer

/**
 * Vendor fingerstick calibration must run on the device that holds the sensor GATT
 * link. The phone stays the control surface in companion mode; when the watch
 * owns BLE, calibration is relayed over [WearMessagePath.CALIBRATE].
 */
object VendorCalibrationRelay {
    fun canRelayToPeer(
        supportsManualCalibration: Boolean,
        localVendorConnected: Boolean,
        handoffUiState: SensorHandoffUiState,
        wearTransportAvailable: Boolean,
        hasMessageSender: Boolean,
    ): Boolean {
        if (localVendorConnected || !supportsManualCalibration) return false
        if (handoffUiState != SensorHandoffUiState.STREAMING_FROM_WATCH) return false
        return wearTransportAvailable && hasMessageSender
    }

    fun canApplyVendorCalibration(
        supportsManualCalibration: Boolean,
        localVendorConnected: Boolean,
        handoffUiState: SensorHandoffUiState,
        wearTransportAvailable: Boolean,
        hasMessageSender: Boolean,
    ): Boolean =
        localVendorConnected ||
            canRelayToPeer(
                supportsManualCalibration,
                localVendorConnected,
                handoffUiState,
                wearTransportAvailable,
                hasMessageSender,
            )

    /** Phone → watch (or watch → phone): relay mg/dL to the peer's local driver. */
    @JvmStatic
    fun relayToPeer(glucoseMgDl: Int): Boolean {
        if (!MessageSender.outgoingAllowed()) return false
        if (MessageSender.getMessageSender() == null) return false
        val data = ByteBuffer.allocate(4).putInt(glucoseMgDl).array()
        return MessageSender.sendSyncMessageAwait(
            WearMessagePath.CALIBRATE,
            data,
            timeoutSeconds = 10L,
        )
    }
}