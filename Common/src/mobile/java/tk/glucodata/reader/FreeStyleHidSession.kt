package tk.glucodata.reader

import java.security.SecureRandom

internal interface HidIo {
    fun write(report: ByteArray)

    fun read(timeoutMs: Int): ByteArray?
}

internal class FreeStyleProtocolException(message: String) : Exception(message)

/**
 * Port of freestyle-hid's `_session.py` (Apache-2.0, © 2013 The freestyle-hid Authors).
 * Only query commands are sent.
 */
internal class FreeStyleHidSession(
    private val io: HidIo,
    private val readTimeoutMs: Int = 5_000,
    private val random: SecureRandom = SecureRandom(),
    private val replyDeadlineMs: Long = 300_000,
    private val maxReplyBytes: Int = 8 shl 20,
    private val now: () -> Long = System::currentTimeMillis,
) {
    var serial: String = ""
        private set

    private var sessionEnc: SpeckEncrypt? = null
    private var sessionMac: SpeckCmac? = null

    fun drain(maxMs: Long = 2_000): Int {
        var n = 0
        val deadline = System.currentTimeMillis() + maxMs
        while (System.currentTimeMillis() < deadline) {
            if (io.read(100) == null) break
            n++
        }
        return n
    }

    fun connect() {
        handshake()
        sendCommand(INIT_COMMAND, ByteArray(0))
        val (type, content) = readResponse()
        if (type != INIT_RESPONSE || !content.contentEquals(byteArrayOf(1))) {
            throw FreeStyleProtocolException("Connection error: unexpected message %02x".format(type))
        }
    }

    private fun handshake() {
        sendCommand(0x05, ByteArray(0))
        val (t, serialMsg) = readResponse()
        if (t != 0x06 || serialMsg.size < 13) throw FreeStyleProtocolException("No serial reply (%02x)".format(t))
        val serialBytes = serialMsg.copyOf(13)
        serial = String(serialBytes, Charsets.US_ASCII).trim('\u0000', ' ')

        val authEnc = SpeckCmac(Libre2Keys.authorizationEncryptionKey.first, Libre2Keys.authorizationEncryptionKey.second)
            .derive("AuthrEnc".toByteArray(), serialBytes)
        val authMac = SpeckCmac(Libre2Keys.authorizationMacKey.first, Libre2Keys.authorizationMacKey.second)
            .deriveCmac("AuthrMAC".toByteArray(), serialBytes)

        sendCommand(ENCRYPTION_SETUP_COMMAND, byteArrayOf(0x11))
        val (t2, challenge) = readResponse()
        if (t2 != ENCRYPTION_SETUP_RESPONSE || challenge.size < 16 || challenge[0] != 0x16.toByte()) {
            throw FreeStyleProtocolException("Unexpected challenge (%02x)".format(t2))
        }
        val readerNonce = challenge.copyOfRange(1, 9)
        val challengeIv = beInt(challenge, 9, 7)
        val hostNonce = ByteArray(8).also { random.nextBytes(it) }

        val encrypted = authEnc.encrypt(challengeIv, readerNonce + hostNonce)
        val noMac = byteArrayOf(ENCRYPTION_SETUP_COMMAND.toByte(), 0x1A, 0x17) + encrypted + byteArrayOf(0x01)
        writeRaw(noMac + le64Bytes(authMac.sign(noMac)))

        val (t3, accepted) = readResponse()
        if (t3 != ENCRYPTION_SETUP_RESPONSE || accepted.size < 32 || accepted[0] != 0x18.toByte()) {
            throw FreeStyleProtocolException("Challenge not accepted (%02x)".format(t3))
        }
        val expectedMac = authMac.sign(byteArrayOf(0x33, 0x22) + accepted.copyOf(24))
        if (expectedMac != le64(accepted, 24)) throw FreeStyleProtocolException("Challenge acceptance has an incorrect MAC")
        val nonces = authEnc.decrypt(beInt(accepted, 17, 7), accepted.copyOfRange(1, 17))
        if (!nonces.contentEquals(hostNonce + readerNonce)) throw FreeStyleProtocolException("Decrypted nonces do not match")

        val context = serialBytes + readerNonce + hostNonce
        sessionEnc = SpeckCmac(Libre2Keys.sessionEncryptionKey.first, Libre2Keys.sessionEncryptionKey.second)
            .derive("SessnEnc".toByteArray(), context)
        sessionMac = SpeckCmac(Libre2Keys.sessionMacKey.first, Libre2Keys.sessionMacKey.second)
            .deriveCmac("SessnMAC".toByteArray(), context)
    }

    private fun writeRaw(content: ByteArray) {
        io.write(content.copyOf(64))
    }

    fun sendCommand(type: Int, command: ByteArray) {
        require(command.size <= 54)
        var msg = ByteArray(64)
        msg[0] = type.toByte()
        msg[1] = command.size.toByte()
        System.arraycopy(command, 0, msg, 2, command.size)
        if (type !in ALWAYS_UNENCRYPTED) msg = encryptMessage(msg)
        io.write(msg)
    }

    private fun encryptMessage(packet: ByteArray): ByteArray {
        val enc = sessionEnc ?: throw FreeStyleProtocolException("Encryption not initialized")
        val mac = sessionMac!!
        val out = packet.copyOf()
        System.arraycopy(enc.encrypt(0xFF, packet.copyOfRange(1, 56)), 0, out, 1, 55)
        for (i in 56 until 60) out[i] = 0
        System.arraycopy(le64Bytes(mac.sign(out.copyOf(60))), 4, out, 60, 4)
        return out
    }

    private fun decryptMessage(packet: ByteArray): ByteArray {
        val enc = sessionEnc ?: throw FreeStyleProtocolException("Encrypted message before handshake")
        val mac = le64Bytes(sessionMac!!.sign(packet.copyOf(60))).copyOfRange(4, 8)
        if (!mac.contentEquals(packet.copyOfRange(60, 64))) throw FreeStyleProtocolException("Bad message MAC")
        val iv = (beInt(packet, 56, 4)) shl 8
        val out = packet.copyOf()
        System.arraycopy(enc.decrypt(iv, packet.copyOfRange(1, 56)), 0, out, 1, 55)
        return out
    }

    fun readResponse(deadline: Long = now() + replyDeadlineMs): Pair<Int, ByteArray> {
        while (true) {
            if (now() > deadline) throw FreeStyleProtocolException("Reader kept answering without a reply")
            var packet = io.read(readTimeoutMs) ?: throw FreeStyleProtocolException("Reader did not answer")
            if (packet.size < 64) packet = packet.copyOf(64)
            val type = packet[0].toInt() and 0xFF
            if (type !in ALWAYS_UNENCRYPTED) packet = decryptMessage(packet)
            val len = (packet[1].toInt() and 0xFF).coerceAtMost(62)
            val content = packet.copyOfRange(2, 2 + len)
            when {
                type == KEEPALIVE_RESPONSE -> continue
                type == 0x30 && content.contentEquals(byteArrayOf(0x85.toByte())) -> throw FreeStyleProtocolException("Invalid command")
                type == ENCRYPTION_SETUP_RESPONSE && content.contentEquals(byteArrayOf(0x15)) -> throw FreeStyleProtocolException("Device encryption not initialized")
                type == ENCRYPTION_SETUP_RESPONSE && content.contentEquals(byteArrayOf(0x14)) -> throw FreeStyleProtocolException("Device encryption initialization failed")
            }
            return type to content
        }
    }

    private fun sendTextCommandRaw(command: String): ByteArray {
        sendCommand(TEXT_COMMAND, command.toByteArray(Charsets.US_ASCII))
        val deadline = now() + replyDeadlineMs
        val full = java.io.ByteArrayOutputStream()
        var tail = ""
        while (true) {
            val (type, content) = readResponse(deadline)
            if (type != TEXT_REPLY) {
                throw FreeStyleProtocolException("Message type %02x: content does not match expectations".format(type))
            }
            full.write(content)
            if (full.size() > maxReplyBytes) throw FreeStyleProtocolException("Reply too long")
            tail = (tail + String(content, Charsets.ISO_8859_1)).takeLast(32)
            if (replyEnded(tail)) break
        }
        val text = full.toString("ISO-8859-1")
        val m = TEXT_REPLY_FORMAT.find(text) ?: throw FreeStyleProtocolException("Malformed reply")
        val message = m.groupValues[1]
        checksum(message, m.groupValues[2])
        if (m.groupValues[3] != "OK") throw FreeStyleProtocolException("Command failed: $command")
        return message.toByteArray(Charsets.ISO_8859_1)
    }

    fun queryMultirecord(command: String): List<List<String>> {
        val message = String(sendTextCommandRaw(command), Charsets.ISO_8859_1)
        if (message == "Log Empty\r\n") return emptyList()
        val m = MULTIRECORDS_FORMAT.find(message) ?: throw FreeStyleProtocolException("Malformed multirecord reply")
        val raw = m.groupValues[1]
        checksum(raw, m.groupValues[3])
        val ascii = String(CharArray(raw.length) { i -> raw[i].let { c -> if (c.code < 0x80) c else '�' } })
        return ascii.split("\r\n").filter { it.isNotEmpty() }.map(::parseCsvLine)
    }

    private fun checksum(message: String, hex: String) {
        val expected = hex.toLong(16)
        val actual = message.sumOf { it.code.toLong() and 0xFF }
        if (expected != actual) throw FreeStyleProtocolException("Invalid checksum")
    }

    companion object {
        const val INIT_COMMAND = 0x01
        const val INIT_RESPONSE = 0x71
        const val KEEPALIVE_RESPONSE = 0x22
        const val ENCRYPTION_SETUP_COMMAND = 0x14
        const val ENCRYPTION_SETUP_RESPONSE = 0x33
        const val TEXT_COMMAND = 0x21
        const val TEXT_REPLY = 0x60

        val ALWAYS_UNENCRYPTED = setOf(
            INIT_COMMAND, 0x04, 0x05, 0x06, 0x0C, 0x0D, ENCRYPTION_SETUP_COMMAND, 0x15,
            ENCRYPTION_SETUP_RESPONSE, 0x34, 0x35, INIT_RESPONSE, KEEPALIVE_RESPONSE,
        )

        private val TEXT_REPLY_FORMAT =
            Regex("^(.*)CKSM:([0-9A-F]{8})\r\nCMD (OK|Fail!)\r\n$", RegexOption.DOT_MATCHES_ALL)
        private val MULTIRECORDS_FORMAT =
            Regex("^(.+\r\n)([0-9]+),([0-9A-F]{8})\r\n$", RegexOption.DOT_MATCHES_ALL)

        /** The reader may split the closing line across reports; stop only after its line end. */
        fun replyEnded(tail: String): Boolean = tail.endsWith("CMD OK\r\n") || tail.endsWith("CMD Fail!\r\n")

        fun beInt(b: ByteArray, off: Int, len: Int): Long {
            var v = 0L
            for (i in 0 until len) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
            return v
        }

        fun parseCsvLine(line: String): List<String> {
            val out = ArrayList<String>()
            val cur = StringBuilder()
            var quoted = false
            var i = 0
            while (i < line.length) {
                val c = line[i]
                if (quoted) {
                    if (c == '"') {
                        if (i + 1 < line.length && line[i + 1] == '"') { cur.append('"'); i++ } else quoted = false
                    } else cur.append(c)
                } else when (c) {
                    '"' -> quoted = true
                    ',' -> { out.add(cur.toString()); cur.setLength(0) }
                    else -> cur.append(c)
                }
                i++
            }
            out.add(cur.toString())
            return out
        }
    }
}
