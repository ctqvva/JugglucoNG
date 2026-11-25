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

    private const val SENSOR_GEN = 0

    fun map(
        raw: FutanRawRecord,
        k: Float,
        b: Float,
        p: Float,
        algorithm: FutanAlgorithm,
    ): FutanPublishReading? {
        if (!k.isFinite() || k <= 0f || !b.isFinite() || b < 0f || !p.isFinite() || p <= 0f) return null
        val timestampMs = raw.record.timestampMs
        if (timestampMs <= 0L) return null
        val mmol = algorithm.sequence(raw.record.adc, raw.record.temperatureC, k, b, raw.record.order, p)
        if (!mmol.isFinite() || mmol <= 0f || mmol > 40f) return null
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
) : FutanPublishSink {
    private val algorithm = FutanAlgorithm()
    private var lastOrder = 0

    override fun onRecord(record: FutanRawRecord) {
        val k = FutanPersistence.getCalibrationK(context)
        val b = FutanPersistence.getCalibrationB(context)
        val p = 1.1000973f
        if (record.record.order <= lastOrder) algorithm.beginSequence()
        lastOrder = record.record.order
        val reading = FutanPublish.map(record, k, b, p, algorithm) ?: return
        HistorySyncAccess.storeCurrentReadingAsync(reading.timestampMs, reading.mgdl, 0f, 0f, serial)
        VirtualGlucoseSensorBridge.mirrorToNative(
            serial,
            listOf(VirtualGlucoseSensorBridge.Reading(timestampMs = reading.timestampMs, glucoseMgdl = reading.mgdl)),
            "Futan",
            family,
        )
        val unit = Applic.unit
        val stock = LiveReadingLanes.stock(if (unit == 1) reading.mgdl / FutanPublish.MGDL_PER_MMOL else reading.mgdl, Float.NaN)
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

    companion object {
        private const val SENSOR_GEN = 0
    }
}
