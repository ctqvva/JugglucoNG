package tk.glucodata

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.atomic.AtomicLong
import tk.glucodata.drivers.ManagedBluetoothSensorDriver
import tk.glucodata.drivers.ManagedSensorUiSnapshot
import tk.glucodata.drivers.libre3.Libre3IdentityAdapter
import tk.glucodata.settings.KEY_SENSOR_DISPLAY_NAMES
import tk.glucodata.settings.SettingsRegistry

/**
 * Shared sensor display-name resolution for both phone and watch.
 *
 * The phone gets the source's display name from either its managed driver snapshot
 * ([ManagedSensorUiSnapshot.displayName]) or its Bluetooth callback
 * ([SuperGattCallback.mygetDeviceName]). The watch does not hold a local driver or BLE
 * callback for sensors the phone reads on its behalf (cloud followers, non-handed-off BLE
 * sensors, or a Dexcom G7 before the watch has paired it), so the phone mirrors its
 * effective sensor-name map alongside the other display preferences in [WearPrefsSync].
 * Libre 2, Libre 3 and Libre 3 Plus use their serials as display labels. The phone's
 * Sensors cards use their known model, and the watch also handles older mirrored names.
 */
object SensorDisplayName {
    private const val PREFS_NAME = SettingsRegistry.FILE
    private val MANAGED_PREFIX_REGEX = Regex("^[A-Z0-9]{2,6}:")
    private val MAC_ADDRESS_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")
    private val LIBRE3_SERIAL_REGEX = Regex("[0-9A-Z]{9}", RegexOption.IGNORE_CASE)

    private class CachedMirrored(
        val generation: Long,
        val entries: Map<String, String>,
    )

    private val cacheGeneration = AtomicLong(0L)
    private val cacheLock = Any()

    @Volatile
    private var cachedMirrored: CachedMirrored? = null

    private val pushLock = Any()

    @Volatile
    private var lastPushedWire: String? = null

    /** Strip leading managed-driver family prefixes like `SIBI:` when falling back to an id. */
    @JvmStatic
    fun stripManagedPrefix(sensorId: String): String =
        sensorId.trim().replace(MANAGED_PREFIX_REGEX, "")

    /** True when [value] is a Bluetooth MAC address placeholder rather than a device name. */
    @JvmStatic
    fun isMacAddress(value: String?): Boolean =
        value != null && MAC_ADDRESS_REGEX.matches(value.trim())

    /** Source display name from a managed driver snapshot, with a serial fallback. */
    @JvmStatic
    fun fromManagedSnapshot(snapshot: ManagedSensorUiSnapshot): String =
        usableName(snapshot.displayName) ?: snapshot.serial

    /** Source display name from a native GATT callback, with a serial fallback. */
    @JvmStatic
    fun fromCallback(callback: SuperGattCallback, fallbackSerial: String): String =
        usableName(runCatching { callback.mygetDeviceName() }.getOrNull()) ?: fallbackSerial

    /** Use the serial for Libre sensors whose model is known. */
    internal fun serialLabel(sensorType: SensorTypeName, serial: String): String? =
        when (sensorType) {
            SensorTypeName.LIBRE_2 -> serial
            SensorTypeName.LIBRE_3 -> Libre3IdentityAdapter.serialFromLegacyName(serial) ?: serial
            else -> null
        }

    internal fun managedDisplayName(snapshot: ManagedSensorUiSnapshot): String? =
        serialLabel(
            SensorTypeName.fromManagedFamily(snapshot.uiFamily, snapshot.vendorModel),
            snapshot.serial,
        ) ?: usableName(snapshot.displayName)

