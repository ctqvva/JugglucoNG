package tk.glucodata

import android.util.Log
import java.util.TreeMap

object NotificationHistorySource {
    private const val TAG = "NotifyHistory"
    private const val MGDL_PER_MMOL = 18.0182f

    @JvmStatic
    fun resolveSensorSerial(preferredSerial: String? = null): String? {
        val preferred = SensorIdentity.resolveAppSensorId(preferredSerial) ?: preferredSerial
        if (!preferred.isNullOrBlank()) {
            return preferred
        }
        SensorIdentity.resolveMainSensor()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        return Natives.activeSensors()
            ?.mapNotNull { SensorIdentity.resolveAppSensorId(it) ?: it }
            ?.firstOrNull { !it.isNullOrBlank() }
    }

    @JvmStatic
    fun getDisplayHistory(startTimeMs: Long, isMmol: Boolean, sensorSerial: String? = null): List<GlucosePoint> {
        return loadHistory(startTimeMs, isMmol, sensorSerial)
    }

    @JvmStatic
    fun getRawHistory(startTimeMs: Long, sensorSerial: String? = null): List<GlucosePoint> {
        return loadHistory(startTimeMs, false, sensorSerial)
    }

    private fun loadHistory(startTimeMs: Long, isMmol: Boolean, sensorSerial: String?): List<GlucosePoint> {
        val roomHistory = loadRoomHistory(startTimeMs, isMmol, sensorSerial)?.takeIf { it.isNotEmpty() }
        if (!Applic.isWearable) {
            return roomHistory ?: loadNativeHistory(startTimeMs, isMmol, sensorSerial)
        }
        val base = if (roomHistory != null) {
            // On the watch Room only holds what arrived live while the app was
            // running, so merge with WearSync2 backfill in native storage instead
            // of shadowing it. Preserve sub-minute SENSOR_ESTIMATE rows rather
            // than collapsing them into minute buckets.
            val nativeHistory = loadNativeHistory(startTimeMs, isMmol, sensorSerial)
            if (nativeHistory.isEmpty()) roomHistory else mergeWearRoomAndNative(nativeHistory, roomHistory)
        } else {
            loadNativeHistory(startTimeMs, isMmol, sensorSerial)
        }
        val resolvedSerial = resolveSensorSerial(sensorSerial)
        return mergeWearEstimates(base, resolvedSerial, startTimeMs, isMmol)
    }

    private fun mergeWearRoomAndNative(
        nativeHistory: List<GlucosePoint>,
        roomHistory: List<GlucosePoint>,
    ): List<GlucosePoint> {
        val mergedByMinute = TreeMap<Long, GlucosePoint>()
        fun minuteOf(timestamp: Long) = timestamp / 60_000L
        nativeHistory.forEach { mergedByMinute[minuteOf(it.timestamp)] = it }
        val estimates = ArrayList<GlucosePoint>()
        roomHistory.forEach { point ->
            if (point.source == GlucoseReadingSource.SENSOR_ESTIMATE) {
                estimates.add(point)
            } else {
                val key = minuteOf(point.timestamp)
                val existing = mergedByMinute[key]
                if (existing == null || shouldReplace(existing, point)) mergedByMinute[key] = point
            }
        }
        val authoritative = mergedByMinute.values.sortedBy { it.timestamp }
        if (estimates.isEmpty()) return authoritative
        return combineAuthoritativeAndEstimates(authoritative, estimates)
    }

    private fun mergeWearEstimates(
        authoritative: List<GlucosePoint>,
        resolvedSerial: String?,
        startTimeMs: Long,
        isMmol: Boolean,
    ): List<GlucosePoint> {
        if (resolvedSerial.isNullOrBlank() ||
            !CurrentGlucoseSource.supportsStoredEstimates(resolvedSerial)
        ) return authoritative
        val stored = WearEstimateHistoryStore.getSince(resolvedSerial, startTimeMs)
        if (stored.isEmpty()) return authoritative
        val estimates = stored.map { entry ->
            var value = entry.valueMgdl
            var rawValue = entry.rawValueMgdl
            if (isMmol) {
                value /= MGDL_PER_MMOL
                rawValue /= MGDL_PER_MMOL
            }
            GlucosePoint(entry.timestampMs, value, rawValue).also {
                it.sensorSerial = resolvedSerial
                it.source = GlucoseReadingSource.SENSOR_ESTIMATE
            }
        }
        return combineAuthoritativeAndEstimates(authoritative, estimates)
    }

