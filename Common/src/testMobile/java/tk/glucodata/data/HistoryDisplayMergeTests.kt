package tk.glucodata.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.GlucosePoint
import tk.glucodata.GlucoseReadingSource
import tk.glucodata.chart.HistoryChartModelBuilder
import tk.glucodata.chart.MainSensorOwnership
import tk.glucodata.ui.sensorLabels

class HistoryDisplayMergeTests {
    private companion object {
        const val HOUR_MS = 60L * 60L * 1000L
        const val MINUTE_MS = 60L * 1000L
    }

    @Test
    fun chronologicalMultiSensorMergeMatchesUnorderedBucketCollapse() {
        val readings = (0 until 1_000).flatMap { minute ->
            val timestamp = (minute + 1L) * MINUTE_MS
            listOf(
                reading(minute * 4L + 1, timestamp, "sensor-old", 110f, 105f),
                reading(minute * 4L + 2, timestamp, "sensor-new", 120f, 115f),
                // Later timestamp wins by id; sorting winners within the minute
                // must move this sensor after the other sensor's earlier reading.
                reading(minute * 4L + 3, timestamp + 30_000L, "sensor-old", 111f, 106f),
                reading(minute * 4L + 4, timestamp + 40_000L, "sensor-new", 0f, 115f),
            )
        }
        // Reverse whole minute groups, not the rows inside each group. This
        // forces the unordered fallback while preserving the original tie order.
        val unordered = readings.chunked(4).asReversed().flatten()
        for (preferred in listOf(null, "sensor-old", "sensor-new")) {
            assertEquals(
                HistoryDisplayMerge.mergeReadings(unordered, preferred),
                HistoryDisplayMerge.mergeReadings(readings, preferred),
            )
        }
    }

    @Test
    fun mergeReadings_keepsOlderNonConflictingRowsAndPrefersCurrentSensorOnConflict() {
        val merged = HistoryDisplayMerge.mergeReadings(
            readings = listOf(
                reading(id = 1, timestamp = 1 * HOUR_MS, sensorSerial = "sensor-old", value = 100f, rawValue = 95f),
                reading(id = 2, timestamp = 2 * HOUR_MS, sensorSerial = "sensor-old", value = 110f, rawValue = 104f),
                reading(id = 3, timestamp = 2 * HOUR_MS, sensorSerial = "sensor-new", value = 111f, rawValue = 105f),
                reading(id = 4, timestamp = 3 * HOUR_MS, sensorSerial = "sensor-new", value = 120f, rawValue = 114f)
            ),
            preferredSerial = "sensor-new"
        )

        assertEquals(listOf(1 * HOUR_MS, 2 * HOUR_MS, 3 * HOUR_MS), merged.map { it.timestamp })
        assertEquals(listOf("sensor-old", "sensor-new", "sensor-new"), merged.map { it.sensorSerial })
    }

    @Test
    fun mergeReadings_withoutPreferredSensorChoosesRicherReadingForSameTimestamp() {
        val merged = HistoryDisplayMerge.mergeReadings(
            readings = listOf(
                reading(id = 1, timestamp = 2 * HOUR_MS, sensorSerial = "sensor-a", value = 110f, rawValue = 0f),
                reading(id = 2, timestamp = 2 * HOUR_MS, sensorSerial = "sensor-b", value = 0f, rawValue = 108f),
                reading(id = 3, timestamp = 2 * HOUR_MS, sensorSerial = "sensor-c", value = 111f, rawValue = 109f)
            ),
            preferredSerial = null
        )

        assertEquals(1, merged.size)
        assertEquals("sensor-c", merged.single().sensorSerial)
        assertEquals(111f, merged.single().value, 0.001f)
    }

    @Test
    fun mergeReadings_dropsOverlappingOlderSensorRangeWhenPreferredSensorHasCoverage() {
        val merged = HistoryDisplayMerge.mergeReadings(
            readings = listOf(
                reading(id = 1, timestamp = 1 * HOUR_MS, sensorSerial = "sensor-old", value = 100f, rawValue = 95f),
                reading(id = 2, timestamp = 2 * HOUR_MS + 42 * MINUTE_MS, sensorSerial = "sensor-old", value = 101f, rawValue = 96f),
                reading(id = 3, timestamp = 2 * HOUR_MS + 58 * MINUTE_MS, sensorSerial = "sensor-old", value = 102f, rawValue = 97f),
                reading(id = 4, timestamp = 2 * HOUR_MS + 40 * MINUTE_MS, sensorSerial = "sensor-new", value = 120f, rawValue = 115f),
                reading(id = 5, timestamp = 2 * HOUR_MS + 50 * MINUTE_MS, sensorSerial = "sensor-new", value = 121f, rawValue = 116f),
                reading(id = 6, timestamp = 3 * HOUR_MS, sensorSerial = "sensor-new", value = 122f, rawValue = 117f)
            ).sortedBy { it.timestamp },
            preferredSerial = "sensor-new"
        )

        assertEquals(
            listOf(
                1 * HOUR_MS,
                2 * HOUR_MS + 40 * MINUTE_MS,
                2 * HOUR_MS + 50 * MINUTE_MS,
                3 * HOUR_MS
            ),
            merged.map { it.timestamp }
        )
        assertEquals(
            listOf("sensor-old", "sensor-new", "sensor-new", "sensor-new"),
            merged.map { it.sensorSerial }
        )
    }

