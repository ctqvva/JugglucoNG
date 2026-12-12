package tk.glucodata

import kotlin.math.roundToInt
import tk.glucodata.ui.DisplayValueResolver
import tk.glucodata.ui.DisplayValues

object CurrentDisplaySource {
    private const val DEFAULT_HISTORY_WINDOW_MS = DisplayTrendSource.TREND_WINDOW_MS
    private const val LIVE_CONTEXT_WINDOW_MS = 2 * 60 * 1000L
    private const val MATCH_WINDOW_MS = 60 * 1000L
    private const val MGDL_PER_MMOLL = 18.0182f

    internal data class SmoothingMode(
        val smoothAllData: Boolean,
        val smoothingMinutes: Int,
        val collapseChunks: Boolean,
        /** Estimate with [CausalGlucoseFilter] instead of the averaging window. */
        val causal: Boolean = false
    )

    data class Snapshot(
        val timeMillis: Long,
        val rate: Float,
        val sensorId: String?,
        val sensorGen: Int,
        val index: Int,
        val viewMode: Int,
        val source: String,
        val autoValue: Float,
        val rawValue: Float,
        val sharedDisplayValue: Float,
        val sharedMgdl: Int,
        val isMmol: Boolean,
        val displayValues: DisplayValues
    ) {
        val primaryValue: Float get() = displayValues.primaryValue
        val primaryStr: String get() = displayValues.primaryStr
        val speechPrimaryStr: String get() = DisplayValueResolver.formatForSpeech(primaryValue, isMmol)
        val secondaryStr: String? get() = displayValues.secondaryStr
        val tertiaryStr: String? get() = displayValues.tertiaryStr
        val fullFormatted: String get() = displayValues.fullFormatted

        /** Replay the resolved value without discarding the exchange restriction on estimates. */
        internal fun replayLanes(): LiveReadingLanes =
            if (source == GlucoseReadingSource.SENSOR_ESTIMATE) LiveReadingLanes.resolvedEstimate(primaryValue)
            else LiveReadingLanes.resolved(primaryValue)
    }

    /** A resolved value and the history used to produce it, captured in one load. */
    data class ResolvedReading(
        val snapshot: Snapshot,
        val points: List<GlucosePoint>,
        /** Input history before this resolution's live augmentation and display smoothing. */
        val measuredPoints: List<GlucosePoint> = emptyList()
    )

    @JvmStatic
    @JvmOverloads
    fun resolveCurrent(
        maxAgeMillis: Long = Notify.glucosetimeout,
        preferredSensorId: String? = null,
        historyWindowMs: Long = DEFAULT_HISTORY_WINDOW_MS
    ): Snapshot? = resolveCurrentReading(maxAgeMillis, preferredSensorId, historyWindowMs)?.snapshot

    @JvmStatic
    @JvmOverloads
    fun resolveCurrentReading(
        maxAgeMillis: Long = Notify.glucosetimeout,
        preferredSensorId: String? = null,
        historyWindowMs: Long = DEFAULT_HISTORY_WINDOW_MS
    ): ResolvedReading? = resolveCurrentInternal(
        maxAgeMillis, preferredSensorId, historyWindowMs, localSmoothingMode()
    )

    @JvmStatic
    @JvmOverloads
    fun resolveCurrentForExchange(
        maxAgeMillis: Long = Notify.glucosetimeout,
        preferredSensorId: String? = null,
        historyWindowMs: Long = DEFAULT_HISTORY_WINDOW_MS
    ): Snapshot? {
        return resolveCurrentInternal(
            maxAgeMillis = maxAgeMillis,
            preferredSensorId = preferredSensorId,
            historyWindowMs = historyWindowMs,
            smoothingMode = exchangeSmoothingMode(),
            preferIncomingSample = true,
            allowEstimates = false,
        )?.snapshot
    }

    @JvmStatic
    fun resolveExchangeReading(preferredSensorId: String?): ResolvedReading? =
        resolveCurrentInternal(
            Notify.glucosetimeout, preferredSensorId, DEFAULT_HISTORY_WINDOW_MS,
            exchangeSmoothingMode(), preferIncomingSample = true, allowEstimates = false,
        )

    /** No smoothing of any kind: what the sensor reported, for anchoring a calibration. */
    internal val MEASURED = SmoothingMode(smoothAllData = false, smoothingMinutes = 0, collapseChunks = false)

    /**
     * The history a live resolution loads. Causal estimation is defined over [CausalGlucoseFilter.WINDOW_MS],
     * so loading less would make the live estimate a function of a shorter window than the backfill's.
     */
    internal fun liveHistoryWindowMs(requestedMs: Long, causal: Boolean): Long =
        if (causal) requestedMs.coerceAtLeast(CausalGlucoseFilter.WINDOW_MS) else requestedMs

    /** Whether [points] holds a reading no older than [maxAgeMs] at [nowMs]. */
    internal fun hasReadingWithin(points: List<GlucosePoint>, nowMs: Long, maxAgeMs: Long): Boolean =
        points.any { nowMs - it.timestamp <= maxAgeMs }

    /**
     * The current reading as measured. A fingerstick is paired with this, never with a smoothed
     * or filtered estimate: anchoring a calibration to an estimate bakes the estimator's error
     * into every later value.
     */
    @JvmStatic
    @JvmOverloads
    fun resolveCurrentMeasured(
        maxAgeMillis: Long = Notify.glucosetimeout,
        preferredSensorId: String? = null,
    ): Snapshot? = resolveCurrentInternal(
        maxAgeMillis = maxAgeMillis,
        preferredSensorId = preferredSensorId,
        historyWindowMs = DEFAULT_HISTORY_WINDOW_MS,
        smoothingMode = MEASURED,
        allowEstimates = false,
    )?.snapshot

