package tk.glucodata.ui

import java.nio.ByteBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import tk.glucodata.WearJournalSync
import tk.glucodata.data.prediction.GlucosePredictionPoint
import tk.glucodata.data.prediction.WearForecastAnchor
import tk.glucodata.data.prediction.WearForecastLines

class WearPhoneForecastTests {
    private val second = 1_800_000_123L
    private val now = second * 1000 + 4_000L
    private val anchor = WearForecastAnchor("sensor-A", second, 1100, 2, false, 25L, 7, 1120, 1080)
    private val phone = listOf(GlucosePredictionPoint(second * 1000, 112f, Float.NaN))
    private val local = listOf(GlucosePredictionPoint(second * 1000, 113f, 1f))
    private val journal = WearJournalSync.Journal(enabled = true)
    private val delivery = WearPhoneForecast.Delivery(anchor, journal, WearForecastLines(auto = phone))

    @Test fun chartRequestCacheRequiresExactPhoneAnchorJournalAndShortLifetime() {
        val cache = WearPhoneForecast.ChartRequestCache()
        val key = WearPhoneForecast.ChartRequestKey("phone", anchor, journal)
        val lines = WearForecastLines(auto = phone)
        cache.put(key, WearForecastLines(), 100L)
        assertNull(cache.get(key, 101L))
        cache.put(key, lines, 100L)
        assertEquals(lines, cache.get(key, 45_100L))
        assertNull(cache.get(key, 45_101L))
        assertNull(cache.get(key.copy(phone = "other"), 101L))
        assertNull(cache.get(key.copy(anchor = anchor.copy(calibration = 26L)), 101L))
        assertNull(cache.get(key.copy(journal = journal.copy(enabled = false)), 101L))
        (1..12).forEach { cache.put(key.copy(anchor = anchor.copy(readingSecond = second + it)), lines, 101L) }
        assertNull(cache.get(key, 102L))
    }

    @Test fun aPeerReadingDoesNotCancelAnotherSensorsRequest() = runBlocking {
        withTimeout(5_000) {
            val other = anchor.copy(sensorId = "sensor-B")
            val anchors = MutableStateFlow(mapOf<String, WearForecastAnchor?>("A" to anchor, "B" to other))
            val deliveries = Channel<Map<String, WearPhoneForecast.Delivery>>(Channel.UNLIMITED)
            val requests = Channel<Pair<WearForecastAnchor, CompletableDeferred<WearForecastLines?>>>(Channel.UNLIMITED)
            val collector = launch {
                WearPhoneForecast.collectManyUpdates(anchors, MutableStateFlow("phone"), MutableStateFlow(journal),
                    { now }, { _, requested ->
                        CompletableDeferred<WearForecastLines?>().also { requests.send(requested to it) }.await()
                    }) { deliveries.trySend(it) }
            }
            try {
                val pending = listOf(requests.receive(), requests.receive()).toMap()
                val next = other.copy(readingSecond = second + 1)
                anchors.value = mapOf("A" to anchor, "B" to next)
                val (changed, reply) = requests.receive()
                assertEquals(next, changed)
                pending.getValue(anchor).complete(WearForecastLines(auto = phone))
                reply.complete(WearForecastLines(auto = local))
                // The old reply cannot overtake the replacement even when it arrives late.
                pending.getValue(other).complete(WearForecastLines(auto = phone))
                while (true) {
                    val d = deliveries.receive()
                    if (d["A"]?.lines != null && d["B"]?.lines != null) {
                        assertEquals(WearForecastLines(auto = phone), d.getValue("A").lines)
                        assertEquals(next, d.getValue("B").anchor)
                        assertEquals(WearForecastLines(auto = local), d.getValue("B").lines)
                        break
                    }
                }
            } finally { collector.cancel() }
        }
    }

    @Test
    fun drawOnlyTheMatchingPhoneLaneForMirroredSensors() {
        assertEquals(phone, project())
        assertTrue(project(raw = true).isEmpty())
        assertTrue(project(delivery = WearPhoneForecast.Delivery(anchor, journal)).isEmpty())
    }

    @Test
    fun reopeningMirroredChartNeverRunsLocalFallbackWhileWaiting() {
        var localCalls = 0
        fun open(reply: WearPhoneForecast.Delivery?) = WearPhoneForecast.projectLane(
            true, second * 1000, anchor, journal, reply, now, false, false,
        ) { localCalls++; local }
        assertTrue(open(null).isEmpty())
        assertTrue(open(WearPhoneForecast.Delivery(anchor, journal)).isEmpty())
        assertEquals(phone, open(delivery))
        assertEquals(0, localCalls)
    }

    @Test
    fun neverDrawThePreviousReadingSensorModeOrCalibration() {
        val changed = listOf(
            anchor.copy(readingSecond = second + 1),
            anchor.copy(sensorId = "sensor-B"),
            anchor.copy(viewMode = 3),
            anchor.copy(calibration = 26L),
            anchor.copy(displaySettings = 8),
            anchor.copy(isMmol = true),
            anchor.copy(shownAuto = 1180),
        )
        changed.forEach { assertTrue(project(current = it, shownAtMs = it.readingSecond * 1000).isEmpty()) }
        assertTrue(project(shownAtMs = (second + 1) * 1000).isEmpty())
    }

