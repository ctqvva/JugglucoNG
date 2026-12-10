package tk.glucodata

object NotificationMultiSensorSource {
    const val UNAVAILABLE_VALUE = "—"

    /**
     * One selected peer (non-primary) sensor with its current snapshot.
     * [snapshot] is null when the peer has no fresh reading.
     */
    class PeerCurrent(
        @JvmField val sensorId: String,
        @JvmField val snapshot: CurrentDisplaySource.Snapshot?,
        @JvmField val colorArgb: Int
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
            val snapshot = runCatching {
                CurrentDisplaySource.resolveCurrent(
                    maxAgeMillis,
                    sensorId,
                    DisplayTrendSource.TREND_WINDOW_MS
                )
            }.getOrNull()?.takeIf {
                SensorIdentity.matches(it.sensorId, sensorId) &&
                    NotificationRefreshPolicy.isFresh(it.timeMillis, now, maxAgeMillis)
            }
            val color = selectedColors.entries.firstOrNull { (selectedId, _) ->
                SensorIdentity.matches(selectedId, sensorId)
            }?.value ?: SensorVisuals.colorArgb(sensorId)
            PeerCurrent(sensorId, snapshot, color)
        }
    }

    @JvmStatic
    @JvmOverloads
    fun valueItems(
        peerCurrents: List<PeerCurrent>,
        includeUnavailable: Boolean = false
    ): List<NotificationChartDrawer.ValueItem> =
        peerCurrents.mapNotNull { peer ->
            val snapshot = peer.snapshot
            if (snapshot == null && !includeUnavailable) return@mapNotNull null
            NotificationChartDrawer.ValueItem(
                snapshot?.fullFormatted ?: UNAVAILABLE_VALUE,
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
