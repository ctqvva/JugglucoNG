package tk.glucodata.drivers.dreisam

internal object DreisamConstants {
    const val SERVICE_NOTIFY = "0000ffe0-0000-1000-8000-00805f9b34fb"
    const val CHAR_NOTIFY = "0000ffe4-0000-1000-8000-00805f9b34fb"
    const val SERVICE_WRITE = "0000ffe5-0000-1000-8000-00805f9b34fb"
    const val CHAR_WRITE = "0000ffe9-0000-1000-8000-00805f9b34fb"
    const val SERVICE_DEVICE_INFO = "0000180a-0000-1000-8000-00805f9b34fb"
    const val CHAR_SERIAL = "00002a25-0000-1000-8000-00805f9b34fb"

    const val CMD_SET_TIME: Byte = 0x01
    const val CMD_RESET: Byte = 0x05
    const val CMD_HEARTBEAT_ENABLE: Byte = 0x0a
    const val CMD_READ_TIME: Byte = 0x81.toByte()
    const val CMD_REALTIME: Byte = 0x82.toByte()
    const val CMD_HISTORY: Byte = 0x83.toByte()
    const val CMD_HEARTBEAT: Byte = 0x8a.toByte()
    const val CMD_ALGORITHM: Byte = 0x90.toByte()

    const val DEFAULT_PROTOCOL_VERSION = 1
    const val HISTORY_PAGE_SIZE = 70
    const val READING_INTERVAL_MS = 180_000L
    const val MMOL_TO_MGDL = 18.0182f
    const val MIN_GLUCOSE = 2.0f
    const val MAX_GLUCOSE = 30.0f

    const val SENSOR_PREFIX = "DR"
    const val SENSOR_ID_LENGTH = 10
}
