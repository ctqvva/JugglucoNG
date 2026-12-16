package tk.glucodata.drivers.ottai

import org.json.JSONObject

internal object SyaiHistory {
    const val PAGE_SIZE = 50

    data class Sensor(
        val id: Int,
        val mac: String,
        val serial: String,
        val start: Long?,
        val end: Long?,
        val model: String,
        val batches: String,
        val udi: String,
    ) {
        val duration get() = if (start != null && end != null && end >= start) end - start else null
        fun represents(device: Int, canonical: String): Boolean {
            if (id > 0 && device > 0) return id == device
            return listOf(mac, serial).any { OttaiConstants.matchesCanonicalOrKnownNativeAlias(it, canonical) }
        }
    }

    class Page(data: JSONObject) {
        private val pages = data.optInt("totalPage", -1)
        private val count = data.optInt("totalCount", -1)
        val items = data.getJSONArray("items").let { rows ->
            List(rows.length()) { i ->
                val row = rows.getJSONObject(i)
                Sensor(row.optInt("deviceId"), row.text("mac"), row.text("serialNo"),
                    row.syaiMillis("bindTime"), row.syaiMillis("unbindTime"), row.text("deviceType"),
                    listOf("nbatchNo", "ncBatchNo", "sdBatchNo").map(row::text)
                        .filter(String::isNotEmpty).distinct().joinToString(", "), row.text("udi"))
            }
        }

        fun more(page: Int, loaded: Int) = when {
            items.isEmpty() -> false
            pages >= 0 -> page < pages
            count >= 0 -> loaded < count
            else -> items.size == PAGE_SIZE
        }
    }

    fun coefficients(raw: String): List<String> = raw.split(',').map { value ->
        value.trim().takeIf { it.toDoubleOrNull()?.isFinite() == true } ?: "—"
    }.takeIf { values -> values.any { it != "—" } }.orEmpty()

    fun remote(data: JSONObject, mac: String, device: Int, secret: String): List<String> {
        val row = data.optJSONObject("cgmDeviceRespVO") ?: data
        val ids = listOf(data.text("mac"), row.text("mac")).filter(String::isNotBlank)
        require(ids.all { OttaiConstants.matchesCanonicalOrKnownNativeAlias(it, mac) })
        val returned = row.optInt("id")
        if (device > 0 && returned > 0) require(device == returned) else require(ids.isNotEmpty())
        val method = data.optJSONObject("cgmDeviceMethodVO") ?: row
        val encrypted = method.text("coefficient").ifEmpty { row.text("coefficient") }
        val stamp = method.optLong("coeffUpdateTime", row.optLong("coeffUpdateTime"))
        require(secret.isNotEmpty() && encrypted.isNotEmpty() && stamp > 0)
        return coefficients(OttaiCrypto.decryptCoefficient(encrypted, secret, stamp.toString(), mac).orEmpty())
    }
}
