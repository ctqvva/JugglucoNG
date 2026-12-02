// JugglucoNG — AiDex CGM3 (G9) driver
// Cgm3Persistence.kt — Persisted G9 transmitter state and Keystore-encrypted keys.
//
// Keeps transmitter metadata in its own SharedPreferences (`cgm3_sensors`)
// separate from AiDEX X (`aidex_sensors`), while falling back to
// `AiDexProvisioningStore` for CN-cloud-fetched pairing material so the existing
// Key Management screen works seamlessly for G9 transmitters too.

package tk.glucodata.drivers.aidex.cgm3

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject
import tk.glucodata.SensorIdentity
import tk.glucodata.drivers.aidex.AiDexProvisioningStore

object Cgm3Persistence {

    private const val PREFS_STATE = "cgm3_transmitter_state"
    private const val PREFS_VAULT = "cgm3_key_vault"
    private const val KEY_ALIAS = "juggluco_aidex_cgm3_vault"
    private const val KEY_SENSOR_IDS = "cgm3_sensor_ids"

    data class TransmitterRecord(
        val sensorId: String,
        val btAddress: String = "",
        val advertisedName: String = "",
        val probeSerial: String = "",
        val startTimeMs: Long = 0L,
        val lastHistoryOffset: Int = -1,
        val firmwareVersion: String = "",
        val hardwareVersion: String = "",
        val modelName: String = "",
    )

