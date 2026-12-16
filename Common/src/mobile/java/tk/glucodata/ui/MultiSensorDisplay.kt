package tk.glucodata.ui

import tk.glucodata.SensorIdentity
import tk.glucodata.SensorVisuals

/** Supplemental traces are only the parts missing from the merged timeline. */
internal data class PreviousChart(
    val series: List<PeerSensorSeries> = emptyList(),
    val hidden: List<String> = emptyList(),
    val unit: String = "",
) {
    fun visible(points: List<GlucosePoint>): List<GlucosePoint> {
        if (hidden.isEmpty()) return points
        val skip = HashMap<String?, Boolean>()
        return points.filterNot { point ->
            val id = point.sensorSerial?.takeIf { it.isNotBlank() } ?: return@filterNot false
            skip.getOrPut(id) { hidden.any { SensorIdentity.matches(id, it) } }
        }
    }

    /** Recheck a retained Room emission against the current selection on return from setup. */
    fun excluding(active: List<String>) = copy(
        series = series.filterNot { peer -> active.any { SensorIdentity.matches(it, peer.sensorId) } },
        hidden = hidden.filterNot { id -> active.any { SensorIdentity.matches(it, id) } },
    )

    fun supplement(merged: List<GlucosePoint>, live: MultiSensorDisplayData): MultiSensorDisplayData {
        if (series.isEmpty()) return live
        val covered = merged.groupBy { it.sensorSerial }
        val extra = series.mapNotNull { peer ->
            val existing = covered.filterKeys { SensorIdentity.matches(it, peer.sensorId) }
                .values.flatten().mapTo(HashSet()) { it.timestamp }
            val missing = peer.points.filterNot { it.timestamp in existing }
            if (missing.isEmpty()) null else peer.copy(points = missing)
        }
        return if (extra.isEmpty()) live else live.copy(series = live.series + extra)
    }
}

/**
 * One peer sensor's display-ready history.
 *
 * [points] are sorted ascending by timestamp and every point's
 * [GlucosePoint.sensorSerial] is rewritten to the logical [sensorId], so
 * consumers can use plain string equality / map hits instead of
 * [SensorIdentity.matches] in per-point or per-frame code.
 */
data class PeerSensorSeries(
    val sensorId: String,
    val viewMode: Int,
    val colorArgb: Int,
    val points: List<GlucosePoint>
)

/**
 * Precomputed multi-sensor display data. Built once per history emission on a
 * background dispatcher (see DashboardViewModel); all dashboard consumers only
 * do O(1) lookups on it.
 */
data class MultiSensorDisplayData(
    /** Peer series in selection order (primary sensor excluded). */
    val series: List<PeerSensorSeries>,
    /**
     * Minute-bucket key -> latest point per sensor inside that bucket,
     * ordered by selection order.
     */
    val bucketLookup: Map<Long, List<GlucosePoint>>,
    /** The selected main sensor's own rows, independent of chart ownership. */
    val primarySeries: PeerSensorSeries? = null,
    val unit: String? = null,
    /** Chart-only inputs. Excluded from current peers, minute buckets and prediction. */
    val previousSeries: List<PeerSensorSeries> = emptyList(),
) {
    val isEmpty: Boolean get() = series.isEmpty()

    fun seriesFor(sensorId: String?): PeerSensorSeries? {
        if (sensorId.isNullOrBlank()) return null
        series.firstOrNull { it.sensorId == sensorId }?.let { return it }
        return series.firstOrNull { SensorIdentity.matches(it.sensorId, sensorId) }
    }

    fun peersAt(timestamp: Long): List<GlucosePoint> =
        bucketLookup[MultiSensorDisplay.bucketKeyForTimestamp(timestamp)].orEmpty()

    companion object {
        val EMPTY = MultiSensorDisplayData(emptyList(), emptyMap())
    }
}

object MultiSensorDisplay {
    private const val BUCKET_MS = 60_000L

    /**
     * Builds display-ready peer data from raw Room history (already converted
     * to the display unit). Identity resolution runs once per distinct serial
     * encountered, never per point.
     */
    fun buildDisplayData(
        points: List<GlucosePoint>,
        selectedPeerIds: List<String>,
        sensorViewModes: Map<String, Int>,
        selectedSensorIdsForColors: List<String> = selectedPeerIds,
        fallbackViewMode: Int = 0,
        primarySensorId: String? = null,
        unit: String? = null
    ): MultiSensorDisplayData {
        val selected = listOfNotNull(primarySensorId) + selectedPeerIds
        if (points.isEmpty() || selected.isEmpty()) return MultiSensorDisplayData.EMPTY

        // serial -> logical peer id (or null when the serial is not a selected peer)
        val logicalBySerial = HashMap<String, String?>()
        fun logicalId(serial: String?): String? {
            val raw = serial?.takeIf { it.isNotBlank() } ?: return null
            return logicalBySerial.getOrPut(raw) {
                selected.firstOrNull { it == raw }
                    ?: selected.firstOrNull { SensorIdentity.matches(raw, it) }
            }
        }

        val grouped = LinkedHashMap<String, ArrayList<GlucosePoint>>()
        points.forEach { point ->
            val logical = logicalId(point.sensorSerial) ?: return@forEach
            grouped.getOrPut(logical) { ArrayList() }
                .add(if (point.sensorSerial == logical) point else point.copy(sensorSerial = logical))
        }
        if (grouped.isEmpty()) return MultiSensorDisplayData.EMPTY

        val colorBySensorId = SensorVisuals.distinctColorArgbMap(selectedSensorIdsForColors)
        val allSeries = selected.mapNotNull { sensorId ->
            val sensorPoints = grouped[sensorId] ?: return@mapNotNull null
            sensorPoints.sortBy { it.timestamp }
            PeerSensorSeries(
                sensorId = sensorId,
                viewMode = sensorViewModes[sensorId]
                    ?: sensorViewModes.entries.firstOrNull { SensorIdentity.matches(it.key, sensorId) }?.value
                    ?: fallbackViewMode,
                colorArgb = colorBySensorId.entries.firstOrNull { (selected, _) ->
                    SensorIdentity.matches(selected, sensorId)
                }?.value ?: SensorVisuals.colorArgb(sensorId),
                points = sensorPoints
            )
        }

        val primary = allSeries.firstOrNull { it.sensorId == primarySensorId }
        val series = allSeries.filterNot { it === primary }
        return MultiSensorDisplayData(series, bucketLookupFor(series), primary, unit)
    }

