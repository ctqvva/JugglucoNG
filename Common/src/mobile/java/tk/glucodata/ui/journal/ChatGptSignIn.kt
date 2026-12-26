package tk.glucodata.ui.journal

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.AtomicFile
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import tk.glucodata.Log
import tk.glucodata.R

private const val ISSUER = "https://auth.openai.com"
private const val INITIAL_CLIENT = "dynamic_agent_client"
internal const val PLAN_SCOPE = "chatgpt.tokens.use.direct"
private val encoder = Base64.getUrlEncoder().withoutPadding()
private val decoder = Base64.getUrlDecoder()
private fun randomToken() = encoder.encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
private fun digest(value: String) = encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))
private fun form(vararg fields: Pair<String, String>) =
    fields.joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, "UTF-8") }

internal fun verifyChatGptIdentity(
    jwt: String, keys: JSONObject, client: String, nonce: String, nowSeconds: Long
): String {
    val parts = jwt.split('.')
    require(parts.size == 3)
    val header = JSONObject(String(decoder.decode(parts[0]), Charsets.UTF_8))
    require(header.getString("alg") == "RS256")
    val key = keys.getJSONArray("keys").objects().single {
        it.getString("kid") == header.getString("kid") && it.getString("kty") == "RSA" &&
            it.optString("use", "sig") == "sig" && it.optString("alg", "RS256") == "RS256"
    }
    val spec = RSAPublicKeySpec(BigInteger(1, decoder.decode(key.getString("n"))), BigInteger(1, decoder.decode(key.getString("e"))))
    val signature = Signature.getInstance("SHA256withRSA")
    signature.initVerify(KeyFactory.getInstance("RSA").generatePublic(spec))
    signature.update(jwt.substringBeforeLast('.').toByteArray())
    require(signature.verify(decoder.decode(parts[2])))
    val claims = JSONObject(String(decoder.decode(parts[1]), Charsets.UTF_8))
    require(claims.get("iss") == ISSUER && claims.get("nonce") == nonce)
    val audiences = when (val aud = claims.get("aud")) {
        is String -> listOf(aud)
        is JSONArray -> (0 until aud.length()).map { aud.get(it) as String }
        else -> error("Invalid audience")
    }
    require(client in audiences)
    if (audiences.size > 1 || claims.has("azp")) require(claims.get("azp") == client)
    require(claims.get("iat") is Number && (claims.get("exp") as Number).toLong() > nowSeconds)
    return (claims.get("sub") as String).also { require(it.isNotBlank()) }
}

internal fun chatGptSessionUntil(expiresIn: Long, now: Long): Long {
    require(expiresIn > 0)
    // Limit local retention without rejecting a longer-lived grant.
    val ttlMillis = expiresIn.coerceAtMost(7 * 86400L) * 1000
    return now + ttlMillis - minOf(30_000L, ttlMillis / 2)
}

private inline fun <T> signInStep(step: String, action: () -> T): T = try {
    action()
} catch (e: Exception) {
    // Exception messages, request URLs and response bodies can contain credentials.
    if (e !is CancellationException || e is TimeoutCancellationException) {
        val reason = if (e is OpenAiHttpError) "HTTP ${e.status}, ${e.category}" else e.javaClass.simpleName
        Log.w("MealPhoto", "ChatGPT $step failed ($reason)")
    }
    throw e
}

internal fun chatGptCallback(request: String, state: String, registered: String?): Pair<String, String> {
    require(request.startsWith("GET /auth/callback?") && request.endsWith(" HTTP/1.1"))
    val fields = mutableMapOf<String, String>()
    for (field in request.substringAfter('?').substringBefore(' ').split('&')) {
        val key = URLDecoder.decode(field.substringBefore('='), "UTF-8")
        require(fields.put(key, URLDecoder.decode(field.substringAfter('=', ""), "UTF-8")) == null)
    }
    require(fields["state"] == state && "error" !in fields)
    require("iss" !in fields || fields["iss"] == ISSUER)
    val client = requireNotNull(fields["client_id"] ?: registered)
    require(client.matches(Regex("[a-zA-Z0-9_-]{1,200}")) && client != INITIAL_CLIENT && (registered == null || client == registered))
    return client to fields.getValue("code").also { require(it.isNotBlank()) }
}

