package tk.glucodata.drivers.sibionics.gs3

interface SibionicsGs3V3Transport {
    fun connect(address: String, onNotification: (ByteArray) -> Unit)
    fun write(bytes: ByteArray, onWritten: (Boolean) -> Unit)
    fun disconnect()
}
