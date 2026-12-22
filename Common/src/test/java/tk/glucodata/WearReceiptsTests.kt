package tk.glucodata

import org.junit.Assert.*
import org.junit.Test

class WearReceiptsTests {
    @Test fun receiptsBelongToTheirSenderAndOnlyRecordObservedStreams() {
        WearReceipts.history("alpha", 111)
        WearReceipts.settings("alpha", 222)
        WearReceipts.alarms("beta", 333)
        assertEquals(WearReceipts.Status(111, 222, 0), WearReceipts.decode(WearReceipts.reply("alpha")))
        assertEquals(WearReceipts.Status(0, 0, 333), WearReceipts.decode(WearReceipts.reply("beta")))
        assertEquals(WearReceipts.Status(), WearReceipts.decode(WearReceipts.reply("other")))
    }

    @Test fun unknownAndMalformedResponsesNeverConfirmDelivery() {
        assertNull(WearReceipts.decode(byteArrayOf()))
        assertNull(WearReceipts.decode(ByteArray(25)))
        assertNull(WearReceipts.decode(ByteArray(25) { -1 }.also { it[0] = 1 }))
    }
}
