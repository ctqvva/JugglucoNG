package tk.glucodata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.drivers.ManagedSensorIdentityRegistry
import tk.glucodata.drivers.ManagedSensorUiFamily
import java.io.File

class FutanWiringTests {

    @Test
    fun familyCodeIsTenAndRoundTrips() {
        assertEquals(10, ManagedSensorUiFamily.FUTAN.nativeCode)
        assertEquals(ManagedSensorUiFamily.FUTAN, ManagedSensorUiFamily.fromNativeCode(10))
    }

    @Test
    fun kindAndSourceMappings() {
        assertEquals(
            SensorSourceResolver.SENSOR_KIND_FUTAN,
            SensorSourceResolver.kindForManagedFamily(ManagedSensorUiFamily.FUTAN),
        )
        assertEquals(
            "Futan",
            SensorSourceResolver.xdripSourceInfoForKind(SensorSourceResolver.SENSOR_KIND_FUTAN, false),
        )
    }

    @Test
    fun vendorAndTypeNameMappings() {
        assertEquals(SensorVendor.FUTAN, SensorVendor.fromManagedFamily(ManagedSensorUiFamily.FUTAN))
        assertEquals(SensorTypeName.FUTAN_CGM, SensorTypeName.fromManagedFamily(ManagedSensorUiFamily.FUTAN))
    }

    @Test
    fun identityRegistryIncludesFutanAdapter() {
        assertTrue(ManagedSensorIdentityRegistry.all.any { it.uiFamily == ManagedSensorUiFamily.FUTAN })
    }

    @Test
    fun noSecretLoggingInFutanPackage() {
        val root = File("src/main/java/tk/glucodata/drivers/futan")
        check(root.isDirectory) { "futan package not found at ${root.absolutePath}" }
        val offenders = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { file ->
            file.readLines().asSequence().mapIndexed { index, line -> index + 1 to line }
                .filter { (_, line) ->
                    line.contains("Log.") && listOf("sn", "SN", "key", "serial").any { line.contains(it, ignoreCase = true) }
                }
                .map { (line, text) -> "${file.name}:$line $text" }
        }.toList()
        assertTrue("secret logging found: $offenders", offenders.isEmpty())
    }
}
