package tk.glucodata

import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.*
import org.junit.Test

class WearICanLifecycleStoreTests {
    private val full1 = "12345abcdef12345"
    private val full2 = "67890abcdef12345"
    private val alias = full1.takeLast(11)
    private val brokenAlias = full1.takeLast(6)
    private val first = WearICanLifecycle(1_795_000_000_000L, 1_797_000_000_000L)
    private val second = WearICanLifecycle(1_795_100_000_000L, 1_797_100_000_000L)
    private val third = WearICanLifecycle(1_795_200_000_000L, 1_797_200_000_000L)

    @Test fun fullUpdatesPromoteAliasAndKeepBothLifecyclesRegardlessOfOrder() {
        for ((a, b) in listOf(full1 to full2, full2 to full1)) {
            val prefs = TestPreferences()
            val context = PrefsContext(prefs)
            assertTrue(WearICanLifecycleStore.update(context, alias, first))
            // Identical lifecycle still needs to be promoted out of the alias key.
            assertTrue(WearICanLifecycleStore.update(context, a, first))
            assertEquals(setOf(a), prefs.all.keys)
            assertTrue(WearICanLifecycleStore.update(context, b, second))
            assertEquals(setOf(a, b), prefs.all.keys)
            assertEquals(first, WearICanLifecycleStore.lookup(context, a))
            assertEquals(second, WearICanLifecycleStore.lookup(context, b))
            assertNull(WearICanLifecycleStore.lookup(context, alias))
            assertNull(WearICanLifecycleStore.lookup(context, brokenAlias))
            assertFalse(WearICanLifecycleStore.update(context, alias, third))
            assertFalse(WearICanLifecycleStore.update(context, brokenAlias, third))
            assertEquals(setOf(a, b), prefs.all.keys)
            WearICanLifecycleStore.clear(context, alias)
            assertEquals(first, WearICanLifecycleStore.lookup(context, a))
            assertEquals(second, WearICanLifecycleStore.lookup(context, b))
            WearICanLifecycleStore.clear(context, a)
            assertEquals(setOf(b), prefs.all.keys)
            assertEquals(second, WearICanLifecycleStore.lookup(context, alias))
            WearICanLifecycleStore.clear(context, brokenAlias)
            assertTrue(prefs.all.isEmpty())
        }
    }

    @Test fun staleExactAliasCannotOverrideTwoKnownFullIdentities() {
        val prefs = TestPreferences()
        val context = PrefsContext(prefs)
        WearICanLifecycleStore.update(context, full1, first)
        WearICanLifecycleStore.update(context, full2, second)
        // Simulate an exact alias entry persisted by the older key policy.
        val encoded = "${third.startMs}|${third.expectedEndMs}"
        prefs.edit().putString(alias, encoded).putString(brokenAlias, encoded).apply()
        assertNull(WearICanLifecycleStore.lookup(context, alias))
        assertNull(WearICanLifecycleStore.lookup(context, brokenAlias))
        assertFalse(WearICanLifecycleStore.update(context, alias, first))
        assertEquals(first, WearICanLifecycleStore.lookup(context, full1))
        assertEquals(second, WearICanLifecycleStore.lookup(context, full2))
        WearICanLifecycleStore.clear(context, alias)
        assertFalse(prefs.contains(alias))
        assertTrue(prefs.contains(full1))
        assertTrue(prefs.contains(full2))
    }

    @Test fun missingFullIdentityCannotBorrowAnotherFullIdentitysLegacyAlias() {
        val prefs = TestPreferences()
        val context = PrefsContext(prefs)
        WearICanLifecycleStore.update(context, full2, second)
        prefs.edit().putString(alias, "${first.startMs}|${first.expectedEndMs}").apply()
        assertNull(WearICanLifecycleStore.lookup(context, full1))
        WearICanLifecycleStore.clear(context, full1)
        assertEquals(second, WearICanLifecycleStore.lookup(context, full2))
        // With just one matching stored full key, the alias update targets it.
        assertTrue(WearICanLifecycleStore.update(context, alias, third))
        assertEquals(setOf(full2), prefs.all.keys)
        assertEquals(third, WearICanLifecycleStore.lookup(context, full2))
    }

    private class PrefsContext(private val prefs: SharedPreferences) : ContextWrapper(null) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    // Exercise the real store through SharedPreferences, with atomic edit/apply and a
    // copied key snapshot, without launching an Android application or Robolectric.
    private class TestPreferences : SharedPreferences {
        private val values = HashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String?, defValue: String?) = values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = error("unused")
        override fun getInt(key: String?, defValue: Int): Int = error("unused")
        override fun getLong(key: String?, defValue: Long): Long = error("unused")
        override fun getFloat(key: String?, defValue: Float): Float = error("unused")
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = error("unused")
        override fun contains(key: String?) = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val puts = HashMap<String, Any?>()
            private val removes = HashSet<String>()
            override fun putString(key: String?, value: String?) = apply { puts[key!!] = value; removes.remove(key) }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = error("unused")
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = error("unused")
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = error("unused")
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = error("unused")
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = error("unused")
            override fun remove(key: String?) = apply { removes += key!!; puts.remove(key) }
            override fun clear(): SharedPreferences.Editor = error("unused")
            override fun commit(): Boolean { apply(); return true }
            override fun apply() { removes.forEach(values::remove); values.putAll(puts) }
        }
    }
}