    private fun combineAuthoritativeAndEstimates(
        authoritative: List<GlucosePoint>,
        estimates: List<GlucosePoint>,
    ): List<GlucosePoint> {
        val combined = ArrayList<GlucosePoint>(authoritative.size + estimates.size)
        combined.addAll(authoritative)
        val acceptedEstimates = ArrayList<GlucosePoint>(estimates.size)
        for (estimate in estimates.sortedBy { it.timestamp }) {
            val nearAuthoritative = authoritative.any { auth ->
                kotlin.math.abs(auth.timestamp - estimate.timestamp) < WearEstimateHistoryStore.NEAR_DUPLICATE_WINDOW_MS
            }
            if (nearAuthoritative) continue
            val nearAccepted = acceptedEstimates.any { existing ->
                kotlin.math.abs(existing.timestamp - estimate.timestamp) < WearEstimateHistoryStore.NEAR_DUPLICATE_WINDOW_MS
            }
            if (nearAccepted) continue
            acceptedEstimates.add(estimate)
            combined.add(estimate)
        }
        combined.sortBy { it.timestamp }
        return combined
    }

    private fun loadNativeHistory(startTimeMs: Long, isMmol: Boolean, sensorSerial: String?): List<GlucosePoint> {

        val startSec = startTimeMs / 1000L
        val resolvedSerial = resolveSensorSerial(sensorSerial)
        if (resolvedSerial.isNullOrBlank()) {
            return emptyList()
        }
        if (!SensorIdentity.shouldUseNativeHistorySync(resolvedSerial)) {
            return emptyList()
        }
        // Keep the preferred record authoritative when it has data. A migrated
        // managed id can instead point at an empty shell while its registered
        // legacy alias still holds the readings. Do not invent suffix aliases
        // or combine competing records with different algorithm revisions.
        val names = sequence {
            yield(resolvedSerial)
            yieldAll(SensorIdentity.resolveNativeHistorySensorNames(resolvedSerial).filter { it != resolvedSerial })
        }
        for (name in names) {
            val history = try {
                Natives.getGlucoseHistoryForSensor(name, startSec)
            } catch (t: Throwable) {
                Log.w(TAG, "loadHistory($name, $startSec) failed", t)
                null
            } ?: continue
            val points = nativePoints(history, isMmol, if (Applic.isWearable) resolvedSerial else null)
            if (points.isNotEmpty()) return points
        }
        return emptyList()
    }

    private fun nativePoints(history: LongArray, isMmol: Boolean, wearSealedSerial: String?): List<GlucosePoint> {
        val orderedPoints = TreeMap<Long, GlucosePoint>()
        for (i in history.indices step 3) {
            if (i + 2 >= history.size) break

            val timestamp = history[i] * 1000L
            var value = history[i + 1] / 10f
            var rawValue = history[i + 2] / 10f
            if (value <= 0f && rawValue <= 0f) continue

            if (isMmol) {
                value /= MGDL_PER_MMOL
                rawValue /= MGDL_PER_MMOL
            }

            val candidate = GlucosePoint(timestamp, value, rawValue)
            if (wearSealedSerial != null) {
                WearSealedDisplayStore.lookup(wearSealedSerial, timestamp)?.let { sealed ->
                    candidate.sealedDisplayValue = if (isMmol) sealed.displayMgdl / MGDL_PER_MMOL else sealed.displayMgdl
                    candidate.sealedDisplayViewMode = sealed.viewMode
                }
            }
            val existing = orderedPoints[timestamp]
            if (existing == null || shouldReplace(existing, candidate)) {
                orderedPoints[timestamp] = candidate
            }
        }
        return ArrayList(orderedPoints.values)
    }

    private fun loadRoomHistory(startTimeMs: Long, isMmol: Boolean, sensorSerial: String?): List<GlucosePoint>? {
        val resolvedSerial = resolveSensorSerial(sensorSerial) ?: return null
        return HistoryRepositoryAccess.getHistoryForSensor(resolvedSerial, startTimeMs, isMmol)
    }

    private fun shouldReplace(existing: GlucosePoint, candidate: GlucosePoint): Boolean {
        val existingScore = score(existing)
        val candidateScore = score(candidate)
        if (candidateScore != existingScore) {
            return candidateScore > existingScore
        }
        return candidate.value >= existing.value
    }

    private fun score(point: GlucosePoint): Int {
        var score = 0
        if (point.value > 0f) score += 1
        if (point.rawValue > 0f) score += 2
        return score
    }
}
