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

    private fun transfer(watch: String = "true", reply: String = "Success", ack: Int = 2,
                         afterFeature: ByteArray = byteArrayOf()): List<Long> {
        val responses = packet("CNXN", 0x01000001, 4096, "device::") +
            packet("OKAY", 11, 1) + packet("WRTE", 11, 1, watch) + packet("CLSE", 11, 1) +
            afterFeature + packet("OKAY", 12, 2) + packet("OKAY", 12, ack) + packet("OKAY", 12, 2) +
            packet("WRTE", 12, 2, "$reply\n") + packet("CLSE", 12, 2)
        val counts = mutableListOf<Long>()
        WatchStream(responses.inputStream(), output).install(ByteArray(4097).inputStream(), 4097) { counts.add(it) }
        return counts
    }

    @Test fun galaxyWatchLateFeatureCloseDoesNotRejectTheInstallStream() {
        assertEquals(listOf(4096L, 4097L), transfer(afterFeature = packet("CLSE", 11, 1)))
        assertFalse(output.toString().contains("CLSE"))
        for (frame in listOf(packet("CLSE", 0, 2), packet("CLSE", 12, 1), packet("CLSE", 11, 2))) {
            assertThrows(IllegalStateException::class.java) { transfer(afterFeature = frame) }
        }
    }

    @Test fun galaxyWatchExtraAcksDoNotConsumeThePackageResultBudget() {
        val size = 2 * 1024 * 1024
        // SM-R930 byte counter trace. 32 writes, 305 OKAYs including both OPENs.
        val start = packet("CNXN", 0x01000001, 1048576, "device::") +
            packet("OKAY", 44, 1) + packet("WRTE", 44, 1, "true\n") +
            packet("CLSE", 44, 1) + packet("CLSE", 44, 1) + packet("OKAY", 45, 2)
        fun run(count: Int, result: String, remote: Int = 45) {
            val frames = ByteArrayOutputStream().apply {
                write(start)
                repeat(32) { write(packet("OKAY", 45, 2)) }
                repeat(count) { write(packet("OKAY", remote, 2)) }
                write(packet("WRTE", 45, 2, result))
                write(packet("CLSE", 45, 2))
            }
            WatchStream(frames.toByteArray().inputStream(), ByteArrayOutputStream())
                .install(ByteArray(size).inputStream(), size.toLong()) {}
        }
        run(271, "Success\n")
        assertThrows(IllegalStateException::class.java) { run(271, "Failure") }
        assertThrows(IllegalStateException::class.java) { run(1, "Success", 44) }
        assertThrows(IllegalStateException::class.java) { run(514, "Success") }
    }

    @Test fun onlyAConfirmedLaunchHidesTheManualOpenStep() {
        fun launched(response: String): Boolean {
            val frames = packet("CNXN", 0x01000001, 4096, "device::") +
                packet("OKAY", 11, 1) + packet("WRTE", 11, 1, "true") + packet("CLSE", 11, 1) +
                packet("OKAY", 12, 2) + packet("OKAY", 12, 2) +
                packet("WRTE", 12, 2, "Success") + packet("CLSE", 12, 2) +
                packet("OKAY", 13, 3) + packet("WRTE", 13, 3, response) + packet("CLSE", 13, 3)
            return WatchStream(frames.inputStream(), output).install(byteArrayOf(1).inputStream(), 1) {}
        }
        assertTrue(launched("Starting: Intent\nStatus: ok\nComplete"))
        assertTrue(output.toString().contains("am start -W -n "))
        assertFalse(launched("Status: timeout"))
        assertFalse(launched("Error: Activity not started"))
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
