package tk.glucodata.drivers.ottai

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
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

class OttaiNetSecurityTests {
    private val fixture = JSONObject(requireNotNull(javaClass.getResourceAsStream("/ottai-net-security.json"))
        .bufferedReader().use { it.readText() })
    private fun fixedKey(): KeyPair {
        // Public test-vector scalar 1. No live key material is saved in this fixture.
        val params = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
        val factory = KeyFactory.getInstance("EC")
        return KeyPair(factory.generatePublic(ECPublicKeySpec(params.generator, params)),
            factory.generatePrivate(ECPrivateKeySpec(BigInteger.ONE, params)))
    }
    private fun same(expected: JSONObject, actual: JSONObject) {
        assertEquals(expected.keys().asSequence().toSet(), actual.keys().asSequence().toSet())
        expected.keys().forEach { assertEquals(it, expected.get(it).toString(), actual.get(it).toString()) }
    }
    private inner class Harness {
        var time = fixture.getLong("now")
        var exchanges = 0
        var sends = 0
        var exchangeReply = JSONObject(fixture.getJSONObject("exchangeResponse").toString())
        var reply = JSONObject(fixture.getJSONObject("response").toString())
        var status = 200
        var randomCall = 0
        var validateExchange = true
        var interruptAfterExchange = false
        var sent: (String, String, Map<String, String>, Map<String, String>, String?) -> Unit = { _, _, _, _, _ -> }
        val client = OttaiNetSecurity(fixture.getString("deviceId"),
            exchange = { request ->
                exchanges++
                if (validateExchange) same(fixture.getJSONObject("exchangeRequest"), request)
                if (interruptAfterExchange) Thread.currentThread().interrupt()
                OttaiNetSecurity.Reply(200, exchangeReply)
            },
            send = { method, path, headers, query, body ->
                sends++; sent(method, path, headers, query, body)
                OttaiNetSecurity.Reply(status, reply)
            }, clock = { time }, keyPair = ::fixedKey,
            randomBytes = { count -> randomCall++; ByteArray(count) { (randomCall * 16 + it).toByte() } })
        fun get(): JSONObject = client.request("GET", "/ota/upgradeVersion/judge",
            mapOf("deviceVersion" to fixture.getJSONObject("query").getString("deviceVersion")))
    }

    @Test fun exactIndependentExchangeQueryAndResponseVectorsPass() {
        val h = Harness()
        h.sent = { method, path, headers, query, body ->
            assertEquals("GET", method)
            assertEquals("/ota/upgradeVersion/judge", path)
            same(fixture.getJSONObject("get").getJSONObject("headers"), JSONObject(headers))
            same(fixture.getJSONObject("get").getJSONObject("envelope"), JSONObject(query))
            assertNull(body)
        }
        val result = h.get()
        assertEquals("OK", result.getString("code"))
        assertFalse(result.getJSONObject("data").getBoolean("requiredUpgrade"))
        assertEquals(1, h.exchanges)
        assertEquals(1, h.sends)
    }

    @Test fun reportUsesCachedSecretNextSequenceAndAnEncryptedBody() {
        val h = Harness(); h.get()
        h.sent = { method, path, headers, query, body ->
            assertEquals("POST", method)
            assertEquals("/device/ota/upgrade", path)
            same(fixture.getJSONObject("post").getJSONObject("headers"), JSONObject(headers))
            same(fixture.getJSONObject("post").getJSONObject("envelope"), JSONObject(requireNotNull(body)))
            assertTrue(query.isEmpty())
        }
        h.client.request("POST", "/device/ota/upgrade", body = fixture.getString("report"))
        assertEquals(1, h.exchanges)
        assertEquals(2, h.sends)
    }

    @Test fun wrongServerSignatureCannotSendARequest() {
        val h = Harness()
        h.exchangeReply.getJSONObject("data").put("serverSignature", "00".repeat(32))
        assertEquals("ota_exchange_crypto", assertThrows(OttaiOtaCloudException::class.java) { h.get() }.diagnostic)
        assertEquals(0, h.sends)
    }

    @Test fun unauthenticatedExchangePayloadCannotSendARequest() {
        val h = Harness()
        h.exchangeReply.getJSONObject("data").put("authTag", "AA==")
        assertEquals("ota_exchange_crypto", assertThrows(OttaiOtaCloudException::class.java) { h.get() }.diagnostic)
        assertEquals(0, h.sends)
    }

