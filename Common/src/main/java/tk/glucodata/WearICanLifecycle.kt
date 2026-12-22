package tk.glucodata

import android.content.Context
import tk.glucodata.drivers.ManagedSensorRuntime
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.icanhealth.ICanHealthConstants
import java.util.Locale

/**
 * Actual iCan activation and expected expiry, independently of the watch's poll-storage
 * origin. A fresh phone-following watch deliberately reserves only a bounded history
 * window, so that origin can be many days after activation and is never lifecycle data.
 *
 * The phone includes this small optional record on ordinary history chunks. Old peers
 * simply ignore the trailer. The watch retains the most recent valid record across
 * process restarts without touching native storage or ownership.
 */
internal data class WearICanLifecycle(val startMs: Long, val expectedEndMs: Long) {
    companion object {
        private const val DAY_MS = 86_400_000L

        fun validated(startMs: Long, expectedEndMs: Long): WearICanLifecycle? =
            if (startMs > 0L && expectedEndMs > startMs &&
                expectedEndMs - startMs <= 60L * DAY_MS
            ) WearICanLifecycle(startMs, expectedEndMs) else null
    }
}

internal object WearICanLifecycleStore {
    private const val PREFS = "wear_ican_lifecycle"

    fun phoneSnapshot(serial: String): WearICanLifecycle? {
        if (Applic.isWearable || SensorOwnershipRuntime.hasStoodDown(serial)) return null
        val managed = ManagedSensorRuntime.resolveUiSnapshot(serial, serial) ?: return null
        if (managed.uiFamily != ManagedSensorUiFamily.ICAN) return null
        return WearICanLifecycle.validated(managed.startTimeMs, managed.expectedEndMs)
    }

    // Keep the full iCan ID when known. Native lookup can resolve a short
    // suffix to the first of several matching records, which is not proof of
    // identity for lifecycle metadata.
    private fun key(serial: String): String? =
        ICanHealthConstants.canonicalSensorId(serial).lowercase(Locale.ROOT)
            .takeIf { SensorIdentity.isUsableSensorId(it) }

    private fun aliases(full: String): Set<String> = listOfNotNull(
        ICanHealthConstants.nativeShortSensorAlias(full),
        ICanHealthConstants.legacyBrokenNativeAlias(full),
    ).map { it.lowercase(Locale.ROOT) }.toSet()

    private fun matchingFullKeys(alias: String, candidates: Set<String>): List<String> =
        candidates.filter { alias in aliases(it) }

    private fun unambiguousAliasKeys(full: String, candidates: Set<String>): Set<String> =
        aliases(full).filterTo(mutableSetOf()) { alias ->
            alias in candidates && matchingFullKeys(alias, candidates + full).singleOrNull() == full
        }

    // A short exact key must never bypass the collision check. For a full ID
    // with no exact record, a legacy alias is only usable if it identifies that
    // full ID unambiguously, including any *other* stored full identities.
    internal fun storedKey(canonical: String, candidates: Set<String>): String? {
        if (aliases(canonical).isNotEmpty()) {
            return if (canonical in candidates) canonical else unambiguousAliasKeys(canonical, candidates).singleOrNull()
        }
        val fulls = matchingFullKeys(canonical, candidates)
        return when (fulls.size) {
            0 -> canonical.takeIf { it in candidates }
            1 -> fulls.single()
            else -> null
        }
    }

    private fun writeKey(canonical: String, candidates: Set<String>): String? {
        if (aliases(canonical).isNotEmpty()) return canonical
        val fulls = matchingFullKeys(canonical, candidates)
        return when (fulls.size) {
            0 -> canonical
            1 -> fulls.single()
            else -> null
        }
    }

    fun lookup(context: Context?, serial: String): WearICanLifecycle? = runCatching {
        val prefs = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return null
        val canonical = key(serial) ?: return null
        val key = storedKey(canonical, prefs.all.keys) ?: return null
        val fields = prefs.getString(key, null)?.split('|') ?: return null
        if (fields.size != 2) return null
        WearICanLifecycle.validated(fields[0].toLongOrNull() ?: return null, fields[1].toLongOrNull() ?: return null)
    }.getOrNull()

    fun update(context: Context?, serial: String, lifecycle: WearICanLifecycle): Boolean = runCatching {
        val prefs = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return false
        val canonical = key(serial) ?: return false
        val candidates = prefs.all.keys
        val key = writeKey(canonical, candidates) ?: return false
        val obsoleteAliases = unambiguousAliasKeys(key, candidates)
        val encoded = "${lifecycle.startMs}|${lifecycle.expectedEndMs}"
        if (prefs.getString(key, null) == encoded && obsoleteAliases.isEmpty()) return false
        // Promote a legacy short entry atomically, even when its value is
        // already identical, so the next full ID cannot write through it.
        val editor = prefs.edit().putString(key, encoded)
        obsoleteAliases.forEach { editor.remove(it) }
        editor.apply()
        true
    }.getOrDefault(false)

    fun clear(context: Context?, serial: String) {
        runCatching {
            val prefs = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return
            val canonical = key(serial) ?: return
            val candidates = prefs.all.keys
            val key = writeKey(canonical, candidates)
            if (key == null) {
                // Ambiguous alias: drop a stale exact alias, but neither full
                // sensor can safely be considered the one being removed.
                if (canonical in candidates) prefs.edit().remove(canonical).apply()
                return
            }
            val editor = prefs.edit().remove(key)
            unambiguousAliasKeys(key, candidates).forEach { editor.remove(it) }
            editor.apply()
        }
    }
}
