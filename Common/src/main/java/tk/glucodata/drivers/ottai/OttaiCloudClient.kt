// OttaiCloudClient.kt — Ottai cloud bootstrap (login + validate + bind).
//
// Legacy sessions present as the recovered watch app. New CN SMS sessions present as the
// current phone app. Tokens must stay on the identity that issued them: the CN backend rejects
// a valid token if subsequent requests switch between these profiles.
//
// Geoblock: only CN-backend (api.ottai.com) requests carry forwarded-IP headers set to a China IP
// (that backend is geoblocked to China). GLOBAL (seas.ottai.com) / SYAI (api.syai.com) requests send
// NO forwarded headers — a forged CN IP there looks cross-region and the backend rejects the token
// (AuthFailed_TokenInvalid / accountLogin biz=Error). See headers(). CONFIRMED on-device: a RU user on
// GLOBAL failed until a VPN masked the real IP; the official global app sends no such headers and works.
//
// SECURITY: the signature SEED and all returned secrets (accessToken,
// glucoseSecretKey, keyA, method, coefficient) are credentials/IP. Never log them.
// All calls are blocking — invoke on a background thread.

package tk.glucodata.drivers.ottai

import android.content.Context
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import org.json.JSONObject
import tk.glucodata.Log

object OttaiCloudClient {

    private const val TAG = OttaiConstants.TAG

    // Recovered API signing seed. The legacy endpoints and cgmAuth signer use MD5.
    private const val SEED = "dy7234hbnrnfh7q89eru8ybfn899"
    private const val WATCH_APP_NAME = "ottai-watch"
    private const val WATCH_PKG = "com.ottai.tag.watch"
    private const val PHONE_APP_NAME = "ottai"
    private const val PHONE_PKG = "com.ottai.tag"
    private const val GLOBAL_PHONE_PKG = "com.ottai.seas"
    private const val TIMEOUT_MS = 30_000
    private const val TEMPORARY_UNBIND_DELAY_MS = 2_000L
    internal const val TEMPORARY_MATERIAL_UNBIND_METHOD = "PUT"

    private data class ApiIdentity(
        val appName: String,
        val packageName: String,
    ) {
        fun deviceId(value: String): String = "$appName:a:$value"
    }

    /**
     * The CN phone SDK stores the suffix of common_uniqueid (n:<native UUID> or g:<fallback>) and
     * formats the complete header identity as appName:a:<suffix>. The same complete identity is
     * part of the Active Auth signer input.
     */
    private fun commonHeaderDeviceId(identity: ApiIdentity, value: String): String =
        identity.deviceId(value)

    /**
     * Ottai Global answers every device and bind route (validateDeviceByMacV2/V3, composite/bind,
     * bindV3) with AppDevice_Upgrade_Version for the watch identity since November 2026, for any
     * MAC. The phone identity "ottai" gets real answers there, through the secure route only
     * (live, 2026-11-15). A token only works under the identity it was issued to.
     */
    private fun sessionIdentity(profile: OttaiRegistry.SessionProfile): ApiIdentity = when (profile) {
        OttaiRegistry.SessionProfile.CN_PHONE -> ApiIdentity(PHONE_APP_NAME, PHONE_PKG)
        OttaiRegistry.SessionProfile.GLOBAL_PHONE -> ApiIdentity(PHONE_APP_NAME, GLOBAL_PHONE_PKG)
        OttaiRegistry.SessionProfile.SYAI_PHONE -> ApiIdentity("Syai Tag", "com.syai.tag")
        OttaiRegistry.SessionProfile.WATCH -> ApiIdentity(WATCH_APP_NAME, WATCH_PKG)
    }

    // Business codes a caller has to branch on rather than merely show. An account holds one
    // bound sensor at a time, so until the previous one is released every device call for a new
    // MAC is refused with AppUser_AlreadyBinding ("there are other devices that were not
    // unbound") — observed 12 times in a row while activating a replacement sensor on
    // 2026-07-29, with the UI showing only the generic "no materials for this cloud ID".
    const val BIZ_ALREADY_BINDING = "AppUser_AlreadyBinding"
    const val BIZ_OUT_OF_PRODUCE_TIME = "AppDevice_OutOfProduceTime"
    const val BIZ_UPGRADE_VERSION = "AppDevice_Upgrade_Version"
    /** Ottai global's answer to a route its app no longer calls (see [shouldValidateViaV3]). */
    const val BIZ_NET_SECURITY_SYSTEM_ERROR = "NET_SECURITY_SYSTEM_ERROR"
    // A bind rejection, not proof of an available/necessary update. The 2026-11-02 Global
    // test bound/activated on the same firmware using its full BLE revision instead.
    const val BIZ_OTA_UPGRADE_REQUIRED = "OTA_UPGRADE_REQUIRED"
    // A finished sensor alone does not establish the current account binding.
    const val BIZ_END_USING = "AppDevice_EndUsing"
    // The stored session is dead as far as the backend is concerned (http=401). Seen when a
    // web-only JWT was persisted as the mobile session (sign-up on 2026-09-18: every
    // /deviceBind/list answered this right after "web login ok") and when a token simply expires.
    // Nothing the account does afterwards will succeed; the only fix is a fresh sign-in.
    const val BIZ_TOKEN_INVALID = "AuthFailed_TokenInvalid"

    /**
     * A non-secret cloud failure: [text] is what the UI appends, [code] is the backend's business
     * code (see the BIZ_ constants) for the callers that act on a specific one. [code] is blank
     * for the failures we raise ourselves, before any response exists. [httpStatus] is 0 when no
     * HTTP response arrived.
     */
    data class CloudFailure(val text: String, val code: String = "", val httpStatus: Int = 0) {
        /** The backend no longer accepts the stored session; the caller must sign in again. */
        val isTokenInvalid: Boolean get() = code.equals(BIZ_TOKEN_INVALID, ignoreCase = true)

        /** The backend refused this bind with its OTA code; check the actual BLE revision. */
        val isOtaUpgradeRequired: Boolean get() = code.equals(BIZ_OTA_UPGRADE_REQUIRED, ignoreCase = true)

        /**
         * The request never got a business answer about this sensor: no connection, a server
         * error, or the secure channel (key exchange, envelope) refused. Retrying is the remedy;
         * the diagnostic code means nothing to the user and stays in the log.
         */
        val isServerUnreachable: Boolean get() = httpStatus >= 500 ||
            text.startsWith("network:") || text.startsWith("ota_exchange") ||
            text.startsWith("ota_response_cipher") || text.startsWith("ota_request_response_json")
    }

    /** Failure belongs to this unbind attempt even if another cloud request finishes meanwhile. */
    data class UnbindResult(val released: Boolean, val failure: CloudFailure? = null)

    internal val syaiVersionHeaders = mapOf("versionName" to "1.39.0", "versionCode" to "264831")
    private val SAFE_DIAGNOSTIC_CODE = Regex("(?:[A-Za-z][A-Za-z0-9_]{0,95}|-?[0-9]{1,10})")

    internal fun sanitizeDiagnosticCode(code: String): String =
        code.takeIf { SAFE_DIAGNOSTIC_CODE.matches(it) }.orEmpty()

    internal data class CloudRequestResult(val body: JSONObject?, val failure: CloudFailure?)

    /** Last non-secret failure reason (HTTP + business code/message); null after a call that succeeded. */
    @Volatile
    var lastFailure: CloudFailure? = null
        private set

    /** [lastFailure] as the string the UI shows; blank when the last call succeeded. */
    val lastError: String get() = lastFailure?.text.orEmpty()

    data class LoginResult(val userId: String, val accessToken: String, val glucoseSecretKey: String) {
        val ok: Boolean get() = accessToken.isNotBlank() && glucoseSecretKey.isNotBlank()
    }

    /** SMS endpoints receive subscriber digits separately from their phoneCode. */
    private fun normalizePhone(raw: String): String {
        var d = raw.filter { it.isDigit() }
        if (d.length == 13 && d.startsWith("86")) d = d.substring(2)
        if (d.length == 14 && d.startsWith("0086")) d = d.substring(4)
        return d
    }

    data class DeviceResp(
        val mac: String,
        val keyA: String,
        val method: String,
        val coefficient: String,
        val produceTime: Long,
        val methodUpdateTime: Long,
        val coeffUpdateTime: Long,
        val activeTime: Long,
        val activeExpireTime: Long,  // maxActive duration (ms) -> BLE p.D
        val preheatPeriodTime: Long,
        val retainTime: Long,        // destruction value (ms) -> BLE p.E; 0 => server default
        val deviceVersion: String,
        val deviceId: Int,
        val calibrationValueK: Double? = null,
        val calibrationValueB: Double? = null,
    )

    data class DeviceValidation(
        val device: DeviceResp,
        /** New CN firmware and every Syai sensor expose metadata through V3; keyA comes only from bindV3. */
        val requiresV3Bind: Boolean,
    )

    // ---- signature / headers ----

    private fun md5Hex(s: String): String {
        val d = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(d.size * 2)
        for (b in d) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }

    internal fun signForProfile(
        profile: OttaiRegistry.SessionProfile,
        deviceId: String,
        ts: Long,
        vararg args: String,
    ): String {
        val identity = sessionIdentity(profile)
        return md5Hex(identity.appName + identity.deviceId(deviceId) + ts + args.joinToString("") + SEED)
    }

    /**
     * cgmAuth/verify signer — CONFIRMED from live Frida capture on com.ottai.tag v1.55.0.
     * See AGENTS/docs/protocols/ottai/cgmauth-sign-formula.md for full evidence.
     *
     * Input: appName + deviceId + mac(UPPER) + paramStr(UPPER) + shaInfo(UPPER) + timestamp_ms + SEED
     * Digest: MD5, lowercase hex output.
     */
    internal fun cgmAuthVerifySign(
        profile: OttaiRegistry.SessionProfile,
        deviceId: String,
        timestampMillis: Long,
        mac: String,
        paramStr: String,
        shaInfo: String,
    ): String {
        val identity = sessionIdentity(profile)
        return cgmAuthVerifyIdentitySign(identity.appName, commonHeaderDeviceId(identity, deviceId),
            timestampMillis, mac, paramStr, shaInfo)
    }

    /** Sign the exact outgoing identity, including its already-prefixed deviceId header. */
    private fun cgmAuthVerifyIdentitySign(appName: String, headerDeviceId: String, timestampMillis: Long,
        mac: String, paramStr: String, shaInfo: String): String = md5Hex(
            appName +
                headerDeviceId +
                mac.uppercase(Locale.ROOT) +
                paramStr.uppercase(Locale.ROOT) +
                shaInfo.uppercase(Locale.ROOT) +
                timestampMillis.toString() +
                SEED,
        )

    internal fun cgmAuthVerifyRequestBody(
        mac: String,
        paramStr: String,
        shaInfo: String,
        sign: String,
        timestampMillis: Long,
    ): JSONObject = JSONObject().apply {
        put("mac", mac)
        // The official cgmAuth builder receives the BLE hex strings uppercase and places those
        // same strings in the request map. Lowercasing only the body made it differ from the
        // captured request even though the MD5 preimage had already been corrected.
        put("paramStr", paramStr.uppercase(Locale.ROOT))
        put("shaInfo", shaInfo.uppercase(Locale.ROOT))
        put("sign", sign)
        // Dart DateTime stores microseconds internally; the official caller's divide-by-1000
        // produces epoch milliseconds, then reuses that exact string in the signer and body.
        put("timestamp", timestampMillis.toString())
    }

    private fun activeProfile(ctx: Context, apiBase: String): OttaiRegistry.SessionProfile =
        profileFor(apiBase, OttaiRegistry.loadSessionProfile(ctx))

    /** The stored profile where the backend issues it; a Global token from before stays WATCH. */
    internal fun profileFor(apiBase: String, stored: OttaiRegistry.SessionProfile): OttaiRegistry.SessionProfile =
        when {
            apiBase == OttaiConstants.API_BASE && stored == OttaiRegistry.SessionProfile.CN_PHONE -> stored
            apiBase == OttaiConstants.API_BASE_GLOBAL && stored == OttaiRegistry.SessionProfile.GLOBAL_PHONE -> stored
            apiBase == OttaiConstants.API_BASE_SYAI && stored == OttaiRegistry.SessionProfile.SYAI_PHONE -> stored
            else -> OttaiRegistry.SessionProfile.WATCH
        }

    /**
     * Backends whose session can sign /cgmAuth/verify and bindV3. CN accepts only the current
     * phone identity there. Syai retired validateDeviceByMacV2 and legacy composite/bind (Spring
     * 404, 2026-10-12) and serves the same V3 routes to the watch identity it issues tokens to —
     * a watch-signed verify got past the signature check to DEVICE_AUTH_KEY_INDEX_ERROR on a dummy
     * challenge, where a wrong sign is User_SignatureInvalid. Ottai global gates those routes for
     * the watch identity since November 2026; only a GLOBAL_PHONE session gets past them.
     */
    internal fun supportsActiveAuth(apiBase: String, profile: OttaiRegistry.SessionProfile): Boolean =
        when (apiBase) {
            OttaiConstants.API_BASE -> profile == OttaiRegistry.SessionProfile.CN_PHONE
            OttaiConstants.API_BASE_GLOBAL -> profile == OttaiRegistry.SessionProfile.GLOBAL_PHONE
            OttaiConstants.API_BASE_SYAI -> true
            else -> false
        }

