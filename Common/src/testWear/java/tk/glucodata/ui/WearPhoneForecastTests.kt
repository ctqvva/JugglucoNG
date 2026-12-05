package tk.glucodata.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import tk.glucodata.data.prediction.GlucosePredictionPoint
import tk.glucodata.data.prediction.WearForecastAnchor
import tk.glucodata.data.prediction.WearForecastLines

class WearPhoneForecastTests {
    private val second = 1_800_000_123L
    private val now = second * 1000 + 4_000L
    private val anchor = WearForecastAnchor("sensor-A", second, 1100, 2, false, 25L, 7, 1120, 1080)
    private val phone = listOf(GlucosePredictionPoint(second * 1000, 112f, Float.NaN))
    private val local = listOf(GlucosePredictionPoint(second * 1000, 113f, 1f))
    private val delivery = WearPhoneForecast.Delivery(anchor, WearForecastLines(auto = phone))

    @Test
    fun preferTheMatchingPhoneLaneAndOnlyComputeMissingLanes() {
        assertEquals(phone, project())
        assertEquals(local, project(raw = true))
        assertTrue(project(delivery = WearPhoneForecast.Delivery(anchor)).isEmpty())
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
        assertEquals(local, project(shownAtMs = (second + 1) * 1000))
    }

    @Test
    fun disconnectedOlderPhoneAndLocalOwnershipAllUseTheExistingForecast() {
        assertEquals(local, project(delivery = null))
        assertEquals(local, project(delivery = WearPhoneForecast.Delivery(anchor, WearForecastLines())))
        assertEquals(local, project(readsLocally = true))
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
                WearPhoneForecast.collectUpdates(anchors, phones, { now }, { _, _ ->
                    CompletableDeferred<WearForecastLines?>().also { replies.send(it) }.await()
                }) { deliveries.trySend(it) }
            }
            try {
                assertNull(deliveries.receive())
                phones.value = "phone"
                assertEquals(WearPhoneForecast.Delivery(anchor), deliveries.receive())
                val first = replies.receive()

                phones.value = null
                assertNull(deliveries.receive())
                first.complete(WearForecastLines(auto = local))
                assertTrue(deliveries.tryReceive().isFailure)

                phones.value = "phone"
                assertEquals(WearPhoneForecast.Delivery(anchor), deliveries.receive())
                replies.receive().complete(delivery.lines)
                assertEquals(delivery, deliveries.receive())

                val replacement = anchor.copy(sensorId = "sensor-B")
                anchors.value = replacement
                assertEquals(WearPhoneForecast.Delivery(replacement), deliveries.receive())
                replies.receive().complete(null)
                assertEquals(WearPhoneForecast.Delivery(replacement, WearForecastLines()), deliveries.receive())
            } finally {
                collector.cancel()
            }
        }
    }

    private fun project(
        current: WearForecastAnchor = anchor,
        shownAtMs: Long = second * 1000,
        delivery: WearPhoneForecast.Delivery? = this.delivery,
        at: Long = now,
        enabled: Boolean = true,
        readsLocally: Boolean = false,
        raw: Boolean = false,
    ) = WearPhoneForecast.projectLane(enabled, shownAtMs, current, delivery, at, readsLocally, raw) { local }
}
