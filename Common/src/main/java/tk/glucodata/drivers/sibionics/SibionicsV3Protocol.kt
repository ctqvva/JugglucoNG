package tk.glucodata.drivers.sibionics

import java.security.MessageDigest
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Wire protocol of the Sibionics V3 firmware family (GS1 Pro, GS3 CN):
 * len/cmd/payload/CRC8 framing with PLAIN or REGISTERED_V3 (AES-128 OFB)
 * whole-frame encryption. Pure codec: no BLE, no Android, no session
 * state — session policy lives in a future driver layer.
 *
 * Derived from the vendor `libcxm_protocol.so` (`sdk_*`/`V3ProtocolJNI`)
 * by disassembly + Unicorn emulation; every builder/parser here is pinned
 * to emulated vendor outputs by SibionicsV3ProtocolTest. See
 * docs/sibionics-gs1pro-protocol.md for the full specification, including
 * what still needs hardware confirmation. Not yet wired into sensor
 * management.
 */
object SibionicsV3Protocol {
    const val CMD_AUTH_V3 = 0xE2
    const val CMD_STOP = 0xE0
    const val CMD_DEVICE_CHECK = 0xE1
    const val CMD_SYSINFO = 0xF0
    const val CMD_BIND_IN_DUAL = 0x34
    const val CMD_BIND_IN = 0x35
    const val CMD_BIND_IN_SINGLE = 0x38
    const val CMD_GET_SINGLE = 0x30
    const val CMD_GET_DOUBLE = 0x31
    const val CMD_GET_SINGLE_EFFECTIVE = 0x39
    const val CMD_GET_DOUBLE_EFFECTIVE = 0x3A
    const val CMD_RESTART = 0x10
    const val CMD_SET_SECRETKEY = 0x04
    const val CMD_SET_NAME = 0x11
    const val CMD_POWERDOWN = 0xF6
    const val CMD_QUERY_DISSINFO = 0xF1

    const val TYPE_ACK_GENERIC = 0xC00D

    /** AES-128 key for whole-frame encryption; also the V120 RC4 master key. */
    private val MASTER_KEY = hex("01380B9A005B025DCD9EC3990937AAE8")

    /** Second layer on the algorithm-glucose bytes, used with a zero IV. */
    private val GLUCOSE_KEY = hex("11B8AB00014B2A5FCB91F3AA9927BFE0")

    private val ZERO_IV = ByteArray(16)

    enum class FrameCipher { PLAIN, REGISTERED }

    enum class DeviceType(val code: Int) {
        GS(1),
        KETONE(2),
        DUAL(3);

        companion object {
            fun fromCode(code: Int): DeviceType = entries.firstOrNull { it.code == code } ?: GS
        }
    }

    // ---- crypto ----

    /** AES-128 ECB used as an OFB keystream; encryption == decryption. */
    internal fun aesOfb(key: ByteArray, iv: ByteArray, input: ByteArray): ByteArray {
        require(key.size == 16 && iv.size == 16)
        val aes = Cipher.getInstance("AES/ECB/NoPadding")
        aes.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        val out = ByteArray(input.size)
        var block = iv.copyOf()
        for (i in input.indices) {
            if (i % 16 == 0) block = aes.doFinal(block)
            out[i] = (input[i].toInt() xor block[i % 16].toInt()).toByte()
        }
        return out
    }

    /** REGISTERED_V3 IV: protocol-order identity MAC (6 B) + 10 zero bytes. */
    fun registeredIv(protocolMac6: ByteArray): ByteArray {
        require(protocolMac6.size == 6)
        return protocolMac6.copyOf(16)
    }

    fun applyCipher(cipher: FrameCipher, iv: ByteArray?, plain: ByteArray): ByteArray =
        when (cipher) {
            FrameCipher.PLAIN -> plain.copyOf()
            FrameCipher.REGISTERED -> {
                require(iv != null && iv.size == 16)
                aesOfb(MASTER_KEY, iv, plain)
            }
        }

    /** Inverse of [applyCipher] with REGISTERED (parser mode 1). */
    fun decryptRegistered(raw: ByteArray, iv: ByteArray): ByteArray =
        aesOfb(MASTER_KEY, iv, raw)

    fun decryptAlgorithmGlucose(data: ByteArray): ByteArray =
        aesOfb(GLUCOSE_KEY, ZERO_IV, data)

