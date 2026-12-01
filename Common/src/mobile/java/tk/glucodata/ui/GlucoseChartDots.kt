package tk.glucodata.ui

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import tk.glucodata.Applic

internal object GlucoseChartDots {
    private const val KEY = "dashboard_glucose_chart_dots"
    private val preferences by lazy {
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
    }
    private val state by lazy { mutableStateOf(preferences.getBoolean(KEY, false)) }
    val enabled: Boolean get() = state.value

    fun set(enabled: Boolean) {
        preferences.edit().putBoolean(KEY, enabled).apply()
        state.value = enabled
    }
}
