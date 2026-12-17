package tk.glucodata.ui

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import tk.glucodata.Applic

internal object SensorLineLabels {
    private const val KEY = "sensor_line_labels"
    private val prefs by lazy { Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE) }
    private val state by lazy { mutableStateOf(prefs.getBoolean(KEY, true)) }
    val enabled get() = state.value

    fun set(enabled: Boolean) {
        prefs.edit().putBoolean(KEY, enabled).apply()
        state.value = enabled
    }
}
