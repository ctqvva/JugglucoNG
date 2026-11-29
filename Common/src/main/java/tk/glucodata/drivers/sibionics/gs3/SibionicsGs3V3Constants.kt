package tk.glucodata.drivers.sibionics.gs3

object SibionicsGs3V3Constants {

    private fun key(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    // Capture-verified AES-128 key; SibionicsKit Crypto/SibionicsCipher.swift:13-16.
    val TRANSPORT_KEY: ByteArray = key("01380b9a005b025dcd9ec3990937aae8")

    // Algorithm-value mask and its AES-ECB source key; SibionicsKit Protocol/SibionicsRecord.swift:22-40.
    val GLUCOSE_MASK_KEY: ByteArray = key("11b8ab00014b2a5fcb91f3aa9927bfe0")
    const val GLUCOSE_MASK: Int = 0x2CFC

    // EU/GNL per-app registration key; SibionicsKit Protocol/SibionicsProtocolVersion.swift:55-92.
    val REGISTRATION_KEY_EU: ByteArray = "THE544U0TYITE461".toByteArray(Charsets.US_ASCII)

    const val MGDL_PER_MMOLL: Double = 18.01559
    const val WARMUP_MS: Long = 60L * 60 * 1000
    const val WEAR_MS: Long = 14L * 24 * 60 * 60 * 1000

    const val CMD_AUTH: Int = 0xE2
    const val CMD_ACTIVATE: Int = 0x35
    const val CMD_INFO: Int = 0xF0
    const val CMD_HISTORY: Int = 0x39
    const val CMD_DATA_LIVE: Int = 0x32
    const val CMD_DATA_HISTORY: Int = 0x39
    const val CMD_DATA_CACHED: Int = 0x36
}
