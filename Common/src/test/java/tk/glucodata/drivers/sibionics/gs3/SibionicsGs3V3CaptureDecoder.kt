package tk.glucodata.drivers.sibionics.gs3

import java.util.Locale

object SibionicsGs3V3CaptureDecoder {

    data class Decoded(
        val line: Int,
        val direction: String?,
        val cmd: Int,
        val kind: String,
        val detail: String,
    )

    private val directions = setOf("phone", "sensor", "tx", "rx")

    fun decodeLines(lines: List<String>, macHex: String): List<Decoded> {
        val mac = parseHex(macHex, 6)
        val cipher = if (mac == null) null else runCatching { SibionicsGs3V3Cipher(mac) }.getOrNull()
        val decoded = ArrayList<Decoded>(lines.size)
        for ((index, text) in lines.withIndex()) {
            val parsedLine = parseLine(text) ?: continue
            val (direction, raw) = parsedLine
            if (cipher == null) {
                decoded += Decoded(index + 1, direction, -1, "undecryptable", "")
                continue
            }
            val plain = runCatching { cipher.apply(raw) }.getOrNull()
            val frame = if (plain == null) null else runCatching { SibionicsGs3V3Frame.parse(plain) }.getOrNull()
            if (plain == null || frame == null) {
                decoded += Decoded(index + 1, direction, -1, "undecryptable", "")
                continue
            }
            decoded += classify(index + 1, direction, plain, frame)
        }
        return decoded
    }

    private fun classify(
        line: Int,
        direction: String?,
        plain: ByteArray,
        frame: SibionicsGs3V3Frame.Parsed,
    ): Decoded {
        val cmd = frame.cmd
        val payload = frame.payload
        val ack = SibionicsGs3V3Reply.ack(plain)
        if (ack != null && payload.size == 2) {
            return Decoded(
                line,
                direction,
                cmd,
                "ack",
                "cmd=${hexCmd(cmd)} status=${ack.status} detail=${ack.detail}",
            )
        }
        return when (cmd) {
            SibionicsGs3V3Constants.CMD_AUTH -> Decoded(
                line,
                direction,
                cmd,
                "auth",
                "reg=${sliceHex(payload, 7, 23)} account=${sliceHex(payload, 23, 35)}",
            )

            SibionicsGs3V3Constants.CMD_ACTIVATE -> {
                val activation = if (payload.size >= 6 && payload[1] == 0.toByte()) {
                    SibionicsGs3V3Reply.activationAck(plain)
                } else {
                    null
                }
                val detail = if (payload.size == 16) {
                    "unix=${u32(payload, 0)} account=${sliceHex(payload, 4, 16)}"
                } else if (activation != null) {
                    "status=${activation.status} timestamp=${activation.timestamp}"
                } else {
                    "cmd=${hexCmd(cmd)} payload=${payload.hex()}"
                }
                Decoded(line, direction, cmd, "activation", detail)
            }

            SibionicsGs3V3Constants.CMD_INFO, 0xF1 -> {
                val clock = SibionicsGs3V3Reply.clock(plain)
                val detail = if (clock != null) {
                    "activation=${clock.activationSeconds} current=${clock.currentSeconds} " +
                        "last=${clock.lastSeconds} lastIndex=${clock.lastIndex} startover=${clock.startover}"
                } else {
                    "cmd=${hexCmd(cmd)} payload=${payload.hex()}"
                }
                Decoded(line, direction, cmd, "info", detail)
            }

            SibionicsGs3V3Constants.CMD_DATA_LIVE,
            SibionicsGs3V3Constants.CMD_DATA_CACHED,
            SibionicsGs3V3Constants.CMD_DATA_HISTORY,
            -> {
                val page = SibionicsGs3V3Page.parse(plain)
                val detail = if (page == null) {
                    "cmd=${hexCmd(cmd)} payload=${payload.hex()}"
                } else {
                    val values = page.records.joinToString(",") { it.displayGlucoseRaw.toString() }
                    "cmd=${hexCmd(cmd)} start=${page.startIndex} count=${page.records.size} mmol10=[$values]"
                }
                Decoded(line, direction, cmd, "page", detail)
            }

            else -> Decoded(line, direction, cmd, "unknown", "cmd=${hexCmd(cmd)} payload=${payload.hex()}")
        }
    }

    private fun parseLine(text: String): Pair<String?, ByteArray>? {
        val parts = text.trim().split(' ', '\t', ':').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val first = parts[0].lowercase(Locale.ROOT)
        val direction = if (first in directions) first else null
        val bytesHex = parts.drop(if (direction == null) 0 else 1).joinToString("")
        val bytes = parseHex(bytesHex, bytesHex.length / 2) ?: return null
        return direction to bytes
    }

    private fun parseHex(text: String, expectedBytes: Int): ByteArray? {
        val hex = text.replace(":", "").replace(" ", "").trim()
        if (expectedBytes <= 0 || hex.length != expectedBytes * 2) return null
        if (hex.any { digit(it) < 0 }) return null
        return ByteArray(expectedBytes) { i -> ((digit(hex[2 * i]) shl 4) or digit(hex[2 * i + 1])).toByte() }
    }

    private fun digit(char: Char): Int = when (char) {
        in '0'..'9' -> char - '0'
        in 'a'..'f' -> char - 'a' + 10
        in 'A'..'F' -> char - 'A' + 10
        else -> -1
    }

    private fun hexCmd(cmd: Int): String = "0x%02X".format(Locale.ROOT, cmd and 0xFF)

    private fun ByteArray.hex(): String =
        joinToString("") { "%02X".format(Locale.ROOT, it.toInt() and 0xFF) }

    private fun sliceHex(bytes: ByteArray, start: Int, end: Int): String =
        if (start < end && end <= bytes.size) bytes.copyOfRange(start, end).hex() else "-"

    private fun u32(bytes: ByteArray, offset: Int): Long =
        (bytes.getOrElse(offset) { 0 }.toLong() and 0xFF) or
            ((bytes.getOrElse(offset + 1) { 0 }.toLong() and 0xFF) shl 8) or
            ((bytes.getOrElse(offset + 2) { 0 }.toLong() and 0xFF) shl 16) or
            ((bytes.getOrElse(offset + 3) { 0 }.toLong() and 0xFF) shl 24)
}
