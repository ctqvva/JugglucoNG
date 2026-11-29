package tk.glucodata.drivers.sibionics.gs3

// Command payload layouts; SibionicsKit Protocol/SibionicsCommand.swift:42-98.
object SibionicsGs3V3Commands {

    // 00 | mac(6) | registrationKey(16) | accountId(12); SibionicsKit Protocol/SibionicsCommand.swift:42-98.
    fun auth(mac: ByteArray, registrationKey: ByteArray, accountId: ByteArray): ByteArray {
        require(mac.size == 6) { "MAC must be 6 bytes" }
        require(registrationKey.size == 16) { "Registration key must be 16 bytes" }
        require(accountId.size == 12) { "Account id must be 12 bytes" }
        val payload = ByteArray(1 + 6 + 16 + 12)
        mac.copyInto(payload, 1)
        registrationKey.copyInto(payload, 7)
        accountId.copyInto(payload, 23)
        return SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_AUTH, payload)
    }

    // u32le(unixSeconds) | accountId(12); SibionicsKit Protocol/SibionicsCommand.swift:42-98.
    fun activate(unixSeconds: Long, accountId: ByteArray): ByteArray {
        require(accountId.size == 12) { "Account id must be 12 bytes" }
        val payload = ByteArray(4 + 12)
        for (i in 0 until 4) payload[i] = (unixSeconds shr (8 * i)).toByte()
        accountId.copyInto(payload, 4)
        return SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_ACTIVATE, payload)
    }

    // [03][F0][sub][0x0D - sub][00]; the checksum byte is (0x0D - sub), the trailing zero is
    // tolerated padding; SibionicsKit Protocol/SibionicsCommand.swift:42-98.
    fun info(sub: Int): ByteArray {
        val frame = SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_INFO, byteArrayOf(sub.toByte()))
        return frame + 0
    }

    // u16le(first) | 0 | 0; last = 0 is mandatory on V3; SibionicsKit Protocol/SibionicsCommand.swift:42-98.
    fun history(firstIndex: Int): ByteArray {
        val payload = byteArrayOf(firstIndex.toByte(), (firstIndex shr 8).toByte(), 0, 0)
        return SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_HISTORY, payload)
    }
}
