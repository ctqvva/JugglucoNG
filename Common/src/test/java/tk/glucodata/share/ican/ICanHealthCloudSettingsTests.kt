package tk.glucodata.share.ican

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tk.glucodata.Applic

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ICanHealthCloudSettingsTestApplication::class)
class ICanHealthCloudSettingsTests {

    @Test
    fun roundTripPersistRead() {
        val app = RuntimeEnvironment.getApplication() as ICanHealthCloudSettingsTestApplication
        val context = app
        val prefs = context.getSharedPreferences("ican_cloud", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val settings = ICanHealthCloudSettings(context)
        settings.account = "user@example.com"
        settings.token = "access-token"
        settings.refreshToken = "refresh-token"
        settings.tenantId = "tenant-123"
        settings.userId = "user-456"
        settings.lastSyncMs = 1234567890L

        val settings2 = ICanHealthCloudSettings(context)
        assertEquals("user@example.com", settings2.account)
        assertEquals("access-token", settings2.token)
        assertEquals("refresh-token", settings2.refreshToken)
        assertEquals("tenant-123", settings2.tenantId)
        assertEquals("user-456", settings2.userId)
        assertEquals(1234567890L, settings2.lastSyncMs)
    }

    @Test
    fun clearWipesAll() {
        val app = RuntimeEnvironment.getApplication() as ICanHealthCloudSettingsTestApplication
        val context = app
        val prefs = context.getSharedPreferences("ican_cloud", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val settings = ICanHealthCloudSettings(context)
        settings.account = "user@example.com"
        settings.token = "access-token"
        settings.refreshToken = "refresh-token"
        settings.tenantId = "tenant-123"
        settings.userId = "user-456"
        settings.lastSyncMs = 999L

        settings.clear()

        val settings2 = ICanHealthCloudSettings(context)
        assertEquals("", settings2.account)
        assertEquals("", settings2.token)
        assertEquals("", settings2.refreshToken)
        assertEquals("", settings2.tenantId)
        assertEquals("", settings2.userId)
        assertEquals(0L, settings2.lastSyncMs)
        assertEquals("", settings2.password)
    }

    @Test
    fun tokenAndRefreshTokenUseTheConfiguredCipher() {
        val app = RuntimeEnvironment.getApplication() as ICanHealthCloudSettingsTestApplication
        val context = app
        val prefs = context.getSharedPreferences("ican_cloud", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val settings = ICanHealthCloudSettings(context, passwordCipher = B64PasswordCipher())

        settings.token = "access-token"
        settings.refreshToken = "refresh-token"

        assertTrue(prefs.getString("ican_cloud_token", "").orEmpty().let { it.isNotEmpty() && !it.contains("access-token") })
        assertTrue(prefs.getString("ican_cloud_refresh_token", "").orEmpty().let { it.isNotEmpty() && !it.contains("refresh-token") })
        assertEquals("access-token", settings.token)
        assertEquals("refresh-token", settings.refreshToken)
    }

    @Test
    fun passwordStorageDelegatesToTheConfiguredCipher() {
        val app = RuntimeEnvironment.getApplication() as ICanHealthCloudSettingsTestApplication
        val context = app
        val prefs = context.getSharedPreferences("ican_cloud", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val settings = ICanHealthCloudSettings(context, passwordCipher = B64PasswordCipher())
        settings.password = "s3cret"

        val raw = prefs.getString("ican_cloud_password", null)
        assertTrue(raw != null && raw != "s3cret")
        assertEquals(
            java.util.Base64.getEncoder().encodeToString("s3cret".toByteArray(Charsets.UTF_8)),
            raw,
        )
        assertEquals("s3cret", settings.password)
    }
    @Test
    fun failedEncryptionLeavesPreviousSessionUntouched() {
        val context = RuntimeEnvironment.getApplication()
        val settings = ICanHealthCloudSettings(context, object : ICanHealthCloudSettings.PasswordCipher {
            override fun encrypt(value: String): String = error("Keystore unavailable")
            override fun decrypt(value: String): String = ""
        })
        settings.clear()
        settings.token = "previous-token"
        settings.userId = "previous-user"
        settings.lastSyncMs = 123L
        val result = runCatching {
            settings.installLogin("new@example.test", "secret", ICanHealthCloudClient.LoginResult.Ok("new-token"))
        }
        assertTrue(result.isFailure)
        assertEquals("previous-token", settings.token)
        assertEquals("previous-user", settings.userId)
        assertEquals(123L, settings.lastSyncMs)
        assertTrue(!context.getSharedPreferences("ican_cloud", Context.MODE_PRIVATE)
            .contains("ican_cloud_password"))
    }

    @Test
    fun acknowledgedProgressResetsOnlyWhenAccountOwnerChanges() {
        val context = RuntimeEnvironment.getApplication()
        val settings = ICanHealthCloudSettings(context, B64PasswordCipher())
        settings.clear()
        settings.installLogin("a@example.test", "pwd", ICanHealthCloudClient.LoginResult.Ok("a1", LoginModel(userId = "A", tenantId = "T")))
        settings.lastSyncMs = 123L
        settings.installLogin("a@example.test", "pwd", ICanHealthCloudClient.LoginResult.Ok("a2", LoginModel(userId = "A", tenantId = "T")))
        assertEquals(123L, settings.lastSyncMs)
        settings.installLogin("b@example.test", "pwd", ICanHealthCloudClient.LoginResult.Ok("b", LoginModel(userId = "B", tenantId = "T")))
        assertEquals(0L, settings.lastSyncMs)
    }

    @Test
    fun signOutRemovesCredentialsAndStopsUploads() {
        val context = RuntimeEnvironment.getApplication()
        val settings = ICanHealthCloudSettings(context, B64PasswordCipher())
        settings.clear()
        settings.installLogin(
            "user@example.test", "pwd",
            ICanHealthCloudClient.LoginResult.Ok("access", LoginModel(userId = "U", tenantId = "T", refreshToken = "refresh")),
        )
        settings.enabled = true
        settings.backfillProgressMs = 456L
        settings.recordSyncError(500, "server error")

        settings.signOut()

        assertEquals("user@example.test", settings.account)
        assertEquals("", settings.token)
        assertEquals("", settings.refreshToken)
        assertEquals("", settings.password)
        assertEquals("", settings.lastError)
        assertTrue(!settings.enabled)
        assertTrue(!settings.hasSession())
        // Queue ownership and the durable backfill cursor survive so the same patient can resume.
        assertEquals(456L, settings.backfillProgressMs)
        assertEquals("U", settings.userId)
        assertEquals("T", settings.tenantId)
    }

}

class ICanHealthCloudSettingsTestApplication : Applic() {
    override fun onCreate() {}
}

private class B64PasswordCipher : ICanHealthCloudSettings.PasswordCipher {
    override fun encrypt(value: String): String =
        java.util.Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))
    override fun decrypt(value: String): String =
        String(java.util.Base64.getDecoder().decode(value), Charsets.UTF_8)
}