    /** Normalize vendor names from local BLE or an older phone's mirrored names. */
    internal fun labelForSourceName(sensorId: String, displayName: String?): String? {
        val name = usableName(displayName) ?: return null
        if (name.equals("FreeStyle Libre 3", ignoreCase = true) ||
            name.equals("FreeStyle Libre 3 Plus", ignoreCase = true)
        ) {
            val serial = serialLabel(SensorTypeName.LIBRE_3, sensorId).orEmpty()
            if (LIBRE3_SERIAL_REGEX.matches(serial)) return serial
        }
        // A Libre 2 advertises ABBOTT followed by its 11-character record alias.
        if (name.length == 17 && name.startsWith("ABBOTT", ignoreCase = true)) {
            val shortId = name.substring(6)
            if (nativeAliasMatches(sensorId, shortId)) return sensorId.takeLast(11)
        }
        return name
    }

    /**
     * Display name for [sensorId] on this device.
     *
     * Short-circuits lazily to keep UI, watch-face, and complication paths cheap:
     * skips managed snapshot construction unless a matching local managed driver is present,
     * and skips callback/mirrored lookups once a live non-MAC name is found.
     */
    @JvmStatic
    @JvmOverloads
    fun resolve(
        sensorId: String?,
        managedSnapshot: ManagedSensorUiSnapshot? = null,
    ): String {
        val raw = sensorId?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        val managedName = if (managedSnapshot != null) managedDisplayName(managedSnapshot) else localManagedDisplayName(raw)
        if (managedName != null && !isMacAddress(managedName)) {
            return managedName
        }
        val callbackName = usableName(localCallbackDeviceName(raw))
        if (callbackName != null && !isMacAddress(callbackName)) {
            return callbackName
        }
        val mirrored = if (Applic.isWearable) mirroredNames() else emptyMap()
        return resolveName(
            sensorId = raw,
            managedDisplayName = managedName,
            callbackDisplayName = callbackName,
            mirroredNames = mirrored,
        )
    }

    /**
     * Pure resolution logic, separated from Android/JNI lookups for unit testing.
     *
     * Precedence:
     * 1. Local managed driver display name, excluding raw MAC fallbacks (Anytime/MQ/iCan
     *    fall back to `mygetDeviceName()` -> MAC before the first scan).
     * 2. Local Bluetooth callback device name, excluding raw MAC fallbacks.
     * 3. Phone-mirrored display name (exact, 16<->11 native alias, [SensorIdentity.matches],
     *    or unambiguous 6-char watch native alias).
     * 4. Local MAC fallback (managed or callback), only when no mirrored name exists.
     * 5. Prefix-stripped [sensorId].
     */
    internal fun resolveName(
        sensorId: String,
        managedDisplayName: String?,
        callbackDisplayName: String?,
        mirroredNames: Map<String, String>,
        matchesId: (String, String) -> Boolean = ::matchesSensorKey,
    ): String {
        val raw = sensorId.trim()
        if (raw.isEmpty()) return ""
        val usableManaged = usableName(managedDisplayName)
        if (usableManaged != null && !isMacAddress(usableManaged)) {
            return usableManaged
        }
        val usableCallback = usableName(callbackDisplayName)
        if (usableCallback != null && !isMacAddress(usableCallback)) {
            return usableCallback
        }
        lookupMirrored(raw, mirroredNames, matchesId)?.let { return it }
        if (usableManaged != null) {
            return usableManaged
        }
        if (usableCallback != null) {
            return usableCallback
        }
        return stripManagedPrefix(raw).ifEmpty { raw }
    }

    internal fun lookupMirrored(
        sensorId: String,
        mirroredNames: Map<String, String>,
        matchesId: (String, String) -> Boolean = ::matchesSensorKey,
    ): String? {
        if (mirroredNames.isEmpty()) return null
        val target = sensorId.trim()
        if (target.isEmpty()) return null
        // Exact / case-insensitive match first.
        mirroredNames.entries
            .firstOrNull { (key, _) -> key.equals(target, ignoreCase = true) }
            ?.let { (key, name) -> labelForSourceName(key, name) }
            ?.let { return it }
        // Strong alias / SensorIdentity match (16<->11 native alias or managed identity).
        mirroredNames.entries
            .firstOrNull { (key, _) -> matchesId(key, target) }
            ?.let { (key, name) -> labelForSourceName(key, name) }
            ?.let { return it }
        // 6-char watch native alias (S6 from activeSensors on an 11-char record): only match
        // when unambiguous across the mirrored map so two sensors cannot be confused.
        val shortMatches = mirroredNames.entries.filter { (key, _) -> shortAliasMatches(key, target) }
        if (shortMatches.size == 1) {
            val (key, name) = shortMatches.single()
            return labelForSourceName(key, name)
        }
        return null
    }

