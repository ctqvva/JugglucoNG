package tk.glucodata.drivers.futan

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FutanAlgorithmStatePersistenceTests {

    @Test
    fun savedStateSurvivesReloadForTheSameSensor() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        FutanPersistence.clear(context)
        FutanPersistence.setSerialNumber(context, "CB123412750817")
        val saved = FutanAlgorithmStateCodec.SavedState(24, FutanAlgorithm().snapshot())

        assertTrue(FutanPersistence.saveAlgorithmState(context, "CB123412750817", saved))
        val loaded = FutanPersistence.loadAlgorithmState(context, "CB123412750817")

        assertNotNull(loaded)
        assertEquals(24, loaded!!.lastOrder)
        assertEquals(saved.snapshot.state[59], loaded.snapshot.state[59], 0.0)
    }

    @Test
    fun changingSensorInvalidatesSavedState() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        FutanPersistence.clear(context)
        FutanPersistence.setSerialNumber(context, "CB123412750817")
        FutanPersistence.saveAlgorithmState(
            context,
            "CB123412750817",
            FutanAlgorithmStateCodec.SavedState(24, FutanAlgorithm().snapshot()),
        )

        FutanPersistence.setSerialNumber(context, "CB123400050010")

        assertNull(FutanPersistence.loadAlgorithmState(context, "CB123412750817"))
        assertNull(FutanPersistence.loadAlgorithmState(context, "CB123400050010"))
    }

    @Test
    fun corruptedPrefsAreIgnored() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        FutanPersistence.clear(context)
        FutanPersistence.setSerialNumber(context, "CB123412750817")
        context.getSharedPreferences("tk.glucodata_futan_prefs", Context.MODE_PRIVATE)
            .edit().putString("futan_alg_state_v1", "garbage").commit()

        assertNull(FutanPersistence.loadAlgorithmState(context, "CB123412750817"))
    }
}
