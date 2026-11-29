package tk.glucodata.data.calibration

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tk.glucodata.data.calibration.CalibrationManager.CalibrationAlgorithm

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class CalibrationAlgorithmStringsTests {
    private val context: Application get() = ApplicationProvider.getApplicationContext()

    @Test
    fun theEnglishNamesAndTheLogStayWhatTheyWere() {
        // Moving the names to resources must not change English, the log or what is stored.
        val expected = mapOf(
            CalibrationAlgorithm.SANE_WEIGHTED_OLS to Triple("sane_weighted_ols", "Sane Weighted OLS", "Recency-weighted linear fit with slope guardrails"),
            CalibrationAlgorithm.XDRIP_MEDIAN_SLOPE to Triple("xdrip_median_slope", "xDrip Median Slope", "Median pair-slope fit (Theil-Sen style), robust to outliers"),
            CalibrationAlgorithm.TIME_WEIGHTED_ROBUST_REGRESSION to Triple("time_weighted_robust_regression", "Time-Weighted Robust Regression", "Huber-style weighted regression with temporal decay"),
            CalibrationAlgorithm.ELASTIC_TIME_WEIGHTED_INTERPOLATION to Triple("elastic_time_weighted_interpolation", "Elastic Time-Weighted Point Interpolation", "Local anchor interpolation blended with global trend"),
            CalibrationAlgorithm.ADAPTIVE_ENSEMBLE to Triple("adaptive_ensemble", "Adaptive Ensemble (Recommended)", "Blends robust, elastic and median-slope predictions"),
        )
        assertEquals(CalibrationAlgorithm.entries.toSet(), expected.keys)
        for ((algorithm, names) in expected) {
            assertEquals(names.first, algorithm.storageValue)
            assertEquals(names.second, algorithm.logName)
            assertEquals(names.second, context.getString(algorithm.titleRes))
            assertEquals(names.third, context.getString(algorithm.descriptionRes))
        }
    }

    @Test
    @Config(qualifiers = "zh")
    fun theNamesAreTranslated() {
        for (algorithm in CalibrationAlgorithm.entries) {
            val title = context.getString(algorithm.titleRes)
            assert(title != algorithm.logName) { "${algorithm.name} title is still English: $title" }
        }
        assertEquals(CalibrationAlgorithm.entries.size, CalibrationAlgorithm.entries.map { it.titleRes }.toSet().size)
        assertEquals(CalibrationAlgorithm.entries.size, CalibrationAlgorithm.entries.map { it.descriptionRes }.toSet().size)
    }
}