    private fun resolveCurrentInternal(
        maxAgeMillis: Long,
        preferredSensorId: String?,
        historyWindowMs: Long,
        smoothingMode: SmoothingMode,
        preferIncomingSample: Boolean = false,
        allowEstimates: Boolean = true,
    ): ResolvedReading? {
        val resolvedSensorId = preferredSensorId ?: SensorIdentity.resolveMainSensor()
        // History below would otherwise hand the removed sensor's last reading to every surface
        // as current. A watch can show the phone's readings without a native sensor.
        if (resolvedSensorId == null && !Applic.isWearable) return null
        val current = CurrentGlucoseSource.getFresh(maxAgeMillis, resolvedSensorId, includeEstimates = allowEstimates)
        val isMmol = Applic.unit == 1
        val now = System.currentTimeMillis()
        val liveHistoryWindowMs = liveHistoryWindowMs(
            historyWindowMs.coerceAtLeast(LIVE_CONTEXT_WINDOW_MS),
            smoothingMode.causal
        )
        val historyStart = when {
            current != null && current.timeMillis > 0L -> (current.timeMillis - liveHistoryWindowMs).coerceAtLeast(0L)
            // With no live cache the newest history row can lag the wall clock. Supply
            // enough history for a full trend window anchored at that row, as below.
            preferIncomingSample -> now - 2 * liveHistoryWindowMs
            else -> now - liveHistoryWindowMs
        }
        val rawRecentPoints = try {
            NotificationHistorySource.getDisplayHistory(historyStart, isMmol, resolvedSensorId)
        } catch (_: Throwable) {
            emptyList()
        }
        val recentPoints = if (allowEstimates) {
            rawRecentPoints
        } else {
            rawRecentPoints.filter { it.source != GlucoseReadingSource.SENSOR_ESTIMATE }
        }
        // The causal filter loads a longer window than the caller asked for. With no live sample,
        // a point only that longer window reaches must not become the current value; within
        // [historyWindowMs] the last reading is shown as before, whatever the smoothing.
        val presentationCurrent = if (allowEstimates && !Applic.isWearable &&
            CurrentGlucoseSource.supportsStoredEstimates(resolvedSensorId) &&
            !CloneSensorRegistry.isCloneSensor(resolvedSensorId)
        ) {
            currentWithStoredEstimate(current, recentPoints, resolvedSensorId, now, maxAgeMillis, isMmol)
        } else current
        if (presentationCurrent == null && !hasReadingWithin(recentPoints, now, historyWindowMs)) return null
        val viewMode = resolveSensorViewMode(resolvedSensorId)
        return resolveReading(
            current = presentationCurrent,
            recentPoints = recentPoints,
            historyStart = historyStart,
            viewMode = viewMode,
            isMmol = isMmol,
            smoothingMode = smoothingMode,
            sensorId = resolvedSensorId,
            preferIncomingSample = preferIncomingSample,
            preserveSameMinuteRaw = preferIncomingSample
        )
    }

    internal fun currentWithStoredEstimate(
        current: CurrentGlucoseSource.Snapshot?,
        history: List<GlucosePoint>,
        sensorId: String?,
        now: Long,
        maxAgeMs: Long,
        isMmol: Boolean,
    ): CurrentGlucoseSource.Snapshot? {
        fun matchesSensor(point: GlucosePoint): Boolean =
            point.sensorSerial == null || SensorIdentity.matches(point.sensorSerial, sensorId)

        fun eligible(point: GlucosePoint): Boolean =
            point.timestamp > 0L && kotlin.math.abs(now - point.timestamp) <= maxAgeMs &&
                matchesSensor(point) && GlucoseValuePlausibility.isPlausibleDisplayValue(point.value, isMmol)

        fun preferMeasured(point: GlucosePoint): CurrentGlucoseSource.Snapshot? {
            if (current?.source != GlucoseReadingSource.SENSOR_ESTIMATE || point.timestamp < current.timeMillis) {
                return current
            }
            // Anchor to the stored measurement; replay's resolved value and rate belong to the old estimate.
            return CurrentGlucoseSource.Snapshot(
                point.timestamp, "", point.value, point.rawValue, rate = Float.NaN,
                sensorId = sensorId, sensorGen = 0, index = 0, source = "history",
            )
        }

        val newest = history.lastOrNull(::eligible) ?: return current
        if (newest.source != GlucoseReadingSource.SENSOR_ESTIMATE) return preferMeasured(newest)
        val nearbyMeasured = history.lastOrNull {
            it.source != GlucoseReadingSource.SENSOR_ESTIMATE && matchesSensor(it) &&
                it.timestamp > newest.timestamp - WearEstimateHistoryStore.NEAR_DUPLICATE_WINDOW_MS
        }
        if (nearbyMeasured != null) {
            return if (eligible(nearbyMeasured)) preferMeasured(nearbyMeasured) else current
        }
        if (current?.source == GlucoseReadingSource.SENSOR_ESTIMATE) {
            return if (newest.timestamp > current.timeMillis) current.copy(
                timeMillis = newest.timestamp,
                valueText = "",
                numericValue = newest.value,
                rawNumericValue = newest.rawValue,
                // A resolved replay value belongs to the previous estimate, not the new sample.
                calibratedNumericValue = Float.NaN,
            ) else current
        }
        val estimate = CurrentGlucoseSource.Snapshot(
            newest.timestamp, "", newest.value, newest.rawValue, rate = Float.NaN,
            sensorId = sensorId, sensorGen = 0, index = 0, source = GlucoseReadingSource.SENSOR_ESTIMATE,
        )
        return CurrentGlucoseSource.preferFresherEstimate(current, estimate)
    }

