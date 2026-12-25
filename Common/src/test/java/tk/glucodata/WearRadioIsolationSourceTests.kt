package tk.glucodata

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** JNI boundary guard; actual radio behavior needs hardware verification. */
class WearRadioIsolationSourceTests {
    private fun read(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val file = File(dir, relative)
            if (file.isFile) return file.readText()
            dir = dir.parentFile
        }
        throw AssertionError("$relative not found")
    }

    @Test
    fun bothLegacyControlsUseTheSameVersionedRoutingAsModernSettings() {
        val ui = read("Common/src/main/java/tk/glucodata/Wearos.java")
        assertTrue(ui.contains("WearRoutingRequest.applyLegacySettings(name,isGalaxy(node),watchdirect,watchnums)"))
        val legacyJni = read("Common/src/main/java/tk/glucodata/Applic.java")
            .substringAfter("static boolean switchbluetooth(").substringBefore("\n    }")
        assertTrue(legacyJni.contains("WearRoutingRequest.applyNativeLegacyRouting(name, netinfo, watchBluetooth)"))
        assertTrue(!legacyJni.contains("sendbluetooth"))
        assertTrue(!legacyJni.contains("setbluetooth("))
        val modern = read("Common/src/mobile/java/tk/glucodata/WatchInterop.kt")
        assertTrue(modern.contains("WearRoutingRequest.applyRouting(sender, nodeId, netInfo, directOnWatch, enterOnWatch, setupTarget)"))
    }

    @Test
    fun autoReturnNegotiatesUnknownPeersWithoutSendingUnsupportedFrames() {
        val discovery = read("Common/src/main/java/tk/glucodata/MessageSender.kt")
        assertTrue(discovery.contains("nameSendMessage(id, WearMessagePath.PROTOCOL, WearProtocol.handshake(requestReply = true))"))
        val receiver = read("Common/src/main/java/tk/glucodata/MessageReceiver.kt")
        assertTrue(receiver.contains("if (WearProtocol.shouldReplyToHandshake(data, isWearable)) MessageSender.sendProtocol(messageEvent.sourceNodeId)"))
        val returning = read("Common/src/main/java/tk/glucodata/WearAutoReturn.kt")
        assertTrue(returning.contains("unknown.forEach { MessageSender.requestProtocol(it.id) }"))
        assertTrue(returning.contains("val targets = peers.filter { WearProtocol.supportsAutoReturn(it.id) }"))
    }

    @Test
    fun perLaneRoutingNeverTemporarilyWritesGlobalRadioFlagInNativeNetinfo() {
        val native = read("Common/src/main/cpp/watch/netinfo.cpp")
            .substringAfter("fromjava(setmynetinfo)(").substringBefore("\nextern \"C\"")
        assertTrue(native.startsWith("JNIEnv"))
        assertTrue(native.substringBefore("{").contains("jboolean preserveBluetooth"))
        val writes = native.lineSequence().filter {
            Regex("settings->data\\(\\)->nobluetooth\\s*=\\s*(true|false)").containsMatchIn(it)
        }.toList()
        assertEquals(4, writes.size)
        assertTrue(writes.all { it.contains("if(!preserveBluetooth)") })
        val receiver = read("Common/src/main/java/tk/glucodata/MessageReceiver.kt")
        assertTrue(receiver.contains("Natives.setmynetinfo(name, data, galaxy, preserveBluetooth)"))
        val declaration = read("Common/src/main/java/tk/glucodata/Natives.java")
        assertTrue(declaration.contains("setmynetinfo(String name, byte[] jar, boolean galaxy, boolean preserveBluetooth)"))
    }
}
