package tk.glucodata.drivers.futan

import android.content.Context
import tk.glucodata.Applic
import tk.glucodata.HistorySyncAccess
import tk.glucodata.LiveReadingLanes
import tk.glucodata.SuperGattCallback
import tk.glucodata.UiRefreshBus
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.VirtualGlucoseSensorBridge
import java.util.TreeMap

data class FutanRawRecord(
    val record: FutanProtocol.FutanRecord,
    val isHistory: Boolean,
)

data class FutanPublishReading(
    val timestampMs: Long,
    val mmol: Float,
    val mgdl: Float,
)

object FutanPublish {
    const val MGDL_PER_MMOL = 18f
    const val MAX_VALIDATED_ORDER = 4044

    private const val SENSOR_GEN = 0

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
        val snapshot = algorithm.snapshot()
        val mmol = algorithm.sequence(raw.record.adc, raw.record.temperatureC, k, b, nativeOrder, p)
        if (!mmol.isFinite() || mmol <= 0f || mmol > 40f) {
            algorithm.restore(snapshot)
            return null
        }
        return FutanPublishReading(timestampMs, mmol, mmol * MGDL_PER_MMOL)
    }
}

internal class FutanOrderedRecords(
    initialLastOrder: Int,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        const val MAX_FAILURES = 3
        const val REORDER_WINDOW_MS = 30_000L

        fun acceptsIncoming(incomingOrder: Int, publishedOrder: Int, published: Boolean): Boolean =
            published && publishedOrder == incomingOrder
    }

    private val pending = TreeMap<Int, FutanRawRecord>()
    private val failures = HashMap<Int, Int>()
    private val arrival = HashMap<Int, Long>()
    private var committed = initialLastOrder

    fun lastOrder(): Int = committed

    fun offer(record: FutanRawRecord): FutanRawRecord? {
        val order = record.record.order
        if (order <= committed) return null
        val existing = pending[order]
        if (existing == null || (existing.isHistory && !record.isHistory)) {
            pending[order] = record
            arrival[order] = clock()
        }
        val first = pending.firstEntry() ?: return null
        return when {
            first.key == committed + 1 -> release(first.key)
            clock() - (arrival[first.key] ?: clock()) >= REORDER_WINDOW_MS -> {
                committed = first.key - 1
                release(first.key)
            }
            else -> null
        }
    }

    private fun release(key: Int): FutanRawRecord? {
        arrival.remove(key)
        return pending.remove(key)
    }

    fun nextPending(): FutanRawRecord? {
        val first = pending.firstEntry() ?: return null
        arrival.remove(first.key)
        pending.remove(first.key)
        return first.value
    }

    fun flush(): List<FutanRawRecord> {
        val all = mutableListOf<FutanRawRecord>()
        while (true) {
            val next = nextPending() ?: break
            all += next
        }
        return all
    }

    fun fail(record: FutanRawRecord) {
        val order = record.record.order
        val count = (failures[order] ?: 0) + 1
        failures[order] = count
        if (count >= MAX_FAILURES) {
            tk.glucodata.Log.e("FutanPublish", "skipping unpublishable order $order after $count failures")
            arrival.remove(order)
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
        arrival.remove(order)
    }

    fun rewind(order: Int) {
        if (order < committed) committed = order
        failures.clear()
        arrival.clear()
    }
}

interface FutanPublishSink {
    fun onRecord(record: FutanRawRecord): Boolean
    fun flushPending(): List<FutanRawRecord>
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
    private val isStopped: () -> Boolean = { false },
) : FutanPublishSink {
    private val algorithm = FutanAlgorithm()
    private val ordered: FutanOrderedRecords

    init {
        val saved = FutanPersistence.loadAlgorithmState(context, serial)
        val usable = saved != null && saved.lastOrder in -1 until FutanPublish.MAX_VALIDATED_ORDER
        if (usable) {
            algorithm.restore(saved!!.snapshot)
            ordered = FutanOrderedRecords(saved.lastOrder)
            val cursor = FutanPersistence.getLastIndex(context)
            if (cursor > ordered.lastOrder()) FutanPersistence.setLastIndex(context, ordered.lastOrder())
            FutanPersistence.loadPendingReading(context)?.let { pending ->
                if (pending.sensorId.equals(serial, ignoreCase = true) && pending.order <= ordered.lastOrder()) {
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
                }
                FutanPersistence.clearPendingReading(context)
            }
        } else {
            ordered = FutanOrderedRecords(-1)
            FutanPersistence.setLastIndex(context, -1)
            FutanPersistence.clearPendingReading(context)
        }
    }

    override fun onRecord(record: FutanRawRecord): Boolean {
        synchronized(publishLock) {
            if (isStopped()) return false
            val incomingOrder = record.record.order
            val ready = ordered.offer(record) ?: return false
            val published = publish(ready)
            if (published) ordered.clearFailures(ready.record.order) else ordered.fail(ready)
            return FutanOrderedRecords.acceptsIncoming(incomingOrder, ready.record.order, published)
        }
    }

    override fun flushPending(): List<FutanRawRecord> {
        val published = mutableListOf<FutanRawRecord>()
        synchronized(publishLock) {
            if (isStopped()) return emptyList()
            while (true) {
                val next = ordered.nextPending() ?: break
                if (!publish(next)) {
                    ordered.fail(next)
                    break
                }
                published += next
            }
        }
        return published
    }

    private fun publish(record: FutanRawRecord): Boolean {
        val order = record.record.order
        if (order <= ordered.lastOrder()) return false
        val calibration = FutanPersistence.effectiveCalibration(context) ?: return false
        val before = algorithm.snapshot()
        val previousOrder = ordered.lastOrder()
        val reading = FutanPublish.map(record, calibration.first, calibration.second, VENDOR_P, algorithm)
            ?: return false
        val pending = FutanPersistence.PendingReading(serial, order, reading.timestampMs, reading.mgdl)
        if (!FutanPersistence.savePendingReading(context, pending)) {
            algorithm.restore(before)
            return false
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
            return false
        }
        ordered.commit(order)
        if (!record.isHistory) {
            val unit = Applic.unit
            val stock = LiveReadingLanes.stock(
                if (unit == 1) reading.mgdl / FutanPublish.MGDL_PER_MMOL else reading.mgdl,
                Float.NaN,
            )
            SuperGattCallback.processExternalCurrentReading(
                serial,
                stock,
                0f,
                reading.timestampMs,
                SENSOR_GEN,
                FutanPersistence.getSensorStartMs(context),
            )
            UiRefreshBus.requestDataRefresh()
        }
        FutanPersistence.clearPendingReading(context)
        return true
    }

    companion object {
        private const val SENSOR_GEN = 0
        private const val VENDOR_P = 1.1f
    }
}
