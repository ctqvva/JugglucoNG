package tk.glucodata.ui.journal

import android.app.Activity
import android.net.Uri
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.security.cert.Certificate
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = MealPhotoDialogTests.TestApplication::class)
class ChatGptSignInTests {
    private open class Rejection(url: URL, val status: Int, val body: String, val retry: String? = null) : HttpsURLConnection(url) {
        val request = ByteArrayOutputStream()
        var closed = false
        override fun connect() = error("No external connections")
        override fun usingProxy() = false
        override fun disconnect() { closed = true }
        override fun getResponseCode() = status
        override fun getContentType() = "application/json"
        override fun getHeaderField(name: String?) = if (name == "Retry-After") retry else null
        override fun getOutputStream() = request
        override fun getErrorStream() = body.byteInputStream()
        override fun getCipherSuite() = "test"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates() = emptyArray<Certificate>()
    }

    private val key = javax.crypto.spec.SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private val store = ChatGptCredentials { key }

    private fun savedGrant(start: Long): File {
        val registration = JSONObject().put("host", "host").put("client", "issued").put("subject", "verified")
        val tokens = JSONObject().put("access_token", "first-access").put("token_type", "Bearer")
            .put("scope", "openid chatgpt.tokens.use.direct").put("refresh_token", "refresh-A")
            .put("id_token", "signed-id").put("expires_in", 3600)
        store.seal(registration, tokens, start)
        val file = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "meal-chatgpt.json")
        file.writeText(registration.toString())
        return file
    }

    @Test fun restartRestoresGrantAndRejectsAnAccountSwap() = runBlocking {
        val file = savedGrant(System.currentTimeMillis())
        val app = RuntimeEnvironment.getApplication()
        assertFalse(listOf("first-access", "refresh-A", "signed-id").any { file.readText().contains(it) })
        assertEquals("first-access", ChatGptSignIn.access(app, ChatGptCredentials { key }) { error("network") })
        file.writeText(JSONObject(file.readText()).put("client", "other").toString())
        assertFalse(ChatGptSignIn.signedIn(app, store))
    }

    @Test fun concurrentSendsRotateOnceAndLogoutRemovesTokensEvenWhenOffline() = runBlocking {
        val file = savedGrant(1)
        val app = RuntimeEnvironment.getApplication()
        assertTrue(ChatGptSignIn.signedIn(app, store))
        val requests = mutableListOf<Rejection>()
        val open: (URL) -> HttpsURLConnection = { url ->
            object : Rejection(url, 200, "") {
                override fun getInputStream() = """{"access_token":"new-access","refresh_token":"refresh-B","expires_in":3600,"token_type":"Bearer"}""".byteInputStream()
            }.also { requests.add(it) }
        }
        val sends = List(2) { async { ChatGptSignIn.access(app, store, open) } }
        sends.forEach { assertEquals("new-access", it.await()) }
        val query = Uri.parse("https://example.invalid/?" + requests.single().request.toString("UTF-8"))
        assertEquals("refresh_token", query.getQueryParameter("grant_type"))
        assertEquals("issued", query.getQueryParameter("client_id"))
        assertEquals("refresh-A", query.getQueryParameter("refresh_token"))
        assertEquals(OPENAI_API, query.getQueryParameter("resource"))
        assertNull(query.getQueryParameter("scope"))
        val saved = store.read(JSONObject(file.readText()))!!
        assertEquals("refresh-B", saved.getString("refresh_token"))
        assertEquals("new-access", saved.getString("access_token"))
        assertFalse(ChatGptSignIn.disconnect(app, false, store) { throw java.io.IOException() })
        assertFalse(ChatGptSignIn.signedIn(app, store))
        assertEquals("issued", JSONObject(file.readText()).getString("client"))
    }

    @Test fun transientRefreshFailureBacksOffAndInvalidGrantRequiresManualSignIn() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val file = savedGrant(1)
        var calls = 0
        repeat(2) {
            val failure = runCatching { ChatGptSignIn.access(app, store) {
                calls++
                Rejection(it, 429, "{}", "120")
            } }.exceptionOrNull()
            assertEquals(429, (failure as OpenAiHttpError).status)
        }
        assertTrue(ChatGptSignIn.signedIn(app, store))
        assertEquals(1, calls)
        file.writeText(JSONObject(file.readText()).put("retryAt", 0).toString())
        val failure = runCatching { ChatGptSignIn.access(app, store) {
            Rejection(it, 400, """{"error":"invalid_grant"}""")
        } }.exceptionOrNull()
        assertEquals("invalid_grant", (failure as OpenAiHttpError).category)
        assertFalse(ChatGptSignIn.signedIn(app, store))
        assertNull(shadowOf(app).peekNextStartedActivity())
    }

    @Test fun cancellingBlockedMealReadDisconnectsWithoutRetry() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val released = CountDownLatch(1)
        var attempts = 0
        val fake = object : Rejection(URL("https://example.invalid"), 200, "") {
            override fun getInputStream() = object : java.io.InputStream() {
                override fun read(): Int {
                    reading.complete(Unit)
                    check(released.await(10, TimeUnit.SECONDS)) { "Read waited for socket timeout" }
                    return -1
                }
            }

            override fun disconnect() {
                super.disconnect()
                released.countDown()
            }
        }
        val call = async { openAiRequest(fake.url.toString(), open = { attempts++; fake }) }
        try {
            withTimeout(5000) { reading.await() }
            call.cancel()
            withTimeout(3000) { call.join() }
            assertTrue(fake.closed)
            assertTrue(call.isCancelled)
            assertEquals(1, attempts)
        } finally {
            released.countDown()
        }
    }

    @Test fun refusedExchangeRetainsRegistrationAndNeverReplaysTheGrant() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val browser = shadowOf(app)
        val registration = File(app.noBackupFilesDir, "meal-chatgpt.json")
        val requests = mutableListOf<Rejection>()
        var host: String? = null
        for (attempt in 1..2) {
            val result = async(Dispatchers.IO) {
                runCatching {
                    ChatGptSignIn.connect(activity) { url ->
                        val response = if (attempt == 1) {
                            Rejection(url, 403, """{"error":{"code":"access_denied","message":"secret"}}""")
                        } else Rejection(url, 429, """{"error":"secret"}""", "300")
                        response.also { requests.add(it) }
                    }
                }.exceptionOrNull()
            }
            val auth = withTimeout(5000) {
                while (browser.peekNextStartedActivity() == null && !result.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(5)
                }
                if (result.isCompleted) throw AssertionError("Browser was not launched", result.await())
                requireNotNull(browser.nextStartedActivity.data)
            }
            assertEquals(if (attempt == 1) "dynamic_agent_client" else "oaiapp_fixture", auth.getQueryParameter("client_id"))
            if (attempt == 1) host = auth.getQueryParameter("ext_agent_host_id")
            assertEquals(host, auth.getQueryParameter("ext_agent_host_id"))
            assertTrue(runCatching { ChatGptSignIn.connect(app) { error("duplicate") } }.exceptionOrNull() is IllegalStateException)
            assertNull(browser.peekNextStartedActivity())
            val redirect = Uri.parse(auth.getQueryParameter("redirect_uri"))
            assertEquals("127.0.0.1", redirect.host)
            val client = if (attempt == 1) "&client_id=oaiapp_fixture" else ""
            val state = auth.getQueryParameter("state")
            Socket("127.0.0.1", redirect.port).use {
                it.soTimeout = 3000
                it.getOutputStream().write("GET /auth/callback?state=$state&code=secret$attempt$client HTTP/1.1\r\n\r\n".toByteArray())
                assertTrue(it.getInputStream().bufferedReader().readLine().contains("200 OK"))
            }
            val error = withTimeout(5000) { result.await() } as OpenAiHttpError
            assertEquals(if (attempt == 1) 403 else 429, error.status)
            assertEquals(if (attempt == 1) "access_denied" else "json", error.category)
            assertEquals(attempt, requests.size)
            val exchange = requests.last()
            assertTrue(exchange.closed)
            assertFalse(exchange.instanceFollowRedirects)
            assertEquals("https://auth.openai.com/api/accounts/oauth/token", exchange.url.toString())
            assertEquals("POST", exchange.requestMethod)
            assertEquals("application/x-www-form-urlencoded", exchange.getRequestProperty("Content-Type"))
            val fields = Uri.parse("https://example.invalid/?" + exchange.request.toString("UTF-8"))
            assertEquals("authorization_code", fields.getQueryParameter("grant_type"))
            assertEquals("oaiapp_fixture", fields.getQueryParameter("client_id"))
            assertEquals("secret$attempt", fields.getQueryParameter("code"))
            assertEquals(redirect.toString(), fields.getQueryParameter("redirect_uri"))
            assertEquals("https://api.openai.com/v1", fields.getQueryParameter("resource"))
            val verifier = requireNotNull(fields.getQueryParameter("code_verifier"))
            val challenge = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())
            assertEquals(auth.getQueryParameter("code_challenge"), Base64.getUrlEncoder().withoutPadding().encodeToString(challenge))
            val saved = registration.readText()
            assertEquals("oaiapp_fixture", JSONObject(saved).getString("pendingClient"))
            assertFalse(saved.contains("secret") || saved.contains(verifier) || saved.contains("subject"))
            assertFalse(ChatGptSignIn.signedIn(app))
            assertEquals(ChatGptSignIn.Registration.PENDING, ChatGptSignIn.registrationState(app))
        }
        ChatGptSignIn.disconnect(app)
        val blocked = runCatching { ChatGptSignIn.connect(app) { error("too early") } }.exceptionOrNull()
        assertEquals("retry_after", (blocked as OpenAiHttpError).category)
        assertNull(browser.peekNextStartedActivity())
        assertEquals(2, requests.size)
    }
}