    internal fun matchesSensorKey(storedKey: String, sensorId: String): Boolean {
        if (storedKey.equals(sensorId, ignoreCase = true)) return true
        if (nativeAliasMatches(storedKey, sensorId)) return true
        return runCatching { SensorIdentity.matches(storedKey, sensorId) }.getOrDefault(false)
    }

    /**
     * Native records on the phone can use a 16-char full name while the watch holds the
     * 11-char short alias (or vice versa), and native lookup only resolves short -> full.
     */
    internal fun nativeAliasMatches(left: String, right: String): Boolean {
        val a = left.trim()
        val b = right.trim()
        if (a.isEmpty() || b.isEmpty()) return false
        if (a.equals(b, ignoreCase = true)) return true
        if (a.length == 16 && b.length == 11 && a.endsWith(b, ignoreCase = true)) return true
        if (b.length == 16 && a.length == 11 && b.endsWith(a, ignoreCase = true)) return true
        return false
    }

    /**
     * Matches a 6-char watch native listing (`S6`, `name+5` of an 11-char record) against
     * an 11-char or 16-char native key.
     */
    internal fun shortAliasMatches(left: String, right: String): Boolean {
        val a = left.trim()
        val b = right.trim()
        if (a.length == 6 && (b.length == 11 || b.length == 16)) {
            return b.endsWith(a, ignoreCase = true)
        }
        if (b.length == 6 && (a.length == 11 || a.length == 16)) {
            return a.endsWith(b, ignoreCase = true)
        }
        return false
    }

    /**
     * Phone: builds the single-line escaped wire payload of active sensors' display names
     * for [WearPrefsSync]. Returns null on Wear (only the phone owns this mirror).
     */
    @JvmStatic
    fun effectiveWireValue(): String? {
        if (Applic.isWearable) return null
        return runCatching {
            val entries = collectPhoneDisplayNames()
            WearPrefsSync.escapeLine(encodeStoredMap(entries))
        }.getOrNull()
    }

    /**
     * Phone: asynchronously pushes updated display names to the watch when the effective
     * map changed (e.g. a newly paired BLE sensor just reported its advertised device name).
     *
     * Dispatched off the caller's thread so BLE scan callbacks (main looper) and
     * synchronized GATT handlers never block or hold locks across WearPrefsSync.
     */
    @JvmStatic
    fun pushIfChanged() {
        if (Applic.isWearable) return
        if (MessageSender.getMessageSender() == null) return
        val task = Runnable {
            synchronized(pushLock) {
                if (!runCatching { Applic.useWearos() }.getOrDefault(false)) return@synchronized
                if (MessageSender.getMessageSender() == null) return@synchronized
                val wire = effectiveWireValue() ?: return@synchronized
                if (wire == lastPushedWire) return@synchronized
                lastPushedWire = wire
                runCatching { WearPrefsSync.push() }
            }
        }
        runCatching { Applic.scheduler.execute(task) }
    }

    /** Called by [WearPrefsSync.apply] after updating [KEY_SENSOR_DISPLAY_NAMES]. */
    @JvmStatic
    fun invalidateCache() {
        synchronized(cacheLock) {
            cacheGeneration.incrementAndGet()
            cachedMirrored = null
        }
    }

    /** Encodes `sensorId -> displayName` as newline-separated `id|name` lines for prefs storage. */
    internal fun encodeStoredMap(entries: Map<String, String>): String =
        entries.entries.mapNotNull { (rawKey, rawName) ->
            val key = usableName(rawKey)?.takeIf { '|' !in it } ?: return@mapNotNull null
            val name = usableName(rawName) ?: return@mapNotNull null
            "$key|$name"
        }.joinToString("\n")