    @Test
    fun onlyLocalOwnershipAllowsLocalSimulation() {
        assertTrue(project(delivery = null).isEmpty())
        assertTrue(project(current = null).isEmpty())
        assertTrue(project(delivery = WearPhoneForecast.Delivery(anchor, journal, WearForecastLines())).isEmpty())
        assertEquals(local, project(readsLocally = true))
        assertEquals(local, project(readsLocally = true, current = null, delivery = null))
        assertTrue(project(at = now + 330_000).isEmpty())
        assertTrue(project(enabled = false).isEmpty())
    }

    @Test
    fun reconnectRequestsTheSameReadingAgainAndDiscardedRepliesCannotOvertakeIt() = runBlocking {
        withTimeout(5_000) {
            val anchors = MutableStateFlow<WearForecastAnchor?>(anchor)
            val phones = MutableStateFlow<String?>(null)
            val deliveries = Channel<WearPhoneForecast.Delivery?>(Channel.UNLIMITED)
            val replies = Channel<CompletableDeferred<WearForecastLines?>>(Channel.UNLIMITED)
            val collector = launch {
                WearPhoneForecast.collectUpdates(anchors, phones, MutableStateFlow(journal), { now }, { _, _ ->
                    CompletableDeferred<WearForecastLines?>().also { replies.send(it) }.await()
                }) { deliveries.trySend(it) }
            }
            try {
                assertNull(deliveries.receive())
                phones.value = "phone"
                assertEquals(WearPhoneForecast.Delivery(anchor, journal), deliveries.receive())
                val first = replies.receive()

                phones.value = null
                assertNull(deliveries.receive())
                first.complete(WearForecastLines(auto = local))
                assertTrue(deliveries.tryReceive().isFailure)

                phones.value = "phone"
                assertEquals(WearPhoneForecast.Delivery(anchor, journal), deliveries.receive())
                replies.receive().complete(delivery.lines)
                assertEquals(delivery, deliveries.receive())

                val replacement = anchor.copy(sensorId = "sensor-B")
                anchors.value = replacement
                assertEquals(WearPhoneForecast.Delivery(replacement, journal), deliveries.receive())
                replies.receive().complete(null)
                assertEquals(WearPhoneForecast.Delivery(replacement, journal, WearForecastLines()), deliveries.receive())
            } finally {
                collector.cancel()
            }
        }
    }

    @Test
    fun aDoseChangeInvalidatesAndRefetchesTheSameReading() = runBlocking {
        withTimeout(5_000) {
            val payload = journalWithPreset()
            val journal = WearJournalSync.decode(payload)
            val delivery = this@WearPhoneForecastTests.delivery.copy(journal = journal)
            val journals = MutableStateFlow(journal)
            val deliveries = Channel<WearPhoneForecast.Delivery?>(Channel.UNLIMITED)
            val collector = launch {
                WearPhoneForecast.collectUpdates(
                    MutableStateFlow(anchor),
                    MutableStateFlow("phone"),
                    journals,
                    { now },
                    { _, _ -> WearForecastLines(auto = phone) },
                ) { deliveries.trySend(it) }
            }
            try {
                assertEquals(WearPhoneForecast.Delivery(anchor, journal), deliveries.receive())
                assertEquals(delivery, deliveries.receive())
                val dose = WearJournalSync.Entry(now, 1, WearJournalSync.TYPE_INSULIN, 2f, "Insulin")
                val changed = journal.copy(entries = listOf(dose))
                assertTrue(project(journal = changed, delivery = delivery).isEmpty())

                journals.value = changed
                assertEquals(WearPhoneForecast.Delivery(anchor, changed), deliveries.receive())
                val updated = delivery.copy(journal = changed)
                assertEquals(updated, deliveries.receive())
                assertEquals(phone, project(journal = changed, delivery = updated))

                val resent = WearJournalSync.decode(payload).copy(entries = listOf(dose.copy()))
                assertEquals(phone, project(journal = resent, delivery = updated))
                journals.value = resent
                assertEquals(null, kotlinx.coroutines.withTimeoutOrNull(100) { deliveries.receive() })
                journals.value = journal
                assertEquals(WearPhoneForecast.Delivery(anchor, journal), deliveries.receive())
                assertEquals(delivery, deliveries.receive())
            } finally {
                collector.cancel()
            }
        }
    }

    private fun journalWithPreset(): ByteArray {
        val name = "Rapid".toByteArray()
        return ByteBuffer.allocate(6 + 8 + 4 + 1 + name.size + 1 + 4)
            .put(WearJournalSync.VERSION.toByte())
            .put(1) // Journal enabled
            .putShort(0) // Entries
            .putShort(1) // Presets
            .putLong(3)
            .putFloat(Float.NaN) // The phone sends no fixed units for a preset.
            .put(name.size.toByte())
            .put(name)
            .put(0) // Curve points
            .putShort(0) // Entry identities
            .putShort(0) // Absorption durations
            .array()
    }

    private fun project(
        current: WearForecastAnchor? = anchor,
        shownAtMs: Long = second * 1000,
        journal: WearJournalSync.Journal = this.journal,
        delivery: WearPhoneForecast.Delivery? = this.delivery,
        at: Long = now,
        enabled: Boolean = true,
        readsLocally: Boolean = false,
        raw: Boolean = false,
    ) = WearPhoneForecast.projectLane(enabled, shownAtMs, current, journal, delivery, at, readsLocally, raw) { local }
}
