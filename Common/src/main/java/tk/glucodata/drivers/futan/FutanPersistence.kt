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

    data class PendingCalibrationArchive(
        val sensorId: String,
        val archiveId: String,
        val cutoffMs: Long,
    )

    const val PREFS_NAME = "tk.glucodata_futan_prefs"
    /** Algorithm persistence schema version for native V2.1.16 state snapshots. */
    const val ALGORITHM_SCHEMA_VERSION = 2

    const val KEY_SN = "futan_sn"
    private const val KEY_AUTH_KEY = "futan_auth_key_hex"
    private const val KEY_BT_ADDRESS = "futan_bt_address"
    private const val KEY_START_MS = "futan_start_ms"
    private const val KEY_LAST_INDEX = "futan_last_index"
    private const val KEY_PERSISTED_ORDER = "futan_persisted_order"
    private const val KEY_INTERVAL_S = "futan_interval_s"
    private const val KEY_UPDATE_INTERVAL_S = "futan_update_interval_s"
    private const val KEY_K = "futan_cal_k"
    private const val KEY_B = "futan_cal_b"
    private const val KEY_ALG_STATE_LEGACY_V1 = "futan_alg_state_v1"
    private const val KEY_ALG_STATE = "futan_alg_state_v2"
    private const val KEY_ALG_STATE_SN = "futan_alg_state_sn"
    private const val KEY_ALG_SCHEMA_VERSION = "futan_alg_schema_version"
    private const val KEY_PENDING_READING = "futan_pending_reading_v1"
    private const val KEY_PENDING_CAL_ARCHIVE = "futan_pending_cal_archive_v1"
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

    fun isActiveSensor(context: Context, sn: String?): Boolean {
        val canonical = canonicalSensorId(sn)
        if (canonical.isBlank()) return false
        val stored = getSerialNumber(context)
        return stored.isNotBlank() && stored.equals(canonical, ignoreCase = true)
    }

    private fun canWriteForSensor(context: Context, sn: String): Boolean {
        val canonical = canonicalSensorId(sn)
        if (canonical.isBlank()) return false
        val stored = getSerialNumber(context)
        return stored.isBlank() || stored.equals(canonical, ignoreCase = true)
    }

    fun setSerialNumber(context: Context, sn: String) {
        val canonical = canonicalSensorId(sn)
        val previous = getSerialNumber(context)
        if (previous.isNotBlank() && !previous.equals(canonical, ignoreCase = true)) {
            prefs(context).edit()
                .remove(KEY_ALG_STATE)
                .remove(KEY_ALG_STATE_LEGACY_V1)
                .remove(KEY_ALG_STATE_SN)
                .remove(KEY_LAST_INDEX)
                .remove(KEY_PERSISTED_ORDER)
                .remove(KEY_PENDING_READING)
                .remove(KEY_PENDING_CAL_ARCHIVE)
                .putInt(KEY_ALG_SCHEMA_VERSION, ALGORITHM_SCHEMA_VERSION)
                .putString(KEY_SN, canonical)
                .commit()
            return
        }
        prefs(context).edit().putString(KEY_SN, canonical).apply()
    }

    fun getAuthKeyHex(context: Context): String = prefs(context).getString(KEY_AUTH_KEY, "") ?: ""

    fun getAuthKeyHex(context: Context, expectedSn: String): String =
        if (isActiveSensor(context, expectedSn)) getAuthKeyHex(context) else ""

    fun setAuthKeyHex(context: Context, hex: String) {
        prefs(context).edit().putString(KEY_AUTH_KEY, hex.trim()).apply()
    }

    fun getLastBtAddress(context: Context): String = prefs(context).getString(KEY_BT_ADDRESS, "") ?: ""

    fun getLastBtAddress(context: Context, expectedSn: String): String =
        if (isActiveSensor(context, expectedSn)) getLastBtAddress(context) else ""

    fun setLastBtAddress(context: Context, address: String) {
        prefs(context).edit().putString(KEY_BT_ADDRESS, address).apply()
    }

    fun setLastBtAddressForSensor(context: Context, expectedSn: String, address: String): Boolean {
        if (!isActiveSensor(context, expectedSn)) return false
        setLastBtAddress(context, address)
        return true
    }

    fun getSensorStartMs(context: Context): Long = prefs(context).getLong(KEY_START_MS, 0L)

    fun getSensorStartMs(context: Context, expectedSn: String): Long =
        if (isActiveSensor(context, expectedSn)) getSensorStartMs(context) else 0L

    fun setSensorStartMs(context: Context, startMs: Long) {
        prefs(context).edit().putLong(KEY_START_MS, startMs).apply()
    }

    fun setSensorStartMsForSensor(context: Context, expectedSn: String, startMs: Long): Boolean {
        if (!isActiveSensor(context, expectedSn)) return false
        setSensorStartMs(context, startMs)
        return true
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

    fun getAlgorithmSchemaVersion(context: Context): Int =
        prefs(context).getInt(KEY_ALG_SCHEMA_VERSION, 0)

    fun setAlgorithmSchemaVersion(context: Context, version: Int): Boolean =
        prefs(context).edit().putInt(KEY_ALG_SCHEMA_VERSION, version).commit()

    /**
     * Returns true when persisted Futan state originated from a pre-V2.1.16 experimental build
     * (either via in-place upgrade or legacy phone/watch handoff) and must undergo safe history
     * cleanup, calibration archiving, and full chronological reconstruction from order 0.
     */
    fun hasLegacyPreV2116State(context: Context): Boolean {
        val p = prefs(context)
        if (p.contains(KEY_ALG_STATE_LEGACY_V1)) return true
        val schema = p.getInt(KEY_ALG_SCHEMA_VERSION, 0)
        if (schema >= ALGORITHM_SCHEMA_VERSION) return false
        return p.getInt(KEY_LAST_INDEX, -1) >= 0 ||
            p.getInt(KEY_PERSISTED_ORDER, -1) >= 0 ||
            p.contains(KEY_PENDING_READING) ||
            (p.contains(KEY_ALG_STATE_SN) && !p.contains(KEY_ALG_STATE))
    }

    /**
     * Atomically clears legacy/incompatible algorithm state and cursors and stamps the current
     * schema version so chronological V2.1.16 reconstruction starts cleanly from order 0.
     */
    fun resetForAlgorithmUpgrade(
        context: Context,
        pendingArchive: PendingCalibrationArchive? = null,
        expectedSn: String? = null,
    ): Boolean {
        if (expectedSn != null && !isActiveSensor(context, expectedSn)) return false
        val editor = prefs(context).edit()
            .remove(KEY_ALG_STATE_LEGACY_V1)
            .remove(KEY_ALG_STATE)
            .remove(KEY_ALG_STATE_SN)
            .remove(KEY_PENDING_READING)
            .putInt(KEY_LAST_INDEX, -1)
            .putInt(KEY_PERSISTED_ORDER, -1)
            .putInt(KEY_ALG_SCHEMA_VERSION, ALGORITHM_SCHEMA_VERSION)
        if (pendingArchive != null) {
            editor.putString(KEY_PENDING_CAL_ARCHIVE, encodePendingArchive(pendingArchive))
        } else {
            editor.remove(KEY_PENDING_CAL_ARCHIVE)
        }
        return editor.commit()
    }

    fun loadPendingCalibrationArchive(context: Context): PendingCalibrationArchive? {
        val fields = prefs(context).getString(KEY_PENDING_CAL_ARCHIVE, "")?.split(FIELD_SEPARATOR) ?: return null
        if (fields.size != 3) return null
        val sensorId = fields[0].trim()
        val archiveId = fields[1].trim()
        val cutoffMs = fields[2].toLongOrNull() ?: return null
        if (sensorId.isEmpty() || archiveId.isEmpty() || cutoffMs <= 0L) return null
        return PendingCalibrationArchive(sensorId, archiveId, cutoffMs)
    }

    fun clearPendingCalibrationArchive(context: Context): Boolean =
        prefs(context).edit().remove(KEY_PENDING_CAL_ARCHIVE).commit()

    private fun encodePendingArchive(archive: PendingCalibrationArchive): String =
        listOf(archive.sensorId, archive.archiveId, archive.cutoffMs.toString())
            .joinToString(FIELD_SEPARATOR.toString())

    fun getIntervalSeconds(context: Context): Int = prefs(context).getInt(KEY_INTERVAL_S, 300)

    fun getUpdateInterval(context: Context): FutanUpdateInterval =
        FutanUpdateInterval.fromSeconds(
            prefs(context).getInt(KEY_UPDATE_INTERVAL_S, FutanUpdateInterval.DEFAULT_SECONDS),
        )

    fun setUpdateInterval(context: Context, interval: FutanUpdateInterval) {
        prefs(context).edit().putInt(KEY_UPDATE_INTERVAL_S, interval.seconds).apply()
    }

    fun setUpdateIntervalForSensor(
        context: Context,
        expectedSn: String,
        interval: FutanUpdateInterval,
    ): Boolean {
        if (!isActiveSensor(context, expectedSn)) return false
        setUpdateInterval(context, interval)
        return true
    }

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

    fun setCalibrationForSensor(context: Context, expectedSn: String, calibration: FutanCalibration?): Boolean {
        if (!isActiveSensor(context, expectedSn)) return false
        setCalibration(context, calibration)
        return true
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

    fun effectiveCalibration(context: Context, expectedSn: String): Pair<Float, Float>? {
        if (!isActiveSensor(context, expectedSn)) return null
        return effectiveCalibration(context)
    }

    fun clearCalibration(context: Context) {
        prefs(context).edit().remove(KEY_K).remove(KEY_B).apply()
    }

    fun saveAlgorithmState(
        context: Context,
        sn: String,
        state: FutanAlgorithmStateCodec.SavedState,
    ): Boolean {
        if (!canWriteForSensor(context, sn)) return false
        return prefs(context).edit()
            .remove(KEY_ALG_STATE_LEGACY_V1)
            .putInt(KEY_ALG_SCHEMA_VERSION, ALGORITHM_SCHEMA_VERSION)
            .putString(KEY_ALG_STATE_SN, canonicalSensorId(sn))
            .putString(KEY_ALG_STATE, FutanAlgorithmStateCodec.encode(state))
            .commit()
    }

    /**
     * Atomically commits the V2.1.16 algorithm snapshot alongside the processed/persisted cursors
     * so a crash between writes can never leave the snapshot and cursors out of sync.
     */
    fun commitProcessedStep(
        context: Context,
        sn: String,
        state: FutanAlgorithmStateCodec.SavedState,
        persistedOrder: Int? = null,
        clearPendingReading: Boolean = false,
    ): Boolean {
        if (!canWriteForSensor(context, sn)) return false
        val editor = prefs(context).edit()
            .remove(KEY_ALG_STATE_LEGACY_V1)
            .putInt(KEY_ALG_SCHEMA_VERSION, ALGORITHM_SCHEMA_VERSION)
            .putString(KEY_ALG_STATE_SN, canonicalSensorId(sn))
            .putString(KEY_ALG_STATE, FutanAlgorithmStateCodec.encode(state))
            .putInt(KEY_LAST_INDEX, state.lastOrder)
        if (persistedOrder != null) {
            editor.putInt(KEY_PERSISTED_ORDER, persistedOrder)
        }
        if (clearPendingReading) {
            editor.remove(KEY_PENDING_READING)
        }
        return editor.commit()
    }

    fun loadAlgorithmState(context: Context, sn: String): FutanAlgorithmStateCodec.SavedState? {
        val p = prefs(context)
        if (p.contains(KEY_ALG_STATE_LEGACY_V1)) return null
        val schema = p.getInt(KEY_ALG_SCHEMA_VERSION, 0)
        if (schema != 0 && schema != ALGORITHM_SCHEMA_VERSION) return null
        val owner = p.getString(KEY_ALG_STATE_SN, "") ?: ""
        if (!owner.equals(canonicalSensorId(sn), ignoreCase = true)) return null
        val encoded = p.getString(KEY_ALG_STATE, "") ?: return null
        return FutanAlgorithmStateCodec.decode(encoded)
    }

    fun clearAlgorithmState(context: Context) {
        prefs(context).edit()
            .remove(KEY_ALG_STATE)
            .remove(KEY_ALG_STATE_LEGACY_V1)
            .remove(KEY_ALG_STATE_SN)
            .commit()
    }

    fun savePendingReading(context: Context, reading: PendingReading): Boolean {
        if (!canWriteForSensor(context, reading.sensorId)) return false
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

    fun clearPendingReading(context: Context, expectedSn: String? = null) {
        if (expectedSn != null && !isActiveSensor(context, expectedSn)) return
        prefs(context).edit().remove(KEY_PENDING_READING).commit()
    }

    fun setIntervalSeconds(context: Context, seconds: Int) {
        prefs(context).edit().putInt(KEY_INTERVAL_S, seconds).apply()
    }

    fun setIntervalSecondsForSensor(context: Context, expectedSn: String, seconds: Int): Boolean {
        if (!isActiveSensor(context, expectedSn)) return false
        setIntervalSeconds(context, seconds)
        return true
    }

    fun clearForSensor(context: Context, expectedSn: String): Boolean {
        if (!isActiveSensor(context, expectedSn)) return false
        return prefs(context).edit().clear().commit()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }
}
