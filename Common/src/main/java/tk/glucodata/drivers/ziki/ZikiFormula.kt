// ZikiFormula.kt — vendor ADC -> electrode current -> glucose conversion.
//
// LinearRegression.adc2naBIOE() and calY() in the BioeCare SDK v1.0.5:
//   nA = ((1.8 * adc / 4096) - 0.34) * 1000 / 30 * 100
//   mmol = (nA / 100) * k - b
// The K/B pair is normally fetched from the vendor cloud after a bind; the SDK
// ships 3.63487 / 3.15434 and falls back to 1 / 0 when that fetch fails.

package tk.glucodata.drivers.ziki

object ZikiFormula {
    const val ADC_FULL_SCALE = 4096.0
    const val MGDL_PER_MMOL = 18.0182f

    fun adcToNanoAmpere(adc: Int): Float =
        (((1.8 * adc / ADC_FULL_SCALE) - 0.34) * 1000.0 / 30.0 * 100.0).toFloat()

    fun glucoseMmol(
        adc: Int,
        k: Float = ZikiConstants.DEFAULT_K,
        b: Float = ZikiConstants.DEFAULT_B,
    ): Float = ((adcToNanoAmpere(adc) / 100f) * k - b)

    fun glucoseMgdl(
        adc: Int,
        k: Float = ZikiConstants.DEFAULT_K,
        b: Float = ZikiConstants.DEFAULT_B,
    ): Float = glucoseMmol(adc, k, b) * MGDL_PER_MMOL

    /** Values the vendor UI would clamp to 1.1..33.3 mmol/L; anything else is not a reading. */
    fun isPlausibleMmol(value: Float): Boolean =
        value.isFinite() && value > 0f && value <= 40f

    fun isPlausibleCalibration(k: Float, b: Float): Boolean =
        k.isFinite() && b.isFinite() && k > 0.1f && k <= 100f && kotlin.math.abs(b) <= 100f
}
