package tk.glucodata.data

import tk.glucodata.SensorIdentity
import tk.glucodata.chart.MainSensorOwnership

internal data class DisplayWrites(val inserted: Int, val revised: Int, val accepted: Int)

/**
 * The one write policy for a settled viewport and edits to its existing slots.
 * Called inside the caller's Room transaction after validating its inputs.
 * Only a viewport can introduce a key or refill a released lock. Calibration
 * edits change numbers alone. An explicit selection can change coverage too.
 */
internal suspend fun ReadingDisplayDao.applyPresentation(
    rows: List<ReadingDisplay>,
    existing: List<ReadingDisplay>,
    now: Long,
    grace: Long,
    viewport: List<HistoryRepository.PresentedMinute>? = null,
    changePrimary: Boolean = false,
): DisplayWrites {
    val horizon = now - grace
    val accepted = if (viewport == null) {
        // Only UPDATE below, so even an absent key cannot create history.
        rows.filter { it.timestamp > horizon }
    } else {
        val locked = MainSensorOwnership(
            existing.filter { it.hasOwner }.associate { it.timestamp to it.sensorSerial }, now, grace,
        )
        rows.filter { locked.isMainAt(it.sensorSerial, it.timestamp) != false }
    }
    var inserted = 0
    if (viewport != null) {
        if (existing.any { !it.isUsable }) {
            val offered = accepted.associateBy { it.timestamp }
            existing.filter { slot ->
                val replacement = offered[slot.timestamp] ?: return@filter false
                // Repeated comparisons must leave an owner-only row intact.
                !slot.isUsable && (!slot.hasOwner || replacement.isUsable)
            }.map { it.timestamp }.chunked(500).forEach { clearEmptyForRefill(it) }
        }
        accepted.chunked(1000).forEach { inserted += sealAll(it).count { id -> id >= 0L } }
    }
    var revised = 0
    for (row in accepted) {
        if (row.timestamp <= horizon) continue
        revised += reviseIfUnsealed(
            row.timestamp, row.sensorSerial, row.displayMgdl, row.viewMode,
            row.calibrationFingerprint, now, horizon,
        )
    }

    if ((viewport != null || changePrimary) && accepted.any { it.timestamp > horizon }) {
        // Only the nearest locked predecessor can bound editable coverage.
        // For a viewport it must actually have been drawn. Explicit selection
        // covers the full editable interval, including its left edge.
        val left = existing.lastOrNull { it.hasOwner && it.timestamp <= horizon }
        val anchors = accepted.filter { left == null || it.timestamp >= left.timestamp }
            .associateTo(HashMap()) { it.timestamp to it.sensorSerial }
        if (left != null && (changePrimary || viewport.orEmpty().any {
                it.previousMainMinuteMs == left.timestamp &&
                    SensorIdentity.matches(anchors[ReadingDisplay.minuteOf(it.minuteMs)], left.sensorSerial)
            })) {
            anchors[left.timestamp] = left.sensorSerial
        }
        if (anchors.size >= 2) {
            val coverage = MainSensorOwnership(anchors, maxOf(now, anchors.keys.max()), 0L)
            existing.filter { it.hasOwner && it.timestamp > horizon && it.timestamp !in anchors &&
                coverage.isMainAt(it.sensorSerial, it.timestamp) == false }
                .map { it.timestamp }.chunked(500).forEach { markCovered(it, horizon) }
        }
    }
    return DisplayWrites(inserted, revised, accepted.size)
}
