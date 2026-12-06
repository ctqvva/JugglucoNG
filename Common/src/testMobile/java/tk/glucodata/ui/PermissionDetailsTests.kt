package tk.glucodata.ui

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PermissionDetailsTests {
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

    @Test fun keepsInlineHelpLinksAfterRemovingLegacyLanguageControls() {
        val details = permissionDetailsCopy(
            """
            <p><a href="https://www.juggluco.nl/Jugglucohelp/healthpermission.html">en</a></p>
            <h1>Write <i>blood glucose</i></h1>
            <p>Allow <a href="https://example.com/help">Health Connect</a> access.</p>
            """.trimIndent(),
        )
        assertEquals("Write blood glucose", details.title)
        assertTrue(details.body.contains("""href="https://example.com/help""""))
        assertTrue(details.body.startsWith("<p>Allow"))
    }
}
