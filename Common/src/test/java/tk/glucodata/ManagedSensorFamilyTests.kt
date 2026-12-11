package tk.glucodata

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.drivers.ManagedSensorUiFamily

/**
 * Native tells Ottai, Anytime, MQ and iCan apart from Libre 2 only if the driver
 * that holds the sensor says so, and the code it says it with is on disk and
 * travels to other phones. These pin that contract on both sides.
 */
class ManagedSensorFamilyTests {
    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "Common/src/main/cpp/g.cpp").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("repo root not found")
    }

    private fun source(relative: String): String = File(repoRoot(), relative).readText()

    @Test
    fun familyCodesAreStableAndFitTheFourBitsNativeStores() {
        // On disk, and shipped to other phones: reordering the enum must not relabel a sensor.
        assertEquals(0, ManagedSensorUiFamily.GENERIC.nativeCode)
        assertEquals(1, ManagedSensorUiFamily.MQ.nativeCode)
        assertEquals(2, ManagedSensorUiFamily.AIDEX.nativeCode)
        assertEquals(3, ManagedSensorUiFamily.ICAN.nativeCode)
        assertEquals(4, ManagedSensorUiFamily.ANYTIME.nativeCode)
        assertEquals(5, ManagedSensorUiFamily.OTTAI.nativeCode)
        assertEquals(6, ManagedSensorUiFamily.SIBIONICS.nativeCode)
        assertEquals(7, ManagedSensorUiFamily.NIGHTSCOUT.nativeCode)
        // Code 8 is the first that needs the formerly reserved fourth bit.
        assertEquals(8, ManagedSensorUiFamily.MEDTRUM.nativeCode)
        assertEquals(9, ManagedSensorUiFamily.LIBRE3.nativeCode)
        assertEquals(10, ManagedSensorUiFamily.GS1PRO.nativeCode)
        assertTrue(ManagedSensorUiFamily.entries.all { it.nativeCode in 0..15 })
        assertEquals(ManagedSensorUiFamily.entries.size, ManagedSensorUiFamily.entries.map { it.nativeCode }.toSet().size)
        for (family in ManagedSensorUiFamily.entries) {
            assertEquals(family, ManagedSensorUiFamily.fromNativeCode(family.nativeCode))
        }
        assertEquals(ManagedSensorUiFamily.GENERIC, ManagedSensorUiFamily.fromNativeCode(99))
    }

    @Test
    fun theInfoBlockHoldsFourBitsAndNativeRefusesAnythingWider() {
        val info = source("Common/src/main/cpp/SensorGlucoseData.hpp")
        // The three low bits live in the packed word; the fourth is the bit beside them that
        // used to be reserved, so every existing info.dat reads 0 there and codes 0-7 are
        // unchanged.
        assertTrue(info.contains("uint16_t managedFamily : 3;"))
        assertTrue(info.contains("uint8_t managedFamilyHigh : 1;"))
        assertTrue(info.contains("maxManagedFamilyCode = 15"))
        val jni = source("Common/src/main/cpp/g.cpp")
        assertTrue(jni.contains("fromjava(setSensorManagedFamily)"))
        assertTrue(jni.contains("SensorGlucoseData::Info::maxManagedFamilyCode"))
        assertTrue(jni.contains("fromjava(getSensorManagedFamily)"))
    }

    @Test
    fun everyManagedDriverStampsItsFamilyOnTheShellItWrites() {
        val drivers = mapOf(
            "Common/src/main/java/tk/glucodata/drivers/mq/MQBleManager.kt" to "MQ",
            "Common/src/main/java/tk/glucodata/drivers/anytime/AnytimeBleManager.kt" to "ANYTIME",
            "Common/src/main/java/tk/glucodata/drivers/ottai/OttaiBleManager.kt" to "OTTAI",
            "Common/src/main/java/tk/glucodata/drivers/icanhealth/ICanHealthBleManager.kt" to "ICAN",
            "Common/src/main/java/tk/glucodata/drivers/sibionics/SibionicsBleManager.kt" to "SIBIONICS",
        )
        for ((path, family) in drivers) {
            val text = source(path)
            assertTrue(
                "$path must stamp ManagedSensorUiFamily.$family on its native shell",
                text.contains("Natives.setSensorManagedFamily(") &&
                    text.contains("ManagedSensorUiFamily.$family.nativeCode"),
            )
        }
    }

    @Test
    fun gs1ProStampsItsOwnFamilyAndTheNativeUploaderSkipsIt() {
        // GS1 Pro readings are unvalidated: they may show on-device (native
        // mirror + Room history) but must never reach Nightscout. The shell
        // carries the GS1PRO family code and every native upload sweep
        // (sensor-start treatments, both glucose uploaders) skips family 10.
        val manager = source(
            "Common/src/main/java/tk/glucodata/drivers/sibionics/SibionicsGs1ProBleManager.kt",
        )
        assertTrue(
            "GS1 Pro manager must stamp the GS1PRO family on its native shell",
            manager.contains("Natives.setSensorManagedFamily(") &&
                manager.contains("ManagedSensorUiFamily.GS1PRO.nativeCode"),
        )
        assertTrue(
            "GS1 Pro manager must not stamp the plain SIBIONICS family",
            !manager.contains("ManagedSensorUiFamily.SIBIONICS.nativeCode"),
        )
        val uploader = source("Common/src/main/cpp/net/watchserver/uploader.cpp")
        assertTrue(
            "native uploader must exclude the GS1PRO family (10) from Nightscout",
            uploader.contains("info->managedFamilyCode()==10u"),
        )
        assertTrue(
            "all Nightscout sweeps must go through the exclusion check",
            uploader.split("isNightscoutExcludedSensor(sens)").size - 1 >= 3,
        )
    }

    @Test
    fun theReceiverAsksTheFamilyBeforeItAsksTheLibreLadder() {
        val vm = source("Common/src/mobile/java/tk/glucodata/ui/viewmodel/SensorViewModel.kt")
            .replace(Regex("\\s+"), " ")
        val family = vm.indexOf("Natives.getSensorManagedFamily(gatt.dataptr)")
        val ladder = vm.indexOf("SensorVendor.fromNativeKind(nativeSensorKind)")
        assertTrue("the view model must read the family", family >= 0)
        assertTrue("and consult it before the elimination ladder", family < ladder)
        assertTrue(vm.contains("nativeFamily != ManagedSensorUiFamily.GENERIC -> SensorVendor.fromManagedFamily(nativeFamily)"))
    }
}
