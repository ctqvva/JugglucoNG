package tk.glucodata.drivers.futan

import android.content.Context
import android.content.SharedPreferences

object FutanPersistence {

    data class PendingReading(
        val sensorId: String,
        val order: Int,
        val timestampMs: Long,
        val mgdl: Float,
    )

    const val PREFS_NAME = "tk.glucodata_futan_prefs"
    private const val KEY_SN = "futan_sn"
    private const val KEY_AUTH_KEY = "futan_auth_key_hex"
    private const val KEY_BT_ADDRESS = "futan_bt_address"
    private const val KEY_START_MS = "futan_start_ms"
    private const val KEY_LAST_INDEX = "futan_last_index"
    private const val KEY_PERSISTED_ORDER = "futan_persisted_order"
    private const val KEY_INTERVAL_S = "futan_interval_s"
    private const val KEY_K = "futan_cal_k"
    private const val KEY_B = "futan_cal_b"
    private const val KEY_ALG_STATE = "futan_alg_state_v1"
    private const val KEY_ALG_STATE_SN = "futan_alg_state_sn"
    private const val KEY_PENDING_READING = "futan_pending_reading_v1"
    private const val FIELD_SEPARATOR = '\u001F'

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
        val canonical = canonicalSensorId(sn)
        val previous = getSerialNumber(context)
        if (previous.isNotBlank() && !previous.equals(canonical, ignoreCase = true)) {
            clearAlgorithmState(context)
            prefs(context).edit()
                .remove(KEY_LAST_INDEX)
                .remove(KEY_PERSISTED_ORDER)
                .remove(KEY_PENDING_READING)
                .apply()
        }
        prefs(context).edit().putString(KEY_SN, canonical).apply()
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

    /** Highest record order fed into the algorithm and durably snapshotted. */
    fun getProcessedOrder(context: Context): Int = getLastIndex(context)

    fun setProcessedOrder(context: Context, order: Int) {
        setLastIndex(context, order)
    }

    /** Highest record order whose glucose reading was persisted/published (excludes warm-up). */
    fun getPersistedOrder(context: Context): Int = prefs(context).getInt(KEY_PERSISTED_ORDER, -1)

    fun setPersistedOrder(context: Context, order: Int) {
        prefs(context).edit().putInt(KEY_PERSISTED_ORDER, order).apply()
    }

    fun getIntervalSeconds(context: Context): Int = prefs(context).getInt(KEY_INTERVAL_S, 300)

    fun getCalibrationK(context: Context): Float = prefs(context).getFloat(KEY_K, Float.NaN)

    fun getCalibrationB(context: Context): Float = prefs(context).getFloat(KEY_B, Float.NaN)

    private fun isValidCalibration(k: Float, b: Float): Boolean =
        k.isFinite() && k > 0f && k <= 10f && b.isFinite() && b >= 0f && b <= 30f

    fun setCalibration(context: Context, k: Float, b: Float) {
        if (!isValidCalibration(k, b)) return
        prefs(context).edit().putFloat(KEY_K, k).putFloat(KEY_B, b).apply()
    }

    fun setCalibration(context: Context, calibration: FutanCalibration?) {
        if (calibration == null || !isValidCalibration(calibration.k, calibration.b)) {
            clearCalibration(context)
            return
        }
        setCalibration(context, calibration.k, calibration.b)
    }

    fun setCalibrationFromSn(context: Context, sn: String) {
        setCalibration(context, FutanCalibration.fromSn(sn))
    }

    fun effectiveCalibration(context: Context): Pair<Float, Float>? {
        val k = getCalibrationK(context)
        val b = getCalibrationB(context)
        if (isValidCalibration(k, b)) return k to b
        val derived = FutanCalibration.fromSn(getSerialNumber(context)) ?: return null
        if (!isValidCalibration(derived.k, derived.b)) return null
        setCalibration(context, derived.k, derived.b)
        return derived.k to derived.b
    }

    fun clearCalibration(context: Context) {
        prefs(context).edit().remove(KEY_K).remove(KEY_B).apply()
    }

    fun saveAlgorithmState(
        context: Context,
        sn: String,
        state: FutanAlgorithmStateCodec.SavedState,
    ): Boolean =
        prefs(context).edit()
            .putString(KEY_ALG_STATE_SN, canonicalSensorId(sn))
            .putString(KEY_ALG_STATE, FutanAlgorithmStateCodec.encode(state))
            .commit()

    fun loadAlgorithmState(context: Context, sn: String): FutanAlgorithmStateCodec.SavedState? {
        val owner = prefs(context).getString(KEY_ALG_STATE_SN, "") ?: ""
        if (!owner.equals(canonicalSensorId(sn), ignoreCase = true)) return null
        val encoded = prefs(context).getString(KEY_ALG_STATE, "") ?: return null
        return FutanAlgorithmStateCodec.decode(encoded)
    }

    fun clearAlgorithmState(context: Context) {
        prefs(context).edit().remove(KEY_ALG_STATE).remove(KEY_ALG_STATE_SN).apply()
    }

    fun savePendingReading(context: Context, reading: PendingReading): Boolean {
        val fields = listOf(
            reading.sensorId,
            reading.order.toString(),
            reading.timestampMs.toString(),
            reading.mgdl.toString(),
        ).joinToString(FIELD_SEPARATOR.toString())
        return prefs(context).edit().putString(KEY_PENDING_READING, fields).commit()
    }

    fun loadPendingReading(context: Context): PendingReading? {
        val fields = prefs(context).getString(KEY_PENDING_READING, "")?.split(FIELD_SEPARATOR) ?: return null
        if (fields.size != 4) return null
        val order = fields[1].toIntOrNull() ?: return null
        val timestampMs = fields[2].toLongOrNull() ?: return null
        val mgdl = fields[3].toFloatOrNull() ?: return null
        if (!mgdl.isFinite() || mgdl <= 0f) return null
        return PendingReading(fields[0], order, timestampMs, mgdl)
    }

    fun clearPendingReading(context: Context) {
        prefs(context).edit().remove(KEY_PENDING_READING).commit()
    }

    fun setIntervalSeconds(context: Context, seconds: Int) {
        prefs(context).edit().putInt(KEY_INTERVAL_S, seconds).apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }
}