    @JvmStatic
    @JvmOverloads
    fun resolveIncomingReading(
        liveNumericValue: Float,
        rate: Float,
        targetTimeMillis: Long,
        preferredSensorId: String? = null,
        sensorGen: Int = 0,
        index: Int = 0,
        source: String = "incoming",
        historyWindowMs: Long = DEFAULT_HISTORY_WINDOW_MS
    ): Snapshot? = resolveIncomingReading(
        reading = LiveReadingLanes.stock(liveNumericValue, Float.NaN),
        rate = rate,
        targetTimeMillis = targetTimeMillis,
        preferredSensorId = preferredSensorId,
        sensorGen = sensorGen,
        index = index,
        source = source,
        historyWindowMs = historyWindowMs
    )

    /**
     * A reading that has not necessarily reached history yet, resolved exactly as
     * [resolveCurrent] would resolve it once it is the current one. The two used
     * to be separate copies, and the alert engine switches between them from one
     * tick to the next: any difference fires an alert and clears it again.
     * [preferIncomingSample] prevents a neighboring history timestamp from replacing
     * a known live sample while its storage write is pending. Earlier samples still
     * participate in configured smoothing and trend estimation, but chunk collapsing
     * cannot remove the incoming sample from live publication.
     */
    @JvmStatic
    @JvmOverloads
    fun resolveIncomingReading(
        reading: LiveReadingLanes,
        rate: Float,
        targetTimeMillis: Long,
        preferredSensorId: String? = null,
        sensorGen: Int = 0,
        index: Int = 0,
        source: String = "incoming",
        historyWindowMs: Long = DEFAULT_HISTORY_WINDOW_MS,
        preferIncomingSample: Boolean = false
    ): Snapshot? {
        if (!reading.hasValue || targetTimeMillis <= 0L) {
            return null
        }
        val resolvedSensorId = preferredSensorId ?: SensorIdentity.resolveMainSensor()
        val isMmol = Applic.unit == 1
        val smoothingMode = localSmoothingMode()
        val liveHistoryWindowMs = liveHistoryWindowMs(
            historyWindowMs.coerceAtLeast(LIVE_CONTEXT_WINDOW_MS),
            smoothingMode.causal
        )
        val historyStart = (targetTimeMillis - liveHistoryWindowMs).coerceAtLeast(0L)
        val recentPoints = try {
            NotificationHistorySource.getDisplayHistory(historyStart, isMmol, resolvedSensorId)
        } catch (_: Throwable) {
            emptyList()
        }
        val current = CurrentGlucoseSource.Snapshot.of(
            reading = reading,
            timeMillis = targetTimeMillis,
            valueText = "",
            rate = rate,
            sensorId = resolvedSensorId,
            sensorGen = sensorGen,
            index = index,
            source = source
        )
        return resolveSnapshot(
            current = current,
            recentPoints = recentPoints,
            historyStart = historyStart,
            viewMode = resolveSensorViewMode(resolvedSensorId),
            isMmol = isMmol,
            smoothingMode = smoothingMode,
            sensorId = resolvedSensorId,
            preferIncomingSample = preferIncomingSample
        )
    }

    /** The part of both resolutions that touches no storage. */
    internal fun resolveSnapshot(
        current: CurrentGlucoseSource.Snapshot?,
        recentPoints: List<GlucosePoint>,
        historyStart: Long,
        viewMode: Int,
        isMmol: Boolean,
        smoothingMode: SmoothingMode,
        sensorId: String?,
        preferIncomingSample: Boolean = false,
        nowMillis: Long = System.currentTimeMillis()
    ): Snapshot? = resolveReading(
        current, recentPoints, historyStart, viewMode, isMmol, smoothingMode,
        sensorId, preferIncomingSample, nowMillis
    )?.snapshot

    internal fun resolveReading(
        current: CurrentGlucoseSource.Snapshot?,
        recentPoints: List<GlucosePoint>,
        historyStart: Long,
        viewMode: Int,
        isMmol: Boolean,
        smoothingMode: SmoothingMode,
        sensorId: String?,
        preferIncomingSample: Boolean = false,
        nowMillis: Long = System.currentTimeMillis(),
        preserveSameMinuteRaw: Boolean = false
    ): ResolvedReading? {
        // Native current caches can omit Raw although that same measurement is already
        // in history under its minute-aligned timestamp. Enrich only that minute; an
        // older minute is a different reading and cannot supply the outgoing Raw lane.
        val rawHistory = if (preserveSameMinuteRaw && current != null &&
            !GlucoseValuePlausibility.isPlausibleDisplayValue(current.rawNumericValue, isMmol)
        ) recentPoints.lastOrNull {
            it.timestamp <= current.timeMillis &&
                it.timestamp / 60_000L == current.timeMillis / 60_000L &&
                (it.sensorSerial == null || SensorIdentity.matches(it.sensorSerial, sensorId)) &&
                GlucoseValuePlausibility.isPlausibleDisplayValue(it.rawValue, isMmol)
        } else null
        val live = if (rawHistory != null) current?.copy(rawNumericValue = rawHistory.rawValue) else current
        // The enriched live point replaces its minute-aligned source; counting both
        // would give one sensor measurement two votes in the fit.
        val history = if (rawHistory != null) recentPoints.filterNot { it === rawHistory } else recentPoints
        val processedPoints = prepareRecentPointsForCurrent(
            recentPoints = if (preferIncomingSample && live != null) {
                history.filter { it.timestamp <= live.timeMillis }
            } else history,
            current = live,
            historyStart = historyStart,
            viewMode = viewMode,
            smoothAllData = smoothingMode.smoothAllData,
            smoothingMinutes = smoothingMode.smoothingMinutes,
            collapseChunks = smoothingMode.collapseChunks,
            nowMillis = nowMillis,
            preferIncomingSample = preferIncomingSample,
            causal = smoothingMode.causal,
            mgdlPerUnit = if (isMmol) MGDL_PER_MMOLL else 1f
        )
        val targetTime = exchangeTargetTimeMillis(
            collapseChunks = smoothingMode.collapseChunks && !preferIncomingSample,
            processedPoints = processedPoints,
            liveTimeMillis = live?.timeMillis
        )
        val initialSnapshot = resolveFromLive(
            liveValueText = live?.valueText,
            liveNumericValue = live?.let { liveLaneValue(it, viewMode) } ?: Float.NaN,
            liveCalibratedValue = live?.calibratedNumericValue ?: Float.NaN,
            rate = live?.rate ?: Float.NaN,
            targetTimeMillis = targetTime,
            sensorId = sensorId,
            sensorGen = live?.sensorGen ?: 0,
            index = live?.index ?: 0,
            source = resolvedPointSource(live, findExactPoint(processedPoints, targetTime), targetTime),
            // A known live sample must not borrow a neighboring minute's glucose
            // (or its raw lane). Keep the full series for smoothing and trends.
            recentPoints = if (preferIncomingSample) {
                processedPoints.filter { it.timestamp == targetTime }
            } else processedPoints,
            viewMode = viewMode,
            isMmol = isMmol
        ) ?: return null
        val trendPoints = DisplayTrendSource.augmentHistory(
            historyPoints = processedPoints,
            current = initialSnapshot,
            activeSensorSerial = sensorId,
            startTimeMs = historyStart
        )
        val canonicalRate = DisplayTrendSource.resolveArrowRate(
            recentPoints = trendPoints,
            current = initialSnapshot,
            viewMode = viewMode,
            isMmol = isMmol,
            fallbackRate = live?.rate ?: Float.NaN
        )
        return ResolvedReading(initialSnapshot.copy(rate = canonicalRate), processedPoints, recentPoints)
    }