    internal fun requiresGlobalSignIn(apiBase: String, profile: OttaiRegistry.SessionProfile): Boolean =
        apiBase == OttaiConstants.API_BASE_GLOBAL && profile != OttaiRegistry.SessionProfile.GLOBAL_PHONE

    internal fun requiresGlobalSignIn(ctx: Context): Boolean =
        OttaiRegistry.loadAccessToken(ctx).isNotBlank() && requiresGlobalSignIn(base(ctx), activeProfile(ctx, base(ctx)))

    /** A signed-in session on a backend that can run the V3 Active Auth bootstrap. */
    fun activeAuthSessionAvailable(ctx: Context): Boolean {
        if (OttaiRegistry.loadAccessToken(ctx).isBlank()) return false
        val apiBase = base(ctx)
        return supportsActiveAuth(apiBase, activeProfile(ctx, apiBase))
    }

    /**
     * Read-only V2 validation has to give way to V3 when the backend answers
     * AppDevice_Upgrade_Version (CN, new firmware) or no longer routes V2 at all: HTTP 404 on Syai
     * since October 2026, and 500 NET_SECURITY_SYSTEM_ERROR on Ottai global since November 2026.
     * Global answers every route its app dropped that way (accountLogin too); Ottai global 1.51.1
     * only calls validateDeviceByMacV3.
     */
    internal fun shouldValidateViaV3(
        apiBase: String,
        profile: OttaiRegistry.SessionProfile,
        v2Failure: CloudFailure?,
    ): Boolean {
        if (v2Failure == null || !supportsActiveAuth(apiBase, profile)) return false
        return v2Failure.code.equals(BIZ_UPGRADE_VERSION, ignoreCase = true) ||
            v2Failure.httpStatus == 404 ||
            (apiBase == OttaiConstants.API_BASE_GLOBAL && v2Failure.httpStatus == 500 &&
                v2Failure.code.equals(BIZ_NET_SECURITY_SYSTEM_ERROR, ignoreCase = true))
    }

    private fun requestDeviceId(ctx: Context, profile: OttaiRegistry.SessionProfile): String =
        if (profile == OttaiRegistry.SessionProfile.CN_PHONE || profile == OttaiRegistry.SessionProfile.SYAI_PHONE) {
            OttaiRegistry.loadCnHeaderDeviceId(ctx)
        } else {
            OttaiRegistry.loadOrCreateDeviceId(ctx)
        }

    private fun headers(
        ctx: Context,
        ts: Long,
        apiBase: String,
        authorizationOverride: String? = null,
        profileOverride: OttaiRegistry.SessionProfile? = null,
    ): MutableMap<String, String> {
        val token = authorizationOverride ?: OttaiRegistry.loadAccessToken(ctx)
        val profile = profileOverride ?: activeProfile(ctx, apiBase)
        val deviceId = requestDeviceId(ctx, profile)
        if (profile == OttaiRegistry.SessionProfile.CN_PHONE) {
            return cnPhoneHeaders(
                deviceId = deviceId,
                accessToken = token,
                timestamp = ts,
                traceId = UUID.randomUUID().toString(),
            ).toMutableMap().apply {
                if (token.isBlank()) remove("Authorization")
            }
        }
        if (profile == OttaiRegistry.SessionProfile.GLOBAL_PHONE) {
            return globalPhoneHeaders(
                deviceId = deviceId,
                accessToken = token,
                timestamp = ts,
                traceId = UUID.randomUUID().toString(),
            ).toMutableMap()
        }
        val identity = sessionIdentity(profile)
        val offsetSec = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000
        if (profile == OttaiRegistry.SessionProfile.SYAI_PHONE) {
            val locale = Locale.getDefault()
            return mutableMapOf(
                "appName" to identity.appName,
                "packageName" to identity.packageName,
                "deviceId" to identity.deviceId(deviceId),
                "ua" to "Android",
                "deviceModel" to android.os.Build.MODEL,
                "language" to locale.language,
                "country" to locale.country,
                "region" to locale.country,
                "timezone" to offsetSec.toString(),
                "timeZoneName" to TimeZone.getDefault().id,
                "unit" to "mmol_L",
                "timestamp" to ts.toString(),
                "traceId" to UUID.randomUUID().toString(),
            ).apply {
                putAll(syaiVersionHeaders)
                if (token.isNotBlank()) {
                    put("Authorization", token)
                    put("customerId", OttaiRegistry.loadUserId(ctx))
                }
            }
        }
        val h = mutableMapOf(
            "appName" to identity.appName,
            "versionName" to "1.1.0",
            "versionCode" to "244301",
            "packageName" to identity.packageName,
            "ua" to "Android_Watch_Ottai_Arc",
            "timezone" to offsetSec.toString(),
            "timeZoneName" to TimeZone.getDefault().id,
            "language" to Locale.getDefault().language,
            "traceId" to "trace_testtest",
            "timestamp" to ts.toString(),
            "country" to "zh_CN",
            "deviceId" to identity.deviceId(deviceId),
        )
        // Geoblock bypass — forge a CN source IP ONLY for the CN backend (api.ottai.com), which is
        // geoblocked to China and REQUIRES a CN IP. The GLOBAL (seas.ottai.com) and SYAI (api.syai.com)
        // backends serve non-China users; forging a CN IP there makes the request look cross-region and
        // the backend rejects the session (AuthFailed_TokenInvalid, accountLogin biz=Error). The official
        // global app sends no forwarded headers and works from any region, so we mirror that here.
        // (Web-API calls already omit these — see webHeaders.)
        if (apiBase == OttaiConstants.API_BASE) {
            h["X-Forwarded-For"] = OttaiConstants.CN_FORWARD_IP
            h["X-Real-IP"] = OttaiConstants.CN_FORWARD_IP
            h["CF-Connecting-IP"] = OttaiConstants.CN_FORWARD_IP
            h["True-Client-IP"] = OttaiConstants.CN_FORWARD_IP
        }
        if (token.isNotBlank()) h["Authorization"] = token
        return h
    }

