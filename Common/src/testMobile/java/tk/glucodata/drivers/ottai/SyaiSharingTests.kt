package tk.glucodata.drivers.ottai

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import tk.glucodata.drivers.ottai.SyaiSharing.Scope

class SyaiSharingTests {
    @Test fun doctorIsVerifiedBeforeUsingPractice() {
        val contact = SyaiSharing.contact(false, "a@example.org")!!
        assertEquals("a@example.org", SyaiSharing.verify(contact).fields.getString("toMail"))
        val doctor = SyaiSharing.doctor(JSONObject("""{"fullName":"Test","practiceId":42}"""))
        val body = SyaiSharing.invite(contact, "", emptySet(), doctor).fields
        assertEquals(42, body.getInt("practiceId"))
        assertEquals(1, body.getInt("inviteType"))
        assertFalse(body.has("toRemark"))
        assertEquals(0, body.getJSONObject("dataSharingDTO").length())
        assertTrue(runCatching { SyaiSharing.doctor(JSONObject()) }.isFailure)
        assertNull(SyaiSharing.contact(false, "a@"))
    }

    @Test fun internationalNumbersSplitOnlyAtTheCallingCode() {
        for ((code, local) in mapOf("1" to "2025550100", "7" to "7011234567", "44" to "2071234567", "86" to "13112345678", "421" to "000012345")) {
            val contact = SyaiSharing.contact(true, code + local)!!
            assertEquals("+$code $local", contact.label)
            assertEquals("+$code", contact.fields.getString("toPhonePrefix"))
            assertEquals(local, contact.fields.getString("toPhone"))
        }
        for (invalid in listOf("", "4", "44", "999123", "44+123", "44x123")) {
            assertNull(SyaiSharing.contact(true, invalid))
        }
    }

    @Test fun countryAndLengthFollowTheInternationalNumber() {
        assertNull(SyaiSharing.region("1"))
        assertNull(SyaiSharing.region("7"))
        assertEquals("KZ", SyaiSharing.region("77011234567"))
        assertEquals("RU", SyaiSharing.region("79161234567"))
        assertEquals("US", SyaiSharing.region("12025550100"))
        assertEquals("CA", SyaiSharing.region("14165550100"))
        assertEquals("SK", SyaiSharing.region("421"))
        assertNull(SyaiSharing.contact(true, "1202555010"))
        for (full in listOf("12025550100", "77011234567", "421912345678", "33123456789")) {
            assertFalse(full, SyaiSharing.tooLong(full))
            assertTrue(full, SyaiSharing.tooLong(full + "0"))
            assertNull(SyaiSharing.contact(true, full + "0"))
        }
    }

    @Test fun linkPermissionsAreExplicitAndComplete() {
        assertNull(SyaiSharing.contact(true, "421"))
        val contact = SyaiSharing.contact(true, "421000000000")!!
        val body = SyaiSharing.invite(contact, "Test", setOf(Scope.graph), null).fields
        assertEquals("+421", body.getString("toPhonePrefix"))
        assertFalse(body.has("toMail"))
        assertEquals(0, body.getInt("inviteType"))
        assertTrue(body.getBoolean("verifyingExistence"))
        assertEquals(6, body.getJSONObject("dataSharingDTO").length())
        assertFalse(body.getJSONObject("dataSharingDTO").getBoolean("glucoseData"))
        assertEquals(setOf(Scope.graph), SyaiSharing.permissions(body))
        val update = SyaiSharing.update(7, setOf(Scope.tir, Scope.summary))
        assertEquals("PUT", update.method)
        assertEquals("link/update/home/dataAuth", update.path)
        assertEquals(setOf(Scope.tir, Scope.summary), SyaiSharing.permissions(update.fields))
        assertTrue(runCatching { SyaiSharing.permissions(JSONObject("""{"dataSharingDTO":{"tir":true}}""")) }.isFailure)
    }

    @Test fun onlyPendingOrConfirmedCanBeManaged() {
        SyaiSharing.Service.entries.forEach {
            assertEquals(it.type, SyaiSharing.list(it).fields.getInt("inviteType"))
        }
        val rows = JSONArray()
        for (state in listOf("CONFIRM", "NOT_CONFIRM", "REJECT", "EXPIRED", "UNKNOWN")) {
            rows.put(JSONObject().put("userName", "Test").put("inviteId", 7).put("state", state))
        }
        assertEquals(listOf(7L, 7L, null, null, null), SyaiSharing.entries(rows).map { it.manageableId })
        assertEquals("link/delete/linkConnect", SyaiSharing.disconnect(7).path)
        assertEquals(7, SyaiSharing.detail(7).fields.getInt("inviteId"))
        assertTrue(runCatching { SyaiSharing.entries(JSONArray("[{}]")) }.isFailure)
    }
}
