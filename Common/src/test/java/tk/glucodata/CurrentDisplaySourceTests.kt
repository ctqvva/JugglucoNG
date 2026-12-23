package tk.glucodata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class CurrentDisplaySourceTests {

    @Test
    fun dashboardUsesNewerStoredReadingWithoutReusingLiveLanes() {
        val historyTime = 1_700_020_000_000L
        val live = liveBeforeBackfill(historyTime - 190_000L)
        val recovered = GlucosePoint(historyTime, 118f, 0f)
        val reading = resolveRecoveredTestReading(live, recovered, historyTime).snapshot

        assertEquals(historyTime, reading.timeMillis)
        assertEquals("history", reading.source)
        assertEquals(118f, reading.primaryValue, 0f)
        assertTrue("The older sample's raw lane must not be copied", reading.rawValue.isNaN())
        assertFalse("The older sample's rate must not be copied", reading.rate == live.rate)
    }

    @Test
    fun exchangeAndOrdinaryLiveResolutionDoNotOptIntoDashboardBackfill() {
        val historyTime = 1_700_020_000_000L
        val live = liveBeforeBackfill(historyTime - 190_000L)
        val recovered = GlucosePoint(historyTime, 118f)
        val ordinary = resolveRecoveredTestReading(live, recovered, null).snapshot
        val exchange = resolveRecoveredTestReading(live, recovered, historyTime, incoming = true).snapshot

        assertEquals(live.timeMillis, ordinary.timeMillis)
        assertEquals(live.timeMillis, exchange.timeMillis)
        assertEquals("managed", exchange.source)
    }

    @Test
    fun dashboardKeepsLiveWhenItIsNewerNearbyOrHistoryDoesNotMatch() {
        val historyTime = 1_700_020_000_000L
        val recovered = GlucosePoint(historyTime, 118f)
        for ((liveTime, confirmedTime) in listOf(
            historyTime + 1_000L to historyTime,
            historyTime - 15_000L to historyTime,
            historyTime - 190_000L to historyTime + 1_000L
        )) {
            val result = resolveRecoveredTestReading(liveBeforeBackfill(liveTime), recovered, confirmedTime).snapshot
            assertEquals(liveTime, result.timeMillis)
            assertEquals("managed", result.source)
        }
    }

    @Test
    fun followerComplicationUsesNewerMirroredSampleWithoutOldLiveLanes() {
        val time = 1_700_020_000_000L
        val live = liveBeforeBackfill(time - 60_000L)
        val stored = GlucosePoint(time, 118f, 109f).apply { sensorSerial = live.sensorId }
        val result = resolveWearMirroredTestReading(live, stored, time).snapshot
        assertEquals(time, result.timeMillis)
        assertEquals("history", result.source)
        assertEquals(118f, result.primaryValue, 0f)
        assertEquals(109f, result.rawValue, 0f)
        assertFalse(result.rate == live.rate)
    }

    @Test
    fun followerComplicationKeepsLiveWhenStoredOlderOrDifferentOrNotConfirmed() {
        val time = 1_700_020_000_000L
        val old = liveBeforeBackfill(time - 60_000L)
        val newer = liveBeforeBackfill(time + 1_000L)
        val stored = GlucosePoint(time, 118f).apply { sensorSerial = old.sensorId }
        assertEquals(newer.timeMillis, resolveWearMirroredTestReading(newer, stored, time).snapshot.timeMillis)
        assertEquals(old.timeMillis, resolveWearMirroredTestReading(old, stored, null).snapshot.timeMillis)
        assertEquals(old.timeMillis, resolveWearMirroredTestReading(old, stored, time + 1).snapshot.timeMillis)
        val peer = GlucosePoint(time, 118f).apply { sensorSerial = "unrelated-peer" }
        assertEquals(old.timeMillis, resolveWearMirroredTestReading(old, peer, time).snapshot.timeMillis)
        assertEquals(old.timeMillis, resolveWearMirroredTestReading(old, stored, time, incoming = true).snapshot.timeMillis)
    }

    private fun resolveWearMirroredTestReading(
        live: CurrentGlucoseSource.Snapshot,
        stored: GlucosePoint,
        confirmedTime: Long?,
        incoming: Boolean = false,
    ) = requireNotNull(CurrentDisplaySource.resolveReading(
        current = live, recentPoints = listOf(stored), historyStart = stored.timestamp - 25 * 60_000L,
        viewMode = 0, isMmol = false, smoothingMode = CurrentDisplaySource.MEASURED,
        sensorId = live.sensorId, preferIncomingSample = incoming, nowMillis = stored.timestamp + 1_000L,
        wearMirroredStoredTimeMs = confirmedTime,
    ))

    private fun liveBeforeBackfill(timeMs: Long) = CurrentGlucoseSource.Snapshot(
        timeMillis = timeMs,
        valueText = "",
        numericValue = 141f,
        rawNumericValue = 135f,
        rate = 2f,
        sensorId = "ican-dashboard-fixture",
        sensorGen = 0,
        index = 0,
        source = "managed"
    )

    private fun resolveRecoveredTestReading(
        live: CurrentGlucoseSource.Snapshot,
        recovered: GlucosePoint,
        confirmedTime: Long?,
        incoming: Boolean = false
    ) = requireNotNull(CurrentDisplaySource.resolveReading(
        current = live,
        recentPoints = listOf(recovered),
        historyStart = recovered.timestamp - 25 * 60_000L,
        viewMode = 0,
        isMmol = false,
        smoothingMode = CurrentDisplaySource.MEASURED,
        sensorId = live.sensorId,
        preferIncomingSample = incoming,
        nowMillis = recovered.timestamp + 61_000L,
        dashboardStoredTimeMs = confirmedTime
    ))

    @Test
    fun resolveFromLive_keepsDisplayLocalizedButSpeechDotDelimitedInMmol() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val timestamp = 1_700_000_000_000L
            val recentPoints = listOf(GlucosePoint(timestamp, 3.4f, 1.2f))

            val snapshot = CurrentDisplaySource.resolveFromLive(
                liveValueText = null,
                liveNumericValue = 3.4f,
                rate = 0f,
                targetTimeMillis = timestamp,
                sensorId = "locale-test",
                sensorGen = 0,
                index = 0,
                source = "test",
                recentPoints = recentPoints,
                viewMode = 2,
                isMmol = true
            )

            requireNotNull(snapshot)
            assertEquals("3,4", snapshot.primaryStr)
            assertEquals("1,2", snapshot.secondaryStr)
            assertEquals("3.4", snapshot.speechPrimaryStr)
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun resolveFromLive_prefersExactHistoryPointOverDifferentLiveFallbackInAutoRaw() {
        val timestamp = 1_700_000_000_000L
        val recentPoints = listOf(GlucosePoint(timestamp, 3.3f, 0.6f))

        val snapshot = CurrentDisplaySource.resolveFromLive(
            liveValueText = null,
            liveNumericValue = 1.7f,
            rate = 0f,
            targetTimeMillis = timestamp,
            sensorId = "anytime-test",
            sensorGen = 0,
            index = 0,
            source = "callback",
            recentPoints = recentPoints,
            viewMode = 2,
            isMmol = true
        )

        requireNotNull(snapshot)
        assertEquals(3.3f, snapshot.primaryValue, 0.001f)
        assertEquals(0.6f, snapshot.rawValue, 0.001f)
        requireNotNull(snapshot.secondaryStr)
    }

    @Test
    fun resolveFromLive_usesMatchedHistoryRawInRawPrimaryMode() {
        val timestamp = 1_700_000_000_000L
        val recentPoints = listOf(GlucosePoint(timestamp, 75f, 31f))

        val snapshot = CurrentDisplaySource.resolveFromLive(
            liveValueText = null,
            liveNumericValue = 75f,
            rate = 0f,
            targetTimeMillis = timestamp,
            sensorId = "8760080A00070000",
            sensorGen = 0,
            index = 0,
            source = "test",
            recentPoints = recentPoints,
            viewMode = 1,
            isMmol = false
        )

        requireNotNull(snapshot)
        assertEquals(31f, snapshot.rawValue)
        assertEquals(31f, snapshot.primaryValue)
        assertEquals(75f, snapshot.autoValue)
    }

    @Test
    fun resolveFromLive_rawPrimaryFallsBackToAutoWhenRawLaneMissing() {
        val timestamp = 1_700_000_000_000L
        val snapshot = CurrentDisplaySource.resolveFromLive(
            liveValueText = null,
            liveNumericValue = 151f,
            rate = 0f,
            targetTimeMillis = timestamp,
            sensorId = "aidex-raw-missing",
            sensorGen = 0,
            index = 0,
            source = "test",
            recentPoints = listOf(GlucosePoint(timestamp, 151f, 0f)),
            viewMode = 1,
            isMmol = false
        )

        requireNotNull(snapshot)
        assertEquals(151f, snapshot.primaryValue, 0.001f)
        assertEquals(151f, snapshot.autoValue, 0.001f)
    }

    @Test
    fun prepareRecentPointsForCurrent_preservesLinearLiveEdgeBeforeTrendResolution() {
        val minute = 60_000L
        val recentPoints = listOf(
            GlucosePoint(0L * minute, 100f, 90f),
            GlucosePoint(5L * minute, 100f, 90f),
            GlucosePoint(10L * minute, 100f, 90f)
        )
        val current = CurrentGlucoseSource.Snapshot(
            timeMillis = 15L * minute,
            valueText = "",
            numericValue = 130f,
            rawNumericValue = Float.NaN,
            rate = 0f,
            sensorId = "test",
            sensorGen = 0,
            index = 0,
            source = "test"
        )

        val processed = CurrentDisplaySource.prepareRecentPointsForCurrent(
            recentPoints = recentPoints,
            current = current,
            historyStart = 0L,
            viewMode = 0,
            smoothAllData = true,
            smoothingMinutes = 10,
            collapseChunks = false
        )

        assertEquals(15L * minute, processed.last().timestamp)
        assertEquals(130f, processed.last().value, 0.001f)
    }

    @Test
    fun prepareRecentPointsForCurrent_doesNotInjectAutoAsRawInLiveCandidate() {
        // The synthetic live candidate must not carry the live auto value in
        // its raw lane just because viewMode is raw-primary. Doing so makes
        // raw-mode displays render the auto value as if it were raw, and
        // raw+auto renders the same value twice — visible end-user breakage.
        // History's raw is preserved on exact-timestamp merges by
        // preferRicherLivePoint via the liveRawIsFallback flag, and findExactPoint
        // prefers real raw-bearing history points for non-exact insertions, so
        // dropping the fallback from the candidate is safe.
        val minute = 60_000L
        val recentPoints = listOf(
            GlucosePoint(0L, 100f, 80f),
            GlucosePoint(5L * minute, 101f, 82f)
        )
        val current = CurrentGlucoseSource.Snapshot(
            timeMillis = 10L * minute,
            valueText = "",
            numericValue = 90f,
            rawNumericValue = Float.NaN,
            rate = 0f,
            sensorId = "test",
            sensorGen = 0,
            index = 0,
            source = "test"
        )

        val processed = CurrentDisplaySource.prepareRecentPointsForCurrent(
            recentPoints = recentPoints,
            current = current,
            historyStart = 0L,
            viewMode = 1,
            smoothAllData = false,
            smoothingMinutes = 0,
            collapseChunks = false
        )

        assertEquals(10L * minute, processed.last().timestamp)
        // Candidate carries auto only; rawValue remains 0/missing so the snapshot
        // resolver (via findExactPoint) prefers history's real raw lane.
        assertEquals(90f, processed.last().value, 0.001f)
        assertEquals(0f, processed.last().rawValue, 0.001f)
    }

    @Test
    fun resolveFromLive_prefersHistoryRawOverLiveCandidateInRawPrimaryMode() {
        // Mode 1 (raw): primary should be the real raw lane. With native Sibionics
        // the live candidate has no raw, and the previous behavior was to fall back
        // to the auto value — which surfaced as auto-shown-as-raw in the displayed
        // primary. After the fix the candidate carries no raw, and the snapshot
        // resolver picks the real history raw via findExactPoint.
        val historyTs = 1_700_000_000_000L
        val liveTs = historyTs + 30_000L
        val recentPoints = listOf(
            GlucosePoint(historyTs, 3.6f, 1.4f),
            GlucosePoint(liveTs, 3.6f, 0f) // synthetic candidate post-merge (no raw)
        )

        val snapshot = CurrentDisplaySource.resolveFromLive(
            liveValueText = null,
            liveNumericValue = 3.6f,
            rate = 0f,
            targetTimeMillis = liveTs,
            sensorId = "sibionics-test",
            sensorGen = 0,
            index = 0,
            source = "test",
            recentPoints = recentPoints,
            viewMode = 1,
            isMmol = true
        )

        requireNotNull(snapshot)
        // Primary in raw mode must be the real raw value, not the auto value.
        assertEquals(1.4f, snapshot.primaryValue, 0.001f)
        assertEquals(1.4f, snapshot.rawValue, 0.001f)
    }

    @Test
    fun resolveFromLive_prefersHistoryRawAndAutoInRawPlusAuto() {
        // Mode 3 (raw+auto): primary=raw, secondary=auto. With the old auto-as-raw
        // fallback the candidate had value==rawValue==auto, so the display rendered
        // the same number twice. After the fix history's distinct raw lane wins.
        val historyTs = 1_700_000_000_000L
        val liveTs = historyTs + 30_000L
        val recentPoints = listOf(
            GlucosePoint(historyTs, 3.6f, 1.4f),
            GlucosePoint(liveTs, 3.6f, 0f)
        )

        val snapshot = CurrentDisplaySource.resolveFromLive(
            liveValueText = null,
            liveNumericValue = 3.6f,
            rate = 0f,
            targetTimeMillis = liveTs,
            sensorId = "sibionics-test",
            sensorGen = 0,
            index = 0,
            source = "test",
            recentPoints = recentPoints,
            viewMode = 3,
            isMmol = true
        )

        requireNotNull(snapshot)
        assertEquals(1.4f, snapshot.primaryValue, 0.001f)
        assertEquals(1.4f, snapshot.rawValue, 0.001f)
        assertEquals(3.6f, snapshot.autoValue, 0.001f)
        // Both lanes must render distinct values.
        requireNotNull(snapshot.secondaryStr)
    }

    @Test
    fun resolveFromLive_prefersHistoryWithRawOverSyntheticLiveCandidateInAutoPlusRaw() {
        // Repro of the Sibionics screenshot bug: live current arrives at a slightly
        // later timestamp than the latest history row and carries no raw lane (native
        // Sibionics returns rawNumericValue=NaN). The merged points list ends with
        // both the real history (rich) and the synthetic candidate (lane-stripped).
        // findExactPoint must prefer the row that carries raw so the snapshot's
        // displayValues keeps the secondary lane in mode 2 — otherwise notification,
        // widgets, lock screen, AOD all drop the raw display.
        val historyTs = 1_700_000_000_000L
        val liveTs = historyTs + 30_000L
        val recentPoints = listOf(
            GlucosePoint(historyTs, 3.6f, 1.4f),
            GlucosePoint(liveTs, 3.6f, 0f) // synthetic candidate post-merge
        )

        val snapshot = CurrentDisplaySource.resolveFromLive(
            liveValueText = null,
            liveNumericValue = 3.6f,
            rate = 0f,
            targetTimeMillis = liveTs,
            sensorId = "sibionics-test",
            sensorGen = 0,
            index = 0,
            source = "test",
            recentPoints = recentPoints,
            viewMode = 2,
            isMmol = true
        )

        requireNotNull(snapshot)
        assertEquals(3.6f, snapshot.primaryValue, 0.001f)
        assertEquals(1.4f, snapshot.rawValue, 0.001f)
        // Secondary lane must survive — the bug surfaced as snapshot.secondaryStr == null,
        // which silently dropped the raw display in every consumer of Snapshot.displayValues.
        requireNotNull(snapshot.secondaryStr)
    }

    @Test
    fun prepareRecentPointsForCurrent_keepsFreshHistoryWhenLiveOverlaps() {
        val timestamp = 10L * 60_000L
        val recentPoints = listOf(GlucosePoint(timestamp, 101f, 82f))
        val current = CurrentGlucoseSource.Snapshot(
            timeMillis = timestamp,
            valueText = "",
            numericValue = 105f,
            rawNumericValue = Float.NaN,
            rate = 0f,
            sensorId = "test",
            sensorGen = 0,
            index = 0,
            source = "test"
        )

        val processed = CurrentDisplaySource.prepareRecentPointsForCurrent(
            recentPoints = recentPoints,
            current = current,
            historyStart = 0L,
            viewMode = 1,
            smoothAllData = false,
            smoothingMinutes = 0,
            collapseChunks = false
        )

        assertEquals(101f, processed.last().value, 0.001f)
        assertEquals(82f, processed.last().rawValue, 0.001f)
    }

    @Test
    fun prepareRecentPointsForCurrent_keepsLiveRawWhenAutoRawHistoryHasOnlyAuto() {
        val timestamp = 10L * 60_000L
        val liveTimestamp = timestamp + 30_000L
        val recentPoints = listOf(GlucosePoint(timestamp, 4.7f, 0f))
        val current = CurrentGlucoseSource.Snapshot(
            timeMillis = liveTimestamp,
            valueText = "",
            numericValue = 4.7f,
            rawNumericValue = 3.5f,
            rate = 0f,
            sensorId = "anytime-test",
            sensorGen = 0,
            index = 0,
            source = "test"
        )

        val processed = CurrentDisplaySource.prepareRecentPointsForCurrent(
            recentPoints = recentPoints,
            current = current,
            historyStart = 0L,
            viewMode = 2,
            smoothAllData = false,
            smoothingMinutes = 0,
            collapseChunks = false
        )

        assertEquals(liveTimestamp, processed.last().timestamp)
        assertEquals(4.7f, processed.last().value, 0.001f)
        assertEquals(3.5f, processed.last().rawValue, 0.001f)

        val snapshot = CurrentDisplaySource.resolveFromLive(
            liveValueText = null,
            liveNumericValue = 4.7f,
            rate = 0f,
            targetTimeMillis = liveTimestamp,
            sensorId = "anytime-test",
            sensorGen = 0,
            index = 0,
            source = "test",
            recentPoints = processed,
            viewMode = 2,
            isMmol = true
        )

        requireNotNull(snapshot)
        assertEquals(4.7f, snapshot.primaryValue, 0.001f)
        assertEquals(3.5f, snapshot.rawValue, 0.001f)
        requireNotNull(snapshot.secondaryStr)
    }

    /**
     * #431: a Libre 2 Plus with a +42 mg/dL offset. The BLE path shows 134 (stock
     * 92 calibrated once); the alert engine resolved the published 134 again and
     * rang HIGH at 176, then the monitor tick resolved the same minute from
     * history at 134 and cleared it. Every path has to land on 134, whether or not
     * the reading has reached history yet.
     */
    @Test
    fun liveReading_isCalibratedOnceOnEveryPath_431() = withOffsetCalibration(42f) {
        val timestamp = 1_790_331_424_000L
        val stock = LiveReadingLanes.stock(92f, Float.NaN)
        val published = 134f
        val history = listOf(GlucosePoint(timestamp, 92f, 0f))
        val callback = requireNotNull(
            CurrentGlucoseSource.callbackSnapshot(
                latest = notGlucose(timestamp, "134", 0f, 0),
                publishedValue = published,
                reading = stock,
                sensorId = SENSOR,
                now = timestamp,
                maxAgeMillis = 60_000L
            )
        )

        for (recentPoints in listOf(emptyList(), history)) {
            // AlertRuntimeManager.onNewReading, before and after the Room write.
            assertEquals(published, resolve(incoming(stock, timestamp), recentPoints).primaryValue, 0.001f)
            // The monitor tick's resolveCurrent, fed by the callback.
            assertEquals(published, resolve(callback, recentPoints).primaryValue, 0.001f)
        }
    }

    /** processExternalCurrentReading hands over a value that was already resolved. */
    @Test
    fun resolvedLiveReading_isNotCalibratedAgain() = withOffsetCalibration(42f) {
        val timestamp = 1_790_331_424_000L
        val resolved = incoming(LiveReadingLanes.resolved(134f), timestamp)

        assertEquals(134f, resolve(resolved, emptyList()).primaryValue, 0.001f)
        assertEquals(134f, resolve(resolved, listOf(GlucosePoint(timestamp, 92f, 0f))).primaryValue, 0.001f)
    }

    /** #479: AiDEX's reconnect bridge carries stock 208, not an already resolved 208. */
    @Test
    fun reconnectBridgeCalibratesOnceBeforeAndAfterHistoryArrivesInBothUnits() {
        val timestamp = 1_790_686_749_000L
        for (isMmol in listOf(false, true)) {
            val divisor = if (isMmol) 18.0182f else 1f
            withOffsetCalibration(-44f / divisor) {
                val reading = LiveReadingLanes.stock(208f / divisor, Float.NaN)
                val current = incoming(reading, timestamp)
                val history = listOf(GlucosePoint(timestamp, 208f / divisor, 0f))
                for (recent in listOf(emptyList(), history)) {
                    val published = resolve(current, recent, isMmol = isMmol).primaryValue
                    assertEquals(164f / divisor, published, 0.001f)
                    // The notification/header callback keeps the stock lanes for later
                    // alert ticks. Publishing the calibrated float as stock would apply twice.
                    val callback = requireNotNull(CurrentGlucoseSource.callbackSnapshot(
                        latest = notGlucose(timestamp, "", 0f, 0),
                        publishedValue = published,
                        reading = reading,
                        sensorId = SENSOR,
                        now = timestamp,
                        maxAgeMillis = 60_000L,
                    ))
                    assertEquals(published, resolve(callback, recent, isMmol = isMmol).primaryValue, 0.001f)
                }
            }
        }
    }

    @Test
    fun reconnectAndHistoryCatchUpUseTheHistoryRawLaneInRawPrimaryViews() = withOffsetCalibration(-44f) {
        val timestamp = 1_790_686_749_000L
        val current = incoming(LiveReadingLanes.stock(208f, Float.NaN), timestamp)
        val history = listOf(GlucosePoint(timestamp, 208f, 180f))
        for (mode in listOf(1, 3)) {
            val display = resolve(current, history, viewMode = mode)
            assertEquals(136f, display.primaryValue, 0.001f)
            assertEquals(180f, display.rawValue, 0.001f)
            assertEquals(208f, display.autoValue, 0.001f)
        }
    }

    /** Raw-primary view: the raw lane has to arrive as raw, or it is shown uncalibrated. */
    @Test
    fun rawPrimaryLiveReading_calibratesTheRawLane() = withOffsetCalibration(42f) {
        val timestamp = 1_790_331_424_000L
        val live = incoming(LiveReadingLanes.stock(100f, 92f), timestamp)

        assertEquals(134f, resolve(live, emptyList(), viewMode = 1).primaryValue, 0.001f)
    }

    private fun incoming(reading: LiveReadingLanes, timestamp: Long) = CurrentGlucoseSource.Snapshot.of(
        reading = reading,
        timeMillis = timestamp,
        valueText = "",
        rate = 0f,
        sensorId = SENSOR,
        sensorGen = 0,
        index = 0,
        source = "incoming"
    )

    private fun resolve(
        current: CurrentGlucoseSource.Snapshot,
        recentPoints: List<GlucosePoint>,
        viewMode: Int = 0,
        isMmol: Boolean = false
    ): CurrentDisplaySource.Snapshot = requireNotNull(
        CurrentDisplaySource.resolveSnapshot(
            current = current,
            recentPoints = recentPoints,
            historyStart = current.timeMillis - 60_000L,
            viewMode = viewMode,
            isMmol = isMmol,
            smoothingMode = CurrentDisplaySource.SmoothingMode(
                smoothAllData = false,
                smoothingMinutes = 0,
                collapseChunks = false
            ),
            sensorId = SENSOR
        )
    )

    @Test
    fun prepareRecentPointsForCurrent_causalModeDoesNotJumpToALoneLiveSpike() {
        val minute = 60_000L
        val recentPoints = (0 until 19).map { GlucosePoint(it * minute, 100f, 100f) }
        val current = CurrentGlucoseSource.Snapshot(
            timeMillis = 20L * minute,
            valueText = "",
            numericValue = 160f,
            rawNumericValue = Float.NaN,
            rate = 0f,
            sensorId = "test",
            sensorGen = 0,
            index = 0,
            source = "test"
        )
        val processed = CurrentDisplaySource.prepareRecentPointsForCurrent(
            recentPoints = recentPoints,
            current = current,
            historyStart = 0L,
            viewMode = 0,
            smoothAllData = true,
            smoothingMinutes = 5,
            collapseChunks = false,
            causal = true,
            mgdlPerUnit = 1f
        )
        assertEquals(20L * minute, processed.last().timestamp)
        assertTrue(processed.last().value < 110f)
    }

    @Test
    fun exchangeSmoothingMode_carriesTheCausalSwitch() {
        val mode = CurrentDisplaySource.exchangeSmoothingMode(
            smoothingMinutes = 5, graphOnly = false, exchangeOutputsOnly = true,
            collapseChunks = false, causal = true
        )
        assertTrue(mode.smoothAllData)
        assertTrue(mode.causal)
    }

    @Test
    fun measuredModeNeverSmooths() {
        val mode = CurrentDisplaySource.MEASURED
        assertEquals(false, mode.smoothAllData)
        assertEquals(false, mode.causal)
        assertEquals(false, mode.collapseChunks)
    }

    @Test
    fun causalFilterWidensTheLiveHistoryWindowToItsWholeWindow() {
        val trendWindow = 25 * 60_000L
        assertEquals(trendWindow, CurrentDisplaySource.liveHistoryWindowMs(trendWindow, causal = false))
        assertEquals(
            CausalGlucoseFilter.WINDOW_MS,
            CurrentDisplaySource.liveHistoryWindowMs(trendWindow, causal = true)
        )
        assertEquals(
            90 * 60_000L,
            CurrentDisplaySource.liveHistoryWindowMs(90 * 60_000L, causal = true)
        )
    }

    @Test
    fun aReadingOnlyTheCausalWindowReachesIsNotCurrent() {
        val now = 1_700_000_000_000L
        val requested = DisplayTrendSource.TREND_WINDOW_MS
        // The last reading stays current for the whole window the caller asked for, as without
        // the filter: a signal loss of a few minutes must not blank the value.
        assertTrue(
            CurrentDisplaySource.hasReadingWithin(
                listOf(GlucosePoint(now - 20 * 60_000L, 100f, 90f)), now, requested
            )
        )
        assertFalse(
            CurrentDisplaySource.hasReadingWithin(
                listOf(GlucosePoint(now - 40 * 60_000L, 100f, 90f)), now, requested
            )
        )
        assertFalse(CurrentDisplaySource.hasReadingWithin(emptyList(), now, requested))
    }

    private fun withOffsetCalibration(offsetMgdl: Float, block: () -> Unit) {
        CalibrationAccess.register(object : CalibrationProvider {
            override fun hasActiveCalibration(isRawMode: Boolean, sensorId: String?) = true
            override fun getCalibratedValue(
                value: Float,
                timestamp: Long,
                isRawMode: Boolean,
                emitDiagnostics: Boolean,
                sensorId: String?,
            ) = value + offsetMgdl
        })
        try {
            block()
        } finally {
            CalibrationAccess.unregisterForTests()
        }
    }

    private companion object {
        const val SENSOR = "30211DF2J38"
    }
}
