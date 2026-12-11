package tk.glucodata.drivers.futan

import java.util.Calendar
import java.util.TimeZone
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.roundToInt

object FutanProtocol {

    val SETTINGS_SERVICE_UUID: UUID = UUID.fromString("0000180A-0000-1000-8000-00805F9B34FB")
    val AUTH_SERVICE_UUID: UUID = UUID.fromString("0000181E-0000-1000-8000-00805F9B34FB")
    val GLUCOSE_SERVICE_UUID: UUID = UUID.fromString("0000181F-0000-1000-8000-00805F9B34FB")

    val SETTINGS_WRITE_UUID: UUID = UUID.fromString("00002AAB-0000-1000-8000-00805F9B34FB")
    // The vendor writes time/activation frames here, not the setting commands.
    val TIME_WRITE_UUID: UUID = UUID.fromString("00002AAD-0000-1000-8000-00805F9B34FB")
    val SETTINGS_NOTIFY_UUID: UUID = UUID.fromString("00002AAC-0000-1000-8000-00805F9B34FB")
    val DEVICE_STATE_NOTIFY_UUID: UUID = UUID.fromString("00002AAE-0000-1000-8000-00805F9B34FB")
    val AUTH_WRITE_UUID: UUID = UUID.fromString("00002AA4-0000-1000-8000-00805F9B34FB")
    val AUTH_NOTIFY_UUID: UUID = UUID.fromString("00002AA5-0000-1000-8000-00805F9B34FB")
    val REALTIME_NOTIFY_UUID: UUID = UUID.fromString("00002AA7-0000-1000-8000-00805F9B34FB")
    val HISTORY_NOTIFY_UUID: UUID = UUID.fromString("00002AA9-0000-1000-8000-00805F9B34FB")
    val HISTORY_WRITE_UUID: UUID = UUID.fromString("00002AA8-0000-1000-8000-00805F9B34FB")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    const val SUB_AUTH = 0x2A
    const val SUB_HISTORY = 0x3D
    const val SUB_STATE = 0x01
    const val SUB_MAX_INDEX = 0x02
    const val SUB_BATTERY = 0x03
    const val SUB_INTERVAL = 0x04
    const val SUB_SN = 0x08
    const val SUB_FIRMWARE = 0x09
    const val SUB_CURRENT = 0x0B
    const val SUB_LATEST_INDEX = 0x0C
    const val SUB_READY_TIME = 0x0D
    const val SUB_ACTIVATION_TIME = 0x11
    const val SUB_WRITE_SN = 0x09
    const val SUB_WRITE_TIME = 0x10

