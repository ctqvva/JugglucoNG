package tk.glucodata.watchinstall

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One TLS-only ADB transport. No shell, user-supplied command or legacy auth fallback. */
internal class WatchStream(input: InputStream, private val output: OutputStream) {
    private val source = DataInputStream(input)
    private val maxPacket = 1024 * 1024
    private var closed: Packet? = null
    var stage = "ADB CNXN"
        private set

    private class Packet(val command: String, val remote: Int, val local: Int, val body: ByteArray)

    private fun read(): Packet {
        val packet = readFrame()
        val previous = closed ?: return packet
        // Watch6 can send a second CLSE for the feature query after the
        // next OPEN. Ignore only that completed stream, never the new one.
        if (packet.command == "CLSE" && packet.local == previous.local &&
            packet.remote == previous.remote && packet.body.isEmpty()) {
            closed = null
            return readFrame()
        }
        return packet
    }

    private fun readFrame(): Packet {
        val header = ByteBuffer.wrap(ByteArray(24).also(source::readFully)).order(ByteOrder.LITTLE_ENDIAN)
        val command = header.int
        val remote = header.int
        val local = header.int
        val size = header.int
        val checksum = header.int
        check(header.int == command.inv() && size in 0..maxPacket)
        val body = ByteArray(size).also(source::readFully)
        check(checksum == 0 || checksum == body.sumOf { it.toInt() and 255 })
        return Packet(header.array().decodeToString(0, 4), remote, local, body)
    }

    private fun send(name: String, local: Int, remote: Int, body: ByteArray = byteArrayOf(), size: Int = body.size) {
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        header.put(name.toByteArray()).putInt(local).putInt(remote).putInt(size)
        // v1.0.1 omits checksums. CNXN precedes version negotiation.
        header.putInt(if (name == "CNXN") body.sumOf { it.toInt() and 255 } else 0)
        header.putInt(header.getInt(0).inv())
        output.write(header.array())
        if (size > 0) output.write(body, 0, size)
        output.flush()
    }

    fun requestTls() {
        send("CNXN", 0x01000001, maxPacket, "host::\u0000".toByteArray())
        val response = read()
        check(response.command == "STLS" && response.remote == 0x01000000 && response.body.isEmpty())
        send("STLS", 0x01000000, 0)
    }

    /** Returns whether the watch confirmed first launch. Installation failures throw. */
    fun install(input: InputStream, length: Long, onSent: (Long) -> Unit): Boolean {
        require(length > 0)
        val hello = read()
        check(hello.command == "CNXN" && hello.remote >= 0x01000001 && hello.local in 4096..maxPacket)
        check(hello.body.decodeToString().startsWith("device::"))
        fun open(id: Int, service: String): Int {
            send("OPEN", id, 0, "exec:$service\u0000".toByteArray())
            val reply = read()
            check(reply.command == "OKAY" && reply.local == id && reply.remote != 0)
            return reply.remote
        }
        fun result(id: Int, remote: Int): String {
            val text = StringBuilder()
            var remainingFrames = 32
            // Bound extra flow-control messages independently of response
            // data, even when the package spans thousands of writes.
            var remainingAcks = if (id == 2) 1 + length / 4096 else 0L
            while (remainingFrames > 0) {
                val packet = read()
                check(packet.local == id && packet.remote == remote)
                if (packet.command == "OKAY") {
                    check(packet.body.isEmpty() && remainingAcks-- > 0)
                    continue
                }
                remainingFrames--
                if (packet.command == "CLSE") {
                    // ADB CLOSE is terminal. It must not be echoed.
                    closed = packet
                    return text.toString().trim()
                }
                check(packet.command == "WRTE" && packet.body.size <= 4096)
                text.append(packet.body.decodeToString())
                send("OKAY", id, remote)
            }
            error("Excessive install response")
        }
        stage = "ADB WATCH"
        check(result(1, open(1, "pm has-feature android.hardware.type.watch")) == "true")
        stage = "APK OPEN"
        val remote = open(2, "cmd package install -r -S $length")
        val buffer = ByteArray(minOf(hello.local, 65536))
        stage = "APK WRITE"
        var sent = 0L
        while (sent < length) {
            val n = input.read(buffer, 0, minOf(length - sent, buffer.size.toLong()).toInt())
            check(n > 0)
            send("WRTE", 2, remote, buffer, n)
            val ack = read()
            check(ack.command == "OKAY" && ack.local == 2 && ack.remote == remote)
            sent += n
            onSent(sent)
        }
        stage = "APK RESULT"
        check(result(2, remote) == "Success")
        // A newly installed app is stopped until its first launch. A watch
        // that declines this launch can still be opened from the launcher.
        val pkg = tk.glucodata.BuildConfig.APPLICATION_ID
        return runCatching {
            val reply = result(3, open(3, "am start -W -n $pkg/tk.glucodata.MainActivity"))
            reply.lineSequence().any { it.trim() == "Status: ok" }
        }.getOrDefault(false)
    }
}
