package tk.glucodata.drivers.futan

import android.content.Context
import tk.glucodata.Applic
import tk.glucodata.CalibrationAccess
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.DisplayTrendSource
import tk.glucodata.GlucoseReadingSource
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.HistorySyncAccess
import tk.glucodata.LiveReadingLanes
import tk.glucodata.Log
import tk.glucodata.SuperGattCallback
import tk.glucodata.UiRefreshBus
import tk.glucodata.WearEstimateHistoryStore
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.VirtualGlucoseSensorBridge
import java.util.Locale
import java.util.TreeMap

data class FutanRawRecord(
    val record: FutanProtocol.FutanRecord,
    val isHistory: Boolean,
)

data class FutanPublishReading(
    val timestampMs: Long,
    val mmol: Float,
    val mgdl: Float,
    val preprocessedAdc: Float = Float.NaN,
    val isWarmup: Boolean = false,
)

object FutanPublish {
    const val MGDL_PER_MMOL = 18f
    const val MAX_VALIDATED_ORDER = 4044

    /**
     * BLE orders 0..11 cover the sensor's 60-minute warm-up period. The vendor app
     * feeds them into the algorithm state sequentially starting at order 0, but does
     * not expose them as ordinary glucose readings until order 12.
     */
    const val FIRST_PUBLISHED_ORDER = 12

    private const val SENSOR_GEN = 0

    fun isWarmupOrder(order: Int): Boolean = order in 0 until FIRST_PUBLISHED_ORDER

    fun map(
        raw: FutanRawRecord,
        k: Float,
        b: Float,
        p: Float,
        algorithm: FutanAlgorithm,
    ): FutanPublishReading? {
        if (!k.isFinite() || k <= 0f || k > 10f || !b.isFinite() || b < 0f || b > 30f) return null
        if (!p.isFinite() || p <= 0f || p > 2f) return null
        val nativeOrder = raw.record.order + 1
        if (nativeOrder !in 1..MAX_VALIDATED_ORDER) return null
        val timestampMs = raw.record.timestampMs
        if (timestampMs <= 0L || timestampMs > System.currentTimeMillis() + 60_000L) return null
        val preAdc = FutanAlgorithm.preprocessAdc(raw.record.adc)
        val snapshot = algorithm.snapshot()
        val mmol = algorithm.sequence(raw.record.adc, raw.record.temperatureC, k, b, nativeOrder, p)
        if (!mmol.isFinite() || mmol <= 0f || mmol > 40f) {
            algorithm.restore(snapshot)
            return null
        }
        return FutanPublishReading(
            timestampMs = timestampMs,
            mmol = mmol,
            mgdl = mmol * MGDL_PER_MMOL,
            preprocessedAdc = preAdc,
            isWarmup = isWarmupOrder(raw.record.order),
        )
    }
}

