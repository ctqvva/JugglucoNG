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
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import tk.glucodata.R

private const val ISSUER = "https://auth.openai.com"
private const val INITIAL_CLIENT = "dynamic_agent_client"
private const val PLAN_SCOPE = "chatgpt.tokens.use.direct"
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
    require(claims.getString("iss") == ISSUER && claims.get("aud") == client)
    require(claims.getLong("exp") > nowSeconds && claims.get("nonce") == nonce)
    return claims.getString("sub").also { require(it.isNotBlank()) }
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
    require(client.isNotBlank() && client != INITIAL_CLIENT && (registered == null || client == registered))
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

// The browser grant is distinct from sending a photo. Credentials live only in memory.
// Retain the host and public registration across restarts, outside Android backups.
internal object ChatGptSignIn {
    private data class Session(val token: String, val until: Long)
    @Volatile private var session: Session? = null
    fun token() = session?.takeIf { it.until > System.currentTimeMillis() }?.token
    fun expiresAt() = session?.until

    private fun registration(context: Context) = AtomicFile(File(context.noBackupFilesDir, "meal-chatgpt.json"))

    suspend fun hasRegistration(context: Context): Boolean = withContext(Dispatchers.IO) {
        val file = registration(context)
        file.baseFile.exists() && JSONObject(String(file.readFully(), Charsets.UTF_8)).has("client")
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

    suspend fun disconnect(context: Context) = withContext(Dispatchers.IO) {
        session = null
        save(context, JSONObject().put("host", load(context).getString("host")))
    }

    suspend fun connect(context: Context) = withContext(Dispatchers.IO) {
        val data = load(context)
        val registered = data.optString("client").takeIf { it.isNotBlank() }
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
            callback to withTimeout(180_000) {
                server.receiveCode(state, registered, context.getString(R.string.meal_photo_return))
            }
        }
        val (client, code) = result
        val tokens = JSONObject(openAiRequest(
            "$ISSUER/api/accounts/oauth/token",
            body = form(
                "grant_type" to "authorization_code", "code" to code, "client_id" to client,
                "redirect_uri" to redirect, "code_verifier" to verifier, "resource" to OPENAI_API
            ),
            contentType = "application/x-www-form-urlencoded"
        ))
        require(PLAN_SCOPE in tokens.getString("scope").split(' '))
        val keys = JSONObject(openAiRequest("$ISSUER/.well-known/jwks.json"))
        val now = System.currentTimeMillis()
        val subject = digest(verifyChatGptIdentity(tokens.getString("id_token"), keys, client, nonce, now / 1000))
        require(registered == null || data.getString("subject") == subject)
        val access = tokens.getString("access_token").also { require(it.isNotBlank()) }
        val ttl = tokens.getLong("expires_in").also { require(it in 31..604800) }
        currentCoroutineContext().ensureActive()
        save(context, data.put("client", client).put("subject", subject))
        session = Session(access, now + (ttl - 30) * 1000)
    }
}
