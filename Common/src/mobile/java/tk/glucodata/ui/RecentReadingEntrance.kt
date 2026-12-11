package tk.glucodata.ui

import tk.glucodata.GlucoseReadingSource
import tk.glucodata.SensorOwnershipRuntime
import tk.glucodata.WearSync2

internal fun recentReadingArrivalMs(reading: GlucosePoint): Long? =
    if (reading.source == GlucoseReadingSource.SENSOR) {
        // Live and recovered samples have the same storage source. Require an
        // accepted local callback or an explicitly marked watch live arrival.
        SensorOwnershipRuntime.localReadingArrivalMs(reading.sensorSerial, reading.timestamp)
            ?: WearSync2.watchReadingArrivalMs(reading.sensorSerial, reading.timestamp)
    } else {
        // Remote and imported pipelines do not report local BLE receipt time.
        reading.timestamp
    }

/** Recognize a new leading row without treating a history snapshot as a stream of inserts. */
internal class RecentReadingEntrance {
    private var latestAppliedMs: Long? = null

    fun shouldAnimate(headMs: Long?, arrivedAtMs: Long?, resumedAtMs: Long?): Boolean =
        headMs != null && arrivedAtMs != null && resumedAtMs != null && arrivedAtMs >= resumedAtMs &&
            latestAppliedMs?.let { headMs > it } == true

    fun recordHead(headMs: Long?) {
        if (headMs != null && latestAppliedMs?.let { headMs <= it } != true) {
            latestAppliedMs = headMs
        }
    }
}
