package tk.glucodata.drivers.ottai

import com.google.i18n.phonenumbers.PhoneNumberUtil
import com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberType.FIXED_LINE_OR_MOBILE
import com.google.i18n.phonenumbers.PhoneNumberUtil.ValidationResult
import com.google.i18n.phonenumbers.Phonenumber.PhoneNumber
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONObject.text(key: String) = (opt(key) as? String).orEmpty().trim()

internal object SyaiSharing {
    enum class Service(val type: Int, val title: String) { LINK(0, "Syai Link"), DOCTOR(1, "Syai Doctor") }
    enum class Scope(val wire: String) {
        glucoseData("glucoseData"), tir("tir"), graph("graph"), summary("summary"),
        logbook("logbook"), glucoseReport("glucoseReport")
    }

    class Call(val method: String, val path: String, val fields: JSONObject)
    class Contact(val label: String, val fields: JSONObject)
    class Doctor(val identity: String, val practice: Long?)
    class Entry(val labels: List<String>, val state: String, id: Long?) {
        val manageableId = id?.takeIf { it > 0 && state in setOf("CONFIRM", "NOT_CONFIRM") }
    }

    private val phones by lazy { PhoneNumberUtil.getInstance() }

    fun callingCode(digits: String): String? =
        (1..minOf(3, digits.length)).firstOrNull {
            digits.take(it).toIntOrNull() in phones.supportedCallingCodes && !digits.startsWith('0')
        }?.let { digits.take(it) }

    // Keep the exact typed digits, including significant zeros. Parsing a formatted
    // international string can silently remove a national trunk prefix.
    private fun number(digits: String): PhoneNumber? {
        val code = callingCode(digits) ?: return null
        val local = digits.drop(code.length)
        if (digits.length > 15 || local.isEmpty() || local.any { it !in '0'..'9' }) return null
        val zeros = local.takeWhile { it == '0' }.length.coerceAtMost(local.length - 1)
        return PhoneNumber().setCountryCode(code.toInt()).setNationalNumber(local.toLong()).apply {
            if (zeros > 0) setItalianLeadingZero(true).setNumberOfLeadingZeros(zeros)
        }
    }

    private fun lengthResult(digits: String) = number(digits)?.let {
        phones.isPossibleNumberForTypeWithReason(it, FIXED_LINE_OR_MOBILE)
    }

    fun tooLong(digits: String) = digits.length > 15 || lengthResult(digits) == ValidationResult.TOO_LONG

    fun region(digits: String): String? {
        val code = callingCode(digits) ?: return null
        // Shared calling codes need enough subscriber digits to distinguish their regions.
        return (phones.getRegionCodesForCountryCode(code.toInt()).singleOrNull()
            ?: number(digits)?.let(phones::getRegionCodeForNumber))?.takeIf { it.length == 2 }
    }

    fun contact(phone: Boolean, address: String): Contact? {
        val value = address.trim()
        if (!phone) {
            if (!value.matches(Regex("""[^\s@]+@[^\s@]+\.[^\s@]+"""))) return null
            return Contact(value, JSONObject().put("toMail", value))
        }
        if (value.any { it !in '0'..'9' } || lengthResult(value) != ValidationResult.IS_POSSIBLE) return null
        val code = callingCode(value) ?: return null
        val subscriber = value.drop(code.length).ifEmpty { return null }
        return Contact("+$code $subscriber", JSONObject().put("toPhonePrefix", "+$code").put("toPhone", subscriber))
    }

    fun doctor(data: JSONObject): Doctor {
        val identity = listOf("fullName", "email", "phonePrefix", "phone").map(data::text)
            .filter(String::isNotBlank).joinToString(" ")
        require(identity.isNotEmpty())
        val practice = if (data.isNull("practiceId")) null else data.get("practiceId").toString().toLong()
        return Doctor(identity, practice)
    }

    fun entries(rows: JSONArray) = List(rows.length()) { i ->
        val row = rows.getJSONObject(i)
        val labels = listOf(row.text("remark"), row.text("doctorName"), row.text("userName"), row.text("email"),
            (row.text("toPhonePrefix") + " " + row.text("toPhone")).trim(), row.text("account"))
            .filter { it.isNotEmpty() && it != "--" }.distinct()
        require(labels.isNotEmpty())
        Entry(labels, row.text("state"), row.opt("inviteId")?.toString()?.toLongOrNull())
    }

    fun permissions(data: JSONObject): Set<Scope> {
        val dto = data.getJSONObject("dataSharingDTO")
        return Scope.entries.filterTo(mutableSetOf()) { dto.get(it.wire) as Boolean }
    }

    private fun dto(scopes: Set<Scope>) = JSONObject().apply {
        require(scopes.isNotEmpty())
        Scope.entries.forEach { put(it.wire, it in scopes) }
    }

    fun list(service: Service) = Call("GET", "link/query/tagInvite/v2", JSONObject().put("inviteType", service.type))
    fun verify(contact: Contact) = Call("GET", "link/verifyBeforeInviteDoctor", contact.fields)
    fun invite(contact: Contact, remark: String, scopes: Set<Scope>, doctor: Doctor?) =
        Call("POST", "link/invite", JSONObject(contact.fields.toString()).apply {
            put("inviteType", if (doctor == null) Service.LINK.type else Service.DOCTOR.type)
            put("verifyingExistence", true)
            if (remark.isNotBlank()) put("toRemark", remark.trim())
            doctor?.practice?.let { put("practiceId", it) }
            put("dataSharingDTO", if (doctor == null) dto(scopes) else JSONObject())
        })

    private fun inviteId(id: Long) = JSONObject().put("inviteId", id.also { require(it > 0) })
    fun detail(id: Long) = Call("GET", "link/query/tagInviteInfo", inviteId(id))
    fun disconnect(id: Long) = Call("POST", "link/delete/linkConnect", inviteId(id))
    fun update(id: Long, scopes: Set<Scope>) = Call("PUT", "link/update/home/dataAuth",
        inviteId(id).put("dataSharingDTO", dto(scopes)))
}
