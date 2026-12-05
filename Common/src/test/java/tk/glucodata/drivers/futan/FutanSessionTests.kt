package tk.glucodata.drivers.futan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class FutanSessionTests {

    private val keyHex = "0102030405060708"

    private fun session(lastIndex: Int = 0, key: String = keyHex) =
        FutanSession("<SN>", key, "<BLE MAC>", 1_700_000_000_000L, lastIndex)

    private fun settings(sub: Int, vararg params: Int): FutanProtocol.Packet.Settings =
        FutanProtocol.Packet.Settings(sub, params.map { it.toByte() }.toByteArray())

    private fun writes(actions: List<FutanSession.Action>): List<FutanSession.Action.Write> =
        actions.filterIsInstance<FutanSession.Action.Write>()

    private fun subWrite(actions: List<FutanSession.Action>, sub: Int): Boolean =
        writes(actions).any { it.target == FutanSession.Target.SETTINGS && it.bytes[3] == sub.toByte() }

    private fun encryptedRecord(order: Int): ByteArray {
        val record = ByteArray(52)
        record[0] = (order and 0xFF).toByte()
        record[1] = ((order ushr 8) and 0xFF).toByte()
        record[4] = 88
        record[48] = 0x00
        record[49] = 0xF1.toByte()
        record[50] = 0x53.toByte()
        record[51] = 0x65.toByte()
        val key = FutanProtocol.deriveAesKey(ByteArray(8) { (it + 1).toByte() })
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(FutanProtocol.IV))
        return cipher.doFinal(record)
    }

    @Test
    fun invalidAuthKeyNeverWrites() {
        val s = session(key = "")
        assertEquals(listOf(FutanSession.Action.Status("invalid auth key")), s.onConnected())
        assertTrue(s.onPacket(FutanProtocol.Packet.Realtime(encryptedRecord(1))).isEmpty())
    }

    @Test
    fun dataPacketsRequireAuthorization() {
        val s = session()
        assertTrue(s.onPacket(FutanProtocol.Packet.Realtime(encryptedRecord(1))).isEmpty())
        assertTrue(
            s.onPacket(FutanProtocol.Packet.History(listOf(encryptedRecord(1)), last = true))
                .filterIsInstance<FutanSession.Action.Record>().isEmpty(),
        )
        s.onPacket(FutanProtocol.Packet.AuthFailed(1))
        assertTrue(s.onPacket(FutanProtocol.Packet.Realtime(encryptedRecord(1))).isEmpty())
    }

    @Test
    fun shortSettingsFramesDoNotAdvanceHandshake() {
        val s = session()
        s.onPacket(FutanProtocol.Packet.AuthOk)
        assertTrue(writes(s.onPacket(settings(FutanProtocol.SUB_MAX_INDEX))).isEmpty())
        assertTrue(writes(s.onPacket(settings(FutanProtocol.SUB_BATTERY))).isEmpty())
        assertTrue(writes(s.onPacket(settings(FutanProtocol.SUB_READY_TIME, 10))).isEmpty())
    }

    @Test
    fun realtimeDoesNotAdvanceTheHistoryCursor() {
        val s = session(lastIndex = 10)
        s.onPacket(FutanProtocol.Packet.AuthOk)
        s.onPacket(FutanProtocol.Packet.Realtime(encryptedRecord(500)))
        val request = s.onPacket(settings(FutanProtocol.SUB_LATEST_INDEX, 600, 0))
            .filterIsInstance<FutanSession.Action.RequestHistory>()
            .single()
        assertEquals(11, request.start)
    }

    @Test
    fun authFrameIsFirstAction() {
        val actions = session().onConnected()
        assertEquals(1, actions.size)
        val write = actions.first() as FutanSession.Action.Write
        assertEquals(FutanSession.Target.AUTH, write.target)
        assertEquals(0x2A.toByte(), write.bytes[2])
    }

    @Test
    fun handshakeFollowsVendorSubcodeOrder() {
        val s = session()
        assertTrue(subWrite(s.onPacket(FutanProtocol.Packet.AuthOk), FutanProtocol.SUB_SN))
        assertTrue(s.isAuthorized)
        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_SN, 0, 0, 0, 0, 0, 0, 0, 0)), FutanProtocol.SUB_MAX_INDEX))
        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_MAX_INDEX, 50, 0)), FutanProtocol.SUB_BATTERY))
        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_BATTERY, 88)), FutanProtocol.SUB_STATE))
        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_STATE, 1)), FutanProtocol.SUB_ACTIVATION_TIME))
        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_ACTIVATION_TIME, 0, 0, 0, 0)), FutanProtocol.SUB_READY_TIME))
        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_READY_TIME, 10, 0)), FutanProtocol.SUB_LATEST_INDEX))
    }

    @Test
    fun authFailureStopsHandshake() {
        val s = session()
        val actions = s.onPacket(FutanProtocol.Packet.AuthFailed(1))
        assertFalse(s.isAuthorized)
        assertTrue(writes(actions).isEmpty())
        assertTrue(actions.any { it is FutanSession.Action.Status })
    }

    @Test
    fun settingsBatteryAndActivationAreParsed() {
        val s = session()
        s.onPacket(FutanProtocol.Packet.AuthOk)
        val battery = s.onPacket(settings(FutanProtocol.SUB_BATTERY, 73))
        assertTrue(battery.any { it is FutanSession.Action.Battery && it.percent == 73 })
        s.onPacket(settings(FutanProtocol.SUB_MAX_INDEX, 50, 0))
        assertTrue(subWrite(s.onPacket(settings(FutanProtocol.SUB_BATTERY, 73)), FutanProtocol.SUB_STATE))
    }

    @Test
    fun historyCursorAdvancesAndCompletes() {
        val s = session(lastIndex = 10)
        s.onPacket(FutanProtocol.Packet.AuthOk)
        val latest = s.onPacket(settings(FutanProtocol.SUB_LATEST_INDEX, 12, 0))
        val request = latest.filterIsInstance<FutanSession.Action.RequestHistory>().single()
        assertEquals(11, request.start)
        assertEquals(FutanSession.HISTORY_COUNT, request.count)

        val first = s.onPacket(
            FutanProtocol.Packet.History(listOf(encryptedRecord(11), encryptedRecord(12)), last = false),
        )
        val records = first.filterIsInstance<FutanSession.Action.Record>()
        assertEquals(2, records.size)
        assertTrue(records.all { it.isHistory })
        assertFalse(first.any { it is FutanSession.Action.HistoryComplete })

        val last = s.onPacket(FutanProtocol.Packet.History(listOf(encryptedRecord(13)), last = true))
        assertTrue(last.any { it is FutanSession.Action.HistoryComplete })
        assertEquals(13, s.lastIndex)
    }

    @Test
    fun dirtyOrderDoesNotAdvanceCursor() {
        val s = session(lastIndex = 5)
        s.onPacket(FutanProtocol.Packet.AuthOk)
        val actions = s.onPacket(FutanProtocol.Packet.Realtime(encryptedRecord(4044)))
        assertTrue(actions.filterIsInstance<FutanSession.Action.Record>().isEmpty())
        assertEquals(5, s.lastIndex)
    }
    @Test
    fun authOkRequestsThePortableSerial() {
        val s = session()
        val actions = s.onPacket(FutanProtocol.Packet.AuthOk)
        assertTrue(subWrite(actions, FutanProtocol.SUB_SN))
    }

    @Test
    fun aPortableSerialDerivesCalibration() {
        val s = session()
        s.onPacket(FutanProtocol.Packet.AuthOk)
        val psn = "CB123412750817"
        val actions = s.onPacket(FutanProtocol.Packet.Settings(FutanProtocol.SUB_SN, psn.toByteArray()))
        val calibration = actions.filterIsInstance<FutanSession.Action.Calibration>().singleOrNull()
        assertEquals(FutanCalibration.fromSn(psn), calibration?.calibration)
    }

    @Test
    fun anEmptyPortableSerialStillContinuesTheSettingsWalk() {
        val s = session()
        s.onPacket(FutanProtocol.Packet.AuthOk)
        val actions = s.onPacket(settings(FutanProtocol.SUB_SN, 0, 0))
        assertTrue(subWrite(actions, FutanProtocol.SUB_MAX_INDEX))
        assertTrue(actions.filterIsInstance<FutanSession.Action.Calibration>().isEmpty())
    }

    @Test
    fun aPortableSerialReplyWithTheFrameTerminatorStillCalibrates() {
        val s = session()
        s.onPacket(FutanProtocol.Packet.AuthOk)
        val bytes = "00000000000012340056".toByteArray(Charsets.US_ASCII) + 0x03.toByte()
        val actions = s.onPacket(FutanProtocol.Packet.Settings(FutanProtocol.SUB_SN, bytes))
        val calibration = actions.filterIsInstance<FutanSession.Action.Calibration>().singleOrNull()
        assertEquals(1.234f, calibration?.calibration?.k ?: 0f, 0.0001f)
        assertEquals(0.056f, calibration?.calibration?.b ?: 0f, 0.0001f)
        assertTrue(subWrite(actions, FutanProtocol.SUB_MAX_INDEX))
    }

}