    private fun resolvedPointSource(
        live: CurrentGlucoseSource.Snapshot?,
        point: GlucosePoint?,
        targetTime: Long,
    ): String = when {
        point?.source == GlucoseReadingSource.SENSOR_ESTIMATE -> GlucoseReadingSource.SENSOR_ESTIMATE
        live != null && live.source != GlucoseReadingSource.SENSOR_ESTIMATE -> live.source
        point != null -> "history"
        live?.timeMillis == targetTime -> live.source
        else -> "none"
    }

    /** The live value for the lane this view mode shows first. */
    private fun liveLaneValue(current: CurrentGlucoseSource.Snapshot, viewMode: Int): Float {
        val auto = current.numericValue.takeIf { it.isFinite() && it > 0.1f }
        val raw = current.rawNumericValue.takeIf { it.isFinite() && it > 0.1f }
        return (if (isRawPrimary(viewMode)) raw ?: auto else auto ?: raw) ?: Float.NaN
    }

    /**
     * The timestamp a snapshot is resolved for. With collapse on, the series has been cut
     * down to the last point of each *completed* bucket, so the newest surviving point is up
     * to one interval behind the live reading and the snapshot carries that point's time.
     * With it off the live reading's own time wins.
     */
    internal fun exchangeTargetTimeMillis(
        collapseChunks: Boolean,
        processedPoints: List<GlucosePoint>,
        liveTimeMillis: Long?
    ): Long = if (collapseChunks) {
        processedPoints.lastOrNull()?.timestamp ?: liveTimeMillis ?: 0L
    } else {
        liveTimeMillis ?: processedPoints.lastOrNull()?.timestamp ?: 0L
    }

    internal fun prepareRecentPointsForCurrent(
        recentPoints: List<GlucosePoint>,
        current: CurrentGlucoseSource.Snapshot?,
        historyStart: Long,
        viewMode: Int,
        smoothAllData: Boolean,
        smoothingMinutes: Int,
        collapseChunks: Boolean,
        nowMillis: Long = System.currentTimeMillis(),
        preferIncomingSample: Boolean = false,
        causal: Boolean = false,
        mgdlPerUnit: Float = 1f
    ): List<GlucosePoint> {
        val pointsWithCurrent = mergeLivePoint(recentPoints, current, historyStart, viewMode, preferIncomingSample)
        val smoothed = when {
            !smoothAllData -> pointsWithCurrent
            causal -> DataSmoothing.smoothNativePointsCausal(
                pointsWithCurrent,
                smoothingMinutes,
                false,
                mgdlPerUnit,
                nowMillis
            )
            else -> DataSmoothing.smoothNativePoints(
                pointsWithCurrent,
                smoothingMinutes,
                0,
                nowMillis
            )
        }
        // Chunk collapsing is presentation thinning, smoothed or not. A known incoming
        // sample must remain available at its own timestamp for live publication.
        val collapseMinutes = if (collapseChunks && !preferIncomingSample) {
            DataSmoothing.collapseIntervalMinutes(smoothingMinutes)
        } else {
            0
        }
        return if (collapseMinutes > 0) {
            DataSmoothing.collapsePointsForDisplay(smoothed, collapseMinutes, nowMillis)
        } else {
            smoothed
        }
    }

    private fun localSmoothingMode(): SmoothingMode {
        val context = Applic.app
        return localSmoothingMode(
            smoothingMinutes = DataSmoothing.getMinutes(context),
            targets = DataSmoothing.targets(context),
            causal = DataSmoothing.useCausalFilter(context)
        )
    }

    internal fun localSmoothingMode(
        smoothingMinutes: Int,
        targets: DataSmoothing.Targets,
        causal: Boolean = false
    ): SmoothingMode = SmoothingMode(
        smoothAllData = DataSmoothing.localSmoothingMinutes(smoothingMinutes, targets) > 0,
        smoothingMinutes = smoothingMinutes,
        collapseChunks = DataSmoothing.localCollapseMinutes(smoothingMinutes, targets) > 0,
        causal = causal
    )

