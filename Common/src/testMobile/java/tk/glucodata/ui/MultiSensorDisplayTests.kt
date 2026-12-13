package tk.glucodata.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import tk.glucodata.ui.util.inDisplayUnit
import tk.glucodata.ui.viewmodel.updateSelectedSensorHistory
import org.junit.Test
import tk.glucodata.SensorVisuals

class MultiSensorDisplayTests {
    @Test
    fun recentRowsKeepEveryMeasuredMinuteAcrossDifferentCadences() {
        val main = "main"
        val fast = "peer-a"
        val other = "peer-b"
        val minute = 60_000L
        val ids = listOf(main, fast, other)
        val data = MultiSensorDisplay.buildDisplayData(
            points = (11L..17L).map { point(fast, it * minute + 1_000L, 5f) } +
                listOf(11L, 14L).map { point(main, it * minute + 2_000L, 7f) } +
                point(other, 14L * minute + 3_000L, 8f),
            selectedPeerIds = ids.drop(1),
            sensorViewModes = mapOf(main to 2, fast to 1),
            selectedSensorIdsForColors = ids,
            primarySensorId = main
        )

        val rows = MultiSensorDisplay.recentRows(data, ids)
        assertEquals((17L downTo 11L).toList(), rows.map { it.first().point.timestamp / minute })
        assertEquals(listOf(fast), rows.first().map { it.point.sensorSerial })
        assertEquals(ids, rows[3].map { it.point.sensorSerial })
        assertEquals(14L * minute + 2_000L, rows[3].first().point.timestamp)
        assertEquals(2, data.primarySeries?.viewMode)
        assertEquals(1, data.seriesFor(fast)?.viewMode)
        assertEquals(listOf(fast, main, other),
            MultiSensorDisplay.recentRows(data, listOf(fast, main, other))[3].map { it.point.sensorSerial })
        assertEquals(rows.map { row -> row.map { it.point.sensorSerial }.toSet() },
            MultiSensorDisplay.recentRows(data, listOf(fast, main, other))
                .map { row -> row.map { it.point.sensorSerial }.toSet() })
    }

    @Test
    fun recentRowsUseActualPeerMeasurementsWhenThePrimaryHasNoHistory() {
        val peer = "peer-a"
        val minute = 60_000L
        val data = MultiSensorDisplay.buildDisplayData(
            points = (1L..15L).map { point(peer, it * minute, 5f) } +
                point(peer, 15L * minute + 30_000L, 5.2f),
            selectedPeerIds = listOf(peer),
            sensorViewModes = emptyMap(),
            primarySensorId = "main"
        )
        val rows = MultiSensorDisplay.recentRows(data, listOf("main", peer))
        assertEquals(10, rows.size)
        assertTrue(rows.all { it.single().point.sensorSerial == peer })
        assertEquals(15L * minute + 30_000L, rows.first().single().point.timestamp)
        assertEquals(6L * minute, rows.last().single().point.timestamp)
        assertTrue(MultiSensorDisplay.recentRows(data, listOf("main")).isEmpty())
    }

    @Test
    fun recentDeltaUsesItsOriginatingSeriesForNullAndAliasedSerials() {
        val minute = 60_000L
        val main = PeerSensorSeries("main", 0, 0, listOf(point("main", minute, 100f)))
        val peer = PeerSensorSeries("logical-peer", 0, 0, listOf(
            point("old-spelling", minute, 120f),
            point("old-spelling", 6 * minute, 130f).copy(sensorSerial = null),
        ))
        val display = MultiSensorDisplayData(listOf(peer), emptyMap(), primarySeries = main)
        val rows = MultiSensorDisplay.recentRows(display, listOf("main", "logical-peer"))
        val lead = rows.first().first()
        assertTrue(lead.series === peer)
        assertEquals(null, lead.point.sensorSerial)
        assertEquals("+10", lead.delta(isMmol = false, intervalMinutes = 5)?.text)
        assertTrue(rows.last().first().series === main)
    }

    @Test
    fun recentDeltaWithoutAnOlderPointNeverUsesAnotherSeries() {
        val minute = 60_000L
        val main = PeerSensorSeries("main", 0, 0, listOf(point("main", minute, 100f)))
        val peer = PeerSensorSeries("logical-peer", 0, 0, listOf(point("stored-peer", 6 * minute, 130f)))
        val display = MultiSensorDisplayData(listOf(peer), emptyMap(), primarySeries = main)
        val lead = MultiSensorDisplay.recentRows(display, listOf("main", "logical-peer")).first().first()
        assertEquals("stored-peer", lead.point.sensorSerial)
        assertEquals(null, lead.delta(isMmol = false, intervalMinutes = 5))
    }