    /** Client identity used by current Ottai Global phone-app sessions (com.ottai.seas 1.53.5). */
    internal fun globalPhoneHeaders(
        deviceId: String,
        accessToken: String,
        timestamp: Long,
        traceId: String,
        deviceModel: String = android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android",
        locale: Locale = Locale.getDefault(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Map<String, String> {
        val identity = sessionIdentity(OttaiRegistry.SessionProfile.GLOBAL_PHONE)
        val offsetSec = timeZone.getOffset(timestamp) / 1000
        val country = locale.country.ifBlank { "GB" }
        return linkedMapOf(
            "appName" to identity.appName,
            "packageName" to identity.packageName,
            "ua" to "Android",
            "deviceModel" to deviceModel,
            "deviceId" to identity.deviceId(deviceId),
            "language" to locale.language.ifBlank { "en" },
            "country" to country,
            "region" to country,
            "timezone" to offsetSec.toString(),
            "timeZoneName" to timeZone.id,
            "unit" to "mmol_L",
            "timestamp" to timestamp.toString(),
            "traceId" to traceId,
        ).apply {
            putAll(OttaiConstants.GLOBAL_PHONE_VERSION_HEADERS)
            if (accessToken.isNotBlank()) put("Authorization", accessToken)
        }
    }

    /** Client identity used by current CN phone-app sessions. */
    internal fun cnPhoneHeaders(
        deviceId: String,
        accessToken: String,
        timestamp: Long,
        traceId: String,
    ): Map<String, String> {
        val identity = sessionIdentity(OttaiRegistry.SessionProfile.CN_PHONE)
        return mapOf(
            "User-Agent" to "Dart/3.8 (dart:io)",
            "ua" to "Android",
            "deviceId" to commonHeaderDeviceId(identity, deviceId),
            "applicationType" to "ottai_main",
            "appName" to identity.appName,
            "versionCode" to "263121",
            "country" to "CN",
            "language" to "zh",
            "timezone" to "28800",
            "packageName" to identity.packageName,
            "productModel" to "MB",
            "unit" to "mmol_L",
            "timeZoneName" to "Asia/Shanghai",
            "deviceModel" to "SM-A205FN",
            "versionName" to "1.55.0",
            "X-Forwarded-For" to OttaiConstants.CN_FORWARD_IP,
            "X-Real-IP" to OttaiConstants.CN_FORWARD_IP,
            "CF-Connecting-IP" to OttaiConstants.CN_FORWARD_IP,
            "True-Client-IP" to OttaiConstants.CN_FORWARD_IP,
            "timestamp" to timestamp.toString(),
            "traceId" to traceId,
            "Authorization" to accessToken,
        )
    }

    private fun now(): Long = System.currentTimeMillis()

    // ---- API ----

    /** Backend host for the signed-in account (CN api.ottai.com vs global seas.ottai.com). */
    private fun base(ctx: Context): String = OttaiRegistry.loadApiBase(ctx)

    /**
     * The composite bind endpoint requires a deviceVersion even when Syai or global Ottai allows
     * recovering a sensor which is not present in the signed-in account. These values come from
     * exported sensors and are used only as bind request metadata; the response remains
     * authoritative for the recovered sensor's persisted version and materials.
     */
    internal const val SYAI_MATERIAL_BIND_DEVICE_VERSION = "E1.1.4(V1.7.S2530.1)"
    internal const val GLOBAL_MATERIAL_BIND_DEVICE_VERSION = "vE1.2.3(V1.7.SH2542.1)"
    internal fun materialBindDeviceVersion(
        apiBase: String,
        selectedDeviceVersion: String?,
        failureCode: String?,
    ): String? {
        selectedDeviceVersion?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        if (!failureCode.equals(BIZ_OUT_OF_PRODUCE_TIME, ignoreCase = true)) return null
        return when (apiBase) {
            OttaiConstants.API_BASE_SYAI -> SYAI_MATERIAL_BIND_DEVICE_VERSION
            OttaiConstants.API_BASE_GLOBAL -> GLOBAL_MATERIAL_BIND_DEVICE_VERSION
            else -> null
        }
    }

    fun materialBindDeviceVersion(
        ctx: Context,
        selectedDeviceVersion: String?,
        failureCode: String?,
    ): String? = materialBindDeviceVersion(base(ctx), selectedDeviceVersion, failureCode)

    /** GET /user/apiToken — sig over (ts). Returns the apiToken or null. */
    fun getApiToken(
        ctx: Context,
        apiBase: String = base(ctx),
        authorizationOverride: String? = null,
        profileOverride: OttaiRegistry.SessionProfile? = null,
    ): String? {
        val ts = now()
        val profile = profileOverride ?: activeProfile(ctx, apiBase)
        val deviceId = requestDeviceId(ctx, profile)
        val sig = signForProfile(profile, deviceId, ts)
        val result = httpGetWithResult(
            apiBase + OttaiConstants.EP_API_TOKEN,
            mapOf("signature" to sig),
            headers(ctx, ts, apiBase, authorizationOverride, profile),
        )
        return if (result.failure == null) result.body?.let(::parseApiToken) else null
    }

    internal fun parseApiToken(response: JSONObject): String? {
        val data = response.opt("data")
        return (data as? String).orEmptyIfNull().ifBlank {
            ((data as? JSONObject)?.opt("apiToken") as? String).orEmptyIfNull()
        }.ifBlank { (response.opt("apiToken") as? String).orEmptyIfNull() }.takeIf { it.isNotBlank() }
    }

    /** POST /user/smsCode — needs apiToken; sig over (phone, apiToken). Returns requestId. */
    fun requestSmsCode(ctx: Context, phone: String, phoneCode: String = "86"): String? {
        val profile = OttaiRegistry.SessionProfile.CN_PHONE
        val apiToken = getApiToken(ctx, OttaiConstants.API_BASE, "", profile) ?: run { if (lastFailure == null) lastFailure = CloudFailure("apiToken failed"); Log.w(TAG, "apiToken failed"); return null }
        val ts = now()
        val deviceId = requestDeviceId(ctx, profile)
        val ph = normalizePhone(phone)
        val body = JSONObject().apply {
            put("phoneCode", phoneCode)
            put("phone", ph)
            put("apiToken", apiToken)
            // smsType=1 (login). REQUIRED: without it the server still sends the SMS and
            // returns a requestId, but provisions the code under the wrong type, so the
            // subsequent smsLogin always fails with Sms_CodeInvalid. Not part of the signature.
            put("smsType", 1)
            put("signature", signForProfile(profile, deviceId, ts, ph, apiToken))
        }
        val resp = httpPostJson(
            OttaiConstants.API_BASE + OttaiConstants.EP_SMS_CODE,
            body.toString(),
            headers(ctx, ts, OttaiConstants.API_BASE, "", profile),
        )
        return resp?.optStringDeep("data")
    }

    /** POST /user/smsLogin — sig over (requestId, phone, validCode). Persists creds. */
    fun smsLogin(
        ctx: Context,
        phone: String,
        code: String,
        requestId: String,
        phoneCode: String = "86",
    ): LoginResult? {
        val profile = OttaiRegistry.SessionProfile.CN_PHONE
        val ts = now()
        val deviceId = requestDeviceId(ctx, profile)
        val ph = normalizePhone(phone)
        val body = JSONObject().apply {
            put("phoneCode", phoneCode)
            put("phone", ph)
            put("validCode", code)
            put("requestId", requestId)
            put("signature", signForProfile(profile, deviceId, ts, requestId, ph, code))
        }
        val resp = httpPostJson(
            OttaiConstants.API_BASE + OttaiConstants.EP_SMS_LOGIN,
            body.toString(),
            headers(ctx, ts, OttaiConstants.API_BASE, "", profile),
        ) ?: return null
        val data = resp.optJSONObject("data") ?: resp.optJSONObject("result") ?: return null
        val result = mobileLoginResult(data)
        if (result.ok) {
            saveMobileSession(ctx, OttaiConstants.API_BASE, result, profile)
            Log.i(TAG, "CN login session profile=cn_phone")
        }
        return result
    }

    /** GET /device/validateDeviceByMacV2 — sig over (mac). Read-only, no sensor change. */
    /**
     * Global-app login: account (email or phone) + password, no SMS. POSTs the confirmed
     * `/user/accountLogin` (it needs an apiToken in the body, same as smsCode). The exact
     * signature arg-order isn't capturable from the Flutter global app, so a few orderings
     * are tried with a fresh apiToken each (a wrong signature is rejected pre-auth, so it
     * isn't a failed-login attempt). Persists creds on success; see [lastError] otherwise.
     */
    fun passwordLogin(
        ctx: Context,
        account: String,
        password: String,
        base: String = OttaiConstants.API_BASE_GLOBAL,
        authorizationOverride: String? = null,
    ): LoginResult? {
        val acct = account.trim()
        if (acct.isBlank() || password.isBlank()) { lastFailure = CloudFailure("account/password required"); return null }
        if (base == OttaiConstants.API_BASE_GLOBAL) {
            // A legacy watch token can sign in but cannot set up a Global sensor.
            return globalThirdLogin(ctx, acct, password).second
        }
        // Username + password login on a GLOBAL backend (seas.ottai.com / api.syai.com) — same
        // API + signature scheme, different host. The server keys on the account USERNAME, which
        // is a server-assigned RANDOM string (verified: NOT derived from the email), so the email
        // cannot be used here — email sign-in goes through the web API (see mailLogin). Password
        // is PLAINTEXT; sig arg-order = sign(apiToken, account, password). SINGLE attempt only —
        // a wrong password is a real failed-login attempt, so do NOT retry variants (lockout).
        // A login must not carry whatever token is still stored from an earlier session (a stale
        // or web-only JWT): with no override, send no Authorization header at all.
        val authorization = authorizationOverride ?: ""
        val profile = OttaiRegistry.SessionProfile.WATCH
        val apiToken = getApiToken(ctx, base, authorization, profile)
            ?: run { if (lastFailure == null) lastFailure = CloudFailure("apiToken failed"); return null }
        val ts = now()
        val deviceId = requestDeviceId(ctx, OttaiRegistry.SessionProfile.WATCH)
        val body = JSONObject().apply {
            put("account", acct)
            put("username", acct)
            put("userName", acct)
            put("password", password)
            put("apiToken", apiToken)
            put("signature", signForProfile(OttaiRegistry.SessionProfile.WATCH, deviceId, ts, apiToken, acct, password))
        }
        val resp = httpPostJson(
            base + OttaiConstants.EP_ACCOUNT_LOGIN,
            body.toString(),
            headers(ctx, ts, base, authorization, profile),
        ) ?: return null
        val data = resp.optJSONObject("data") ?: resp.optJSONObject("result") ?: return null
        val result = mobileLoginResult(data)
        if (result.ok) {
            saveMobileSession(ctx, base, result)
            Log.i(TAG, "${if (base == OttaiConstants.API_BASE_SYAI) "Syai mobile" else "password"} login ok")
            return result
        }
        return null
    }

    private fun saveMobileSession(
        ctx: Context,
        base: String,
        result: LoginResult,
        profile: OttaiRegistry.SessionProfile = OttaiRegistry.SessionProfile.WATCH,
    ) {
        OttaiRegistry.saveCloudSession(ctx, base, profile, result)
    }

    internal enum class GlobalLoginAnswer { SIGNED_IN, REFUSED, NO_ANSWER }

    /**
     * What a Global login reply means for the next step. A business code is the server's verdict
     * on these credentials: stop, never send the password to another route (lockout). No answer
     * (transport, 5xx, a missing route, an empty body) lets the caller try the legacy chain.
     */
    internal fun globalLoginAnswer(failure: CloudFailure?, result: LoginResult?): GlobalLoginAnswer = when {
        failure == null && result?.ok == true -> GlobalLoginAnswer.SIGNED_IN
        failure != null && failure.code.isNotBlank() && !failure.isServerUnreachable &&
            failure.httpStatus != 404 -> GlobalLoginAnswer.REFUSED
        else -> GlobalLoginAnswer.NO_ANSWER
    }

    /** Global sign-in request: an email goes to thirdLoginByPassword, a username to variousLogin type 3. */
    internal fun globalLoginRequest(
        identifier: String,
        encryptInfo: String,
        apiToken: String,
        signature: String,
    ): Pair<String, JSONObject> {
        val body = JSONObject().apply {
            put("uuid", UUID.randomUUID().toString().replace("-", ""))
            put("encryptInfo", encryptInfo)
            put("apiToken", apiToken)
            put("source", 5)
            put("signature", signature)
        }
        if (identifier.contains('@')) return OttaiConstants.EP_THIRD_LOGIN_BY_PASSWORD to body
        // Live 2026-11-15: type 3 + the username signs in; types 1 and 2 refuse it as a wrong
        // password (type 2 is the email login). The server's DTO reads `type`; the app also
        // sends the username in clear next to encryptInfo.
        body.put("type", GLOBAL_USERNAME_LOGIN_TYPE)
        body.put("loginType", GLOBAL_USERNAME_LOGIN_TYPE)
        body.put("username", identifier)
        return OttaiConstants.EP_VARIOUS_LOGIN to body
    }

    private const val GLOBAL_USERNAME_LOGIN_TYPE = 3

    /**
     * Ottai Global email sign-in as the official app 1.51 does it: mobile
     * `/user/login/thirdLoginByPassword` on the secure route, the email plus password in the
     * web-style AES encryptInfo, signed like every watch-profile call. One reply carries the whole
     * mobile session (accessToken, glucoseSecretKey, userId), and device calls accept it under the
     * watch identity (verified 2026-11-13). It replaces web login + getUser + accountLogin, whose
     * last step now fails with 500 NET_SECURITY_SYSTEM_ERROR. thirdLoginByPassword refuses a
     * username with User_InvalidParams (a failed login attempt), so a username goes to the app's
     * `/user/login/variousLogin` as type 3 instead ([globalLoginRequest]).
     */
    private fun globalThirdLogin(ctx: Context, identifier: String, password: String): Pair<GlobalLoginAnswer, LoginResult?> {
        val base = OttaiConstants.API_BASE_GLOBAL
        val profile = OttaiRegistry.SessionProfile.GLOBAL_PHONE
        val apiToken = getApiToken(ctx, base, "", profile) ?: return GlobalLoginAnswer.NO_ANSWER to null
        val ts = now()
        val deviceId = requestDeviceId(ctx, profile)
        val (endpoint, body) = globalLoginRequest(
            identifier,
            webEncrypt(JSONObject().put("username", identifier).put("password", password).toString()),
            apiToken,
            signForProfile(profile, deviceId, ts, apiToken, identifier, password),
        )
        val reply = requestWithResult(
            "POST",
            base + endpoint,
            body.toString(),
            headers(ctx, ts, base, "", profile) + ("Content-Type" to "application/json;charset=UTF-8"),
        )
        val result = (reply.body?.optJSONObject("data") ?: reply.body?.optJSONObject("result"))
            ?.let(::mobileLoginResult)
        val answer = globalLoginAnswer(reply.failure, result)
        if (answer == GlobalLoginAnswer.SIGNED_IN && result != null) {
            saveMobileSession(ctx, base, result, profile)
            Log.i(TAG, "Global login ok route=${endpoint.substringAfterLast('/')}")
            return answer to result
        }
        if (reply.failure == null) lastFailure = CloudFailure("login returned no session")
        return answer to null
    }

    /** POST /user/logout (best-effort) and clear all locally-stored account credentials. */
    fun logout(ctx: Context) {
        runCatching {
            val ts = now()
            httpPostJson(base(ctx) + OttaiConstants.EP_LOGOUT, "{}", headers(ctx, ts, base(ctx)))
        }
        clearSession(ctx)
    }

    /**
     * Drop the stored account session without telling the backend. For a session the backend has
     * already rejected ([BIZ_TOKEN_INVALID]) /user/logout would only 401 again; what matters is
     * that the app stops presenting the account as signed in.
     */
    fun clearSession(ctx: Context) {
        OttaiRegistry.saveCloudSession(ctx, OttaiConstants.API_BASE, null, null)
        OttaiRegistry.saveAccountLogin(ctx, null)
    }

    fun validateByMac(ctx: Context, mac: String): DeviceResp? =
        validateForSetup(ctx, mac)?.device?.takeIf { it.keyA.isNotBlank() }

    internal data class SensorIdLookup(val sensorId: String?, val failure: CloudFailure? = null)

    /** Read-only box-serial lookup. A serial must never be used as a cloud MAC or BLE address. */
    internal fun resolveSetupSensorId(ctx: Context, input: String): SensorIdLookup {
        val apiBase = base(ctx)
        return resolveSetupSensorId(input, apiBase) { path, body ->
            requestWithResult("POST", apiBase + path, body.toString(),
                headers(ctx, now(), apiBase) + ("Content-Type" to "application/json;charset=UTF-8"))
        }
    }

    internal fun resolveSetupSensorId(
        input: String,
        apiBase: String,
        lookup: (String, JSONObject) -> CloudRequestResult,
    ): SensorIdLookup {
        val code = OttaiConstants.extractSetupCode(input)
        if (OttaiConstants.looksLikeMac(code)) return SensorIdLookup(OttaiConstants.canonicalSensorId(code))
        if (!OttaiConstants.isBoxSerial(code)) return SensorIdLookup(null, CloudFailure("sensor_code_invalid"))
        // CN 1.63 builder 0x8fa9dc: POST {mac, colorBoxTailSn}; response data.mac.
        // The global 1.33 client names the corresponding route getDeviceMacOrSnInfo2.
        val paths = if (apiBase == OttaiConstants.API_BASE) listOf(OttaiConstants.EP_MAC_OR_SN_INFO)
            else listOf(OttaiConstants.EP_MAC_OR_SN_INFO_V2, OttaiConstants.EP_MAC_OR_SN_INFO)
        for ((index, path) in paths.withIndex()) {
            val result = lookup(path, JSONObject().put("mac", JSONObject.NULL).put("colorBoxTailSn", code))
            if (result.failure != null) {
                if (result.failure.httpStatus == 404 && index < paths.lastIndex) continue
                return SensorIdLookup(null, result.failure)
            }
            val mac = result.body?.optJSONObject("data")?.optString("mac")
            if (OttaiConstants.looksLikeMac(mac)) return SensorIdLookup(OttaiConstants.canonicalSensorId(mac))
            return SensorIdLookup(null, CloudFailure("sensor_lookup_invalid_response"))
        }
        return SensorIdLookup(null, CloudFailure("sensor_lookup_failed"))
    }

    /**
     * Read-only validation. Existing sensors retain the proven V2 GET flow. Current CN firmware
     * answers V2 with AppDevice_Upgrade_Version, and Syai no longer routes V2 at all; both require
     * a V3 JSON POST ([shouldValidateViaV3]). That response carries authoritative device metadata
     * but deliberately no keyA.
     */
    fun validateForSetup(ctx: Context, mac: String): DeviceValidation? =
        validateForSetupWithResult(ctx, mac).value

    internal data class DeviceLookup<T>(val value: T?, val failure: CloudFailure? = null)

    internal fun validateForSetupWithResult(ctx: Context, mac: String): DeviceLookup<DeviceValidation> {
        val canonical = OttaiConstants.canonicalSensorId(mac)
        if (canonical.isBlank()) return DeviceLookup(null)
        val apiBase = base(ctx)
        val ts = now()
        val profile = activeProfile(ctx, apiBase)
        val deviceId = requestDeviceId(ctx, profile)
        Log.i(TAG, "validate session profile=${profile.name.lowercase(Locale.ROOT)}")
        val v2 = httpGetWithResult(
            apiBase + OttaiConstants.EP_VALIDATE_BY_MAC,
            mapOf("mac" to canonical, "signature" to signForProfile(profile, deviceId, ts, canonical)),
            headers(ctx, ts, apiBase, profileOverride = profile),
        )
        v2.body?.takeIf { v2.failure == null }?.let { resp ->
            parseDeviceResp(resp)?.takeIf { it.mac.isBlank() || OttaiConstants.canonicalSensorId(it.mac) == canonical }
                ?.let { return DeviceLookup(DeviceValidation(it, requiresV3Bind = false)) }
        }
        if (!shouldValidateViaV3(apiBase, profile, v2.failure)) return DeviceLookup(null, v2.failure)

        val v3Ts = now()
        val body = JSONObject().apply {
            put("mac", canonical)
            put("signature", signForProfile(profile, deviceId, v3Ts, canonical))
        }
        val v3Headers = headers(ctx, v3Ts, apiBase, profileOverride = profile) +
            ("Content-Type" to "application/json;charset=UTF-8") +
            if (profile == OttaiRegistry.SessionProfile.GLOBAL_PHONE) mapOf("productModel" to "M8") else emptyMap()
        val v3 = requestWithResult(
            "POST",
            apiBase + OttaiConstants.EP_VALIDATE_BY_MAC_V3,
            body.toString(),
            v3Headers,
        )
        if (v3.failure != null) return DeviceLookup(null, v3.failure)
        val device = v3.body?.let { parseDeviceResp(it, requireKeyA = false) }
            ?.takeIf { it.mac.isBlank() || OttaiConstants.canonicalSensorId(it.mac) == canonical }
            ?: return DeviceLookup(null, CloudFailure("validation_identity"))
        Log.i(TAG, "V3 validation ok")
        if (apiBase == OttaiConstants.API_BASE_SYAI && device.activeTime <= 0L && device.keyA.isBlank()) {
            OttaiRegistry.rememberSyaiValidationPreheat(ctx, canonical, device.preheatPeriodTime)
        }
        // The BLE Active Auth chain binds later, on its own connection; keep the version the
        // server validated so bindV3 can repeat it exactly.
        OttaiRegistry.saveLastValidatedDeviceVersion(ctx, canonical, device.deviceVersion)
        return DeviceLookup(DeviceValidation(device, requiresV3Bind = true))
    }

    internal enum class BindContract { LEGACY, V3 }

    /**
     * Build the composite-bind bodies. Recovered 2026-08-22 from the official builder pair
     * (0x7aec04 → branches at 0x7aee10 / 0x7aef88): BOTH endpoints send
     * {mac, deviceType:"cgm", deviceVersion, activeTime, userId, newBindType:2} — the earlier
     * sign/colorBoxTailSn/keyC/boardType model was a pool-adjacency misattribution (those are
     * fields of the server's device-record response, echoed by UI code, never sent on bind).
     * Syai reports interpret activeTime as epoch milliseconds for both preparation and activation.
     * Ottai CN and Global V3 use epoch seconds. Legacy binds use milliseconds.
     */
    internal fun bindRequestBody(
        mac: String,
        deviceVersion: String,
        userId: String?,
        activeTimeMs: Long,
        contract: BindContract,
        apiBase: String,
    ): JSONObject = JSONObject().apply {
        put("mac", mac)
        put("deviceType", "cgm")
        put("deviceVersion", deviceVersion)
        val usesSeconds = contract == BindContract.V3 && apiBase != OttaiConstants.API_BASE_SYAI
        put("activeTime", if (usesSeconds) activeTimeMs / 1_000L else activeTimeMs)
        if (!userId.isNullOrBlank()) put("userId", userId)
        when (contract) {
            BindContract.LEGACY -> Unit
            BindContract.V3 -> put("newBindType", 2)
        }
    }

    internal fun syaiActivationBindBody(mac: String, version: String, startMs: Long) =
        JSONObject().put("mac", mac).put("deviceType", "cgm").put("deviceVersion", version)
            .put("activeTime", startMs).put("newBindType", 1).put("deviceInfo", "")

    private val syaiBinding = SyaiBindingOperations()

    internal fun finishPendingSyaiActivation(
        ctx: Context,
        id: String,
        version: String,
        pending: OttaiRegistry.PendingSyaiBind,
        post: (String, JSONObject, Map<String, String>) -> CloudRequestResult = ::postActivationRequest,
    ): Boolean {
        var bound: JSONObject? = null
        return syaiBinding.finish(
            pending = { OttaiRegistry.pendingSyaiBind(ctx, id) == pending },
            bind = {
                val session = OttaiRegistry.cloudSession(ctx)
                if (!pending.matches(session) || session.accessToken.isBlank()) return@finish false
                bound = finishSyaiActivation(ctx, id, version, pending.startMs, session, post)
                bound != null
            },
            clear = {
                val device = bound?.let { parseDeviceResp(it, requireKeyA = false) }
                val preheatMs = device?.takeIf {
                    OttaiConstants.looksLikeMac(it.mac) &&
                        OttaiConstants.canonicalSensorId(it.mac) == OttaiConstants.canonicalSensorId(id)
                }?.preheatPeriodTime ?: 0L
                OttaiRegistry.clearPendingSyaiBind(ctx, id, pending, preheatMs)
            },
        )
    }

    private fun postActivationRequest(url: String, body: JSONObject, headers: Map<String, String>): CloudRequestResult =
        requestWithResult("POST", url, body.toString(), headers + ("Content-Type" to "application/json;charset=UTF-8"))

    private fun finishSyaiActivation(
        ctx: Context,
        id: String,
        version: String,
        startMs: Long,
        session: OttaiRegistry.CloudSession,
        post: (String, JSONObject, Map<String, String>) -> CloudRequestResult,
    ): JSONObject? {
        val api = session.apiBase
        val mac = OttaiConstants.canonicalSensorId(id)
        fun send(path: String, body: JSONObject): CloudRequestResult =
            post(api + path, body, headers(ctx, now(), api, session.accessToken, profileFor(api, session.profile)))

        fun mark(state: Int) = send(OttaiConstants.PREFIX + "/deviceBind/markDeviceStatus",
            JSONObject().put("mac", mac).put("state", state).put("duration", 5))

        mark(1)
        return try {
            val result = send(OttaiConstants.EP_BIND_V3, syaiActivationBindBody(mac, version, startMs))
            result.body.takeIf { result.failure == null }
        } finally {
            mark(0)
        }
    }

    /** POST /deviceBind/composite/bind — unsigned; binds the cloud account and returns keyA. */
    fun bind(ctx: Context, mac: String, deviceVersion: String, userId: String): DeviceResp? =
        bind(ctx, mac, deviceVersion, userId, BindContract.LEGACY)

    /**
     * Current CN material bind for devices whose read-only validation selected the V3 contract.
     * Requires a signed-in session ([OttaiRegistry.loadUserId]) and an Active Auth handshake that
     * completed server-side — without it the server answers DEVICE_AUTH_ILLEGAL_ERROR.
     */
    fun bindV3(ctx: Context, mac: String, deviceVersion: String): DeviceResp? =
        bind(ctx, mac, deviceVersion, OttaiRegistry.loadUserId(ctx), BindContract.V3)

    /**
     * Result of the server-mediated V3 `Active_Auth` handshake. The server takes the sensor-read
     * authDev/authFlag and returns the values to write back — char mapping from the ottag1
     * decompile: [authHost] -> char 1756ef6e, [authFlag] -> char 785022c6. [keyB]/[cf] are extra
     * material whose write target is not yet confirmed. These are per-session handshake values, not
     * the persistent keyA secret.
     */
    data class V3AuthMaterial(
        val authHost: String,
        val authFlag: String,
        val keyB: String,
        val cf: String,
    ) {
        val ok: Boolean get() = authHost.isNotBlank() && authFlag.isNotBlank()
    }

    /**
     * POST /cgmAuth/verify — server side of the CN V3 Active_Auth. Sends the sensor-read
     * authDev/authFlag (hex) as `paramStr`; the server (which holds the sensor's keyA) returns
     * `auth`/`shaInfo`/`kb`/`cf` to write back to the sensor. Response field names are confirmed
     * from the decompile; the persisted common-header/key overrides remain runtime inputs. Wire
     * values are intentionally not logged. Returns null (leaving [lastFailure]) on any non-OK
     * response so the caller can fall back.
     */
    fun cgmAuthVerify(ctx: Context, mac: String, authDevHex: String, authFlagHex: String): V3AuthMaterial? {
        val canonical = OttaiConstants.canonicalSensorId(mac)
        if (canonical.isBlank()) { lastFailure = CloudFailure("verify requires mac"); return null }
        val apiBase = base(ctx)
        val profile = activeProfile(ctx, apiBase)
        val deviceId = requestDeviceId(ctx, profile)
        val ts = now()
        // paramStr = authDev (device param); shaInfo = authFlag, sent as its OWN field. The server
        // validates "shaInfo cannot be empty" independently of paramStr, so both must be present.
        val paramStr = authDevHex.uppercase(Locale.ROOT)
        val shaInfo = authFlagHex.uppercase(Locale.ROOT)
        Log.i(TAG, "AUTHWIRE cgmAuth/verify req macLen=${canonical.length} paramStrLen=${paramStr.length} shaInfoLen=${shaInfo.length}")
        val sign = cgmAuthVerifySign(profile, deviceId, ts, canonical, paramStr, shaInfo)
        val body = cgmAuthVerifyRequestBody(canonical, paramStr, shaInfo, sign, ts)
        val resp = httpPostJson(
            apiBase + OttaiConstants.EP_CGM_AUTH_VERIFY,
            body.toString(),
            // Gateway freshness and the captured signer both use the millisecond value.
            headers(ctx, ts, apiBase, profileOverride = profile),
            timeoutMs = 60_000,
        ) ?: return null
        val data = resp.optJSONObject("data") ?: resp.optJSONObject("result")
        val keys = data?.keys()?.asSequence()?.toList().orEmpty()
        val mat = V3AuthMaterial(
            authHost = data?.optString("auth").orEmpty(),
            authFlag = data?.optString("shaInfo").orEmpty(),
            keyB = data?.optString("kb").orEmpty(),
            cf = data?.optString("cf").orEmpty(),
        )
        Log.i(TAG, "AUTHWIRE cgmAuth/verify resp code=${lastFailure?.code ?: "OK"} dataFieldCount=${keys.size} " +
            "authLen=${mat.authHost.length} shaInfoLen=${mat.authFlag.length} kbLen=${mat.keyB.length} cfLen=${mat.cf.length}")
        return if (mat.ok) mat else null
    }

    private fun bind(
        ctx: Context,
        mac: String,
        deviceVersion: String,
        userId: String?,
        contract: BindContract,
    ): DeviceResp? {
        val canonical = OttaiConstants.canonicalSensorId(mac)
        if (canonical.isBlank() || deviceVersion.isBlank()) {
            lastFailure = CloudFailure("bind requires mac and deviceVersion")
            return null
        }
        if (contract == BindContract.V3 && userId.isNullOrBlank()) {
            lastFailure = CloudFailure("bindV3 requires a signed-in session (userId)")
            return null
        }
        val ts = now()
        val apiBase = base(ctx)
        val body = bindRequestBody(canonical, deviceVersion.trim(), userId, ts, contract, apiBase)
        val endpoint = if (contract == BindContract.V3) OttaiConstants.EP_BIND_V3 else OttaiConstants.EP_BIND
        val resp = httpPostJson(apiBase + endpoint, body.toString(), headers(ctx, ts, apiBase)) ?: return null
        return parseDeviceResp(resp)
    }

    /**
     * Bind only long enough to recover keyA/method/coefficient for a previously used account
     * sensor, then immediately unbind. Normal current-sensor setup should use validate/getBindDevice
     * before reaching this fallback.
     */
    fun bindForMaterials(
        ctx: Context,
        mac: String,
        deviceVersion: String,
        historicalActiveTimeMs: Long = 0L,
    ): DeviceResp? {
        val canonical = OttaiConstants.canonicalSensorId(mac)
        val userId = OttaiRegistry.loadUserId(ctx)
        val resp = bind(ctx, canonical, deviceVersion.trim(), userId, BindContract.LEGACY) ?: return null
        val bindFailure = lastFailure
        // The phone app waits before releasing the temporary binding. More importantly, never
        // return the synthetic activeTime=now from this request as the sensor's historical start.
        runCatching { Thread.sleep(TEMPORARY_UNBIND_DELAY_MS) }
        val released = runCatching { sendUnbind(ctx, canonical, OttaiRegistry.cloudSession(ctx), temporary = true).released }
            .onFailure { Log.w(TAG, "unbind after material fetch failed: ${it.message}") }
            .getOrDefault(false)
        if (!released) Log.w(TAG, "temporary material binding cleanup was not confirmed")
        lastFailure = bindFailure
        return sanitizeTemporaryBindResponse(resp, historicalActiveTimeMs)
    }

    internal fun sanitizeTemporaryBindResponse(
        response: DeviceResp,
        historicalActiveTimeMs: Long,
    ): DeviceResp = response.copy(activeTime = historicalActiveTimeMs.takeIf { it > 0L } ?: 0L)

    /** PUT /deviceBind/unBindDevice — release a cloud binding. */
    fun unbind(ctx: Context, mac: String): Boolean = unbindWithResult(ctx, mac).released

    fun unbindWithResult(ctx: Context, mac: String): UnbindResult {
        val session = OttaiRegistry.cloudSession(ctx)
        if (session.apiBase != OttaiConstants.API_BASE_SYAI) return sendUnbind(ctx, mac, session)
        return syaiBinding.unbind(
            release = { sendUnbind(ctx, mac, session) },
            clear = {
                OttaiRegistry.pendingSyaiBind(ctx, mac)?.takeIf { it.matches(session) }?.let {
                    OttaiRegistry.clearPendingSyaiBind(ctx, mac, it)
                }
            },
        )
    }

    internal fun unbindBody(canonical: String, apiBase: String, temporary: Boolean): JSONObject =
        JSONObject().apply {
            put("mac", canonical)
            put("deviceType", "cgm")
            // Global manual end-wear without a final sync. See docs/ottai-login-network-security.md.
            put("unbindType", if (apiBase == OttaiConstants.API_BASE_GLOBAL && !temporary) 20 else 0)
        }

    private fun sendUnbind(
        ctx: Context,
        mac: String,
        session: OttaiRegistry.CloudSession,
        temporary: Boolean = false,
    ): UnbindResult {
        val canonical = OttaiConstants.canonicalSensorId(mac)
        if (canonical.isBlank()) return UnbindResult(false, CloudFailure("unbind requires mac"))
        val ts = now()
        val body = unbindBody(canonical, session.apiBase, temporary)
        val apiBase = session.apiBase
        val requestHeaders = headers(ctx, ts, apiBase, session.accessToken, profileFor(apiBase, session.profile))
        return unbindResponseResult(
            httpPutJsonWithResult(apiBase + OttaiConstants.EP_UNBIND, body.toString(), requestHeaders),
        ) {
            // Keep the check on the account that issued the PUT, even across a sign-in change.
            requestWithResult(
                "GET", apiBase + OttaiConstants.EP_GET_BIND_DEVICE, null,
                headers(ctx, now(), apiBase, session.accessToken, profileFor(apiBase, session.profile)),
                publishFailure = false,
            )
        }
    }

    internal fun unbindResponseResult(
        result: CloudRequestResult,
        lookup: () -> CloudRequestResult,
    ): UnbindResult {
        val failure = result.failure ?: return UnbindResult(result.body != null)
        // Secure routes discard rejected bodies. The per-request failure retains the business
        // code, including AppDevice_EndUsing. Never repeat the destructive request.
        if (failure.httpStatus != 200 || failure.isTokenInvalid || failure.code.isBlank()) {
            return UnbindResult(false, failure)
        }
        val binding = lookup()
        val released = binding.failure == null && binding.body?.let(::explicitlyUnbound) == true
        // Avoid server messages and arbitrary response data in shared traces.
        val code = failure.code.takeIf { it.matches(Regex("[A-Za-z][A-Za-z0-9_]{0,63}")) } ?: "other"
        Log.w(TAG, "unbind biz=$code confirmedUnbound=$released lookupFailed=${binding.failure != null}")
        return UnbindResult(released, failure.takeUnless { released })
    }

    private fun explicitlyUnbound(body: JSONObject): Boolean {
        val fields = listOf("data", "result").filter(body::has)
        return fields.isNotEmpty() && fields.all { body.isNull(it) || body.optJSONObject(it)?.length() == 0 }
    }

    /** GET /deviceBind/getBindDevice — current account-bound sensor, no signature. */
    fun getBindDevice(ctx: Context): DeviceResp? = getBindDeviceWithResult(ctx).value

    internal fun getBindDeviceWithResult(ctx: Context): DeviceLookup<DeviceResp> {
        val ts = now()
        val resp = httpGetWithResult(
            base(ctx) + OttaiConstants.EP_GET_BIND_DEVICE,
            emptyMap(),
            headers(ctx, ts, base(ctx)),
        )
        return DeviceLookup(resp.body?.takeIf { resp.failure == null }?.let { parseDeviceResp(it) }, resp.failure)
    }

    /** One row of GET /deviceBind/list — a sensor the account has bound (now or before). */
    data class DeviceSummary(
        val mac: String,
        val serialNo: String,
        val deviceType: String,
        val deviceVersion: String,
        val bindTime: Long,
        val unbindTime: Long,
        /** Current-binding lookup overrides historical timestamps when available. */
        val boundToAccount: Boolean? = null,
        val serverDeviceId: Int = 0,
    ) {
        /** Still bound (vs. a previously-used sensor that was unbound). */
        val isActive: Boolean get() = boundToAccount ?: (unbindTime <= 0L)
    }

    data class AccountDevicesResult(val devices: List<DeviceSummary>?, val failure: CloudFailure? = null)

    /** Read-only account snapshot: history alone does not identify the current binding. */
    fun accountDevices(ctx: Context): AccountDevicesResult {
        val apiBase = base(ctx)
        val requestHeaders = headers(ctx, now(), apiBase)
        val history = httpGetWithResult(
            apiBase + OttaiConstants.EP_DEVICE_LIST,
            mapOf("pageSize" to "80", "pageNumber" to "1"),
            requestHeaders,
        )
        if (history.failure?.isTokenInvalid == true) return AccountDevicesResult(null, history.failure)
        val binding = httpGetWithResult(
            apiBase + OttaiConstants.EP_GET_BIND_DEVICE,
            emptyMap(),
            requestHeaders,
        )
        val result = accountDevicesResult(history, binding)
        Log.i(
            TAG,
            "account binding active=${result.devices?.any { it.isActive } == true} " +
                "rows=${result.devices?.size ?: 0} checked=${result.failure == null}",
        )
        if (result.failure != null) {
            Log.w(TAG, "account binding lookup failed http=${result.failure.httpStatus}")
        }
        return result
    }

    internal fun accountDevicesResult(
        history: CloudRequestResult,
        binding: CloudRequestResult,
    ): AccountDevicesResult {
        history.failure?.takeIf { it.isTokenInvalid }?.let { return AccountDevicesResult(null, it) }
        binding.failure?.let { return AccountDevicesResult(null, it) }
        val body = binding.body ?: return AccountDevicesResult(null, CloudFailure("Empty account binding response"))
        val data = body.optJSONObject("data") ?: body.optJSONObject("result")
        val vo = data?.optJSONObject("cgmDeviceRespVO") ?: data
        val mac = OttaiConstants.canonicalSensorId(vo?.optString("mac").orEmptyIfNull())
        val historyDevices = if (history.failure == null) history.body?.let(::parseDeviceSummaries).orEmpty() else emptyList()
        if (!OttaiConstants.looksLikeMac(mac)) {
            // Explicit null/empty data means no binding. An unfamiliar non-empty response must
            // not be presented as proof that a sensor is unbound.
            if (!explicitlyUnbound(body)) {
                return AccountDevicesResult(null, CloudFailure("Account binding response has no valid sensor MAC"))
            }
            if (history.failure != null) return AccountDevicesResult(null, history.failure)
            return AccountDevicesResult(historyDevices.map { it.copy(boundToAccount = false) })
        }
        val previous = historyDevices.firstOrNull { OttaiConstants.canonicalSensorId(it.mac) == mac }
        val current = DeviceSummary(
            mac = mac,
            serialNo = vo?.optString("serialNo").orEmptyIfNull().ifBlank { previous?.serialNo.orEmpty() },
            deviceType = vo?.optString("deviceType").orEmptyIfNull().ifBlank { "cgm" },
            deviceVersion = vo?.optString("deviceVersion").orEmptyIfNull().ifBlank { previous?.deviceVersion.orEmpty() },
            bindTime = data?.optLongLoose("bindTime")?.takeIf { it > 0L }
                ?: vo?.optLongLoose("bindTime")?.takeIf { it > 0L } ?: previous?.bindTime ?: 0L,
            unbindTime = 0L,
            boundToAccount = true,
            serverDeviceId = vo?.optInt("id") ?: 0,
        )
        return AccountDevicesResult(
            listOf(current) + historyDevices
                .filter { OttaiConstants.canonicalSensorId(it.mac) != mac }
                .map { it.copy(boundToAccount = false) },
        )
    }

    /**
     * GET /deviceBind/list — the account's bound + previously-bound sensors, newest
     * first. Lets the user pick a sensor instead of typing/scanning a MAC. Returns an
     * empty list on error (see [lastError]).
     */
    fun listDevices(ctx: Context, pageSize: Int = 80, pageNumber: Int = 1): List<DeviceSummary> {
        val ts = now()
        val resp = httpGet(
            base(ctx) + OttaiConstants.EP_DEVICE_LIST,
            mapOf("pageSize" to pageSize.toString(), "pageNumber" to pageNumber.toString()),
            headers(ctx, ts, base(ctx)),
        ) ?: return emptyList()
        return parseDeviceSummaries(resp)
    }

    internal fun parseDeviceSummaries(resp: JSONObject): List<DeviceSummary> {
        val data = resp.optJSONObject("data") ?: resp.optJSONObject("result") ?: return emptyList()
        val items = data.optJSONArray("items")
            ?: data.optJSONArray("list")
            ?: data.optJSONArray("records")
            ?: return emptyList()
        val out = ArrayList<DeviceSummary>(items.length())
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            val mac = o.optString("mac").orEmptyIfNull()
            if (mac.isBlank()) continue
            out.add(
                DeviceSummary(
                    mac = mac,
                    serialNo = o.optString("serialNo").orEmptyIfNull(),
                    deviceType = o.optString("deviceType").orEmptyIfNull(),
                    deviceVersion = o.optString("deviceVersion").orEmptyIfNull()
                        .ifBlank { o.optJSONObject("cgmDeviceRespVO")?.optString("deviceVersion").orEmptyIfNull() },
                    bindTime = o.optLongLoose("bindTime"),
                    unbindTime = o.optLongLoose("unbindTime"),
                ),
            )
        }
        return out
    }

    private fun parseDeviceResp(resp: JSONObject, requireKeyA: Boolean = true): DeviceResp? {
        val data = resp.optJSONObject("data") ?: resp.optJSONObject("result") ?: return null
        val vo = data.optJSONObject("cgmDeviceRespVO") ?: data
        // method + coefficient (and their update-times) are authoritative in the dedicated
        // cgmDeviceMethodVO. cgmDeviceRespVO can carry an empty `method` for some firmwares
        // (e.g. V1.5) while the method VO has it — so prefer the method VO, fall back to vo.
        val mvo = data.optJSONObject("cgmDeviceMethodVO") ?: vo
        val keyA = vo.optString("keyA").orEmptyIfNull()
        if (requireKeyA && keyA.isBlank()) return null
        fun pick(key: String): String = mvo.optString(key).ifBlank { vo.optString(key) }
        fun pickTime(key: String): Long = mvo.optLongLoose(key).takeIf { it != 0L } ?: vo.optLongLoose(key)
        return DeviceResp(
            mac = vo.optString("mac").orEmptyIfNull(),
            keyA = keyA,
            method = pick("method"),
            coefficient = pick("coefficient"),
            produceTime = vo.optLongLoose("produceTime"),
            methodUpdateTime = pickTime("methodUpdateTime"),
            coeffUpdateTime = pickTime("coeffUpdateTime"),
            activeTime = vo.optLongLoose("activeTime"),
            activeExpireTime = vo.optLongLoose("activeExpireTime"),
            preheatPeriodTime = vo.optLongLoose("preheatPeriodTime"),
            retainTime = vo.optLongLoose("retainTime"),
            deviceVersion = vo.optString("deviceVersion").orEmptyIfNull(),
            deviceId = vo.optInt("id", 0),
            calibrationValueK = vo.optionalFiniteDouble("calibrationValueK"),
            calibrationValueB = vo.optionalFiniteDouble("calibrationValueB"),
        )
    }

    /**
     * Decrypt the cloud-returned materials with the account glucoseSecretKey.
     * Returns null if keyA fails to decrypt to the expected 192-hex auth group.
     */
    fun toMaterials(ctx: Context, mac: String, resp: DeviceResp): OttaiRegistry.DeviceMaterials? {
        val secret = OttaiRegistry.loadGlucoseSecretKey(ctx)
        if (secret.isBlank()) return null
        val canonical = OttaiConstants.canonicalSensorId(mac)
        val keyAPlain = OttaiCrypto.decryptKeyA(resp.keyA, secret, resp.produceTime.toString(), canonical)
            ?: return null
        if (OttaiCrypto.parseAuthKeys(keyAPlain) == null) return null
        val methodPlain = if (resp.method.isNotBlank())
            OttaiCrypto.decryptMethod(resp.method, secret, resp.methodUpdateTime.toString(), canonical).orEmpty() else ""
        val coeffPlain = if (resp.coefficient.isNotBlank())
            OttaiCrypto.decryptCoefficient(resp.coefficient, secret, resp.coeffUpdateTime.toString(), canonical).orEmpty() else ""
        return OttaiRegistry.DeviceMaterials(
            keyAHex = keyAPlain,
            method = OttaiMethodDefaults.resolve(methodPlain, coeffPlain),
            coefficient = coeffPlain,
            // CN V3 bind echoes its epoch-seconds request. Legacy responses are already ms.
            activeTimeMs = normalizeOttaiActiveTimeMs(resp.activeTime),
            activeExpireTimeMs = resp.activeExpireTime,
            retainTimeMs = resp.retainTime,
            preheatPeriodMs = if (base(ctx) == OttaiConstants.API_BASE_SYAI &&
                (resp.mac.isBlank() || OttaiConstants.canonicalSensorId(resp.mac) == canonical)
            ) {
                OttaiRegistry.syaiSetupPreheatMs(ctx, canonical, resp.preheatPeriodTime)
            } else resp.preheatPeriodTime,
            deviceVersion = resp.deviceVersion,
            deviceId = resp.deviceId,
            calibrationValueK = resp.calibrationValueK,
            calibrationValueB = resp.calibrationValueB,
        )
    }

    internal data class OtaOffer(val downloadUrl: String?, val required: Boolean, val allowed: Boolean)

    internal fun parseOtaOffer(json: JSONObject): OtaOffer {
        val data = json.optJSONObject("data") ?: json.optJSONObject("result")
            ?: throw IllegalArgumentException("ota_response")
        require(data.has("requiredUpgrade") && data.has("allowUpgrade")) { "ota_flags" }
        val url = data.optString("downloadUrl").takeIf { it.isNotBlank() && it != "null" }
        return OtaOffer(url, data.getBoolean("requiredUpgrade"), data.getBoolean("allowUpgrade"))
    }

    /** A wizard's worker snapshots the issuing backend and account identity. */
    internal class OtaClient(
        private val apiBase: String,
        private val accountHeaders: Map<String, String>,
        private val openConnection: (String) -> HttpURLConnection = { target ->
            (URL(target).openConnection() as HttpURLConnection).apply { instanceFollowRedirects = false }
        },
        private val userId: String = "",
    ) {
        constructor(ctx: Context) : this(
            base(ctx), headers(ctx, now(), base(ctx)), userId = OttaiRegistry.loadUserId(ctx),
        ) { require(loadOtaSession(ctx)) { "ota_session" } }
        private var closed = false
        private var transport: OttaiRegionalTransport? = null
        init {
            require(apiBase in setOf(OttaiConstants.API_BASE, OttaiConstants.API_BASE_GLOBAL, OttaiConstants.API_BASE_SYAI))
            require(accountHeaders["Authorization"].orEmpty().isNotBlank())
        }

        private fun request(method: String, path: String, query: Map<String, String> = emptyMap(), body: String? = null,
            timestampMillis: Long = now()): JSONObject {
            if (closed) throw OttaiOtaCloudException("cancelled")
            val qs = query.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
            val url = apiBase + OttaiConstants.PREFIX + path + if (qs.isEmpty()) "" else "?$qs"
            val route = OttaiRegionalTransport.route(url, accountHeaders) ?: throw OttaiOtaCloudException("ota_session")
            val client = transport ?: OttaiRegionalTransport(route, accountHeaders) { verb, target, payload, requestHeaders ->
                rawRequest(verb, target, payload, requestHeaders, TIMEOUT_MS, openConnection)
            }.also { transport = it }
            return client.requestChecked(method, route, body, timestampMillis)
        }

        fun judgeOta(mac: String, firmware: String): OtaOffer = parseOtaOffer(request("GET",
            OttaiConstants.EP_OTA_JUDGE, mapOf("mac" to mac, "deviceVersion" to firmware, "deviceType" to "cgm")))

        /** Fresh V3 proof for the explicit recheck; never binds or issues activation commands. */
        fun verifySensor(mac: String, deviceParam: ByteArray, deviceSignature: ByteArray): V3AuthMaterial {
            val id = OttaiConstants.canonicalSensorId(mac)
            require(OttaiConstants.looksLikeMac(id) && deviceParam.size == 68 && deviceSignature.size == 32) { "cloud_auth_parameter" }
            val appName = accountHeaders["appName"].orEmpty()
            val headerId = accountHeaders["deviceId"].orEmpty()
            if (appName.isBlank() || headerId.isBlank()) throw OttaiOtaCloudException("ota_session")
            val timestamp = now()
            val param = OttaiCrypto.bytesToHex(deviceParam).uppercase(Locale.ROOT)
            val signature = OttaiCrypto.bytesToHex(deviceSignature).uppercase(Locale.ROOT)
            val sign = cgmAuthVerifyIdentitySign(appName, headerId, timestamp, id, param, signature)
            val body = cgmAuthVerifyRequestBody(id, param, signature, sign, timestamp)
            val response = request("POST", OttaiConstants.EP_CGM_AUTH_VERIFY.removePrefix(OttaiConstants.PREFIX),
                body = body.toString(), timestampMillis = timestamp)
            val data = response.optJSONObject("data") ?: response.optJSONObject("result")
                ?: throw IllegalArgumentException("cloud_auth_material")
            return V3AuthMaterial(data.optString("auth"), data.optString("shaInfo"),
                data.optString("kb"), data.optString("cf"))
        }

        fun reportOtaSuccess(mac: String, source: String, target: String) {
            request("POST", OttaiConstants.EP_OTA_REPORT, body = JSONObject().apply {
                put("mac", mac)
                put("sourceVersion", source)
                put("targetVersion", target)
                put("upgradeStatus", 1)
                put("remark", "JugglucoNG experimental; version readback verified")
            }.toString())
        }

        /** Bind after BLE identity proof; recover a previous/lost successful bind read-only. */
        fun bindMaterials(mac: String, firmware: String): DeviceResp {
            if (userId.isBlank()) throw OttaiOtaCloudException("ota_session")
            val body = bindRequestBody(mac, firmware, userId, now(), BindContract.V3, apiBase)
            fun matching(response: JSONObject): DeviceResp? = parseDeviceResp(response)?.takeIf {
                OttaiConstants.canonicalSensorId(it.mac) == OttaiConstants.canonicalSensorId(mac) &&
                    OttaiOtaProtocol.materialsVersionMatches(firmware, it.deviceVersion)
            }
            val failure = try {
                return matching(request("POST", OttaiConstants.EP_BIND_V3.removePrefix(OttaiConstants.PREFIX),
                    body = body.toString())) ?: throw IllegalArgumentException("materials_identity")
            } catch (error: Exception) {
                if (closed || Thread.currentThread().isInterrupted ||
                    (error is OttaiOtaCloudException && (error.diagnostic == "cancelled" ||
                        error.diagnostic.startsWith("ota_exchange") ||
                        error.businessCode.equals(BIZ_TOKEN_INVALID, true)))) throw error
                error
            }
            // Do not repeat a state-changing request: the server may have committed the bind
            // before the response was lost. Never consume a different account sensor's keys.
            try {
                matching(request("GET", OttaiConstants.EP_GET_BIND_DEVICE.removePrefix(OttaiConstants.PREFIX)))
                    ?.let { return it }
            } catch (error: Exception) {
                if (error is OttaiOtaCloudException && (error.diagnostic == "cancelled" ||
                        error.businessCode.equals(BIZ_TOKEN_INVALID, true))) throw error
            }
            throw failure
        }
        fun close() {
            closed = true
            transport?.close()
            transport = null
        }
    }

    internal fun supportsOtaSession(apiBase: String, profile: OttaiRegistry.SessionProfile, hasToken: Boolean): Boolean =
        hasToken && supportsActiveAuth(apiBase, profile)

    internal fun loadOtaSession(ctx: Context): Boolean =
        supportsOtaSession(base(ctx), activeProfile(ctx, base(ctx)), OttaiRegistry.loadAccessToken(ctx).isNotBlank())

    private fun JSONObject.optionalFiniteDouble(key: String): Double? =
        if (!has(key) || isNull(key)) null else optDouble(key, Double.NaN).takeIf { it.isFinite() }

    // ---- HTTP ----

    // ---- WEB API (www.ottai.com/api/cgm/web) — true email login + in-app registration ----
    // The website's account API, fully recovered from its JS. Different profile from the watch
    // API: appName "ottai-seas", signature = md5(parts + SEED) (no deviceId-prefix), and the
    // sensitive fields are AES-256-ECB-encrypted into "encryptInfo". The GuestToken header
    // signature is NOT required (verified). We use this because the account's login username is
    // a server-assigned random string (e.g. "test234123154") — the EMAIL is the only identifier
    // a user knows — and so users can register without installing the vendor app.

    private const val WEB_BASE = "https://www.ottai.com/api/cgm/web"
    private const val WEB_APP = "ottai-seas"
    private const val WEB_DEVICE_ID = "8"  // sent as the deviceId header + used in the mail/login body sig (any stable value)
    private const val WEB_AES_KEY = "miH5ngQ7z4NZU3JgZFq87Gg6v1Y7YJm9"  // web __ENV NEXT_PUBLIC_AES_KEY (AES-256)
    private const val WEB_FINGERPRINT = "0123456789abcdef0123456789abcdef01234567"  // opaque client fp (not validated)

    // Syai is a different web profile that shares only the seed and
    // AES key with Ottai. appName=cgm, US/Americas/Android/v5, no deviceId header; login uses
    // /user/mail/login (not thirdLoginByPassword). Verified against a real syai.com login capture.
    private const val WEB_APP_SYAI = "cgm"
    private const val WEB_FINGERPRINT_SYAI = "90507337afdab98e443d3ec8fcccb672"

    private fun isSyai(webBase: String): Boolean = webBase.contains("syai")
    private fun webAppFor(webBase: String): String = if (isSyai(webBase)) WEB_APP_SYAI else WEB_APP

    private fun webSign(vararg parts: String): String = md5Hex(parts.joinToString("") + SEED)

    private fun webHeaders(webBase: String, ts: Long): Map<String, String> =
        if (isSyai(webBase)) mapOf(
            "appName" to WEB_APP_SYAI,
            "timestamp" to ts.toString(),
            "deviceFingerprinting" to WEB_FINGERPRINT_SYAI,
            "country" to "US",
            "region" to "Americas",
            "ua" to "Android",
            "versionCode" to "5",
            "traceId" to "trace_$ts",
            "language" to "en",
            "timezone" to "-18000",
        ) else mapOf(
            "appName" to WEB_APP,
            "timestamp" to ts.toString(),
            "deviceId" to WEB_DEVICE_ID,
            "deviceFingerprinting" to WEB_FINGERPRINT,
            "region" to "Europe",
            "ua" to "web",
            "versionCode" to "253201",
            "traceId" to "trace_$ts",
            "language" to "en",
            "timezone" to "0",
            "X-Canary-Mode" to "OFF",
            "country" to "RU",
        )

    /** AES-256-ECB/PKCS5 of the plaintext JSON, base64 — the web "encryptInfo" field. */
    private fun webEncrypt(plainJson: String): String {
        val cipher = javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(WEB_AES_KEY.toByteArray(Charsets.UTF_8), "AES"),
        )
        return android.util.Base64.encodeToString(
            cipher.doFinal(plainJson.toByteArray(Charsets.UTF_8)),
            android.util.Base64.NO_WRAP,
        )
    }