    internal data class RecentReading(val point: GlucosePoint, val series: PeerSensorSeries) {
        fun delta(isMmol: Boolean, intervalMinutes: Int): ReadingDelta? =
            readingDeltas(
                listOf(point.timestamp), series.points, isMmol, intervalMinutes,
                useRaw = series.viewMode == 1 || series.viewMode == 3
            ).single()
    }

    /** Latest measured minutes with at most one actual reading per sensor, in selection order. */
    internal fun recentRows(
        display: MultiSensorDisplayData,
        selectedSensorIds: List<String>,
        limit: Int = 10
    ): List<List<RecentReading>> {
        val series = listOfNotNull(display.primarySeries) + display.series
        val buckets = HashMap<Long, MutableList<RecentReading>>()
        selectedSensorIds.forEach { sensorId ->
            val selected = series.firstOrNull { SensorIdentity.matches(it.sensorId, sensorId) } ?: return@forEach
            selected.points.asReversed().asSequence()
                .distinctBy { bucketKey(it.timestamp) }
                .take(limit)
                .forEach { point ->
                    buckets.getOrPut(bucketKey(point.timestamp)) { ArrayList() }.add(RecentReading(point, selected))
                }
        }
        return buckets.keys.sortedDescending().take(limit).map { buckets.getValue(it) }
    }

    /**
     * [display] with every peer's points passed through [transform], the minute
     * lookup rebuilt to match. [transform] must keep each list ascending and the
     * points' [GlucosePoint.sensorSerial]; it may drop or move points.
     */
    fun mapSeriesPoints(
        display: MultiSensorDisplayData,
        transform: (List<GlucosePoint>) -> List<GlucosePoint>
    ): MultiSensorDisplayData {
        val series = display.series.map { it.copy(points = transform(it.points)) }
        return display.copy(
            series = series,
            bucketLookup = bucketLookupFor(series),
            primarySeries = display.primarySeries?.let { it.copy(points = transform(it.points)) }
        )
    }

    private fun bucketLookupFor(series: List<PeerSensorSeries>): Map<Long, List<GlucosePoint>> {
        // bucket -> (sensor handled implicitly by iteration order) latest point per sensor
        val bucketLookup = LinkedHashMap<Long, ArrayList<GlucosePoint>>()
        series.forEach { sensorSeries ->
            var lastBucket = Long.MIN_VALUE
            var lastIndexInBucket = -1
            sensorSeries.points.forEach { point ->
                val bucket = bucketKey(point.timestamp)
                val bucketPoints = bucketLookup.getOrPut(bucket) { ArrayList(series.size) }
                if (bucket == lastBucket && lastIndexInBucket in bucketPoints.indices) {
                    // ascending order: later point in the same bucket wins
                    bucketPoints[lastIndexInBucket] = point
                } else {
                    bucketPoints.add(point)
                    lastBucket = bucket
                    lastIndexInBucket = bucketPoints.lastIndex
                }
            }
        }
        return bucketLookup
    }

    /**
     * Most recent [count] points at or before [untilTimestamp], newest first.
     * [pointsAscending] must be sorted ascending (as in [PeerSensorSeries.points]).
     */
    fun recentWindow(
        pointsAscending: List<GlucosePoint>,
        untilTimestamp: Long,
        count: Int
    ): List<GlucosePoint> {
        if (pointsAscending.isEmpty() || count <= 0) return emptyList()
        var lo = 0
        var hi = pointsAscending.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (pointsAscending[mid].timestamp <= untilTimestamp) lo = mid + 1 else hi = mid
        }
        // lo == first index with timestamp > untilTimestamp
        if (lo == 0) return emptyList()
        val from = (lo - count).coerceAtLeast(0)
        val window = ArrayList<GlucosePoint>(lo - from)
        for (i in lo - 1 downTo from) {
            window.add(pointsAscending[i])
        }
        return window
    }

    fun bucketKeyForTimestamp(timestamp: Long): Long = bucketKey(timestamp)

    private fun bucketKey(timestamp: Long): Long = timestamp / BUCKET_MS
}
