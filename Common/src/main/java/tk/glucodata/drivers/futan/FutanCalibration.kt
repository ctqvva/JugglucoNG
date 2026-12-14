package tk.glucodata.drivers.futan

data class FutanCalibration(
    val params: String,
    val k: Float,
    val b: Float,
) {
    companion object {
        fun fromSn(sn: String): FutanCalibration? {
            val canonical = sn.trim()
            if (canonical.length < 8) return null
            // The vendor reads the last eight characters of the serial it is given,
            // which is 14 for a typed code and 20 for the portable serial number.
            return fromParams(canonical.takeLast(8))
        }

        fun fromLongScanCode(code: String): FutanCalibration? {
            if (code.length < 16) return null
            val upper = parse(code.substring(10, 16), 32) ?: return null
            return fromParams(pad(upper.toString()))
        }

        fun fromLongSensorCode(code: String): FutanCalibration? {
            if (code.length < 16) return null
            val upper = parse(code.substring(10, 16), 32) ?: return null
            val lower = parse(code.substring(4, 10), 16) ?: return null
            return fromParams(pad((upper - lower).toString()))
        }

        private fun fromParams(params: String): FutanCalibration? {
            if (params.length < 8) return null
            val kValue = parse(params.substring(0, 4), 10) ?: return null
            val bValue = parse(params.substring(4), 10) ?: return null
            return FutanCalibration(params, (kValue * 0.001).toFloat(), (bValue * 0.001).toFloat())
        }

        private fun parse(value: String, radix: Int): Int? =
            try {
                Integer.parseInt(value, radix)
            } catch (_: NumberFormatException) {
                null
            }

        private fun pad(value: String): String =
            if (value.length >= 8) value else "0".repeat(8 - value.length) + value
    }
}
