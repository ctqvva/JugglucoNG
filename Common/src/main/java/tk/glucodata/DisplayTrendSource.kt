package tk.glucodata

object DisplayTrendSource {
    /**
     * How much history the trend consumers keep on hand. This is a supply ceiling, not
     * the estimator's window: TrendEngine picks its own window from the sensor's cadence
     * and narrows this list further. It only has to be at least the estimator's longest
     * possible window (TrendEngine.MAX_WINDOW_MIN, 25 min) so a slow sensor is never
     * quietly served less history than it asked for. The two live in different source
     * sets, so they cannot share the constant — keep them in step by hand.
     */
    const val TREND_WINDOW_MS = 25L * 60L * 1000L

    @JvmStatic
    fun augmentHistory(
        historyPoints: List<GlucosePoint>?,
        current: CurrentDisplaySource.Snapshot?,
        activeSensorSerial: String?,
        startTimeMs: Long
    ): List<GlucosePoint> {
        val history = historyPoints ?: emptyList()
        if (current == null || current.timeMillis < startTimeMs) {
            return history
        }
        if (activeSensorSerial != null && current.sensorId != null &&
            !SensorIdentity.matches(current.sensorId, activeSensorSerial)
        ) {
            return history
        }

        var autoValue = current.autoValue
        var rawValue = current.rawValue
        if (!autoValue.isFinite() || autoValue <= 0.1f) {
            autoValue = 0f
        }
        if (!rawValue.isFinite() || rawValue <= 0.1f) {
            rawValue = 0f
        }
        if (autoValue <= 0f && rawValue <= 0f) {
            return history
        }

        val candidate = GlucosePoint(current.timeMillis, autoValue, rawValue)
        candidate.sensorSerial = current.sensorId ?: activeSensorSerial
        if (current.source == GlucoseReadingSource.SENSOR_ESTIMATE) {
            candidate.source = GlucoseReadingSource.SENSOR_ESTIMATE
        }
        // The live tail can replace the persisted point of the same minute.
        // Carry that minute's interval and record, never an older sensor's band.
        history.asReversed().firstOrNull { point ->
            point.timestamp / 60_000L == candidate.timestamp / 60_000L &&
                (point.sensorSerial == null || candidate.sensorSerial == null ||
                    SensorIdentity.matches(point.sensorSerial, candidate.sensorSerial))
        }?.let { point ->
            candidate.uncertainty = point.uncertainty?.shifted(candidate.value - point.value)
            candidate.sealedDisplayValue = point.sealedDisplayValue
            candidate.sealedDisplayViewMode = point.sealedDisplayViewMode
        }
        if (history.isEmpty()) {
            return listOf(candidate)
        }

        val merged = ArrayList<GlucosePoint>(history.size + 1)
        var inserted = false
        history.forEach { point ->
            if (!inserted && candidate.timestamp <= point.timestamp) {
                if (candidate.timestamp == point.timestamp) {
                    val liveEstimate = candidate.source == GlucoseReadingSource.SENSOR_ESTIMATE
                    val storedEstimate = point.source == GlucoseReadingSource.SENSOR_ESTIMATE
                    merged.add(when {
                        liveEstimate != storedEstimate -> if (liveEstimate) point else candidate
                        pointScore(candidate) >= pointScore(point) -> candidate
                        else -> point
                    })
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

    /**
     * [historyPoints] cut at the reading [shown] presents. With Fewer readings on the current
     * value, [CurrentDisplaySource.resolveCurrent] shows the last completed interval's reading,
     * older than the newest stored one; an arrow or Δ beside that value must end there too.
     * Only for surfaces that show [shown] itself, not ones that send the newest reading.
     */
    @JvmStatic
    fun endingAtShown(
        historyPoints: List<GlucosePoint>?,
        shown: CurrentDisplaySource.Snapshot?
    ): List<GlucosePoint> {
        val history = historyPoints ?: return emptyList()
        val shownAt = shown?.timeMillis ?: return history
        if ((history.lastOrNull()?.timestamp ?: Long.MIN_VALUE) <= shownAt) return history
        return history.filter { it.timestamp <= shownAt }
    }

    /**
     * The one point list every trend arrow regresses over: recent history plus
     * the live reading, cut to [TREND_WINDOW_MS] anchored at the newest point.
     *
     * Anchoring at the newest point instead of the wall clock matters: the
     * newest reading lags "now" by up to a full period, so a now-anchored load
     * window keeps or drops the reading sitting at the very edge of the trend
     * window depending on each consumer's own load timing. Two honest
     * consumers then regress over lists that differ by one tail point — a
     * nuance invisible everywhere except at the flat dead zone, where it flips
     * the glyph categorically for a full period.
     */
    @JvmStatic
    fun resolveTrendPoints(
        historyPoints: List<GlucosePoint>?,
        current: CurrentDisplaySource.Snapshot?,
        activeSensorSerial: String?
    ): List<GlucosePoint> {
        val augmented = augmentHistory(historyPoints, current, activeSensorSerial, 0L)
        val newestTimestamp = augmented.lastOrNull()?.timestamp ?: return augmented
        val cutoff = newestTimestamp - TREND_WINDOW_MS
        if (augmented.first().timestamp >= cutoff) {
            return augmented
        }
        return augmented.filter { it.timestamp >= cutoff }
    }

    /** Noise describes live data only, including after a wall-clock rollback. */
    @JvmStatic
    fun isFreshForExchange(timestamp: Long, nowMillis: Long): Boolean =
        timestamp > 0L && timestamp >= nowMillis - Notify.glucosetimeout &&
            timestamp <= nowMillis + Notify.glucosetimeout

    /**
     * The primary series sent by this exchange: the captured history, exchange smoothing,
     * selected lane and software calibration. Never reload current state while sending it.
     */
    @JvmStatic
    fun exchangePoints(reading: CurrentDisplaySource.ResolvedReading?): List<GlucosePoint> {
        if (reading == null) return emptyList()
        val current = reading.snapshot
        val cutoff = current.timeMillis - TREND_WINDOW_MS
        val points = reading.points.filter {
            it.timestamp >= cutoff && it.timestamp < current.timeMillis &&
                (it.sensorSerial == null || SensorIdentity.matches(it.sensorSerial, current.sensorId))
        }.map { point ->
            val primary = CurrentDisplaySource.resolveDisplayValuesForPoint(
                point, current.viewMode, current.isMmol, current.sensorId
            ).primaryValue
            GlucosePoint(point.timestamp, primary)
        }
        // The payload's own primary is authoritative, including imported calibration. The
        // asynchronous history write may not exist yet, or a later reading may already exist.
        return points + GlucosePoint(current.timeMillis, current.primaryValue)
    }

    @JvmStatic
    @JvmOverloads
    fun resolveArrowRate(
        recentPoints: List<GlucosePoint>?,
        current: CurrentDisplaySource.Snapshot?,
        viewMode: Int,
        isMmol: Boolean,
        fallbackRate: Float = 0f
    ): Float {
        val points = recentPoints ?: emptyList()
        val useRaw = viewMode == 1 || viewMode == 3
        if (hasUsableTrendHistory(points, useRaw)) {
            val historyRate = runCatching {
                TrendAccess.calculateVelocity(points, useRaw = useRaw, isMmol = isMmol)
            }.getOrNull()
            if (historyRate != null && historyRate.isFinite()) {
                return historyRate
            }
        }
        return current?.rate?.takeIf { it.isFinite() } ?: fallbackRate
    }

    private fun hasUsableTrendHistory(points: List<GlucosePoint>, useRaw: Boolean): Boolean {
        var usablePoints = 0
        var previousTimestamp = Long.MIN_VALUE
        points.asReversed().forEach { point ->
            val value = if (useRaw) point.rawValue else point.value
            if (!value.isFinite() || value <= 0.1f) {
                return@forEach
            }
            if (usablePoints > 0 && point.timestamp != previousTimestamp) {
                return true
            }
            usablePoints++
            previousTimestamp = point.timestamp
        }
        return false
    }

    private fun pointScore(point: GlucosePoint): Int {
        var score = 0
        if (point.value > 0f) {
            score += 1
        }
        if (point.rawValue > 0f) {
            score += 2
        }
        return score
    }
}
