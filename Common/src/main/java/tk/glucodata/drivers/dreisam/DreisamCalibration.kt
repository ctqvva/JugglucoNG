package tk.glucodata.drivers.dreisam

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import kotlin.math.pow

data class DreisamCoefficients(
    val k: Float,
    val b: Float,
    val v: Float,
)

object DreisamCalibration {
    private const val ALPHABET = "0123456789ABCDEFGHWJKLMNYPQRSTUV"
    private const val POSITIVE_EXPONENTS = "0123456789ABCDEF"
    private const val NEGATIVE_EXPONENTS = "GHWJKLMNYPQRSTUV"

    fun fromCode(code: String): DreisamCoefficients? {
        val filtered = code.uppercase(Locale.US).filter { it in ALPHABET }
        if (filtered.length != 9) return null
        val k = group(filtered.substring(0, 3)) ?: return null
        val b = group(filtered.substring(3, 6)) ?: return null
        val v = group(filtered.substring(6, 9)) ?: return null
        return DreisamCoefficients(k, b, v)
    }

    private fun group(value: String): Float? {
        val exponentChar = value[0]
        val mantissa = base32(value.substring(1, 3)) ?: return null
        val exponent: Int
        val negative: Boolean
        val positiveIndex = POSITIVE_EXPONENTS.indexOf(exponentChar)
        if (positiveIndex >= 0) {
            exponent = positiveIndex
            negative = false
        } else {
            val index = NEGATIVE_EXPONENTS.indexOf(exponentChar)
            if (index < 0) return null
            exponent = index
            negative = true
        }
        val result = mantissa / 10.0.pow(exponent.toDouble()) * if (negative) -1.0 else 1.0
        return BigDecimal.valueOf(result).setScale(2, RoundingMode.HALF_UP).toFloat()
    }

    private fun base32(value: String): Int? {
        if (value.length != 2) return null
        var result = 0
        for (char in value) {
            val index = ALPHABET.indexOf(char)
            if (index < 0) return null
            result = result * 32 + index
        }
        return result
    }

    fun glucose(raw: Int, coefficients: DreisamCoefficients): Float {
        val x = raw / 100.0
        val value = coefficients.k * x * x + coefficients.b * x + coefficients.v
        val rounded = BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).toFloat()
        return rounded.coerceIn(DreisamConstants.MIN_GLUCOSE, DreisamConstants.MAX_GLUCOSE)
    }
}