    @Test
    fun unitConversionReusesUnchangedRowsWithoutDroppingInteriorCorrectionsOrBackfill() {
        val old = listOf(
            point("main", 60_000L, 100f),
            point("peer", 120_000L, 115f),
            point("main", 180_000L, 120f),
        )
        val oldDisplay = old.inDisplayUnit("mmol/L")
        val interior = old[1].copy(value = 125f)
        val recovered = point("peer", 150_000L, 130f)
        val after = listOf(old[0], interior, recovered, old[2])
        val updated = updateSelectedSensorHistory(old, oldDisplay, after, "mmol/L", "main")
        assertEquals(after.inDisplayUnit("mmol/L"), updated.points)
        assertSame(oldDisplay.first(), updated.points.first())
        assertSame(oldDisplay.last(), updated.points.last())
        assertFalse(updated.sameMinutePrimaryAppend)

        val appended = after + point("main", 195_000L, 122f)
        val next = updateSelectedSensorHistory(after, updated.points, appended, "mmol/L", "main")
        assertTrue(next.sameMinutePrimaryAppend)
        assertEquals(appended.inDisplayUnit("mmol/L"), next.points)
        assertSame(updated.points.last(), next.points[after.lastIndex])
        assertFalse(updateSelectedSensorHistory(
            after, updated.points, after + point("peer", 195_000L, 123f), "mmol/L", "main",
        ).sameMinutePrimaryAppend)
    }

    @Test
    fun bucketLookupKeepsLatestReadingPerSensorPerMinuteBucket() {
        val timestamp = 1_800_000L
        val data = MultiSensorDisplay.buildDisplayData(
            points = listOf(
                point(sensor = "peer-a", timestamp = timestamp + 5_000L, value = 6.1f),
                point(sensor = "peer-a", timestamp = timestamp + 50_000L, value = 6.4f),
                point(sensor = "peer-b", timestamp = timestamp + 10_000L, value = 5.7f),
            ),
            selectedPeerIds = listOf("peer-a", "peer-b"),
            sensorViewModes = emptyMap()
        )

        val peers = data.peersAt(timestamp)

        assertEquals(listOf("peer-a", "peer-b"), peers.map { it.sensorSerial })
        assertEquals(6.4f, peers[0].value)
    }

    @Test
    fun bucketLookupOrdersPeersBySelectionOrder() {
        val timestamp = 2_400_000L
        val data = MultiSensorDisplay.buildDisplayData(
            points = listOf(
                point(sensor = "peer-b", timestamp = timestamp + 10_000L, value = 4.1f),
                point(sensor = "peer-a", timestamp = timestamp + 20_000L, value = 4.8f),
            ),
            selectedPeerIds = listOf("peer-a", "peer-b"),
            sensorViewModes = emptyMap()
        )

        assertEquals(listOf("peer-a", "peer-b"), data.peersAt(timestamp).map { it.sensorSerial })
    }

    @Test
    fun buildDisplayDataDropsSensorsOutsideSelection() {
        val timestamp = 3_000_000L
        val data = MultiSensorDisplay.buildDisplayData(
            points = listOf(
                point(sensor = "main", timestamp = timestamp + 15_000L, value = 4.8f),
                point(sensor = "peer-a", timestamp = timestamp + 20_000L, value = 5.1f)
            ),
            selectedPeerIds = listOf("peer-a"),
            sensorViewModes = emptyMap()
        )

        assertEquals(listOf("peer-a"), data.series.map { it.sensorId })
        assertEquals(listOf("peer-a"), data.peersAt(timestamp).map { it.sensorSerial })
    }

    @Test
    fun selectedPeerColorsResolvePaletteCollisions() {
        val libreSerial = "46HU804EBJ4"
        val iCanSerial = "X-2222268X25"
        assertEquals(SensorVisuals.colorIndex(libreSerial), SensorVisuals.colorIndex(iCanSerial))

        val colors = SensorVisuals.distinctColorArgbs(listOf(libreSerial, iCanSerial))
        val colorMap = SensorVisuals.distinctColorArgbMap(listOf(libreSerial, iCanSerial))

        assertEquals(SensorVisuals.colorArgb(libreSerial), colors[0])
        assertNotEquals(colors[0], colors[1])
        assertEquals(colors[0], colorMap[libreSerial])
        assertEquals(colors[1], colorMap[iCanSerial])
    }