    private fun getWebApiToken(webBase: String): String? {
        // The apiToken endpoint throttles rapid hits (returns a null token); one retry after a
        // short pause covers a transient throttle so a single user tap doesn't fail spuriously.
        repeat(2) { attempt ->
            val ts = now()
            val result = httpGetWithResult(
                "$webBase/user/apiToken",
                mapOf("signature" to webSign(webAppFor(webBase), ts.toString())),
                webHeaders(webBase, ts),
            )
            if (result.failure != null) return null
            val tok = result.body?.optStringDeep("data")
            if (!tok.isNullOrBlank()) return tok
            if (attempt == 0) runCatching { Thread.sleep(900) }
        }
        return null
    }

    /**
     * POST a web-API call, retrying the whole flow (fresh apiToken each time) on
     * User_SignatureInvalid. The www host is load-balanced and an apiToken issued by one node is
     * sometimes not yet known to the node serving the POST → a spurious SignatureInvalid; a retry
     * lands on a consistent node. Returns the response (whatever biz code) or null if never valid.
     */
    private fun webPostRetry(webBase: String, path: String, buildBody: (apiToken: String, ts: Long) -> JSONObject): JSONObject? {
        repeat(5) { attempt ->
            val apiToken = getWebApiToken(webBase) ?: run { if (lastFailure == null) lastFailure = CloudFailure("apiToken failed"); return null }
            val ts = now()
            val result = requestWithResult("POST", "$webBase$path", buildBody(apiToken, ts).toString(),
                webHeaders(webBase, ts) + ("Content-Type" to "application/json;charset=UTF-8"))
            if (!result.failure?.code.equals("User_SignatureInvalid", ignoreCase = true)) return result.body
            if (attempt < 4) runCatching { Thread.sleep(500) }
        }
        return null
    }

