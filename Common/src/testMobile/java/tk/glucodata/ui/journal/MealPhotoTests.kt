package tk.glucodata.ui.journal

import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class MealPhotoTests {
    private val item = """{"name":"Rice","grams":150,"low":32,"high":50}"""
    private val answer = """{"items":[$item]}"""

    @Test fun readOnlyProposalDoesNotChooseATotal() {
        assertEquals(listOf(EstimatedFood("Rice", 150, 32, 50)), parseMealEstimate(answer))
        assertEquals(parseMealEstimate(answer), parseMealEstimate("```json\n$answer\n```"))
        for (invalid in listOf("", " ", "32–50", "1e2", "NaN", "0", "-1", "3,2.1", "1.25")) {
            assertNull(confirmedCarbs(invalid))
        }
        assertEquals("47.5", confirmedCarbs("47,5"))
        assertEquals("29", confirmedCarbs("29"))
    }

    @Test fun rejectPartialOrInconsistentFoodLists() {
        for (invalid in listOf(
            """{"items":[]}""", """{"items":[$item,{}]}""", answer.dropLast(1),
            answer.replace("32", "-1"), answer.replace("32", "51"),
            answer.replace("150", "20"), answer.replace("50}", "null}"),
            answer.replace("Rice", "Rice\\nExtra"), answer.replace("32", "\"32\""),
            answer + "extra", """{"items":[${List(13) { item }.joinToString()}]}"""
        )) assertThrows(Exception::class.java) { parseMealEstimate(invalid) }
    }

    @Test fun requireCompletedResponseWithOneAssistantOutput() {
        val delta = """data: {"type":"response.output_text.delta","delta":"incomplete"}"""
        val message = """{"type":"message","role":"assistant","content":[{"type":"output_text","text":"meal"}]}"""
        val result = """data: {"type":"response.completed","response":{"status":"completed","output":[$message]}}"""
        assertEquals("meal", completedMealText("$delta\n\n$result\n\ndata: [DONE]"))
        for (invalid in listOf(delta, result.replace("output_text", "refusal"), result.replace(":\"completed\"", ":\"incomplete\""), "$result\n$result")) {
            assertThrows(Exception::class.java) { completedMealText(invalid) }
        }
    }

    @Test fun callbackBindsStatePathAndIssuedClient() {
        fun request(params: String) = "GET /auth/callback?$params HTTP/1.1"
        val good = "state=s&code=a%2Bb&client_id=client"
        assertEquals("client" to "a+b", chatGptCallback(request(good), "s", null))
        assertEquals("client" to "a", chatGptCallback(request("state=s&code=a"), "s", "client"))
        for (bad in listOf(
            "state=s&code=a", "$good&error=access_denied", "$good&state=s", "$good&iss=other",
            good.replace("state=s", "state=x"), good.replace("=client", "=dynamic_agent_client")
        )) assertThrows(Exception::class.java) { chatGptCallback(request(bad), "s", null) }
        assertThrows(Exception::class.java) { chatGptCallback(request(good), "s", "other") }
        assertThrows(Exception::class.java) { chatGptCallback(request(good).replace("/auth/", "/other/"), "s", null) }
    }

    @Test fun sessionCapsLocalRetentionForLongGrantsAndNeverExtendsShortOnes() {
        assertEquals(1000L + 604770000L, chatGptSessionUntil(864000, 1000))
        assertEquals(1000L + 30000L, chatGptSessionUntil(60, 1000))
        assertEquals(1500L, chatGptSessionUntil(1, 1000))
        assertThrows(IllegalArgumentException::class.java) { chatGptSessionUntil(0, 1000) }
        assertThrows(IllegalArgumentException::class.java) { chatGptSessionUntil(-1, 1000) }
    }

    @Test fun signedIdentityRequiresCorrectAudienceNonceIssuerAndExpiry() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val key = pair.public as RSAPublicKey
        fun enc(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val n = enc(key.modulus.toByteArray())
        val e = enc(key.publicExponent.toByteArray())
        val keys = JSONObject("""{"keys":[{"kid":"one","kty":"RSA","n":"$n","e":"$e"}]}""")
        fun token(issuer: String = "https://auth.openai.com", audience: String = "\"client\"", azp: String? = null): String {
            val head = """{"alg":"RS256","kid":"one"}"""
            val claims = JSONObject("""{"iss":"$issuer","aud":$audience,"nonce":"nonce","sub":"user","iat":80,"exp":100}""")
                .apply { if (azp != null) put("azp", azp) }.toString()
            val body = enc(head.toByteArray()) + "." + enc(claims.toByteArray())
            val sig = Signature.getInstance("SHA256withRSA").apply { initSign(pair.private); update(body.toByteArray()) }
            return body + "." + enc(sig.sign())
        }
        val jwt = token()
        assertEquals("user", verifyChatGptIdentity(jwt, keys, "client", "nonce", 99))
        val single = """["client"]"""
        val multiple = """["other","client"]"""
        assertEquals("user", verifyChatGptIdentity(token(audience = single), keys, "client", "nonce", 99))
        assertEquals("user", verifyChatGptIdentity(token(audience = multiple, azp = "client"), keys, "client", "nonce", 99))
        for (invalid in listOf(
            token(audience = multiple), token(audience = multiple, azp = "other"),
            token(audience = single, azp = "other"), token(audience = """["other"]""", azp = "client"),
            token(audience = """["client",1]""", azp = "client"), token(azp = "other")
        )) assertThrows(Exception::class.java) { verifyChatGptIdentity(invalid, keys, "client", "nonce", 99) }
        assertThrows(Exception::class.java) { verifyChatGptIdentity(jwt, keys, "other", "nonce", 99) }
        assertThrows(Exception::class.java) { verifyChatGptIdentity(jwt, keys, "client", "bad", 99) }
        assertThrows(Exception::class.java) { verifyChatGptIdentity(jwt, keys, "client", "nonce", 100) }
        assertThrows(Exception::class.java) { verifyChatGptIdentity(token("other"), keys, "client", "nonce", 99) }
        assertThrows(Exception::class.java) { verifyChatGptIdentity(jwt.dropLast(6), keys, "client", "nonce", 99) }
    }
}