    private fun exchangeSmoothingMode(): SmoothingMode {
        val context = Applic.app
        return exchangeSmoothingMode(
            smoothingMinutes = DataSmoothing.getMinutes(context),
            targets = DataSmoothing.targets(context),
            causal = DataSmoothing.useCausalFilter(context)
        )
    }

    /**
     * An exchange snapshot is smoothed per the exchange settings but never collapsed: it is the
     * newest reading under its own timestamp. "Fewer readings" is applied as a rate limit
     * on the way out ([DataSmoothing.exchangeThrottleIntervalMinutes]), not by resolving the
     * snapshot at the last point of a completed chunk. Every exchange destination — including the
     * xDrip/xInfuus loop feed — shares this one mode; there is no separate loop-feed variant.
     */
    internal fun exchangeSmoothingMode(
        smoothingMinutes: Int,
        graphOnly: Boolean,
        exchangeOutputsOnly: Boolean,
        collapseChunks: Boolean,
        causal: Boolean = false
    ): SmoothingMode = exchangeSmoothingMode(
        smoothingMinutes,
        DataSmoothing.legacyTargets(graphOnly, exchangeOutputsOnly, collapseChunks),
        causal
    )

    internal fun exchangeSmoothingMode(
        smoothingMinutes: Int,
        targets: DataSmoothing.Targets,
        causal: Boolean = false
    ): SmoothingMode = SmoothingMode(
        smoothAllData = DataSmoothing.exchangeSmoothingMinutes(smoothingMinutes, targets) > 0,
        smoothingMinutes = smoothingMinutes,
        collapseChunks = false,
        causal = causal
    )

    @JvmStatic
    fun getFreshNotGlucose(maxAgeMillis: Long): notGlucose? {
        val snapshot = resolveCurrent(maxAgeMillis) ?: return null
        return notGlucose(snapshot.timeMillis, snapshot.primaryStr, snapshot.rate, snapshot.sensorGen)
    }

    @JvmStatic
    fun getFreshNotGlucose(): notGlucose? = getFreshNotGlucose(Notify.glucosetimeout)

    @JvmStatic
    fun resolveFromLive(
        liveValueText: String?,
        liveNumericValue: Float,
        rate: Float,
        targetTimeMillis: Long,
        sensorId: String?,
        sensorGen: Int,
        index: Int,
        source: String,
        recentPoints: List<GlucosePoint>,
        viewMode: Int,
        isMmol: Boolean
    ): Snapshot? =
        resolveFromLive(
            liveValueText = liveValueText,
            liveNumericValue = liveNumericValue,
            liveCalibratedValue = Float.NaN,
            rate = rate,
            targetTimeMillis = targetTimeMillis,
            sensorId = sensorId,
            sensorGen = sensorGen,
            index = index,
            source = source,
            recentPoints = recentPoints,
            viewMode = viewMode,
            isMmol = isMmol
        )

    @JvmStatic
    fun resolveFromLive(
        liveValueText: String?,
        liveNumericValue: Float,
        liveCalibratedValue: Float = Float.NaN,
        rate: Float,
        targetTimeMillis: Long,
        sensorId: String?,
        sensorGen: Int,
        index: Int,
        source: String,
        recentPoints: List<GlucosePoint>,
        viewMode: Int,
        isMmol: Boolean
    ): Snapshot? {
        val exactMatch = findExactPoint(recentPoints, targetTimeMillis)
        val match = exactMatch ?: recentPoints.lastOrNull()
        val isRawMode = isRawPrimary(viewMode)
        val liveValue = liveNumericValue.takeIf { it.isFinite() && it > 0.1f }

        var autoValue = match?.value?.takeIf { it.isFinite() && it > 0.1f } ?: Float.NaN
        var rawValue = match?.rawValue?.takeIf { it.isFinite() && it > 0.1f } ?: Float.NaN

        val canUseLiveAsLaneFallback = exactMatch == null

        if (canUseLiveAsLaneFallback && !autoValue.isFinite() && !isRawMode && liveValue != null) {
            autoValue = liveValue
        }
        if (canUseLiveAsLaneFallback && !rawValue.isFinite() && isRawMode && liveValue != null) {
            rawValue = liveValue
        }

        val importedCalibratedValue = liveCalibratedValue
            .takeIf { it.isFinite() && it > 0.1f }
        val displayValues = exactMatch?.let { point ->
            val hideInitialWhenCalibrated = shouldHideInitialWhenCalibrated()
            if (importedCalibratedValue != null) {
                DisplayValueResolver.resolve(
                    autoValue = point.value,
                    rawValue = point.rawValue,
                    viewMode = viewMode,
                    isMmol = isMmol,
                    unitLabel = "",
                    calibratedValue = importedCalibratedValue,
                    hideInitialWhenCalibrated = hideInitialWhenCalibrated
                )
            } else {
                resolveDisplayValuesForPoint(
                    point = point,
                    viewMode = viewMode,
                    isMmol = isMmol,
                    sensorId = sensorId
                )
            }
        } ?: run {
            val hideInitialWhenCalibrated = shouldHideInitialWhenCalibrated()
            val calibratedValue = importedCalibratedValue ?: resolveCalibratedValue(
                liveValue = liveValue,
                autoValue = autoValue,
                rawValue = rawValue,
                sensorId = sensorId,
                viewMode = viewMode,
                targetTimeMillis = targetTimeMillis,
                allowLiveFallback = exactMatch == null
            )

            DisplayValueResolver.resolve(
                autoValue = autoValue,
                rawValue = rawValue,
                viewMode = viewMode,
                isMmol = isMmol,
                unitLabel = "",
                calibratedValue = calibratedValue,
                hideInitialWhenCalibrated = calibratedValue != null && hideInitialWhenCalibrated
            )
        }

        val resolvedTime = when {
            targetTimeMillis > 0L -> targetTimeMillis
            match != null -> match.timestamp
            else -> 0L
        }
        if (resolvedTime <= 0L || !displayValues.primaryValue.isFinite() || displayValues.primaryValue <= 0f) {
            return null
        }

        val sharedMgdl = resolveSharedMgdl(
            sensorId = sensorId,
            autoValue = autoValue,
            rawValue = rawValue,
            calibratedValue = liveCalibratedValue,
            targetTimeMillis = resolvedTime,
            isMmol = isMmol
        )
        val sharedDisplayValue = if (sharedMgdl > 0) {
            if (isMmol) sharedMgdl / MGDL_PER_MMOLL else sharedMgdl.toFloat()
        } else {
            0f
        }

        return Snapshot(
            timeMillis = resolvedTime,
            rate = rate,
            sensorId = sensorId,
            sensorGen = sensorGen,
            index = index,
            viewMode = viewMode,
            source = source,
            autoValue = autoValue,
            rawValue = rawValue,
            sharedDisplayValue = sharedDisplayValue,
            sharedMgdl = sharedMgdl,
            isMmol = isMmol,
            displayValues = displayValues
        )
    }

