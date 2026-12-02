package tk.glucodata.drivers.dreisam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.GlucoseReadingSource
import tk.glucodata.SensorSourceResolver
import tk.glucodata.SensorTypeName
import tk.glucodata.SensorVendor
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.sensorBadge

class DreisamWiringTests {
    @Test
    fun familyHasDedicatedNativeCodeAndKind() {
        assertEquals(11, ManagedSensorUiFamily.DREISAM.nativeCode)
        assertEquals(0x1000 or 11, SensorSourceResolver.SENSOR_KIND_DREISAM)
    }

    @Test
    fun vendorBadgeAndTypeAreMapped() {
        assertEquals(SensorVendor.DREISAM, SensorVendor.fromManagedFamily(ManagedSensorUiFamily.DREISAM))
        assertEquals(SensorTypeName.DREISAM, SensorTypeName.fromManagedFamily(ManagedSensorUiFamily.DREISAM))
        assertEquals("DREI SAM", sensorBadge(SensorVendor.DREISAM, SensorTypeName.DREISAM).inlineText)
    }

    @Test
    fun sourceIsNotSharedWithOtherFollowers() {
        assertEquals("dreisam", GlucoseReadingSource.DREISAM)
        assertTrue(GlucoseReadingSource.DREISAM != GlucoseReadingSource.NIGHTSCOUT)
    }

    @Test
    fun sensorIdIsStableAndDoesNotContainTheCode() {
        val first = DreisamRegistry.sensorIdFor("1AB001001")
        assertEquals(first, DreisamRegistry.sensorIdFor("1ab001001"))
        assertTrue(first.startsWith(DreisamConstants.SENSOR_PREFIX))
        assertEquals(DreisamConstants.SENSOR_ID_LENGTH, first.length)
        assertEquals(DreisamRegistry.sensorIdFor("1AB-001001"), DreisamRegistry.sensorIdFor("1AB001001"))
        assertTrue(!first.contains("1AB001001", ignoreCase = true))
        assertTrue(first != DreisamRegistry.sensorIdFor("1AB001002"))
    }
}
