package tk.glucodata.wear

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test
import tk.glucodata.WearSync2

class WearHistoryRepairTests {
    @Test
    fun failedDeepTransferRetriesSoonWithoutLiftingTheSuccessfulTransferCooldown() {
        val attempt = 120_000L
        assertTrue(WearSync2.deepServeAllowed(attempt, 0, 0, false))
        assertFalse(WearSync2.deepServeAllowed(attempt + 59_999, attempt, 0, false))
        assertTrue(WearSync2.deepServeAllowed(attempt + 60_000, attempt, 0, false))
        assertFalse(WearSync2.deepServeAllowed(attempt + 60_000, attempt, attempt + 1_000, false))
        assertTrue(WearSync2.deepServeAllowed(attempt + 60_000, attempt, attempt + 1_000, true))
        assertTrue(WearSync2.deepServeAllowed(attempt + 1_801_000, attempt, attempt + 1_000, false))
    }

    private val now = 1_798_000_000L
    private val end = now - 900
    private val window = WearHistoryRepair.Window(end - WearHistoryRepair.WINDOW_SEC, end)
    private val oneMinute = "SIBI:Serial"
    private val fiveMinute = "DEX-Serial"
    private val retired = "Previous"

    @Test
    fun tailAdvancesIncrementalWatermarkPastMissingReadings() {
        val missing = end - 7200
        val oldLatest = missing - 60
        val deliveredTail = now - 480
        assertTrue(missing > WearSync2.incrementalFromSec(now, oldLatest, false))
        assertTrue(missing < WearSync2.incrementalFromSec(now, deliveredTail, false))

        val phone = sequenceOf(oldLatest, missing, missing + 60, end)
        val watch = WearHistoryRepair.Exchange(1L, window, mapOf(oneMinute to setOf(oldLatest, end)))
        assertEquals(setOf(missing, missing + 60), onWire(watch).missing(oneMinute, phone))
    }

    @Test
    fun repairUsesExactPerSensorTimesAndRediffsAfterPartialIngestionAndRestart() {
        val a = end - 12_023 // Keep each sensor's time phase, including non-minute seconds.
        val b = end - 3991
        val c = end - 1367
        val phone = mapOf(
            oneMinute to setOf(a, a + 60, a + 120),
            fiveMinute to setOf(b, b + 300, b + 600),
            retired to setOf(c),
        )
        val storage = mutableMapOf<String, Set<Long>>(
            oneMinute to setOf(a, a + 120),
            fiveMinute to setOf(b, b + 600),
        )
        val first = onWire(WearHistoryRepair.Exchange(1L, window, storage))
        val receipt = onWire(first.copy(stamps = phone.mapValues { (id, stamps) ->
            first.missing(id, stamps.asSequence())
        }))
        assertEquals(mapOf(oneMinute to setOf(a + 60), fiveMinute to setOf(b + 300), retired to setOf(c)), receipt.stamps)

        val beforeRestart = WearHistoryRepair.Progress().ready(now, end)!!.attempted(now)
        storage[oneMinute] = storage.getValue(oneMinute) + (a + 60)
        assertFalse(receipt.isStored { id, _ -> storage[id].orEmpty() })
        assertNull(beforeRestart.copy().ready(now + 599, end + 599))

        val resumed = beforeRestart.copy().ready(now + 600, end + 600)!!
        assertEquals(window, resumed.window)
        val retry = onWire(WearHistoryRepair.Exchange(2L, resumed.window, storage))
        assertTrue(retry.missing(oneMinute, phone.getValue(oneMinute).asSequence()).isEmpty())
        assertEquals(setOf(b + 300), retry.missing(fiveMinute, phone.getValue(fiveMinute).asSequence()))
        storage[fiveMinute] = storage.getValue(fiveMinute) + (b + 300)
        storage[retired] = setOf(c)
        assertTrue(receipt.isStored { id, _ -> storage[id].orEmpty() })
        assertEquals(window.start, resumed.advance(now + 600).window.end)
    }

    @Test
    fun genuineSensorGapUsesAnEmptyReceiptWithoutSendingReadings() {
        val stamps = setOf(window.start + 60, window.end - 60)
        val request = WearHistoryRepair.Exchange(1L, window, mapOf(oneMinute to stamps))
        assertTrue(request.missing(oneMinute.uppercase(), stamps.asSequence()).isEmpty())
        val receipt = onWire(request.copy(stamps = emptyMap()))
        assertTrue(receipt.isStored { _, _ -> error("no offered data to verify") })
        val starting = WearHistoryRepair.Progress().ready(now, end)!!
        val completed = starting.attempted(now).advance(now)
        assertEquals(window.start, completed.window.end)
        assertEquals(0, completed.attempts)
    }

    @Test
    fun unaddressableHistoryIsNotOfferedForAnEstablishedWatchGrid() {
        val firstWritable = end - 7200
        val request = WearHistoryRepair.Exchange(
            1L, window, mapOf(oneMinute to emptySet(), fiveMinute to emptySet()),
            mapOf(oneMinute to firstWritable, fiveMinute to end + 1L),
        )
        val received = onWire(request)
        val offered = sequenceOf(firstWritable - 60, firstWritable, firstWritable + 60)
        assertEquals(setOf(firstWritable, firstWritable + 60), received.missing(oneMinute, offered))
        assertTrue(received.missing(fiveMinute, offered).isEmpty())
    }

    @Test
    fun threeUnconfirmedAttemptsAdvanceWithPersistedPacing() {
        var state = WearHistoryRepair.Progress()
        repeat(3) { attempt ->
            val t = now + attempt * 600
            val pending = state.ready(t, t - 900)!!
            assertEquals(window, pending.window)
            // Applies to a dropped send, a received request with a lost reply,
            // or an offer whose samples never reached storage.
            state = pending.attempted(t).copy()
            assertNull(state.ready(t + 599, t + 599 - 900))
        }
        val advanced = state.ready(now + 1800, end + 1800)!!
        assertEquals(window.start, advanced.window.end)
        assertEquals(0, advanced.attempts)
        assertNull(advanced.ready(now + 1801, end + 1801))
    }

    @Test
    fun sweepStopsAfterTheBoundedHorizon() {
        var state = WearHistoryRepair.Progress().ready(now, end)!!
        repeat(12) { index ->
            assertEquals(end - (index + 1) * WearHistoryRepair.WINDOW_SEC, state.window.start)
            state = state.advance(now)
        }
        assertEquals(0, state.remaining)
        assertNull(state.ready(now + 3600, end + 3600))
    }

    @Test
    fun truncatedAndOversizeWindowsAreRejected() {
        val valid = WearHistoryRepair.Exchange(19L, window, mapOf(oneMinute to setOf(window.end)))
        val bytes = WearHistoryRepair.encode(valid)
        assertNull(WearHistoryRepair.decode(ByteBuffer.wrap(bytes.copyOf(bytes.size - 1))))
        val tooLong = valid.copy(window = window.copy(start = window.start - 1))
        assertNull(WearHistoryRepair.decode(ByteBuffer.wrap(WearHistoryRepair.encode(tooLong))))
    }

    private fun onWire(exchange: WearHistoryRepair.Exchange) =
        WearHistoryRepair.decode(ByteBuffer.wrap(WearHistoryRepair.encode(exchange)))!!
}
