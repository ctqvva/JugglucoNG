package tk.glucodata.ui

import android.content.Context
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import tk.glucodata.Applic
import tk.glucodata.GlucosePoint
import tk.glucodata.MessageSender
import tk.glucodata.Notify
import tk.glucodata.SensorIdentity
import tk.glucodata.SensorOwnershipRuntime
import tk.glucodata.SyncedWearCalibrationProvider
import tk.glucodata.WearJournalSync
import tk.glucodata.data.prediction.GlucosePredictionPoint
import tk.glucodata.data.prediction.WearForecast
import tk.glucodata.data.prediction.WearForecastAnchor
import tk.glucodata.data.prediction.WearForecastLines
import tk.glucodata.data.prediction.WearForecastTransport

internal object WearPhoneForecast {
    private const val REQUEST_TIMEOUT_MS = 5_000L

    /** Missing lines means a request is in flight. Empty replies are unavailable, never a substitute model. */
    data class Delivery(
        val anchor: WearForecastAnchor,
        val journal: WearJournalSync.Journal,
        val lines: WearForecastLines? = null,
    )

    fun anchor(
        sensorId: String?,
        measured: GlucosePoint?,
        shown: GlucosePoint?,
        viewMode: Int,
        isMmol: Boolean,
        now: Long,
    ): WearForecastAnchor? {
        val context = Applic.app ?: return null
        val sensor = SensorIdentity.canonicalSensorId(sensorId) ?: return null
        if (!WearPrediction.isEnabled() || SensorOwnershipRuntime.readsLocally(sensor) ||
            measured == null || shown == null || measured.timestamp != shown.timestamp ||
            now - measured.timestamp !in 0..Notify.glucosetimeout ||
            (measured.sensorSerial != null && !SensorIdentity.matches(measured.sensorSerial, sensor))
        ) return null
        val calibration = SyncedWearCalibrationProvider.matchingPayload(sensor) ?: return null
        if (!SensorIdentity.matches(calibration.sensorId, sensor)) return null

        fun valueInMode(raw: Boolean): Int {
            if ((raw && viewMode == 0) || (!raw && viewMode == 1)) return 0
            return WearForecastAnchor.tenthsMgdl(if (raw) shown.rawValue else shown.value, isMmol)
        }
        val anchor = WearForecastAnchor(
            sensorId = sensor,
            readingSecond = measured.timestamp / 1000,
            measuredAuto = WearForecastAnchor.tenthsMgdl(measured.value, isMmol),
            viewMode = viewMode,
            isMmol = isMmol,
            calibration = WearForecastTransport.calibrationKey(calibration),
            displaySettings = WearForecastTransport.displaySettingsKey(context),
            shownAuto = valueInMode(false),
            shownRaw = valueInMode(true),
        )
        return anchor.takeIf { it.measuredAuto > 0 && (it.shownAuto > 0 || it.shownRaw > 0) }
    }

    /** Active only while an in-app chart is collecting. Each sensor cancels
     * its own outdated request; a new peer sample cannot starve the primary. */
    suspend fun collect(context: Context, update: (Map<String, Delivery>) -> Unit) =
        collectManyUpdates(
            WearGlucoseStore.snapshot.map { snapshot ->
                buildMap {
                    snapshot.sensorId?.let { put(it, snapshot.forecastAnchor) }
                    snapshot.peers.forEach { put(it.sensorId, it.forecastAnchor) }
                }
            }, reachablePhone(context), WearJournalSync.journal, System::currentTimeMillis,
            { peer, anchor -> requestCurrent(context, peer, anchor) }, update,
        )

    internal suspend fun collectManyUpdates(
        anchors: Flow<Map<String, WearForecastAnchor?>>,
        phones: Flow<String?>,
        journals: Flow<WearJournalSync.Journal>,
        clock: () -> Long,
        request: suspend (String, WearForecastAnchor) -> WearForecastLines?,
        update: (Map<String, Delivery>) -> Unit,
    ) = coroutineScope {
        val sharedAnchors = anchors.shareIn(this, SharingStarted.Eagerly, replay = 1)
        // Register just one capability listener, irrespective of how many sensors are on show.
        val sharedPhones = phones.shareIn(this, SharingStarted.Eagerly, replay = 1)
        sharedAnchors.map { it.keys }.distinctUntilChanged().collectLatest { sensors ->
            val deliveries = MutableStateFlow<Map<String, Delivery>>(emptyMap())
            coroutineScope {
                launch { deliveries.collect { update(it) } }
                sensors.forEach { sensor ->
                    launch {
                        collectUpdates(sharedAnchors.map { it[sensor] }, sharedPhones, journals, clock, request) { delivery ->
                            deliveries.update { existing ->
                                if (delivery == null) existing - sensor else existing + (sensor to delivery)
                            }
                        }
                    }
                }
                awaitCancellation()
            }
        }
    }

    internal suspend fun collectUpdates(
        anchors: Flow<WearForecastAnchor?>,
        phones: Flow<String?>,
        journals: Flow<WearJournalSync.Journal>,
        clock: () -> Long,
        request: suspend (String, WearForecastAnchor) -> WearForecastLines?,
        update: (Delivery?) -> Unit,
    ) {
        combine(anchors, phones, journals, ::Triple)
            .distinctUntilChanged()
            .collectLatest { (anchor, peer, journal) ->
                if (anchor == null || peer == null || !anchor.isFresh(clock(), Notify.glucosetimeout)) {
                    update(null)
                    return@collectLatest
                }
                update(Delivery(anchor, journal))
                val reply = request(peer, anchor)
                update(Delivery(anchor, journal, reply ?: WearForecastLines()))
            }
    }

