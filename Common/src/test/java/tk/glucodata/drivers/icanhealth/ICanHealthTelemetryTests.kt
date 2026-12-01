package tk.glucodata.drivers.icanhealth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ICanHealthTelemetryTests {

    private fun sensorInfo(marker: Int): ByteArray =
        byteArrayOf(0x1C, 0xF6.toByte(), 0x01, (marker and 0xFF).toByte(), ((marker ushr 8) and 0xFF).toByte())

    @Test
    fun `0xFFFF sensor-info marker means factory calibration is not installed`() {
        assertFalse(ICanHealthParser.isFactoryCalibrationInstalled(
            ICanHealthParser.parseSensorInfoMarker(sensorInfo(0xFFFF))
        )!!)
    }

    @Test
    fun `concrete sensor-info marker means factory calibration is installed`() {
        assertTrue(ICanHealthParser.isFactoryCalibrationInstalled(
            ICanHealthParser.parseSensorInfoMarker(sensorInfo(0x024E))
        )!!)
    }

    @Test
    fun `absent marker leaves calibration state unknown`() {
        assertNull(ICanHealthParser.isFactoryCalibrationInstalled(null))
    }

    @Test
    fun `battery level characteristic parses percent`() {
        assertEquals(73, ICanHealthParser.parseBatteryLevel(byteArrayOf(73)))
    }

    @Test
    fun `battery level rejects empty and out of range values`() {
        assertNull(ICanHealthParser.parseBatteryLevel(byteArrayOf()))
        assertNull(ICanHealthParser.parseBatteryLevel(byteArrayOf(0xFF.toByte())))
    }
}
