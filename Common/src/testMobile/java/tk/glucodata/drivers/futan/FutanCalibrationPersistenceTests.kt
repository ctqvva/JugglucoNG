package tk.glucodata.drivers.futan

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FutanCalibrationPersistenceTests {

    @Test
    fun seedingBySnStoresVendorCalibration() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        FutanPersistence.clear(context)
        FutanPersistence.setSerialNumber(context, "CB123412750817")

        FutanPersistence.setCalibrationFromSn(context, FutanPersistence.getSerialNumber(context))

        assertEquals(1.275f, FutanPersistence.getCalibrationK(context), 0f)
        assertEquals(0.817f, FutanPersistence.getCalibrationB(context), 0f)
    }

    @Test
    fun effectiveCalibrationDerivesFromSnWhenPrefsAreMissing() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        FutanPersistence.clear(context)
        FutanPersistence.setSerialNumber(context, "CB123400050010")

        val calibration = FutanPersistence.effectiveCalibration(context)

        assertEquals(0.005f, calibration!!.first, 0f)
        assertEquals(0.01f, calibration.second, 0f)
        assertEquals(0.005f, FutanPersistence.getCalibrationK(context), 0f)
    }

    @Test
    fun invalidSnClearsStaleCalibration() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        FutanPersistence.clear(context)
        FutanPersistence.setCalibration(context, 1.275f, 0.817f)

        FutanPersistence.setCalibrationFromSn(context, "CB1234567890AB")

        assertTrue(FutanPersistence.getCalibrationK(context).isNaN())
        assertTrue(FutanPersistence.getCalibrationB(context).isNaN())
    }

    @Test
    fun registrySeedingUsesSnCalibrationWithoutExplicitParameters() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        FutanPersistence.clear(context)

        val sensorId = FutanRegistry.addSensor(
            context,
            "CB123499991234",
            "0102030405060708",
            "AA:BB:CC:DD:EE:FF",
        )

        assertEquals("CB123499991234", sensorId)
        assertEquals(9.999f, FutanPersistence.getCalibrationK(context), 0f)
        assertEquals(1.234f, FutanPersistence.getCalibrationB(context), 0f)
    }
}