    @Test
    fun mergeReadings_keepsOlderRowsAcrossLargePreferredSensorGap() {
        val merged = HistoryDisplayMerge.mergeReadings(
            readings = listOf(
                reading(id = 1, timestamp = 1 * HOUR_MS, sensorSerial = "sensor-old", value = 100f, rawValue = 95f),
                reading(id = 2, timestamp = 2 * HOUR_MS, sensorSerial = "sensor-new", value = 120f, rawValue = 115f),
                reading(id = 3, timestamp = 3 * HOUR_MS, sensorSerial = "sensor-old", value = 101f, rawValue = 96f),
                reading(id = 4, timestamp = 4 * HOUR_MS, sensorSerial = "sensor-new", value = 121f, rawValue = 116f)
            ).sortedBy { it.timestamp },
            preferredSerial = "sensor-new"
        )

        assertEquals(
            listOf(1 * HOUR_MS, 2 * HOUR_MS, 3 * HOUR_MS, 4 * HOUR_MS),
            merged.map { it.timestamp }
        )
        assertEquals(
            listOf("sensor-old", "sensor-new", "sensor-old", "sensor-new"),
            merged.map { it.sensorSerial }
        )
    }

    @Test
    fun mergeReadings_collapsesNativeLongAndShortAliasesInSameMinute() {
        val merged = HistoryDisplayMerge.mergeReadings(
            readings = listOf(
                reading(id = 1, timestamp = 3 * HOUR_MS + 27 * MINUTE_MS, sensorSerial = "240601YL08230BFY", value = 110f, rawValue = 50f),
                reading(id = 2, timestamp = 3 * HOUR_MS + 27 * MINUTE_MS + 15_000L, sensorSerial = "1YL08230BFY", value = 111f, rawValue = 51f),
                reading(id = 3, timestamp = 3 * HOUR_MS + 28 * MINUTE_MS, sensorSerial = "1YL08230BFY", value = 112f, rawValue = 52f)
            ),
            preferredSerial = "1YL08230BFY"
        )

        assertEquals(
            listOf(3 * HOUR_MS + 27 * MINUTE_MS + 15_000L, 3 * HOUR_MS + 28 * MINUTE_MS),
            merged.map { it.timestamp }
        )
        assertEquals(listOf("1YL08230BFY", "1YL08230BFY"), merged.map { it.sensorSerial })
    }

    @Test
    fun mergeReadings_collapsesSameSensorRowsInSameMinute() {
        val merged = HistoryDisplayMerge.mergeReadings(
            readings = listOf(
                reading(id = 1, timestamp = 8 * HOUR_MS + 39 * MINUTE_MS + 1_000L, sensorSerial = "F0FD4509C7C2", value = 63f, rawValue = 13f),
                reading(id = 2, timestamp = 8 * HOUR_MS + 39 * MINUTE_MS + 34_000L, sensorSerial = "F0FD4509C7C2", value = 64f, rawValue = 13f),
                reading(id = 3, timestamp = 8 * HOUR_MS + 42 * MINUTE_MS + 34_000L, sensorSerial = "F0FD4509C7C2", value = 65f, rawValue = 14f)
            ),
            preferredSerial = "F0FD4509C7C2"
        )

        assertEquals(
            listOf(
                8 * HOUR_MS + 39 * MINUTE_MS + 34_000L,
                8 * HOUR_MS + 42 * MINUTE_MS + 34_000L
            ),
            merged.map { it.timestamp }
        )
        assertEquals(listOf(64f, 65f), merged.map { it.value })
    }

    @Test
    fun mergeReadings_reusesSingleSensorRowsWhenMinuteBucketsAreUnique() {
        val readings = listOf(
            reading(id = 1, timestamp = 8 * HOUR_MS + 35 * MINUTE_MS, sensorSerial = "F0FD4509C7C2", value = 63f, rawValue = 13f),
            reading(id = 2, timestamp = 8 * HOUR_MS + 40 * MINUTE_MS, sensorSerial = "F0FD4509C7C2", value = 64f, rawValue = 13f),
            reading(id = 3, timestamp = 8 * HOUR_MS + 45 * MINUTE_MS, sensorSerial = "F0FD4509C7C2", value = 65f, rawValue = 14f)
        )

        assertSame(readings, HistoryDisplayMerge.mergeReadings(readings, preferredSerial = "F0FD4509C7C2"))
    }

