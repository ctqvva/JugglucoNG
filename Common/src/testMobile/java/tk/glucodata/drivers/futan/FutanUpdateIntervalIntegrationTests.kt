package tk.glucodata.drivers.futan

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tk.glucodata.LiveReadingLanes
import tk.glucodata.drivers.ManagedSensorUiFamily

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FutanUpdateIntervalIntegrationTests {

    private val sn = "CB123412750817"

    private fun record(order: Int, timestampMs: Long, adcBase: Float, tempC: Float = 33.2f): FutanRawRecord =
        FutanRawRecord(
            record = FutanProtocol.FutanRecord(
                order = order,
                state = 3,
                battery = 85,
                temperatureC = tempC,
                adc = FloatArray(20) { adcBase + it * 0.005f },
                timestampMs = timestampMs,
            ),
            isHistory = false,
        )

    @Test
    fun persistenceDefaultsToOneMinuteAndPersistsAllSupportedIntervals() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        FutanPersistence.clear(context)
        FutanPersistence.setSerialNumber(context, sn)

        assertEquals(FutanUpdateInterval.MIN_1, FutanPersistence.getUpdateInterval(context))
        for (interval in FutanUpdateInterval.entries) {
            assertTrue(FutanPersistence.setUpdateIntervalForSensor(context, sn, interval))
            assertEquals(interval, FutanPersistence.getUpdateInterval(context))
        }
        // Wrong sensor ID cannot mutate active sensor interval
        assertFalse(FutanPersistence.setUpdateIntervalForSensor(context, "CB999999999999", FutanUpdateInterval.SEC_15))
        assertEquals(FutanUpdateInterval.MIN_5, FutanPersistence.getUpdateInterval(context))
    }

    @Test
    fun intermediateEstimatesPreserveAuthoritativeStateHistoryAndCalibrationAcrossIntervalChanges() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        FutanPersistence.clear(context)
        FutanPersistence.setSerialNumber(context, sn)
        FutanPersistence.setCalibration(context, 0.681f, 0.468f)

        val livePublished = mutableListOf<Pair<Long, Float>>()
        val historyBatches = mutableListOf<Pair<Long, Float>>()
        var nowMs = 1_750_000_000_000L

        val sink = FutanAppSink(
            context = context,
            serial = sn,
            family = ManagedSensorUiFamily.FUTAN,
            publishLive = { stock: LiveReadingLanes, ts: Long, _: Long ->
                livePublished += ts to stock.stockAuto
            },
            storeHistoryBatch = { _, timestamps, values, _ ->
                for (i in timestamps.indices) historyBatches += timestamps[i] to values[i]
                true
            },
            clockMs = { nowMs },
        )

        // Feed warm-up orders 0..11 plus first authoritative published order 12
        for (order in 0..12) {
            nowMs = 1_750_000_000_000L + order * 300_000L
            sink.onRecord(record(order, nowMs, adcBase = 4.2f))
        }
        val stateAfter12 = FutanPersistence.loadAlgorithmState(context, sn)
        assertNotNull(stateAfter12)
        assertEquals(12, stateAfter12!!.lastOrder)
        assertEquals(1, historyBatches.size)
        assertEquals(1, livePublished.size)

        // 1. Default (1m): zero-ADC SUB_CURRENT response is never published as glucose
        assertFalse(
            sink.onCurrentSample(
                FutanProtocol.FutanCurrentSample(12, 3, 85, 3320, 0),
                nowMs = nowMs + 55_000L,
                phaseMs = 500L,
                phaseOffsetMs = 10_000L,
            ),
        )
        assertEquals(1, historyBatches.size)
        assertEquals(1, livePublished.size)

        // Valid nonzero SUB_CURRENT sample publishes live ONLY, zero history writes, zero state change
        assertTrue(
            sink.onCurrentSample(
                FutanProtocol.FutanCurrentSample(12, 3, 85, 3320, 440),
                nowMs = nowMs + 60_000L,
                phaseMs = 10_000L,
                phaseOffsetMs = 10_000L,
            ),
        )
        assertEquals(1, historyBatches.size)
        assertEquals(2, livePublished.size)
        assertEquals(
            FutanAlgorithmStateCodec.encode(stateAfter12),
            FutanAlgorithmStateCodec.encode(FutanPersistence.loadAlgorithmState(context, sn)!!),
        )
        assertEquals(12, sink.processedOrder())
        assertEquals(12, sink.persistedOrder())

        // 2. Switch dynamically to 15s without reconnecting or resetting state
        assertTrue(FutanPersistence.setUpdateIntervalForSensor(context, sn, FutanUpdateInterval.SEC_15))
        assertTrue(
            sink.onCurrentSample(
                FutanProtocol.FutanCurrentSample(12, 3, 85, 3315, 446),
                nowMs = nowMs + 75_000L,
            ),
        )
        assertEquals(1, historyBatches.size)
        assertEquals(3, livePublished.size)
        assertTrue(livePublished[2].first > livePublished[1].first)

        // 3. Switch dynamically to 5m -> intermediate estimates immediately suppressed
        assertTrue(FutanPersistence.setUpdateIntervalForSensor(context, sn, FutanUpdateInterval.MIN_5))
        assertFalse(
            sink.onCurrentSample(
                FutanProtocol.FutanCurrentSample(12, 3, 85, 3310, 452),
                nowMs = nowMs + 120_000L,
            ),
        )
        assertEquals(1, historyBatches.size)
        assertEquals(3, livePublished.size)

        // 4. Switch dynamically to 30s -> resumes without state reset
        assertTrue(FutanPersistence.setUpdateIntervalForSensor(context, sn, FutanUpdateInterval.SEC_30))
        assertTrue(
            sink.onCurrentSample(
                FutanProtocol.FutanCurrentSample(12, 3, 85, 3310, 458),
                nowMs = nowMs + 150_000L,
            ),
        )
        assertEquals(4, livePublished.size)
        assertEquals(1, historyBatches.size)

        // 5. Next authoritative 5-minute record (order 13) produces bit-for-bit identical output to a clean 5m-only run
        val order13Ts = nowMs + 300_000L
        nowMs = order13Ts
        val rec13 = record(13, order13Ts, adcBase = 4.6f, tempC = 33.0f)
        assertTrue(sink.onRecord(rec13))
        assertEquals(2, historyBatches.size)
        assertEquals(13, sink.processedOrder())
        assertEquals(13, sink.persistedOrder())

        // Verify against fresh reference algorithm replayed strictly on 5-minute records 0..13
        val refAlg = FutanAlgorithm()
        var refMmol = 0f
        for (order in 0..12) {
            val r = record(order, 1_750_000_000_000L + order * 300_000L, adcBase = 4.2f)
            refMmol = refAlg.sequence(r.record.adc, r.record.temperatureC, 0.681f, 0.468f, order + 1, FutanAlgorithm.VENDOR_P)
        }
        refMmol = refAlg.sequence(rec13.record.adc, rec13.record.temperatureC, 0.681f, 0.468f, 14, FutanAlgorithm.VENDOR_P)
        assertEquals(refMmol * FutanPublish.MGDL_PER_MMOL, historyBatches.last().second, 1e-4f)
    }
}
