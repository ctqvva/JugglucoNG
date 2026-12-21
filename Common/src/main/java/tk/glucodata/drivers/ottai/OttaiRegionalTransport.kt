package tk.glucodata.drivers.ottai

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID

/** Regional gateways use webDeviceId for the cipher owner, independently of account identity. */
internal class OttaiRegionalTransport(
    private val route: Route,
    headers: Map<String, String>,
    private val send: (String, String, String?, Map<String, String>) -> OttaiNetSecurity.Reply,
) {
    private val identity = if (route.web) UUID.randomUUID().toString() else headers.getValue("deviceId")
    private val common = when {
        route.cn -> headers + mapOf("versionName" to "1.63.0", "versionCode" to "264122")
        route.syaiPhone -> headers
        route.globalPhone -> headers + OttaiConstants.GLOBAL_PHONE_VERSION_HEADERS
        // The regional watch and web gateways use the website's compatibility version.
        else -> headers + mapOf("versionCode" to "10000000", "webDeviceId" to identity) +
            if (route.web) mapOf("deviceId" to headers.getValue("deviceFingerprinting")) else emptyMap()
    }
    // The firmware worker reuses this transport serially across endpoints. Per-request
    // metadata must still match each signed business body.
    private var requestMetadata = emptyMap<String, String>()
    private val codec = OttaiNetSecurity(
        identity,
        exchange = { body -> send("POST", route.exchangeUrl, body.toString(),
            common + requestMetadata + ("Content-Type" to "application/json;charset=UTF-8")) },
        send = { method, target, cipherHeaders, query, body ->
            val qs = query.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
            send(method, route.secureBase + target + if (qs.isEmpty()) "" else "?$qs", body,
                common + requestMetadata + cipherHeaders + if (body == null) emptyMap() else
                    mapOf("Content-Type" to "application/json;charset=UTF-8"))
        },
        identityHeader = if (route.cn || route.syaiPhone || route.globalPhone) "cipherUserId" else "webDeviceId",
        randomNonceId = route.web,
        identityHeaders = if (route.globalPhone) common else null,
    )

    fun request(method: String, body: String?): OttaiNetSecurity.Reply =
        codec.requestReply(method, route.path, route.query, body)

    fun requestChecked(method: String, request: Route, body: String?, timestamp: Long): org.json.JSONObject {
        require(request.secureBase == route.secureBase && request.exchangeUrl == route.exchangeUrl)
        requestMetadata = mapOf("timestamp" to timestamp.toString(), "traceId" to UUID.randomUUID().toString())
        return try { codec.request(method, request.path, request.query, body) }
        finally { requestMetadata = emptyMap() }
    }

    fun close() = codec.close()

    internal data class Route(
        val secureBase: String,
        val exchangeUrl: String,
        val path: String,
        val query: Map<String, String>,
        val web: Boolean,
        val cn: Boolean = false,
        val syaiPhone: Boolean = false,
        val globalPhone: Boolean = false,
    )

    companion object {
        const val SYAI_UPLOAD_PATH = "/cgm/security/data/collect/collect/glucose/v2"

        fun route(url: String, headers: Map<String, String> = emptyMap()): Route? {
            val uri = URI(url)
            if (uri.scheme != "https" || uri.port != -1 || uri.userInfo != null || uri.fragment != null) return null
            if (url == OttaiConstants.API_BASE_SYAI + SYAI_UPLOAD_PATH) {
                require(headers["packageName"] == "com.syai.tag")
                return Route(OttaiConstants.API_BASE_SYAI,
                    OttaiConstants.API_BASE_SYAI + "/cgm/security/app/server/security/exchangeKey",
                    SYAI_UPLOAD_PATH, emptyMap(), web = false, cn = false, syaiPhone = true)
            }
            val web = uri.host == "www.syai.com" && uri.path.startsWith("/api/cgm/web/")
            val cn = uri.host == "api.ottai.com" && headers["appName"] == "ottai" &&
                headers["packageName"] == "com.ottai.tag"
            val mobile = (cn || uri.host in setOf("api.syai.com", "seas.ottai.com")) &&
                uri.path.startsWith(OttaiConstants.PREFIX + "/")
            if (!web && !mobile) return null
            val origin = "https://${uri.host}"
            val secureBase = origin + if (web) "/api/cgm/security/web" else "/cgm/security/app/server"
            val exchangeUrl = if (web) "$origin/api/cgm/security/official/server/security/exchangeKey"
                else "$secureBase/security/exchangeKey"
            val path = uri.path.removePrefix(if (web) "/api/cgm/web" else OttaiConstants.PREFIX)
            require(!path.contains(".."))
            val query = uri.rawQuery?.takeIf { it.isNotEmpty() }?.split('&')?.associate {
                URLDecoder.decode(it.substringBefore('='), "UTF-8") to
                    URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
            }.orEmpty()
            val syaiPhone = uri.host == "api.syai.com" && headers["packageName"] == "com.syai.tag"
            val globalPhone = uri.host == "seas.ottai.com" && headers["packageName"] == "com.ottai.seas"
            return Route(secureBase, exchangeUrl, path, query, web, cn, syaiPhone, globalPhone)
        }

        private fun enc(value: String) = URLEncoder.encode(value, "UTF-8")
    }
}
