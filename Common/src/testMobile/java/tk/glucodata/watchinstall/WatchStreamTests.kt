package tk.glucodata.watchinstall

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class WatchStreamTests {
    private val output = ByteArrayOutputStream()
    private fun packet(cmd: String, remote: Int, local: Int, text: String = ""): ByteArray {
        val b = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        b.put(cmd.toByteArray()).putInt(remote).putInt(local).putInt(text.length).putInt(0).putInt(b.getInt(0).inv())
        return b.array() + text.toByteArray()
    }

    @Test fun refusesPlaintextOrMalformedUpgrade() {
        for (frame in listOf(packet("CNXN", 0, 0), packet("AUTH", 1, 0),
            packet("STLS", 0x01000000, 0).also { it[20] = 0 })) {
            assertThrows(IllegalStateException::class.java) { WatchStream(frame.inputStream(), output).requestTls() }
        }
        WatchStream(packet("STLS", 0x01000000, 0).inputStream(), output).requestTls()
        assertTrue(output.toString().contains("STLS"))
    }

    private fun transfer(watch: String = "true", reply: String = "Success", ack: Int = 2): List<Long> {
        val responses = packet("CNXN", 0x01000001, 4096, "device::") +
            packet("OKAY", 11, 1) + packet("WRTE", 11, 1, watch) + packet("CLSE", 11, 1) +
            packet("OKAY", 12, 2) + packet("OKAY", 12, ack) + packet("OKAY", 12, 2) +
            packet("WRTE", 12, 2, "$reply\n") + packet("CLSE", 12, 2)
        val counts = mutableListOf<Long>()
        WatchStream(responses.inputStream(), output).install(ByteArray(4097).inputStream(), 4097) { counts.add(it) }
        return counts
    }

    @Test fun checksFormFactorBeforeOpeningPackageManager() {
        assertThrows(IllegalStateException::class.java) { transfer(watch = "false") }
        assertFalse(output.toString().contains("package install"))
    }

    @Test fun streamsOnlyNegotiatedBytesAndRequiresSuccessOnTheSameChannel() {
        assertEquals(listOf(4096L, 4097L), transfer())
        assertTrue(output.toString().contains("cmd package install -r -S 4097"))
        assertThrows(IllegalStateException::class.java) { transfer(reply = "Failure") }
        assertThrows(IllegalStateException::class.java) { transfer(ack = 3) }
    }
}
