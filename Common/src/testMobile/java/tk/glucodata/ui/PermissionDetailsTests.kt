package tk.glucodata.ui

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.view.ContextThemeWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tk.glucodata.R

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PermissionDetailsTests {
    @Test fun usesTheExistingPhoneThemePreference() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences(app.packageName + "_preferences", android.content.Context.MODE_PRIVATE)
        val key = "theme_mode"

        prefs.edit().remove(key).commit()
        assertEquals(ThemeMode.SYSTEM, MobileThemePreferences.read(app))
        for (mode in ThemeMode.entries) {
            prefs.edit().putString(key, mode.name).commit()
            assertEquals(mode, MobileThemePreferences.read(app))
            prefs.edit().remove(key).commit()
            MobileThemePreferences.write(app, mode)
            assertEquals(mode.name, prefs.getString(key, null))
        }
        prefs.edit().putString(key, "unknown").commit()
        assertEquals(ThemeMode.SYSTEM, MobileThemePreferences.read(app))
    }

    @Test fun resolvesHealthRationaleAndProtectedSettingsEntryToDedicatedScreen() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.packageManager
        val legacy = Intent("androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE").setPackage(app.packageName)
        val usage = Intent(Intent.ACTION_VIEW_PERMISSION_USAGE).setPackage(app.packageName)

        val rationale = manager.resolveActivity(legacy, PackageManager.MATCH_DEFAULT_ONLY)!!.activityInfo
        assertEquals(PermissionDetailsActivity::class.java.name, rationale.name)
        for (intent in listOf(usage, Intent(usage).addCategory("android.intent.category.HEALTH_PERMISSIONS"))) {
            val alias = manager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)!!.activityInfo
            assertEquals(PermissionDetailsActivity::class.java.name, alias.targetActivity)
            assertEquals("android.permission.START_VIEW_PERMISSION_USAGE", alias.permission)
        }
    }

    @Test fun permissionActivityHasAFloatingWindowTheme() {
        val app = RuntimeEnvironment.getApplication()
        val activity = android.content.ComponentName(app, PermissionDetailsActivity::class.java)
        val theme = app.packageManager.getActivityInfo(activity, 0).themeResource
        assertEquals(R.style.Theme_PermissionDetails, theme)
        val context = ContextThemeWrapper(app, theme)
        val attributes = context.obtainStyledAttributes(intArrayOf(android.R.attr.windowIsFloating))
        try {
            assertTrue(attributes.getBoolean(0, false))
        } finally {
            attributes.recycle()
        }
    }

    @Test fun recognizesSettingsGroupsAndRejectsUnsupportedIntents() {
        fun topic(group: String?) = PermissionDetailsTopic.forIntent(Intent.ACTION_VIEW_PERMISSION_USAGE, group, false)
        assertEquals(PermissionDetailsTopic.HEALTH, topic("android.permission-group.HEALTH"))
        assertEquals(PermissionDetailsTopic.NOTIFICATIONS, topic("android.permission-group.NOTIFICATIONS"))
        assertEquals(PermissionDetailsTopic.NEARBY, topic("android.permission-group.NEARBY_DEVICES"))
        assertEquals(PermissionDetailsTopic.CAMERA, topic("android.permission-group.CAMERA"))
        assertNull(topic(null))
        assertNull(topic("android.permission-group.LOCATION"))
        assertEquals(PermissionDetailsTopic.HEALTH,
            PermissionDetailsTopic.forIntent(Intent.ACTION_VIEW_PERMISSION_USAGE, null, true))
        assertEquals(PermissionDetailsTopic.HEALTH,
            PermissionDetailsTopic.forIntent("androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE", null, false))
    }

    @Test fun everyTopicHasNativePermissionCopy() {
        val app = RuntimeEnvironment.getApplication()
        for (topic in PermissionDetailsTopic.entries) {
            for (resource in listOf(topic.title, topic.why, topic.without)) {
                val copy = app.getString(resource)
                assertTrue(copy.isNotBlank())
                assertTrue('<' !in copy && "https://" !in copy)
            }
        }
    }
}
