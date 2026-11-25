package tk.glucodata.drivers.futan

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FutanTransportTests {

    private fun sourceOf(name: String): String {
        val relative = "src/main/java/tk/glucodata/drivers/futan/$name.kt"
        val candidates = listOf(File("Common", relative), File(relative), File("../Common", relative))
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("$name.kt not found in ${candidates.map { it.path }}")
    }

    @Test
    fun publicationStaysInsideValidatedSink() {
        val forbidden = listOf("processExternalCurrentReading", "HistorySyncAccess", "mirrorToNative")
        val root = listOf(File("Common/src/main/java/tk/glucodata/drivers/futan"), File("src/main/java/tk/glucodata/drivers/futan"))
            .firstOrNull { it.isDirectory } ?: error("futan package not found")
        val offenders = root.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "FutanPublish.kt" }
            .flatMap { file -> forbidden.map { api -> file.name to api }.filter { file.readText().contains(it.second) } }
            .toList()
        assertTrue("publication outside sink: $offenders", offenders.isEmpty())
        val sink = sourceOf("FutanPublish")
        assertTrue(sink.contains("algorithm.sequence"))
    }

    @Test
    fun managerRoutesNotificationsIntoSession() {
        val source = sourceOf("FutanBleManager")
        assertTrue(source.contains("FutanSession"))
        assertTrue(source.contains("FutanProtocol.parseNotification"))
        assertTrue(source.contains("session!!.onConnected()"))
    }

    @Test
    fun managerFiltersByAddressNamePrefixAndRssi() {
        val source = sourceOf("FutanBleManager")
        assertTrue(source.contains("NAME_PREFIXES"))
        assertTrue(source.contains("-90"))
        assertTrue(source.contains("FutanPersistence.getLastBtAddress"))
    }

    @Test
    fun registryTakesAllSeedingArguments() {
        val source = sourceOf("FutanRegistry")
        assertTrue(source.contains("authKeyHex: String"))
        assertTrue(source.contains("mac: String"))
        assertTrue(source.contains("FutanPersistence.setAuthKeyHex"))
    }
}
