package tk.glucodata.drivers.sibionics

import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

object SibionicsConstants {
    const val TAG = "SibionicsManaged"
    const val SENSOR_GEN = 0
    const val MGDL_PER_MMOLL = 18.0f
    const val READING_INTERVAL_MS = 60_000L
    const val DAY_MS = 24L * 60L * 60L * 1000L
    const val MAX_ALGORITHM_GLUCOSE_MMOL = 50.0f
    const val MAX_ALGORITHM_GLUCOSE_MGDL = MAX_ALGORITHM_GLUCOSE_MMOL * MGDL_PER_MMOLL
    const val DEFAULT_EXPECTED_LIFETIME_MS = 14L * DAY_MS
    const val EXTENDED_CHINESE_LIFETIME_MS = 572L * 60L * 60L * 1000L - 19L * 60L * 1000L
    const val SIBIONICS2_OFFICIAL_LIFETIME_MS = 22L * DAY_MS
    const val SIBIONICS2_EXPECTED_LIFETIME_MS = 23L * DAY_MS
    const val GS3_EXPECTED_LIFETIME_MS = DEFAULT_EXPECTED_LIFETIME_MS + 36L * 60L * 60L * 1000L

    const val MANAGED_PREFIX = "SIBI:"

    val SERVICE_FF30: UUID = UUID.fromString("0000ff30-0000-1000-8000-00805f9b34fb")
    val CHAR_NOTIFY_FF31: UUID = UUID.fromString("0000ff31-0000-1000-8000-00805f9b34fb")
    val CHAR_WRITE_FF32: UUID = UUID.fromString("0000ff32-0000-1000-8000-00805f9b34fb")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    enum class ProtocolMode {
        UNKNOWN,
        CHINESE,
        V120,
    }

    internal fun initialProtocolMode(variant: Variant, persisted: ProtocolMode): ProtocolMode =
        when {
            variant == Variant.SIBIONICS2 -> ProtocolMode.V120
            persisted != ProtocolMode.UNKNOWN -> persisted
            variant.prefersChineseProbe -> ProtocolMode.CHINESE
            else -> ProtocolMode.UNKNOWN
        }