    @Test
    fun mergeReadings_keepsImportedRowsAndPrefersLiveSensorOnOverlap() {
        val merged = HistoryDisplayMerge.mergeReadings(
            readings = listOf(
                reading(id = 1, timestamp = 1 * HOUR_MS, sensorSerial = HistoryRepository.IMPORTED_SENSOR_SERIAL, value = 100f, rawValue = 90f),
                reading(id = 2, timestamp = 2 * HOUR_MS, sensorSerial = HistoryRepository.IMPORTED_SENSOR_SERIAL, value = 101f, rawValue = 91f),
                reading(id = 3, timestamp = 2 * HOUR_MS, sensorSerial = "sensor-new", value = 120f, rawValue = 110f),
                reading(id = 4, timestamp = 3 * HOUR_MS, sensorSerial = "sensor-new", value = 121f, rawValue = 111f)
            ),
            preferredSerial = "sensor-new"
        )

        assertEquals(listOf(1 * HOUR_MS, 2 * HOUR_MS, 3 * HOUR_MS), merged.map { it.timestamp })
        assertEquals(
            listOf(HistoryRepository.IMPORTED_SENSOR_SERIAL, "sensor-new", "sensor-new"),
            merged.map { it.sensorSerial }
        )
    }

    @Test
    fun mergeReadings_keepsImportedRowsInsidePreferredCoverageWhenTheyFillGaps() {
        val merged = HistoryDisplayMerge.mergeReadings(
            readings = listOf(
                reading(id = 1, timestamp = 1 * HOUR_MS, sensorSerial = "sensor-new", value = 120f, rawValue = 110f),
                reading(id = 2, timestamp = 1 * HOUR_MS + 5 * MINUTE_MS, sensorSerial = HistoryRepository.IMPORTED_SENSOR_SERIAL, value = 101f, rawValue = 91f),
                reading(id = 3, timestamp = 1 * HOUR_MS + 10 * MINUTE_MS, sensorSerial = "sensor-new", value = 121f, rawValue = 111f),
                reading(id = 4, timestamp = 1 * HOUR_MS + 10 * MINUTE_MS + 20_000L, sensorSerial = HistoryRepository.IMPORTED_SENSOR_SERIAL, value = 102f, rawValue = 92f),
                reading(id = 5, timestamp = 1 * HOUR_MS + 20 * MINUTE_MS, sensorSerial = "sensor-new", value = 122f, rawValue = 112f)
            ).sortedBy { it.timestamp },
            preferredSerial = "sensor-new"
        )

        assertEquals(
            listOf(
                1 * HOUR_MS,
                1 * HOUR_MS + 5 * MINUTE_MS,
                1 * HOUR_MS + 10 * MINUTE_MS,
                1 * HOUR_MS + 20 * MINUTE_MS
            ),
            merged.map { it.timestamp }
        )
        assertEquals(
            listOf(
                "sensor-new",
                HistoryRepository.IMPORTED_SENSOR_SERIAL,
                "sensor-new",
                "sensor-new"
            ),
            merged.map { it.sensorSerial }
        )
    }

    /**
     * The 2026-08-30 shape: the live sensor drops sixteen minutes on a link that never went
     * down, a second sensor streams straight through the hole half a mmol lower, and the
     * chart's gap rule would have bridged sixteen minutes without comment. Handing the middle
     * of it to the other sensor turned one invisible dropout into two visible holes with a
     * fragment between them.
     */
    @Test
    fun mergeReadings_doesNotLetAnotherSensorFillAGapTheChartWouldBridge() {
        val readings = ArrayList<HistoryReading>()
        var id = 1L
        // Preferred sensor: a reading a minute, with 12:11..12:25 missing.
        for (minute in 0..10) {
            readings += reading(id++, minute * MINUTE_MS, "sensor-live", 100f, 95f)
        }
        for (minute in 26..40) {
            readings += reading(id++, minute * MINUTE_MS, "sensor-live", 105f, 100f)
        }
        // Another sensor streaming throughout, reading lower.
        for (minute in 0..40) {
            readings += reading(id++, minute * MINUTE_MS + 30_000L, "sensor-other", 80f, 76f)
        }

        val merged = HistoryDisplayMerge.mergeReadings(
            readings = readings.sortedBy { it.timestamp },
            preferredSerial = "sensor-live"
        )

        assertEquals(emptyList<String>(), merged.map { it.sensorSerial }.filter { it != "sensor-live" })
    }

    /**
     * The other half of the same rule: a hole the chart *would* draw as a hole is exactly where
     * another sensor's data is worth having. Suppressing it there would trade one wrong picture
     * for another.
     */
    @Test
    fun mergeReadings_stillLetsAnotherSensorOwnAGenuineOutage() {
        val readings = ArrayList<HistoryReading>()
        var id = 1L
        for (minute in 0..10) {
            readings += reading(id++, minute * MINUTE_MS, "sensor-live", 100f, 95f)
        }
        for (minute in 55..70) {
            readings += reading(id++, minute * MINUTE_MS, "sensor-live", 105f, 100f)
        }
        for (minute in 0..70) {
            readings += reading(id++, minute * MINUTE_MS + 30_000L, "sensor-other", 80f, 76f)
        }

        val merged = HistoryDisplayMerge.mergeReadings(
            readings = readings.sortedBy { it.timestamp },
            preferredSerial = "sensor-live"
        )

        val filler = merged.filter { it.sensorSerial == "sensor-other" }
        assertNotEquals(emptyList<HistoryReading>(), filler)
        // Only the middle of the outage — the edges stay with the sensor that owns them.
        assertTrue(filler.all { it.timestamp > 27 * MINUTE_MS && it.timestamp < 38 * MINUTE_MS })
    }

