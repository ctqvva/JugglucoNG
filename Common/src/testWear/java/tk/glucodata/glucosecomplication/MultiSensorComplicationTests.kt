package tk.glucodata.glucosecomplication

import org.junit.Assert.*
import org.junit.Test
import tk.glucodata.CurrentDisplaySource

class MultiSensorComplicationTests {
    private val now = 1_000_000L
    private val measured = CurrentDisplaySource.MEASURED
    private fun reading(sensor: String, time: Long = now, value: Float = 101f, rate: Float = 0f) =
        GlucoseComplicationData.Reading(value, value.toString(), false, time, rate, 0, sensor)

    @Test fun cappedHeaderSummaryNeverExposesUnrenderedReadingsPastTheirDeadlines() {
        val values = (1..5).map { MultiSensorValue("$it", reading("$it", value = 100f + it), 0,
            expiresAt = now + it) }
        val (text, description) = multiSensorSummary(values, false, 3) { it.sensorId }
        assertEquals("101.0 · 102.0 · 103.0 · +2", text)
        assertEquals("1: 101.0; 2: 102.0; 3: 103.0 · +2", description)
        val after = multiSensorSummary(multiSensorAt(values, now + 2), false, 3) { it.sensorId }
        assertEquals("— · — · 103.0 · +2", after.first)
        assertEquals("1: —; 2: —; 3: 103.0 · +2", after.second)
        val unlimited = multiSensorSummary(values, false, Int.MAX_VALUE) { it.sensorId }
        assertEquals(multiSensorText(values, false), unlimited.first)
        assertEquals("1: 101.0; 2: 102.0; 3: 103.0; 4: 104.0; 5: 105.0", unlimited.second)
    }

    @Test fun bundledFaceHasPersistentMissingDefaultAndOnlyFreshIntervals() {
        val values = (1..4).map {
            MultiSensorValue("$it", reading("$it"), 0, expiresAt = now + it * 60_000L)
        }
        val timeline = bundledFaceTimeline(values, now, 3)
        assertEquals(listOf(now to now + 60_000L, now + 60_000L to now + 120_000L,
            now + 120_000L to now + 180_000L), timeline.intervals)
        assertTrue(timeline.missing.all { it.reading == null && it.expiresAt == null })
        assertEquals(values.map { it.sensorId }, timeline.missing.map { it.sensorId })
        val expired = bundledFaceTimeline(values, now + 180_000L, 3)
        assertTrue(expired.intervals.isEmpty())
        val description = multiSensorSummary(timeline.missing, true, 3, "No value") { it.sensorId }
        assertEquals("1: No value; 2: No value; 3: No value · +1", description.second)
    }

    @Test fun resolvesEachSensorInSelectionOrder() {
        val calls = mutableListOf<String>()
        val values = multiSensorValues(listOf("second", "first"), mapOf("second" to 42), now, 60_000L) {
            calls.add(it); reading(it)
        }
        assertEquals(listOf("second", "first"), calls)
        assertEquals(calls, values.map { it.sensorId })
        assertEquals(42, values.first().colorArgb)
        assertTrue(values.all { it.reading != null })
    }

    @Test fun stalePrimaryRetainsItsSlotBesideFreshPeer() {
        val values = multiSensorValues(listOf("primary", "peer"), emptyMap(), now, 60_000L) {
            reading(it, if (it == "primary") now - 60_000L else now)
        }
        assertNull(values.first().reading)
        assertNotNull(values.last().reading)
        assertEquals("— · 101.0", multiSensorText(values, false))
    }

    @Test fun rejectsFutureInvalidAndWrongSensorReadings() {
        val supplied = mapOf(
            "future" to reading("future", now + MULTI_SENSOR_CLOCK_SKEW_MS + 1),
            "invalid" to reading("invalid", value = Float.NaN),
            "wrong" to reading("another"),
            "zero" to reading("zero", value = 0f),
            "unknown" to reading("unknown").copy(sensorId = null),
        )
        val values = multiSensorValues(supplied.keys.toList(), emptyMap(), now, 60_000L) { supplied[it] }
        assertTrue(values.all { it.reading == null })
    }

    @Test fun keepsMissingPeerAndDoesNotDuplicatePrimary() {
        val values = multiSensorValues(listOf("primary", "missing"), emptyMap(), now, 60_000L) {
            if (it == "primary") reading(it) else null
        }
        assertEquals("101.0 · —", multiSensorText(values, false))
    }