    /** Syai Tag issues the mobile JWT and the account decryption key in the same response. */
    private fun syaiMailLogin(ctx: Context, email: String, password: String): LoginResult? {
        val base = OttaiConstants.API_BASE_SYAI
        val profile = OttaiRegistry.SessionProfile.SYAI_PHONE
        val apiToken = getApiToken(ctx, base, "", profile) ?: run {
            if (lastFailure == null) lastFailure = CloudFailure("Syai login returned no apiToken")
            return null
        }
        val ts = now()
        val body = JSONObject().apply {
            put("encryptInfo", webEncrypt(JSONObject().put("email", email).put("password", password).toString()))
            put("apiToken", apiToken)
            put("signature", signForProfile(profile, requestDeviceId(ctx, profile), ts, apiToken, email, password))
        }
        val resp = httpPostJson(base + OttaiConstants.EP_MAIL_LOGIN, body.toString(), headers(ctx, ts, base, "", profile))
            ?: return null
        val result = mobileLoginResult(resp.optJSONObject("data") ?: resp)
        if (!result.ok) {
            val missing = if (result.accessToken.isBlank()) "accessToken" else "glucoseSecretKey"
            lastFailure = CloudFailure("Syai login returned no $missing")
            return null
        }
        saveMobileSession(ctx, base, result, profile)
        return result
    }