    private fun resolveCalibratedValue(
        liveValue: Float?,
        autoValue: Float,
        rawValue: Float,
        sensorId: String?,
        viewMode: Int,
        targetTimeMillis: Long,
        allowLiveFallback: Boolean
    ): Float? {
        val isRawMode = isRawPrimary(viewMode)
        if (!shouldApplyDisplayCalibration(isRawMode, sensorId)) {
            if (allowLiveFallback && liveValue != null && shouldApplyDisplayCalibration(isRawMode, null)) {
                val fallbackCalibrated = CalibrationAccess.getCalibratedValue(
                    liveValue,
                    targetTimeMillis,
                    isRawMode,
                    false,
                    null
                )
                return fallbackCalibrated.takeIf { it.isFinite() && it > 0.1f } ?: liveValue
            }
            return null
        }
        val baseValue = (if (isRawMode) rawValue else autoValue).takeIf { it.isFinite() && it > 0.1f }
            ?: autoValue.takeIf { it.isFinite() && it > 0.1f }
            ?: rawValue.takeIf { it.isFinite() && it > 0.1f }
            ?: liveValue?.takeIf { allowLiveFallback && it.isFinite() && it > 0.1f }
            ?: return null

        val calibratedValue = CalibrationAccess.getCalibratedValue(
            baseValue,
            targetTimeMillis,
            isRawMode,
            false,
            sensorId
        )
        return calibratedValue.takeIf { it.isFinite() && it > 0.1f }
            ?: liveValue?.takeIf { allowLiveFallback && it.isFinite() && it > 0.1f }
    }

    internal fun resolveDisplayValuesForPoint(
        point: GlucosePoint,
        viewMode: Int,
        isMmol: Boolean,
        sensorId: String?
    ): DisplayValues {
        val isRawMode = isRawPrimary(viewMode)
        val calibratedValue = if (shouldApplyDisplayCalibration(isRawMode, sensorId)) {
            val baseValue = if (isRawMode) point.rawValue else point.value
            if (baseValue.isFinite() && baseValue > 0.1f) {
                CalibrationAccess.getCalibratedValue(
                    baseValue,
                    point.timestamp,
                    isRawMode,
                    false,
                    sensorId
                ).takeIf { it.isFinite() && it > 0.1f }
            } else {
                null
            }
        } else {
            null
        }
        return DisplayValueResolver.resolve(
            autoValue = point.value,
            rawValue = point.rawValue,
            viewMode = viewMode,
            isMmol = isMmol,
            unitLabel = "",
            calibratedValue = calibratedValue,
            hideInitialWhenCalibrated = calibratedValue != null && shouldHideInitialWhenCalibrated()
        )
    }

    private fun mergeLivePoint(
        points: List<GlucosePoint>,
        current: CurrentGlucoseSource.Snapshot?,
        historyStart: Long,
        viewMode: Int,
        preferIncomingSample: Boolean
    ): List<GlucosePoint> {
        if (current == null || current.timeMillis < historyStart) {
            return points
        }
        val latestHistory = points.lastOrNull()
        if (latestHistory != null &&
            kotlin.math.abs(latestHistory.timestamp - current.timeMillis) <= MATCH_WINDOW_MS &&
            (!preferIncomingSample || latestHistory.timestamp == current.timeMillis) &&
            (latestHistory.source == GlucoseReadingSource.SENSOR_ESTIMATE) ==
                (current.source == GlucoseReadingSource.SENSOR_ESTIMATE) &&
            (current.source != GlucoseReadingSource.SENSOR_ESTIMATE ||
                latestHistory.timestamp == current.timeMillis) &&
            hasUsableDisplayLane(latestHistory, viewMode)
        ) {
            return points
        }
        val liveAuto = current.numericValue.takeIf { it.isFinite() && it > 0.1f } ?: Float.NaN
        val liveRawDirect = current.rawNumericValue.takeIf { it.isFinite() && it > 0.1f }
        // liveRawIsFallback signals to preferRicherLivePoint that, on an exact
        // timestamp merge, history's raw should win — the candidate has no real
        // raw to contribute. It is intentionally NOT baked into the candidate's
        // own rawValue: doing so would put the auto value into the raw lane,
        // and a non-exact insertion (Sibionics live arriving offset from history)
        // would surface that auto-as-raw lie in raw-primary modes (1, 3) and
        // shadow the real history raw via findExactPoint.
        val liveRawIsFallback = liveRawDirect == null && isRawPrimary(viewMode) &&
            liveAuto.isFinite() && liveAuto > 0.1f
        if ((!liveAuto.isFinite() || liveAuto <= 0.1f) && liveRawDirect == null) {
            return points
        }

        val candidate = GlucosePoint(
            current.timeMillis,
            liveAuto.takeIf { it.isFinite() && it > 0.1f } ?: 0f,
            liveRawDirect ?: 0f
        ).also {
            it.sensorSerial = current.sensorId
            if (current.source == GlucoseReadingSource.SENSOR_ESTIMATE) {
                it.source = GlucoseReadingSource.SENSOR_ESTIMATE
            }
        }
        if (points.isEmpty()) {
            return listOf(candidate)
        }

        val merged = ArrayList<GlucosePoint>(points.size + 1)
        var inserted = false
        points.forEach { point ->
            if (!inserted && candidate.timestamp <= point.timestamp) {
                if (candidate.timestamp == point.timestamp) {
                    merged.add(preferRicherLivePoint(point, candidate, liveRawIsFallback))
                    inserted = true
                    return@forEach
                }
                merged.add(candidate)
                inserted = true
            }
            merged.add(point)
        }
        if (!inserted) {
            merged.add(candidate)
        }
        return merged
    }