    @Test
    fun mergeReadings_keepsFirstDeliveryWhenNightscoutBecomesPreferred() {
        val clone = reading(
            id = 20,
            timestamp = 5 * HOUR_MS,
            sensorSerial = "physical-sensor",
            value = 112f,
            rawValue = 111f,
            source = GlucoseReadingSource.CLONE_TURN,
            firstStoredAt = 1_000L,
        )
        val nightscout = reading(
            id = 21,
            timestamp = 5 * HOUR_MS,
            sensorSerial = "NSF-TEST",
            value = 112f,
            rawValue = 112f,
            source = GlucoseReadingSource.NIGHTSCOUT,
            firstStoredAt = 2_000L,
        )

        val clonePreferred = HistoryDisplayMerge.mergeReadings(
            listOf(clone, nightscout),
            preferredSerial = "physical-sensor",
        )
        val nightscoutPreferred = HistoryDisplayMerge.mergeReadings(
            listOf(clone, nightscout),
            preferredSerial = "NSF-TEST",
        )

        assertEquals(clone, clonePreferred.single())
        assertEquals(
            nightscout.copy(
                source = GlucoseReadingSource.CLONE_TURN,
                firstStoredAt = 1_000L,
            ),
            nightscoutPreferred.single(),
        )
        assertEquals(GlucoseReadingSource.CLONE_TURN, nightscoutPreferred.single().source)
        assertEquals("NSF-TEST", nightscoutPreferred.single().sensorSerial)
    }

    @Test
    fun mergeReadings_selectsThePreferredCopyWhenReplicatedValuesDisagree() {
        val clone = reading(
            id = 30,
            timestamp = 6 * HOUR_MS,
            sensorSerial = "physical-sensor",
            value = 112f,
            rawValue = 111f,
            source = GlucoseReadingSource.CLONE_LOCAL_ICE,
            firstStoredAt = 1_000L,
        )
        val nightscout = reading(
            id = 31,
            timestamp = 6 * HOUR_MS,
            sensorSerial = "NSF-TEST",
            value = 118f,
            rawValue = 118f,
            source = GlucoseReadingSource.NIGHTSCOUT,
            firstStoredAt = 2_000L,
        )

        val merged = HistoryDisplayMerge.mergeReadings(
            listOf(clone, nightscout),
            preferredSerial = "NSF-TEST",
        )

        assertEquals(nightscout, merged.single())
    }

    @Test
    fun mergeReadings_keepsAReplicaWinnerAcrossSmallTimestampSkew() {
        val clone = reading(
            id = 40,
            timestamp = 7 * HOUR_MS,
            sensorSerial = "physical-sensor",
            value = 121f,
            rawValue = 120f,
            source = GlucoseReadingSource.CLONE_LOCAL_ICE,
            firstStoredAt = 1_000L,
        )
        val nightscout = reading(
            id = 41,
            timestamp = 7 * HOUR_MS + 20_000L,
            sensorSerial = "NSF-TEST",
            value = 122f,
            rawValue = 122f,
            source = GlucoseReadingSource.NIGHTSCOUT,
            firstStoredAt = 2_000L,
        )

        assertEquals(
            clone,
            HistoryDisplayMerge.mergeReadings(listOf(clone, nightscout), "physical-sensor").single(),
        )
        assertEquals(
            nightscout.copy(
                source = GlucoseReadingSource.CLONE_LOCAL_ICE,
                firstStoredAt = 1_000L,
            ),
            HistoryDisplayMerge.mergeReadings(listOf(clone, nightscout), "NSF-TEST").single(),
        )
    }

    @Test
    fun mergeReadings_doesNotCollapseTwoIndependentPhysicalSensors() {
        val first = reading(
            id = 50,
            timestamp = 8 * HOUR_MS,
            sensorSerial = "physical-a",
            value = 133f,
            rawValue = 132f,
            firstStoredAt = 1_000L,
        )
        val second = reading(
            id = 51,
            timestamp = 8 * HOUR_MS,
            sensorSerial = "physical-b",
            value = 133f,
            rawValue = 132f,
            firstStoredAt = 2_000L,
        )

        assertEquals(
            first,
            HistoryDisplayMerge.mergeReadings(listOf(first, second), "physical-a").single(),
        )
        assertEquals(
            second,
            HistoryDisplayMerge.mergeReadings(listOf(first, second), "physical-b").single(),
        )
    }

