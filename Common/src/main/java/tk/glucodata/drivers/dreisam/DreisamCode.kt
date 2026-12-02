package tk.glucodata.drivers.dreisam

object DreisamCode {
    private val NON_CODE_CHARACTERS = Regex("[^A-Za-z0-9_-]")
    private const val CODE_ALPHABET = "0123456789ABCDEFGHWJKLMNYPQRSTUV"
    private const val MAX_QR_BYTES = 20
    private const val CODE_LENGTH = 9

    fun fromQr(raw: String): String? = normalize(raw)

    fun normalize(raw: String): String? {
        val cleaned = NON_CODE_CHARACTERS.replace(raw.trim(), "")
        if (cleaned.isEmpty() || cleaned.toByteArray(Charsets.UTF_8).size > MAX_QR_BYTES) return null
        if (DreisamCalibration.fromCode(cleaned) != null) return normalizeCode(cleaned)
        for (start in cleaned.length - CODE_LENGTH downTo 0) {
            val candidate = cleaned.substring(start, start + CODE_LENGTH)
            if (DreisamCalibration.fromCode(candidate) != null) return normalizeCode(candidate)
        }
        return null
    }

    private fun normalizeCode(value: String): String =
        value.uppercase().filter { it in CODE_ALPHABET }
}
