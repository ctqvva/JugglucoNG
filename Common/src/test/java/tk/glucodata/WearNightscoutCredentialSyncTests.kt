package tk.glucodata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WearNightscoutCredentialSyncTests {
    private val credentials = WearNightscoutCredentialSync.Credentials("https://nightscout.example", "s3cret-subject-token")

    @Test
    fun roundTripsUrlAndToken() {
        val decoded = WearNightscoutCredentialSync.decode(WearNightscoutCredentialSync.encode(credentials))
        assertEquals(credentials, decoded)
    }

    @Test
    fun tokenMayBeEmptyWhileUrlMayNot() {
        val decoded = WearNightscoutCredentialSync.decode(
            WearNightscoutCredentialSync.encode(WearNightscoutCredentialSync.Credentials("https://a", "")),
        )
        assertEquals("https://a", decoded?.url)
        assertEquals("", decoded?.token)
        assertNull(WearNightscoutCredentialSync.decode(WearNightscoutCredentialSync.encode(WearNightscoutCredentialSync.Credentials("  ", "t"))))
    }

    @Test
    fun dropsEmptyOrUnusablePayloads() {
        assertNull(WearNightscoutCredentialSync.decode(null))
        assertNull(WearNightscoutCredentialSync.decode(ByteArray(0)))
        assertNull(WearNightscoutCredentialSync.decode("not json".toByteArray()))
        assertNull(WearNightscoutCredentialSync.decode("{}".toByteArray()))
    }

    @Test
    fun dropsPayloadsClaimingANewerProtocol() {
        val upgraded = WearNightscoutCredentialSync.encode(credentials)
            .toString(Charsets.UTF_8)
            .replaceFirst("v:1", "v:2")
        assertNull(WearNightscoutCredentialSync.decode(upgraded.toByteArray()))
    }
}
