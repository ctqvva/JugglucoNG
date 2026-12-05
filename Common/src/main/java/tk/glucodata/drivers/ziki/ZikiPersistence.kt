// ZikiPersistence.kt — local record for the one active Ziki patch.
//
// The vendor app binds a patch to an account and keeps one active patch at a
// time. The open driver keeps the same shape: changing the code retires the old
// record, while an app restart restores the driver from this file.

package tk.glucodata.drivers.ziki

import android.content.Context

object ZikiPersistence {
    private const val PREFS = "ziki_cgm"
    private const val KEY_CODE = "sensor_code"
    private const val KEY_ADDRESS = "last_address"
    private const val KEY_START_MS = "start_ms"
    private const val KEY_REGISTERED_AT_MS = "registered_at_ms"
    private const val KEY_HISTORY_CURSOR = "history_cursor"
    private const val KEY_K = "calibration_k"
    private const val KEY_B = "calibration_b"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun sensorCode(context: Context): String? =
        ZikiConstants.normalizeSensorCode(prefs(context).getString(KEY_CODE, null))

    fun hasSensor(context: Context): Boolean = sensorCode(context) != null

    /**
     * Writes the active code. A different code starts a fresh history cursor,
     * address, estimated start and calibration; the previous patch's values must
     * not leak into the replacement.
     */
    fun setSensorCode(context: Context, rawCode: String) {
        val code = ZikiConstants.requireSensorCode(rawCode)
        val editor = prefs(context).edit()
        if (sensorCode(context) != code) {
            editor.putString(KEY_ADDRESS, "")
            editor.putLong(KEY_START_MS, 0L)
            editor.putInt(KEY_HISTORY_CURSOR, 0)
            editor.putLong(KEY_REGISTERED_AT_MS, System.currentTimeMillis())
            editor.remove(KEY_K)
            editor.remove(KEY_B)
        }
        editor.putString(KEY_CODE, code)
        if (prefs(context).getLong(KEY_REGISTERED_AT_MS, 0L) <= 0L) {
            editor.putLong(KEY_REGISTERED_AT_MS, System.currentTimeMillis())
        }
        editor.apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    fun lastAddress(context: Context): String =
        prefs(context).getString(KEY_ADDRESS, "").orEmpty()

    fun setLastAddress(context: Context, address: String?) {
        prefs(context).edit().putString(KEY_ADDRESS, address?.trim().orEmpty()).apply()
    }

    fun registeredAtMs(context: Context): Long =
        prefs(context).getLong(KEY_REGISTERED_AT_MS, 0L)

    fun startTimeMs(context: Context): Long =
        prefs(context).getLong(KEY_START_MS, 0L).takeIf { it > 0L }
            ?: registeredAtMs(context)

    fun setStartTimeMs(context: Context, startMs: Long) {
        if (startMs <= 0L) return
        prefs(context).edit().putLong(KEY_START_MS, startMs).apply()
    }

    /** Next flash index to fetch. Zero means "from the beginning". */
    fun historyCursor(context: Context): Int =
        prefs(context).getInt(KEY_HISTORY_CURSOR, 0).coerceAtLeast(0)

    fun setHistoryCursor(context: Context, cursor: Int) {
        prefs(context).edit().putInt(KEY_HISTORY_CURSOR, cursor.coerceAtLeast(0)).apply()
    }

    fun calibrationK(context: Context): Float =
        prefs(context).getFloat(KEY_K, ZikiConstants.DEFAULT_K)

    fun calibrationB(context: Context): Float =
        prefs(context).getFloat(KEY_B, ZikiConstants.DEFAULT_B)

    fun setCalibration(context: Context, k: Float, b: Float) {
        if (!ZikiFormula.isPlausibleCalibration(k, b)) return
        prefs(context).edit().putFloat(KEY_K, k).putFloat(KEY_B, b).apply()
    }

    /** The first flash dump also dates the sensor: newest sample is "now", one per minute. */
    fun noteHistoryWindow(context: Context, totalPoints: Int, newestAtMs: Long) {
        if (totalPoints <= 0 || newestAtMs <= 0L) return
        val start = newestAtMs -
            (totalPoints - 1).toLong() * ZikiConstants.READING_INTERVAL_MINUTES * 60_000L
        val stored = prefs(context).getLong(KEY_START_MS, 0L)
        if (stored <= 0L || kotlin.math.abs(stored - start) > 6L * 60L * 60L * 1000L) {
            setStartTimeMs(context, start)
        }
    }
}