    @Test fun changedResponseTagAndSecretIdentityAreRejected() {
        for (field in listOf("cipherMac", "cipherSecretId")) {
            val h = Harness()
            h.reply.put(field, "changed")
            assertEquals("ota_response_cipher", assertThrows(OttaiOtaCloudException::class.java) { h.get() }.diagnostic)
            assertEquals(1, h.sends)
        }
    }

    @Test fun plaintextSuccessCannotStandInForAuthenticatedData() {
        val h = Harness()
        h.reply = JSONObject("{\"code\":\"OK\",\"data\":{\"allowUpgrade\":true}}")
        assertEquals("ota_response_cipher", assertThrows(OttaiOtaCloudException::class.java) { h.get() }.diagnostic)
    }

    @Test fun serverBusinessCodeSurvivesWithoutExposingMessagesOrRetrying() {
        val h = Harness()
        h.status = 403
        h.reply = JSONObject().put("code", "NET_SECURITY_PLAINTEXT_ROUTE_FORBIDDEN")
            .put("msg", "private-token https://host/private-signed-url")
        val error = assertThrows(OttaiOtaCloudException::class.java) { h.get() }
        assertEquals("ota_request_NET_SECURITY_PLAINTEXT_ROUTE_FORBIDDEN", error.diagnostic)
        assertEquals(1, h.exchanges)
        assertEquals(1, h.sends)
    }

    @Test fun missingExchangeFieldsProduceABoundedDiagnostic() {
        val h = Harness(); h.exchangeReply = JSONObject("{\"code\":\"OK\"}")
        assertEquals("ota_exchange_response", assertThrows(OttaiOtaCloudException::class.java) { h.get() }.diagnostic)
        assertEquals(0, h.sends)
    }

    @Test fun httpSuccessDoesNotHideBusinessRejections() {
        for (code in listOf("Error", "Device_Auth_Error", "AppDevice_Upgrade_Version", "40001")) {
            val h = Harness()
            h.reply = JSONObject().put("code", code).put("message", "private-token https://host/private-signed-url")
                .put("data", JSONObject().put("auth", "private-auth"))
            val error = assertThrows(OttaiOtaCloudException::class.java) { h.get() }
            assertEquals("ota_request_http=200_biz=$code", error.diagnostic)
            assertEquals(code, error.businessCode)
            assertEquals(200, error.httpStatus)
            assertEquals(1, h.sends)
        }
    }

    @Test fun malformedOrOversizedBusinessCodesCannotEscapeInDiagnostics() {
        for (code in listOf("Error\nprivate-token", "https://host/private", "Error " + "x".repeat(100), "x".repeat(97))) {
            val h = Harness()
            h.reply = JSONObject().put("code", code).put("message", "private-token")
            val error = assertThrows(OttaiOtaCloudException::class.java) { h.get() }
            assertEquals("ota_request_http=200", error.diagnostic)
            assertEquals("", error.businessCode)
        }
    }

    @Test fun closingTheClientForcesANewExchange() {
        val h = Harness(); h.get(); h.client.close(); h.get()
        assertEquals(2, h.exchanges)
        assertEquals(2, h.sends)
    }

    @Test fun expiredSecretCannotBeReusedWhenReplacementExchangeIsStale() {
        val h = Harness(); h.get()
        h.time = fixture.getLong("expires") + 1
        h.validateExchange = false
        assertEquals("ota_exchange_crypto", assertThrows(OttaiOtaCloudException::class.java) { h.get() }.diagnostic)
        assertEquals(2, h.exchanges)
        assertEquals(1, h.sends)
    }

    @Test fun genericExchangeRefusalIsRetriedOnceThenReported() {
        for (persistent in listOf(false, true)) {
            var exchanges = 0
            val pauses = mutableListOf<Long>()
            val client = OttaiNetSecurity(fixture.getString("deviceId"), exchange = { _ ->
                exchanges++
                if (persistent || exchanges == 1) OttaiNetSecurity.Reply(200, JSONObject().put("code", "Error"))
                else OttaiNetSecurity.Reply(200, fixture.getJSONObject("exchangeResponse"))
            }, send = { _, _, _, _, _ -> OttaiNetSecurity.Reply(200, fixture.getJSONObject("response")) },
                clock = { fixture.getLong("now") }, keyPair = ::fixedKey,
                randomBytes = { size -> ByteArray(size) { (16 + it).toByte() } }, pause = { pauses += it })
            if (persistent) {
                val error = assertThrows(OttaiOtaCloudException::class.java) {
                    client.request("GET", "/ota/upgradeVersion/judge", mapOf("deviceVersion" to "V1.7"))
                }
                assertEquals("ota_exchange_http=200_biz=Error", error.diagnostic)
            } else {
                assertEquals("OK", client.request("GET", "/ota/upgradeVersion/judge", mapOf("deviceVersion" to "V1.7")).getString("code"))
            }
            assertEquals(2, exchanges)
            assertEquals(1, pauses.size)
        }
    }