    @Test
    fun mergeReadings_keepsMultiRowReplicaProvenanceUnderEitherPreference() {
        val cloneFirst = reading(
            id = 60,
            timestamp = 9 * HOUR_MS,
            sensorSerial = "physical-sensor",
            value = 140f,
            rawValue = 139f,
            source = GlucoseReadingSource.CLONE_TURN,
            firstStoredAt = 1_000L,
        )
        val nightscoutFirst = reading(
            id = 61,
            timestamp = 9 * HOUR_MS + 5 * MINUTE_MS,
            sensorSerial = "NSF-TEST",
            value = 145f,
            rawValue = 145f,
            source = GlucoseReadingSource.NIGHTSCOUT,
            firstStoredAt = 2_000L,
        )
        val copies = listOf(
            cloneFirst,
            reading(62, cloneFirst.timestamp, "NSF-TEST", 140f, 140f, GlucoseReadingSource.NIGHTSCOUT, 3_000L),
            nightscoutFirst,
            reading(63, nightscoutFirst.timestamp, "physical-sensor", 145f, 144f, GlucoseReadingSource.CLONE_TURN, 4_000L),
        ).sortedBy(HistoryReading::timestamp)

        val clonePreferred = HistoryDisplayMerge.mergeReadings(copies, "physical-sensor")
        val nightscoutPreferred = HistoryDisplayMerge.mergeReadings(copies, "NSF-TEST")

        assertEquals(listOf("physical-sensor", "physical-sensor"), clonePreferred.map(HistoryReading::sensorSerial))
        assertEquals(listOf("NSF-TEST", "NSF-TEST"), nightscoutPreferred.map(HistoryReading::sensorSerial))
        assertEquals(
            listOf(GlucoseReadingSource.CLONE_TURN, GlucoseReadingSource.NIGHTSCOUT),
            clonePreferred.map(HistoryReading::source),
        )
        assertEquals(
            listOf(GlucoseReadingSource.CLONE_TURN, GlucoseReadingSource.NIGHTSCOUT),
            nightscoutPreferred.map(HistoryReading::source),
        )
        assertEquals(listOf(1_000L, 2_000L), clonePreferred.map(HistoryReading::firstStoredAt))
        assertEquals(listOf(1_000L, 2_000L), nightscoutPreferred.map(HistoryReading::firstStoredAt))
    }

    /**
     * Reproduces the Clone + Nightscout follower chart fragmentation bug:
     * when Clone stalls briefly and Nightscout stores a minute first, later
     * Clone recovery must preserve Nightscout's first-delivery provenance
     * without switching `sensorSerial` to `NSF-*` (which previously broke the
     * preferred curve into gaps, dropped receiver-side calibration on isolated
     * dots, and stamped repeated sensor labels across the chart).
     */
    @Test
    fun mergeReadings_lateCloneRecoveryAfterNightscoutDoesNotFragmentChartOrRepeatLabels() {
        val start = 10 * HOUR_MS
        val nightscoutFirstMinutes = setOf(3, 4, 8, 12, 15, 19)
        val rows = ArrayList<HistoryReading>()
        var id = 1L
        for (minute in 0..24) {
            val ts = start + minute * MINUTE_MS + 26_000L
            val mgdl = 150f - minute * 0.5f
            val cloneArrival = if (minute in nightscoutFirstMinutes) ts + 90_000L else ts + 20_000L
            val nsArrival = ts + 60_000L
            rows += reading(
                id = id++,
                timestamp = ts,
                sensorSerial = "X-22222G3B78",
                value = mgdl,
                rawValue = mgdl - 3f,
                source = GlucoseReadingSource.CLONE_TURN,
                firstStoredAt = cloneArrival,
            )
            rows += reading(
                id = id++,
                timestamp = ts,
                sensorSerial = "NSF-69F7EF87EE21",
                value = mgdl,
                rawValue = mgdl,
                source = GlucoseReadingSource.NIGHTSCOUT,
                firstStoredAt = nsArrival,
            )
        }

        val merged = HistoryDisplayMerge.mergeReadings(
            readings = rows.sortedBy(HistoryReading::timestamp),
            preferredSerial = "X-22222G3B78",
        )

        assertEquals(25, merged.size)
        assertTrue(merged.all { it.sensorSerial == "X-22222G3B78" })
        // Raw values from the Clone row survive even on Nightscout-first minutes.
        assertTrue(merged.all { it.rawValue == it.value - 3f })
        // Delivery provenance stays honest per minute.
        for ((minute, row) in merged.withIndex()) {
            val expectedSource = if (minute in nightscoutFirstMinutes) {
                GlucoseReadingSource.NIGHTSCOUT
            } else {
                GlucoseReadingSource.CLONE_TURN
            }
            assertEquals("minute=$minute", expectedSource, row.source)
        }

        // Downstream chart model: one unbroken calibrated run and no repeated mid-span labels.
        val points = merged.map { row ->
            GlucosePoint(row.timestamp, row.value).apply {
                rawValue = row.rawValue
                sensorSerial = row.sensorSerial
            }
        }
        val calibration = HistoryChartModelBuilder.Calibration { raw, _, _, sensor ->
            if (sensor == "X-22222G3B78") raw - 5f else null
        }
        val model = HistoryChartModelBuilder.build(
            inputs = listOf(
                HistoryChartModelBuilder.SeriesInput("X-22222G3B78", true, 0, 0, points),
            ),
            ownership = MainSensorOwnership.NONE,
            calibration = calibration,
            hasCalibration = true,
        )
        val primaryRuns = model.series.single().runs
        assertEquals("preferred curve must stay one unbroken run", 1, primaryRuns.size)
        assertEquals(25, primaryRuns.single().points.size)
        assertTrue(
            primaryRuns.single().points.zip(merged).all { (pt, row) ->
                kotlin.math.abs((row.value - 5f) - pt.value) < 0.01f
            },
        )

        val labels = sensorLabels(model, liveIds = listOf("X-22222G3B78"))
        assertEquals("live single-sensor stream should produce only its initial start label", 1, labels.size)
        assertTrue(labels.single().start)
        assertEquals(merged.first().timestamp, labels.single().point.timestamp)
    }