    // ---- framing ----

    fun crc8(bytes: ByteArray, count: Int = bytes.size): Byte {
        var sum = 0
        for (i in 0 until count) sum = (sum + (bytes[i].toInt() and 0xFF)) and 0xFF
        return ((-sum) and 0xFF).toByte()
    }

    fun frame(cmd: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val len = 2 + payload.size
        require(len <= 0xFF) { "frame too long" }
        val out = ByteArray(len + 1)
        out[0] = len.toByte()
        out[1] = cmd.toByte()
        payload.copyInto(out, 2)
        out[len] = crc8(out, len)
        return out
    }

    fun isValidFrame(plain: ByteArray): Boolean =
        plain.size >= 3 && (plain[0].toInt() and 0xFF) == plain.size - 1 &&
            crc8(plain, plain.size - 1) == plain[plain.size - 1]

    // ---- registration / identity helpers (vendor Java semantics) ----

    /**
     * Replicates `sdk_register_key` derivation: RC4(master)-decrypt the hex
     * registration blob, verify the trailing ASCII app id, return the
     * 16-byte session key at plain[6..22], or null on any mismatch.
     */
    fun deriveSessionKey(registrationHex: String, appId: String): ByteArray? {
        if (appId.isEmpty()) return null
        val hex = registrationHex.uppercase(Locale.US)
        if (hex.length < 44 || hex.length % 2 != 0) return null
        val packed = try {
            ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        } catch (e: Exception) {
            return null
        }
        val plain = SibionicsProtocol.encrypt(packed)
        if (plain.size < 22) return null
        val tail = plain.drop(22).takeWhile { (it.toInt() and 0xFF) in 0x20..0x7E }
            .map { it.toInt().toChar() }.joinToString("")
        if (!tail.startsWith(appId)) return null
        return plain.copyOfRange(6, 22)
    }

