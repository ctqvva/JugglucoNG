package tk.glucodata

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

object NotificationMultiSensorSource {
    const val UNAVAILABLE_VALUE = "—"

    // A cold-start history lookup must never block a render/callback. Fresh or
    // retained snapshots and already-loaded chart history seed the same cache.
    private const val AGE_LOOKUP_INTERVAL_MS = 5 * 60_000L
    private val ageScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ageLock = Any()
    private class AgeEntry(var timestamp: Long = 0L, var nextLookup: Long = 0L, var pending: Boolean = false)
    private val ages = object : LinkedHashMap<String, AgeEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AgeEntry>?): Boolean = size > 64
    }

    @JvmStatic
    fun latestReadingMillis(sensorId: String?, knownMillis: Long): Long {
        if (sensorId.isNullOrBlank()) return 0L
        val id = SensorIdentity.resolveAppSensorId(sensorId) ?: sensorId
        val now = SystemClock.elapsedRealtime()
        val entry: AgeEntry
        val schedule: Boolean
        val timestamp: Long
        synchronized(ageLock) {
            entry = ages.getOrPut(id) { AgeEntry() }
            if (knownMillis > entry.timestamp) {
                entry.timestamp = knownMillis
                entry.nextLookup = now + AGE_LOOKUP_INTERVAL_MS
            }
            timestamp = entry.timestamp
            schedule = knownMillis <= 0L && !entry.pending && now >= entry.nextLookup
            if (schedule) {
                entry.pending = true
                entry.nextLookup = now + AGE_LOOKUP_INTERVAL_MS
            }
        }
        if (schedule) ageScope.launch {
            val stored = runCatching {
                val latest = HistoryRepositoryAccess.getLatestTimestampForSensorBlocking(id)
                if (latest > 0L) latest else NotificationHistorySource.getDisplayHistory(
                    System.currentTimeMillis() - DisplayTrendSource.TREND_WINDOW_MS, Applic.unit == 1, id
                ).maxOfOrNull { it.timestamp } ?: 0L
            }.getOrDefault(0L)
            val changed = synchronized(ageLock) {
                entry.pending = false
                if (ages[id] !== entry || stored <= entry.timestamp) false else {
                    entry.timestamp = stored
                    true
                }
            }
            if (changed) {
                // Visual refresh only, no new glucose or alarm publication.
                Notify.scheduleDataChangedRefresh()
                GlucoseUpdateBroadcaster.sendNow()
            }
        }
        return timestamp
    }

    @JvmStatic
    fun unavailableValue(context: Context, readingMillis: Long): String =
        if (readingMillis > 0L) "$UNAVAILABLE_VALUE ${SensorReadingAge.format(context, readingMillis)}"
        else UNAVAILABLE_VALUE

    @JvmStatic
    fun unavailableTimestampValue(context: Context, readingMillis: Long): String =
        if (readingMillis > 0L) "$UNAVAILABLE_VALUE ${SensorReadingAge.formatTimestamp(context, readingMillis)}"
        else UNAVAILABLE_VALUE

    @JvmStatic
    fun timestampedValueItems(context: Context, peers: List<PeerCurrent>): List<NotificationChartDrawer.ValueItem> =
        peers.map { peer ->
            NotificationChartDrawer.ValueItem(
                peer.snapshot?.fullFormatted ?: unavailableTimestampValue(context, peer.latestTimestampMillis),
                peer.colorArgb,
                peer.snapshot?.rate ?: Float.NaN
            )
        }

    /** One compact line per selected sensor, without age or raw/calibration lanes. */
    @JvmStatic
    fun statusIconPeerTexts(peers: List<NotificationChartDrawer.ValueItem?>?): List<String> =
        peers.orEmpty().mapNotNull { peer ->
            val text = peer?.text?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            if (text == UNAVAILABLE_VALUE || text.startsWith("$UNAVAILABLE_VALUE ")) UNAVAILABLE_VALUE
            else text.substringBefore(" · ")
        }

    /**
     * One selected peer (non-primary) sensor with its current snapshot.
     * [snapshot] is null when the peer has no fresh reading.
     */
    class PeerCurrent @JvmOverloads constructor(
        @JvmField val sensorId: String,
        @JvmField val snapshot: CurrentDisplaySource.Snapshot?,
        @JvmField val colorArgb: Int,
        @JvmField val latestTimestampMillis: Long = snapshot?.timeMillis ?: 0L
    )

    /** Every sensor that could be displayed: the primary, native's, and the connected ones. */
    @JvmStatic
    fun candidateSensorIds(primarySensorId: String?): List<String?> {
        val candidates = ArrayList<String?>()
        candidates.add(primarySensorId)
        runCatching { Natives.activeSensors()?.forEach { candidates.add(it) } }
        runCatching {
            SensorBluetooth.mygatts()?.forEach { callback ->
                candidates.add(callback.SerialNumber)
            }
        }
        return candidates
    }

    @JvmStatic
    fun selectedSensorIds(primarySensorId: String?): List<String> =
        MultiSensorSelection.selectedAvailable(candidateSensorIds(primarySensorId), primarySensorId)

    /**
     * Resolves every selected peer once per notification/AOD update. The result
     * feeds both [valueItems] and [peerSeries] so each update performs a single
     * snapshot resolution (and history query) per peer.
     */
    @JvmStatic
    fun peerCurrents(maxAgeMillis: Long, primarySensorId: String?): List<PeerCurrent> {
        val selected = selectedSensorIds(primarySensorId)
        val peers = selected.filterNot { !primarySensorId.isNullOrBlank() && SensorIdentity.matches(it, primarySensorId) }
        if (peers.isEmpty()) return emptyList()
        val selectedColors = SensorVisuals.distinctColorArgbMap(selected)
        val now = System.currentTimeMillis()
        return peers.map { sensorId ->
            val resolved = runCatching {
                CurrentDisplaySource.resolveCurrent(
                    maxAgeMillis,
                    sensorId,
                    DisplayTrendSource.TREND_WINDOW_MS
                )
            }.getOrNull()?.takeIf {
                SensorIdentity.matches(it.sensorId, sensorId)
            }
            val snapshot = resolved?.takeIf {
                NotificationRefreshPolicy.isFresh(it.timeMillis, now, maxAgeMillis)
            }
            val color = selectedColors.entries.firstOrNull { (selectedId, _) ->
                SensorIdentity.matches(selectedId, sensorId)
            }?.value ?: SensorVisuals.colorArgb(sensorId)
            PeerCurrent(sensorId, snapshot, color, latestReadingMillis(sensorId, resolved?.timeMillis ?: 0L))
        }
    }

    @JvmStatic
    @JvmOverloads
    fun valueItems(
        peerCurrents: List<PeerCurrent>,
        includeUnavailable: Boolean = false,
        includeAge: Boolean = false
    ): List<NotificationChartDrawer.ValueItem> =
        peerCurrents.mapNotNull { peer ->
            val snapshot = peer.snapshot
            if (snapshot == null && !includeUnavailable) return@mapNotNull null
            NotificationChartDrawer.ValueItem(
                snapshot?.fullFormatted ?: if (includeAge) unavailableValue(Applic.app, peer.latestTimestampMillis)
                else UNAVAILABLE_VALUE,
                peer.colorArgb,
                snapshot?.rate ?: Float.NaN
            )
        }

    @JvmStatic
    fun peerSeries(
        peerCurrents: List<PeerCurrent>,
        startTimeMs: Long,
        isMmol: Boolean
    ): List<NotificationChartDrawer.PeerSeries> {
        return peerCurrents.mapNotNull { peer ->
            val history = runCatching {
                NotificationHistorySource.getDisplayHistory(startTimeMs, isMmol, peer.sensorId)
            }.getOrDefault(emptyList())
                .let { DisplayTrendSource.augmentHistory(it, peer.snapshot, peer.sensorId, startTimeMs) }
            if (history.size < 2) {
                null
            } else {
                val viewMode = peer.snapshot?.viewMode ?: resolveViewMode(peer.sensorId)
                NotificationChartDrawer.PeerSeries(
                    peer.sensorId,
                    viewMode,
                    peer.colorArgb,
                    history,
                    peerHasCalibration(peer.sensorId, viewMode)
                )
            }
        }
    }

    /**
     * The peer's calibration state for its own primary lane — the same question the
     * main sensor's chart asks ([NightscoutCalibration.hasCalibrationForViewMode]),
     * asked once per peer so its line, forecast and axis cannot disagree.
     */
    @JvmStatic
    fun peerHasCalibration(sensorId: String, viewMode: Int): Boolean =
        CalibrationAccess.hasActiveCalibration(viewMode == 1 || viewMode == 3, sensorId)

    @JvmStatic
    fun resolveViewMode(sensorId: String?): Int =
        CurrentDisplaySource.resolveViewModeForSensor(sensorId)
}