    fun mailLogin(ctx: Context, email: String, password: String, webBase: String = WEB_BASE): LoginResult? {
        val em = email.trim()
        if (em.isBlank() || password.isBlank()) { lastFailure = CloudFailure("email/password required"); return null }
        if (isSyai(webBase)) return syaiMailLogin(ctx, em, password)
        // The official app's mobile route returns the whole session in one reply. The web
        // route below is kept for when that one gives no answer; its accountLogin upgrade
        // currently fails on the server, so it is a fallback only.
        val (answer, result) = globalThirdLogin(ctx, em, password)
        if (answer == GlobalLoginAnswer.SIGNED_IN) return result
        if (answer == GlobalLoginAnswer.REFUSED) return null
        val encInfo = webEncrypt(JSONObject().put("username", em).put("password", password).toString())
        val resp = webPostRetry(webBase, "/user/login/thirdLoginByPassword") { apiToken, ts ->
            JSONObject().apply {
                put("uuid", java.util.UUID.randomUUID().toString().replace("-", ""))
                put("encryptInfo", encInfo)
                put("apiToken", apiToken)
                put("source", 5)
                put("signature", webSign(WEB_APP, WEB_DEVICE_ID, ts.toString(), apiToken, em, password))
            }
        } ?: return null
        return upgradeWebSession(ctx, resp, password, webBase)
    }

