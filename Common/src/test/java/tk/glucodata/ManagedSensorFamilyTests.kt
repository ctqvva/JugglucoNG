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
    fun gs1ProKeepsSibionicsFamilyAndBlocksExternalOutputPerSensor() {
        // GS1 Pro readings are unvalidated: they may show on-device (native
        // mirror + Room history) but must never leave the device. That is a
        // per-sensor property (noExternalOutput in the native info block),
        // independent of managed family: the shell keeps the SIBIONICS
        // family, and every native history consumer consults the flag.
        val manager = source(
            "Common/src/main/java/tk/glucodata/drivers/sibionics/SibionicsGs1ProBleManager.kt",
        )
        assertTrue(
            "GS1 Pro manager must stamp the SIBIONICS family on its native shell",
            manager.contains("Natives.setSensorManagedFamily(") &&
                manager.contains("ManagedSensorUiFamily.SIBIONICS.nativeCode"),
        )
        assertTrue(
            "GS1 Pro manager must drive the no-external-output flag from the validation gate",
            manager.contains("Natives.setSensorNoExternalOutput(name, !validationGateOpen())"),
        )
        assertTrue(
            "GS1 Pro manager must publish through the standard live path behind the gate",
            manager.contains("SuperGattCallback.processExternalCurrentReading(") &&
                manager.contains("fun validationGateOpen()"),
        )
        assertTrue(
            "GS1 Pro manager must not persist estimated activation anchors",
            !manager.contains("saveStartTimeMs") && !manager.contains("activation anchor estimated"),
        )
        val info = source("Common/src/main/cpp/SensorGlucoseData.hpp")
        assertTrue(
            "info block must carry the per-sensor noExternalOutput bit",
            info.contains("uint8_t noExternalOutput : 1;") &&
                info.contains("bool externalOutputBlocked()"),
        )
        val uploader = source("Common/src/main/cpp/net/watchserver/uploader.cpp")
        assertTrue(
            "native Nightscout uploader must skip external-output-blocked sensors",
            uploader.contains("sens->externalOutputBlocked()"),
        )
        assertTrue(
            "all Nightscout sweeps must go through the exclusion check",
            uploader.split("isNightscoutExcludedSensor(sens)").size - 1 >= 3,
        )
        val webfeed = source("Common/src/main/cpp/net/watchserver/getitems.hpp")
        assertTrue(
            "web feed sensor selection must skip external-output-blocked sensors",
            webfeed.contains("!sens->externalOutputBlocked()"),
        )
        val libreviewExport = source("Common/src/main/cpp/export/libreviewexport.cpp")
        assertTrue(
            "LibreView-format web export must skip external-output-blocked sensors",
            libreviewExport.contains("sens->externalOutputBlocked()"),
        )
        val exports = source("Common/src/main/cpp/export/exports.cpp")
        assertTrue(
            "multi-sensor exports must skip external-output-blocked sensors",
            exports.contains("hist->externalOutputBlocked()"),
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
