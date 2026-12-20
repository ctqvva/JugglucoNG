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
        if (roomHistory != null) {
            // On the phone Room is authoritative. On the companion it only ever
            // holds what arrived live while the app was running, so returning it
            // hid the WearSync2 backfill sitting in native storage — the watch
            // showed a few hours of a full day. Merge instead of shadowing.
            if (!Applic.isWearable) return roomHistory
            val nativeHistory = loadNativeHistory(startTimeMs, isMmol, sensorSerial)
            if (nativeHistory.isEmpty()) return roomHistory
            // Key by minute: the two sources timestamp the same reading
            // differently (native is minute-aligned, Room keeps the arrival
            // millisecond), which listed one reading two or three times.
            val merged = TreeMap<Long, GlucosePoint>()
            fun minuteOf(timestamp: Long) = timestamp / 60_000L
            nativeHistory.forEach { merged[minuteOf(it.timestamp)] = it }
            roomHistory.forEach { point ->
                val key = minuteOf(point.timestamp)
                val existing = merged[key]
                if (existing == null || shouldReplace(existing, point)) merged[key] = point
            }
            return merged.values.sortedBy { it.timestamp }
        }
        return loadNativeHistory(startTimeMs, isMmol, sensorSerial)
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

            if (wearSealedSerial != null) {
                WearSyncedPrecisionStore.lookup(wearSealedSerial, timestamp)?.let { precision ->
                    // Native poll storage rounds auto to whole mg/dL (<= 0.5 mg/dL error) and
                    // quantizes raw to 0.1 mmol/L (~1.8 mg/dL steps); restore synced 0.1 mg/dL
                    // precision only when both values describe the exact same reading.
                    value = WearSyncedPrecisionStore.refineMgdl(value, precision.autoMgdl10, maxDeltaMgdl = 0.51f)
                    rawValue = WearSyncedPrecisionStore.refineMgdl(rawValue, precision.rawMgdl10, maxDeltaMgdl = 2.0f)
                }
            }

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
