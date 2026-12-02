package tk.glucodata.drivers.futan

/**
 * The code printed on the box, read as GS1: `(01)` GTIN, `(11)` production date, `(17)` expiry,
 * `(10)` lot, `(21)` serial. The serial is the sensor's own identity — the GTIN is the same on
 * every box of the product, so it cannot stand in for one.
 */
data class FutanQrPayload(val serialNumber: String)

object FutanQrCode {
    private val fixedWidth = mapOf("01" to 14, "11" to 6, "17" to 6)

    fun parse(raw: String): FutanQrPayload? {
        val code = raw.trim()
        if (code.length < 4) return null
        var at = 0
        while (at + 2 <= code.length) {
            val ai = code.substring(at, at + 2)
            at += 2
            val width = fixedWidth[ai]
            if (width != null) {
                at = (at + width).coerceAtMost(code.length)
                continue
            }
            if (ai == "21") {
                val serial = code.substring(at).takeIf { FutanPersistence.isValidSn(it) } ?: return null
                return FutanQrPayload(serial)
            }
            if (ai == "10") {
                at = skipLot(code, at) ?: return null
                continue
            }
            return null
        }
        return null
    }

    /**
     * The lot runs until the next element, which here is `(21)`. Its own bytes may spell a
     * plausible-looking element identifier, so the next one is only believed when what follows
     * it is a serial that isValidSn accepts.
     */
    private fun skipLot(code: String, from: Int): Int? {
        var at = from
        while (at + 2 <= code.length) {
            if (code.startsWith("21", at)) {
                val serial = code.substring(at + 2)
                if (FutanPersistence.isValidSn(serial)) return at
            }
            at++
        }
        return null
    }
}
