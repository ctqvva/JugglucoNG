package tk.glucodata.drivers.futan

import android.content.Context
import tk.glucodata.Applic
import tk.glucodata.HistorySyncAccess
import tk.glucodata.LiveReadingLanes
import tk.glucodata.SuperGattCallback
import tk.glucodata.UiRefreshBus
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.VirtualGlucoseSensorBridge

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

interface FutanPublishSink {
    fun onRecord(record: FutanRawRecord)
}

class FutanNoopSink : FutanPublishSink {
    override fun onRecord(record: FutanRawRecord) = Unit
}

class FutanAppSink(
    private val context: Context,
    private val serial: String,
    private val family: ManagedSensorUiFamily,
    private val publishLock: Any = Any(),
    private val isStopped: () -> Boolean = { false },
) : FutanPublishSink {
    private var lastOrder = -1
    private val algorithm = FutanAlgorithm().apply {
        FutanPersistence.loadAlgorithmState(context, serial)?.let { saved ->
            if (saved.lastOrder in -1 until FutanPublish.MAX_VALIDATED_ORDER) {
                restore(saved.snapshot)
                lastOrder = saved.lastOrder
            }
        }
    }

    override fun onRecord(record: FutanRawRecord) {
        synchronized(publishLock) {
            if (isStopped()) return
            val order = record.record.order
            if (order <= lastOrder) return
            val calibration = FutanPersistence.effectiveCalibration(context) ?: return
            val previousOrder = lastOrder
            val before = algorithm.snapshot()
            val reading = FutanPublish.map(record, calibration.first, calibration.second, VENDOR_P, algorithm) ?: return
            if (!FutanPersistence.saveAlgorithmState(
                    context,
                    serial,
                    FutanAlgorithmStateCodec.SavedState(order, algorithm.snapshot()),
                )
            ) {
                algorithm.restore(before)
                lastOrder = previousOrder
                return
            }
            lastOrder = order
            HistorySyncAccess.storeCurrentReadingAsync(reading.timestampMs, reading.mgdl, 0f, 0f, serial)
            VirtualGlucoseSensorBridge.mirrorToNative(
                serial,
                listOf(VirtualGlucoseSensorBridge.Reading(timestampMs = reading.timestampMs, glucoseMgdl = reading.mgdl)),
                "Futan",
                family,
            )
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
        }
    }

    companion object {
        private const val SENSOR_GEN = 0
        private const val VENDOR_P = 1.1f
    }
}
