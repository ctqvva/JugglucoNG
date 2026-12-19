package tk.glucodata.drivers.ottai

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SyaiHistoryTests {
    private val mac = "001122334455"

    @Test fun pageDeduplicatesBatchesAndNormalizesDates() {
        val page = SyaiHistory.Page(JSONObject("""{"items":[{"deviceId":10,"serialNo":"TEST",
            "bindTime":1700000000,"unbindTime":1700086400000,"nbatchNo":"A","ncBatchNo":"A","sdBatchNo":"B"}],
            "totalPage":2}"""))
        val sensor = page.items.single()
        assertEquals(86_400_000L, sensor.duration)
        assertEquals("A, B", sensor.batches)
        assertTrue(page.more(1, 1))
        assertFalse(page.more(2, 2))
    }

    @Test fun missingOrReversedEndDoesNotImplyDuration() {
        val page = SyaiHistory.Page(JSONObject("""{"totalCount":3,"items":[{"bindTime":1700000000,"unbindTime":0},
            {"bindTime":1700000000,"unbindTime":1699999999}]}"""))
        assertTrue(page.items.all { it.duration == null })
        assertNull(page.items.first().end)
        assertTrue(page.more(1, 2))
        assertFalse(page.more(2, 3))
        assertFalse(SyaiHistory.Page(JSONObject("""{"items":[]}""")).more(1, 0))
        assertTrue(runCatching { SyaiHistory.Page(JSONObject()) }.isFailure)
    }

    @Test fun serverIdTakesPriorityOverMacAndSerial() {
        val page = SyaiHistory.Page(JSONObject("""{"items":[{"deviceId":123},{"mac":"00:11:22:33:44:55"},
            {"serialNo":"$mac"},{"deviceId":456,"serialNo":"$mac"},{"mac":"112233445566"}]}"""))
        assertEquals(listOf(true, true, true, false, false), page.items.map { it.represents(123, mac) })
    }

    @Test fun coefficientPositionsPrecisionAndIdentityArePreserved() {
        val value = " 0.012300,,-2.1e-5,NaN,4 "
        val expected = listOf("0.012300", "—", "-2.1e-5", "—", "4")
        assertEquals(expected, SyaiHistory.coefficients(value))
        assertTrue(SyaiHistory.coefficients("NaN,Infinity").isEmpty())
        val secret = "0123456789abcdef"
        val stamp = "1700000000000"
        val cipher = OttaiCrypto.encryptCloudField(value, OttaiCrypto.deriveFieldKey(secret, stamp, mac))
        val data = JSONObject().put("cgmDeviceRespVO", JSONObject().put("mac", mac).put("id", 42))
            .put("cgmDeviceMethodVO", JSONObject().put("coefficient", cipher).put("coeffUpdateTime", stamp))
        assertEquals(expected, SyaiHistory.remote(data, mac, 42, secret))
        assertTrue(runCatching { SyaiHistory.remote(data, mac, 43, secret) }.isFailure)
        data.put("mac", "112233445566")
        assertTrue(runCatching { SyaiHistory.remote(data, mac, 42, secret) }.isFailure)
    }

    @Test fun signedAuthInfoUsesHeaderIdentity() {
        assertEquals("1311e62dbaa52de03ea8df84022021bd",
            OttaiCloudClient.syaiAuthInfoSign("Syai Tag", "Syai Tag:a:synthetic", mac, "1700000000000"))
    }
}
