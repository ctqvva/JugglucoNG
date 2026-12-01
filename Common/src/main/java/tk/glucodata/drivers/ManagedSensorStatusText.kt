package tk.glucodata.drivers

import androidx.annotation.StringRes
import tk.glucodata.Applic

/**
 * A driver's status line in the app's language. These are built on the BLE thread and in JVM
 * tests, where there may be no resources; the English [fallback] stands in then, so the line
 * reads as it did before it was translated.
 *
 * Only for text a person reads. Logs and anything a driver compares stay in English.
 */
object ManagedSensorStatusText {
    @JvmStatic
    fun get(@StringRes resId: Int, fallback: String, vararg args: Any): String =
        runCatching { Applic.app?.getString(resId, *args) }.getOrNull() ?: fallback
}
