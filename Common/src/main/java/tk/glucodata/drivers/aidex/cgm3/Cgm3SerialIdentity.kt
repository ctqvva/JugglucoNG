// JugglucoNG — AiDex CGM3 (G9) driver
// Cgm3SerialIdentity.kt — Transmitter identity canonicalisation and BLE name matching.
//
// G9 (CGM3) keeps its own canonical `G9-` namespace so it never collides with
// existing AiDEX X / F / LinX (`X-`) sensors while still sharing ManagedSensorUiFamily.AIDEX.

package tk.glucodata.drivers.aidex.cgm3

import java.util.Locale

object Cgm3SerialIdentity {

    const val CANONICAL_PREFIX: String = "G9-"

    private const val MIN_SERIAL_LENGTH = 8
    private const val MAX_SERIAL_LENGTH = 16

    /** Explicit CGM3 / G9 advertisement prefixes (never steals AiDEX X / F / LinX). */
    private val explicitG9Name = Regex(
        "(?:^|\\s)(?:AIDEX\\s+)?(?:G9|CGM3)\\s*[-_]?\\s*" +
            "([A-Z0-9]{$MIN_SERIAL_LENGTH,$MAX_SERIAL_LENGTH})(?=$|\\s)",
        RegexOption.IGNORE_CASE,
    )

    /** Vendor `AiDEX S` dynamic-secret family name (distinct from AiDEX F-series all-in-one). */
    private val sSeriesName = Regex(
        "(?:^|\\s)AIDEX\\s+S(?:\\s*[-_]?\\s*([A-Z0-9]{$MIN_SERIAL_LENGTH,$MAX_SERIAL_LENGTH}))?(?=$|\\s)",
        RegexOption.IGNORE_CASE,
    )

    /** Generic generation-prefixed name when user explicitly selected G9 mode. */
    private val anyPrefixedSerial = Regex(
        "(?:^|\\s)(?:AIDEX\\s+)?(?:(?:G9|CGM3)\\s*[-_]?\\s*|[A-Z]\\s*[-_]\\s*)" +
            "([A-Z0-9]{$MIN_SERIAL_LENGTH,$MAX_SERIAL_LENGTH})(?=$|\\s)",
        RegexOption.IGNORE_CASE,
    )

    fun isCgm3SensorId(sensorId: String?): Boolean {
        val trimmed = sensorId?.trim() ?: return false
        return trimmed.startsWith(CANONICAL_PREFIX, ignoreCase = true) &&
            trimmed.length > CANONICAL_PREFIX.length
    }

    /** Canonical `G9-<UPPER>` from a bare serial, prefixed ID, or advertised name. */
    fun canonicalFromSerialOrName(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (isCgm3SensorId(trimmed)) {
            return CANONICAL_PREFIX + trimmed.substring(CANONICAL_PREFIX.length).uppercase(Locale.ROOT)
        }
        explicitG9Name.find(trimmed)?.let { match ->
            return CANONICAL_PREFIX + match.groupValues[1].uppercase(Locale.ROOT)
        }
        sSeriesName.find(trimmed)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { sn ->
            return CANONICAL_PREFIX + sn.uppercase(Locale.ROOT)
        }
        anyPrefixedSerial.find(trimmed)?.let { match ->
            return CANONICAL_PREFIX + match.groupValues[1].uppercase(Locale.ROOT)
        }
        val compact = trimmed.replace(" ", "")
        if (compact.length in MIN_SERIAL_LENGTH..MAX_SERIAL_LENGTH && compact.all(Char::isLetterOrDigit)) {
            return CANONICAL_PREFIX + compact.uppercase(Locale.ROOT)
        }
        return null
    }

    /** Fallback canonical ID when a transmitter does not advertise its serial in the BLE name. */
    fun fallbackCanonicalFromAddress(address: String): String {
        val hex = address.filter(Char::isLetterOrDigit).uppercase(Locale.ROOT)
        return CANONICAL_PREFIX + hex
    }

    /** Bare transmitter serial (without `G9-` / `X-` / BLE prefix) for crypto & cloud APIs. */
    fun bareSerial(sensorIdOrName: String): String {
        val trimmed = sensorIdOrName.trim()
        if (isCgm3SensorId(trimmed)) {
            return trimmed.substring(CANONICAL_PREFIX.length).uppercase(Locale.ROOT)
        }
        if (trimmed.startsWith("X-", ignoreCase = true) && trimmed.length > 2) {
            return trimmed.substring(2).uppercase(Locale.ROOT)
        }
        canonicalFromSerialOrName(trimmed)?.let { canonical ->
            return canonical.substring(CANONICAL_PREFIX.length)
        }
        return trimmed.uppercase(Locale.ROOT)
    }

    /**
     * Conservative auto-detection for advertisements that unambiguously identify a G9/CGM3
     * transmitter. Deliberately does NOT match `AiDEX F-*` or `AiDEX X-*` so existing X/F/LinX
     * sensors stay routed to AiDexBleManager.
     */
    fun isLikelyCgm3Advertisement(rawName: String?): Boolean {
        val trimmed = rawName?.trim() ?: return false
        if (trimmed.isEmpty()) return false
        if (explicitG9Name.containsMatchIn(trimmed)) return true
        if (sSeriesName.containsMatchIn(trimmed)) return true
        val upper = trimmed.uppercase(Locale.ROOT)
        if (upper == "AIDEX G9" || upper == "AIDEX CGM3" || upper == "AIDEX S") return true
        if (Cgm3Provisioning.TEST_SECRETS.keys.any { upper.contains(it) }) return true
        return false
    }

    /**
     * Check whether a scanned device matches this G9 transmitter by address, saved name,
     * or bare serial token inside the advertised name.
     */
    fun matchesScannedDevice(
        canonicalId: String,
        knownAddress: String?,
        knownAdvertisedName: String?,
        scannedAddress: String?,
        scannedName: String?,
    ): Boolean {
        if (!knownAddress.isNullOrBlank() && !scannedAddress.isNullOrBlank() &&
            knownAddress.equals(scannedAddress, ignoreCase = true)
        ) {
            return true
        }
        val cleanScanned = scannedName?.trim().orEmpty()
        if (cleanScanned.isEmpty()) return false
        if (!knownAdvertisedName.isNullOrBlank() &&
            knownAdvertisedName.equals(cleanScanned, ignoreCase = true)
        ) {
            return true
        }
        val bare = bareSerial(canonicalId)
        if (bare.length >= MIN_SERIAL_LENGTH &&
            cleanScanned.uppercase(Locale.ROOT).contains(bare)
        ) {
            return true
        }
        return false
    }
}
