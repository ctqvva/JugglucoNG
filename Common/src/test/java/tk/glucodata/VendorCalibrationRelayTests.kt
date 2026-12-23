package tk.glucodata

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VendorCalibrationRelayTests {
    @Test
    fun canRelayWhenWatchStreamsAndPhoneIsNotConnected() {
        assertTrue(
            VendorCalibrationRelay.canRelayToPeer(
                supportsManualCalibration = true,
                localVendorConnected = false,
                handoffUiState = SensorHandoffUiState.STREAMING_FROM_WATCH,
                wearTransportAvailable = true,
                hasMessageSender = true,
            ),
        )
    }

    @Test
    fun noRelayWhenLocalVendorLinkUp() {
        assertFalse(
            VendorCalibrationRelay.canRelayToPeer(
                supportsManualCalibration = true,
                localVendorConnected = true,
                handoffUiState = SensorHandoffUiState.STREAMING_FROM_WATCH,
                wearTransportAvailable = true,
                hasMessageSender = true,
            ),
        )
    }

    @Test
    fun noRelayWhileHandingOffOnly() {
        assertFalse(
            VendorCalibrationRelay.canRelayToPeer(
                supportsManualCalibration = true,
                localVendorConnected = false,
                handoffUiState = SensorHandoffUiState.HANDING_TO_WATCH,
                wearTransportAvailable = true,
                hasMessageSender = true,
            ),
        )
    }

    @Test
    fun noRelayWithoutManualCalibrationSupport() {
        assertFalse(
            VendorCalibrationRelay.canRelayToPeer(
                supportsManualCalibration = false,
                localVendorConnected = false,
                handoffUiState = SensorHandoffUiState.STREAMING_FROM_WATCH,
                wearTransportAvailable = true,
                hasMessageSender = true,
            ),
        )
    }

    @Test
    fun noRelayWithoutWearTransportOrSender() {
        assertFalse(
            VendorCalibrationRelay.canRelayToPeer(
                supportsManualCalibration = true,
                localVendorConnected = false,
                handoffUiState = SensorHandoffUiState.STREAMING_FROM_WATCH,
                wearTransportAvailable = false,
                hasMessageSender = true,
            ),
        )
        assertFalse(
            VendorCalibrationRelay.canRelayToPeer(
                supportsManualCalibration = true,
                localVendorConnected = false,
                handoffUiState = SensorHandoffUiState.STREAMING_FROM_WATCH,
                wearTransportAvailable = true,
                hasMessageSender = false,
            ),
        )
    }

    @Test
    fun canApplyViaLocalOrRelay() {
        assertTrue(
            VendorCalibrationRelay.canApplyVendorCalibration(
                supportsManualCalibration = true,
                localVendorConnected = true,
                handoffUiState = SensorHandoffUiState.NONE,
                wearTransportAvailable = false,
                hasMessageSender = false,
            ),
        )
        assertTrue(
            VendorCalibrationRelay.canApplyVendorCalibration(
                supportsManualCalibration = true,
                localVendorConnected = false,
                handoffUiState = SensorHandoffUiState.STREAMING_FROM_WATCH,
                wearTransportAvailable = true,
                hasMessageSender = true,
            ),
        )
        assertFalse(
            VendorCalibrationRelay.canApplyVendorCalibration(
                supportsManualCalibration = true,
                localVendorConnected = false,
                handoffUiState = SensorHandoffUiState.STREAMING_FROM_WATCH,
                wearTransportAvailable = false,
                hasMessageSender = false,
            ),
        )
        assertFalse(
            VendorCalibrationRelay.canApplyVendorCalibration(
                supportsManualCalibration = true,
                localVendorConnected = false,
                handoffUiState = SensorHandoffUiState.HANDING_TO_WATCH,
                wearTransportAvailable = true,
                hasMessageSender = true,
            ),
        )
    }
}