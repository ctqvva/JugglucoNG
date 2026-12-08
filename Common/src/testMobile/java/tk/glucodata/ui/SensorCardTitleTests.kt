package tk.glucodata.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import tk.glucodata.SensorTypeName

class SensorCardTitleTests {
    @Test
    fun libre3AndPlusShowTheirOwnSerials() {
        assertEquals("0D1234ABC", sensorCardTitle(SensorTypeName.LIBRE_3, "0D1234ABC", "FreeStyle Libre 3"))
        assertEquals("0D5678DEF", sensorCardTitle(SensorTypeName.LIBRE_3, "0D5678DEF", "FreeStyle Libre 3 Plus"))
    }

    @Test
    fun legacyLibre3NamesShowThePrintedSerial() {
        for (legacyName in listOf("XX0D1234ABC", "E07A-XX0D1234ABC")) {
            assertEquals("0D1234ABC", sensorCardTitle(SensorTypeName.LIBRE_3, legacyName, "FreeStyle Libre 3"))
        }
    }

    @Test
    fun libre2ShowsItsSerialWhenBluetoothProvidesAName() {
        val serial = "0M01234ABCD"
        assertEquals(serial, sensorCardTitle(SensorTypeName.LIBRE_2, serial, "ABBOTT$serial"))
    }

    @Test
    fun otherSensorTypesKeepTheNameWithSerialFallback() {
        assertEquals("Lingo", sensorCardTitle(SensorTypeName.LINGO, "0D1234ABC", "Lingo"))
        assertEquals("DXCMAA", sensorCardTitle(SensorTypeName.DEXCOM_G7, "22222333331", "DXCMAA"))
        assertEquals("22222333331", sensorCardTitle(SensorTypeName.DEXCOM_G7, "22222333331", " "))
    }
}
