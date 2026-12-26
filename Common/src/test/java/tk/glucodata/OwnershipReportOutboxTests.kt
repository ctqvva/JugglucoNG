package tk.glucodata

import org.junit.Assert.assertEquals
import org.junit.Test

class OwnershipReportOutboxTests {
    @Test fun inFlightSuccessDoesNotCreditNewerReceiptAndOldRetriesCannotReplaceIt() {
        val work = ArrayDeque<() -> Unit>()
        val sent = mutableListOf<Int>()
        lateinit var outbox: OwnershipReportOutbox
        fun offer(sample: Int) = outbox.offer("peer", "lane", true to true, byteArrayOf(sample.toByte()), 60_000L, sample.toLong())
        outbox = OwnershipReportOutbox({ 1L }, { _, next -> work.addLast(next) }) { _, bytes ->
            val sample = bytes.single().toInt()
            sent += sample
            if (sample == 1) offer(2) // a new accepted reading while sending the old one
            sample != 2 // schedule a retry for the second
        }
        offer(1)
        work.removeFirst().invoke()
        work.removeFirst().invoke()
        offer(3)
        while (work.isNotEmpty()) work.removeFirst().invoke()
        offer(3)
        assertEquals(listOf(1, 2, 3), sent)
        assertEquals(0, work.size)
    }

    @Test fun unnegotiatedStatusKeepsHeartbeatAndChangedWordStillSendsImmediately() {
        val work = ArrayDeque<() -> Unit>()
        val sent = mutableListOf<Int>()
        val outbox = OwnershipReportOutbox({ 1L }, { _, next -> work.addLast(next) }) { _, bytes ->
            sent += bytes.single().toInt()
            true
        }
        fun offer(owns: Boolean, sample: Int) = outbox.offer("peer", "lane", owns to true, byteArrayOf(sample.toByte()), 60_000L)
        offer(true, 1)
        work.removeFirst().invoke()
        offer(true, 2)
        assertEquals(0, work.size)
        offer(false, 3)
        work.removeFirst().invoke()
        assertEquals(listOf(1, 3), sent)
    }
}