    /**
     * Turn a web-API login/sign-up response into the mobile session every CGM call needs.
     *
     * A web JWT has no device scope: the mobile API answers every /deviceBind and /device call
     * with AuthFailed_TokenInvalid (seen end-to-end on 2026-09-18 right after a sign-up). The
     * only session that works is accountLogin's, and accountLogin keys on the account's
     * server-assigned random username, which only the profile endpoint exposes. So: getUser with
     * the web JWT → username → accountLogin(username, password).
     *
     * The chain never falls back to persisting the web JWT: that produced a "signed in" account
     * on which nothing worked, and users read it as email login being broken. When a step fails
     * the account stays signed out and [lastFailure] says which step.
     *
     * The www host is load-balanced and a JWT issued by one node may not be known to the node
     * serving the next request (the same race [webPostRetry] handles for apiToken), so the
     * profile lookup and a token-rejected accountLogin are retried; a wrong password is not.
     */
    private fun upgradeWebSession(ctx: Context, resp: JSONObject, password: String, webBase: String): LoginResult? {
        val mobileBase = webBaseToMobile(webBase)
        return upgradeWebSession(resp,
            readProfile = { token ->
                if (isSyai(webBase)) {
                    // Syai binds the web JWT to the identity it was issued under (appName cgm +
                    // browser fingerprint). The watch identity is refused with "invalid appName
                    // or deviceId" (401, 2026-11-06, #857), so present the token's own identity
                    // on the mobile route first and the website profile route second.
                    firstProfileWithUserName(
                        { mobileGetUser(mobileBase, token) },
                        { webGetUser(webBase, token) },
                    )
                } else webGetUser(webBase, token)
            },
            login = { name, token -> passwordLogin(ctx, name, password, mobileBase, authorizationOverride = token) },
        )
    }

    internal fun upgradeWebSession(
        resp: JSONObject,
        readProfile: (String) -> JSONObject?,
        login: (String, String) -> LoginResult?,
    ): LoginResult? {
        val webToken = (resp.optJSONObject("data") ?: resp.optJSONObject("result"))
            ?.let(::webAccessToken).orEmpty()
        if (webToken.isBlank()) {
            // request() already captured the backend's business error, if any.
            if (lastError.isBlank()) lastFailure = CloudFailure("web login returned no session")
            return null
        }
        // Syai's web profile omits both userName and glucoseSecretKey. Its mobile profile accepts
        // the web JWT and exposes the server-assigned userName; Ottai's web profile does too.
        var userName: String? = null
        for (attempt in 0 until WEB_UPGRADE_ATTEMPTS) {
            val profile = readProfile(webToken)
            userName = profile?.optString("userName").orEmptyIfNull().takeIf { it.isNotBlank() }
            if (userName != null) break
            if (profile != null) {
                lastFailure = CloudFailure("account profile has no username")
                return null
            }
            if (attempt < WEB_UPGRADE_ATTEMPTS - 1) runCatching { Thread.sleep(WEB_UPGRADE_RETRY_MS) }
        }
        val name = userName ?: run {
            if (lastError.isBlank()) lastFailure = CloudFailure("account profile lookup failed")
            return null
        }
        // First with the web JWT as Authorization (the shape verified for Syai), then, if the
        // mobile side rejects that token rather than the password, once with no Authorization at
        // all (the shape the Ottai global upgrade originally shipped with). A rejected token is
        // not a failed-login attempt, so this cannot count towards a lockout.
        login(name, webToken)
            ?.takeIf { it.ok }?.let { return it }
        if (lastFailure?.isTokenInvalid == true) {
            login(name, "")
                ?.takeIf { it.ok }?.let { return it }
        }
        if (lastError.isBlank()) lastFailure = CloudFailure("mobile login upgrade failed")
        return null
    }

    /** Syai's secure login returns data.jwtToken; older Ottai responses use data.accessToken. */
    internal fun webAccessToken(data: JSONObject): String =
        (data.optJSONObject("jwtToken")?.opt("accessToken") as? String).orEmptyIfNull().ifBlank {
            (data.opt("accessToken") as? String).orEmptyIfNull()
        }

    internal fun mobileLoginResult(data: JSONObject) = LoginResult(
        userId = data.optString("userId").orEmptyIfNull(),
        accessToken = webAccessToken(data),
        glucoseSecretKey = data.optString("glucoseSecretKey").orEmptyIfNull(),
    )

    private const val WEB_UPGRADE_ATTEMPTS = 3
    private const val WEB_UPGRADE_RETRY_MS = 500L

    /** POST /user/mail/sendMail — emails a verification code, returns the requestId. type: SIGN_UP/LOGIN/RESET_PASSWORD. */
    fun sendMail(email: String, type: String = "SIGN_UP", webBase: String = WEB_BASE): String? {
        val em = email.trim()
        val resp = webPostRetry(webBase, "/user/mail/sendMail") { apiToken, ts ->
            JSONObject().apply {
                put("type", type)
                put("isSend", 1)
                put("email", em)
                put("apiToken", apiToken)
                put("signature", webSign(webAppFor(webBase), ts.toString(), em, apiToken))
            }
        } ?: return null
        // Success = code "OK"; the requestId for signUp is data.key. Anything else
        // (e.g. USER_REGISTERED for an existing email) -> null, with lastError already set.
        if (!resp.optString("code").equals("OK", ignoreCase = true)) return null
        return resp.optJSONObject("data")?.optString("key").orEmptyIfNull().takeIf { it.isNotBlank() }
    }

    /**
     * POST /user/mail/signUp — register (email + emailed code + password + display name), then
     * sign in to obtain a mobile session like [mailLogin]. Persists creds.
     */
    fun signUp(ctx: Context, email: String, password: String, profileName: String, requestId: String, validCode: String, webBase: String = WEB_BASE): LoginResult? {
        val em = email.trim()
        if (isSyai(webBase)) return syaiSignUp(ctx, em, password, requestId, validCode, webBase)
        val encInfo = webEncrypt(
            JSONObject().put("email", em).put("password", password).put("profileName", profileName).toString(),
        )
        val resp = webPostRetry(webBase, "/user/mail/signUp") { apiToken, ts ->
            JSONObject().apply {
                put("apiToken", apiToken)
                put("encryptInfo", encInfo)
                put("requestId", requestId)
                put("validCode", validCode)
                put("recommendFlag", false)
                put("country", "RU")
                put("language", "en")
                put("signature", webSign(WEB_APP, ts.toString(), requestId, em, validCode))
            }
        } ?: return null
        // A registered account signs in like any other: the mobile route first, the legacy web
        // session upgrade only when that route gives no answer.
        if (resp.optString("code").equals("OK", ignoreCase = true)) {
            val (answer, result) = globalThirdLogin(ctx, em, password)
            if (answer == GlobalLoginAnswer.SIGNED_IN) return result
            if (answer == GlobalLoginAnswer.REFUSED) return null
        }
        return upgradeWebSession(ctx, resp, password, webBase)
    }

    /**
     * Syai registration is a 3-step web flow (vs Ottai's 2-step) with no display name:
     * sendMail (caller already obtained requestId) -> verifyMail (plaintext {validCode}) ->
     * signUp (encryptInfo={email,password}, sig over requestId+email). Once the account is
     * created, sign in via [syaiMailLogin] so the stored session uses the Syai Tag mobile
     * identity; upgrading the registration web JWT through getUser fails with
     * AuthFailed_TokenInvalid on-device (2026-12-14).
     */
    private fun syaiSignUp(ctx: Context, em: String, password: String, requestId: String, validCode: String, webBase: String): LoginResult? =
        completeSyaiSignUp(
            verifyMail = {
                // 1) verify the emailed code — plaintext body, code in the signature.
                webPostRetry(webBase, "/user/mail/verifyMail") { _, ts ->
                    JSONObject().apply {
                        put("type", "SIGN_UP")
                        put("validCode", validCode)
                        put("requestId", requestId)
                        put("email", em)
                        put("signature", webSign(WEB_APP_SYAI, ts.toString(), requestId, em, validCode))
                    }
                }
            },
            signUp = {
                // 2) complete registration — encryptInfo={email,password}; the sig is requestId+email ONLY
                // (the password rides inside encryptInfo, NOT the signature — verified empirically: a sig with
                // the password gives SignatureInvalid, while requestId+email gets past it).
                val encInfo = webEncrypt(JSONObject().put("email", em).put("password", password).toString())
                webPostRetry(webBase, "/user/mail/signUp") { _, ts ->
                    JSONObject().apply {
                        put("encryptInfo", encInfo)
                        put("requestId", requestId)
                        put("signature", webSign(WEB_APP_SYAI, ts.toString(), requestId, em))
                    }
                }
            },
            mobileLogin = { syaiMailLogin(ctx, em, password) },
        )

    internal fun completeSyaiSignUp(
        verifyMail: () -> JSONObject?,
        signUp: () -> JSONObject?,
        mobileLogin: () -> LoginResult?,
    ): LoginResult? {
        val verify = verifyMail()
        if (verify == null || !verify.optString("code").equals("OK", ignoreCase = true)) return null
        val resp = signUp() ?: return null
        val code = resp.optString("code").orEmptyIfNull()
        if (code.isNotBlank() && code != "200" && !code.equals("OK", ignoreCase = true)) return null
        return mobileLogin()?.takeIf { it.ok }
    }

    /** Map a web API host to the matching mobile CGM API base for subsequent validate/list calls. */
    internal fun webBaseToMobile(webBase: String): String =
        if (webBase.contains("syai")) OttaiConstants.API_BASE_SYAI else OttaiConstants.API_BASE_GLOBAL