    internal data class ChartRequestKey(val phone: String, val anchor: WearForecastAnchor, val journal: WearJournalSync.Journal)

    internal class ChartRequestCache {
        private data class Entry(val lines: WearForecastLines, val atElapsed: Long)
        private val entries = LinkedHashMap<ChartRequestKey, Entry>()

        @Synchronized fun get(key: ChartRequestKey, elapsed: Long): WearForecastLines? =
            entries[key]?.takeIf { elapsed - it.atElapsed in 0..45_000L }?.lines

        @Synchronized fun put(key: ChartRequestKey, lines: WearForecastLines, elapsed: Long) {
            // A rejected/empty reply must not keep a valid retry away.
            if (lines.auto.isEmpty() && lines.raw.isEmpty()) return
            entries.entries.removeAll { elapsed - it.value.atElapsed !in 0..45_000L }
            entries.remove(key)
            entries[key] = Entry(lines, elapsed)
            while (entries.size > 12) entries.remove(entries.keys.first())
        }
    }

    private val chartRequestCache = ChartRequestCache()

    private fun currentAnchor(context: Context, anchor: WearForecastAnchor): Boolean = runCatching {
        anchor.isFresh(System.currentTimeMillis(), Notify.glucosetimeout) &&
            WearPrediction.isEnabled() && !SensorOwnershipRuntime.readsLocally(anchor.sensorId) &&
            WearForecastTransport.displaySettingsKey(context) == anchor.displaySettings &&
            SyncedWearCalibrationProvider.matchingPayload(anchor.sensorId)?.let {
                WearForecastTransport.calibrationKey(it) == anchor.calibration
            } == true
    }.getOrDefault(false)

    /** In-app chart refetches on reopen; do not extend a phone-only model/profile through a local cache. */
    private suspend fun requestCurrent(context: Context, peer: String, anchor: WearForecastAnchor): WearForecastLines? {
        if (!currentAnchor(context, anchor)) return null
        val journal = WearJournalSync.cached()
        val lines = request(peer, anchor) ?: return null
        return lines.takeIf {
            currentAnchor(context, anchor) && journal == WearJournalSync.cached() && reachablePhoneId(context) == peer
        }
    }

    /** One-shot request for a chart already holding a validated sensor anchor. */
    suspend fun requestForChart(context: Context, anchor: WearForecastAnchor): WearForecastLines? {
        if (!currentAnchor(context, anchor)) return null
        val peer = reachablePhoneId(context) ?: return null
        val journal = WearJournalSync.cached()
        val key = ChartRequestKey(peer, anchor, journal)
        chartRequestCache.get(key, android.os.SystemClock.elapsedRealtime())?.let {
            return it.takeIf { currentAnchor(context, anchor) && WearJournalSync.cached() == journal }
        }
        val lines = request(peer, anchor) ?: return null
        if (!currentAnchor(context, anchor) || WearJournalSync.cached() != journal || reachablePhoneId(context) != peer) return null
        chartRequestCache.put(key, lines, android.os.SystemClock.elapsedRealtime())
        return lines
    }

    private suspend fun reachablePhoneId(context: Context): String? = try {
        Wearable.getCapabilityClient(context)
            .getCapability(WearForecast.CAPABILITY, CapabilityClient.FILTER_REACHABLE).await().nodes
            .singleOrNull()?.id
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun request(peer: String, anchor: WearForecastAnchor): WearForecastLines? {
        val sender = MessageSender.getMessageSender() ?: return null
        val data = try {
            withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                sender.requestForecast(peer, WearForecast.encodeRequest(anchor))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null // No confirmed phone forecast is available.
        }
        return data?.let { WearForecast.decodeReply(it, anchor) }
    }

    private fun reachablePhone(context: Context): Flow<String?> = callbackFlow {
        val client = Wearable.getCapabilityClient(context)
        val listener = CapabilityClient.OnCapabilityChangedListener { trySend(Unit) }
        try {
            client.addListener(listener, WearForecast.CAPABILITY).await()
            trySend(Unit)
            awaitClose()
        } finally {
            client.removeListener(listener, WearForecast.CAPABILITY)
        }
    }.conflate().map {
        reachablePhoneId(context)
    }.catch { emit(null) }.distinctUntilChanged()

    fun projectLane(
        enabled: Boolean,
        shownAtMs: Long,
        current: WearForecastAnchor?,
        journal: WearJournalSync.Journal,
        delivery: Delivery?,
        now: Long,
        readsLocally: Boolean,
        raw: Boolean,
        fallback: () -> List<GlucosePredictionPoint>,
    ): List<GlucosePredictionPoint> {
        if (!enabled || shownAtMs <= 0L || now - shownAtMs !in 0..Notify.glucosetimeout) return emptyList()
        // The watch's local simulation is appropriate for a sensor it owns,
        // never as a speculative stand-in for a mirrored phone forecast.
        if (readsLocally) return fallback()
        if (delivery == null || current == null || shownAtMs / 1000 != current.readingSecond ||
            !current.isFresh(now, Notify.glucosetimeout) || delivery.anchor != current ||
            delivery.journal != journal
        ) return emptyList()
        val lines = delivery.lines ?: return emptyList()
        return if (raw) lines.raw else lines.auto
    }
}