    internal fun preferRicherLivePoint(
        historyPoint: GlucosePoint,
        livePoint: GlucosePoint,
        liveRawIsFallback: Boolean
    ): GlucosePoint {
        val liveEstimate = livePoint.source == GlucoseReadingSource.SENSOR_ESTIMATE
        val historyEstimate = historyPoint.source == GlucoseReadingSource.SENSOR_ESTIMATE
        if (liveEstimate != historyEstimate) {
            // Different samples at one timestamp: never combine estimate and measured lanes.
            return if (liveEstimate) historyPoint else livePoint
        }
        val liveValue = livePoint.value.takeIf { it.isFinite() && it > 0.1f }
        val mergedValue = liveValue ?: historyPoint.value
        val historyRawIsValid = historyPoint.rawValue.isFinite() && historyPoint.rawValue > 0.1f
        val mergedRawValue = if (liveRawIsFallback && historyRawIsValid) {
            historyPoint.rawValue
        } else {
            livePoint.rawValue.takeIf { it.isFinite() && it > 0.1f }
                ?: historyPoint.rawValue
        }
        val merged = GlucosePoint(historyPoint.timestamp, mergedValue, mergedRawValue)
        merged.color = historyPoint.color
        merged.sensorSerial = historyPoint.sensorSerial ?: livePoint.sensorSerial
        merged.source = if (liveValue != null) livePoint.source else historyPoint.source
        merged.sealedDisplayValue = historyPoint.sealedDisplayValue
        merged.sealedDisplayViewMode = historyPoint.sealedDisplayViewMode
        return merged
    }

    private fun hasUsableDisplayLane(point: GlucosePoint, viewMode: Int): Boolean {
        val autoValid = point.value.isFinite() && point.value > 0.1f
        val rawValid = point.rawValue.isFinite() && point.rawValue > 0.1f
        return when (viewMode) {
            2, 3 -> autoValid && rawValid
            else -> if (isRawPrimary(viewMode)) rawValid || autoValid else autoValid || rawValid
        }
    }

    private fun shouldHideInitialWhenCalibrated(): Boolean {
        return CalibrationAccess.shouldHideInitialWhenCalibrated()
    }

    private fun shouldApplyDisplayCalibration(isRawMode: Boolean, sensorId: String?): Boolean {
        return !CalibrationAccess.shouldOverwriteSensorValues() &&
            CalibrationAccess.hasActiveCalibration(isRawMode, sensorId)
    }

    private fun isRawPrimary(viewMode: Int): Boolean = viewMode == 1 || viewMode == 3

    private fun matchesSensor(candidate: String?, expected: String?): Boolean {
        if (expected.isNullOrBlank()) {
            return true
        }
        return SensorIdentity.matches(candidate, expected)
    }

    internal fun findExactPoint(points: List<GlucosePoint>, targetTimeMillis: Long): GlucosePoint? {
        if (points.isEmpty()) {
            return null
        }
        if (targetTimeMillis <= 0L) {
            return points.lastOrNull { it.rawValue.isFinite() && it.rawValue > 0.1f }
                ?: points.lastOrNull()
        }
        // Prefer the latest point in the match window that carries a valid raw
        // lane. mergeLivePoint splices a synthetic live candidate at current.time
        // with rawValue=0 for sources that don't expose live raw (native Sibionics).
        // Without this preference, that candidate would shadow a slightly earlier
        // real history point that has both lanes — silently dropping the secondary
        // lane in every snapshot consumer (notification, widgets, AOD, overlays).
        val withinWindow = points.filter {
            kotlin.math.abs(it.timestamp - targetTimeMillis) <= MATCH_WINDOW_MS
        }
        if (withinWindow.isEmpty()) return null
        val atTimestamp = withinWindow.lastOrNull { it.timestamp == targetTimeMillis }
        if (atTimestamp?.source == GlucoseReadingSource.SENSOR_ESTIMATE) return atTimestamp
        val compatible = if (atTimestamp != null) {
            withinWindow.filter { it.source != GlucoseReadingSource.SENSOR_ESTIMATE }
        } else withinWindow
        return compatible.lastOrNull { it.rawValue.isFinite() && it.rawValue > 0.1f }
            ?: compatible.last()
    }

    /**
     * Canonical per-sensor view mode (auto/raw/auto+raw/raw+auto) resolution,
     * shared by every multi-sensor surface so the dashboard, notification and
     * hero card always agree.
     */
    @JvmStatic
    fun resolveViewModeForSensor(sensorName: String?): Int = resolveSensorViewMode(sensorName)

