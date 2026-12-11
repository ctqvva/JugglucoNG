package tk.glucodata

/** UI-only receipts; these must never count as local sensor ownership proof. */
internal class WearLiveReadingReceipts(private val key: (String) -> String) {
    private data class Receipt(val sampleMs: Long, val arrivalMs: Long)
    private val latest = LinkedHashMap<String, Receipt>()

    @Synchronized
    fun note(serial: String, sampleMs: Long, arrivalMs: Long) {
        if (sampleMs <= 0L || arrivalMs <= 0L) return
        val id = key(serial)
        // Overlapping pushes and reconnect retries must not make an old sample
        // look newly arrived after the phone resumes.
        if (latest[id]?.sampleMs?.let { sampleMs <= it } == true) return
        latest.remove(id)
        latest[id] = Receipt(sampleMs, arrivalMs)
        if (latest.size > 32) latest.remove(latest.keys.first())
    }

    @Synchronized
    fun arrivalFor(serial: String?, sampleMs: Long): Long? {
        val id = serial?.takeIf { it.isNotBlank() } ?: return null
        return latest[key(id)]?.takeIf {
            it.sampleMs / 1000L == sampleMs / 1000L ||
                (sampleMs % 60_000L == 0L && it.sampleMs / 60_000L == sampleMs / 60_000L)
        }?.arrivalMs
    }
}