    @Test
    fun mergeReadings_nonPreferredReplicaPairDoesNotBypassPreferredSensorCoverage() {
        val start = 11 * HOUR_MS
        val rows = ArrayList<HistoryReading>()
        var id = 1L
        for (minute in 0..10) {
            val ts = start + minute * MINUTE_MS + 26_000L
            rows += reading(
                id = id++,
                timestamp = ts,
                sensorSerial = "X-MAIN",
                value = 135f,
                rawValue = 132f,
                source = GlucoseReadingSource.CLONE_TURN,
                firstStoredAt = ts + 20_000L,
            )
        }
        // Two non-preferred sensors (another Clone sensor at :55 and Nightscout at :26,
        // 29s apart with matching value) must NOT bypass X-MAIN's preferred coverage.
        val crossMinute = start + 5 * MINUTE_MS
        rows += reading(
            id = id++,
            timestamp = crossMinute + 26_000L,
            sensorSerial = "NSF-OTHER",
            value = 160f,
            rawValue = 160f,
            source = GlucoseReadingSource.NIGHTSCOUT,
            firstStoredAt = crossMinute + 40_000L,
        )
        rows += reading(
            id = id++,
            timestamp = crossMinute + 55_000L,
            sensorSerial = "X-SECOND",
            value = 160f,
            rawValue = 158f,
            source = GlucoseReadingSource.CLONE_TURN,
            firstStoredAt = crossMinute + 30_000L,
        )

        val merged = HistoryDisplayMerge.mergeReadings(
            readings = rows.sortedBy(HistoryReading::timestamp),
            preferredSerial = "X-MAIN",
        )

        assertEquals(11, merged.size)
        assertTrue(merged.all { it.sensorSerial == "X-MAIN" })
    }

    @Test
    fun mergeReadings_threeWayClusterPairsNightscoutWithClosestCloneWithoutDoublePairing() {
        val base = 12 * HOUR_MS
        val mainClone = reading(
            id = 70,
            timestamp = base + 26_000L,
            sensorSerial = "X-MAIN",
            value = 148f,
            rawValue = 145f,
            source = GlucoseReadingSource.CLONE_TURN,
            firstStoredAt = base + 90_000L,
        )
        val nightscout = reading(
            id = 71,
            timestamp = base + 26_000L,
            sensorSerial = "NSF-MAIN",
            value = 148f,
            rawValue = 148f,
            source = GlucoseReadingSource.NIGHTSCOUT,
            firstStoredAt = base + 50_000L,
        )
        val secondClone = reading(
            id = 72,
            timestamp = base + 55_000L,
            sensorSerial = "X-SECOND",
            value = 148f,
            rawValue = 146f,
            source = GlucoseReadingSource.CLONE_TURN,
            firstStoredAt = base + 40_000L,
        )

        val merged = HistoryDisplayMerge.mergeReadings(
            readings = listOf(mainClone, nightscout, secondClone).sortedBy(HistoryReading::timestamp),
            preferredSerial = "X-MAIN",
        )

        assertEquals(1, merged.size)
        val single = merged.single()
        assertEquals("X-MAIN", single.sensorSerial)
        assertEquals(145f, single.rawValue, 0.001f)
        // Paired with NSF-MAIN (50s), NOT double-paired with X-SECOND (40s).
        assertEquals(GlucoseReadingSource.NIGHTSCOUT, single.source)
        assertEquals(base + 50_000L, single.firstStoredAt)
    }

    @Test
    fun mergeReadings_tiedNightscoutAndCloneFallbackStreamsDoNotVanishWhenSelectedSensorHasNoCoverage() {
        val start = 13 * HOUR_MS
        // Both NSF-* and non-NSF-* Nightscout serials, with Nightscout appearing
        // before Clone in input order and exact identical first/last timestamps.
        for ((nsSerial, cloneSerial, expectedWinner) in listOf(
            Triple("NSF-TIED", "X-TIED", "X-TIED"),
            Triple("alpha-ns", "zeta-clone", "alpha-ns"),
        )) {
            val rows = ArrayList<HistoryReading>()
            var id = 1L
            for (minute in 0 until 10) {
                val ts = start + minute * MINUTE_MS
                val mgdl = 120f + minute
                // Nightscout inserted before Clone at the exact same timestamp.
                rows += reading(
                    id = id++,
                    timestamp = ts,
                    sensorSerial = nsSerial,
                    value = mgdl,
                    rawValue = mgdl,
                    source = GlucoseReadingSource.NIGHTSCOUT,
                    firstStoredAt = ts + 50_000L,
                )
                rows += reading(
                    id = id++,
                    timestamp = ts,
                    sensorSerial = cloneSerial,
                    value = mgdl,
                    rawValue = mgdl - 2f,
                    source = GlucoseReadingSource.CLONE_TURN,
                    firstStoredAt = ts + 20_000L,
                )
            }

            val index = HistoryTimestampIndex().also { idx ->
                rows.forEach { idx.add(it.sensorSerial, it.timestamp) }
            }
            val merged = HistoryDisplayMerge.mergeReadings(rows, preferredSerial = "X-QUIET")
            val windowed = HistoryDisplayMerge.mergeWindow(rows, preferredSerial = "X-QUIET", coverage = index)

            assertEquals("fallback stream must not vanish ($nsSerial vs $cloneSerial)", 10, merged.size)
            assertTrue(merged.all { it.sensorSerial == expectedWinner })
            assertEquals(merged, windowed)
        }
    }