    @Test
    fun buildDisplayDataUsesFullSelectedOrderForPeerColors() {
        val timestamp = 3_600_000L
        val primarySerial = "X-2222268X25"
        val peerSerial = "46HU804EBJ4"
        assertEquals(SensorVisuals.colorArgb(primarySerial), SensorVisuals.colorArgb(peerSerial))

        val data = MultiSensorDisplay.buildDisplayData(
            points = listOf(
                point(sensor = peerSerial, timestamp = timestamp + 5_000L, value = 3.1f),
            ),
            selectedPeerIds = listOf(peerSerial),
            sensorViewModes = emptyMap(),
            selectedSensorIdsForColors = listOf(primarySerial, peerSerial)
        )

        assertEquals(listOf(peerSerial), data.series.map { it.sensorId })
        assertEquals(
            SensorVisuals.colorArgbForSelected(peerSerial, listOf(primarySerial, peerSerial)),
            data.series.single().colorArgb
        )
        // The two share a slot, so one is bumped — but which one is a property of
        // the pair, not of who is main today. Swapping the selection order must
        // give the peer the same colour it had.
        assertEquals(
            data.series.single().colorArgb,
            SensorVisuals.colorArgbForSelected(peerSerial, listOf(peerSerial, primarySerial))
        )
        assertNotEquals(
            SensorVisuals.colorArgbForSelected(primarySerial, listOf(primarySerial, peerSerial)),
            data.series.single().colorArgb
        )
    }

    @Test
    fun bucketLookupIgnoresOtherBuckets() {
        val requested = 4_200_000L
        val data = MultiSensorDisplay.buildDisplayData(
            points = listOf(
                point(sensor = "peer-a", timestamp = requested + 20_000L, value = 5.1f),
                point(sensor = "peer-b", timestamp = requested + 90_000L, value = 7.1f),
            ),
            selectedPeerIds = listOf("peer-a", "peer-b"),
            sensorViewModes = emptyMap()
        )

        val peers = data.peersAt(requested)

        assertEquals(listOf("peer-a"), peers.map { it.sensorSerial })
        assertTrue(peers.none { it.sensorSerial == "peer-b" })
    }

    @Test
    fun seriesPointsAreSortedAscendingAndCarryViewMode() {
        val timestamp = 5_400_000L
        val data = MultiSensorDisplay.buildDisplayData(
            points = listOf(
                point(sensor = "peer-a", timestamp = timestamp + 120_000L, value = 6.0f),
                point(sensor = "peer-a", timestamp = timestamp, value = 5.0f),
                point(sensor = "peer-a", timestamp = timestamp + 60_000L, value = 5.5f),
            ),
            selectedPeerIds = listOf("peer-a"),
            sensorViewModes = mapOf("peer-a" to 3)
        )

        val series = data.seriesFor("peer-a")!!
        assertEquals(3, series.viewMode)
        assertEquals(
            listOf(timestamp, timestamp + 60_000L, timestamp + 120_000L),
            series.points.map { it.timestamp }
        )
    }

    @Test
    fun recentWindowReturnsNewestFirstUpToTimestamp() {
        val base = 6_000_000L
        val ascending = (0 until 10).map { i ->
            point(sensor = "peer-a", timestamp = base + i * 60_000L, value = 5f + i)
        }

        val window = MultiSensorDisplay.recentWindow(
            pointsAscending = ascending,
            untilTimestamp = base + 4 * 60_000L,
            count = 3
        )

        assertEquals(
            listOf(base + 4 * 60_000L, base + 3 * 60_000L, base + 2 * 60_000L),
            window.map { it.timestamp }
        )
    }

    @Test
    fun recentWindowEmptyWhenAllPointsAreNewer() {
        val base = 7_000_000L
        val ascending = listOf(
            point(sensor = "peer-a", timestamp = base + 60_000L, value = 5f),
            point(sensor = "peer-a", timestamp = base + 120_000L, value = 6f),
        )

        assertTrue(
            MultiSensorDisplay.recentWindow(
                pointsAscending = ascending,
                untilTimestamp = base,
                count = 5
            ).isEmpty()
        )
    }

    private fun point(sensor: String, timestamp: Long, value: Float): GlucosePoint =
        GlucosePoint(
            value = value,
            time = "",
            timestamp = timestamp,
            rawValue = value,
            rate = null,
            sensorSerial = sensor
        )
}
