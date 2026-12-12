package tk.glucodata.drivers.sibionics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Quantitative check of the delta-carry Auto processing against the two
 * hardware captures (2026-12-12), evaluating each method's prediction at a
 * firmware display tick *before* that tick's anchor refreshes the
 * correction. Units are mmol/L x10 throughout.
 *
 * Capture 1 (idx 60-68): display 115@60, 116@65; current 120@60, 123@65.
 * Capture 2 (idx 467-476): display 80@470, 83@475 (previous display 54@465
 * per held algorithm field); current 104@470, 102@475.
 *
 * Only two next-tick evaluations exist (65 and 475) — enough to show the
 * raw intermediate is biased and delta-carry removes most of that bias,
 * not enough to distinguish additive vs proportional correction or to fit
 * a lag. Additive delta is kept because it is the established GS1-classic
 * live mechanism ([SibionicsAlgorithmContext] liveValue), not because it
 * won this comparison.
 */
class SibionicsGs1ProDeltaEvaluationTest {
    private data class Tick(val index: Int, val display: Int, val current: Int)

    private fun errors(ticks: List<Tick>): Triple<Double, Double, Double> {
        // Returns (rawAbsErr, deltaAbsErr, proportionalAbsErr) mean absolute
        // errors over next-tick predictions, in mmol/L x10 units -> mmol/L.
        var raw = 0.0
        var delta = 0.0
        var proportional = 0.0
        for (i in 1 until ticks.size) {
            val prev = ticks[i - 1]
            val tick = ticks[i]
            raw += kotlin.math.abs(tick.current - tick.display)
            delta += kotlin.math.abs(tick.current + (prev.display - prev.current) - tick.display)
            proportional += kotlin.math.abs(
                tick.current.toDouble() * prev.display / prev.current - tick.display,
            )
        }
        val n = (ticks.size - 1).toDouble()
        return Triple(raw / n / 10.0, delta / n / 10.0, proportional / n / 10.0)
    }

    @Test
    fun deltaCarryRemovesMostRawBiasAtNextTick() {
        val cap1 = listOf(Tick(60, 115, 120), Tick(65, 116, 123))
        val cap2 = listOf(Tick(470, 80, 104), Tick(475, 83, 102))
        val (raw1, delta1, prop1) = errors(cap1)
        val (raw2, delta2, prop2) = errors(cap2)
        println("EVAL cap1(65): raw=$raw1 delta=$delta1 proportional=$prop1 mmol/L")
        println("EVAL cap2(475): raw=$raw2 delta=$delta2 proportional=$prop2 mmol/L")

        // Exact capture arithmetic (mmol/L x10 -> mmol/L):
        // cap1@65: raw 123-116=+0.7; delta (123-5)-116=+0.2; prop 123*115/120-116=+0.19
        // cap2@475: raw 102-83=+1.9; delta (102-24)-83=-0.5; prop 102*80/104-83=-0.45
        assertEquals(0.7, raw1, 0.001)
        assertEquals(0.2, delta1, 0.001)
        assertEquals(1.9, raw2, 0.001)
        assertEquals(0.5, delta2, 0.001)

        // Delta-carry (and proportional, indistinguishable at n=2) removes
        // most of the raw intermediate's bias at the next firmware tick.
        assertTrue(delta1 < raw1)
        assertTrue(delta2 < raw2)
        assertTrue(kotlin.math.abs(prop1 - delta1) < 0.05)
        assertTrue(kotlin.math.abs(prop2 - delta2) < 0.1)
    }

    @Test
    fun policyReproducesDeltaCarryPredictionsOnCaptures() {
        // End-to-end through the storage policy: at anchor ticks Auto equals
        // firmware display; between anchors it equals current+delta.
        fun rec(index: Int, currentPlain: Int, displayPlain: Int) =
            SibionicsV3Protocol.Message.GsRecord(
                index = index, reindex = 0, temp = 350, dump = 10073,
                current = currentPlain xor 0x2CFC, displayGlucose = displayPlain,
                algorithmGlucose = 0x2CFC, trend = 2, presentCstate = 0,
                algorithmCstate = 0, tstate = 0, dstate = 1, algorithmReserved = 1,
                ceVoltage = 10990, reVoltage = 11106,
            )
        val policy = SibionicsGs1ProStoragePolicy()
        val decisions = policy.evaluate(
            listOf(
                rec(60, 120, 115), rec(61, 120, 0xFF01), rec(62, 119, 0xFF01),
                rec(63, 119, 0xFF01), rec(64, 121, 0xFF01), rec(65, 123, 116),
            ),
        ).decisions
        val byIndex = decisions.associateBy { it.index }
        assertEquals(115 / 10f * 18f, byIndex.getValue(60).autoMgdl!!, 0.001f)
        // 61..64: current + delta(-5) -> 115, 114, 114, 116 (mmol x10 -> mg/dL)
        assertEquals(115 / 10f * 18f, byIndex.getValue(61).autoMgdl!!, 0.001f)
        assertEquals(114 / 10f * 18f, byIndex.getValue(62).autoMgdl!!, 0.001f)
        assertEquals(116 / 10f * 18f, byIndex.getValue(64).autoMgdl!!, 0.001f)
        assertEquals(116 / 10f * 18f, byIndex.getValue(65).autoMgdl!!, 0.001f)
    }
}