    @Test fun arrowAlternativeUsesEachSensorsOwnRateAndOmitsUnknownRate() {
        val values = listOf(
            MultiSensorValue("first", reading("first", rate = 3f), 0),
            MultiSensorValue("second", reading("second", rate = -1.5f), 0),
            MultiSensorValue("unknown", reading("unknown", rate = Float.NaN), 0),
        )
        assertEquals("101.0↑↑ · 101.0↓ · 101.0", multiSensorText(values, true))
        assertEquals("101.0 · 101.0 · 101.0", multiSensorText(values, false))
    }

    @Test fun slowDriftIsFlatLikeTheSharedArrowRenderer() {
        val values = listOf(MultiSensorValue("first", reading("first", rate = 0.4f), 0))
        assertEquals("101.0→", multiSensorText(values, true))
    }

    @Test fun mmolTextIsNotConvertedAgain() {
        val mmol = GlucoseComplicationData.Reading(5.6f, "5,6", true, now, 0f, 0, "first")
        assertEquals("5,6", multiSensorText(listOf(MultiSensorValue("first", mmol, 0)), false))
    }
    @Test fun smallPhoneClockSkewDoesNotBlankJustArrivedValue() {
        val values = multiSensorValues(listOf("primary", "peer"), emptyMap(), now, 60_000L) {
            reading(it, if (it == "primary") now + 2_000L else now - 20_000L)
        }
        assertTrue(values.all { it.reading != null })
        // The small future allowance must not extend maximum display age.
        assertEquals(listOf(now + 40_000L, now + 60_000L), multiSensorDeadlines(values))
    }

    @Test fun eachLaneExpiresIndependentlyAndNeverMovesSlots() {
        val values = multiSensorValues(listOf("primary", "peer"), emptyMap(), now, 60_000L) {
            reading(it, if (it == "primary") now - 40_000L else now - 5_000L)
        }
        val deadlines = multiSensorDeadlines(values)
        assertEquals(listOf(now + 20_000L, now + 55_000L), deadlines)
        val afterPrimary = multiSensorAt(values, deadlines.first())
        assertNull(afterPrimary.first().reading)
        assertNotNull(afterPrimary.last().reading)
        assertEquals(listOf("primary", "peer"), afterPrimary.map { it.sensorId })
        assertTrue(multiSensorAt(values, deadlines.last()).all { it.reading == null })
    }

    @Test fun futureSkewedSampleKeepsItsFirstDeadlineAcrossRefreshAndReResolution() {
        val cache = MultiSensorReadingCache()
        val ids = listOf("primary")
        val modes = mapOf("primary" to 0)
        val sample = reading("primary", now + MULTI_SENSOR_CLOCK_SKEW_MS)
        fun refresh(at: Long, resolved: GlucoseComplicationData.Reading?, smoothing: CurrentDisplaySource.SmoothingMode = measured) =
            cache.values(ids, emptyMap(), at, 60_000L, false, modes, mapOf("primary" to resolved), smoothing)
        val first = refresh(now, sample)
        val deadline = now + 60_000L
        assertEquals(listOf(deadline), multiSensorDeadlines(first))
        val retained = refresh(now + 6_000L, null)
        assertEquals(listOf(deadline), multiSensorDeadlines(retained))
        assertNull(multiSensorAt(retained, deadline).single().reading)
        // Re-resolving the same measurement, even under a new display mode,
        // must not extend or resurrect its expired complication.
        val changed = CurrentDisplaySource.SmoothingMode(true, 5, true)
        assertEquals(listOf(deadline), multiSensorDeadlines(refresh(now + 7_000L, sample, changed)))
        assertNull(refresh(deadline, sample, changed).single().reading)
        assertNull(refresh(deadline + 1_000L, sample, changed).single().reading)
        val next = reading("primary", deadline + 1_000L)
        assertEquals(listOf(deadline + 61_000L), multiSensorDeadlines(refresh(deadline + 1_000L, next, changed)))
    }

    @Test fun transientPeerLookupDoesNotDropFreshPreviousReading() {
        val cache = MultiSensorReadingCache()
        val ids = listOf("primary", "peer")
        val modes = ids.associateWith { 0 }
        cache.values(ids, emptyMap(), now, 60_000L, false, modes, ids.associateWith { reading(it, now - 20_000L) }, measured)
        val values = cache.values(ids, emptyMap(), now + 1, 60_000L, false, modes,
            mapOf("primary" to reading("primary", now), "peer" to reading("primary", now)), measured)
        assertEquals(listOf(now, now - 20_000L), values.map { it.reading?.timeMillis })
        val expired = cache.values(ids, emptyMap(), now + 40_000L, 60_000L, false, modes, emptyMap(), measured)
        assertNotNull(expired.first().reading)
        assertNull(expired.last().reading)
    }