private suspend fun ServerSocket.receiveCode(state: String, client: String?, returnText: String): Pair<String, String> {
    soTimeout = 500
    while (true) {
        currentCoroutineContext().ensureActive()
        val socket = try { accept() } catch (_: SocketTimeoutException) { continue }
        socket.use {
            it.soTimeout = 2000
            val input = it.getInputStream().buffered()
            val context = currentCoroutineContext()
            val request = buildString {
                while (length < 8192) {
                    context.ensureActive()
                    val byte = try { input.read() } catch (_: SocketTimeoutException) { return@use }
                    if (byte == -1 || byte == 13 || byte == 10) break
                    append(byte.toChar())
                }
            }
            // Browsers can speculatively open and close a socket before the real redirect.
            if (request.isEmpty()) return@use
            require(request.length < 8192)
            val result = chatGptCallback(request, state, client)
            val reply = "HTTP/1.1 200 OK\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\nConnection: close\r\n\r\n$returnText"
            it.getOutputStream().write(reply.toByteArray())
            return result
        }
    }
}

// Browser authorization and sending a photo remain separate user actions.
// Retain the host and public registration across restarts, outside Android backups.
internal object ChatGptSignIn {
    private val operation = Mutex()
    // A second dialog must never queue another authorization behind an active one.
    private suspend fun singleSignIn(action: suspend () -> Unit) = withContext(Dispatchers.IO) {
        check(operation.tryLock())
        try { action() } finally { operation.unlock() }
    }

    private val credentials = ChatGptCredentials()

