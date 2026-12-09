package tk.glucodata.ui

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import tk.glucodata.Applic

internal object GlucoseChartDots {
    private const val KEY = "dashboard_glucose_chart_dots"
    private const val SIZE_KEY = "dashboard_glucose_chart_dot_scale"
    private const val DEFAULT_SCALE = 1f
    val scaleRange = 0.5f..2f

    private val preferences by lazy {
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
    }
    private val state by lazy { mutableStateOf(preferences.getBoolean(KEY, false)) }
    private val scaleState by lazy {
        mutableStateOf(preferences.getFloat(SIZE_KEY, DEFAULT_SCALE).coerceIn(scaleRange))
    }
    val enabled: Boolean get() = state.value
    val scale: Float get() = scaleState.value

    fun set(enabled: Boolean) {
        preferences.edit().putBoolean(KEY, enabled).apply()
        state.value = enabled
    }

    fun setScale(scale: Float) {
        val clamped = scale.coerceIn(scaleRange)
        preferences.edit().putFloat(SIZE_KEY, clamped).apply()
        scaleState.value = clamped
    }
}
