package tk.glucodata.ui

import tk.glucodata.CurrentDisplaySource
import tk.glucodata.DisplayDataState
import tk.glucodata.MultiSensorSelection
import tk.glucodata.Natives
import tk.glucodata.Notify
import tk.glucodata.SensorBluetooth
import tk.glucodata.SensorIdentity

/** Latest displayable reading of a selected peer sensor, in the current display unit. */
data class PeerCurrentReading(
    val sensorId: String,
    val primaryStr: String,
    val secondaryStr: String?,
    val rate: Float,
    val timeMillis: Long,
    val available: Boolean = true
)

object SecondarySensorDisplay {
    /** Raw/calibration lanes take priority; otherwise use the first fresh selected peer. */
    fun fallback(
        primary: DisplayValues?,
        primarySensorId: String?,
        peers: List<PeerCurrentReading>,
        nowMillis: Long = System.currentTimeMillis(),
        freshnessWindowMillis: Long = Notify.glucosetimeout
    ): PeerCurrentReading? {
        if (primary == null || primarySensorId.isNullOrBlank() || !primary.secondaryStr.isNullOrBlank() ||
            !primary.tertiaryStr.isNullOrBlank()) {
            return null
        }
        return peerForHero(primarySensorId, peers, nowMillis, freshnessWindowMillis)
    }

    /** Hero groups keep raw/calibration lanes inside their sensor, alongside the peer. */
    fun peerForHero(
        primarySensorId: String?,
        peers: List<PeerCurrentReading>,
        nowMillis: Long = System.currentTimeMillis(),
        freshnessWindowMillis: Long = Notify.glucosetimeout
    ): PeerCurrentReading? {
        return peers.firstOrNull { peer ->
            (primarySensorId.isNullOrBlank() || !SensorIdentity.matches(peer.sensorId, primarySensorId)) &&
                peer.available && peer.primaryStr.isNotBlank() && peer.primaryStr != "--" &&
                DisplayDataState.resolve(
                    sensorPresent = true,
                    currentTimestampMillis = peer.timeMillis,
                    latestHistoryTimestampMillis = 0L,
                    freshnessWindowMillis = freshnessWindowMillis,
                    nowMillis = nowMillis
                ).isFresh
        }
    }

    fun resolvePeers(sensorIds: List<String>): List<PeerCurrentReading> = sensorIds.mapNotNull { sensorId ->
        runCatching { CurrentDisplaySource.resolveCurrent(Notify.glucosetimeout, sensorId) }
            .getOrNull()?.takeIf {
                SensorIdentity.matches(it.sensorId, sensorId) &&
                    DisplayDataState.resolve(true, it.timeMillis, 0L).isFresh
            }?.let { snapshot ->
                PeerCurrentReading(sensorId, snapshot.primaryStr, snapshot.secondaryStr, snapshot.rate, snapshot.timeMillis)
            }
    }

    /** Mirrors the dashboard's available native and managed sensors, preserving selection order. */
    fun selectedPeers(primarySensorId: String?): List<String> {
        val available = buildList<String?> {
            runCatching { Natives.activeSensors() }.getOrNull()?.let { addAll(it) }
            runCatching { SensorBluetooth.mygatts() }.getOrNull()?.forEach { add(it.SerialNumber) }
            if (isEmpty()) add(primarySensorId)
        }
        return MultiSensorSelection.selectedAvailable(available, primarySensorId)
            .filterNot { !primarySensorId.isNullOrBlank() && SensorIdentity.matches(it, primarySensorId) }
    }
}

/** Keep the outgoing main available as a peer while the selected-peer resolver catches up. */
@androidx.compose.runtime.Composable
internal fun rememberHeroPeerReadings(
    primary: PeerCurrentReading?,
    peers: List<PeerCurrentReading>,
    isMmol: Boolean
): List<PeerCurrentReading> {
    val previous = androidx.compose.runtime.remember(isMmol, tk.glucodata.CalibrationAccess.getRevision()) { linkedMapOf<String, PeerCurrentReading>() }
    val candidates = peers + previous.values.filter { cached ->
        peers.none { tk.glucodata.SensorIdentity.matches(it.sensorId, cached.sensorId) }
    }
    androidx.compose.runtime.SideEffect {
        (peers.map { it.copy(available = false) } + listOfNotNull(primary)).forEach { reading ->
            previous.keys.filter { tk.glucodata.SensorIdentity.matches(it, reading.sensorId) }
                .forEach { previous.remove(it) }
            previous[reading.sensorId] = reading
        }
        while (previous.size > 16) previous.remove(previous.keys.first())
    }
    return candidates
}