    @Test fun cachedValuesNeverCrossSelectionModeOrUnitChanges() {
        val cache = MultiSensorReadingCache()
        val ids = listOf("primary", "peer")
        val modes = ids.associateWith { 0 }
        fun refresh(selected: List<String>, viewModes: Map<String, Int>, mmol: Boolean = false) =
            cache.values(selected, emptyMap(), now, 60_000L, mmol, viewModes, emptyMap(), measured)
        cache.values(ids, emptyMap(), now, 60_000L, false, modes, ids.associateWith { reading(it) }, measured)
        assertNull(refresh(ids, modes + ("peer" to 1)).last().reading)
        assertNull(refresh(ids, modes, mmol = true).first().reading)
        cache.values(ids, emptyMap(), now, 60_000L, false, modes, ids.associateWith { reading(it) }, measured)
        refresh(listOf("primary"), modes)
        assertNull(refresh(ids, modes).last().reading)
    }

    @Test fun currentSmoothingAndFewerReadingsChangeReplacesNewerCachedValue() {
        val cache = MultiSensorReadingCache()
        val ids = listOf("primary", "peer")
        val modes = ids.associateWith { 0 }
        cache.values(ids, emptyMap(), now, 60_000L, false, modes,
            ids.associateWith { reading(it) }, measured)
        val collapsed = CurrentDisplaySource.SmoothingMode(true, 5, true)
        val earlierBucket = reading("primary", now - 30_000L, value = 98f)
        val after = cache.values(ids, emptyMap(), now + 1, 60_000L, false, modes,
            mapOf("primary" to earlierBucket, "peer" to null), collapsed)
        assertEquals(earlierBucket, after.first().reading)
        // The old uncollapsed peer is not retained through a failed lookup.
        assertNull(after.last().reading)
        val repeated = cache.values(ids, emptyMap(), now + 2, 60_000L, false, modes,
            emptyMap(), collapsed)
        assertEquals(earlierBucket, repeated.first().reading)
    }

    @Test fun canonicalColorKeepsItsTintForNativeAlias() {
        val alias = "TESTABC1234"
        val canonical = "X-TESTABC1234"
        val color = 0xffe57373.toInt()
        val values = multiSensorValues(listOf("primary", alias), mapOf(canonical to color), now, 60_000L) {
            reading(it)
        }
        assertEquals(color, values.last().colorArgb)
        val points = listOf(tk.glucodata.GlucosePoint(now - 60_000L, 100f, 100f),
            tk.glucodata.GlucosePoint(now, 102f, 102f))
        val expected = ComplicationRenderer.selectedSparkSeries(listOf("primary", canonical), mapOf(canonical to color)) { points }
        val actual = ComplicationRenderer.selectedSparkSeries(listOf("primary", alias), mapOf(canonical to color)) { points }
        assertEquals(expected.last().peerColor, actual.last().peerColor)
    }

    @Test fun selectedSparkSeriesPreservesIndependentPointsAndOriginalPeerColor() {
        val primary = listOf(tk.glucodata.GlucosePoint(now - 60_000L, 100f, 100f), tk.glucodata.GlucosePoint(now, 102f, 102f))
        val peer = listOf(tk.glucodata.GlucosePoint(now - 60_000L, 140f, 140f), tk.glucodata.GlucosePoint(now, 145f, 145f))
        val ids = listOf("primary", "peer")
        val calls = mutableListOf<String>()
        val series = ComplicationRenderer.selectedSparkSeries(ids, mapOf("peer" to 0xffe57373.toInt())) {
            calls.add(it)
            if (it == "primary") primary else peer
        }
        assertEquals(ids, calls)
        assertEquals(listOf(primary, peer), series.map { it.points })
        assertNull(series.first().peerColor)
        assertNotNull(series.last().peerColor)
        val peerOnly = ComplicationRenderer.selectedSparkSeries(ids, mapOf("peer" to 0xffe57373.toInt())) {
            if (it == "primary") emptyList() else peer
        }
        assertEquals(series.last(), peerOnly.single())
        assertTrue(ComplicationRenderer.canRenderSparkSeries(series, requirePrimary = true))
        assertTrue(ComplicationRenderer.canRenderSparkSeries(peerOnly, requirePrimary = false))
        assertFalse(ComplicationRenderer.canRenderSparkSeries(peerOnly, requirePrimary = true))
    }
}
