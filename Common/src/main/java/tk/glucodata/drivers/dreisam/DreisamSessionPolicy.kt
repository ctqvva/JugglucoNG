package tk.glucodata.drivers.dreisam

object DreisamSessionPolicy {
    const val FIRST_INDEX = 1
    const val PAGE_SIZE = DreisamConstants.HISTORY_PAGE_SIZE

    fun normalizeIndex(index: Int): Int = if (index <= 0) FIRST_INDEX else index

    fun nextRequest(startIndex: Int, receivedCount: Int, totalIndex: Int): Int? {
        val start = normalizeIndex(startIndex)
        if (receivedCount <= 0 || start > totalIndex || totalIndex <= 0) return null
        if (receivedCount < PAGE_SIZE) return null
        val next = start + receivedCount
        return next.takeIf { it <= totalIndex }
    }

    fun historyPayload(startIndex: Int, count: Int = PAGE_SIZE): ByteArray {
        val payload = ByteArray(3)
        val start = normalizeIndex(startIndex)
        payload[0] = (start and 0xff).toByte()
        payload[1] = ((start shr 8) and 0xff).toByte()
        payload[2] = count.coerceIn(1, 255).toByte()
        return payload
    }
}