    enum class Variant(
        val id: String,
        val legacySubtype: Int,
        val displayLabel: String,
        val appId: String,
        val registrationKeyHex: String,
        val fallbackShortCode: String,
    ) {
        EU(
            id = "eu",
            legacySubtype = 0,
            displayLabel = "Sibionics GS1 EU",
            appId = "com.sisensing.sijoy",
            registrationKeyHex = "56CE249349040C94F8B4B2375A8752D5CBE7A17814B502D9132489C0BFDFC99F0CAC670E8CBB085AF1C780B3D282E3",
            fallbackShortCode = "YMWD016F",
        ),
        HEMATONIX(
            id = "hematonix",
            legacySubtype = 1,
            displayLabel = "Hematonix",
            appId = "com.sisensing.rusibionics",
            registrationKeyHex = "60B05FEB7C0A148DEED2B3375A8754D9D0E6A5751BCE02D9132489C0BFDFC99F0CAC670E8DA7115CEACF87B7DE8FD4612E1B7638C2",
            fallbackShortCode = "YEZ1450H",
        ),
        CHINESE(
            id = "chinese",
            legacySubtype = 2,
            displayLabel = "Sibionics GS1 CN",
            appId = "com.sisensing.sisensingcgm",
            registrationKeyHex = "4E8E1CAF43051F97EEC9C1475A8752D5C387D17A65B002D9132489C0BFDFC99F0CAC670E8CBB1150E6D581B7D08FC03404052C57AD58",
            fallbackShortCode = "GEPD802J",
        ),
        SIBIONICS2(
            id = "sibionics2",
            legacySubtype = 3,
            displayLabel = "Sibionics 2",
            appId = "com.sisensing.eco",
            registrationKeyHex = "068449FA5C1B1F97EEC9C1475A8752D5C387D17A65B002D9132489C0BFDFC99F0CAC670E9AB10D62FDE0B2B1E7",
            fallbackShortCode = "0316015A",
        ),
        GS3(
            id = "gs3",
            legacySubtype = 4,
            displayLabel = "Sibionics GS3",
            appId = "com.sisensing.gs3",
            registrationKeyHex = "46C04E9267430C94F8B4B2375A8752D5CBE7A17814B502D9132489C0BFDFC99F0CAC670E98A1510AEA9186FAC6",
            fallbackShortCode = "YEZ1450H",
        ),

        /**
         * GS1 Pro sold in China: a separately registered model (国械注准20253072746) speaking the
         * AES-framed V3 protocol ([SibionicsV3Protocol]), driven by [SibionicsGs1ProBleManager].
         * It shares the CN registration blob as the first candidate (session key
         * GKSHGDU0TYA456G4); whether the firmware accepts it is unconfirmed — see
         * docs/sibionics-gs1pro-protocol.md. No legacy native subtype exists.
         */
        GS1PRO_CN(
            id = "gs1procn",
            legacySubtype = -1,
            displayLabel = "Sibionics GS1 Pro",
            appId = "com.sisensing.sisensingcgm",
            registrationKeyHex = "4E8E1CAF43051F97EEC9C1475A8752D5C387D17A65B002D9132489C0BFDFC99F0CAC670E8CBB1150E6D581B7D08FC03404052C57AD58",
            fallbackShortCode = "GEPD802J",
        ),

        /**
         * GS3 sold in China. Not the international [GS3]: it is paired with the CN app, so it
         * shares the CN registration key (session key GKSHGDU0TYA456G4), and it speaks its own
         * AES-framed protocol driven by [SibionicsGs3BleManager], not the V120 one. No legacy
         * native subtype exists for it. Kept last: sample journals store the ordinal.
         */
        GS3_CN(
            id = "gs3cn",
            legacySubtype = -1,
            displayLabel = "Sibionics GS3 CN",
            appId = "com.sisensing.sisensingcgm",
            registrationKeyHex = "4E8E1CAF43051F97EEC9C1475A8752D5C387D17A65B002D9132489C0BFDFC99F0CAC670E8CBB1150E6D581B7D08FC03404052C57AD58",
            fallbackShortCode = "GEPD802J",
        );

        /** Driven by [SibionicsGs1ProBleManager] rather than [SibionicsBleManager]. */
        val usesGs1ProProtocol: Boolean
            get() = this == GS1PRO_CN

        /** Driven by [SibionicsGs3BleManager] rather than [SibionicsBleManager]. */
        val usesGs3Protocol: Boolean
            get() = this == GS3_CN

        val prefersChineseProbe: Boolean
            get() = this == CHINESE

        val usesV116AAlgorithm: Boolean
            get() = this == EU || this == HEMATONIX || this == SIBIONICS2

        val officialLifetimeMs: Long
            get() = when (this) {
                SIBIONICS2 -> SIBIONICS2_OFFICIAL_LIFETIME_MS
                else -> DEFAULT_EXPECTED_LIFETIME_MS
            }

        val expectedLifetimeMs: Long
            get() = when (this) {
                SIBIONICS2 -> SIBIONICS2_EXPECTED_LIFETIME_MS
                GS3, GS3_CN -> GS3_EXPECTED_LIFETIME_MS
                GS1PRO_CN -> DEFAULT_EXPECTED_LIFETIME_MS
                else -> EXTENDED_CHINESE_LIFETIME_MS
            }

        companion object {
            fun fromId(raw: String?): Variant {
                val normalized = raw?.trim()?.lowercase(Locale.US).orEmpty()
                return entries.firstOrNull {
                    it.id == normalized || it.name.lowercase(Locale.US) == normalized
                } ?: EU
            }

            fun fromLegacySubtype(subtype: Int): Variant =
                entries.firstOrNull { it.legacySubtype == subtype } ?: EU
        }
    }

    fun normalizeToken(raw: String?): String =
        raw.orEmpty()
            .trim()
            .uppercase(Locale.US)
            .filter { it.isLetterOrDigit() || it == ':' || it == '-' || it == '_' }

    fun normalizeBleName(raw: String?): String =
        raw.orEmpty()
            .trim()
            .uppercase(Locale.US)
            .filter { it.isLetterOrDigit() }

    fun isSibionics2TransmitterName(raw: String?): Boolean {
        val name = normalizeBleName(raw)
        return name.length in 8..16 &&
            name.startsWith('P') &&
            name.substring(1, 4).all(Char::isDigit)
    }

    fun isValidAlgorithmGlucoseMgdl(value: Float): Boolean =
        value.isFinite() && value > 0f && value <= MAX_ALGORITHM_GLUCOSE_MGDL

    /** Matches C++ `sensornamelen` (16 chars): native `sensorlist().name` stores at most 16 bytes. */
    const val NATIVE_SENSOR_NAME_MAX_LEN = 16
    private const val NATIVE_MIRROR_HASH_LEN = 6
    private const val BASE36_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"