    // Opening the sheet never contacts the issuer. Only a user-initiated send
    // can refresh. Re-read inside the lock so concurrent sends share a rotation.
    suspend fun signedIn(context: Context, store: ChatGptCredentials = credentials) = withContext(Dispatchers.IO) {
        operation.withLock {
            if (!registration(context).baseFile.exists()) return@withLock false
            val grant = try {
                store.read(load(context))
            } catch (_: java.security.GeneralSecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            grant != null && (grant.has("refresh_token") || grant.getLong("until") > System.currentTimeMillis())
        }
    }

    suspend fun access(context: Context, store: ChatGptCredentials = credentials,
        open: (URL) -> HttpsURLConnection = ::openAiConnection): String = withContext(Dispatchers.IO) {
        operation.withLock {
            val data = load(context)
            val grant = requireNotNull(store.read(data))
            val now = System.currentTimeMillis()
            if (grant.getLong("until") > now) return@withLock grant.getString("access_token")
            val retryAt = data.optLong("retryAt")
            if (retryAt > now) throw OpenAiHttpError(429, "retry_after", retryAt)
            val refresh = grant.getString("refresh_token")
            currentCoroutineContext().ensureActive()
            // Once submitted, finish storing the rotated token even if the sheet closes.
            withContext(NonCancellable) {
                try {
                    val tokens = JSONObject(openAiRequest("$ISSUER/api/accounts/oauth/token",
                        body = form("grant_type" to "refresh_token", "client_id" to data.getString("client"),
                            "refresh_token" to refresh, "resource" to OPENAI_API),
                        contentType = "application/x-www-form-urlencoded", open = open))
                    store.seal(data, tokens, now, grant)
                    data.remove("retryAt")
                    save(context, data)
                    tokens.getString("access_token")
                } catch (e: Exception) {
                    if (e is OpenAiHttpError && e.category in terminalRefreshErrors) {
                        data.remove("grant")
                    } else {
                        val cooldown = System.currentTimeMillis() + 30_000L
                        data.put("retryAt", maxOf(cooldown, (e as? OpenAiHttpError)?.retryAt ?: 0L))
                    }
                    save(context, data)
                    throw e
                }
            }
        }
    }

    private fun registration(context: Context) = AtomicFile(File(context.noBackupFilesDir, "meal-chatgpt.json"))

    enum class Registration { NONE, PENDING, VERIFIED }

    suspend fun registrationState(context: Context): Registration = withContext(Dispatchers.IO) {
        val file = registration(context)
        if (!file.baseFile.exists()) return@withContext Registration.NONE
        val data = JSONObject(String(file.readFully(), Charsets.UTF_8))
        when {
            data.has("client") -> Registration.VERIFIED
            data.has("pendingClient") -> Registration.PENDING
            else -> Registration.NONE
        }
    }

    private fun save(context: Context, data: JSONObject) {
        val file = registration(context)
        val out = file.startWrite()
        try {
            out.write(data.toString().toByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    private fun load(context: Context): JSONObject {
        val file = registration(context)
        return if (file.baseFile.exists()) JSONObject(String(file.readFully(), Charsets.UTF_8))
        else JSONObject().put("host", "urn:uuid:" + UUID.randomUUID()).also { save(context, it) }
    }

    suspend fun disconnect(context: Context, forget: Boolean = true,
        store: ChatGptCredentials = credentials, open: (URL) -> HttpsURLConnection = ::openAiConnection
    ): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        operation.withLock {
            val data = load(context)
            val refresh = runCatching { store.read(data)?.optString("refresh_token").orEmpty() }
            val client = data.optString("client")
            data.remove("grant")
            if (forget) for (key in listOf("client", "pendingClient", "subject")) data.remove(key)
            save(context, data)
            try {
                val token = refresh.getOrThrow()
                if (token.isNotBlank()) {
                    val config = JSONObject(openAiRequest("$ISSUER/.well-known/openid-configuration", open = open))
                    val endpoint = config.getString("revocation_endpoint")
                    require(config.getString("issuer") == ISSUER && endpoint.startsWith("$ISSUER/"))
                    openAiRequest(endpoint, body = form("token" to token, "token_type_hint" to "refresh_token",
                        "client_id" to client), contentType = "application/x-www-form-urlencoded", open = open)
                }
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    suspend fun connect(context: Context, open: (URL) -> HttpsURLConnection = ::openAiConnection) = singleSignIn {
        val data = signInStep("registration") { load(context) }
        val retryAt = data.optLong("retryAt")
        if (retryAt > System.currentTimeMillis()) throw OpenAiHttpError(429, "retry_after", retryAt)
        val registered = data.optString("client").takeIf { it.isNotBlank() }
            ?: data.optString("pendingClient").takeIf { it.isNotBlank() }
        val state = randomToken()
        val nonce = randomToken()
        val verifier = randomToken()
        val (redirect, result) = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val callback = "http://127.0.0.1:${server.localPort}/auth/callback"
            val query = form(
                "client_id" to (registered ?: INITIAL_CLIENT), "ext_agent_host_id" to data.getString("host"),
                "response_type" to "code", "redirect_uri" to callback, "resource" to OPENAI_API,
                "scope" to "openid profile email offline_access resource.invoke $PLAN_SCOPE",
                "state" to state, "nonce" to nonce, "code_challenge_method" to "S256",
                "code_challenge" to digest(verifier)
            ) + if (registered == null) "&agent_name_hint=JugglucoNG" else ""
            withContext(Dispatchers.Main) {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$ISSUER/api/accounts/authorize?$query")))
            }
            callback to signInStep("callback") {
                withTimeout(180_000) {
                    server.receiveCode(state, registered, context.getString(R.string.meal_photo_return))
                }
            }
        }
        val (client, code) = result
        // The provider already registered this installation. A failed exchange must
        // neither register it again nor mark the account as verified.
        if (registered == null) signInStep("save issued client") {
            save(context, data.put("pendingClient", client))
        }
        val started = System.currentTimeMillis()
        val tokens = try {
            signInStep("token exchange") {
                JSONObject(openAiRequest(
                    "$ISSUER/api/accounts/oauth/token",
                    body = form(
                        "grant_type" to "authorization_code", "code" to code, "client_id" to client,
                        "redirect_uri" to redirect, "code_verifier" to verifier, "resource" to OPENAI_API
                    ),
                    contentType = "application/x-www-form-urlencoded", open = open
                ))
            }
        } catch (e: OpenAiHttpError) {
            if (e.retryAt > System.currentTimeMillis()) save(context, data.put("retryAt", e.retryAt))
            throw e
        }
        signInStep("plan access") {
            require(PLAN_SCOPE in tokens.getString("scope").split(Regex("\\s+")))
        }
        signInStep("access token") {
            require(tokens.getString("token_type").equals("Bearer", ignoreCase = true))
            require((tokens.get("access_token") as String).isNotBlank())
            chatGptSessionUntil(tokens.getLong("expires_in"), started)
        }
        val keys = signInStep("signing keys") { JSONObject(openAiRequest("$ISSUER/.well-known/jwks.json", open = open)) }
        val subject = signInStep("identity") {
            digest(verifyChatGptIdentity(tokens.getString("id_token"), keys, client, nonce, System.currentTimeMillis() / 1000))
        }
        signInStep("account match") { require(!data.has("client") || data.getString("subject") == subject) }
        currentCoroutineContext().ensureActive()
        signInStep("save registration") {
            data.remove("pendingClient")
            data.remove("retryAt")
            data.put("client", client).put("subject", subject)
            credentials.seal(data, tokens, started)
            save(context, data)
        }
    }
}
