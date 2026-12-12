package tk.glucodata.ui.util

import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Locale

/**
 * User-facing percentages expressed in percentage units (92.5 means 92.5%, not 0.925).
 * Use the entire locale pattern, including spacing, digit shapes and symbol placement.
 * HALF_UP retains the rounding of the old printf-based labels at exact ties.
 * Do not use this for wire formats, persistence or protocol fields.
 */
internal fun formatDisplayPercent(
    percent: Float,
    fractionDigits: Int = 0,
    locale: Locale = Locale.getDefault(),
): String = NumberFormat.getPercentInstance(locale).apply {
    minimumFractionDigits = fractionDigits
    maximumFractionDigits = fractionDigits
    roundingMode = RoundingMode.HALF_UP
}.format(percent / 100.0)
