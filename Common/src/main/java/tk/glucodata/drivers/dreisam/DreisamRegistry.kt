package tk.glucodata.drivers.dreisam

import android.content.Context
import tk.glucodata.Applic
import tk.glucodata.Natives
import tk.glucodata.SensorBluetooth
import tk.glucodata.SensorIdentity
import tk.glucodata.drivers.ManagedSensorUiSignals
import java.security.MessageDigest
import java.util.Locale

data class DreisamConfig(
    val code: String,
    val serial: String,
    val sensorId: String,
    val protocolVersion: Int,
    val algorithmKey: String,
    val enabled: Boolean = true,
) {
    val hasCalibration: Boolean get() = DreisamCalibration.fromCode(code) != null
}

object DreisamRegistry {
    private const val PREFS = "dreisam_cgm"
    private const val KEY_CODE = "code"
    private const val KEY_SERIAL = "serial"
    private const val KEY_VERSION = "protocol_version"
    private const val KEY_ALGORITHM = "algorithm_key"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_ACTIVATION = "activation_ms"
    private const val KEY_LAST_INDEX = "last_history_index"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun sensorIdFor(code: String): String {
        val normalized = DreisamCode.normalize(code) ?: code.trim().uppercase(Locale.US)
        val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
        return DreisamConstants.SENSOR_PREFIX + buildString(DreisamConstants.SENSOR_ID_LENGTH - DreisamConstants.SENSOR_PREFIX.length) {
            for (byte in digest.take(4)) {
                val value = byte.toInt() and 0xff
                if (value < 16) append('0')
                append(Integer.toHexString(value))
            }
        }
    }

    fun load(context: Context): DreisamConfig {
        val p = prefs(context)
        val code = p.getString(KEY_CODE, "").orEmpty()
        return DreisamConfig(
            code = code,
            serial = p.getString(KEY_SERIAL, "").orEmpty(),
            sensorId = sensorIdFor(code),
            protocolVersion = p.getInt(KEY_VERSION, DreisamConstants.DEFAULT_PROTOCOL_VERSION),
            algorithmKey = p.getString(KEY_ALGORITHM, "").orEmpty(),
            enabled = p.getBoolean(KEY_ENABLED, true),
        )
    }

    fun saveCode(context: Context, code: String) {
        val normalized = DreisamCode.normalize(code) ?: return
        val existing = load(context)
        if (existing.code.isNotBlank() && existing.code != normalized) {
            removeActiveSensor(context)
        } else {
            SensorBluetooth.mygatts()
                .filterIsInstance<DreisamBleManager>()
                .forEach { it.updateCode(normalized) }
        }
        prefs(context).edit().putString(KEY_CODE, normalized).apply()
        SensorIdentity.invalidateCaches()
        ManagedSensorUiSignals.markDeviceListDirty()
    }

    fun saveSerial(context: Context, serial: String) {
        prefs(context).edit().putString(KEY_SERIAL, serial.trim()).apply()
    }

    fun saveAlgorithm(context: Context, version: Int, key: String) {
        prefs(context).edit()
            .putInt(KEY_VERSION, version.coerceIn(0, 3))
            .putString(KEY_ALGORITHM, key)
            .apply()
    }

    fun activationMs(context: Context): Long = prefs(context).getLong(KEY_ACTIVATION, 0L)

    fun saveActivation(context: Context, value: Long) {
        prefs(context).edit().putLong(KEY_ACTIVATION, value).apply()
    }

    fun lastHistoryIndex(context: Context): Int = prefs(context).getInt(KEY_LAST_INDEX, 0)

    fun saveHistoryIndex(context: Context, index: Int) {
        prefs(context).edit().putInt(KEY_LAST_INDEX, index).apply()
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        SensorIdentity.invalidateCaches()
        ManagedSensorUiSignals.markDeviceListDirty()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
        SensorIdentity.invalidateCaches()
        ManagedSensorUiSignals.markDeviceListDirty()
    }

    fun removeActiveSensor(context: Context) {
        SensorBluetooth.mygatts()
            .filterIsInstance<DreisamBleManager>()
            .forEach { runCatching { it.terminateManagedSensor(false) } }
        clear(context)
    }

    fun matchesSensorId(config: DreisamConfig, sensorId: String?): Boolean {
        val raw = sensorId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return raw.equals(config.sensorId, ignoreCase = true)
    }

    fun createRestoredCallback(context: Context, sensorId: String, dataptr: Long): DreisamBleManager? {
        SensorBluetooth.mygatts().firstOrNull { callback ->
            callback is DreisamBleManager && callback.matchesManagedSensorId(sensorId)
        }?.let { return it as DreisamBleManager }
        val config = load(context)
        if (config.code.isBlank() || !matchesSensorId(config, sensorId)) return null
        return DreisamBleManager(sensorId, config.code, dataptr)
    }

    fun connectAfterSetup(context: Context) {
        if (Applic.isWearable) return
        val config = load(context)
        if (config.code.isBlank() || !config.hasCalibration) return
        val manager = synchronized(SensorBluetooth.gattcallbacks) {
            SensorBluetooth.gattcallbacks.firstOrNull { callback ->
                callback is DreisamBleManager && callback.matchesManagedSensorId(config.sensorId)
            } as? DreisamBleManager ?: createRestoredCallback(context, config.sensorId, 0L)?.also { restored ->
                SensorBluetooth.gattcallbacks.add(restored)
                Natives.setmaxsensors(SensorBluetooth.gattcallbacks.size)
            }
        } ?: return
        SensorBluetooth.ensureCurrentSensorSelection()
        ManagedSensorUiSignals.markDeviceListDirty()
        manager.connectAfterSetup()
    }

    fun persistedSensorIds(context: Context): List<String> {
        val config = load(context)
        return if (config.code.isNotBlank() && config.enabled) listOf(config.sensorId) else emptyList()
    }
}
