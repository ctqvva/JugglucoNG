package tk.glucodata.ui.util

import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import java.util.Locale

/** Display-only duration labels. Preserve caller-selected units and all supplied counts. */
internal fun formatDisplayDurationHours(hours: Int, splitDays: Boolean, locale: Locale): String {
    val formatter = MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.WIDE)
    return if (splitDays) {
        formatter.formatMeasures(Measure(hours / 24, MeasureUnit.DAY), Measure(hours % 24, MeasureUnit.HOUR))
    } else {
        formatter.formatMeasures(Measure(hours, MeasureUnit.HOUR))
    }
}

internal fun formatDisplayDurationDays(days: Int, locale: Locale): String =
    MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.WIDE)
        .formatMeasures(Measure(days, MeasureUnit.DAY))

@Composable
internal fun rememberDisplayDurationHours(hours: Int, splitDays: Boolean): String {
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    return remember(hours, splitDays, locale) { formatDisplayDurationHours(hours, splitDays, locale) }
}

@Composable
internal fun rememberDisplayDurationDays(days: Int): String {
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    return remember(days, locale) { formatDisplayDurationDays(days, locale) }
}