internal class FutanOrderedRecords(
    initialLastOrder: Int,
) {
    companion object {
        const val MAX_FAILURES = 3
        const val MAX_PENDING_RECORDS = 512

        fun acceptsIncoming(incomingOrder: Int, publishedOrder: Int, published: Boolean): Boolean =
            published && publishedOrder == incomingOrder
    }

    private val pending = TreeMap<Int, FutanRawRecord>()
    private val failures = HashMap<Int, Int>()
    private var committed = initialLastOrder

    var evictedPendingCount: Int = 0
        private set

    fun lastOrder(): Int = committed

    fun pendingCount(): Int = pending.size

    fun missingRange(): IntRange? {
        val firstKey = pending.firstEntry()?.key ?: return null
        return if (firstKey > committed + 1) (committed + 1) until firstKey else null
    }

    fun offer(record: FutanRawRecord): FutanRawRecord? {
        buffer(record)
        return takeNextContiguous()
    }

    fun buffer(record: FutanRawRecord) {
        val order = record.record.order
        if (order <= committed) return
        val existing = pending[order]
        if (existing == null || (existing.isHistory && !record.isHistory)) {
            pending[order] = record
        }
        val maxAllowed = if (pending.firstEntry()?.key == committed + 1) MAX_PENDING_RECORDS + 1 else MAX_PENDING_RECORDS
        while (pending.size > maxAllowed) {
            // Retain the lowest pending orders closest to committed + 1 so chronological
            // catch-up stays intact while strictly bounding in-memory buffering.
            val evictedOrder = pending.lastKey()
            pending.remove(evictedOrder)
            evictedPendingCount++
            if (evictedPendingCount == 1 || evictedPendingCount % 64 == 0) {
                Log.w(
                    "FutanPublish",
                    "pending buffer full ($MAX_PENDING_RECORDS); evicting order $evictedOrder (total=$evictedPendingCount)",
                )
            }
        }
    }

    fun takeNextContiguous(): FutanRawRecord? {
        val first = pending.firstEntry() ?: return null
        if (first.key != committed + 1) return null
        return pending.remove(first.key)
    }

    fun flush(): List<FutanRawRecord> {
        val all = mutableListOf<FutanRawRecord>()
        var expected = committed + 1
        while (true) {
            val first = pending.firstEntry() ?: break
            if (first.key != expected) break
            pending.remove(first.key)
            all += first.value
            expected++
        }
        return all
    }

    /**
     * Advances the cursor past a sensor-confirmed unrecoverable history gap `[fromOrder..toOrder]`.
     * Never called by a timer or disconnect; only when the sensor confirms those orders are absent.
     */
    fun markGapUnrecoverable(fromOrder: Int, toOrder: Int): Boolean {
        if (toOrder < fromOrder || toOrder <= committed) return false
        if (fromOrder > committed + 1) return false
        committed = toOrder
        pending.headMap(toOrder, true).clear()
        val iter = failures.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().key <= toOrder) iter.remove()
        }
        return true
    }

    fun requeue(record: FutanRawRecord) {
        val order = record.record.order
        val existing = pending[order]
        if (existing == null || (existing.isHistory && !record.isHistory)) {
            pending[order] = record
        }
    }

    fun fail(record: FutanRawRecord) {
        val order = record.record.order
        val count = (failures[order] ?: 0) + 1
        failures[order] = count
        if (count >= MAX_FAILURES) {
            Log.e("FutanPublish", "skipping unpublishable order $order after $count failures")
            pending.remove(order)
            failures.remove(order)
            if (order > committed) committed = order
        } else {
            val existing = pending[order]
            if (existing == null || (existing.isHistory && !record.isHistory)) pending[order] = record
        }
    }

    fun clearFailures(order: Int) {
        failures.remove(order)
    }

    fun commit(order: Int) {
        if (order > committed) committed = order
        failures.remove(order)
    }

    fun rewind(order: Int) {
        if (order < committed) committed = order
        failures.clear()
    }
}

interface FutanPublishSink {
    fun onRecord(record: FutanRawRecord): Boolean
    fun onCurrentSample(
        sample: FutanProtocol.FutanCurrentSample,
        nowMs: Long = System.currentTimeMillis(),
        phaseMs: Long = -1L,
        phaseOffsetMs: Long = -1L,
    ): Boolean = false
    fun flushPending(): List<FutanRawRecord>
    fun onGapUnrecoverable(fromOrder: Int, toOrder: Int): List<FutanRawRecord> = emptyList()
    fun reloadFromPersistence() {}
    fun processedOrder(): Int = -1
    fun persistedOrder(): Int = -1
    fun missingHistoryRange(): IntRange? = null
    fun drainPublishedLiveTimestamps(): List<Long> = emptyList()
}

class FutanNoopSink : FutanPublishSink {
    override fun onRecord(record: FutanRawRecord): Boolean = false
    override fun flushPending(): List<FutanRawRecord> = emptyList()
}

