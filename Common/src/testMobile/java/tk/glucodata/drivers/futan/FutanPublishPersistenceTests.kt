package tk.glucodata.drivers.futan

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tk.glucodata.drivers.ManagedSensorUiFamily

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FutanPublishPersistenceTests {

    private val serial = "CB123412750817"

    private fun context(): Context {
        val context = ApplicationProvider.getApplicationContext<Context>()
        FutanPersistence.clear(context)
        FutanPersistence.setSerialNumber(context, serial)
        return context
    }

    private fun sink(context: Context) = FutanAppSink(context, serial, ManagedSensorUiFamily.FUTAN)

    @Test
    fun missingSnapshotForcesFullHistoryReplay() {
        val context = context()
        FutanPersistence.setLastIndex(context, 600)

        sink(context)

        assertEquals(-1, FutanPersistence.getLastIndex(context))
    }

    @Test
    fun corruptSnapshotForcesFullHistoryReplay() {
        val context = context()
        FutanPersistence.setLastIndex(context, 600)
        FutanPersistence.saveAlgorithmState(
            context,
            "CB123400050010",
            FutanAlgorithmStateCodec.SavedState(600, FutanAlgorithm().snapshot()),
        )

        sink(context)

        assertEquals(-1, FutanPersistence.getLastIndex(context))
    }

    @Test
    fun validSnapshotKeepsTheCursor() {
        val context = context()
        FutanPersistence.setLastIndex(context, 24)
        FutanPersistence.saveAlgorithmState(
            context,
            serial,
            FutanAlgorithmStateCodec.SavedState(24, FutanAlgorithm().snapshot()),
        )

        sink(context)

        assertEquals(24, FutanPersistence.getLastIndex(context))
    }

    @Test
    fun cursorAheadOfCommittedStateIsPulledBack() {
        val context = context()
        FutanPersistence.setLastIndex(context, 600)
        FutanPersistence.saveAlgorithmState(
            context,
            serial,
            FutanAlgorithmStateCodec.SavedState(24, FutanAlgorithm().snapshot()),
        )

        sink(context)

        assertEquals(24, FutanPersistence.getLastIndex(context))
    }

    @Test
    fun pendingReadingIsConsumedOnRestart() {
        val context = context()
        FutanPersistence.setLastIndex(context, 24)
        FutanPersistence.saveAlgorithmState(
            context,
            serial,
            FutanAlgorithmStateCodec.SavedState(24, FutanAlgorithm().snapshot()),
        )
        FutanPersistence.savePendingReading(
            context,
            FutanPersistence.PendingReading(serial, 24, 1_700_000_000_000L, 100f),
        )

        sink(context)

        assertNull(FutanPersistence.loadPendingReading(context))
    }
}
