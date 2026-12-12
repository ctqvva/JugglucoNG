package tk.glucodata.drivers.futan

import java.security.MessageDigest
import java.util.Locale
import tk.glucodata.Applic

/**
 * Redacts and aliases credential-bearing Futan identifiers before they leave the device
 * through shared logs, history exports, backups, or mirrored settings.
 *
 * For Futan QR-provisioned sensors, the first 10 hex characters of the 14-char serial
 * (and identically the 5 non-prefix bytes of the BLE MAC address) directly derive the
 * 8-byte authentication key ([FutanQrCode]). Neither may appear in cleartext logs or exports.
 */
object FutanLogRedaction {

    const val REDACTED_SERIAL = "futan:***"
    const val REDACTED_MAC = "**:**:**:**:**:**"
    const val EXPORT_ALIAS_PREFIX = "FUTAN-"
    private const val EXPORT_ALIAS_DOMAIN = "futan-export-alias-v1"
    private const val HEX_CHARS = "0123456789ABCDEF"

    @JvmStatic
    fun redactSerial(id: String?): String =
        if (id.isNullOrBlank()) "" else REDACTED_SERIAL

    @JvmStatic
    fun redactAddress(address: String?): String =
        if (address.isNullOrBlank()) "null" else REDACTED_MAC

    /**
     * Recognizes the 14-character Futan QR-provisioned serial shape whose leading 10 hex
     * characters directly derive the sensor's BLE auth key and MAC ([FutanQrCode]).
     * Works for both active and retired sensors without retaining retired credentials.
     */
    @JvmStatic
    fun isCredentialBearingSerial(id: String?): Boolean {
        val candidate = id?.trim() ?: return false
        if (!FutanPersistence.isValidSn(candidate)) return false
        return candidate.take(10).all { Character.digit(it, 16) >= 0 }
    }

    @JvmStatic
    fun isExportAlias(id: String?): Boolean {
        val candidate = id?.trim() ?: return false
        if (!candidate.startsWith(EXPORT_ALIAS_PREFIX, ignoreCase = true)) return false
        val suffix = candidate.substring(EXPORT_ALIAS_PREFIX.length)
        return suffix.length == 12 && suffix.all { Character.digit(it, 16) >= 0 }
    }

    @JvmStatic
    fun isFutanIdentifier(id: String?): Boolean {
        val candidate = id?.trim().takeIf { !it.isNullOrEmpty() } ?: return false
        if (Applic.app?.let { FutanPersistence.isActiveSensor(it, candidate) } == true) return true
        if (FutanRegistry.findDriver(candidate) != null) return true
        return isCredentialBearingSerial(candidate)
    }

    @JvmStatic
    fun redactIfFutan(id: String?): String? {
        if (id.isNullOrBlank()) return id
        return if (isFutanIdentifier(id)) REDACTED_SERIAL else id
    }

    /**
     * Deterministic, non-reversible export alias (`FUTAN-XXXXXXXXXXXX`) preserving cross-record
     * linkage across readings, calibrations, display snapshots, and journal entries without
     * exposing the credential-deriving serial prefix.
     */
    @JvmStatic
    fun exportAlias(id: String?): String {
        val canonical = id?.trim()?.uppercase(Locale.ROOT).orEmpty()
        if (canonical.isEmpty()) return ""
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$EXPORT_ALIAS_DOMAIN:$canonical".toByteArray(Charsets.UTF_8))
        val suffix = buildString(12) {
            for (i in 0 until 6) {
                val byte = digest[i].toInt()
                append(HEX_CHARS[(byte ushr 4) and 0x0F])
                append(HEX_CHARS[byte and 0x0F])
            }
        }
        return "$EXPORT_ALIAS_PREFIX$suffix"
    }

    /**
     * Replaces a Futan sensor identifier (active or retired) with its stable non-reversible
     * export alias while leaving ordinary non-Futan identifiers unchanged.
     */
    @JvmStatic
    fun exportAliasIfFutan(id: String?): String? {
        if (id.isNullOrBlank()) return id
        return if (isFutanIdentifier(id)) exportAlias(id) else id
    }
}
