package tk.glucodata

import android.content.Context
import android.text.format.DateUtils

object WidgetDisplaySource {
    const val CHART_WINDOW_MS = 6L * 60L * 60L * 1000L

    @JvmStatic
    fun resolveActiveSensorSerial(preferredSerial: String? = null): String? {
        return NotificationHistorySource.resolveSensorSerial(preferredSerial ?: SensorIdentity.resolveMainSensor())
    }

    @JvmStatic
    @JvmOverloads
    fun resolveWidgetSnapshot(
        maxAgeMillis: Long = Notify.glucosetimeout,
        preferredSensorId: String? = null
    ): CurrentDisplaySource.Snapshot? {
        return try {
            resolveWidgetReading(maxAgeMillis, preferredSensorId)?.snapshot
        } catch (_: Throwable) {
            null
        }
    }

    data class Frame(val snapshot: CurrentDisplaySource.Snapshot?, val deltaText: String)

    /** One worker-side history load supplies both the current value and its measured delta. */
    @JvmStatic
    fun resolveWidgetFrame(maxAgeMillis: Long, deltaEnabled: Boolean, intervalMinutes: Int): Frame = try {
        resolveWidgetFrame(deltaEnabled, intervalMinutes, System::currentTimeMillis, maxAgeMillis) {
            resolveWidgetReading(maxAgeMillis)
        }
    } catch (error: Throwable) {
        Log.stack("WidgetDisplaySource", "load frame", error)
        Frame(null, "")
    }

    private fun resolveWidgetReading(
        maxAgeMillis: Long,
        preferredSensorId: String? = null
    ): CurrentDisplaySource.ResolvedReading? {
        val primaryId = resolveActiveSensorSerial(preferredSensorId)
        val primary = CurrentDisplaySource.resolveCurrentReading(maxAgeMillis, primaryId)
        val now = System.currentTimeMillis()
        if (!preferredSensorId.isNullOrBlank() ||
            primary?.snapshot?.let { NotificationRefreshPolicy.isFresh(it.timeMillis, now, maxAgeMillis) } == true
        ) return primary

        for (sensorId in NotificationMultiSensorSource.selectedSensorIds(primaryId)) {
            if (primaryId != null && SensorIdentity.matches(sensorId, primaryId)) continue
            val reading = CurrentDisplaySource.resolveCurrentReading(maxAgeMillis, sensorId) ?: continue
            if (SensorIdentity.matches(reading.snapshot.sensorId, sensorId) &&
                NotificationRefreshPolicy.isFresh(reading.snapshot.timeMillis, now, maxAgeMillis)
            ) return reading
        }
        return primary
    }

    internal fun resolveWidgetFrame(
        deltaEnabled: Boolean,
        intervalMinutes: Int,
        clock: () -> Long,
        maxAgeMillis: Long,
        load: () -> CurrentDisplaySource.ResolvedReading?
    ): Frame {
        val reading = load() ?: return Frame(null, "")
        val shown = reading.snapshot
        val delta = DisplayDeltaSource.format(deltaEnabled, reading.measuredPoints, shown.sensorId,
            shown.timeMillis, shown.viewMode, shown.isMmol, intervalMinutes, clock(), maxAgeMillis)
        return Frame(shown, delta)
    }

    @JvmStatic
    fun resolveViewMode(sensorName: String?): Int {
        if (sensorName.isNullOrEmpty()) {
            return 0
        }
        tk.glucodata.drivers.ManagedSensorRuntime.resolveUiSnapshot(sensorName, sensorName)
            ?.let { return it.viewMode }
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

    @JvmStatic
    @JvmOverloads
    fun resolveChartHistory(
        current: CurrentDisplaySource.Snapshot? = null,
        historyWindowMs: Long = CHART_WINDOW_MS
    ): List<GlucosePoint> {
        val activeSensorSerial = current?.sensorId ?: resolveActiveSensorSerial()
        val startTimeMs = (System.currentTimeMillis() - historyWindowMs).coerceAtLeast(0L)
        val baseHistory = loadMeasuredHistory(startTimeMs, Applic.unit == 1, activeSensorSerial)
        return DisplayTrendSource.augmentHistory(baseHistory, current, activeSensorSerial, startTimeMs)
    }

    fun loadMeasuredHistory(startTimeMs: Long, isMmol: Boolean, sensorId: String?): List<GlucosePoint> =
        runCatching { NotificationHistorySource.getDisplayHistory(startTimeMs, isMmol, sensorId) }
            .getOrDefault(emptyList())

    /** Widgets do not tick during an outage. A fixed date and time cannot become a stale age. */
    fun unavailableValue(context: Context, readingMillis: Long): String {
        val missing = NotificationMultiSensorSource.UNAVAILABLE_VALUE
        if (readingMillis <= 0L) return missing
        val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_SHOW_TIME
        return "$missing ${DateUtils.formatDateTime(context, readingMillis, flags)}"
    }

    fun peerValueItems(context: Context, peers: List<NotificationMultiSensorSource.PeerCurrent>) =
        peers.map { peer ->
            NotificationChartDrawer.ValueItem(
                peer.snapshot?.fullFormatted ?: unavailableValue(context, peer.latestTimestampMillis),
                peer.colorArgb,
                peer.snapshot?.rate ?: Float.NaN
            )
        }

    @JvmStatic
    fun resolveDisplaySnapshot(
        current: CurrentDisplaySource.Snapshot?,
        historyPoints: List<GlucosePoint>,
        sensorSerial: String? = current?.sensorId
    ): CurrentDisplaySource.Snapshot? {
        if (current != null) {
            return current
        }
        val targetTimeMillis = historyPoints.lastOrNull()?.timestamp ?: return null
        val viewMode = resolveViewMode(sensorSerial)
        return CurrentDisplaySource.resolveFromLive(
            liveValueText = null,
            liveNumericValue = Float.NaN,
            rate = Float.NaN,
            targetTimeMillis = targetTimeMillis,
            sensorId = sensorSerial,
            sensorGen = 0,
            index = 0,
            source = "widget",
            recentPoints = historyPoints,
            viewMode = viewMode,
            isMmol = Applic.unit == 1
        )
    }

    @JvmStatic
    fun resolveDataState(
        current: CurrentDisplaySource.Snapshot?,
        historyPoints: List<GlucosePoint>,
        sensorSerial: String? = current?.sensorId
    ): DisplayDataState.Status {
        return DisplayDataState.resolve(
            sensorPresent = !sensorSerial.isNullOrBlank(),
            currentTimestampMillis = current?.timeMillis ?: 0L,
            latestHistoryTimestampMillis = historyPoints.lastOrNull()?.timestamp ?: 0L
        )
    }

    @JvmStatic
    fun hasCalibration(sensorSerial: String?, viewMode: Int): Boolean {
        return NightscoutCalibration.hasCalibrationForViewMode(sensorSerial, viewMode)
    }
}