    const val DEFAULT_KEY_SLICE_HEX = "AABBCCDD"
    val DEFAULT_KEY_SLICE: ByteArray = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte())

    fun crc16(bytes: ByteArray): Int {
        var crc = 0xFFFF
        for (byte in bytes) {
            for (bit in 7 downTo 0) {
                val bitValue = (byte.toInt() shr bit) and 1
                val crcBit = (crc shr 15) and 1
                crc = (crc shl 1) and 0xFFFF
                if (bitValue xor crcBit != 0) crc = crc xor 0x1021
            }
        }
        return crc and 0xFFFF
    }

    private fun finish(parts: ByteArray): ByteArray {
        val crc = crc16(parts)
        val out = ByteArray(parts.size + 2)
        parts.copyInto(out)
        out[out.size - 2] = (crc and 0xFF).toByte()
        out[out.size - 1] = ((crc ushr 8) and 0xFF).toByte()
        return out
    }

    private fun frame(body: ByteArray): ByteArray {
        val out = ByteArray(body.size + 2)
        out[0] = 0x02
        out[1] = (body.size + 4).toByte()
        body.copyInto(out, 2)
        return finish(out)
    }

    fun genericCommand(sub: Int): ByteArray =
        frame(byteArrayOf(0x4A.toByte(), sub.toByte(), 0x03))

    fun authCommand(authKey: ByteArray, keySlice: ByteArray = DEFAULT_KEY_SLICE): ByteArray {
        require(authKey.size == 8) { "auth key must be 8 bytes" }
        require(keySlice.size == 4) { "key slice must be 4 bytes" }
        val body = ByteArray(1 + 8 + 1 + 4 + 1)
        body[0] = SUB_AUTH.toByte()
        authKey.copyInto(body, 1)
        body[9] = 0x01
        keySlice.copyInto(body, 10)
        body[14] = 0x03
        return frame(body)
    }

    fun historyRequest(start: Int, count: Int): ByteArray {
        val body = ByteArray(1 + 2 + 2 + 1)
        body[0] = SUB_HISTORY.toByte()
        body[1] = (start and 0xFF).toByte()
        body[2] = ((start ushr 8) and 0xFF).toByte()
        body[3] = (count and 0xFF).toByte()
        body[4] = ((count ushr 8) and 0xFF).toByte()
        body[5] = 0x03
        return frame(body)
    }

    sealed class Packet {
        object AuthOk : Packet()
        data class AuthFailed(val code: Int) : Packet()
        data class Settings(val subcode: Int, val params: ByteArray) : Packet()
        data class Realtime(val ciphertext: ByteArray) : Packet()
        data class History(val records: List<ByteArray>, val last: Boolean) : Packet()
    }

    data class FutanRecord(
        val order: Int,
        val state: Int,
        val battery: Int,
        val temperatureC: Float,
        val adc: FloatArray,
        val timestampMs: Long,
    )

    /**
     * Decrypted 10-byte live sample payload returned by vendor read command `SUB_CURRENT (0x0B)`.
     * Used strictly for non-committing intermediate shadow estimation between authoritative
     * 5-minute records; never mutates persisted V2.1.16 algorithm state or stored history.
     */
    data class FutanCurrentSample(
        val orderNumber: Int,
        val state: Int,
        val battery: Int,
        val tempAdc: Int,
        val glucoseAdc: Int,
    )

    const val MAX_ORDER = 4043

    val IV: ByteArray = ByteArray(16)
    private const val VENDOR_SEED = "cofoeCGM"

    fun deriveAesKey(authKey: ByteArray, keySlice: ByteArray = DEFAULT_KEY_SLICE): ByteArray {
        require(authKey.size == 8) { "auth key must be 8 bytes" }
        require(keySlice.size == 4) { "key slice must be 4 bytes" }
        val sum = authKey.sumOf { it.toInt() and 0xFF }
        val upperShift: Int
        val lowerShift: Int
        val order: IntArray
        if (sum % 2 == 0) {
            upperShift = (keySlice[1].toInt() and 0xFF) % 16
            lowerShift = (keySlice[3].toInt() and 0xFF) % 16
            order = intArrayOf(1, 3, 5, 7, 0, 2, 4, 6)
        } else {
            upperShift = (keySlice[0].toInt() and 0xFF) % 16
            lowerShift = (keySlice[2].toInt() and 0xFF) % 16
            order = intArrayOf(0, 2, 4, 6, 1, 3, 5, 7)
        }
        val base = VENDOR_SEED.map { c ->
            val shifted = if (c in 'A'..'Z') {
                'A' + ((c - 'A' + upperShift) % 26)
            } else {
                'a' + ((c - 'a' + lowerShift) % 26)
            }
            shifted.code.toByte()
        }
        val out = ByteArray(16)
        for (i in 0 until 8) {
            val value = (base[i].toInt() xor (authKey[order[i]].toInt() and 0xFF)).toByte()
            out[i] = value
            out[i + 8] = value
        }
        return out
    }

    fun decryptRecord(key: ByteArray, ciphertext: ByteArray): ByteArray? = try {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(IV))
        cipher.doFinal(ciphertext)
    } catch (e: Exception) {
        null
    }

    private fun u16le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun u32le(bytes: ByteArray, offset: Int): Long =
        (0 until 4).fold(0L) { acc, i -> acc or ((bytes[offset + i].toInt() and 0xFF).toLong() shl (8 * i)) }

    fun parseNotification(data: ByteArray, fromAuth: Boolean = false): Packet? {
        if (data.size < 5 || data[0] != 0x02.toByte()) return null
        val crcAt = data.size - 2
        val crcOk = u16le(data, crcAt) == crc16(data.copyOf(crcAt))
        // Real frames carry a 0x03 terminator before the CRC; frames built in tests do not.
        val ends = if (data.size >= 3 && data[crcAt - 1] == 0x03.toByte()) {
            listOf(crcAt - 1, crcAt)
        } else {
            listOf(crcAt)
        }
        when (data[2].toInt() and 0xFF) {
            0x3C -> {
                if (!crcOk) return null
                val bodyEnd = ends.firstOrNull { it - 3 == 52 || it - 3 == 56 } ?: return null
                return Packet.Realtime(data.copyOfRange(3, bodyEnd))
            }
            0x3D -> {
                if (!crcOk) return null
                if (crcAt < 6) return null
                val count = data[3].toInt() and 0xFF
                val last = (data[5].toInt() and 1) == 1
                if (count == 0) {
                    return if (last && 6 in ends) Packet.History(emptyList(), last = true) else null
                }
                val bodyEnd = ends.firstOrNull { end ->
                    val span = end - 6
                    span > 0 && span % count == 0 && (span / count == 52 || span / count == 56)
                } ?: return null
                val stride = (bodyEnd - 6) / count
                val records = (0 until count).map { data.copyOfRange(6 + it * stride, 6 + (it + 1) * stride) }
                return Packet.History(records, last)
            }
        }
        val subcode = data[3].toInt() and 0xFF
        if (fromAuth) return if (data.size >= 5 && subcode == 0) Packet.AuthOk else Packet.AuthFailed(subcode)
        if (data.size < 7) return null
        val bodyEnd = ends.first()
        if (bodyEnd < 5) return null
        return Packet.Settings(subcode, data.copyOfRange(5, bodyEnd))
    }

    fun parseRecord(bytes: ByteArray, eightByteTimestamp: Boolean): FutanRecord? {
        if (bytes.size != 52 && bytes.size != 56) return null
        if (eightByteTimestamp && bytes.size != 56) return null
        val order = u16le(bytes, 0)
        if (order > MAX_ORDER) return null
        val state = u16le(bytes, 2)
        val battery = u16le(bytes, 4)
        val temperatureC = u16le(bytes, 6) * 0.01f
        val adc = FloatArray(20) {
            val scaled = u16le(bytes, 8 + it * 2) * 0.01f * 100f
            scaled.roundToInt() / 100f
        }
        val timestampMs = if (!eightByteTimestamp) {
            u32le(bytes, 48) * 1000L
        } else {
            val year = u16le(bytes, 48)
            val month = bytes[50].toInt() and 0xFF
            val day = bytes[51].toInt() and 0xFF
            val hour = bytes[52].toInt() and 0xFF
            val minute = bytes[53].toInt() and 0xFF
            val second = bytes[54].toInt() and 0xFF
            val tzHours = bytes[55].toInt() and 0xFF
            if (year !in 2000..2100 || month !in 1..12 || day !in 1..31 ||
                hour > 23 || minute > 59 || second > 59 || tzHours > 14
            ) return null
            val calendar = Calendar.getInstance(TimeZone.getTimeZone("GMT"))
            calendar.clear()
            calendar.set(year, month - 1, day, hour, minute, second)
            calendar.timeInMillis - tzHours * 3_600_000L
        }
        if (timestampMs <= 0L) return null
        return FutanRecord(order, state, battery, temperatureC, adc, timestampMs)
    }

    fun parseCurrentSample(bytes: ByteArray): FutanCurrentSample? {
        if (bytes.size < 10) return null
        return FutanCurrentSample(
            orderNumber = u16le(bytes, 0),
            state = u16le(bytes, 2),
            battery = u16le(bytes, 4),
            tempAdc = u16le(bytes, 6),
            glucoseAdc = u16le(bytes, 8),
        )
    }
}