    /**
     * Native direct-stream shell key for [sensorId], capped to [NATIVE_SENSOR_NAME_MAX_LEN] so
     * native `findsensor()` matches `sensorlist().name` on every write instead of creating a new
     * truncated shell every minute when a `SIBI:<12+ char>` ID exceeds 16 bytes.
     *
     * For IDs longer than 16 bytes, derives a collision-resistant 16-char key (`SIBI:` + 5-char
     * serial prefix + 6-char SHA-256 base36 digest of the full serial) so distinct serials sharing
     * a prefix never share one native history, and the trailing digest avoids colliding with
     * [matchesId]'s 6-char suffix matcher.
     */
    fun nativeMirrorId(sensorId: String?): String {
        val canonical = canonicalSensorId(sensorId)
        if (canonical.length <= NATIVE_SENSOR_NAME_MAX_LEN) return canonical
        val body = stripManagedPrefix(canonical)
        val digest = MessageDigest.getInstance("SHA-256").digest(body.toByteArray(Charsets.UTF_8))
        var bits = 0L
        for (i in 0 until 6) {
            bits = (bits shl 8) or (digest[i].toLong() and 0xFFL)
        }
        val hash = CharArray(NATIVE_MIRROR_HASH_LEN)
        for (i in NATIVE_MIRROR_HASH_LEN - 1 downTo 0) {
            hash[i] = BASE36_ALPHABET[(bits % 36L).toInt()]
            bits /= 36L
        }
        val prefixLen = NATIVE_SENSOR_NAME_MAX_LEN - MANAGED_PREFIX.length - NATIVE_MIRROR_HASH_LEN
        return MANAGED_PREFIX + body.take(prefixLen) + String(hash)
    }

    fun canonicalSensorId(raw: String?): String {
        val normalized = normalizeToken(raw)
        if (normalized.isBlank()) return ""
        return if (normalized.startsWith(MANAGED_PREFIX, ignoreCase = true)) {
            MANAGED_PREFIX + normalized.removePrefix(MANAGED_PREFIX).trim()
        } else {
            MANAGED_PREFIX + normalized
        }
    }

    fun stripManagedPrefix(raw: String?): String =
        normalizeToken(raw)
            .removePrefix(MANAGED_PREFIX)
            .ifBlank { normalizeBleName(raw) }

    fun matchesId(left: String?, right: String?): Boolean {
        val a = canonicalSensorId(left).takeIf { it.isNotBlank() } ?: return false
        val b = canonicalSensorId(right).takeIf { it.isNotBlank() } ?: return false
        if (a.equals(b, ignoreCase = true)) return true
        // Native C++ `sensorlist().name` stores at most 16 bytes, so longer managed IDs mirror
        // under their deterministic hashed `nativeMirrorId(...)`. Match that exact alias without
        // conflating distinct full-length IDs.
        if ((a.length > NATIVE_SENSOR_NAME_MAX_LEN && b.equals(nativeMirrorId(a), ignoreCase = true)) ||
            (b.length > NATIVE_SENSOR_NAME_MAX_LEN && a.equals(nativeMirrorId(b), ignoreCase = true))
        ) {
            return true
        }
        val ashort = stripManagedPrefix(a)
        val bshort = stripManagedPrefix(b)
        return ashort.isNotBlank() && bshort.isNotBlank() && (
            ashort.equals(bshort, ignoreCase = true) ||
                (ashort.length >= 6 && bshort.endsWith(ashort.takeLast(6), ignoreCase = true)) ||
                (bshort.length >= 6 && ashort.endsWith(bshort.takeLast(6), ignoreCase = true))
            )
    }

    fun normalizeBleAddress(raw: String?): String? {
        val text = raw?.trim()?.uppercase(Locale.US).orEmpty()
        if (text.isBlank()) return null
        val parts = text.split(':')
        if (parts.size == 6 && parts.all { it.length == 2 && it.all(::isHexDigit) }) {
            return parts.joinToString(":")
        }
        val compact = text.filter(::isHexDigit)
        if (compact.length != 12) return null
        return compact.chunked(2).joinToString(":")
    }

    fun macBytes(raw: String?): ByteArray? {
        val address = normalizeBleAddress(raw) ?: return null
        val bytes = ByteArray(6)
        val parts = address.split(':')
        for (i in 0 until 6) {
            bytes[i] = parts[i].toInt(16).toByte()
        }
        return bytes
    }

    private fun isHexDigit(c: Char): Boolean =
        c in '0'..'9' || c in 'A'..'F' || c in 'a'..'f'
}