    /**
     * Vendor `ug.a(userId)`: numeric user ids become a 12-byte big-endian
     * zero-padded u64; anything else becomes SHA-256(userId UTF-8)[0..12].
     * Used as the AuthId nonce and as the BindIn payload identity.
     */
    fun userIdBytes(userId: String): ByteArray {
        require(userId.isNotEmpty()) { "userId must not be empty" }
        val asLong = userId.toLongOrNull()
        if (userId.all { it.isDigit() } && asLong != null) {
            val out = ByteArray(12)
            for (i in 0 until 8) out[4 + i] = (asLong ushr ((7 - i) * 8)).toByte()
            return out
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(userId.toByteArray(Charsets.UTF_8)).copyOf(12)
    }

    /**
     * Vendor `E5.a(mac)`: strip separators, parse 12 hex chars into 6 bytes
     * in reverse (protocol) order. Invalid input yields 0xFF x 6.
     */
    fun macStringToProtocolBytes(macAddress: String): ByteArray {
        val cleaned = macAddress.replace(":", "").replace("-", "").replace(" ", "")
        if (cleaned.length != 12 || cleaned.any { it !in '0'..'9' && it.uppercaseChar() !in 'A'..'F' }) {
            return ByteArray(6) { 0xFF.toByte() }
        }
        return ByteArray(6) { i ->
            cleaned.substring((5 - i) * 2, (5 - i) * 2 + 2).toInt(16).toByte()
        }
    }

    /**
     * Vendor `C5.a(sensCode)`: 4-char sensitivity code as ASCII bytes.
     * Unlike the vendor (which silently substitutes binary zeros), invalid
     * codes return null so callers must reject them at the integration
     * boundary instead of activating with a fabricated sensitivity.
     */
    fun sensCodeBytes(code: String): ByteArray? {
        val cleaned = code.trim().replace("0x", "").replace(" ", "").uppercase(Locale.ROOT)
        if (cleaned.length != 4) return null
        if (cleaned.any { it !in '0'..'9' && it !in 'A'..'Z' }) return null
        return cleaned.toByteArray(Charsets.US_ASCII)
    }

    // ---- TX builders ----

    fun buildAuthId(
        cipher: FrameCipher, iv: ByteArray?, subarg: Int,
        macProtocol6: ByteArray, nonce12: ByteArray, sessionKey: ByteArray,
    ): ByteArray {
        require(subarg in 0..255) { "subarg out of range" }
        require(macProtocol6.size == 6 && sessionKey.size == 16 && nonce12.size == 12)
        val payload = byteArrayOf(subarg.toByte()) + macProtocol6 + sessionKey + nonce12
        return applyCipher(cipher, iv, frame(CMD_AUTH_V3, payload))
    }

    fun buildBindIn(
        cipher: FrameCipher, iv: ByteArray?, time32: Long, userIdBytes12: ByteArray,
    ): ByteArray {
        require(userIdBytes12.size == 12)
        return applyCipher(
            cipher, iv,
            frame(CMD_BIND_IN, u32Le(time32) + userIdBytes12),
        )
    }

    fun buildBindInSingleSens(
        cipher: FrameCipher, iv: ByteArray?, time32: Long,
        userIdBytes12: ByteArray, sensCode: ByteArray,
    ): ByteArray {
        require(userIdBytes12.size == 12 && sensCode.size == 4)
        return applyCipher(
            cipher, iv,
            frame(CMD_BIND_IN_SINGLE, u32Le(time32) + userIdBytes12 + sensCode),
        )
    }

    fun buildBindInDualSens(
        cipher: FrameCipher, iv: ByteArray?, time32: Long,
        userIdBytes12: ByteArray, sens1: ByteArray, sens2: ByteArray,
    ): ByteArray {
        require(userIdBytes12.size == 12 && sens1.size == 4 && sens2.size == 4)
        return applyCipher(
            cipher, iv,
            frame(CMD_BIND_IN_DUAL, u32Le(time32) + userIdBytes12 + sens1 + sens2),
        )
    }

    fun buildStop(cipher: FrameCipher, iv: ByteArray?): ByteArray =
        applyCipher(cipher, iv, frame(CMD_STOP, byteArrayOf(0)))

    fun buildSysInfoQuery(cipher: FrameCipher, iv: ByteArray?, subtype: Int): ByteArray {
        require(subtype in 0..255) { "subtype out of range" }
        return applyCipher(cipher, iv, frame(CMD_SYSINFO, byteArrayOf(subtype.toByte())))
    }

    fun buildGetSingleData(
        cipher: FrameCipher, iv: ByteArray?, effective: Boolean, start: Int, second: Int,
    ): ByteArray = buildGetData(
        cipher, iv, if (effective) CMD_GET_SINGLE_EFFECTIVE else CMD_GET_SINGLE, start, second,
    )

    fun buildGetDoubleData(
        cipher: FrameCipher, iv: ByteArray?, effective: Boolean, first: Int, second: Int,
    ): ByteArray = buildGetData(
        cipher, iv, if (effective) CMD_GET_DOUBLE_EFFECTIVE else CMD_GET_DOUBLE, first, second,
    )

    private fun buildGetData(
        cipher: FrameCipher, iv: ByteArray?, cmd: Int, first: Int, second: Int,
    ): ByteArray = applyCipher(
        cipher, iv,
        frame(cmd, u16Le(first) + u16Le(second)),
    )

    // Library-only builders (no JNI entry in the gs1pro build; format-verified).

    fun buildRestart(cipher: FrameCipher, iv: ByteArray?, arg: Int): ByteArray {
        require(arg in 0..255) { "arg out of range" }
        return applyCipher(cipher, iv, frame(CMD_RESTART, byteArrayOf(arg.toByte())))
    }

    fun buildDeviceCheck(cipher: FrameCipher, iv: ByteArray?): ByteArray =
        applyCipher(cipher, iv, frame(CMD_DEVICE_CHECK, byteArrayOf(0)))

    fun buildPowerdown(cipher: FrameCipher, iv: ByteArray?): ByteArray =
        applyCipher(cipher, iv, frame(CMD_POWERDOWN, byteArrayOf(0)))

    fun buildQueryDissinfo(cipher: FrameCipher, iv: ByteArray?): ByteArray =
        applyCipher(cipher, iv, frame(CMD_QUERY_DISSINFO, byteArrayOf(0)))

    fun buildSetSecretKey(cipher: FrameCipher, iv: ByteArray?, arg: Int, key16: ByteArray): ByteArray {
        require(arg in 0..255) { "arg out of range" }
        require(key16.size == 16)
        return applyCipher(cipher, iv, frame(CMD_SET_SECRETKEY, byteArrayOf(arg.toByte()) + key16))
    }

    fun buildSetName(cipher: FrameCipher, iv: ByteArray?, name: ByteArray): ByteArray =
        applyCipher(cipher, iv, frame(CMD_SET_NAME, byteArrayOf(name.size.toByte()) + name))

    // ---- RX parsing (mirrors sdk_spilt_data on a decrypted frame) ----

    sealed class Message {
        data class Ack(val replyType: Int, val result: Int, val errorCode: Int, val arg: Int) : Message()
        data class ActiveAck(
            val result: Int, val errorCode: Int, val itime: Int, val initTime: Int,
        ) : Message()

        data class DeviceCheck(
            val current1: Int, val temp: Int, val dump: Int, val ceVoltage: Int,
            val reVoltage: Int, val current2: Int, val result: Int, val errocode: Int,
        ) : Message()

        /** SysInfo subtype reply; [fields] keyed by vendor JSON field names. */
        data class SysInfo(val subtype: Int, val typeCode: Int, val fields: Map<String, Any>) : Message()

        data class GsRecord(
            val index: Int, val reindex: Int, val temp: Int, val dump: Int,
            val current: Int, val displayGlucose: Int, val algorithmGlucose: Int,
            val trend: Int, val presentCstate: Int, val algorithmCstate: Int,
            val tstate: Int, val dstate: Int, val algorithmReserved: Int,
            val ceVoltage: Int, val reVoltage: Int,
        )

        data class DualRecord(
            val index: Int, val reindex: Int, val temp: Int, val dump: Int,
            val current1: Int, val current2: Int,
            val displayGlucose: Int, val displayKetone: Int,
            val algorithmGlucose: Int, val algorithmKetone: Int,
            val gTrend: Int, val presentGcstate: Int, val algorithmGcstate: Int,
            val tstate: Int, val dstate: Int, val algorithmReserved1: Int,
            val kTrend: Int, val presentKcstate: Int, val algorithmKcstate: Int,
            val algorithmReserved2: Int, val ceVoltage: Int, val reVoltage: Int,
        )

        data class GlucosePage(val cmd: Int, val records: List<GsRecord>) : Message()
        data class DualPage(val cmd: Int, val records: List<DualRecord>) : Message()
    }

    data class ParseResult(val result: Int, val typeCode: Int, val message: Message?)

    private val ACK_REPLY_TYPES = mapOf(
        0x00 to 0xC001, 0x04 to 0xC005, 0x10 to 0xC011, 0x11 to 0xC012,
        0x30 to 0xC031, 0x31 to 0xC032, 0x32 to 0xC031, 0x33 to 0xC032,
        0x36 to 0xC031, 0x37 to 0xC032, 0x39 to 0xC03A, 0x3A to 0xC03B,
        0xE0 to 0xC0E1, 0xE2 to 0xC0E3,
    )

    private val ERROR_TABLES = mapOf(
        0xC011 to mapOf(4 to 2, 5 to 6),
        0xC012 to mapOf(4 to 14, 5 to 15),
        0xC031 to mapOf(4 to 2, 5 to 5, 6 to 13),
        0xC032 to mapOf(4 to 2, 5 to 5, 6 to 13),
        0xC03A to mapOf(4 to 2, 5 to 5, 6 to 13),
        0xC03B to mapOf(4 to 2, 5 to 5, 6 to 13),
        0xC0E1 to mapOf(4 to 18),
        0xC0E3 to mapOf(2 to 8, 3 to 9, 4 to 25),
    )

    fun translateError(replyType: Int, arg: Int): Int = when (replyType) {
        0xC001 -> 11
        0xC005 -> if (arg == 5) 7 else 0xFF
        else -> ERROR_TABLES[replyType]?.get(arg) ?: 0xFF
    }

    fun parseResponse(plain: ByteArray, deviceType: DeviceType = DeviceType.GS): ParseResult {
        if (plain.size < 2) return ParseResult(-3, 0, null)
        val cmd = plain[1].toInt() and 0xFF
        val preset = presetType(cmd, plain)
        if (!isValidFrame(plain)) return ParseResult(-3, preset, null)
        return when {
            cmd == CMD_SYSINFO -> parseSysInfo(plain, deviceType)
            cmd == CMD_DEVICE_CHECK -> {
                if (plain.size != 17) {
                    ParseResult(-3, 0xC035, null)
                } else {
                    ParseResult(
                        1, 0xC035,
                        Message.DeviceCheck(
                            current1 = u16(plain, 2), temp = u16(plain, 4), dump = u16(plain, 6),
                            ceVoltage = u16(plain, 8), reVoltage = u16(plain, 10),
                            current2 = u16(plain, 12), result = plain[14].toInt() and 0xFF,
                            errocode = plain[15].toInt() and 0xFF,
                        ),
                    )
                }
            }

            cmd in intArrayOf(CMD_BIND_IN_DUAL, CMD_BIND_IN, CMD_BIND_IN_SINGLE) -> {
                val typ = when (cmd) {
                    CMD_BIND_IN_DUAL -> 0xC038
                    CMD_BIND_IN_SINGLE -> 0xC045
                    else -> 0xC039
                }
                if (plain.size != 10) {
                    ParseResult(-3, typ, null)
                } else {
                    val result = plain[2].toInt() and 0xFF
                    ParseResult(
                        1, typ,
                        Message.ActiveAck(
                            result = result,
                            errorCode = if (result == 0) plain[3].toInt() and 0xFF else 0,
                            itime = i32(plain, 4),
                            initTime = plain[8].toInt() and 0xFF,
                        ),
                    )
                }
            }

            cmd == CMD_GET_DOUBLE_EFFECTIVE && plain.size > 5 -> {
                if (deviceType != DeviceType.DUAL) {
                    ParseResult(0, 0, null)
                } else {
                    parseDualPage(plain)?.let { (n, records) ->
                        ParseResult(n, 0xC136, Message.DualPage(cmd, records))
                    } ?: ParseResult(-3, 0xC136, null)
                }
            }

            cmd in intArrayOf(CMD_GET_SINGLE, 0x32, 0x36, CMD_GET_SINGLE_EFFECTIVE) && plain.size > 5 -> {
                if (deviceType == DeviceType.DUAL) {
                    ParseResult(0, 0, null)
                } else {
                    val typ = when (cmd) {
                        CMD_GET_SINGLE -> 0xC033
                        0x32 -> 0xC133
                        0x36 -> 0xC036
                        else -> 0xC135
                    }
                    parseGsPage(plain)?.let { (n, records) ->
                        ParseResult(n, typ, Message.GlucosePage(cmd, records))
                    } ?: ParseResult(-3, typ, null)
                }
            }

            cmd in ACK_REPLY_TYPES && plain.size == 5 -> {
                val rtype = ACK_REPLY_TYPES.getValue(cmd)
                val result = plain[2].toInt() and 0xFF
                val arg = plain[3].toInt() and 0xFF
                ParseResult(
                    1, TYPE_ACK_GENERIC,
                    Message.Ack(
                        replyType = rtype, result = result,
                        errorCode = if (result == 0) translateError(rtype, arg) else 0,
                        arg = arg,
                    ),
                )
            }

            else -> ParseResult(-3, preset, null)
        }
    }

    private fun presetType(cmd: Int, plain: ByteArray): Int = when {
        cmd == CMD_SYSINFO && plain.size >= 3 ->
            (0xC00B + (plain[2].toInt() and 0xFF) * 0x10).takeIf { plain[2].toInt() and 0xFF in 1..18 } ?: 0

        cmd in intArrayOf(CMD_BIND_IN_DUAL, CMD_BIND_IN, CMD_BIND_IN_SINGLE) ->
            when (cmd) {
                CMD_BIND_IN_DUAL -> 0xC038
                CMD_BIND_IN_SINGLE -> 0xC045
                else -> 0xC039
            }

        cmd == CMD_DEVICE_CHECK -> 0xC035
        cmd == CMD_GET_SINGLE && plain.size > 5 -> 0xC033
        cmd == 0x32 && plain.size > 5 -> 0xC133
        cmd == 0x36 && plain.size > 5 -> 0xC036
        cmd == CMD_GET_SINGLE_EFFECTIVE && plain.size > 5 -> 0xC135
        cmd == CMD_GET_DOUBLE_EFFECTIVE && plain.size > 5 -> 0xC136
        cmd in ACK_REPLY_TYPES -> TYPE_ACK_GENERIC
        else -> 0
    }

    /**
     * Minimum total frame size (including CRC) per SysInfo subtype, from the
     * highest field offset. Shorter frames are malformed (-3), never padded:
     * a truncated subtype-3 must not fabricate activation timestamps of 0
     * for the clock-gated activation policy.
     */
    private val SYSINFO_MIN_FRAME_SIZES = mapOf(
        1 to 8, 2 to 5, 3 to 20, 4 to 9, 5 to 20, 6 to 37, 7 to 13, 8 to 8,
        9 to 5, 10 to 5, 11 to 12, 12 to 7, 13 to 17, 14 to 29, 15 to 5,
        16 to 5, 17 to 5, 18 to 40,
    )

    private fun parseSysInfo(plain: ByteArray, deviceType: DeviceType): ParseResult {
        if (plain.size < 4) return ParseResult(-3, 0, null)
        val sub = plain[2].toInt() and 0xFF
        if (sub !in 1..18) return ParseResult(-3, 0, null)
        val typ = 0xC00B + sub * 0x10
        if (plain.size < SYSINFO_MIN_FRAME_SIZES.getValue(sub)) {
            return ParseResult(-3, typ, null)
        }
        if (sub == 11 && deviceType != DeviceType.DUAL) return ParseResult(0, typ, null)
        if (sub == 1 && deviceType == DeviceType.DUAL) return ParseResult(0, typ, null)
        val p = 3
        fun u8(o: Int) = plain[o].toInt() and 0xFF
        fun uu16(o: Int) = u16(plain, o)
        fun ccstr(off: Int, len: Int): String {
            val slice = plain.copyOfRange(off, minOf(plain.size, off + len))
            val end = slice.indexOf(0).takeIf { it >= 0 } ?: slice.size
            return slice.copyOfRange(0, end).toString(Charsets.UTF_8)
        }
        fun paddedU16(off: Int) = u16(plain, off)
        val fields: Map<String, Any> = when (sub) {
            1 -> mapOf("u16sens" to ccstr(p, 4))
            2 -> mapOf("u8activation" to u8(p))
            3 -> mapOf(
                "u16startover_time" to paddedU16(p), "iactivation_time" to i32(plain, p + 2),
                "icurrent_time" to i32(plain, p + 6), "ilast_time" to i32(plain, p + 10),
                "u16last_index" to uu16(p + 14),
            )

            4 -> mapOf(
                "u8storage_status" to u8(p), "u16storage_number" to uu16(p + 1),
                "u8config_times" to u8(p + 3), "u8key_times" to u8(p + 4),
            )

            5 -> mapOf(
                "icurrent0" to i32(plain, p), "icurrent1" to i32(plain, p + 4),
                "itemp0" to i32(plain, p + 8), "itemp1" to i32(plain, p + 12),
            )

            6 -> mapOf(
                "u8secret_key_num" to u8(p),
                "p8secret_key1" to plain.copyOfRange(p + 1, p + 17).map { it.toInt() and 0xFF },
                "p8secret_key2" to plain.copyOfRange(p + 17, p + 33).map { it.toInt() and 0xFF },
            )

            7 -> mapOf(
                "u8reset_iswatchdog" to u8(p), "u8reset_times" to u8(p + 1),
                "u8reset_synchron" to u8(p + 2), "u16reset_index" to uu16(p + 3),
                "ireset_time_stamp" to i32(plain, p + 5),
            )

            8 -> mapOf("lower" to uu16(p), "upper" to uu16(p + 2))
            9 -> mapOf("state" to u8(p))
            10 -> mapOf("state" to u8(p))
            11 -> mapOf("u16sens1" to ccstr(p, 4), "u16sens2" to ccstr(p + 4, 4))
            12 -> mapOf("day" to u8(p), "max_index" to uu16(p + 1))
            13 -> mapOf(
                "bind_state" to u8(p), "ID" to ccstr(p + 1, 12),
                "ID_raw" to plain.copyOfRange(p + 1, p + 13),
            )
            14 -> mapOf("sn_exist" to u8(p), "sn" to ccstr(p + 1, 24))
            15 -> mapOf("device_state" to u8(p))
            16 -> mapOf("OTA_times" to u8(p))
            17 -> mapOf("init_time" to u8(p))
            else -> mapOf( // 18
                "index" to u8(p), "exam_state" to u8(p + 1), "con_state" to u8(p + 2),
                "nfc_info_state" to u8(p + 3), "wname_state" to u8(p + 4),
                "wactive_state" to u8(p + 5), "is_actived" to u8(p + 6),
                "sens" to uu16(p + 7), "SN" to ccstr(p + 9, 20), "region" to ccstr(p + 30, 3),
                "usage_period" to u8(p + 33), "sn_state" to u8(p + 34),
                "region_state" to u8(p + 35),
            )
        }
        return ParseResult(1, typ, Message.SysInfo(sub, typ, fields))
    }

    private fun pageHeader(plain: ByteArray, recSize: Int): Triple<Int, Int, Int>? {
        val count = plain[2].toInt() and 0xFF
        val expectedSize = 5 + count * recSize + 3
        if (count == 0) return if (plain.size == expectedSize) Triple(0, 0, 0) else null
        if (plain.size != expectedSize) return null
        return Triple(count, u16(plain, 3), u16(plain, plain.size - 3))
    }

    private fun parseGsPage(plain: ByteArray): Pair<Int, List<Message.GsRecord>>? {
        val (count, start, trailer) = pageHeader(plain, 16) ?: return null
        val records = ArrayList<Message.GsRecord>(count)
        for (i in 0 until count) {
            val rec = plain.copyOfRange(5 + i * 16, 5 + i * 16 + 16)
            val (trend, present, algoC) = flags(rec[10])
            val fb = rec[11].toInt() and 0xFF
            records += Message.GsRecord(
                index = start + i, reindex = trailer + count - 1 - i,
                temp = u16(rec, 0), dump = u16(rec, 2), current = u16(rec, 4),
                displayGlucose = u16(rec, 6), algorithmGlucose = u16(rec, 8),
                trend = trend, presentCstate = present, algorithmCstate = algoC,
                tstate = fb and 3, dstate = (fb shr 2) and 7, algorithmReserved = fb shr 5,
                ceVoltage = u16(rec, 12), reVoltage = u16(rec, 14),
            )
        }
        return count to records
    }

    private fun parseDualPage(plain: ByteArray): Pair<Int, List<Message.DualRecord>>? {
        val (count, start, trailer) = pageHeader(plain, 24) ?: return null
        val records = ArrayList<Message.DualRecord>(count)
        for (i in 0 until count) {
            val rec = plain.copyOfRange(5 + i * 24, 5 + i * 24 + 24)
            val (gt, pg, ag) = flags(rec[14])
            val (kt, pk, ak) = flags(rec[18])
            val fb = rec[15].toInt() and 0xFF
            records += Message.DualRecord(
                index = start + i, reindex = trailer + count - 1 - i,
                temp = u16(rec, 0), dump = u16(rec, 2), current1 = u16(rec, 4),
                current2 = u16(rec, 6), displayGlucose = u16(rec, 8),
                displayKetone = u16(rec, 10), algorithmGlucose = u16(rec, 12),
                algorithmKetone = u16(rec, 16),
                gTrend = gt, presentGcstate = pg, algorithmGcstate = ag,
                tstate = fb and 3, dstate = (fb shr 2) and 7, algorithmReserved1 = fb shr 5,
                kTrend = kt, presentKcstate = pk, algorithmKcstate = ak,
                algorithmReserved2 = rec[19].toInt() and 0xFF,
                ceVoltage = u16(rec, 20), reVoltage = u16(rec, 22),
            )
        }
        return count to records
    }

    // ---- helpers ----

    private fun flags(byte: Byte): Triple<Int, Int, Int> {
        val b = byte.toInt() and 0xFF
        return Triple(b and 7, (b shr 3) and 1, b shr 4)
    }

    private fun u16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun i32(b: ByteArray, off: Int): Int {
        var v = 0
        for (i in 3 downTo 0) {
            v = (v shl 8) or (b[off + i].toInt() and 0xFF)
        }
        return v
    }

    private fun u16Le(v: Int): ByteArray {
        require(v in 0..0xFFFF) { "u16 out of range: $v" }
        return byteArrayOf(v.toByte(), (v ushr 8).toByte())
    }

    private fun u32Le(v: Long): ByteArray {
        require(v in 0..0xFFFFFFFFL) { "u32 out of range: $v" }
        return ByteArray(4) { i -> ((v ushr (i * 8)) and 0xFF).toByte() }
    }

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
