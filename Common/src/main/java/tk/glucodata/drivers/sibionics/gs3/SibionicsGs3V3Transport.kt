package tk.glucodata.drivers.sibionics.gs3

interface SibionicsGs3V3Transport {
    fun connect(address: String, onNotification: (ByteArray) -> Unit)
    fun write(bytes: ByteArray, onWritten: (Boolean) -> Unit)
    fun disconnect()

    // Transports are single-use: close() releases resources owned for the lifetime of
    // the driver and the instance must not be connected again afterwards.
    fun close() = Unit
}
