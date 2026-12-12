package tk.glucodata.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import java.util.Locale

/** Follow the app's active configuration, including a regional system locale in follow-system mode. */
@Composable
internal fun displayUiLocale(): Locale =
    LocalConfiguration.current.locales[0] ?: Locale.getDefault()

@Composable
internal fun formatUiPercent(percent: Float, fractionDigits: Int = 0): String =
    formatDisplayPercent(percent, fractionDigits, displayUiLocale())
