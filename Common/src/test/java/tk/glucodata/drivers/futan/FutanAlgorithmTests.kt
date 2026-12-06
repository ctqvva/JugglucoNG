package tk.glucodata.drivers.futan

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class FutanAlgorithmTests {

    private fun resource(name: String): JSONObject {
        val stream = javaClass.getResourceAsStream("/futan/$name")
            ?: throw AssertionError("$name missing")
        return JSONObject(stream.bufferedReader().use { it.readText() })
    }

    private fun parseAdc(raw: Any): FloatArray = when (raw) {
        is JSONArray -> FloatArray(raw.length()) { raw.getDouble(it).toFloat() }
        is Number -> FloatArray(10) { raw.toFloat() }
        else -> throw AssertionError("unexpected adc type: $raw")
    }

    @Test
    fun captured450RecordsMatchNativeV2116FullPrecisionAnd438Of438PdfExactly() {
        val root = resource("v2116-captured-oracle.json")
        val k = root.getDouble("k").toFloat()
        val b = root.getDouble("b").toFloat()
        val p = root.getDouble("p").toFloat()
        assertEquals(FutanAlgorithm.VENDOR_P, p, 0f)

        val records = root.getJSONArray("records")
        assertEquals(450, records.length())

        val algorithm = FutanAlgorithm()
        var maxDiff = 0f
        var pdfCompared = 0
        var pdfExact = 0

        for (i in 0 until records.length()) {
            val rec = records.getJSONObject(i)
            val order = rec.getInt("order")
            val adc = parseAdc(rec.get("adc"))
            val temp = rec.getDouble("temp").toFloat()
            val expectedOracle = rec.getDouble("oracle").toFloat()
            val expectedFlagA = rec.getInt("flagA")
            val expectedFlagB = rec.getInt("flagB")

            val got = algorithm.sequence(adc, temp, k, b, order + 1, p)
            val diff = abs(got - expectedOracle)
            maxDiff = maxOf(maxDiff, diff)

            assertEquals(
                "order=$order full-precision mismatch got=$got expected=$expectedOracle",
                expectedOracle,
                got,
                5e-5f,
            )
            assertEquals("order=$order flagA mismatch", expectedFlagA, algorithm.lastAbnormalFlag)
            assertEquals("order=$order flagB mismatch", expectedFlagB, algorithm.lastSensorInvalidFlag)

            if (!rec.isNull("pdf")) {
                pdfCompared++
                val expectedPdf = rec.getDouble("pdf")
                val rounded = FutanAlgorithm.roundDisplayMmol(got)
                if (abs(rounded - expectedPdf) < 1e-6) pdfExact++
                assertEquals(
                    "order=$order 1-decimal PDF mismatch raw=$got rounded=$rounded pdf=$expectedPdf",
                    expectedPdf,
                    rounded,
                    1e-6,
                )
            }
        }

        assertEquals(438, pdfCompared)
        assertEquals(438, pdfExact)
        assertTrue("maxDiff=$maxDiff exceeded 2e-5f", maxDiff < 2e-5f)
    }

    @Test
    fun branchCoverageScenariosMatchNativeV2116OracleAndExerciseEveryStage() {
        val root = resource("v2116-branch-coverage-oracle.json")
        val scenarios = root.getJSONArray("scenarios")
        assertEquals(6, scenarios.length())

        var totalChecked = 0
        var sawFlagA = false
        var sawFlagB = false
        var sawKalmanQ02 = false
        var sawKalmanQ08 = false
        var sawGDisabledAt288 = false
        var sawGKeptPast288AndDisabledAt600 = false
        var sawMhDriftDivisor = false
        var sawMjMu03 = false
        var sawMjMu06 = false
        var sawMjAlarm = false
        var sawBelow55 = false
        var sawAtLeast55 = false

        for (s in 0 until scenarios.length()) {
            val scenario = scenarios.getJSONObject(s)
            val name = scenario.getString("name")
            val k = scenario.getDouble("k").toFloat()
            val b = scenario.getDouble("b").toFloat()
            val p = scenario.getDouble("p").toFloat()
            val steps = scenario.getJSONArray("steps")

            val algorithm = FutanAlgorithm()
            var scenarioMaxDiff = 0f
            var gDisabledOrder = -1

            for (i in 0 until steps.length()) {
                val step = steps.getJSONObject(i)
                val nativeOrder = step.getInt("o")
                val adc = parseAdc(step.get("a"))
                val temp = step.getDouble("t").toFloat()
                val expected = step.getDouble("g").toFloat()
                val expectedFlagA = step.getInt("fa")
                val expectedFlagB = step.getInt("fb")

                val got = algorithm.sequence(adc, temp, k, b, nativeOrder, p)
                val diff = abs(got - expected)
                scenarioMaxDiff = maxOf(scenarioMaxDiff, diff)

                assertEquals(
                    "scenario=$name order=$nativeOrder got=$got expected=$expected",
                    expected,
                    got,
                    2e-5f,
                )
                assertEquals("scenario=$name order=$nativeOrder flagA", expectedFlagA, algorithm.lastAbnormalFlag)
                assertEquals("scenario=$name order=$nativeOrder flagB", expectedFlagB, algorithm.lastSensorInvalidFlag)

                val snap = algorithm.snapshot()
                if (algorithm.lastAbnormalFlag == 1) sawFlagA = true
                if (algorithm.lastSensorInvalidFlag == 1) sawFlagB = true
                if (nativeOrder <= 588 && abs(snap.kalmanQ - 0.2f) < 1e-6f) sawKalmanQ02 = true
                if (nativeOrder > 588 && abs(snap.kalmanQ - 0.8f) < 1e-6f) sawKalmanQ08 = true
                if (!snap.gEnabled && gDisabledOrder < 0) gDisabledOrder = nativeOrder
                if (snap.mhVar2 < 0.95f) sawMhDriftDivisor = true
                if (abs(snap.mjMu - 0.3f) < 1e-6f) sawMjMu03 = true
                if (abs(snap.mjMu - 0.6f) < 1e-6f) sawMjMu06 = true
                if (snap.mjAlarmFlag == 1) sawMjAlarm = true
                if (got < 5.5f) sawBelow55 = true else sawAtLeast55 = true
                totalChecked++
            }

            if (name == "moduleG_low_glucose_and_288_keep") {
                assertEquals("moduleG must stay enabled past 288 and disable at 600", 600, gDisabledOrder)
                sawGKeptPast288AndDisabledAt600 = true
            }
            if (name == "moduleG_288_disable_and_moduleJ_dynamic_mu") {
                assertEquals("moduleG must disable early at 288 when gV12 > 9", 288, gDisabledOrder)
                sawGDisabledAt288 = true
            }
            assertTrue("scenario=$name maxDiff=$scenarioMaxDiff", scenarioMaxDiff < 2e-5f)
        }

        assertTrue("expected >3500 branch-coverage steps, got $totalChecked", totalChecked >= 3500)
        assertTrue("moduleA abnormalFlag==1 branch not covered", sawFlagA)
        assertTrue("moduleB sensorInvalidFlag==1 branch not covered", sawFlagB)
        assertTrue("moduleE Q=0.2 branch not covered", sawKalmanQ02)
        assertTrue("moduleE Q=0.8 branch not covered", sawKalmanQ08)
        assertTrue("moduleG order==288 early-disable branch not covered", sawGDisabledAt288)
        assertTrue("moduleG order==600 keep+disable branch not covered", sawGKeptPast288AndDisabledAt600)
        assertTrue("moduleH multi-day drift divisor branch not covered", sawMhDriftDivisor)
        assertTrue("moduleJ mu=0.3 branch not covered", sawMjMu03)
        assertTrue("moduleJ dynamic mu=0.6 branch not covered", sawMjMu06)
        assertTrue("moduleJ Prediction_hasAlarm branch not covered", sawMjAlarm)
        assertTrue("postprocess <5.5 (*1.08) branch not covered", sawBelow55)
        assertTrue("postprocess >=5.5 unscaled branch not covered", sawAtLeast55)
    }

    @Test
    fun highSlopeAndEdgeCasesMatchNativePreprocessOracle() {
        val root = resource("high-slope-oracle.json")
        val hsCases = root.getJSONArray("high_slope_cases")
        assertEquals(19, hsCases.length())
        for (i in 0 until hsCases.length()) {
            val c = hsCases.getJSONObject(i)
            val adcJson = c.getJSONArray("adc")
            val adc = FloatArray(adcJson.length()) { adcJson.getDouble(it).toFloat() }
            val got = FutanAlgorithm.preprocessAdc(adc)
            val expectedV2110 = c.getDouble("expected_v2110").toFloat()
            val expectedV2116 = c.getDouble("expected_v2116").toFloat()
            assertEquals("id=${c.getString("id")} v2110", expectedV2110, got, 1e-5f)
            assertEquals("id=${c.getString("id")} v2116", expectedV2116, got, 1e-5f)
        }
        val edgeCases = root.getJSONArray("edge_cases")
        assertTrue(edgeCases.length() >= 5)
        for (i in 0 until edgeCases.length()) {
            val c = edgeCases.getJSONObject(i)
            val adcJson = c.getJSONArray("adc")
            val adc = FloatArray(adcJson.length()) { adcJson.getDouble(it).toFloat() }
            val got = FutanAlgorithm.preprocessAdc(adc)
            val expected = c.getDouble("expected_v2116").toFloat()
            assertEquals("edge=${c.getString("id")}", expected, got, 1e-5f)
        }
    }

    @Test
    fun resetAllRestoresInitialStateAndFreshGrid() {
        val algorithm = FutanAlgorithm()
        val initial = algorithm.snapshot()
        val adc = FloatArray(10) { 6.5f }
        for (o in 1..20) {
            algorithm.sequence(adc, 34.0f, 0.681f, 0.468f, o, FutanAlgorithm.VENDOR_P)
        }
        assertFalse(algorithm.snapshot().state.contentEquals(initial.state))
        algorithm.resetAll()
        assertTrue(algorithm.snapshot().state.contentEquals(initial.state))
        assertEquals(0f, algorithm.snapshot().kalmanX, 0f)
        assertEquals(1.0f, algorithm.snapshot().mhVar2, 0f)
        assertEquals(1, algorithm.snapshot().mjStartup)
    }

    @Test
    fun permanentGapRecoveryReanchorsPredictorRetiresModuleGAndHandlesInitialFlashRollover() {
        // Case 1: Initial flash rollover (orders 0..19 lost; first seen is nativeOrder 21)
        val afterRollover = FutanAlgorithm()
        afterRollover.onPermanentGap(19)
        val first = afterRollover.sequence(FloatArray(10) { 6.5f }, 32.3f, 0.681f, 0.468f, 21, FutanAlgorithm.VENDOR_P)
        assertTrue(
            "first post-rollover reading ($first) must stay finite and plausible, not collapse to 0",
            first.isFinite() && first in 6.0f..12.0f,
        )

        // Case 2: Mid-session permanent gap crossing order 600 with large glucose jump
        val midGap = FutanAlgorithm()
        for (o in 1..40) {
            midGap.sequence(FloatArray(10) { 3.5f }, 32.3f, 0.681f, 0.468f, o, FutanAlgorithm.VENDOR_P)
        }
        assertTrue(midGap.snapshot().gEnabled)
        midGap.onPermanentGap(869)
        assertFalse("moduleG must be disabled when permanent gap crosses 600", midGap.snapshot().gEnabled)
        assertEquals(1, midGap.snapshot().mjStartup)
        val resumed = midGap.sequence(FloatArray(10) { 10.0f }, 32.3f, 0.681f, 0.468f, 871, FutanAlgorithm.VENDOR_P)
        assertTrue("post-gap reading must not spike from stale AR state, got $resumed", resumed in 7.0f..16.0f)
    }

    @Test
    fun trendCodesFollowVendorThresholds() {
        assertEquals(-1, FutanAlgorithm.trend(emptyList()))
        assertEquals(0, FutanAlgorithm.trend(listOf(5f, 5f)))
        assertEquals(1, FutanAlgorithm.trend(listOf(5f, 5f, 5.2f)))
        assertEquals(2, FutanAlgorithm.trend(listOf(5f, 5f, 5.6f)))
        assertEquals(3, FutanAlgorithm.trend(listOf(5f, 5f, 6.2f)))
        assertEquals(4, FutanAlgorithm.trend(listOf(5f, 5f, 4.4f)))
        assertEquals(5, FutanAlgorithm.trend(listOf(5f, 5f, 3.9f)))
    }
}
