package tk.glucodata.ui.util

import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Human-readable dates and times, not analytical chart axes or machine-readable timestamps.
 * A null clock preference requests a date-only label; an empty date skeleton requests a clock.
 */
internal fun createDisplayDateFormat(
    dateSkeleton: String,
    use24Hour: Boolean?,
    locale: Locale = Locale.getDefault(),
    timeZone: TimeZone = TimeZone.getDefault(),
): SimpleDateFormat {
    val clockSkeleton = when (use24Hour) {
        true -> "Hm"
        false -> "hm"
        null -> ""
    }
    val pattern = DateFormat.getBestDateTimePattern(locale, dateSkeleton + clockSkeleton)
    return SimpleDateFormat(pattern, locale).apply { this.timeZone = timeZone }
}

@Composable
internal fun rememberDisplayDateFormat(
    dateSkeleton: String = "MMMd",
    includeTime: Boolean = true,
): SimpleDateFormat {
    val configuration = LocalConfiguration.current
    val context = LocalContext.current
    val locale = configuration.locales[0] ?: Locale.getDefault()
    val timeZone = TimeZone.getDefault()
    val use24Hour = if (includeTime) DateFormat.is24HourFormat(context) else null
    return remember(configuration, dateSkeleton, use24Hour, locale, timeZone) {
        createDisplayDateFormat(dateSkeleton, use24Hour, locale, timeZone)
    }
}