    @Test
    fun mergeReadings_thirtySecondOffsetShrinkingDeltasWithoutPreferredStillCollapsesEveryPair() {
        val base = 14 * HOUR_MS
        val rows = listOf(
            reading(1, base, "X-REMOVED", 120.9f, 120.9f, GlucoseReadingSource.CLONE_TURN, 100L),
            reading(2, base + 30_000L, "NSF-REMOVED", 120.0f, 120.0f, GlucoseReadingSource.NIGHTSCOUT, 200L),
            reading(3, base + 60_000L, "X-REMOVED", 120.8f, 120.8f, GlucoseReadingSource.CLONE_TURN, 300L),
            reading(4, base + 90_000L, "NSF-REMOVED", 120.1f, 120.1f, GlucoseReadingSource.NIGHTSCOUT, 400L),
            reading(5, base + 120_000L, "X-REMOVED", 120.7f, 120.7f, GlucoseReadingSource.CLONE_TURN, 500L),
            reading(6, base + 150_000L, "NSF-REMOVED", 120.2f, 120.2f, GlucoseReadingSource.NIGHTSCOUT, 600L),
        )

        val merged = HistoryDisplayMerge.mergeReadings(rows, preferredSerial = null)
        assertEquals(3, merged.size)
        assertEquals(listOf(base, base + 60_000L, base + 120_000L), merged.map(HistoryReading::timestamp))
    }

    @Test
    fun mergeReadings_closeTimestampThreeEdgeChainCollapsesBothPairs() {
        val base = 15 * HOUR_MS
        val rows = listOf(
            reading(1, base + 46_000L, "X-CLOSE", 110f, 110f, GlucoseReadingSource.CLONE_TURN, 100L),
            reading(2, base + 60_000L, "NSF-CLOSE", 110f, 110f, GlucoseReadingSource.NIGHTSCOUT, 200L),
            reading(3, base + 73_000L, "X-CLOSE", 110f, 110f, GlucoseReadingSource.CLONE_TURN, 300L),
            reading(4, base + 85_000L, "NSF-CLOSE", 110f, 110f, GlucoseReadingSource.NIGHTSCOUT, 400L),
        )

        val merged = HistoryDisplayMerge.mergeReadings(rows, preferredSerial = null)
        assertEquals(2, merged.size)
        assertEquals(listOf(base + 46_000L, base + 73_000L), merged.map(HistoryReading::timestamp))
    }

    private fun reading(
        id: Long,
        timestamp: Long,
        sensorSerial: String,
        value: Float,
        rawValue: Float,
        source: String = GlucoseReadingSource.SENSOR,
        firstStoredAt: Long = id,
    ) = HistoryReading(
        id = id,
        timestamp = timestamp,
        sensorSerial = sensorSerial,
        value = value,
        rawValue = rawValue,
        rate = null,
        source = source,
        firstStoredAt = firstStoredAt,
    )

    /**
     * Why the dashboard query cannot be bounded to the visible window.
     *
     * Merging a slice is not merging the timeline restricted to that slice. Over
     * the whole timeline the old sensor is suppressed where the current one
     * covers it; over a window holding none of the current sensor's rows,
     * nothing is suppressed and the old sensor draws raw. Shipped once as a
     * bounded chart query, seen as a foreign sensor's line across the chart.
     */
    @Test
    fun mergingASliceIsNotMergingTheTimelineRestrictedToThatSlice() {
        val whole = listOf(
            reading(id = 1, timestamp = 1 * HOUR_MS, sensorSerial = "sensor-old", value = 40f, rawValue = 40f),
            reading(id = 2, timestamp = 2 * HOUR_MS, sensorSerial = "sensor-old", value = 41f, rawValue = 41f),
            reading(id = 3, timestamp = 2 * HOUR_MS, sensorSerial = "sensor-new", value = 110f, rawValue = 105f),
            reading(id = 4, timestamp = 3 * HOUR_MS, sensorSerial = "sensor-new", value = 120f, rawValue = 114f)
        )

        val mergedWhole = HistoryDisplayMerge.mergeReadings(whole, preferredSerial = "sensor-new")
        // At 2h the current sensor wins outright; the old sensor's 41 is dropped.
        assertEquals(
            listOf("sensor-old", "sensor-new", "sensor-new"),
            mergedWhole.map { it.sensorSerial }
        )

        // The same merge over a window holding only the old sensor's rows keeps
        // both of them — there is no current sensor in scope to lose to.
        val windowOnly = whole.filter { it.timestamp <= 2 * HOUR_MS && it.sensorSerial == "sensor-old" }
        val mergedWindow = HistoryDisplayMerge.mergeReadings(windowOnly, preferredSerial = "sensor-new")
        assertEquals(listOf("sensor-old", "sensor-old"), mergedWindow.map { it.sensorSerial })

        // So slicing the merged whole and merging the slice disagree: the rule
        // is a property of the timeline, and the merge has to see all of it.
        val slicedAfterMerge = mergedWhole.filter { it.timestamp <= 2 * HOUR_MS }
        assertNotEquals(
            slicedAfterMerge.map { it.sensorSerial },
            mergedWindow.map { it.sensorSerial }
        )
    }

