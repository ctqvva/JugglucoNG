package tk.glucodata.drivers.ottai

import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OttaiCloudSessionTests {

    @Test
    fun syaiSecureLoginReadsTheNestedJwtWithoutUsingTheRefreshToken() {
        val data = JSONObject("""{"jwtToken":{"accessToken":"web-jwt","refreshToken":"refresh-secret"}}""")
        assertEquals("web-jwt", OttaiCloudClient.webAccessToken(data))
        assertEquals("", OttaiCloudClient.webAccessToken(JSONObject("""{"jwtToken":{"refreshToken":"refresh-secret"}}""")))
    }

    @Test
    fun syaiMobileLoginMatchesSyaiKitSignatureVectors() {
        val profile = OttaiRegistry.SessionProfile.SYAI_PHONE
        val install = "n:00000000-0000-0000-0000-000000000000"
        val ts = 1783603561915L
        assertEquals("dec8ca8e04c6211894a571a12389e8da", OttaiCloudClient.signForProfile(profile, install, ts))
        assertEquals("9f44c35c6de49c8e5f7fc27374bf32be", OttaiCloudClient.signForProfile(
            profile, install, ts, "11111111-2222-3333-4444-555555555555", "user@example.com", "hunter2",
        ))
        assertEquals(profile, OttaiCloudClient.profileFor(OttaiConstants.API_BASE_SYAI, profile))
        val watch = OttaiRegistry.SessionProfile.WATCH
        assertEquals(watch, OttaiCloudClient.profileFor(OttaiConstants.API_BASE_SYAI, watch))
        assertEquals(watch, OttaiCloudClient.profileFor(OttaiConstants.API_BASE, profile))
    }

    @Test
    fun apiTokenAcceptsStringAndNamedTokenOnly() {
        for (json in listOf("""{"data":"api"}""", """{"data":{"apiToken":"api"}}""", """{"apiToken":"api"}""")) {
            assertEquals("api", OttaiCloudClient.parseApiToken(JSONObject(json)))
        }
        assertNull(OttaiCloudClient.parseApiToken(JSONObject("""{"data":{"apiToken":null}}""")))
        assertNull(OttaiCloudClient.parseApiToken(JSONObject("""{"data":{"accessToken":"other"}}""")))
    }

    @Test
    fun olderOttaiWebLoginStillReadsTheDirectToken() {
        assertEquals("web-jwt", OttaiCloudClient.webAccessToken(JSONObject("""{"accessToken":"web-jwt"}""")))
        assertEquals("", OttaiCloudClient.webAccessToken(JSONObject("""{"accessToken":null}""")))
    }

    @Test
    fun mobileLoginAcceptsEitherTokenEnvelopeAndStillRequiresTheSensorDecryptRoot() {
        for (token in listOf(""""accessToken":"mobile-token"""", """"jwtToken":{"accessToken":"mobile-token"}""")) {
            val data = JSONObject("""{"userId":"42",$token,"glucoseSecretKey":"sensor-root"}""")
            val result = OttaiCloudClient.mobileLoginResult(data)
            assertTrue(result.ok)
            assertEquals("42", result.userId)
            assertEquals("mobile-token", result.accessToken)
            assertEquals("sensor-root", result.glucoseSecretKey)
            data.remove("glucoseSecretKey")
            assertFalse(OttaiCloudClient.mobileLoginResult(data).ok)
        }
    }

    @Test
    fun globalEmailUsesThirdLoginAndAUsernameUsesVariousLoginType3() {
        val (emailRoute, emailBody) = OttaiCloudClient.globalLoginRequest("a@b.c", "enc", "api", "sig")
        assertEquals(OttaiConstants.EP_THIRD_LOGIN_BY_PASSWORD, emailRoute)
        assertFalse(emailBody.has("type"))
        assertFalse(emailBody.has("username"))
        assertEquals(5, emailBody.getInt("source"))

        val (nameRoute, nameBody) = OttaiCloudClient.globalLoginRequest("user1234", "enc", "api", "sig")
        assertEquals(OttaiConstants.EP_VARIOUS_LOGIN, nameRoute)
        assertEquals(3, nameBody.getInt("type"))
        assertEquals(3, nameBody.getInt("loginType"))
        assertEquals("user1234", nameBody.getString("username"))
        for (key in listOf("encryptInfo", "apiToken", "signature", "uuid")) assertTrue(key, nameBody.has(key))
        assertEquals(5, nameBody.getInt("source"))
    }

    @Test
    fun globalLoginStopsOnACredentialVerdictAndFallsBackOnlyWithoutAnAnswer() {
        val session = OttaiCloudClient.LoginResult("42", "mobile-token", "sensor-root")
        val answer = OttaiCloudClient::globalLoginAnswer
        assertEquals(OttaiCloudClient.GlobalLoginAnswer.SIGNED_IN, answer(null, session))
        // The server judged the credentials: never repeat the password on another route.
        for (code in listOf("User_InvalidParams", "User_FAILED_RETRY_TIMES", "AuthFailed_TokenInvalid")) {
            assertEquals(code, OttaiCloudClient.GlobalLoginAnswer.REFUSED,
                answer(OttaiCloudClient.CloudFailure("http=200 biz=$code", code, 200), null))
        }
        // No verdict: transport, server faults (the dead accountLogin's 500), a missing route,
        // or a reply without the sensor decrypt root.
        listOf(
            OttaiCloudClient.CloudFailure("http=500 biz=NET_SECURITY_SYSTEM_ERROR", "NET_SECURITY_SYSTEM_ERROR", 500),
            OttaiCloudClient.CloudFailure("ota_exchange_http=200_biz=Error", "Error", 200),
            OttaiCloudClient.CloudFailure("network: timeout"),
            OttaiCloudClient.CloudFailure("http=404 biz=", "", 404),
            OttaiCloudClient.CloudFailure("http=404 biz=NotFound", "NotFound", 404),
        ).forEach { assertEquals(it.text, OttaiCloudClient.GlobalLoginAnswer.NO_ANSWER, answer(it, null)) }
        assertEquals(OttaiCloudClient.GlobalLoginAnswer.NO_ANSWER, answer(null, null))
        assertEquals(OttaiCloudClient.GlobalLoginAnswer.NO_ANSWER,
            answer(null, OttaiCloudClient.LoginResult("42", "mobile-token", "")))
    }

    @Test
    fun nestedWebLoginUpgradesTheResolvedUsernameExactlyOnce() {
        var profileCalls = 0
        var loginCalls = 0
        val expected = OttaiCloudClient.LoginResult("42", "mobile-token", "sensor-root")
        val result = OttaiCloudClient.upgradeWebSession(
            JSONObject("""{"data":{"jwtToken":{"accessToken":"web-token"}}}"""),
            readProfile = { token ->
                profileCalls++
                assertEquals("web-token", token)
                JSONObject("""{"userName":"server-assigned-name"}""")
            },
            login = { name, token ->
                loginCalls++
                assertEquals("server-assigned-name", name)
                assertEquals("web-token", token)
                expected
            },
        )
        assertEquals(expected, result)
        assertEquals(1, profileCalls)
        assertEquals(1, loginCalls)
    }

    @Test
    fun rejectedPasswordDoesNotTriggerAnotherLoginAttempt() {
        var attempts = 0
        val result = OttaiCloudClient.upgradeWebSession(
            JSONObject("""{"data":{"accessToken":"web-token"}}"""),
            readProfile = { JSONObject("""{"userName":"server-name"}""") },
            login = { _, _ ->
                attempts++
                recordResponse("User_InvalidParams", 200)
                null
            },
        )
        assertNull(result)
        assertEquals(1, attempts)
        assertEquals("User_InvalidParams", OttaiCloudClient.lastFailure?.code)
    }

    @Test
    fun rejectedWebAuthorizationCanRetryOnceWithoutIt() {
        val tokens = mutableListOf<String>()
        val expected = OttaiCloudClient.LoginResult("42", "mobile-token", "sensor-root")
        val result = OttaiCloudClient.upgradeWebSession(
            JSONObject("""{"data":{"jwtToken":{"accessToken":"web-token"}}}"""),
            readProfile = { JSONObject("""{"userName":"server-name"}""") },
            login = { _, token ->
                tokens += token
                if (tokens.size == 1) {
                    recordResponse(OttaiCloudClient.BIZ_TOKEN_INVALID, 401)
                    null
                } else expected
            },
        )
        assertEquals(expected, result)
        assertEquals(listOf("web-token", ""), tokens)
    }

    private fun recordResponse(code: String, status: Int) = OttaiCloudClient.requestWithResult(
        "GET", "https://example.invalid/login", null, emptyMap(),
        openConnection = { url -> object : HttpURLConnection(URL(url)) {
            override fun connect() = Unit
            override fun usingProxy() = false
            override fun disconnect() = Unit
            override fun getResponseCode() = status
            override fun getInputStream() = ByteArrayInputStream("""{"code":"$code"}""".toByteArray())
            override fun getErrorStream() = inputStream
        } },
    )

    @Test
    fun tokenInvalidIsRecognisedFromTheBackendCode() {
        val failure = OttaiCloudClient.CloudFailure(
            "http=401 biz=AuthFailed_TokenInvalid token is invalid",
            OttaiCloudClient.BIZ_TOKEN_INVALID,
        )
        assertTrue(failure.isTokenInvalid)
        assertTrue(OttaiCloudClient.CloudFailure("", "authfailed_tokeninvalid").isTokenInvalid)
    }

    @Test
    fun otherFailuresDoNotSignTheAccountOut() {
        assertFalse(OttaiCloudClient.CloudFailure("apiToken failed").isTokenInvalid)
        assertFalse(
            OttaiCloudClient.CloudFailure("http=200 biz=AppUser_AlreadyBinding", OttaiCloudClient.BIZ_ALREADY_BINDING)
                .isTokenInvalid,
        )
        assertFalse(
            OttaiCloudClient.CloudFailure("http=200 biz=AppDevice_NotExist", "AppDevice_NotExist").isTokenInvalid,
        )
    }

    @Test
    fun webOnlySessionIsNotAUsableLogin() {
        // A web JWT without the mobile decrypt root is exactly what sign-up used to persist; the
        // wizard now gates on ok, so it must stay false until accountLogin supplied both parts.
        assertFalse(OttaiCloudClient.LoginResult("42", "web-jwt", "").ok)
        assertFalse(OttaiCloudClient.LoginResult("42", "", "secret").ok)
        assertTrue(OttaiCloudClient.LoginResult("42", "mobile-token", "secret").ok)
    }

    @Test
    fun syaiSignUpSignsInWithMobileFlowAfterSuccessfulRegistration() {
        val expected = OttaiCloudClient.LoginResult("42", "mobile-token", "sensor-root")
        for (signUpReply in listOf(
            """{"code":"OK","data":{"jwtToken":{"accessToken":"unusable-web-jwt"}}}""",
            """{"code":"200"}""",
            """{}""",
        )) {
            val steps = mutableListOf<String>()
            val result = OttaiCloudClient.completeSyaiSignUp(
                verifyMail = {
                    steps += "verify"
                    JSONObject("""{"code":"OK"}""")
                },
                signUp = {
                    steps += "signUp"
                    JSONObject(signUpReply)
                },
                mobileLogin = {
                    steps += "mobileLogin"
                    expected
                },
            )
            assertEquals(expected, result)
            assertEquals(listOf("verify", "signUp", "mobileLogin"), steps)
        }
    }

    @Test
    fun syaiSignUpStopsWhenVerifyMailFails() {
        for (verifyReply in listOf(null, JSONObject("""{"code":"User_CodeInvalid"}"""))) {
            var signUpCalls = 0
            var loginCalls = 0
            val result = OttaiCloudClient.completeSyaiSignUp(
                verifyMail = { verifyReply },
                signUp = { signUpCalls++; JSONObject("""{"code":"OK"}""") },
                mobileLogin = { loginCalls++; OttaiCloudClient.LoginResult("42", "mobile-token", "sensor-root") },
            )
            assertNull(result)
            assertEquals(0, signUpCalls)
            assertEquals(0, loginCalls)
        }
    }

    @Test
    fun syaiSignUpStopsWhenRegistrationFails() {
        for (signUpReply in listOf(null, JSONObject("""{"code":"USER_REGISTERED"}"""))) {
            var loginCalls = 0
            val result = OttaiCloudClient.completeSyaiSignUp(
                verifyMail = { JSONObject("""{"code":"OK"}""") },
                signUp = { signUpReply },
                mobileLogin = { loginCalls++; OttaiCloudClient.LoginResult("42", "mobile-token", "sensor-root") },
            )
            assertNull(result)
            assertEquals(0, loginCalls)
        }
    }

    @Test
    fun syaiSignUpRejectsIncompleteMobileLoginSession() {
        for (loginReply in listOf(null, OttaiCloudClient.LoginResult("42", "mobile-token", ""))) {
            val result = OttaiCloudClient.completeSyaiSignUp(
                verifyMail = { JSONObject("""{"code":"OK"}""") },
                signUp = { JSONObject("""{"code":"OK","data":{"jwtToken":{"accessToken":"web-jwt"}}}""") },
                mobileLogin = { loginReply },
            )
            assertNull(result)
        }
    }
}
