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

    private fun key(serial: String): String? =
        SensorIdentity.canonicalSensorId(serial)?.lowercase(Locale.ROOT)

    // Identity can change from a native alias to the full serial on later handoff.
    // Exact match wins; never guess between two full IDs with the same short alias.
    internal fun storedKey(canonical: String, candidates: Set<String>): String? {
        if (canonical in candidates) return canonical
        return candidates.filter {
            ICanHealthConstants.matchesCanonicalOrKnownNativeAlias(it, canonical) ||
                ICanHealthConstants.matchesCanonicalOrKnownNativeAlias(canonical, it)
        }.singleOrNull()
    }

    fun lookup(context: Context?, serial: String): WearICanLifecycle? = runCatching {
        val prefs = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return null
        val canonical = key(serial) ?: return null
        val key = storedKey(canonical, prefs.all.keys) ?: return null
        val fields = prefs.getString(key, null)?.split('|') ?: return null
        if (fields.size != 2) return null
        WearICanLifecycle.validated(fields[0].toLongOrNull() ?: return null, fields[1].toLongOrNull() ?: return null)
    }.getOrNull()

    fun update(context: Context?, serial: String, lifecycle: WearICanLifecycle) {
        runCatching {
            val prefs = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return
            val canonical = key(serial) ?: return
            val key = storedKey(canonical, prefs.all.keys) ?: canonical
            val encoded = "${lifecycle.startMs}|${lifecycle.expectedEndMs}"
            if (prefs.getString(key, null) != encoded) prefs.edit().putString(key, encoded).apply()
        }
    }

    fun clear(context: Context?, serial: String) {
        runCatching {
            val prefs = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return
            val canonical = key(serial) ?: return
            val key = storedKey(canonical, prefs.all.keys) ?: return
            prefs.edit().remove(key).apply()
        }
    }
}
