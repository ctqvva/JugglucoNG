// ZikiPersistence.kt — local record for the one active Ziki patch.
//
// The vendor app binds a patch to an account and keeps one active patch at a
// time. The open driver keeps the same shape: changing the code retires the old
// record, while an app restart restores the driver from this file.

package tk.glucodata.drivers.ziki

import android.content.Context
import tk.glucodata.Log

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

    private fun owns(context: Context, expectedCode: String?): Boolean =
        expectedCode == null || sensorCode(context)?.equals(expectedCode, ignoreCase = true) == true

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

    fun setLastAddress(context: Context, address: String?, expectedCode: String? = null) {
        if (!owns(context, expectedCode)) return
        prefs(context).edit().putString(KEY_ADDRESS, address?.trim().orEmpty()).apply()
    }

    fun registeredAtMs(context: Context): Long =
        prefs(context).getLong(KEY_REGISTERED_AT_MS, 0L)

    fun startTimeMs(context: Context): Long {
        val stored = prefs(context).getLong(KEY_START_MS, 0L).takeIf { it > 0L }
        val registered = registeredAtMs(context)
        val candidate = stored ?: registered
        if (candidate > 0L) return candidate
        // Nothing learned yet: registration is the best first guess, and the next
        // flash/live estimate replaces it.
        return registered
    }

    /** Next flash index to fetch. Zero means "from the beginning". */
    fun historyCursor(context: Context): Int =
        prefs(context).getInt(KEY_HISTORY_CURSOR, 0).coerceAtLeast(0)

    fun setHistoryCursor(context: Context, cursor: Int, expectedCode: String? = null) {
        if (!owns(context, expectedCode)) return
        prefs(context).edit().putInt(KEY_HISTORY_CURSOR, cursor.coerceAtLeast(0)).apply()
    }

    fun calibrationK(context: Context): Float =
        prefs(context).getFloat(KEY_K, ZikiConstants.DEFAULT_K)

    fun calibrationB(context: Context): Float =
        prefs(context).getFloat(KEY_B, ZikiConstants.DEFAULT_B)

    fun setCalibration(context: Context, k: Float, b: Float, expectedCode: String? = null) {
        if (!owns(context, expectedCode)) return
        if (!ZikiFormula.isPlausibleCalibration(k, b)) return
        prefs(context).edit().putFloat(KEY_K, k).putFloat(KEY_B, b).apply()
    }

    fun resetCalibration(context: Context, expectedCode: String? = null) {
        if (!owns(context, expectedCode)) return
        prefs(context).edit().remove(KEY_K).remove(KEY_B).apply()
    }

    /** The first flash dump also dates the sensor: newest sample is "now", one per minute. */
    fun noteHistoryWindow(
        context: Context,
        totalPoints: Int,
        newestAtMs: Long,
        expectedCode: String? = null,
    ): Boolean {
        if (!owns(context, expectedCode)) return false
        if (totalPoints <= 0 || newestAtMs <= 0L) return false
        val candidate = newestAtMs -
            (totalPoints - 1).toLong() * ZikiConstants.READING_INTERVAL_MINUTES * 60_000L
        return recordStart(context, candidate, "flash total=$totalPoints newest=$newestAtMs", expectedCode)
    }

    /**
     * The live index is the active session's sample counter. Flash memory can also
     * contain factory/pre-activation samples, so a count-only estimate may be far
     * too old. A later, plausible live estimate wins; an estimate older than the
     * patch's rated 15 days (or older than registration minus that window) is
     * discarded rather than shown as the start date.
     */
    fun noteLiveWindow(
        context: Context,
        index: Int,
        atMs: Long,
        expectedCode: String? = null,
    ): Boolean {
        if (!owns(context, expectedCode)) return false
        if (index < 0 || atMs <= 0L) return false
        val candidate = atMs - index.toLong() * ZikiConstants.READING_INTERVAL_MINUTES * 60_000L
        val stored = prefs(context).getLong(KEY_START_MS, 0L)
        val selected = ZikiStartPolicy.selectStartMs(
            storedStartMs = stored,
            candidateMs = candidate,
            nowMs = atMs,
            fromLiveIndex = true,
        )
        if (selected == null) {
            Log.i(
                "ZikiPersistence",
                "Ignoring live index=$index at=$atMs start=$candidate (stored=$stored): implausible",
            )
            return false
        }
        prefs(context).edit().putLong(KEY_START_MS, selected).apply()
        Log.i("ZikiPersistence", "Start updated from live index=$index: $selected (previous=$stored)")
        return true
    }

    private fun recordStart(
        context: Context,
        candidate: Long,
        source: String,
        expectedCode: String? = null,
    ): Boolean {
        if (!owns(context, expectedCode)) return false
        if (candidate <= 0L) return false
        val stored = prefs(context).getLong(KEY_START_MS, 0L)
        val selected = ZikiStartPolicy.selectStartMs(
            storedStartMs = stored,
            candidateMs = candidate,
            nowMs = System.currentTimeMillis(),
        )
        if (selected == null) {
            Log.i(
                "ZikiPersistence",
                "Ignoring $source start=$candidate (stored=$stored): implausible or older than stored",
            )
            return false
        }
        prefs(context).edit().putLong(KEY_START_MS, selected).apply()
        Log.i("ZikiPersistence", "Start updated from $source: $selected (previous=$stored)")
        return true
    }
}
