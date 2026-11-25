package tk.glucodata.drivers.futan

import android.content.Context
import android.content.SharedPreferences

object FutanPersistence {

    private const val PREFS_NAME = "tk.glucodata_futan_prefs"
    private const val KEY_SN = "futan_sn"
    private const val KEY_AUTH_KEY = "futan_auth_key_hex"
    private const val KEY_BT_ADDRESS = "futan_bt_address"
    private const val KEY_START_MS = "futan_start_ms"
    private const val KEY_LAST_INDEX = "futan_last_index"
    private const val KEY_INTERVAL_S = "futan_interval_s"
    private const val KEY_K = "futan_cal_k"
    private const val KEY_B = "futan_cal_b"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isValidSn(sn: String?): Boolean {
        val trimmed = sn?.trim().orEmpty()
        return trimmed.length == 14 && trimmed.all { it.code in 0x21..0x7E }
    }

    fun isValidAuthKeyHex(hex: String?): Boolean {
        val trimmed = hex?.trim().orEmpty()
        return trimmed.length == 16 && trimmed.all { Character.digit(it, 16) >= 0 }
    }

    fun canonicalSensorId(sn: String?): String = sn?.trim().orEmpty()

    fun getSerialNumber(context: Context): String = prefs(context).getString(KEY_SN, "") ?: ""

    fun setSerialNumber(context: Context, sn: String) {
        prefs(context).edit().putString(KEY_SN, canonicalSensorId(sn)).apply()
    }

    fun getAuthKeyHex(context: Context): String = prefs(context).getString(KEY_AUTH_KEY, "") ?: ""

    fun setAuthKeyHex(context: Context, hex: String) {
        prefs(context).edit().putString(KEY_AUTH_KEY, hex.trim()).apply()
    }

    fun getLastBtAddress(context: Context): String = prefs(context).getString(KEY_BT_ADDRESS, "") ?: ""

    fun setLastBtAddress(context: Context, address: String) {
        prefs(context).edit().putString(KEY_BT_ADDRESS, address).apply()
    }

    fun getSensorStartMs(context: Context): Long = prefs(context).getLong(KEY_START_MS, 0L)

    fun setSensorStartMs(context: Context, startMs: Long) {
        prefs(context).edit().putLong(KEY_START_MS, startMs).apply()
    }

    fun getLastIndex(context: Context): Int = prefs(context).getInt(KEY_LAST_INDEX, -1)

    fun setLastIndex(context: Context, index: Int) {
        prefs(context).edit().putInt(KEY_LAST_INDEX, index).apply()
    }

    fun getIntervalSeconds(context: Context): Int = prefs(context).getInt(KEY_INTERVAL_S, 300)

    fun getCalibrationK(context: Context): Float = prefs(context).getFloat(KEY_K, Float.NaN)

    fun getCalibrationB(context: Context): Float = prefs(context).getFloat(KEY_B, Float.NaN)

    fun setCalibration(context: Context, k: Float, b: Float) {
        if (!k.isFinite() || k <= 0f || k > 10f || !b.isFinite() || b < 0f || b > 30f) return
        prefs(context).edit().putFloat(KEY_K, k).putFloat(KEY_B, b).apply()
    }

    fun clearCalibration(context: Context) {
        prefs(context).edit().remove(KEY_K).remove(KEY_B).apply()
    }

    fun setIntervalSeconds(context: Context, seconds: Int) {
        prefs(context).edit().putInt(KEY_INTERVAL_S, seconds).apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }
}
