package tk.glucodata.drivers.ottai

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OttaiRegionalTransportTests {
    @Test fun ordinaryCnPhoneAccountLookupUsesTheSecureTransportDependency() {
        val common = OttaiCloudClient.cnPhoneHeaders("n:synthetic-cn", "synthetic-token", 123L, "synthetic")
        val url = OttaiConstants.API_BASE + OttaiConstants.EP_GET_BIND_DEVICE
        val server = Server(OttaiConstants.API_BASE)
        val result = OttaiCloudClient.requestWithResult("GET", url, null, common, openConnection = server::connection)
        assertNull(result.failure)
        assertEquals(2, server.calls.size)
        assertTrue(server.calls.all { it.url.startsWith(OttaiConstants.API_BASE + "/cgm/security/app/server/") })
        assertEquals("1.63.0", server.calls.last().headers["versionName"])
        assertEquals(common["deviceId"], server.calls.last().headers["cipherUserId"])
    }

    @Test fun syaiPhoneLoginReceivesAMobileSessionWithANullTopLevelAccessToken() {
        val base = OttaiConstants.API_BASE_SYAI
        val server = Server(base)
        val common = mapOf("appName" to "Syai Tag", "packageName" to "com.syai.tag",
            "deviceId" to "Syai Tag:a:n:synthetic-install", "timestamp" to "123") + OttaiCloudClient.syaiVersionHeaders
        server.business = JSONObject("""{"code":"SUCCESS","data":{"accessToken":null,"userId":"42",
            "jwtToken":{"accessToken":"mobile-token"},"glucoseSecretKey":"sensor-root"}}""")
        val response = OttaiCloudClient.requestWithResult("POST", base + OttaiConstants.EP_MAIL_LOGIN,
            JSONObject().put("encryptInfo", "synthetic").toString(), common, openConnection = server::connection)
        assertNull(response.failure)
        assertEquals("$base/cgm/security/app/server/user/mail/login", server.calls.last().url)
        assertEquals("synthetic", server.clearBodies.single().getString("encryptInfo"))
        assertEquals(OttaiCloudClient.LoginResult("42", "mobile-token", "sensor-root"),
            OttaiCloudClient.mobileLoginResult(response.body!!.getJSONObject("data")))
    }

    @Test fun syaiAccountRequestsRequireConfirmedSuccess() {
        fun read(code: String) = OttaiCloudClient.syaiData(OttaiCloudClient.CloudRequestResult(
            JSONObject().put("code", code).put("data", JSONObject.NULL), null))
        for (code in listOf("OK", "SUCCESS")) assertSame(JSONObject.NULL, read(code))
        for (code in listOf("", "REJECTED")) assertTrue(runCatching { read(code) }.isFailure)
        val failed = OttaiCloudClient.CloudRequestResult(JSONObject().put("code", "SUCCESS"),
            OttaiCloudClient.CloudFailure("failed"))
        assertTrue(runCatching { OttaiCloudClient.syaiData(failed) }.isFailure)
    }

    @Test fun syaiUploadUsesAppExchangeAndEncryptedCollectionEndpoint() {
        val base = OttaiConstants.API_BASE_SYAI
        val server = Server(base)
        val common = mapOf("appName" to "Syai Tag", "packageName" to "com.syai.tag",
            "deviceId" to "Syai Tag:a:n:synthetic-install", "timestamp" to "123") + OttaiCloudClient.syaiVersionHeaders
        val url = base + OttaiRegionalTransport.SYAI_UPLOAD_PATH
        fun post() = OttaiCloudClient.requestWithResult("POST", url, """{"deviceId":72,"dataList":[]}""",
            common, publishFailure = false, openConnection = server::connection)
        server.business = JSONObject("""{"code":"SUCCESS","data":null}""")
        assertNull(post().failure)
        assertEquals("$base/cgm/security/app/server/security/exchangeKey", server.calls.first().url)
        assertEquals("$base/cgm/security/data/collect/collect/glucose/v2", server.calls.last().url)
        assertEquals(72, server.clearBodies.single().getInt("deviceId"))
        assertFalse(server.calls.last().body!!.contains("dataList"))
        server.business = JSONObject("""{"code":"REJECTED"}""")
        assertNotNull(post().failure)
        server.plaintextResponse = true
        server.business = JSONObject("""{"code":"SUCCESS"}""")
        assertNotNull(post().failure)
    }

    private val headers = mapOf("deviceId" to "ottai-watch:a:synthetic-install", "appName" to "ottai-watch",
        "packageName" to "com.ottai.tag.watch", "versionCode" to "244301", "versionName" to "1.1.0",
        "timestamp" to System.currentTimeMillis().toString(), "Authorization" to "synthetic-token",
        "deviceFingerprinting" to "synthetic-fingerprint")

    private data class Call(val method: String, val url: String, val headers: Map<String, String>, val body: String?)

    /** Independent server counterpart, reached through the real cloud HTTP dispatch. */
    private inner class Server(val base: String = OttaiConstants.API_BASE_GLOBAL) {
        val calls = mutableListOf<Call>()
        val clearQueries = mutableListOf<JSONObject>()
        val clearBodies = mutableListOf<JSONObject>()
        val clearIdentities = mutableListOf<JSONArray>()
        val connections = mutableListOf<HttpURLConnection>()
        var business = JSONObject("""{"code":"OK","data":{"result":"synthetic-materials"}}""")
        var businessForPath: ((String) -> JSONObject)? = null
        var exchangeFailure: JSONObject? = null
        var gatewayFailure: JSONObject? = null
        var corruptResponse = false
        var emptyResponse = false
        var plaintextResponse = false
        private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        private lateinit var aes: ByteArray
        private lateinit var signing: ByteArray
        private lateinit var aad: ByteArray
        private val secretId = "synthetic-secret"

        fun connection(url: String): HttpURLConnection = object : HttpURLConnection(URL(url)) {
            private val output = ByteArrayOutputStream()
            private var reply: OttaiNetSecurity.Reply? = null
            override fun connect() = Unit
            override fun usingProxy() = false
            override fun disconnect() = Unit
            override fun getOutputStream() = output
            override fun getResponseCode(): Int {
                val call = Call(requestMethod, url, requestProperties.mapValues { it.value.single() },
                    output.toString("UTF-8").takeIf { it.isNotEmpty() })
                calls += call
                reply = answer(call)
                return reply!!.status
            }
            override fun getInputStream() = ByteArrayInputStream(reply!!.json.toString().toByteArray())
            override fun getErrorStream() = inputStream
        }.also { connections += it }

        private fun answer(call: Call): OttaiNetSecurity.Reply {
            val syaiPhone = base == OttaiConstants.API_BASE_SYAI && call.headers["appName"] == "Syai Tag"
            val globalPhone = base == OttaiConstants.API_BASE_GLOBAL && call.headers["packageName"] == "com.ottai.seas"
            val phone = base == OttaiConstants.API_BASE || syaiPhone || globalPhone
            val identity = call.headers.getValue(if (phone) "deviceId" else "webDeviceId")
            if (call.url.endsWith("/security/exchangeKey")) {
                exchangeFailure?.let { return OttaiNetSecurity.Reply(401, it) }
                val request = JSONObject(requireNotNull(call.body))
                val x = request.getString("clientPubKeyX"); val y = request.getString("clientPubKeyY")
                check(request.getString("clientSignature") == sha(identity + x + y + request.getLong("clientTimestamp")))
                val params = (pair.public as ECPublicKey).params
                val client = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(
                    ECPoint(BigInteger(1, decode(x)), BigInteger(1, decode(y))), params))
                val shared = KeyAgreement.getInstance("ECDH").run { init(pair.private); doPhase(client, true); generateSecret() }
                val expiry = System.currentTimeMillis() + 60_000L
                val prk = hmac(secretId.toByteArray(), shared)
                val info = "$identity#$expiry#$secretId".toByteArray()
                val first = hmac(prk, info + byteArrayOf(1))
                aes = first; signing = hmac(prk, first + info + byteArrayOf(2))
                aad = "$identity|$secretId".toByteArray()
                fun coord(value: BigInteger) = encode(value.toByteArray().takeLast(32).toByteArray().let {
                    ByteArray(32 - it.size) + it
                })
                val public = pair.public as ECPublicKey
                val sx = coord(public.w.affineX); val sy = coord(public.w.affineY)
                val time = System.currentTimeMillis()
                val nonce = ByteArray(12) { 3 }
                val encrypted = crypt(Cipher.ENCRYPT_MODE, nonce, (sx + sy).toByteArray())
                return OttaiNetSecurity.Reply(200, JSONObject().put("code", "OK").put("data", JSONObject()
                    .put("serverPubKeyX", sx).put("serverPubKeyY", sy).put("serverTimestamp", time)
                    .put("serverSignature", sha("$identity$sx$sy$time")).put("expireTime", expiry).put("secretId", secretId)
                    .put("ciphertext", encode(encrypted.dropLast(16).toByteArray()))
                    .put("authTag", encode(encrypted.takeLast(16).toByteArray())).put("iv", encode(nonce))))
            }
            gatewayFailure?.let { return OttaiNetSecurity.Reply(401, it) }
            if (emptyResponse) return OttaiNetSecurity.Reply(200, null)
            val responseBusiness = businessForPath?.invoke(call.url.substringBefore('?')) ?: business
            if (plaintextResponse) return OttaiNetSecurity.Reply(200, responseBusiness)
            check(call.headers[if (phone) "cipherUserId" else "webDeviceId"] == identity &&
                call.headers["cipherSecretId"] == secretId)
            val version = when {
                syaiPhone -> {
                    check(call.headers["versionName"] == "1.39.0")
                    "264831"
                }
                globalPhone -> {
                    check(call.headers["versionName"] == "1.53.5")
                    val rawId = call.headers.getValue("cipherIdentity").split('.')
                    check(rawId.size == 3)
                    val idPrk = hmac(secretId.toByteArray(), aes)
                    val idKey = hmac(idPrk, "identity:v1".toByteArray() + byteArrayOf(1))
                    val idPlain = Cipher.getInstance("AES/GCM/NoPadding").run {
                        init(Cipher.DECRYPT_MODE, SecretKeySpec(idKey, "AES"), GCMParameterSpec(128, decode(rawId[0])))
                        updateAAD(secretId.toByteArray())
                        doFinal(decode(rawId[1]) + decode(rawId[2]))
                    }.toString(Charsets.UTF_8)
                    clearIdentities += JSONArray(idPlain)
                    "264626"
                }
                base == OttaiConstants.API_BASE -> "264122"
                else -> "10000000"
            }
            check(call.headers["versionCode"] == version)
            fun decrypt(envelope: JSONObject, kind: String): JSONObject {
                val text = envelope.getString("cipher${kind}Text")
                val signed = call.headers.getValue("cipherNonceId") + call.headers.getValue("cipherSeq") +
                    call.headers.getValue("cipherTimeNow") + text
                check(envelope.getString("cipher${kind}Signature") == encode(hmac(signing, signed.toByteArray())))
                return JSONObject(crypt(Cipher.DECRYPT_MODE, decode(envelope.getString("cipher${kind}Nonce")),
                    decode(text) + decode(envelope.getString("cipher${kind}Mac"))).toString(Charsets.UTF_8))
            }
            val query = call.url.substringAfter('?', "").takeIf { it.isNotEmpty() }?.split('&')?.associate {
                URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
            }.orEmpty()
            clearQueries += if (query.isEmpty()) JSONObject() else decrypt(JSONObject(query), "Param")
            call.body?.let { clearBodies += decrypt(JSONObject(it), "Body") }
            val nonce = ByteArray(12) { 7 }
            val encrypted = crypt(Cipher.ENCRYPT_MODE, nonce, responseBusiness.toString().toByteArray())
            val tag = encrypted.takeLast(16).toByteArray()
            if (corruptResponse) tag[0] = (tag[0].toInt() xor 1).toByte()
            return OttaiNetSecurity.Reply(200, JSONObject().put("code", "OK").put("cipherSecretId", secretId)
                .put("cipherText", encode(encrypted.dropLast(16).toByteArray()))
                .put("cipherMac", encode(tag)).put("cipherNonce", encode(nonce)))
        }

        private fun crypt(mode: Int, nonce: ByteArray, bytes: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, SecretKeySpec(aes, "AES"), GCMParameterSpec(128, nonce)); updateAAD(aad); doFinal(bytes)
        }

        fun request(method: String, path: String, body: String? = null) = OttaiCloudClient.requestWithResult(method,
            base + (if (base.contains("www.")) "" else OttaiConstants.PREFIX) + path, body, headers, timeoutMs = 60_000,
            openConnection = ::connection)
    }

    @Test fun accountAndValidationQueriesUseTheSecureHostAndPreserveQueryValues() {
        for (path in listOf("/deviceBind/list?pageSize=80&pageNumber=1", "/deviceBind/getBindDevice",
            "/device/validateDeviceByMacV2?mac=001122334455&signature=A%2BB%3D+space%26")) {
            val server = Server()
            val result = server.request("GET", path)
            assertNull(result.failure)
            assertEquals("synthetic-materials", result.body!!.getJSONObject("data").getString("result"))
            assertEquals(2, server.calls.size)
            assertTrue(server.calls.all { it.url.startsWith("https://seas.ottai.com/cgm/security/app/server/") })
            assertFalse(server.calls.last().url.contains("001122334455"))
            assertEquals("GET", server.calls.last().method)
            val query = server.clearQueries.single()
            if (path.contains("signature=")) assertEquals("A+B= space&", query.getString("signature"))
            if (path.contains("pageSize=")) assertEquals("80", query.getString("pageSize"))
            if (!path.contains('?')) assertEquals(0, query.length())
        }
    }

    @Test fun loginBindAndCloudAuthBodiesAreEncryptedWithoutChangingTheSignedTimestamp() {
        for (path in listOf("/user/accountLogin", "/device/validateDeviceByMacV3",
            "/deviceBind/composite/bindV3", "/cgmAuth/verify")) {
            val server = Server()
            val body = JSONObject().put("signature", "synthetic-business-signature").put("activeTime", 123L)
                .put("timestamp", headers.getValue("timestamp")).put("paramStr", "synthetic-auth-input")
            assertNull(server.request("POST", path, body.toString()).failure)
            assertEquals(body.toString(), server.clearBodies.single().toString())
            assertFalse(server.calls.last().body!!.contains("synthetic-auth-input"))
            assertEquals("POST", server.calls.last().method)
            assertEquals(headers["timestamp"], server.calls.last().headers["timestamp"])
            assertEquals("synthetic-token", server.calls.last().headers["Authorization"])
            assertTrue(server.connections.all { it.readTimeout == 60_000 && !it.instanceFollowRedirects })
        }
    }

    @Test fun globalManualUnbindSendsNumericEndWearTypeInEncryptedPut() {
        val server = Server()
        val body = OttaiCloudClient.unbindBody("001122334455", server.base, temporary = false)
        assertNull(server.request("PUT", "/deviceBind/unBindDevice", body.toString()).failure)
        assertEquals("PUT", server.calls.last().method)
        val sent = server.clearBodies.single()
        assertEquals("001122334455", sent.getString("mac"))
        assertEquals("cgm", sent.getString("deviceType"))
        assertEquals(20, sent.get("unbindType"))
    }

    @Test fun temporaryCleanupAndOtherRegionsKeepLegacyUnbindType() {
        for (base in listOf(OttaiConstants.API_BASE, OttaiConstants.API_BASE_GLOBAL, OttaiConstants.API_BASE_SYAI)) {
            for (temporary in listOf(true, false)) {
                if (!temporary && base == OttaiConstants.API_BASE_GLOBAL) continue
                val body = OttaiCloudClient.unbindBody("001122334455", base, temporary)
                assertEquals(0, body.get("unbindType"))
            }
        }
    }

    @Test fun rejectedSecureUnbindRequiresExplicitlyEmptyAccountBinding() {
        for (data in listOf("null", "{}", """{"cgmDeviceRespVO":{"mac":"001122334455"}}""",
            """{"unknown":true}""", """"unexpected"""")) {
            val server = Server()
            server.business = JSONObject("""{"code":"AppDevice_EndUsing"}""")
            val rejection = server.request("PUT", "/deviceBind/unBindDevice", """{"mac":"001122334455"}""")
            assertNull(rejection.body)
            val result = OttaiCloudClient.unbindResponseResult(rejection) {
                server.business = JSONObject("""{"code":"OK","data":$data}""")
                server.request("GET", "/deviceBind/getBindDevice")
            }
            assertEquals(data, data == "null" || data == "{}", result.released)
            if (result.released) assertNull(result.failure) else assertEquals(rejection.failure, result.failure)
            assertEquals(1, server.calls.count { it.method == "PUT" })
        }
    }

    @Test fun typedBoxSerialReachesTheEncryptedLookupBeforeAnySensorOperation() {
        for (base in listOf(OttaiConstants.API_BASE_SYAI, OttaiConstants.API_BASE_GLOBAL)) {
            val server = Server(base)
            server.business = JSONObject("""{"code":"OK","data":{"mac":"B4893117F817"}}""")
            val resolved = OttaiCloudClient.resolveSetupSensorId("X01269290MMR", base) { path, body ->
                server.request("POST", path.removePrefix(OttaiConstants.PREFIX), body.toString())
            }
            assertEquals("B4893117F817", resolved.sensorId)
            assertEquals(2, server.calls.size)
            assertTrue(server.calls.last().url.endsWith("/device/getDeviceMacOrSnInfo2"))
            assertEquals("POST", server.calls.last().method)
            assertFalse(server.calls.last().body!!.contains("X01269290MMR"))
            assertEquals("X01269290MMR", server.clearBodies.single().getString("colorBoxTailSn"))
            assertTrue(server.clearBodies.single().isNull("mac"))
        }
    }

    @Test fun decryptedBusinessFailuresStillDriveV3ValidationAndAccountRecovery() {
        for (code in listOf(OttaiCloudClient.BIZ_UPGRADE_VERSION, OttaiCloudClient.BIZ_ALREADY_BINDING,
            OttaiCloudClient.BIZ_TOKEN_INVALID)) {
            val server = Server()
            server.business = JSONObject().put("code", code).put("message", "synthetic business failure")
                .put("data", JSONObject().put("keyA", "must-not-be-used"))
            val result = server.request("GET", "/device/validateDeviceByMacV2?mac=001122334455")
            assertNull(result.body)
            assertEquals(code, result.failure!!.code)
            assertEquals(200, result.failure.httpStatus)
            assertEquals(code == OttaiCloudClient.BIZ_TOKEN_INVALID, result.failure.isTokenInvalid)
            if (code == OttaiCloudClient.BIZ_UPGRADE_VERSION) assertTrue(OttaiCloudClient.shouldValidateViaV3(
                OttaiConstants.API_BASE, OttaiRegistry.SessionProfile.CN_PHONE, result.failure))
        }
    }

    @Test fun tokenRejectionAtExchangeOrGatewaySurvivesWithoutAnUnencryptedRetry() {
        for (atExchange in listOf(true, false)) {
            val server = Server()
            val rejection = JSONObject().put("code", OttaiCloudClient.BIZ_TOKEN_INVALID)
            if (atExchange) server.exchangeFailure = rejection else server.gatewayFailure = rejection
            val result = server.request("GET", "/deviceBind/getBindDevice")
            assertTrue(result.failure!!.isTokenInvalid)
            assertEquals(401, result.failure.httpStatus)
            assertNull(result.body)
            assertEquals(if (atExchange) 1 else 2, server.calls.size)
            assertTrue(server.calls.all { it.url.contains("/cgm/security/app/server/") })
        }
    }

    @Test fun tamperedResponseCannotProvideActivationMaterials() {
        val server = Server(); server.corruptResponse = true
        val result = server.request("POST", "/deviceBind/composite/bindV3", "{}")
        assertNull(result.body)
        assertEquals("ota_response_cipher", result.failure!!.text)
        assertEquals(2, server.calls.size)
    }

    @Test fun emptySecureResponseIsAFailureRatherThanMissingAccountMaterials() {
        val server = Server(); server.emptyResponse = true
        val result = server.request("GET", "/deviceBind/getBindDevice")
        assertNull(result.body)
        assertEquals("ota_request_response_json_http=200", result.failure!!.text)
        assertEquals(200, result.failure.httpStatus)
    }

    @Test fun cnOttaiWebUnrelatedHostsAndAlreadySecureRequestsKeepTheirTransport() {
        val urls = listOf(
            OttaiConstants.API_BASE + OttaiConstants.EP_GET_BIND_DEVICE,
            OttaiConstants.WEB_BASE_OTTAI + "/user/getUser",
            OttaiConstants.API_BASE_SYAI + "/cgm/security/app/server/user/apiToken",
            "https://api.syai.com.example.invalid" + OttaiConstants.EP_GET_BIND_DEVICE,
            "https://api.syai.com/cgm/app/server-other/user/apiToken",
        )
        for (url in urls) {
            val targets = mutableListOf<String>()
            val result = OttaiCloudClient.requestWithResult("GET", url, null, headers, openConnection = { target ->
                targets += target
                object : HttpURLConnection(URL(target)) {
                    override fun connect() = Unit
                    override fun usingProxy() = false
                    override fun disconnect() = Unit
                    override fun getResponseCode() = 200
                    override fun getInputStream() = ByteArrayInputStream("""{"code":"OK","data":null}""".toByteArray())
                }
            })
            assertNull(result.failure)
            assertEquals(listOf(url), targets)
        }
    }

    @Test fun syaiWebAndBothMobileGatewaysEncryptTheEntireLoginAndProfileChain() {
        for (base in listOf(OttaiConstants.WEB_BASE_SYAI, OttaiConstants.API_BASE_SYAI, OttaiConstants.API_BASE_GLOBAL)) {
            for ((method, path, body) in listOf(
                Triple("GET", "/user/apiToken?signature=synthetic-signature", null),
                Triple("POST", if (base == OttaiConstants.WEB_BASE_SYAI) "/user/mail/login" else "/user/accountLogin",
                    """{"password":"synthetic-password","signature":"synthetic-signature"}"""),
                Triple("GET", "/user/getUser", null),
            )) {
                val server = Server(base)
                val result = server.request(method, path, body)
                assertNull(result.failure)
                val exchange = server.calls.first()
                val actual = server.calls.last()
                assertEquals(if (base == OttaiConstants.WEB_BASE_SYAI)
                    "https://www.syai.com/api/cgm/security/official/server/security/exchangeKey"
                    else "$base/cgm/security/app/server/security/exchangeKey", exchange.url)
                assertTrue(actual.url.startsWith(if (base == OttaiConstants.WEB_BASE_SYAI)
                    "https://www.syai.com/api/cgm/security/web/" else "$base/cgm/security/app/server/"))
                assertFalse(actual.url.contains("synthetic-signature"))
                assertFalse(actual.body.orEmpty().contains("synthetic-password"))
                assertEquals("synthetic-token", actual.headers["Authorization"])
                assertEquals("ottai-watch", actual.headers["appName"])
                assertFalse(actual.headers.keys.any { it.startsWith("X-Forwarded", true) })
                if (base == OttaiConstants.WEB_BASE_SYAI) {
                    assertEquals("synthetic-fingerprint", actual.headers["deviceId"])
                    assertEquals(16, decode(actual.headers.getValue("cipherNonceId")).size)
                } else assertEquals(headers["deviceId"], actual.headers["deviceId"])
                assertEquals(headers["timestamp"], actual.headers["timestamp"])
            }
        }
    }

    @Test fun otaOfferAndSuccessReportUseTheIssuingBackendForEveryRegion() {
        for (base in listOf(OttaiConstants.API_BASE, OttaiConstants.API_BASE_GLOBAL, OttaiConstants.API_BASE_SYAI)) {
            val server = Server(base)
            val common = if (base == OttaiConstants.API_BASE)
                OttaiCloudClient.cnPhoneHeaders("n:synthetic-cn", "synthetic-token", 0L, "synthetic") else headers
            val client = OttaiCloudClient.OtaClient(base, common, server::connection)
            try {
                server.business = JSONObject("""{"code":"OK","data":{"requiredUpgrade":true,"allowUpgrade":false,"downloadUrl":"https://firmware.example/V1.8.0.gbl"}}""")
                val source = "vE1.2.3(V1.7.SH2542.1),STDRD"
                val offer = client.judgeOta("001122334455", source)
                assertTrue(offer.required)
                assertFalse(offer.allowed)
                assertEquals("https://firmware.example/V1.8.0.gbl", offer.downloadUrl)
                assertEquals(source, server.clearQueries.single().getString("deviceVersion"))
                assertEquals("001122334455", server.clearQueries.single().getString("mac"))
                assertEquals("cgm", server.clearQueries.single().getString("deviceType"))
                assertTrue(server.calls.last().url.startsWith("$base/cgm/security/app/server/ota/upgradeVersion/judge?"))

                server.business = JSONObject("""{"code":"OK","data":null}""")
                client.reportOtaSuccess("001122334455", source, "V1.8.0")
                assertEquals(3, server.calls.size)
                assertEquals("$base/cgm/security/app/server/device/ota/upgrade", server.calls.last().url)
                assertEquals("POST", server.calls.last().method)
                assertEquals(listOf("1", "2"), server.calls.drop(1).map { it.headers["cipherSeq"] })
                assertEquals(2, server.calls.drop(1).map { it.headers["traceId"] }.distinct().size)
                val report = server.clearBodies.single()
                assertEquals(source, report.getString("sourceVersion"))
                assertEquals("V1.8.0", report.getString("targetVersion"))
                assertEquals(1, report.getInt("upgradeStatus"))
                assertTrue(server.calls.all { it.url.startsWith("$base/cgm/security/app/server/") })
                assertTrue(server.calls.all { it.headers["Authorization"] == "synthetic-token" })
                assertTrue(server.calls.all { it.headers["deviceId"] == common["deviceId"] })
                if (base != OttaiConstants.API_BASE) assertTrue(server.calls.all { call ->
                    call.headers.keys.none { it in setOf("X-Forwarded-For", "X-Real-IP", "CF-Connecting-IP", "True-Client-IP") }
                })
            } finally { client.close() }
            assertEquals("cancelled", assertThrows(OttaiOtaCloudException::class.java) {
                client.judgeOta("001122334455", "V1.7")
            }.diagnostic)
            assertEquals(3, server.calls.size)
        }
    }

    @Test fun regionalAppVersionFailureDoesNotBecomeASensorFirmwareOffer() {
        for (base in listOf(OttaiConstants.API_BASE_GLOBAL, OttaiConstants.API_BASE_SYAI)) {
            val server = Server(base)
            val client = OttaiCloudClient.OtaClient(base, headers, server::connection)
            try {
                server.business = JSONObject().put("code", OttaiCloudClient.BIZ_UPGRADE_VERSION)
                val error = assertThrows(OttaiOtaCloudException::class.java) { client.judgeOta("001122334455", "V1.7") }
                assertEquals(OttaiCloudClient.BIZ_UPGRADE_VERSION, error.businessCode)
                assertEquals(2, server.calls.size)
            } finally { client.close() }
        }
    }

    @Test fun explicitPreparationBindsOnlyThroughTheExperimentsIssuingAccount() {
        for (base in listOf(OttaiConstants.API_BASE, OttaiConstants.API_BASE_GLOBAL, OttaiConstants.API_BASE_SYAI)) {
            val server = Server(base)
            val common = if (base == OttaiConstants.API_BASE)
                OttaiCloudClient.cnPhoneHeaders("n:synthetic-cn", "synthetic-token", 0L, "synthetic") else headers
            server.business = JSONObject("""{"code":"OK","data":{"mac":"001122334455","keyA":"encrypted-key","deviceVersion":"V1.7"}}""")
            val client = OttaiCloudClient.OtaClient(base, common, server::connection, userId = "synthetic-user")
            try {
                val beforeMs = System.currentTimeMillis()
                assertEquals("001122334455", client.bindMaterials("001122334455", "V1.7").mac)
                val afterMs = System.currentTimeMillis()
                assertEquals("$base/cgm/security/app/server/deviceBind/composite/bindV3", server.calls.last().url)
                assertEquals("synthetic-user", server.clearBodies.single().getString("userId"))
                assertEquals("V1.7", server.clearBodies.single().getString("deviceVersion"))
                val expected = if (base == OttaiConstants.API_BASE_SYAI) {
                    beforeMs..afterMs
                } else {
                    (beforeMs / 1_000L)..(afterMs / 1_000L)
                }
                val activeTime = server.clearBodies.single().getLong("activeTime")
                assertTrue("$base sent activeTime=$activeTime, expected $expected", activeTime in expected)
            } finally { client.close() }
        }
    }

    @Test fun bindUsesFullBleRevisionAndRecoversKeysFromALostOrPreviouslyCompletedBind() {
        val version = "E1.2.6(V1.7.SH2616.1),STDRD"
        for (code in listOf("OTA_UPGRADE_REQUIRED", "AppDevice_AlreadyUsed", "AppUser_AlreadyBinding")) {
            val server = Server()
            server.businessForPath = { path ->
                if (path.endsWith("/bindV3")) JSONObject().put("code", code)
                else JSONObject("""{"code":"OK","data":{"cgmDeviceRespVO":{"mac":"001122334455","keyA":"encrypted-key","deviceVersion":"E1.2.6(V1.7.SH2616.1)"}}}""")
            }
            val client = OttaiCloudClient.OtaClient(OttaiConstants.API_BASE_GLOBAL, headers, server::connection, userId = "synthetic-user")
            try {
                assertEquals("001122334455", client.bindMaterials("001122334455", version).mac)
                assertEquals(listOf("POST", "POST", "GET"), server.calls.map { it.method })
                assertTrue(server.calls.last().url.endsWith("/deviceBind/getBindDevice"))
                assertEquals(version, server.clearBodies.single().getString("deviceVersion"))
                assertEquals(1, server.calls.count { it.url.endsWith("/bindV3") })
            } finally { client.close() }
        }
    }

    @Test fun lostBindResponseIsRecoveredReadOnlyInsteadOfRebinding() {
        val server = Server()
        server.businessForPath = { path ->
            if (path.endsWith("/bindV3")) throw java.io.IOException("synthetic response lost after commit")
            JSONObject("""{"code":"OK","data":{"mac":"001122334455","keyA":"encrypted-key","deviceVersion":"V1.7"}}""")
        }
        val client = OttaiCloudClient.OtaClient(OttaiConstants.API_BASE_GLOBAL, headers, server::connection, userId = "synthetic-user")
        try {
            assertEquals("001122334455", client.bindMaterials("001122334455", "V1.7").mac)
            assertEquals(1, server.calls.count { it.url.endsWith("/bindV3") })
            assertTrue(server.calls.last().url.endsWith("/deviceBind/getBindDevice"))
        } finally { client.close() }
    }

    @Test fun bindRecoveryCannotBorrowAnotherSensorsKeysOrAnotherFirmwareBuild() {
        for ((mac, version) in listOf("AABBCCDDEEFF" to "V1.7", "001122334455" to "V1.8")) {
            val server = Server()
            server.businessForPath = { path ->
                if (path.endsWith("/bindV3")) JSONObject().put("code", "OTA_UPGRADE_REQUIRED")
                else JSONObject("""{"code":"OK","data":{"mac":"$mac","keyA":"encrypted-key","deviceVersion":"$version"}}""")
            }
            val client = OttaiCloudClient.OtaClient(OttaiConstants.API_BASE_GLOBAL, headers, server::connection, userId = "synthetic-user")
            try {
                assertEquals("OTA_UPGRADE_REQUIRED", assertThrows(OttaiOtaCloudException::class.java) {
                    client.bindMaterials("001122334455", "V1.7")
                }.businessCode)
                assertEquals(3, server.calls.size)
            } finally { client.close() }
        }
    }

    @Test fun expiredAccountDoesNotTriggerBindFallbackRequests() {
        val server = Server()
        server.business = JSONObject().put("code", OttaiCloudClient.BIZ_TOKEN_INVALID)
        val client = OttaiCloudClient.OtaClient(OttaiConstants.API_BASE_GLOBAL, headers, server::connection, userId = "synthetic-user")
        try {
            assertEquals(OttaiCloudClient.BIZ_TOKEN_INVALID, assertThrows(OttaiOtaCloudException::class.java) {
                client.bindMaterials("001122334455", "V1.7")
            }.businessCode)
            assertEquals(2, server.calls.size)
        } finally { client.close() }
    }

    @Test fun explicitCloudProofUsesTheCapturedRegionalIdentityAndExactlyTheSignedTimestamp() {
        for (base in listOf(OttaiConstants.API_BASE, OttaiConstants.API_BASE_GLOBAL, OttaiConstants.API_BASE_SYAI)) {
            val server = Server(base)
            val profile = when (base) {
                OttaiConstants.API_BASE -> OttaiRegistry.SessionProfile.CN_PHONE
                OttaiConstants.API_BASE_GLOBAL -> OttaiRegistry.SessionProfile.GLOBAL_PHONE
                else -> OttaiRegistry.SessionProfile.WATCH
            }
            val common = when (profile) {
                OttaiRegistry.SessionProfile.CN_PHONE -> OttaiCloudClient.cnPhoneHeaders("n:synthetic-cn", "synthetic-token", 0L, "synthetic")
                OttaiRegistry.SessionProfile.GLOBAL_PHONE -> headers + mapOf("appName" to "ottai",
                    "packageName" to "com.ottai.seas", "deviceId" to "ottai:a:synthetic-global")
                else -> headers
            }
            val param = ByteArray(68) { it.toByte() }
            val signature = ByteArray(32) { (it + 128).toByte() }
            server.business = JSONObject().put("code", "OK").put("data", JSONObject()
                .put("auth", "11".repeat(68)).put("shaInfo", "22".repeat(32)).put("cf", "unused"))
            val client = OttaiCloudClient.OtaClient(base, common, server::connection)
            try {
                assertEquals("11".repeat(68), client.verifySensor("001122334455", param, signature).authHost)
                val actual = server.calls.last()
                assertEquals("$base/cgm/security/app/server/cgmAuth/verify", actual.url)
                val body = server.clearBodies.single()
                val timestamp = actual.headers.getValue("timestamp").toLong()
                assertEquals(timestamp.toString(), body.getString("timestamp"))
                assertEquals(OttaiCrypto.bytesToHex(param).uppercase(), body.getString("paramStr"))
                assertEquals(OttaiCrypto.bytesToHex(signature).uppercase(), body.getString("shaInfo"))
                val app = common.getValue("appName")
                val expected = OttaiCloudClient.cgmAuthVerifySign(
                    profile,
                    common.getValue("deviceId").removePrefix("$app:a:"), timestamp,
                    "001122334455", body.getString("paramStr"), body.getString("shaInfo"))
                assertEquals(expected, body.getString("sign"))
                assertEquals(common["Authorization"], actual.headers["Authorization"])
                assertFalse(actual.body.orEmpty().contains(body.getString("paramStr")))
                assertEquals(setOf("mac", "paramStr", "shaInfo", "sign", "timestamp"), body.keys().asSequence().toSet())
            } finally { client.close() }
        }
    }

    @Test fun cloudProofCannotAcceptAPlaintextOrUnauthenticatedResponse() {
        for (plaintext in listOf(true, false)) {
            val server = Server()
            server.plaintextResponse = plaintext
            server.corruptResponse = !plaintext
            server.business = JSONObject("""{"code":"OK","data":{"auth":"${"11".repeat(68)}","shaInfo":"${"22".repeat(32)}"}}""")
            val client = OttaiCloudClient.OtaClient(OttaiConstants.API_BASE_GLOBAL, headers, server::connection)
            try {
                assertThrows(OttaiOtaCloudException::class.java) {
                    client.verifySensor("001122334455", ByteArray(68), ByteArray(32))
                }
            } finally { client.close() }
        }
    }

    @Test fun cnCloudProofPreservesAuthenticatedBusinessRejectionWithoutReturningMaterials() {
        val server = Server(OttaiConstants.API_BASE)
        server.business = JSONObject().put("code", "Device_Auth_Error")
            .put("message", "private-token").put("data", JSONObject().put("auth", "private-auth"))
        val common = OttaiCloudClient.cnPhoneHeaders("n:synthetic-cn", "synthetic-token", 0L, "synthetic")
        val client = OttaiCloudClient.OtaClient(OttaiConstants.API_BASE, common, server::connection)
        try {
            val error = assertThrows(OttaiOtaCloudException::class.java) {
                client.verifySensor("001122334455", ByteArray(68), ByteArray(32))
            }
            assertEquals("ota_request_http=200_biz=Device_Auth_Error", error.diagnostic)
            assertEquals("Device_Auth_Error", error.businessCode)
            assertEquals(2, server.calls.size)
            assertTrue(server.calls.last().url.endsWith("/cgmAuth/verify"))
        } finally { client.close() }
    }

    @Test fun globalPhoneUses1535HeadersCipherUserIdAndAuthenticatedCipherIdentity() {
        val base = OttaiConstants.API_BASE_GLOBAL
        val server = Server(base)
        val common = OttaiCloudClient.globalPhoneHeaders(
            deviceId = "synthetic-global",
            accessToken = "synthetic-token",
            timestamp = 123L,
            traceId = "synthetic-trace",
            deviceModel = "Pixel 8 Pro",
            locale = java.util.Locale.UK,
            timeZone = java.util.TimeZone.getTimeZone("UTC"),
        ) + ("productModel" to "M8")
        val result = OttaiCloudClient.requestWithResult(
            "POST",
            base + OttaiConstants.EP_VALIDATE_BY_MAC_V3,
            """{"mac":"001122334455","signature":"synthetic-sig"}""",
            common,
            openConnection = server::connection,
        )
        assertNull(result.failure)
        assertEquals(2, server.calls.size)
        assertFalse(server.calls.first().headers.containsKey("cipherIdentity"))
        val actual = server.calls.last()
        assertEquals("$base/cgm/security/app/server/device/validateDeviceByMacV3", actual.url)
        assertEquals("1.53.5", actual.headers["versionName"])
        assertEquals("264626", actual.headers["versionCode"])
        assertEquals("Android", actual.headers["ua"])
        assertEquals("M8", actual.headers["productModel"])
        assertEquals("ottai:a:synthetic-global", actual.headers["cipherUserId"])
        assertFalse(actual.headers.containsKey("webDeviceId"))
        assertFalse(actual.headers.keys.any { it.startsWith("X-Forwarded", true) })
        val decodedIdentity = server.clearIdentities.single()
        assertEquals(
            listOf("1", "ottai:a:synthetic-global", "", "", "", "1.53.5", "Android", "Pixel 8 Pro", "com.ottai.seas"),
            (0 until decodedIdentity.length()).map { decodedIdentity.getString(it) },
        )
    }

    @Test fun regionalOtaCannotAcceptPlaintextOrUnauthenticatedOffers() {
        for (plaintext in listOf(true, false)) {
            val server = Server()
            server.plaintextResponse = plaintext
            server.corruptResponse = !plaintext
            server.business = JSONObject("""{"code":"OK","data":{"requiredUpgrade":true,"allowUpgrade":true,"downloadUrl":"https://firmware.example/V1.8.0.gbl"}}""")
            val client = OttaiCloudClient.OtaClient(OttaiConstants.API_BASE_GLOBAL, headers, server::connection)
            try {
                assertEquals("ota_response_cipher", assertThrows(OttaiOtaCloudException::class.java) {
                    client.judgeOta("001122334455", "V1.7")
                }.diagnostic)
            } finally { client.close() }
        }
    }

    private fun encode(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    private fun decode(value: String) = Base64.getDecoder().decode(value)
    private fun sha(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun hmac(key: ByteArray, input: ByteArray) = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256")); doFinal(input)
    }
}