    /** GET /user/getUser (JWT bearer) → the user data object (glucoseSecretKey, userName, email, …). */
    private fun webGetUser(webBase: String, accessToken: String): JSONObject? {
        val ts = now()
        val headers = webGetUserHeaders(webBase, ts, accessToken)
        val resp = httpGet("$webBase/user/getUser", emptyMap(), headers) ?: return null
        return resp.optJSONObject("data") ?: resp.optJSONObject("result")
    }

    /**
     * Mobile GET /user/getUser using a just-issued Syai web JWT, before it is persisted. The
     * token only validates under the identity it was issued to, see [syaiWebIdentityMobileHeaders].
     */
    private fun mobileGetUser(mobileBase: String, accessToken: String): JSONObject? {
        val resp = httpGet(
            mobileBase + OttaiConstants.EP_GET_USER,
            emptyMap(),
            syaiWebIdentityMobileHeaders(now(), accessToken),
        ) ?: return null
        return resp.optJSONObject("data") ?: resp.optJSONObject("result")
    }

    /** The web client's identity (appName cgm, fingerprint as deviceId) with the raw token. */
    internal fun syaiWebIdentityMobileHeaders(ts: Long, accessToken: String): Map<String, String> =
        webHeaders(OttaiConstants.API_BASE_SYAI, ts) +
            ("deviceId" to WEB_FINGERPRINT_SYAI) +
            ("Authorization" to accessToken)

    /**
     * The first profile that names the account, so a source that answers without a username
     * does not hide one that has it. Null when none does: [upgradeWebSession] treats any
     * non-null profile as final, so a username-less answer (Syai's website profile omits it)
     * must not end the lookup while its retry could still reach the mobile profile.
     */
    internal fun firstProfileWithUserName(vararg sources: () -> JSONObject?): JSONObject? {
        var answeredWithoutName = false
        for (source in sources) {
            val profile = source() ?: continue
            if (profile.optString("userName").orEmptyIfNull().isNotBlank()) return profile
            answeredWithoutName = true
        }
        if (answeredWithoutName) lastFailure = CloudFailure("account profile has no username")
        return null
    }

    internal fun webGetUserHeaders(webBase: String, ts: Long, accessToken: String): Map<String, String> =
        webHeaders(webBase, ts) +
            (if (isSyai(webBase)) mapOf("deviceId" to WEB_DEVICE_ID) else emptyMap()) +
            ("Authorization" to "Bearer $accessToken")

    private fun httpGet(base: String, query: Map<String, String>, headers: Map<String, String>): JSONObject? =
        httpGetWithResult(base, query, headers).body

    private fun httpGetWithResult(base: String, query: Map<String, String>, headers: Map<String, String>): CloudRequestResult {
        val qs = query.entries.joinToString("&") {
            "${enc(it.key)}=${enc(it.value)}"
        }
        val url = if (qs.isEmpty()) base else "$base?$qs"
        return requestWithResult("GET", url, null, headers)
    }

    private fun httpPostJson(url: String, body: String, headers: Map<String, String>, timeoutMs: Int = TIMEOUT_MS): JSONObject? =
        request("POST", url, body, headers + ("Content-Type" to "application/json;charset=UTF-8"), timeoutMs)

    private fun httpPutJsonWithResult(url: String, body: String, headers: Map<String, String>): CloudRequestResult =
        requestWithResult(
            TEMPORARY_MATERIAL_UNBIND_METHOD,
            url,
            body,
            headers + ("Content-Type" to "application/json;charset=UTF-8"),
        )

    private fun request(method: String, url: String, body: String?, headers: Map<String, String>, timeoutMs: Int = TIMEOUT_MS): JSONObject? =
        requestWithResult(method, url, body, headers, timeoutMs).body

    internal class SyaiFailure(val code: String) : Exception()

    internal fun syaiAccount(ctx: Context): String? {
        val session = OttaiRegistry.cloudSession(ctx)
        return session.userId.takeIf {
            it.isNotBlank() && session.accessToken.isNotBlank() &&
                session.apiBase == OttaiConstants.API_BASE_SYAI &&
                session.profile == OttaiRegistry.SessionProfile.SYAI_PHONE
        }
    }

    internal fun syaiAuthInfoSign(app: String, device: String, mac: String, timestamp: String) =
        md5Hex(SEED + app + device + mac + timestamp + SEED)

    /** Pin the issuing account across requests and discard obsolete responses. */
    internal fun syaiRequest(ctx: Context, owner: String, method: String, path: String, fields: JSONObject): Any {
        val session = OttaiRegistry.cloudSession(ctx)
        if (session.userId != owner || session.apiBase != OttaiConstants.API_BASE_SYAI ||
            session.profile != OttaiRegistry.SessionProfile.SYAI_PHONE || session.accessToken.isBlank() ||
            owner.isBlank()) throw SyaiFailure("account")
        val common = headers(ctx, now(), session.apiBase, session.accessToken, session.profile)
        common["customerId"] = owner
        if (path == "device/authInfo") {
            val mac = fields.getString("mac")
            require(method == "GET" && OttaiConstants.looksLikeMac(mac))
            common["productModel"] = "X1"
            fields.put("sign", syaiAuthInfoSign(common.getValue("appName"), common.getValue("deviceId"),
                mac, common.getValue("timestamp")))
        }
        val base = session.apiBase + OttaiConstants.PREFIX + "/" + path
        val query = if (method == "GET") fields.keys().asSequence().joinToString("&") {
            "${enc(it)}=${enc(fields.get(it).toString())}"
        } else ""
        val url = if (query.isEmpty()) base else "$base?$query"
        require(OttaiRegionalTransport.route(url, common)?.syaiPhone == true)
        val reply = requestWithResult(method, url, if (method == "GET") null else fields.toString(),
            common, publishFailure = false)
        if (syaiAccount(ctx) != owner) throw SyaiFailure("account")
        return syaiData(reply)
    }

    internal fun syaiData(reply: CloudRequestResult): Any {
        // Mutations may return null data. Require an explicit success code before confirming them.
        if (reply.failure != null || reply.body == null || reply.body.optString("code") !in setOf("OK", "SUCCESS")) {
            throw SyaiFailure(reply.failure?.code.orEmpty())
        }
        return reply.body.opt("data") ?: JSONObject.NULL
    }

    /** Use a single session snapshot for both requests. Never post to a cached pre-bind id. */
    internal fun uploadSyai(ctx: Context, target: SyaiUploadTarget, batch: List<JSONObject>): SyaiUploadStatus {
        val session = OttaiRegistry.cloudSession(ctx)
        fun send(path: String, body: JSONObject?): JSONObject? {
            if (!target.enabled(ctx) || !target.matches(session)) return null
            val common = headers(ctx, now(), session.apiBase, session.accessToken, session.profile)
            common["customerId"] = session.userId
            val result = requestWithResult(if (body == null) "GET" else "POST", session.apiBase + path,
                body?.toString(), common, publishFailure = false)
            return result.body.takeIf { result.failure == null }
        }
        return uploadBoundSyai(target.sensorId, batch,
            { OttaiRegistry.loadMaterials(ctx, target.sensorId).deviceVersion }, ::send)
    }

    internal fun uploadBoundSyai(
        sensorId: String,
        batch: List<JSONObject>,
        localVersion: () -> String,
        send: (String, JSONObject?) -> JSONObject?,
    ): SyaiUploadStatus {
        val binding = send(OttaiConstants.EP_GET_BIND_DEVICE, null) ?: return SyaiUploadStatus.ERROR
        val device = parseDeviceResp(binding, requireKeyA = false)
        if (device == null || device.deviceId <= 0 ||
            !OttaiConstants.matchesCanonicalOrKnownNativeAlias(device.mac, sensorId)
        ) return SyaiUploadStatus.UNBOUND
        val version = device.deviceVersion.ifBlank(localVersion)
        val body = SyaiUploadQueue.body(device.deviceId, version, batch)
        return if (send(OttaiRegionalTransport.SYAI_UPLOAD_PATH, body) != null) SyaiUploadStatus.SENT
            else SyaiUploadStatus.ERROR
    }

    internal fun requestWithResult(
        method: String,
        url: String,
        body: String?,
        headers: Map<String, String>,
        timeoutMs: Int = TIMEOUT_MS,
        publishFailure: Boolean = true,
        openConnection: (String) -> HttpURLConnection = { URL(it).openConnection() as HttpURLConnection },
    ): CloudRequestResult {
        var legacyConnection: HttpURLConnection? = null
        return try {
            val route = OttaiRegionalTransport.route(url, headers)
            val reply = if (route != null) {
                val transport = OttaiRegionalTransport(route, headers) { verb, target, payload, common ->
                    rawRequest(verb, target, payload, common, timeoutMs, openConnection)
                }
                try { transport.request(method, body) } finally { transport.close() }
            } else rawRequest(method, url, body, headers, timeoutMs,
                { target -> openConnection(target).also { legacyConnection = it } }, disconnect = false)
            val code = reply.status
            val json = reply.json
            val path = url.substringBefore('?').substringAfterLast("/server")
            // Capture non-secret business error (code/message) for the UI/logs.
            val bizCode = json?.opt("code")?.toString().orEmpty()
            val bizMsg = (json?.opt("message") ?: json?.opt("msg") ?: json?.opt("detailMessage"))
                ?.toString().orEmpty().takeIf { it != "null" }.orEmpty()
            val bizOk = bizCode.isBlank() || bizCode == "200" || bizCode.equals("OK", ignoreCase = true)
            val syaiSuccess = route?.syaiPhone == true && bizCode == "SUCCESS"
            val failure = if (code !in 200..299 || !(bizOk || syaiSuccess)) {
                CloudFailure("http=$code biz=$bizCode ${bizMsg.take(120)}".trim(), bizCode, code)
            } else null
            // Keep the legacy diagnostic for older callers, but return this request's own value.
            if (publishFailure) lastFailure = failure
            if (failure != null) {
                val safeBiz = sanitizeDiagnosticCode(failure.code)
                if (safeBiz.isNotEmpty()) {
                    Log.w(TAG, "$path -> http=$code biz=$safeBiz")
                } else {
                    Log.w(TAG, "$path -> http=$code")
                }
            } else {
                // Without this a successful cloud phase is invisible and reconstructable only from
                // the absence of warnings. Path and status ONLY: the body carries keyA and the
                // account glucoseSecretKey.
                Log.i(TAG, "$path -> http=$code")
            }
            CloudRequestResult(if (route != null && failure != null) null else json, failure)
        } catch (error: OttaiOtaCloudException) {
            val failure = CloudFailure(error.diagnostic, error.businessCode, error.httpStatus)
            if (publishFailure) lastFailure = failure
            Log.w(TAG, "secure request failed: ${error.diagnostic}")
            CloudRequestResult(null, failure)
        } catch (t: Throwable) {
            val failure = CloudFailure("network: ${t.message}")
            if (publishFailure) lastFailure = failure
            Log.w(TAG, "request failed ${url.substringBefore('?')}: ${t.message}")
            CloudRequestResult(null, failure)
        } finally {
            // Publish this request's result before cleanup can complete another request.
            legacyConnection?.disconnect()
        }
    }

    private fun rawRequest(
        method: String,
        url: String,
        body: String?,
        headers: Map<String, String>,
        timeoutMs: Int,
        openConnection: (String) -> HttpURLConnection,
        disconnect: Boolean = true,
    ): OttaiNetSecurity.Reply {
        val conn = openConnection(url)
        return try {
            conn.requestMethod = method
            conn.instanceFollowRedirects = false
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = timeoutMs
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (body != null) {
                conn.doOutput = true
                val bytes = body.toByteArray(Charsets.UTF_8)
                conn.setRequestProperty("Content-Length", bytes.size.toString())
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
            OttaiNetSecurity.Reply(code, if (text.isBlank()) null else runCatching { JSONObject(text) }.getOrNull())
        } finally { if (disconnect) conn.disconnect() }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun String?.orEmptyIfNull(): String = if (this == null || this == "null") "" else this

    private fun JSONObject.optStringDeep(key: String): String? {
        val direct = optString(key).orEmptyIfNull()
        if (direct.isNotBlank()) return direct
        return null
    }

    private fun JSONObject.optLongLoose(key: String): Long {
        if (!has(key) || isNull(key)) return 0L
        optLong(key, Long.MIN_VALUE).let { if (it != Long.MIN_VALUE) return it }
        return optString(key).orEmptyIfNull().toLongOrNull() ?: 0L
    }
}

/** Order cloud writes and their local acknowledgement, across the wizard and BLE workers. */
internal class SyaiBindingOperations {
    @Synchronized
    fun finish(pending: () -> Boolean, bind: () -> Boolean, clear: () -> Unit): Boolean {
        if (!pending()) return true
        if (!bind()) return false
        clear()
        return true
    }

    @Synchronized
    fun unbind(release: () -> OttaiCloudClient.UnbindResult, clear: () -> Unit): OttaiCloudClient.UnbindResult =
        release().also { if (it.released) clear() }
}
