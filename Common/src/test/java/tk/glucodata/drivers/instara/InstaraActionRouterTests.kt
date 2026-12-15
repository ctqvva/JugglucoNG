package tk.glucodata.drivers.instara

import org.junit.Assert.assertEquals
import org.junit.Test

class InstaraActionRouterTests {

    private class Sink : InstaraPublishSink {
        val live = mutableListOf<InstaraReading>()
        val history = mutableListOf<List<InstaraReading>>()
        val order = mutableListOf<String>()
        var acceptHistory = true
        override fun live(reading: InstaraReading) {
            order += "live"
            live += reading
        }
        override fun history(readings: List<InstaraReading>): Boolean {
            order += "history"
            history += readings
            return acceptHistory
        }
    }

    @Test
    fun historyReadingsKeepTheirComputedTimestampsAndAreBatched() {
        val sink = Sink()
        val router = InstaraActionRouter(sink)
        router.route(
            listOf(
                InstaraSession.Action.PublishReading(5.5f, 10, 1_000L, isHistory = true),
                InstaraSession.Action.PublishReading(6.0f, 11, 1_300L, isHistory = true),
            ),
        )
        assertEquals(1, sink.history.size)
        assertEquals(listOf(1_000L, 1_300L), sink.history[0].map { it.timestampMs })
        assertEquals(emptyList<InstaraReading>(), sink.live)
    }

    @Test
    fun liveReadingUsesItsOwnTimestampAndSequence() {
        val sink = Sink()
        InstaraActionRouter(sink).route(
            listOf(InstaraSession.Action.PublishReading(7.0f, 42, 9_999L)),
        )
        assertEquals(1, sink.live.size)
        assertEquals(42, sink.live[0].sequenceId)
        assertEquals(9_999L, sink.live[0].timestampMs)
        assertEquals(emptyList<List<InstaraReading>>(), sink.history)
    }

    @Test
    fun historyDoesNotSuppressLiveDeliveryOfTheSameSequence() {
        val sink = Sink()
        val router = InstaraActionRouter(sink)
        router.route(listOf(InstaraSession.Action.PublishReading(5.5f, 10, 1_000L, isHistory = true)))
        router.route(listOf(InstaraSession.Action.PublishReading(5.5f, 10, 2_000L)))
        assertEquals(1, sink.history[0].size)
        assertEquals(1, sink.live.size)
        assertEquals(2_000L, sink.live[0].timestampMs)
    }

    @Test
    fun duplicateHistoryFramesAreStoredOnlyOnce() {
        val sink = Sink()
        val router = InstaraActionRouter(sink)
        val action = InstaraSession.Action.PublishReading(5.5f, 10, 1_000L, isHistory = true)
        router.route(listOf(action))
        router.route(listOf(action))
        assertEquals(1, sink.history[0].size)
    }

    @Test
    fun retransmittedHistoryRangeIsStoredOnlyOnce() {
        val sink = Sink()
        val router = InstaraActionRouter(sink)
        val frame = listOf(10, 11, 12).map { seq ->
            InstaraSession.Action.PublishReading(5.5f, seq, seq * 1_000L, isHistory = true)
        }
        router.route(frame)
        router.route(frame)
        assertEquals(1, sink.history.size)
    }

    @Test
    fun failedHistoryWriteStaysReplayable() {
        val sink = Sink()
        sink.acceptHistory = false
        val router = InstaraActionRouter(sink)
        val action = InstaraSession.Action.PublishReading(5.5f, 10, 1_000L, isHistory = true)
        router.route(listOf(action))
        sink.acceptHistory = true
        router.route(listOf(action))
        assertEquals(2, sink.history.size)
    }

    @Test
    fun failedBatchKeepsLaterHistoryFromSkippingTheGap() {
        val sink = Sink()
        val router = InstaraActionRouter(sink)
        fun history(seq: Int) = InstaraSession.Action.PublishReading(5.5f, seq, seq * 1_000L, isHistory = true)

        sink.acceptHistory = false
        router.route(listOf(history(10)))
        sink.acceptHistory = true

        router.route(listOf(history(11)))
        assertEquals("later batch must wait for the gap", 1, sink.history.size)

        router.route(listOf(history(10), history(11)))
        assertEquals(2, sink.history.size)
        assertEquals(listOf(10, 11), sink.history[1].map { it.sequenceId })

        router.route(listOf(history(12)))
        assertEquals(3, sink.history.size)
    }

    @Test
    fun historyIsStoredBeforeTheLiveReadingThatReleasedIt() {
        val sink = Sink()
        InstaraActionRouter(sink).route(
            listOf(
                InstaraSession.Action.PublishReading(7.0f, 110, 9_999L),
                InstaraSession.Action.PublishReading(5.5f, 100, 1_000L, isHistory = true),
            ),
        )
        assertEquals(listOf("history", "live"), sink.order)
    }
}
