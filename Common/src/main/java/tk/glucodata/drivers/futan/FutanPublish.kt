package tk.glucodata.drivers.futan

data class FutanRawRecord(
    val record: FutanProtocol.FutanRecord,
    val isHistory: Boolean,
)

interface FutanPublishSink {
    fun onRecord(record: FutanRawRecord)
}

class FutanNoopSink : FutanPublishSink {
    override fun onRecord(record: FutanRawRecord) = Unit
}