    @Test fun serverErrorsAndEmptySuccessBodiesAreRetriedOnce() {
        for (reply in listOf(OttaiNetSecurity.Reply(502, null), OttaiNetSecurity.Reply(500, JSONObject().put("code", "Error")),
            OttaiNetSecurity.Reply(200, null))) {
            var exchanges = 0
            val pauses = mutableListOf<Long>()
            val client = OttaiNetSecurity(fixture.getString("deviceId"), exchange = { exchanges++; reply },
                send = { _, _, _, _, _ -> error("no request without a secret") },
                clock = { fixture.getLong("now") }, keyPair = ::fixedKey, pause = { pauses += it })
            assertThrows(OttaiOtaCloudException::class.java) { client.request("GET", "/x") }
            assertEquals(2, exchanges)
            assertEquals(1, pauses.size)
        }
    }

    @Test fun exchangeTimeoutRetriesWithAFreshKeyAndStillNeverReplaysTheBusinessRequest() {
        val keys = mutableListOf<String>()
        var business = 0
        val client = OttaiNetSecurity(fixture.getString("deviceId"), exchange = { request ->
            keys += request.getString("clientPubKeyX")
            if (keys.size == 1) throw java.net.SocketTimeoutException("synthetic timeout")
            OttaiNetSecurity.Reply(200, fixture.getJSONObject("exchangeResponse"))
        }, send = { _, _, _, _, _ ->
            business++
            throw java.net.SocketTimeoutException("synthetic business timeout")
        }, clock = { fixture.getLong("now") },
            keyPair = { if (keys.isEmpty()) OttaiBleAuth.generateKeyPair() else fixedKey() }, pause = {})
        assertThrows(java.net.SocketTimeoutException::class.java) {
            client.request("POST", "/deviceBind/composite/bindV3", body = "{}")
        }
        assertEquals(2, keys.distinct().size)
        assertEquals(1, business)
    }

    @Test fun definiteExchangeRefusalsAreNotRetried() {
        for (reply in listOf(OttaiNetSecurity.Reply(403, JSONObject().put("code", "Error")),
            OttaiNetSecurity.Reply(401, null),
            OttaiNetSecurity.Reply(403, null),
            OttaiNetSecurity.Reply(200, JSONObject().put("code", "AuthFailed_TokenInvalid")),
            OttaiNetSecurity.Reply(200, JSONObject().put("code", "NET_SECURITY_SIGNATURE_INVALID")),
            OttaiNetSecurity.Reply(503, JSONObject().put("code", "AuthFailed_TokenInvalid")),
            OttaiNetSecurity.Reply(500, JSONObject().put("code", "NET_SECURITY_SIGNATURE_INVALID")))) {
            var exchanges = 0
            val client = OttaiNetSecurity(fixture.getString("deviceId"), exchange = { exchanges++; reply },
                send = { _, _, _, _, _ -> error("no request without a secret") },
                clock = { fixture.getLong("now") }, keyPair = ::fixedKey, pause = { error("no retry") })
            assertThrows(OttaiOtaCloudException::class.java) { client.request("GET", "/x") }
            assertEquals(1, exchanges)
        }
    }

    @Test fun exchangeCanCorrectClockOffsetOnceBeforeEncrypting() {
        var exchanges = 0
        val client = OttaiNetSecurity(fixture.getString("deviceId"), exchange = { request ->
            exchanges++
            if (exchanges == 1) {
                assertEquals(fixture.getLong("now") - 10_000, request.getLong("clientTimestamp"))
                OttaiNetSecurity.Reply(200, JSONObject().put("code", "CLIENT_CLOCK_OFFSET").put("currentTime", fixture.getLong("now")))
            } else {
                same(fixture.getJSONObject("exchangeRequest"), request)
                OttaiNetSecurity.Reply(200, fixture.getJSONObject("exchangeResponse"))
            }
        }, send = { _, _, headers, _, _ ->
            assertEquals(fixture.getLong("now").toString(), headers["cipherTimeNow"])
            OttaiNetSecurity.Reply(200, fixture.getJSONObject("response"))
        }, clock = { fixture.getLong("now") - 10_000 }, keyPair = ::fixedKey,
            randomBytes = { size -> ByteArray(size) { (16 + it).toByte() } })
        assertEquals("OK", client.request("GET", "/ota/upgradeVersion/judge", mapOf("deviceVersion" to "V1.7")).getString("code"))
        assertEquals(2, exchanges)
    }

