package tk.glucodata.drivers.futan

import android.content.Context
import tk.glucodata.Applic
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.DisplayTrendSource
import tk.glucodata.HistorySyncAccess
import tk.glucodata.LiveReadingLanes
import tk.glucodata.Log
import tk.glucodata.SuperGattCallback
import tk.glucodata.UiRefreshBus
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

        fun acceptsIncoming(incomingOrder: Int, publishedOrder: Int, published: Boolean): Boolean =
            published && publishedOrder == incomingOrder
    }

    private val pending = TreeMap<Int, FutanRawRecord>()
    private val failures = HashMap<Int, Int>()
    private var committed = initialLastOrder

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
    fun flushPending(): List<FutanRawRecord>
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
    private val isStopped: () -> Boolean = { false },
) : FutanPublishSink {
    private data class ProcessOutcome(
        val processed: Boolean,
        val published: Boolean,
    )

    private val algorithm = FutanAlgorithm()
    private val ordered: FutanOrderedRecords
    private var persistedCursor: Int = -1
    private val bufferedLiveTimestamps = mutableListOf<Long>()

    init {
        val saved = FutanPersistence.loadAlgorithmState(context, serial)
        val usable = saved != null && saved.lastOrder in -1 until FutanPublish.MAX_VALIDATED_ORDER
        if (usable) {
            algorithm.restore(saved!!.snapshot)
            ordered = FutanOrderedRecords(saved.lastOrder)
            val cursor = FutanPersistence.getProcessedOrder(context)
            if (cursor > ordered.lastOrder()) FutanPersistence.setProcessedOrder(context, ordered.lastOrder())
            val storedPersisted = FutanPersistence.getPersistedOrder(context)
            persistedCursor = when {
                storedPersisted >= 0 -> minOf(storedPersisted, ordered.lastOrder())
                ordered.lastOrder() >= FutanPublish.FIRST_PUBLISHED_ORDER -> ordered.lastOrder()
                else -> -1
            }
            if (storedPersisted > ordered.lastOrder()) {
                FutanPersistence.setPersistedOrder(context, persistedCursor)
            }
            FutanPersistence.loadPendingReading(context)?.let { pending ->
                if (pending.sensorId.equals(serial, ignoreCase = true) &&
                    pending.order <= ordered.lastOrder() &&
                    !FutanPublish.isWarmupOrder(pending.order)
                ) {
                    HistorySyncAccess.storeCurrentReadingAsync(pending.timestampMs, pending.mgdl, 0f, 0f, serial)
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
                FutanPersistence.clearPendingReading(context)
            }
        } else {
            ordered = FutanOrderedRecords(-1)
            persistedCursor = -1
            FutanPersistence.setProcessedOrder(context, -1)
            FutanPersistence.setPersistedOrder(context, -1)
            FutanPersistence.clearPendingReading(context)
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
            if (isStopped()) return false
            val incomingOrder = record.record.order
            ordered.buffer(record)
            var incomingPublished = false
            while (true) {
                val ready = ordered.takeNextContiguous() ?: break
                val outcome = processRecord(ready)
                if (!outcome.processed) {
                    ordered.fail(ready)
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
            if (isStopped()) return emptyList()
            while (true) {
                val next = ordered.takeNextContiguous() ?: break
                val outcome = processRecord(next)
                if (!outcome.processed) {
                    ordered.fail(next)
                    break
                }
                ordered.clearFailures(next.record.order)
                if (outcome.published) published += next
            }
        }
        return published
    }

    private fun processRecord(record: FutanRawRecord): ProcessOutcome {
        val order = record.record.order
        if (order <= ordered.lastOrder()) return ProcessOutcome(processed = false, published = false)
        val calibration = FutanPersistence.effectiveCalibration(context)
            ?: return ProcessOutcome(processed = false, published = false)
        val before = algorithm.snapshot()
        val previousOrder = ordered.lastOrder()
        val reading = FutanPublish.map(record, calibration.first, calibration.second, VENDOR_P, algorithm)
            ?: return ProcessOutcome(processed = false, published = false)
        val mode = if (record.isHistory) "history" else "live"
        if (reading.isWarmup) {
            if (!FutanPersistence.saveAlgorithmState(
                    context,
                    serial,
                    FutanAlgorithmStateCodec.SavedState(order, algorithm.snapshot()),
                )
            ) {
                algorithm.restore(before)
                ordered.rewind(previousOrder)
                return ProcessOutcome(processed = false, published = false)
            }
            ordered.commit(order)
            FutanPersistence.setProcessedOrder(context, order)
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
            return ProcessOutcome(processed = false, published = false)
        }
        if (record.isHistory) {
            HistorySyncAccess.storeSensorHistoryBatchAsync(
                serial,
                longArrayOf(reading.timestampMs),
                floatArrayOf(reading.mgdl),
                floatArrayOf(0f),
            )
        } else {
            HistorySyncAccess.storeCurrentReadingAsync(reading.timestampMs, reading.mgdl, 0f, 0f, serial)
        }
        VirtualGlucoseSensorBridge.mirrorToNative(
            serial,
            listOf(VirtualGlucoseSensorBridge.Reading(timestampMs = reading.timestampMs, glucoseMgdl = reading.mgdl)),
            "Futan",
            family,
        )
        if (!FutanPersistence.saveAlgorithmState(
                context,
                serial,
                FutanAlgorithmStateCodec.SavedState(order, algorithm.snapshot()),
            )
        ) {
            algorithm.restore(before)
            ordered.rewind(previousOrder)
            return ProcessOutcome(processed = false, published = false)
        }
        ordered.commit(order)
        FutanPersistence.setProcessedOrder(context, order)
        if (order > persistedCursor) {
            persistedCursor = order
            FutanPersistence.setPersistedOrder(context, persistedCursor)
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
            publishLive(stock, reading.timestampMs, FutanPersistence.getSensorStartMs(context))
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
        FutanPersistence.clearPendingReading(context)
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
        private const val VENDOR_P = 1.1f
    }
}
