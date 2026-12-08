package tk.glucodata.ui

import android.content.Context

/** The persisted phone theme shared by the main host and standalone dialogs. */
internal object MobileThemePreferences {
    private const val KEY = "theme_mode"

    fun read(context: Context): ThemeMode {
        val saved = preferences(context).getString(KEY, null)
        return ThemeMode.entries.firstOrNull { it.name == saved } ?: ThemeMode.SYSTEM
    }

    fun write(context: Context, mode: ThemeMode) {
        preferences(context).edit().putString(KEY, mode.name).apply()
    }

    private fun preferences(context: Context) =
        context.getSharedPreferences(context.packageName + "_preferences", Context.MODE_PRIVATE)
}