    @Test fun cancellationStopsBeforeExchangeOrBeforeTheApplicationRequest() {
        for (duringExchange in listOf(false, true)) {
            val h = Harness()
            try {
                h.interruptAfterExchange = duringExchange
                if (!duringExchange) Thread.currentThread().interrupt()
                assertEquals("cancelled", assertThrows(OttaiOtaCloudException::class.java) { h.get() }.diagnostic)
                assertEquals(if (duringExchange) 1 else 0, h.exchanges)
                assertEquals(0, h.sends)
            } finally { Thread.interrupted(); h.client.close() }
        }
    }

    @Test fun exchangeAccepts31ByteUnpaddedAnd33ByteSignPrefixedServerCoordinates() {
        val params = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
        val factory = KeyFactory.getInstance("EC")
        // Deterministic secp256r1 scalar d=379 whose public affineX begins with 0x00 (31 bytes unpadded)
        // and affineY has MSB=1 (33 bytes with 0x00 sign prefix).
        val serverPriv = factory.generatePrivate(ECPrivateKeySpec(BigInteger.valueOf(379L), params))
        val rawX31 = OttaiCrypto.hexToBytes("5543894af3d00ed7d740abdbd75c96b06877b787db5f70eea78b90a8d7c00a")
        val rawY32 = OttaiCrypto.hexToBytes("bb4c85a3d8ea29efaafa24406912dd84d5b14dc32bf656ef6c6bd58a5d943f92")
        assertEquals(31, rawX31.size)
        val rawY33 = byteArrayOf(0) + rawY32

        val deviceId = fixture.getString("deviceId")
        val now = fixture.getLong("now")
        val expires = fixture.getLong("expires")
        val secretId = "coord-edge-secret"
        val clientKey = fixedKey()
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(serverPriv); doPhase(clientKey.public, true); generateSecret()
        }
        fun hmac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256")); doFinal(data)
        }
        val prk = hmac(secretId.toByteArray(), shared)
        val info = "$deviceId#$expires#$secretId".toByteArray()
        val aes = hmac(prk, info + byteArrayOf(1))
        val aad = "$deviceId|$secretId".toByteArray()

        for ((xBytes, yBytes) in listOf(rawX31 to rawY32, rawX31 to rawY33)) {
            val sxB64 = Base64.getEncoder().encodeToString(xBytes)
            val syB64 = Base64.getEncoder().encodeToString(yBytes)
            val sig = MessageDigest.getInstance("SHA-256")
                .digest("$deviceId$sxB64$syB64$now".toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            val iv = ByteArray(12) { 5 }
            val enc = Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(aes, "AES"), GCMParameterSpec(128, iv))
                updateAAD(aad); doFinal((sxB64 + syB64).toByteArray())
            }
            val exchangeResp = JSONObject().put("code", "OK").put("data", JSONObject()
                .put("serverPubKeyX", sxB64).put("serverPubKeyY", syB64)
                .put("serverTimestamp", now).put("serverSignature", sig)
                .put("expireTime", expires).put("secretId", secretId)
                .put("iv", Base64.getEncoder().encodeToString(iv))
                .put("ciphertext", Base64.getEncoder().encodeToString(enc.dropLast(16).toByteArray()))
                .put("authTag", Base64.getEncoder().encodeToString(enc.takeLast(16).toByteArray())))

            val respIv = ByteArray(12) { 9 }
            val respEnc = Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(aes, "AES"), GCMParameterSpec(128, respIv))
                updateAAD(aad); doFinal("""{"code":"OK","data":null}""".toByteArray())
            }
            val respJson = JSONObject().put("code", "OK").put("cipherSecretId", secretId)
                .put("cipherNonce", Base64.getEncoder().encodeToString(respIv))
                .put("cipherText", Base64.getEncoder().encodeToString(respEnc.dropLast(16).toByteArray()))
                .put("cipherMac", Base64.getEncoder().encodeToString(respEnc.takeLast(16).toByteArray()))

            val client = OttaiNetSecurity(deviceId,
                exchange = { OttaiNetSecurity.Reply(200, exchangeResp) },
                send = { _, _, _, _, _ -> OttaiNetSecurity.Reply(200, respJson) },
                clock = { now }, keyPair = ::fixedKey)
            assertEquals("OK", client.request("GET", "/x").getString("code"))
        }

        // Invalid coordinate lengths (empty, 34 bytes, non-zero-prefixed 33 bytes, all-zero) must still fail.
        for (bad in listOf(ByteArray(0), ByteArray(34) { 1 }, ByteArray(33) { 1 }, ByteArray(32) { 0 })) {
            val h = Harness()
            h.exchangeReply.getJSONObject("data").put("serverPubKeyX", Base64.getEncoder().encodeToString(bad))
            assertEquals("ota_exchange_crypto", assertThrows(OttaiOtaCloudException::class.java) { h.get() }.diagnostic)
        }
    }

    @Test fun cipherIdentityEncryptsEightHeadersInOfficialOrderWithIdentityV1KeyAndSecretIdAad() {
        val deviceId = fixture.getString("deviceId")
        val sourceHeaders = mapOf(
            "deviceId" to deviceId,
            "versionName" to "1.53.5",
            "ua" to "Android",
            "deviceModel" to "SM-A205F/DS",
            "packageName" to "com.ottai.seas",
        )
        var capturedHeaders: Map<String, String>? = null
        val client = OttaiNetSecurity(
            deviceId,
            exchange = { OttaiNetSecurity.Reply(200, fixture.getJSONObject("exchangeResponse")) },
            send = { _, _, headers, _, _ ->
                capturedHeaders = headers
                OttaiNetSecurity.Reply(200, fixture.getJSONObject("response"))
            },
            identityHeaders = sourceHeaders,
            clock = { fixture.getLong("now") },
            keyPair = ::fixedKey,
            randomBytes = { size -> ByteArray(size) { (0x20 + it).toByte() } },
        )
        assertEquals("OK", client.request("GET", "/ota/upgradeVersion/judge",
            mapOf("deviceVersion" to fixture.getJSONObject("query").getString("deviceVersion"))).getString("code"))

        val cipherIdentity = requireNotNull(capturedHeaders?.get("cipherIdentity"))
        val parts = cipherIdentity.split('.')
        assertEquals(3, parts.size)

        // Independently derive session AES key from fixture exchange and then identity:v1 key.
        val exData = fixture.getJSONObject("exchangeResponse").getJSONObject("data")
        val sx = Base64.getDecoder().decode(exData.getString("serverPubKeyX"))
        val sy = Base64.getDecoder().decode(exData.getString("serverPubKeyY"))
        val clientKey = fixedKey()
        val serverPub = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(
            ECPoint(BigInteger(1, sx), BigInteger(1, sy)), (clientKey.public as ECPublicKey).params))
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(clientKey.private); doPhase(serverPub, true); generateSecret()
        }
        fun hmac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256")); doFinal(data)
        }
        val secretId = exData.getString("secretId")
        val expires = exData.get("expireTime").toString()
        val sessionPrk = hmac(secretId.toByteArray(), shared)
        val sessionAes = hmac(sessionPrk, "$deviceId#$expires#$secretId".toByteArray() + byteArrayOf(1))
        val idPrk = hmac(secretId.toByteArray(), sessionAes)
        val idKey = hmac(idPrk, "identity:v1".toByteArray() + byteArrayOf(1))

        val nonce = Base64.getDecoder().decode(parts[0])
        val ct = Base64.getDecoder().decode(parts[1])
        val tag = Base64.getDecoder().decode(parts[2])
        assertEquals(12, nonce.size)
        assertEquals(16, tag.size)
        val plain = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(idKey, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(secretId.toByteArray())
            doFinal(ct + tag)
        }.toString(Charsets.UTF_8)
        assertFalse("Slash must not be escaped like org.json", plain.contains("\\/"))
        val arr = JSONArray(plain)
        assertEquals(9, arr.length())
        assertEquals("1", arr.getString(0))
        assertEquals(deviceId, arr.getString(1))
        assertEquals("", arr.getString(2))
        assertEquals("", arr.getString(3))
        assertEquals("", arr.getString(4))
        assertEquals("1.53.5", arr.getString(5))
        assertEquals("Android", arr.getString(6))
        assertEquals("SM-A205F/DS", arr.getString(7))
        assertEquals("com.ottai.seas", arr.getString(8))
    }

    @Test fun duplicateCaseInsensitiveIdentityHeadersAreRejected() {
        val client = OttaiNetSecurity(
            fixture.getString("deviceId"),
            exchange = { OttaiNetSecurity.Reply(200, fixture.getJSONObject("exchangeResponse")) },
            send = { _, _, _, _, _ -> error("must not send duplicate identity headers") },
            identityHeaders = mapOf("deviceId" to "a", "deviceid" to "b"),
            clock = { fixture.getLong("now") },
            keyPair = ::fixedKey,
        )
        assertThrows(IllegalArgumentException::class.java) { client.request("GET", "/x") }
    }
}
