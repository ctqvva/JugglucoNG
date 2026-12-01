package tk.glucodata.drivers.sibionics.gs3

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SibionicsGs3V3LinkTests {

    private val mac = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06)
    private val registrationKey = SibionicsGs3V3Constants.REGISTRATION_KEY_EU
    private val accountId = SibionicsGs3V3AccountId.encode("00042")
    private val nowSeconds = 1_700_000_000L
    private val cipher = SibionicsGs3V3Cipher(mac)

    private inner class FakeTransport : SibionicsGs3V3Transport {
        val writes = ArrayList<ByteArray>()
        var written: ((Boolean) -> Unit)? = null

        override fun connect(address: String, onNotification: (ByteArray) -> Unit) = Unit

        override fun write(bytes: ByteArray, onWritten: (Boolean) -> Unit) {
            writes.add(bytes.copyOf())
            written = onWritten
        }

        override fun disconnect() = Unit

        fun deliver(raw: ByteArray) = link.onNotification(raw)
        fun ackWrite(ok: Boolean = true) = written!!.invoke(ok)
    }

    private val events = ArrayList<SibionicsGs3V3Link.Event>()
    private val transport = FakeTransport()

    private fun newSession() = SibionicsGs3V3Session(
        mac,
        registrationKey,
        accountId,
        "1.1.6I_V3.4.0",
    ) { nowSeconds * 1000L }

    private val session = newSession()
    private val link = SibionicsGs3V3Link(session, transport, { it.run() }) { events.add(it) }

    private fun wire(plain: ByteArray): ByteArray = cipher.apply(plain)

    private fun plainOf(written: ByteArray): ByteArray = cipher.apply(written)

    private fun le16(value: Int): ByteArray =
        byteArrayOf((value and 0xFF).toByte(), ((value shr 8) and 0xFF).toByte())

    private fun le32(value: Long): ByteArray =
        ByteArray(4) { ((value shr (8 * it)) and 0xFF).toByte() }

    private fun authAck(): ByteArray =
        wire(SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_AUTH, byteArrayOf(1, 0)))

    private fun clockReply(): ByteArray =
        wire(
            SibionicsGs3V3Frame.build(
                SibionicsGs3V3Constants.CMD_INFO,
                le16(7) + le32(nowSeconds) + le32(nowSeconds) + le32(nowSeconds) + le16(4),
            ),
        )

    private fun historyAck(status: Int, detail: Int): ByteArray =
        wire(SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_HISTORY, byteArrayOf(status.toByte(), detail.toByte())))

    private fun historyPage(): ByteArray {
        val record = ByteArray(16)
        record[6] = 123
        record[7] = 0
        val payload = byteArrayOf(1) + le16(100) + record + le16(0)
        return wire(SibionicsGs3V3Frame.build(SibionicsGs3V3Constants.CMD_DATA_HISTORY, payload))
    }

    private fun streamingLink(): SibionicsGs3V3Link {
        link.start()
        transport.ackWrite()
        transport.deliver(authAck())
        transport.ackWrite()
        transport.deliver(clockReply())
        transport.ackWrite()
        assertEquals(SibionicsGs3V3Session.State.STREAMING, session.state)
        return link
    }

    @Test
    fun transportCloseHasNoOpDefault() {
        transport.close()
        link.start()

        assertEquals(1, transport.writes.size)
    }

    @Test
    fun startSendsAuthThroughTransport() {
        link.start()

        assertEquals(1, transport.writes.size)
        val frame = plainOf(transport.writes.single())
        assertArrayEquals(byteArrayOf(0x25, 0xE2.toByte(), 0), frame.copyOfRange(0, 3))
        assertArrayEquals(
            SibionicsGs3V3Commands.auth(mac, registrationKey, accountId),
            frame,
        )
    }

    @Test
    fun notificationFeedsSession() {
        link.start()
        transport.ackWrite()

        transport.deliver(authAck())

        assertTrue(events.any { it is SibionicsGs3V3Link.Event.Note && it.text == "authenticated" })
        assertEquals(2, transport.writes.size)
        val info = plainOf(transport.writes[1])
        assertEquals(
            SibionicsGs3V3Constants.CMD_INFO,
            SibionicsGs3V3Frame.parse(info)!!.cmd,
        )
    }

    @Test
    fun pageBecomesEvent() {
        streamingLink()

        transport.deliver(historyPage())

        val page = events.filterIsInstance<SibionicsGs3V3Link.Event.Page>().single().page
        assertEquals(SibionicsGs3V3Constants.CMD_DATA_HISTORY, page.cmd)
        assertEquals(100, page.startIndex)
        assertEquals(100, page.records.single().index)
        assertEquals(123, page.records.single().displayGlucoseRaw)
    }

    @Test
    fun historyEndAndRefusalAreDistinct() {
        streamingLink()
        assertArrayEquals(byteArrayOf(4, 0x39, 0, 5, 0xBE.toByte()), plainOf(historyAck(0, 5)))
        assertArrayEquals(byteArrayOf(4, 0x39, 1, 0, 0xC2.toByte()), plainOf(historyAck(1, 0)))

        transport.deliver(historyAck(0, 5))
        assertEquals(SibionicsGs3V3Link.Event.HistoryEnded, events.last())

        transport.deliver(historyAck(1, 0))
        val refused = events.last() as SibionicsGs3V3Link.Event.HistoryRefused
        assertEquals(1, refused.status)
        assertEquals(0, refused.detail)
    }

    @Test
    fun failedActionSurfacesAsEvent() {
        link.start()
        transport.ackWrite()

        link.onStepTimeout()

        val failed = events.filterIsInstance<SibionicsGs3V3Link.Event.Failed>().single()
        assertEquals("timeout in AUTH", failed.reason)
    }

    @Test
    fun writesAreSerialized() {
        link.start()
        assertEquals(1, transport.writes.size)

        transport.deliver(authAck())
        assertEquals(1, transport.writes.size)

        transport.ackWrite(true)
        assertEquals(2, transport.writes.size)
        assertEquals(
            SibionicsGs3V3Constants.CMD_INFO,
            SibionicsGs3V3Frame.parse(plainOf(transport.writes[1]))!!.cmd,
        )
    }

    @Test
    fun sessionEntryPointsWaitForPostedRunnable() {
        val queued = ArrayList<Runnable>()
        val deferredSession = newSession()
        val deferredTransport = FakeTransport()
        val deferred = SibionicsGs3V3Link(deferredSession, deferredTransport, { queued.add(it) }) { }

        deferred.start()
        assertEquals(SibionicsGs3V3Session.State.NEW, deferredSession.state)
        assertEquals(0, deferredTransport.writes.size)
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals(SibionicsGs3V3Session.State.AUTH, deferredSession.state)
        assertEquals(1, deferredTransport.writes.size)
        deferredTransport.ackWrite()

        deferred.onNotification(authAck())
        assertEquals(SibionicsGs3V3Session.State.AUTH, deferredSession.state)
        assertEquals(1, deferredTransport.writes.size)
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals(SibionicsGs3V3Session.State.INFO, deferredSession.state)
        assertEquals(2, deferredTransport.writes.size)
        deferredTransport.ackWrite()

        deferred.onStepTimeout()
        assertEquals(SibionicsGs3V3Session.State.INFO, deferredSession.state)
        assertEquals(2, deferredTransport.writes.size)
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals(SibionicsGs3V3Session.State.STREAMING, deferredSession.state)
        assertEquals(3, deferredTransport.writes.size)
    }

    @Test
    fun failedActionDiscardsQueuedWritesOnLaterWriteCompletion() {
        link.start()
        transport.deliver(authAck())
        assertEquals(1, transport.writes.size)

        transport.deliver(byteArrayOf(0, 0))
        assertEquals(1, events.filterIsInstance<SibionicsGs3V3Link.Event.Failed>().size)

        transport.ackWrite(true)

        assertEquals(1, transport.writes.size)
        assertEquals(1, events.filterIsInstance<SibionicsGs3V3Link.Event.Failed>().size)
    }
}
