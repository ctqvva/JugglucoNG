// JugglucoNG — AiDex CGM3 (G9) driver
// Cgm3CommandBuilder.kt — Encrypted F002 command construction with CRC-16/CCITT-FALSE.
//
// Wire opcodes from Cgm3Opcodes (recovered from libblecomm-lib.so v1.16.1).

package tk.glucodata.drivers.aidex.cgm3

import tk.glucodata.drivers.aidex.native.crypto.Crc16CcittFalse

class Cgm3CommandBuilder(private val keyExchange: Cgm3KeyExchange) {

    /** Build an encrypted F002 command: `[opcode, ...params, CRC16_lo, CRC16_hi]`. */
    fun buildEncrypted(opcode: Int, vararg params: Int): ByteArray? {
        val plaintext = Crc16CcittFalse.makeCommand(opcode, *params)
        return keyExchange.encrypt(plaintext)
    }

    fun getStartTime(): ByteArray? = buildEncrypted(Cgm3Opcodes.GET_START_TIME)

    fun getSensorSn(): ByteArray? = buildEncrypted(Cgm3Opcodes.GET_SENSOR_SN)

    fun getFactoryCalib(): ByteArray? = buildEncrypted(Cgm3Opcodes.GET_FACTORY_CALIB)

    fun getSensorNum(): ByteArray? = buildEncrypted(Cgm3Opcodes.GET_SENSOR_NUM)

    fun getStatus(): ByteArray? = buildEncrypted(Cgm3Opcodes.GET_STATUS)

    fun getSensorCheck(index: Int = 0x01): ByteArray? =
        buildEncrypted(Cgm3Opcodes.GET_SENSOR_CHECK, index and 0xFF)

    fun getHistoryRange(): ByteArray? = buildEncrypted(Cgm3Opcodes.GET_HISTORY_RANGE)

    fun getHistories(offset: Int): ByteArray? = buildEncrypted(
        Cgm3Opcodes.GET_HISTORIES,
        offset and 0xFF,
        (offset shr 8) and 0xFF,
    )

    fun getRawHistories(offset: Int): ByteArray? = buildEncrypted(
        Cgm3Opcodes.GET_RAW_HISTORIES,
        offset and 0xFF,
        (offset shr 8) and 0xFF,
    )

    fun getCalibrationRange(): ByteArray? = buildEncrypted(Cgm3Opcodes.GET_CALIBRATION_RANGE)

    fun getCalibration(index: Int): ByteArray? = buildEncrypted(
        Cgm3Opcodes.GET_CALIBRATION,
        index and 0xFF,
        (index shr 8) and 0xFF,
    )

    fun setResumeSensor(): ByteArray? = buildEncrypted(Cgm3Opcodes.SET_RESUME_SENSOR)

    fun setCalibration(offsetMinutes: Int, glucoseMgDl: Int): ByteArray? = buildEncrypted(
        Cgm3Opcodes.SET_CALIBRATION,
        offsetMinutes and 0xFF,
        (offsetMinutes shr 8) and 0xFF,
        glucoseMgDl and 0xFF,
        (glucoseMgDl shr 8) and 0xFF,
    )

    fun keepConnection(enable: Boolean = true): ByteArray? =
        buildEncrypted(Cgm3Opcodes.KEEP_CONNECTION, if (enable) 0x01 else 0x00)

    fun setNotification(periodMinutes: Int = 1, onlyStatus: Boolean = false): ByteArray? =
        buildEncrypted(
            Cgm3Opcodes.SET_NOTIFICATION,
            periodMinutes and 0xFF,
            if (onlyStatus) 0x01 else 0x00,
        )

    fun enableBroadcastData(enable: Boolean = true): ByteArray? =
        buildEncrypted(Cgm3Opcodes.ENABLE_BROADCAST_DATA, if (enable) 0x01 else 0x00)

    /** Present in vendor stack; effectiveness on G9 hardware is unverified. */
    fun deleteBond(): ByteArray? = buildEncrypted(Cgm3Opcodes.DELETE_BOND)
}
