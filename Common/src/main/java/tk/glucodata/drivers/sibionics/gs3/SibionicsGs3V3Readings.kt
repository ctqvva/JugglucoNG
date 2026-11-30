package tk.glucodata.drivers.sibionics.gs3

object SibionicsGs3V3Readings {

    data class Batch(
        val timestamps: LongArray,
        val valuesMgdl: FloatArray,
        val rawMgdl: FloatArray,
        val nextIndex: Int,
    )

    fun fromPage(
        page: SibionicsGs3V3Page.Page,
        activatedAtMs: Long,
        nowMs: Long,
        lastIndex: Int,
    ): Batch {
        val timestamps = LongArray(page.records.size)
        val valuesMgdl = FloatArray(page.records.size)
        val rawMgdl = FloatArray(page.records.size)
        var count = 0
        var nextIndex = lastIndex
        for (record in page.records) {
            if (record.index <= lastIndex) continue
            if (!SibionicsGs3V3Forwarding.shouldForward(record, activatedAtMs, nowMs)) continue
            val mgdl = record.mgdl?.toFloat() ?: continue
            timestamps[count] = activatedAtMs + record.index.toLong() * 60_000L
            valuesMgdl[count] = mgdl
            rawMgdl[count] = mgdl
            count++
            if (record.index > nextIndex) nextIndex = record.index
        }
        return Batch(
            timestamps.copyOf(count),
            valuesMgdl.copyOf(count),
            rawMgdl.copyOf(count),
            nextIndex,
        )
    }
}