    /**
     * Updates the same resolved driver identity used by [resolveViewModeForSensor].
     *
     * The persisted store is always written, not just the driver and native
     * copies. On a watch following a phone-held sensor there is no local driver
     * and often no native data pointer either, so every earlier path returned
     * false and the mode control did nothing at all.
     */
    @JvmStatic
    fun setViewModeForSensor(sensorName: String?, mode: Int): Boolean {
        val normalized = tk.glucodata.drivers.ManagedSensorViewModeStore.sanitize(mode)
        if (sensorName.isNullOrEmpty()) {
            return false
        }
        tk.glucodata.drivers.ManagedSensorViewModeStore.write(Applic.app, sensorName, normalized)
        tk.glucodata.drivers.ManagedSensorRuntime.resolveDriver(sensorName)?.let { driver ->
            driver.viewMode = normalized
            val ptr = driver.getManagedUiSnapshot()?.dataptr ?: 0L
            if (ptr != 0L) {
                runCatching { Natives.setViewMode(ptr, normalized) }
            }
            return true
        }
        // A managed driver's native mirror may survive while its BLE callback
        // is absent. Updating by identity needs no callback pointer or new shell.
        runCatching {
            Natives.setSensorViewMode(SensorIdentity.resolveNativeSensorName(sensorName), normalized)
        }
        if (SensorIdentity.hasNativeSensorBacking(sensorName)) {
            runCatching {
                val dataptr = Natives.getdataptr(sensorName)
                if (dataptr != 0L) {
                    Natives.setViewMode(dataptr, normalized)
                }
            }
        }
        return true
    }

    /** Native exports already have a mode; retain it when no managed choice exists. */
    @JvmStatic
    fun resolveViewModeForNativeExport(sensorName: String?, nativeViewMode: Int): Int =
        resolveSensorViewMode(sensorName, nativeViewMode)

    private fun resolveSensorViewMode(sensorName: String?, nativeViewMode: Int? = null): Int {
        if (sensorName.isNullOrEmpty()) {
            return nativeViewMode ?: 0
        }
        tk.glucodata.drivers.ManagedSensorRuntime.resolveUiSnapshot(sensorName, sensorName)
            ?.let { return it.viewMode }
        // No live driver: the persisted choice outranks native. Native only
        // carries a mode for sensors this device streams itself, so on a watch
        // following a phone-held sensor it reports a permanent 0 and used to
        // shadow whatever the user picked. Every writer keeps the store current.
        tk.glucodata.drivers.ManagedSensorViewModeStore.readOrNull(Applic.app, sensorName)
            ?.let { return it }
        if (nativeViewMode != null) {
            return nativeViewMode
        }
        if (!SensorIdentity.hasNativeSensorBacking(sensorName)) {
            return 0
        }
        return try {
            val snapshot = Natives.getSensorUiSnapshot(sensorName)
            if (snapshot != null && snapshot.size >= 2) snapshot[1].toInt() else 0
        } catch (_: Throwable) {
            0
        }
    }

    private fun resolveSharedMgdl(
        sensorId: String?,
        autoValue: Float,
        rawValue: Float,
        calibratedValue: Float,
        targetTimeMillis: Long,
        isMmol: Boolean
    ): Int {
        val importedCalibratedMgdl = displayToMgdl(calibratedValue, isMmol)
        if (importedCalibratedMgdl > 0) {
            return importedCalibratedMgdl
        }

        val calibratedAuto = calibrateForShare(sensorId, autoValue, targetTimeMillis, false)
        if (calibratedAuto > 0f) {
            return displayToMgdl(calibratedAuto, isMmol)
        }

        val calibratedRaw = calibrateForShare(sensorId, rawValue, targetTimeMillis, true)
        if (calibratedRaw > 0f) {
            return displayToMgdl(calibratedRaw, isMmol)
        }

        val nativeAutoMgdl = resolveNativeAutoMgdl(sensorId, isMmol)
        if (nativeAutoMgdl > 0) {
            return nativeAutoMgdl
        }

        val autoMgdl = displayToMgdl(autoValue, isMmol)
        if (autoMgdl > 0) {
            return autoMgdl
        }

        val rawMgdl = displayToMgdl(rawValue, isMmol)
        return rawMgdl.coerceAtLeast(0)
    }

    private fun calibrateForShare(
        sensorId: String?,
        baseValue: Float,
        targetTimeMillis: Long,
        isRawMode: Boolean
    ): Float {
        if (!baseValue.isFinite() || baseValue <= 0f) {
            return 0f
        }
        if (!shouldApplyDisplayCalibration(isRawMode, sensorId)) {
            return 0f
        }
        val calibrated = CalibrationAccess.getCalibratedValue(
            baseValue,
            targetTimeMillis,
            isRawMode,
            false,
            sensorId
        )
        return calibrated.takeIf { it.isFinite() && it > 0f } ?: 0f
    }

    private fun resolveNativeAutoMgdl(sensorId: String?, isMmol: Boolean): Int {
        if (!SensorIdentity.hasNativeSensorBacking(sensorId)) {
            return 0
        }
        val latest = try {
            Natives.lastglucose()
        } catch (_: Throwable) {
            null
        } ?: return 0
        if (!SensorIdentity.matches(latest.sensorid, sensorId)) {
            return 0
        }
        val latestValue = GlucoseValueParser.parseFirst(latest.value)
            ?.takeIf { it.isFinite() && it > 0f }
            ?: return 0
        return displayToMgdl(latestValue, isMmol)
    }

    private fun displayToMgdl(value: Float, isMmol: Boolean): Int {
        if (!value.isFinite() || value <= 0f) {
            return 0
        }
        return (if (isMmol) value * MGDL_PER_MMOLL else value).roundToInt()
    }
}