class FutanAppSink(
    private val context: Context,
    private val serial: String,
    private val family: ManagedSensorUiFamily,
    private val publishLock: Any = Any(),
    private val publishLive: (LiveReadingLanes, Long, Long) -> Unit = { stock, timestampMs, startMs ->
        SuperGattCallback.processExternalCurrentReading(
            serial,
            stock,
            0f,
            timestampMs,
            SENSOR_GEN,
            startMs,
        )
        UiRefreshBus.requestDataRefresh()
    },
    private val deleteLegacyStockHistory: (String) -> Boolean = { sensorId ->
        HistoryRepositoryAccess.deleteReadingsForSensorAfterBlockingOrNull(sensorId, 1L) != null
    },
    private val storeHistoryBatch: (String, LongArray, FloatArray, FloatArray) -> Boolean = { sensorId, timestamps, values, raws ->
        HistorySyncAccess.storeSensorHistoryBatchAsync(sensorId, timestamps, values, raws)
    },
    private val storeIntermediateReading: (Long, Float, String) -> Unit = { timestampMs, mgdl, sensorId ->
        if (Applic.isWearable) {
            WearEstimateHistoryStore.record(sensorId, timestampMs, mgdl, 0f)
        } else {
            HistorySyncAccess.storeSubMinuteReadingAsync(
                timestamp = timestampMs,
                valueMgdl = mgdl,
                rawValueMgdl = 0f,
                rate = 0f,
                sensorSerial = sensorId,
                source = GlucoseReadingSource.SENSOR_ESTIMATE,
            )
        }
    },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val isStopped: () -> Boolean = { false },
) : FutanPublishSink {
    private data class ProcessOutcome(
        val processed: Boolean,
        val published: Boolean,
        val retryable: Boolean = false,
    )

    private val algorithm = FutanAlgorithm()
    private val shadowEstimator = FutanShadowEstimator()
    private lateinit var ordered: FutanOrderedRecords
    private var persistedCursor: Int = -1
    private val bufferedLiveTimestamps = mutableListOf<Long>()
    private var hasPendingCalibrationArchive: Boolean = false
    private var legacyUpgradePending: Boolean = false

    init {
        synchronized(publishLock) {
            loadOrResetStateLocked()
        }
    }

    override fun reloadFromPersistence() {
        synchronized(publishLock) {
            if (isStopped() || !FutanPersistence.isActiveSensor(context, serial)) return
            retryPendingCalibrationArchiveLocked()
            val needsReload = legacyUpgradePending ||
                FutanPersistence.hasLegacyPreV2116State(context) ||
                FutanPersistence.getAlgorithmSchemaVersion(context) != FutanPersistence.ALGORITHM_SCHEMA_VERSION ||
                FutanPersistence.loadAlgorithmState(context, serial)?.lastOrder != ordered.lastOrder()
            if (needsReload) {
                loadOrResetStateLocked()
            } else {
                recoverPendingReadingLocked()
            }
        }
    }

    private fun loadOrResetStateLocked() {
        shadowEstimator.clear()
        if (!FutanPersistence.isActiveSensor(context, serial)) {
            algorithm.resetAll()
            ordered = FutanOrderedRecords(-1)
            persistedCursor = -1
            bufferedLiveTimestamps.clear()
            return
        }
        retryPendingCalibrationArchiveLocked()
        if (FutanPersistence.hasLegacyPreV2116State(context)) {
            performLegacyUpgradeLocked()
            return
        }
        val saved = FutanPersistence.loadAlgorithmState(context, serial)
        val usable = saved != null && saved.lastOrder in -1 until FutanPublish.MAX_VALIDATED_ORDER
        if (usable) {
            algorithm.restore(saved.snapshot)
            ordered = FutanOrderedRecords(saved.lastOrder)
            val cursor = FutanPersistence.getProcessedOrder(context)
            if (cursor != ordered.lastOrder()) {
                FutanPersistence.setProcessedOrder(context, ordered.lastOrder())
            }
            val pendingReading = FutanPersistence.loadPendingReading(context)
                ?.takeIf { it.sensorId.equals(serial, ignoreCase = true) }
            val storedPersisted = FutanPersistence.getPersistedOrder(context)
            persistedCursor = when {
                storedPersisted >= 0 -> minOf(storedPersisted, ordered.lastOrder())
                pendingReading != null && pendingReading.order <= ordered.lastOrder() -> -1
                ordered.lastOrder() >= FutanPublish.FIRST_PUBLISHED_ORDER -> ordered.lastOrder()
                else -> -1
            }
            if (storedPersisted != persistedCursor) {
                FutanPersistence.setPersistedOrder(context, persistedCursor)
            }
            if (FutanPersistence.getAlgorithmSchemaVersion(context) != FutanPersistence.ALGORITHM_SCHEMA_VERSION) {
                FutanPersistence.setAlgorithmSchemaVersion(context, FutanPersistence.ALGORITHM_SCHEMA_VERSION)
            }
            recoverPendingReadingLocked()
        } else {
            algorithm.resetAll()
            ordered = FutanOrderedRecords(-1)
            persistedCursor = -1
            bufferedLiveTimestamps.clear()
            FutanPersistence.resetForAlgorithmUpgrade(
                context,
                FutanPersistence.loadPendingCalibrationArchive(context),
                expectedSn = serial,
            )
        }
    }

    private fun performLegacyUpgradeLocked() {
        if (!FutanPersistence.isActiveSensor(context, serial)) return
        val cutoffMs = System.currentTimeMillis().coerceAtLeast(1L)
        val archiveId = "${serial}_pre_v2116_$cutoffMs"
        var pendingArchive: FutanPersistence.PendingCalibrationArchive? =
            FutanPersistence.PendingCalibrationArchive(serial, archiveId, cutoffMs)
        if (CalibrationAccess.isRegistered()) {
            CalibrationAccess.declareSessionBoundary(serial, archiveId, cutoffMs)
            if (CalibrationAccess.archiveSensorCalibrations(serial, archiveId, cutoffMs)) {
                pendingArchive = null
            }
        }
        val historyCleared = runCatching {
            deleteLegacyStockHistory(serial)
        }.onFailure {
            Log.stack(TAG, "legacy history cleanup failed", it)
        }.getOrDefault(false)

        algorithm.resetAll()
        shadowEstimator.clear()
        ordered = FutanOrderedRecords(-1)
        persistedCursor = -1
        bufferedLiveTimestamps.clear()

        if (!historyCleared) {
            // Defer schema v2 commit until legacy stock history deletion succeeds so corrupted
            // pre-V2.1.16 readings cannot mix with new V2.1.16 replay.
            legacyUpgradePending = true
            hasPendingCalibrationArchive = pendingArchive != null
            return
        }

        FutanPersistence.resetForAlgorithmUpgrade(context, pendingArchive, expectedSn = serial)
        legacyUpgradePending = false
        hasPendingCalibrationArchive = pendingArchive != null
        Log.i(TAG, "upgraded algorithm state to v2; triggering chronological replay from order 0")
    }

    private fun retryPendingCalibrationArchiveLocked() {
        val pending = FutanPersistence.loadPendingCalibrationArchive(context)
        if (pending == null) {
            hasPendingCalibrationArchive = false
            return
        }
        hasPendingCalibrationArchive = true
        if (!pending.sensorId.equals(serial, ignoreCase = true)) return
        if (!CalibrationAccess.isRegistered()) return
        CalibrationAccess.declareSessionBoundary(pending.sensorId, pending.archiveId, pending.cutoffMs)
        if (CalibrationAccess.archiveSensorCalibrations(pending.sensorId, pending.archiveId, pending.cutoffMs)) {
            FutanPersistence.clearPendingCalibrationArchive(context)
            hasPendingCalibrationArchive = false
        }
    }

    private fun recoverPendingReadingLocked() {
        if (!FutanPersistence.isActiveSensor(context, serial)) return
        FutanPersistence.loadPendingReading(context)?.let { pending ->
            if (!pending.sensorId.equals(serial, ignoreCase = true)) return
            if (pending.order <= ordered.lastOrder() && !FutanPublish.isWarmupOrder(pending.order)) {
                val accepted = storeHistoryBatch(
                    serial,
                    longArrayOf(pending.timestampMs),
                    floatArrayOf(pending.mgdl),
                    floatArrayOf(0f),
                )
                if (!accepted) {
                    Log.w(TAG, "pending reading recovery rejected by history journal; retaining order ${pending.order}")
                    return
                }
                VirtualGlucoseSensorBridge.mirrorToNative(
                    serial,
                    listOf(
                        VirtualGlucoseSensorBridge.Reading(
                            timestampMs = pending.timestampMs,
                            glucoseMgdl = pending.mgdl,
                        ),
                    ),
                    "Futan",
                    family,
                )
                if (pending.order > persistedCursor) {
                    persistedCursor = pending.order
                    FutanPersistence.setPersistedOrder(context, persistedCursor)
                }
            }
            FutanPersistence.clearPendingReading(context, expectedSn = serial)
        }
    }

    override fun processedOrder(): Int = synchronized(publishLock) { ordered.lastOrder() }

    override fun persistedOrder(): Int = synchronized(publishLock) { persistedCursor }

    override fun missingHistoryRange(): IntRange? = synchronized(publishLock) { ordered.missingRange() }

    override fun drainPublishedLiveTimestamps(): List<Long> = synchronized(publishLock) {
        if (bufferedLiveTimestamps.isEmpty()) return emptyList()
        val copy = bufferedLiveTimestamps.toList()
        bufferedLiveTimestamps.clear()
        copy
    }

    override fun onRecord(record: FutanRawRecord): Boolean {
        synchronized(publishLock) {
            if (isStopped() || !FutanPersistence.isActiveSensor(context, serial)) return false
            if (legacyUpgradePending) {
                performLegacyUpgradeLocked()
                if (legacyUpgradePending) return false
            }
            if (hasPendingCalibrationArchive) retryPendingCalibrationArchiveLocked()
            recoverPendingReadingLocked()
            val incomingOrder = record.record.order
            ordered.buffer(record)
            var incomingPublished = false
            while (true) {
                val ready = ordered.takeNextContiguous() ?: break
                val outcome = processRecord(ready)
                if (!outcome.processed) {
                    if (outcome.retryable) {
                        ordered.requeue(ready)
                    } else {
                        ordered.fail(ready)
                    }
                    break
                }
                ordered.clearFailures(ready.record.order)
                if (outcome.published && !ready.isHistory) {
                    if (FutanOrderedRecords.acceptsIncoming(incomingOrder, ready.record.order, published = true)) {
                        incomingPublished = true
                    } else {
                        bufferedLiveTimestamps += ready.record.timestampMs
                    }
                }
            }
            return incomingPublished
        }
    }

    override fun flushPending(): List<FutanRawRecord> {
        val published = mutableListOf<FutanRawRecord>()
        synchronized(publishLock) {
            if (isStopped() || !FutanPersistence.isActiveSensor(context, serial)) return emptyList()
            if (legacyUpgradePending) {
                performLegacyUpgradeLocked()
                if (legacyUpgradePending) return emptyList()
            }
            if (hasPendingCalibrationArchive) retryPendingCalibrationArchiveLocked()
            recoverPendingReadingLocked()
            drainContiguousLocked(published)
        }
        return published
    }

    override fun onGapUnrecoverable(fromOrder: Int, toOrder: Int): List<FutanRawRecord> {
        val published = mutableListOf<FutanRawRecord>()
        synchronized(publishLock) {
            if (isStopped() || !FutanPersistence.isActiveSensor(context, serial)) return emptyList()
            if (legacyUpgradePending) {
                performLegacyUpgradeLocked()
                if (legacyUpgradePending) return emptyList()
            }
            if (hasPendingCalibrationArchive) retryPendingCalibrationArchiveLocked()
            if (!ordered.markGapUnrecoverable(fromOrder, toOrder)) return emptyList()
            shadowEstimator.clear()
            algorithm.onPermanentGap(toOrder)
            if (!FutanPersistence.commitProcessedStep(
                    context = context,
                    sn = serial,
                    state = FutanAlgorithmStateCodec.SavedState(ordered.lastOrder(), algorithm.snapshot()),
                )
            ) {
                return emptyList()
            }
            Log.w(TAG, "confirmed permanent history gap $fromOrder..$toOrder; advancing cursor")
            drainContiguousLocked(published)
        }
        return published
    }

    override fun onCurrentSample(
        sample: FutanProtocol.FutanCurrentSample,
        nowMs: Long,
        phaseMs: Long,
        phaseOffsetMs: Long,
    ): Boolean {
        synchronized(publishLock) {
            val adc = sample.glucoseAdc * 0.01f
            val tempC = sample.tempAdc * 0.01f
            if (isStopped() || !FutanPersistence.isActiveSensor(context, serial)) return false
            if (legacyUpgradePending) {
                logShadowRejected("legacy_upgrade_pending", sample, adc, tempC, phaseMs, phaseOffsetMs)
                return false
            }
            if (!FutanPersistence.getUpdateInterval(context).requiresSubCurrentPolling) {
                logShadowRejected("polling_disabled", sample, adc, tempC, phaseMs, phaseOffsetMs)
                return false
            }
            val estimate = when (val result = shadowEstimator.evaluate(sample, nowMs)) {
                is FutanShadowEstimator.EstimateResult.Accepted -> result.estimate
                is FutanShadowEstimator.EstimateResult.Rejected -> {
                    logShadowRejected(result.reason, sample, adc, tempC, phaseMs, phaseOffsetMs)
                    return false
                }
            }
            val unit = Applic.unit
            val stock = LiveReadingLanes.stockEstimate(
                if (unit == 1) estimate.mgdl / FutanPublish.MGDL_PER_MMOL else estimate.mgdl,
                Float.NaN,
            )
            storeIntermediateReading(estimate.timestampMs, estimate.mgdl, serial)
            publishLive(stock, estimate.timestampMs, FutanPersistence.getSensorStartMs(context, serial))
            Log.i(
                TAG,
                "futan shadow order=${sample.orderNumber} adc=${formatFloat(adc)} tempC=${formatFloat(tempC)} " +
                    "phaseMs=$phaseMs offsetMs=$phaseOffsetMs elapsedMs=${estimate.elapsedMs} " +
                    "frac=${formatFloat(estimate.blendFraction)} slot=${estimate.slot} " +
                    "samples=${estimate.sampleCount} shadowMmol=${formatFloat(estimate.shadowMmol)} " +
                    "stockMmol=${formatFloat(estimate.mmol)}",
            )
            return true
        }
    }

    private fun logShadowRejected(
        reason: String,
        sample: FutanProtocol.FutanCurrentSample,
        adc: Float,
        tempC: Float,
        phaseMs: Long,
        phaseOffsetMs: Long,
    ) {
        Log.i(
            TAG,
            "futan shadow rejected reason=$reason order=${sample.orderNumber} " +
                "rawAdc=${sample.glucoseAdc} adc=${formatFloat(adc)} tempC=${formatFloat(tempC)} " +
                "phaseMs=$phaseMs offsetMs=$phaseOffsetMs",
        )
    }

    private fun drainContiguousLocked(published: MutableList<FutanRawRecord>) {
        while (true) {
            val next = ordered.takeNextContiguous() ?: break
            val outcome = processRecord(next)
            if (!outcome.processed) {
                if (outcome.retryable) {
                    ordered.requeue(next)
                } else {
                    ordered.fail(next)
                }
                break
            }
            ordered.clearFailures(next.record.order)
            if (outcome.published) published += next
        }
    }

    private fun processRecord(record: FutanRawRecord): ProcessOutcome {
        val order = record.record.order
        if (order <= ordered.lastOrder()) return ProcessOutcome(processed = false, published = false)
        val calibration = FutanPersistence.effectiveCalibration(context, serial)
            ?: return ProcessOutcome(processed = false, published = false, retryable = true)
        val before = algorithm.snapshot()
        val previousOrder = ordered.lastOrder()
        val reading = FutanPublish.map(record, calibration.first, calibration.second, VENDOR_P, algorithm)
            ?: return ProcessOutcome(processed = false, published = false, retryable = false)
        val mode = if (record.isHistory) "history" else "live"
        if (reading.isWarmup) {
            if (!FutanPersistence.commitProcessedStep(
                    context = context,
                    sn = serial,
                    state = FutanAlgorithmStateCodec.SavedState(order, algorithm.snapshot()),
                )
            ) {
                algorithm.restore(before)
                ordered.rewind(previousOrder)
                return ProcessOutcome(processed = false, published = false, retryable = true)
            }
            ordered.commit(order)
            logDiagnostic(
                order = order,
                mode = mode,
                warmup = true,
                k = calibration.first,
                b = calibration.second,
                tempC = record.record.temperatureC,
                preAdc = reading.preprocessedAdc,
                stockMmol = reading.mmol,
                resolvedLabel = "warmup",
            )
            return ProcessOutcome(processed = true, published = false)
        }

        val pending = FutanPersistence.PendingReading(serial, order, reading.timestampMs, reading.mgdl)
        if (!FutanPersistence.savePendingReading(context, pending)) {
            algorithm.restore(before)
            return ProcessOutcome(processed = false, published = false, retryable = true)
        }
        // Always route through the journaled batch writer so Mobile guarantees durable disk
        // acceptance before cursors advance or KEY_PENDING_READING is cleared; Wear registers no
        // Room bridge and returns SKIPPED (accepted = true), preserving Wear behavior.
        val historyAccepted = storeHistoryBatch(
            serial,
            longArrayOf(reading.timestampMs),
            floatArrayOf(reading.mgdl),
            floatArrayOf(0f),
        )
        if (!historyAccepted) {
            algorithm.restore(before)
            ordered.rewind(previousOrder)
            return ProcessOutcome(processed = false, published = false, retryable = true)
        }
        VirtualGlucoseSensorBridge.mirrorToNative(
            serial,
            listOf(VirtualGlucoseSensorBridge.Reading(timestampMs = reading.timestampMs, glucoseMgdl = reading.mgdl)),
            "Futan",
            family,
        )
        if (Applic.isWearable) {
            WearEstimateHistoryStore.pruneNear(serial, longArrayOf(reading.timestampMs))
        }
        val nextPersistedCursor = maxOf(persistedCursor, order)
        val committedSnapshot = algorithm.snapshot()
        if (!FutanPersistence.commitProcessedStep(
                context = context,
                sn = serial,
                state = FutanAlgorithmStateCodec.SavedState(order, committedSnapshot),
                persistedOrder = nextPersistedCursor,
                clearPendingReading = true,
            )
        ) {
            algorithm.restore(before)
            ordered.rewind(previousOrder)
            return ProcessOutcome(processed = false, published = false, retryable = true)
        }
        ordered.commit(order)
        persistedCursor = nextPersistedCursor
        val anchorNowMs = clockMs()
        val withinActiveWindow = !record.isHistory ||
            (reading.timestampMs in (anchorNowMs - FutanShadowEstimator.AUTHORITATIVE_INTERVAL_MS)..(anchorNowMs + 60_000L))
        if (withinActiveWindow) {
            shadowEstimator.onAuthoritativeRecord(
                FutanShadowEstimator.Anchor(
                    order = order,
                    recordTimestampMs = reading.timestampMs,
                    receivedAtMs = if (!record.isHistory) anchorNowMs else minOf(anchorNowMs, reading.timestampMs),
                    authoritativeMmol = reading.mmol,
                    temperatureC = record.record.temperatureC,
                    adc20 = record.record.adc,
                    snapshot = committedSnapshot,
                    k = calibration.first,
                    b = calibration.second,
                    p = VENDOR_P,
                ),
            )
        }
        var resolvedLabel = "history"
        if (!record.isHistory) {
            val unit = Applic.unit
            val stock = LiveReadingLanes.stock(
                if (unit == 1) reading.mgdl / FutanPublish.MGDL_PER_MMOL else reading.mgdl,
                Float.NaN,
            )
            val resolvedMmol = resolveDisplayMmol(stock, reading.timestampMs, unit)
            resolvedLabel = if (resolvedMmol.isFinite()) formatFloat(resolvedMmol) else "n/a"
            publishLive(stock, reading.timestampMs, FutanPersistence.getSensorStartMs(context, serial))
        }
        logDiagnostic(
            order = order,
            mode = mode,
            warmup = false,
            k = calibration.first,
            b = calibration.second,
            tempC = record.record.temperatureC,
            preAdc = reading.preprocessedAdc,
            stockMmol = reading.mmol,
            resolvedLabel = resolvedLabel,
        )
        return ProcessOutcome(processed = true, published = true)
    }

    private fun resolveDisplayMmol(stock: LiveReadingLanes, timestampMs: Long, unit: Int): Float =
        runCatching {
            val resolved = CurrentDisplaySource.resolveIncomingReading(
                reading = stock,
                rate = 0f,
                targetTimeMillis = timestampMs,
                preferredSensorId = serial,
                sensorGen = SENSOR_GEN,
                index = 0,
                source = "futan-diag",
                historyWindowMs = DisplayTrendSource.TREND_WINDOW_MS,
                preferIncomingSample = true,
            ) ?: return Float.NaN
            val primary = resolved.primaryValue
            if (!primary.isFinite() || primary <= 0f) Float.NaN
            else if (unit == 1) primary else primary / FutanPublish.MGDL_PER_MMOL
        }.getOrDefault(Float.NaN)

    private fun logDiagnostic(
        order: Int,
        mode: String,
        warmup: Boolean,
        k: Float,
        b: Float,
        tempC: Float,
        preAdc: Float,
        stockMmol: Float,
        resolvedLabel: String,
    ) {
        val algOrder = order + 1
        Log.i(
            TAG,
            "futan record order=$order algOrder=$algOrder mode=$mode warmup=$warmup " +
                "k=${formatFloat(k)} b=${formatFloat(b)} p=${formatFloat(VENDOR_P)} " +
                "tempC=${formatFloat(tempC)} preAdc=${formatFloat(preAdc)} " +
                "stockMmol=${formatFloat(stockMmol)} resolvedMmol=$resolvedLabel",
        )
    }

    private fun formatFloat(value: Float): String =
        if (value.isFinite()) String.format(Locale.US, "%.4f", value) else "NaN"

    companion object {
        private const val TAG = "FutanPublish"
        private const val SENSOR_GEN = 0
        const val VENDOR_P = FutanAlgorithm.VENDOR_P
    }
}
