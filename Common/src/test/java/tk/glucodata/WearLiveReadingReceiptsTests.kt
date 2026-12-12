package tk.glucodata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WearLiveReadingReceiptsTests {
    private val receipts = WearLiveReadingReceipts { it.lowercase() }
    private val sample = 60_012_000L

    @Test
    fun onlyTheSameSensorAndSampleQualify() {
        receipts.note("WatchSensor", sample, sample + 10_000L)
        assertEquals(sample + 10_000L, receipts.arrivalFor("watchsensor", sample))
        // Room can round the timestamp down to the minute.
        assertEquals(sample + 10_000L, receipts.arrivalFor("watchsensor", 60_000_000L))
        assertNull(receipts.arrivalFor("watchsensor", sample + 1_000L))
        assertNull(receipts.arrivalFor("otherSensor", sample))
        assertNull(receipts.arrivalFor("watchsensor", 59_940_000L))
    }

    @Test
    fun duplicatesAndOlderOverlapCannotMoveTheReceipt() {
        receipts.note("WatchSensor", sample, sample + 10_000L)
        receipts.note("WATCHSENSOR", sample, sample + 20_000L)
        receipts.note("watchsensor", sample - 60_000L, sample + 30_000L)
        assertEquals(sample + 10_000L, receipts.arrivalFor("WatchSensor", sample))
        receipts.note("watchsensor", sample + 60_000L, sample + 70_000L)
        assertNull(receipts.arrivalFor("WatchSensor", sample))
        assertEquals(sample + 70_000L, receipts.arrivalFor("WatchSensor", sample + 60_000L))
    }
}
