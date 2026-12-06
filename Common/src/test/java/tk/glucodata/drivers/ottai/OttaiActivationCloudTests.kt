package tk.glucodata.drivers.ottai

import android.content.Context
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OttaiRemovalTestApplication::class)
class OttaiActivationCloudTests {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val sensor = "70D07EDCB416"
    private val startMs = 1_794_840_000_987L
    private val account = OttaiCloudClient.LoginResult("cloud-owner", "cloud-token", "sensor-root")

    @Test
    fun globalFinalBindUsesLegacyMilliseconds() {
        val api = OttaiConstants.API_BASE_GLOBAL
        OttaiRegistry.saveCloudSession(context, api, OttaiRegistry.SessionProfile.WATCH, account)
        assertNull(OttaiCloudClient.activationBindOwner(context, sensor))
        OttaiRegistry.saveCloudSession(context, api, OttaiRegistry.SessionProfile.GLOBAL_PHONE, account)
        val pending = queue(OttaiCloudClient.ActivationBindContract.GLOBAL)

        val payload = finalBindPayload(api, OttaiConstants.EP_BIND, pending)
        assertEquals(startMs, payload.getLong("activeTime"))
        assertEquals(account.userId, payload.getString("userId"))
        assertFalse(payload.has("newBindType"))
    }

    @Test
    fun chinaFinalBindUsesV3SecondsOnlyForValidatedSensors() {
        val api = OttaiConstants.API_BASE
        OttaiRegistry.saveCloudSession(context, api, OttaiRegistry.SessionProfile.CN_PHONE, account)
        assertNull(OttaiCloudClient.activationBindOwner(context, sensor))
        OttaiRegistry.saveLastValidatedDeviceVersion(context, sensor, "V3.1")
        val pending = queue(OttaiCloudClient.ActivationBindContract.CN_V3)

        val payload = finalBindPayload(api, OttaiConstants.EP_BIND_V3, pending)
        assertEquals(startMs / 1_000L, payload.getLong("activeTime"))
        assertEquals(account.userId, payload.getString("userId"))
        assertEquals(2, payload.getInt("newBindType"))
    }

    @Test
    fun unavailableBindingRetriesButAnUnboundOrDifferentSensorFinishesWithoutWriting() {
        OttaiRegistry.saveCloudSession(context, OttaiConstants.API_BASE_GLOBAL, OttaiRegistry.SessionProfile.GLOBAL_PHONE, account)
        val pending = queue(OttaiCloudClient.ActivationBindContract.GLOBAL)
        val unavailable = OttaiCloudClient.CloudRequestResult(null, OttaiCloudClient.CloudFailure("offline"))
        assertFalse(finishWithBinding(pending, unavailable))
        assertFalse(finishWithBinding(pending, ok(JSONObject("""{"data":{"unexpected":true}}"""))))
        assertEquals(pending, OttaiRegistry.pendingActivationBind(context, sensor))

        assertTrue(finishWithBinding(pending, ok(JSONObject("""{"data":null}"""))))
        assertNull(OttaiRegistry.pendingActivationBind(context, sensor))

        queue(OttaiCloudClient.ActivationBindContract.GLOBAL)
        assertTrue(finishWithBinding(pending, ok(JSONObject("""{"data":{"mac":"AABBCCDDEEFF"}}"""))))
        assertNull(OttaiRegistry.pendingActivationBind(context, sensor))
    }

    @Test
    fun syaiPendingBindRetainsTheAccountAndStartWrittenBeforeUpgrade() {
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit()
            .putString("ottai_pending_syai_activation_$sensor", "$startMs:${account.userId}").apply()
        val owner = OttaiRegistry.ActivationBindOwner(OttaiCloudClient.ActivationBindContract.SYAI, account.userId)
        val pending = OttaiRegistry.PendingActivationBind(startMs, owner)
        assertEquals(pending, OttaiRegistry.pendingActivationBind(context, sensor))
        OttaiRegistry.clearPendingActivationBind(context, sensor, pending)
        assertNull(OttaiRegistry.pendingActivationBind(context, sensor))
    }

    @Test
    fun delayedBindingLookupCannotFinalizeAnActivationThatWasCleared() {
        val api = OttaiConstants.API_BASE_GLOBAL
        OttaiRegistry.saveCloudSession(context, api, OttaiRegistry.SessionProfile.GLOBAL_PHONE, account)
        val pending = queue(OttaiCloudClient.ActivationBindContract.GLOBAL)
        assertTrue(OttaiCloudClient.finishPendingActivation(context, sensor, "V3.1", pending) { method, _, _, _ ->
            assertEquals("GET", method)
            OttaiRegistry.clearPendingActivationBind(context, sensor, pending)
            ok(JSONObject().put("data", JSONObject().put("mac", sensor)))
        })
        assertNull(OttaiRegistry.pendingActivationBind(context, sensor))
    }

    private fun queue(contract: OttaiCloudClient.ActivationBindContract): OttaiRegistry.PendingActivationBind {
        val owner = requireNotNull(OttaiCloudClient.activationBindOwner(context, sensor))
        assertEquals(contract, owner.contract)
        return OttaiRegistry.PendingActivationBind(startMs, owner).also {
            OttaiRegistry.savePendingActivationBind(context, sensor, it)
        }
    }

    private fun finalBindPayload(api: String, path: String, pending: OttaiRegistry.PendingActivationBind): JSONObject {
        val requests = mutableListOf<String>()
        var payload: JSONObject? = null
        assertTrue(OttaiCloudClient.finishPendingActivation(context, sensor, "V3.1", pending) { method, url, body, headers ->
            requests += "$method $url"
            assertEquals(account.accessToken, headers["Authorization"])
            if (method == "GET") {
                assertNull(body)
                ok(JSONObject("""{"data":{"cgmDeviceRespVO":{"mac":"70:d0:7e:dc:b4:16"}}}"""))
            } else {
                payload = body
                ok(JSONObject())
            }
        })
        assertEquals(listOf("GET $api${OttaiConstants.EP_GET_BIND_DEVICE}", "POST $api$path"), requests)
        assertNull(OttaiRegistry.pendingActivationBind(context, sensor))
        return requireNotNull(payload).also {
            assertEquals(sensor, it.getString("mac"))
            assertEquals("V3.1", it.getString("deviceVersion"))
        }
    }

    private fun finishWithBinding(pending: OttaiRegistry.PendingActivationBind, response: OttaiCloudClient.CloudRequestResult): Boolean =
        OttaiCloudClient.finishPendingActivation(context, sensor, "V3.1", pending) { method, url, _, _ ->
            assertEquals("GET", method)
            assertEquals(OttaiConstants.API_BASE_GLOBAL + OttaiConstants.EP_GET_BIND_DEVICE, url)
            response
        }

    private fun ok(body: JSONObject) = OttaiCloudClient.CloudRequestResult(body, null)
}
