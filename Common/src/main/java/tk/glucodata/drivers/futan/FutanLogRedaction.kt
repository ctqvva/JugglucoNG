package tk.glucodata.drivers.futan

import tk.glucodata.Applic

/**
 * Redacts credential-bearing Futan identifiers before they reach shared logs.
 *
 * For Futan QR-provisioned sensors, the first 10 hex characters of the 14-char serial
 * (and identically the 5 non-prefix bytes of the BLE MAC address) directly derive the
 * 8-byte authentication key ([FutanQrCode]). Neither may appear in cleartext logs.
 */
object FutanLogRedaction {

    const val REDACTED_SERIAL = "futan:***"
    const val REDACTED_MAC = "**:**:**:**:**:**"

    @JvmStatic
    fun redactSerial(id: String?): String =
        if (id.isNullOrBlank()) "" else REDACTED_SERIAL

    @JvmStatic
    fun redactAddress(address: String?): String =
        if (address.isNullOrBlank()) "null" else REDACTED_MAC

    @JvmStatic
    fun isFutanIdentifier(id: String?): Boolean {
        val candidate = id?.trim().takeIf { !it.isNullOrEmpty() } ?: return false
        if (Applic.app?.let { FutanPersistence.isActiveSensor(it, candidate) } == true) return true
        return FutanRegistry.findDriver(candidate) != null
    }

    @JvmStatic
    fun redactIfFutan(id: String?): String? {
        if (id.isNullOrBlank()) return id
        return if (isFutanIdentifier(id)) REDACTED_SERIAL else id
    }
}
