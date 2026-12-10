package tk.glucodata.ui

import tk.glucodata.GlucoseReadingSource
import tk.glucodata.SensorOwnershipRuntime

internal fun recentReadingArrivalMs(reading: GlucosePoint): Long? =
    if (reading.source == GlucoseReadingSource.SENSOR) {
        // Live and recovered local samples have the same storage source. Only
        // an accepted live callback can prove this head arrived live.
        SensorOwnershipRuntime.localReadingArrivalMs(reading.sensorSerial, reading.timestamp)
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
