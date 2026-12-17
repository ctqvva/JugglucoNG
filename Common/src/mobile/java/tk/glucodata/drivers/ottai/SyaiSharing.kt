package tk.glucodata.drivers.ottai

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

    // Distinct calling codes from the existing libphonenumber region list. Syai needs
    // separate fields even though the user enters one international number.
    private val callingCodes = """
        1 7 20 27 30 31 32 33 34 36 39 40 41 43 44 45 46 47 48 49 51 52
        53 54 55 56 57 58 60 61 62 63 64 65 66 81 82 84 86 90 91 92 93 94
        95 98 211 212 213 216 218 220 221 222 223 224 225 226 227 228 229 230 231 232 233 234
        235 236 237 238 239 240 241 242 243 244 245 246 247 248 249 250 251 252 253 254 255 256
        257 258 260 261 262 263 264 265 266 267 268 269 290 291 297 298 299 350 351 352 353 354
        355 356 357 358 359 370 371 372 373 374 375 376 377 378 380 381 382 383 385 386 387 389
        420 421 423 500 501 502 503 504 505 506 507 508 509 590 591 592 593 594 595 596 597 598
        599 670 672 673 674 675 676 677 678 679 680 681 682 683 685 686 687 688 689 690 691 692
        850 852 853 855 856 880 886 960 961 962 963 964 965 966 967 968 970 971 972 973 974 975
        976 977 992 993 994 995 996 998
    """.trimIndent().split(' ', '\n').toSet()

    fun callingCode(digits: String): String? =
        (1..minOf(3, digits.length)).firstOrNull { digits.take(it) in callingCodes }?.let { digits.take(it) }

    fun contact(phone: Boolean, address: String): Contact? {
        val value = address.trim()
        if (!phone) {
            if (!value.matches(Regex("""[^\s@]+@[^\s@]+\.[^\s@]+"""))) return null
            return Contact(value, JSONObject().put("toMail", value))
        }
        if (value.any { it !in '0'..'9' }) return null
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