    /** Decodes newline-separated `id|name` lines back into a map, ignoring malformed entries. */
    internal fun decodeStoredMap(stored: String): Map<String, String> {
        if (stored.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        stored.lineSequence().forEach { line ->
            val separator = line.indexOf('|')
            if (separator <= 0 || separator >= line.lastIndex) return@forEach
            val key = usableName(line.substring(0, separator)) ?: return@forEach
            val name = usableName(line.substring(separator + 1)) ?: return@forEach
            out[key] = name
        }
        return out
    }

    private fun usableName(value: String?): String? =
        value?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) }

    /**
     * Resolves a local managed driver's display name only for a driver that actually matches
     * [sensorId], avoiding full snapshot allocation for unrelated local managed drivers.
     */
    private fun localManagedDisplayName(sensorId: String): String? = runCatching {
        for (gatt in SensorBluetooth.gattcallbacks) {
            val driver = gatt as? ManagedBluetoothSensorDriver ?: continue
            val serial = gatt.SerialNumber
            val matches = (!serial.isNullOrBlank() && matchesSensorKey(serial, sensorId)) ||
                runCatching { driver.matchesManagedSensorId(sensorId) }.getOrDefault(false)
            if (!matches) continue
            val snapshot = runCatching { driver.getManagedUiSnapshot(sensorId) }.getOrNull() ?: continue
            managedDisplayName(snapshot)?.let { return@runCatching it }
        }
        null
    }.getOrNull()

    private fun localCallbackDeviceName(sensorId: String): String? = runCatching {
        for (gatt in SensorBluetooth.gattcallbacks) {
            val serial = gatt.SerialNumber
            if (!serial.isNullOrBlank() && matchesSensorKey(serial, sensorId)) {
                return@runCatching labelForSourceName(serial, gatt.mygetDeviceName())
            }
        }
        null
    }.getOrNull()

    private fun collectPhoneDisplayNames(): Map<String, String> {
        val primary = runCatching { SensorIdentity.resolveMainSensor() }.getOrNull()
        val candidates = runCatching { NotificationMultiSensorSource.candidateSensorIds(primary) }
            .getOrDefault(emptyList())
        val distinct = SensorIdentity.distinctLogicalSensorIds(candidates)
        val out = LinkedHashMap<String, String>()
        distinct.forEach { id ->
            val canonical = runCatching { SensorIdentity.canonicalSensorId(id) }.getOrNull()
                ?.trim()?.takeIf { it.isNotEmpty() }
                ?: runCatching { SensorIdentity.resolveAppSensorId(id) }.getOrNull()
                    ?.trim()?.takeIf { it.isNotEmpty() }
                ?: id
            val managedName = localManagedDisplayName(canonical)?.takeUnless(::isMacAddress)
            val displayName = managedName
                ?: usableName(localCallbackDeviceName(canonical))?.takeUnless(::isMacAddress)
                ?: return@forEach
            out[canonical] = displayName
        }
        return out
    }

    private fun mirroredNames(): Map<String, String> = loadMirroredNames {
        Applic.app?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /**
     * Loads and caches the mirrored map from [prefsProvider].
     *
     * If [prefsProvider] returns null (app not yet initialized) or throws (e.g. Direct Boot
     * before credential-encrypted storage is unlocked), returns an empty map *without*
     * caching it so subsequent calls retry once storage is ready.
     */
    internal fun loadMirroredNames(prefsProvider: () -> SharedPreferences?): Map<String, String> {
        val generation = cacheGeneration.get()
        val existing = cachedMirrored
        if (existing != null && existing.generation == generation) {
            return existing.entries
        }
        val prefs = runCatching(prefsProvider).getOrNull() ?: return emptyMap()
        val loaded = runCatching {
            decodeStoredMap(prefs.getString(KEY_SENSOR_DISPLAY_NAMES, "").orEmpty())
        }.getOrNull() ?: return emptyMap()
        synchronized(cacheLock) {
            if (cacheGeneration.get() == generation) {
                cachedMirrored = CachedMirrored(generation, loaded)
            }
        }
        return loaded
    }
}
