package tk.glucodata.data.prediction

import android.content.Context
import tk.glucodata.Applic
import tk.glucodata.CalibrationAccess
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.GlucoseRangeColors
import tk.glucodata.JournalSnapshotAccess
import tk.glucodata.MessageSender
import tk.glucodata.Natives
import tk.glucodata.NotificationHistorySource
import tk.glucodata.NotificationPredictionOverlay
import tk.glucodata.Notify
import tk.glucodata.SensorIdentity
import tk.glucodata.SensorOwnershipRuntime
import tk.glucodata.WearSync2
import tk.glucodata.settings.SettingsRegistry

object PhoneForecast {
    @JvmStatic
    fun register() {
        WearForecastTransport.register(::forecastForWear)
    }

    private fun forecastForWear(anchor: WearForecastAnchor): WearForecastLines {
        val unavailable = WearForecastLines()
        val context = Applic.app ?: return unavailable
        val now = System.currentTimeMillis()
        if (!anchor.isFresh(now, Notify.glucosetimeout) || !CalibrationAccess.isCalibrationStateLoaded()) {
            return unavailable
        }
        val sensor = SensorIdentity.resolveAppSensorId(anchor.sensorId) ?: return unavailable
        if (!SensorIdentity.isUsableSensorId(sensor) || SensorOwnershipRuntime.hasStoodDown(sensor)) return unavailable
        val viewMode = CurrentDisplaySource.resolveViewModeForSensor(sensor)
        val isMmol = Applic.unit == 1
        val prefs = context.getSharedPreferences(SettingsRegistry.FILE, Context.MODE_PRIVATE)
        fun contextMatches(): Boolean =
            SettingsRegistry.PREDICTION_ENABLED.readBool(prefs) &&
                WearForecastTransport.displaySettingsKey(context) == anchor.displaySettings &&
                WearForecastTransport.calibrationKey(WearSync2.calibrationPayload(sensor, 0L)) == anchor.calibration

        val revision = CalibrationAccess.getRevision()
        val journalRevision = JournalSnapshotAccess.revision
        if (viewMode != anchor.viewMode || isMmol != anchor.isMmol || !contextMatches()) return unavailable

        val current = CurrentDisplaySource.resolveCurrentMeasured(Notify.glucosetimeout, sensor)
        if (current != null && (!SensorIdentity.matches(current.sensorId, sensor) ||
                current.timeMillis / 1000 > anchor.readingSecond)
        ) return unavailable

        // WearSync2 sends this same per-sensor history. Keep its precise backing
        // samples and let the existing phone forecast choose the display lanes.
        val history = NotificationHistorySource.getDisplayHistory(now - 3 * 3_600_000L, isMmol, sensor)
        val latest = history.lastOrNull() ?: return unavailable
        if (now - latest.timestamp !in 0..Notify.glucosetimeout ||
            !anchor.matchesReading(latest.timestamp, WearForecastAnchor.tenthsMgdl(latest.value, isMmol))
        ) {
            return unavailable
        }
        if (history.any { it.sensorSerial != null && !SensorIdentity.matches(it.sensorSerial, sensor) }) {
            return unavailable
        }

        val low = Natives.targetlow().takeIf { it.isFinite() && it > 0f } ?: GlucoseRangeColors.defaultLow(isMmol)
        val high = Natives.targethigh().takeIf { it.isFinite() && it > low } ?: GlucoseRangeColors.defaultHigh(isMmol)
        val series = NotificationPredictionOverlay.calculatePredictionSeries(
            context, history, isMmol, viewMode, sensor, low, high, reuseRecent = true,
        )
        if (CalibrationAccess.getRevision() != revision || JournalSnapshotAccess.revision != journalRevision ||
            !contextMatches() ||
            CurrentDisplaySource.resolveViewModeForSensor(sensor) != viewMode ||
            (Applic.unit == 1) != isMmol || !MessageSender.outgoingAllowed() ||
            SensorOwnershipRuntime.hasStoodDown(sensor)
        ) return unavailable

        val rawPrimary = viewMode == 1 || viewMode == 3
        val calibrated = series.firstOrNull { it.kind == GlucosePredictionSeriesKind.CALIBRATED }
        fun lane(raw: Boolean): List<GlucosePredictionPoint> {
            // Wear draws the corrected value in its primary lane. If there is a
            // calibrated forecast, a plain phone lane cannot stand in for it.
            if (raw == rawPrimary && calibrated != null) return calibrated.points
            val kind = if (raw) GlucosePredictionSeriesKind.RAW else GlucosePredictionSeriesKind.AUTO
            return series.firstOrNull { it.kind == kind }?.points.orEmpty()
        }
        return WearForecastLines(auto = lane(false), raw = lane(true))
    }
}
