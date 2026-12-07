// ZikiConstants.kt — BioeCare/Ziki CGM protocol constants.
//
// The vendor APK (com.cgm.app.debug, "Glucose Assistant") ships the BioeCare CGM SDK
// (com.bioecare.cgm.sdk). Ziki patches advertise as BECGMCARE_<6 hex> and speak the
// protocol documented in docs/ziki-cgm-protocol.md.

package tk.glucodata.drivers.ziki

import java.util.Locale
import java.util.UUID

object ZikiConstants {
    const val TAG = "Ziki"

    /** Advertised name prefix, from CGMProtocolCmd.DEVICE_NAME_PREFIX. */
    const val DEVICE_NAME_PREFIX = "BECGMCARE_"

    const val SHORT_CODE_LENGTH = 6

    /** Vendor claim: one sensor session lasts 15 days. Not used to hide readings. */
    const val SENSOR_LIFETIME_DAYS = 15

    const val READING_INTERVAL_MINUTES = 1

    /** GET_FLASH_DATA answers at most this many ADC samples per request. */
    const val FLASH_CHUNK_SIZE = 100

    /** Default linear coefficients shipped in the vendor SDK (LinearRegression). */
    const val DEFAULT_K = 3.63487f
    const val DEFAULT_B = 3.15434f

    val SERVICE_UUID: UUID = UUID.fromString("8653000A-43E6-47B7-9CB0-5FC21D4AE340")
    val NOTIFY_CHARACTERISTIC_UUID: UUID = UUID.fromString("8653000B-43E6-47B7-9CB0-5FC21D4AE340")
    val WRITE_CHARACTERISTIC_UUID: UUID = UUID.fromString("8653000C-43E6-47B7-9CB0-5FC21D4AE340")

    /** Frame header used by every command and notification. */
    const val HEADER_0 = 0x8A
    const val HEADER_1 = 0xA8

    const val CMD_GET_DATA = 0x02
    const val CMD_INQ_LOCAL_DATA = 0x03
    const val CMD_GET_LOCAL_DATA = 0x04
    const val CMD_INQ_FLASH_DATA = 0x09
    const val CMD_GET_FLASH_DATA = 0x0A
    const val CMD_GET_CGM_PARA = 0x0C

    /** Minimum length of a realtime notification (header + command + 10 payload bytes). */
    const val REALTIME_FRAME_LENGTH = 14

    private val SHORT_CODE = Regex("^[0-9A-F]{6}$")

    /**
     * The vendor app accepts the code printed on the patch or encoded in the box QR
     * (DeviceCode.extractPayload): it uppercases the input and strips the
     * BECGMCARE_ prefix. Anything longer or non-hex is rejected by
     * DeviceCode.requireValidShortCode before binding.
     */
    fun normalizeSensorCode(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val upper = trimmed.uppercase(Locale.ROOT)
        val payload = if (upper.startsWith(DEVICE_NAME_PREFIX)) {
            upper.substring(DEVICE_NAME_PREFIX.length)
        } else {
            upper
        }
        return payload.takeIf { SHORT_CODE.matches(it) }
    }

    fun requireSensorCode(raw: String?): String =
        normalizeSensorCode(raw) ?: throw IllegalArgumentException("Invalid Ziki sensor code: $raw")

    /**
     * BLE names on real patches can carry trailing replacement bytes after the
     * six hex characters (a real trace showed `BECGMCARE_1214FC` plus two U+FFFD
     * chars). The vendor's own DeviceCode is stricter, but the scanner must still
     * recognize the patch by the prefix and the first six valid characters.
     */
    fun normalizeBroadcastName(name: String?): String? {
        val trimmed = name?.trim().orEmpty()
        if (!trimmed.startsWith(DEVICE_NAME_PREFIX, ignoreCase = true)) return null
        val payload = trimmed.substring(DEVICE_NAME_PREFIX.length)
        if (payload.length < SHORT_CODE_LENGTH) return null
        val code = payload.substring(0, SHORT_CODE_LENGTH).uppercase(Locale.ROOT)
        return code.takeIf { SHORT_CODE.matches(it) }
    }

    fun broadcastName(shortCode: String): String = DEVICE_NAME_PREFIX + shortCode.uppercase(Locale.ROOT)

    fun isBroadcastName(name: String?): Boolean = normalizeBroadcastName(name) != null

    /** A sensor id is the six-character patch code; the BLE name is also accepted. */
    fun codesMatch(left: String?, right: String?): Boolean {
        val a = normalizeSensorCode(left) ?: normalizeBroadcastName(left) ?: return false
        val b = normalizeSensorCode(right) ?: normalizeBroadcastName(right) ?: return false
        return a == b
    }
}