    /**
     * Why the dashboard's *first paint* may use a recent window when the chart's
     * real input may not.
     *
     * The two properties an arbitrary window breaks both hold for a recent one,
     * as long as the current sensor is still producing: its rows are in the
     * window, so the merge has something to suppress with, and the newest
     * reading in the store is in there too, so "latest" agrees with the full
     * list and the viewport does not jump when the full list replaces it.
     *
     * Stated as: merging the recent tail gives the same answer as merging
     * everything and then taking that tail.
     */
    @Test
    fun mergingTheRecentTailAgreesWithTheTailOfTheFullMerge() {
        val whole = listOf(
            reading(id = 1, timestamp = 1 * HOUR_MS, sensorSerial = "sensor-old", value = 40f, rawValue = 40f),
            reading(id = 2, timestamp = 2 * HOUR_MS, sensorSerial = "sensor-old", value = 41f, rawValue = 41f),
            reading(id = 3, timestamp = 3 * HOUR_MS, sensorSerial = "sensor-new", value = 110f, rawValue = 105f),
            reading(id = 4, timestamp = 3 * HOUR_MS, sensorSerial = "sensor-old", value = 42f, rawValue = 42f),
            reading(id = 5, timestamp = 4 * HOUR_MS, sensorSerial = "sensor-new", value = 120f, rawValue = 114f)
        )
        val tailStart = 3 * HOUR_MS

        val fullThenSliced = HistoryDisplayMerge
            .mergeReadings(whole, preferredSerial = "sensor-new")
            .filter { it.timestamp >= tailStart }
        val slicedThenMerged = HistoryDisplayMerge.mergeReadings(
            whole.filter { it.timestamp >= tailStart },
            preferredSerial = "sensor-new"
        )

        assertEquals(
            fullThenSliced.map { it.timestamp to it.sensorSerial },
            slicedThenMerged.map { it.timestamp to it.sensorSerial }
        )
        // And the live edge — what the chart calls "latest" — is the same point.
        assertEquals(fullThenSliced.last().timestamp, slicedThenMerged.last().timestamp)
    }

    /**
     * The reported gaps, from a trace with three sensors:
     * `liveMain=70D07E2552DB, selectedMain=BB368A3`.
     *
     * The preferred sensor is the user's selected main, which had gone quiet
     * while two others streamed. With only two ranks — preferred, then everyone
     * else — it suppressed nothing, so both live sensors' readings passed through
     * and interleaved minute by minute. The chart starts a segment on every
     * sensor change, so a complete stream drew as disconnected fragments.
     *
     * At most one sensor may contribute to a stretch, and it should be the one
     * still reading.
     */
    @Test
    fun twoLiveSensorsDoNotInterleaveWhenThePreferredOneHasGoneQuiet() {
        val readings = ArrayList<HistoryReading>()
        var id = 0L
        // The selected main stopped an hour ago.
        for (minute in 0 until 10) {
            readings.add(reading(++id, minute * MINUTE_MS, "selected-main", 100f, 100f))
        }
        // Two other sensors have been streaming since, alternating in the list.
        for (minute in 60 until 90) {
            readings.add(reading(++id, minute * MINUTE_MS, "live-a", 110f, 110f))
            readings.add(reading(++id, minute * MINUTE_MS + 20_000L, "live-b", 60f, 60f))
        }

        val merged = HistoryDisplayMerge.mergeReadings(
            readings.sortedBy { it.timestamp },
            preferredSerial = "selected-main"
        )

        val recent = merged.filter { it.timestamp >= 60 * MINUTE_MS }
        assertEquals(
            "one sensor must own the recent stretch, not two alternating",
            1,
            recent.map { it.sensorSerial }.distinct().size
        )
        // live-b reads last, so it outranks live-a for that stretch.
        assertEquals("live-b", recent.first().sensorSerial)
        // And the quiet selected main keeps its own earlier stretch.
        assertEquals(10, merged.count { it.sensorSerial == "selected-main" })
    }

    /**
     * The rank must not reorder history: a retired sensor still owns the stretch
     * that predates the one which replaced it, however long ago it stopped.
     */
    @Test
    fun aRetiredSensorStillOwnsTheStretchBeforeTheOneThatReplacedIt() {
        val readings = ArrayList<HistoryReading>()
        var id = 0L
        for (minute in 0 until 60) {
            readings.add(reading(++id, minute * MINUTE_MS, "sensor-old", 90f, 90f))
        }
        for (minute in 90 until 150) {
            readings.add(reading(++id, minute * MINUTE_MS, "sensor-new", 100f, 100f))
        }

        val merged = HistoryDisplayMerge.mergeReadings(readings, preferredSerial = "sensor-new")

        assertEquals(60, merged.count { it.sensorSerial == "sensor-old" })
        assertEquals(60, merged.count { it.sensorSerial == "sensor-new" })
    }
}