    private fun statePrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_STATE, Context.MODE_PRIVATE)

    private fun vaultPrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_VAULT, Context.MODE_PRIVATE)

    @Synchronized
    fun persistedSensorIds(context: Context): List<String> =
        runCatching {
            statePrefs(context).getStringSet(KEY_SENSOR_IDS, emptySet())
                ?.map { it.trim() }
                ?.filter { Cgm3SerialIdentity.isCgm3SensorId(it) }
                ?.distinct()
                ?.sorted()
                ?: emptyList()
        }.getOrDefault(emptyList())

    @Synchronized
    fun hasPersistedSensor(context: Context, sensorId: String): Boolean {
        val canonical = Cgm3SerialIdentity.canonicalFromSerialOrName(sensorId) ?: return false
        return persistedSensorIds(context).any { it.equals(canonical, ignoreCase = true) }
    }

    @Synchronized
    fun saveSensor(
        context: Context,
        sensorId: String,
        btAddress: String? = null,
        advertisedName: String? = null,
    ): String? {
        val canonical = Cgm3SerialIdentity.canonicalFromSerialOrName(sensorId) ?: return null
        val prefs = statePrefs(context)
        val ids = LinkedHashSet(persistedSensorIds(context))
        ids.add(canonical)
        val editor = prefs.edit().putStringSet(KEY_SENSOR_IDS, ids)
        if (!btAddress.isNullOrBlank()) {
            editor.putString(fieldKey(canonical, "addr"), btAddress.trim())
        }
        if (!advertisedName.isNullOrBlank()) {
            editor.putString(fieldKey(canonical, "adv"), advertisedName.trim())
        }
        editor.commit()
        SensorIdentity.invalidateCaches()
        return canonical
    }

    @Synchronized
    fun loadRecord(context: Context, sensorId: String): TransmitterRecord? {
        val canonical = Cgm3SerialIdentity.canonicalFromSerialOrName(sensorId) ?: return null
        val prefs = statePrefs(context)
        return TransmitterRecord(
            sensorId = canonical,
            btAddress = prefs.getString(fieldKey(canonical, "addr"), "").orEmpty(),
            advertisedName = prefs.getString(fieldKey(canonical, "adv"), "").orEmpty(),
            probeSerial = prefs.getString(fieldKey(canonical, "probe"), "").orEmpty(),
            startTimeMs = prefs.getLong(fieldKey(canonical, "start"), 0L),
            lastHistoryOffset = prefs.getInt(fieldKey(canonical, "hist"), -1),
            firmwareVersion = prefs.getString(fieldKey(canonical, "fw"), "").orEmpty(),
            hardwareVersion = prefs.getString(fieldKey(canonical, "hw"), "").orEmpty(),
            modelName = prefs.getString(fieldKey(canonical, "model"), "").orEmpty(),
        )
    }

    @Synchronized
    fun updateBtAddress(context: Context, sensorId: String, btAddress: String) {
        val canonical = Cgm3SerialIdentity.canonicalFromSerialOrName(sensorId) ?: return
        statePrefs(context).edit().putString(fieldKey(canonical, "addr"), btAddress.trim()).apply()
    }

    @Synchronized
    fun updateAdvertisedName(context: Context, sensorId: String, advertisedName: String) {
        val canonical = Cgm3SerialIdentity.canonicalFromSerialOrName(sensorId) ?: return
        if (advertisedName.isBlank()) return
        statePrefs(context).edit().putString(fieldKey(canonical, "adv"), advertisedName.trim()).apply()
    }

    @Synchronized
    fun updateProbeSerial(context: Context, sensorId: String, probeSerial: String) {
        val canonical = Cgm3SerialIdentity.canonicalFromSerialOrName(sensorId) ?: return
        if (probeSerial.isBlank()) return
        statePrefs(context).edit().putString(fieldKey(canonical, "probe"), probeSerial.trim()).apply()
    }

    @Synchronized
    fun updateStartTimeMs(context: Context, sensorId: String, startTimeMs: Long) {
        val canonical = Cgm3SerialIdentity.canonicalFromSerialOrName(sensorId) ?: return
        if (startTimeMs <= 0L) return
        statePrefs(context).edit().putLong(fieldKey(canonical, "start"), startTimeMs).apply()
    }

    @Synchronized
    fun updateLastHistoryOffset(context: Context, sensorId: String, offsetMinutes: Int) {
        val canonical = Cgm3SerialIdentity.canonicalFromSerialOrName(sensorId) ?: return
        val prefs = statePrefs(context)
        val key = fieldKey(canonical, "hist")
        val current = prefs.getInt(key, -1)
        if (offsetMinutes > current) {
            prefs.edit().putInt(key, offsetMinutes).apply()
        }
    }

    /** Reset probe-scoped history progress when a new disposable probe is detected on this transmitter. */
    @Synchronized
    fun resetProbeProgress(context: Context, sensorId: String) {
        val canonical = Cgm3SerialIdentity.canonicalFromSerialOrName(sensorId) ?: return
        statePrefs(context).edit().putInt(fieldKey(canonical, "hist"), -1).apply()
    }

    @Synchronized
    fun updateDeviceMeta(
        context: Context,
        sensorId: String,
        firmware: String = "",
        hardware: String = "",
        model: String = "",
    ) {
        val canonical = Cgm3SerialIdentity.canonicalFromSerialOrName(sensorId) ?: return
        val editor = statePrefs(context).edit()
        if (firmware.isNotBlank()) editor.putString(fieldKey(canonical, "fw"), firmware)
        if (hardware.isNotBlank()) editor.putString(fieldKey(canonical, "hw"), hardware)
        if (model.isNotBlank()) editor.putString(fieldKey(canonical, "model"), model)
        editor.apply()
    }

    @Synchronized
    fun removeSensor(context: Context, sensorId: String) {
        val canonical = Cgm3SerialIdentity.canonicalFromSerialOrName(sensorId) ?: return
        val prefs = statePrefs(context)
        val ids = LinkedHashSet(persistedSensorIds(context))
        ids.removeAll { it.equals(canonical, ignoreCase = true) }
        val editor = prefs.edit().putStringSet(KEY_SENSOR_IDS, ids)
        for (suffix in listOf("addr", "adv", "probe", "start", "hist", "fw", "hw", "model")) {
            editor.remove(fieldKey(canonical, suffix))
        }
        editor.commit()
        clearKeys(context, canonical)
        SensorIdentity.invalidateCaches()
    }

    // ---- Keystore-encrypted pairing material, PAIR key & session key ----

    @Synchronized
    fun saveTransmitterMaterial(
        context: Context,
        sensorId: String,
        secret: ByteArray,
        iv: ByteArray,
    ): Boolean {
        if (!Cgm3Provisioning.validate(secret, iv)) return false
        val bare = Cgm3SerialIdentity.bareSerial(sensorId)
        val json = Cgm3Provisioning.encodeDynamicKey(bare, secret, iv) ?: return false
        val encrypted = encrypt(json) ?: return false
        return vaultPrefs(context).edit()
            .putString(Cgm3Provisioning.storageKey(bare), encrypted)
            .commit()
    }

    /**
     * Load transmitter material (secret + IV), checking the dedicated CGM3 vault first
     * and falling back to [AiDexProvisioningStore] so keys fetched via the shared AiDEX
     * CN Cloud Key Management screen work for G9 transmitters automatically.
     */
    @Synchronized
    fun loadTransmitterMaterial(
        context: Context,
        sensorId: String,
    ): Cgm3Provisioning.TransmitterMaterial? {
        val bare = Cgm3SerialIdentity.bareSerial(sensorId)
        val encrypted = vaultPrefs(context).getString(Cgm3Provisioning.storageKey(bare), null)
        if (!encrypted.isNullOrBlank()) {
            decrypt(encrypted)?.let { json ->
                Cgm3Provisioning.decodeDynamicKey(json)?.let { return it }
            }
        }
        // Fallback to shared AiDEX CN provisioning store (keyed by bare serial).
        val shared = runCatching { AiDexProvisioningStore.loadSaved(context, bare) }.getOrNull()
        if (shared != null && Cgm3Provisioning.validate(shared.secret, shared.iv)) {
            return Cgm3Provisioning.TransmitterMaterial(bare, shared.secret, shared.iv)
        }
        return null
    }

    @Synchronized
    fun savePairKey(context: Context, sensorId: String, pairKey: ByteArray): Boolean {
        if (pairKey.size != Cgm3Provisioning.MATERIAL_SIZE) return false
        val bare = Cgm3SerialIdentity.bareSerial(sensorId)
        val encoded = Base64.getEncoder().encodeToString(pairKey)
        val encrypted = encrypt(JSONObject().put("pairKey", encoded).toString()) ?: return false
        return vaultPrefs(context).edit()
            .putString(Cgm3Provisioning.storageKey(bare) + "_pair", encrypted)
            .commit()
    }

    @Synchronized
    fun loadPairKey(context: Context, sensorId: String): ByteArray? {
        val bare = Cgm3SerialIdentity.bareSerial(sensorId)
        val encrypted = vaultPrefs(context).getString(Cgm3Provisioning.storageKey(bare) + "_pair", null)
            ?: return null
        val json = decrypt(encrypted)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        return Cgm3Provisioning.decodeMaterial(json.optString("pairKey"))
    }

    @Synchronized
    fun saveSessionKey(context: Context, sensorId: String, sessionKey: ByteArray): Boolean {
        if (!Cgm3Provisioning.validateSessionKey(sessionKey)) return false
        val bare = Cgm3SerialIdentity.bareSerial(sensorId)
        val encoded = Base64.getEncoder().encodeToString(sessionKey)
        val encrypted = encrypt(JSONObject().put("sessionKey", encoded).toString()) ?: return false
        return vaultPrefs(context).edit()
            .putString(Cgm3Provisioning.storageKey(bare) + "_sess", encrypted)
            .commit()
    }

    @Synchronized
    fun loadSessionKey(context: Context, sensorId: String): ByteArray? {
        val bare = Cgm3SerialIdentity.bareSerial(sensorId)
        val encrypted = vaultPrefs(context).getString(Cgm3Provisioning.storageKey(bare) + "_sess", null)
            ?: return null
        val json = decrypt(encrypted)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        return Cgm3Provisioning.decodeMaterial(json.optString("sessionKey"))
    }

    @Synchronized
    fun clearSessionAndPairKeys(context: Context, sensorId: String) {
        val bare = Cgm3SerialIdentity.bareSerial(sensorId)
        val base = Cgm3Provisioning.storageKey(bare)
        vaultPrefs(context).edit()
            .remove("${base}_pair")
            .remove("${base}_sess")
            .commit()
    }

    @Synchronized
    fun clearKeys(context: Context, sensorId: String) {
        val bare = Cgm3SerialIdentity.bareSerial(sensorId)
        val base = Cgm3Provisioning.storageKey(bare)
        vaultPrefs(context).edit()
            .remove(base)
            .remove("${base}_pair")
            .remove("${base}_sess")
            .commit()
    }

    private fun fieldKey(canonicalId: String, field: String): String = "${canonicalId}_$field"

    private fun encrypt(value: String): String? = runCatching {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey(), SecureRandom())
        val iv = Base64.getEncoder().encodeToString(cipher.iv)
        val ciphertext = Base64.getEncoder().encodeToString(
            cipher.doFinal(value.toByteArray(Charsets.UTF_8)),
        )
        "$iv:$ciphertext"
    }.getOrNull()

    private fun decrypt(value: String): String? = runCatching {
        val parts = value.split(':', limit = 2)
        require(parts.size == 2)
        val iv = Base64.getDecoder().decode(parts[0])
        val ciphertext = Base64.getDecoder().decode(parts[1])
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }.getOrNull()

    @Synchronized
    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }
}
