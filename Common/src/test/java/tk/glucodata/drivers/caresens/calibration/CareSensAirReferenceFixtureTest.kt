package tk.glucodata.drivers.caresens.calibration

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Compares the open engine with outputs of the vendor library recorded by
 * tools/caresens-oracle/make_fixtures.py. Values are stored as float, so the
 * tolerance is the float resolution, not the engine's (about 1e-12 mg/dL).
 */
class CareSensAirReferenceFixtureTest {
    private class Expected(
        val count: Int, val sequenceFinal: Int, val errorCode: Int, val dataType: Int,
        val glucose: Float, val trend: Float, val oldestHistory: Float, val factoryGlucose: Float,
    )

    private class Fixture(val name: String, val spec: CareSensAirScenarios.Spec, val inputDigest: ByteArray, val expected: List<Expected>)

    private fun names(set: String): List<String> =
        javaClass.getResourceAsStream("/caresens/index.txt")!!.bufferedReader().readLines()
            .map { it.split(' ') }.filter { it[0] == set }.map { it[1] }

    private fun load(name: String): Fixture {
        val bytes = GZIPInputStream(javaClass.getResourceAsStream("/caresens/$name.bin.gz")!!).readBytes()
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(5).also { b.get(it) }
        assertEquals("CSAF1", String(magic))
        val header = ByteArray(b.short.toInt() and 0xffff).also { b.get(it) }
        b.position(b.position() + 32) // reference library digest
        val inputs = ByteArray(32).also { b.get(it) }
        val n = b.int
        val expected = List(n) {
            Expected(
                b.get().toInt() and 0xff, b.short.toInt() and 0xffff, b.short.toInt() and 0xffff, b.get().toInt() and 0xff,
                b.float, b.float, b.float, b.float,
            )
        }
        return Fixture(name, CareSensAirScenarios.Spec(parseFlatJson(String(header))), inputs, expected)
    }

    private fun digest(records: List<CareSensAirCalibration.Record>): ByteArray {
        val packed = ByteBuffer.allocate(records.size * 74).order(ByteOrder.LITTLE_ENDIAN)
        for (r in records) {
            packed.putShort(r.sequence.toShort()); packed.putInt(r.timeSeconds.toInt())
            r.adc.forEach { packed.putShort(it.toShort()) }
            packed.putDouble(r.temperatureC)
        }
        return MessageDigest.getInstance("SHA-256").digest(packed.array())
    }

    private fun close(what: String, expected: Float, actual: Double) {
        if (expected.isNaN() && actual.isNaN()) return
        if (Math.abs(expected - actual) > 1e-4 * Math.max(1.0, Math.abs(actual))) fail("$what: reference $expected, engine $actual")
    }

    /** Error checks the engine reproduces; the others are listed in the documentation. */
    private val modelledErrors =
        CareSensAirCalibration.ERROR_NOISE or CareSensAirCalibration.ERROR_LOW or
            CareSensAirCalibration.ERROR_SENSITIVITY or CareSensAirCalibration.ERROR_TIMING or
            CareSensAirCalibration.ERROR_PARAMETERS

    private fun check(fixture: Fixture): Map<Int, Int> {
        val records = CareSensAirScenarios.generate(fixture.spec)
        assertArrayEquals("${fixture.name}: generated inputs differ from the fixture's", fixture.inputDigest, digest(records))
        val engine = CareSensAirCalibration(fixture.spec.parameters)
        val unmodelled = HashMap<Int, Int>()
        records.forEachIndexed { i, record ->
            val want = fixture.expected[i]
            val got = engine.process(record)
            val at = "${fixture.name} record ${i + 1} (seq ${record.sequence})"
            assertEquals("$at sequence", want.sequenceFinal, got.sequenceFinal)
            if (want.count > 1) assertEquals("$at raw timing sequence", record.sequence, engine.state.timingSequence)
            assertEquals("$at modelled error bits", want.errorCode and modelledErrors, got.errorCode)
            (want.errorCode and modelledErrors.inv()).takeIf { it != 0 }?.let { unmodelled.merge(it, 1, Int::plus) }
            assertEquals("$at data type", want.dataType, got.dataType)
            if (want.dataType == 2 || want.errorCode and CareSensAirCalibration.ERROR_PARAMETERS != 0) return@forEachIndexed
            assertTrue("$at should be exact", got.exact)
            close("$at factory glucose", want.factoryGlucose, got.intermediates.factoryGlucose)
            close("$at glucose", want.glucose, got.glucose)
            close("$at trend", want.trend, got.trend)
            close("$at oldest history value", want.oldestHistory, got.history[0])
        }
        return unmodelled
    }

    private fun checkSet(set: String) {
        val names = names(set)
        assertTrue(names.isNotEmpty())
        val report = StringBuilder()
        for (name in names) {
            val unmodelled = check(load(name))
            if (unmodelled.isNotEmpty()) report.append("$name: reference-only error bits / records not claimed exact (-1) $unmodelled\n")
        }
        if (report.isNotEmpty()) println(report)
    }

    @Test
    fun developmentScenariosMatchTheReference() = checkSet("development")

    @Test
    fun holdoutScenariosMatchTheReference() = checkSet("holdout")

    @Test
    fun restoringStateAnywhereContinuesIdentically() = checkRestart(load("life-wide")) { i -> i % 97 == 0 }

    @Test
    fun restoringStateDuringRevisionAndAfterError16ContinuesIdentically() {
        checkRestart(load("temperature-steps"), verifyBeforeRestart = { state ->
            assertTrue("the preceding record has active current revision", state.revisedCurrent.normal.isFinite())
        }) { i -> i == 1247 }
        val fixture = load("holdout-err16-decay")
        val firstLatch = fixture.expected.indexOfFirst { it.errorCode and CareSensAirCalibration.ERROR_SENSITIVITY != 0 }
        assertTrue(firstLatch >= 0)
        checkRestart(fixture, verifyBeforeRestart = { state -> assertTrue(state.error16.latched) }) { i -> i == firstLatch + 1 }
    }

    @Test
    fun restoresRelativeLossHistoryAndContinuesTheLatch() {
        val fixture = load("late-start-relative-loss")
        checkRestart(fixture, verifyBeforeRestart = { state ->
            assertEquals(state.previousSequence >= 1524, state.lowError)
        }) { i -> i == 24 || i == 25 || i == 27 }
    }

    @Test
    fun clockFillInputsAndSequenceOffsetSurviveRestart() {
        checkRestart(load("clock-fill-boundaries"), verifyBeforeRestart = { state ->
            assertTrue(!state.unresolvedFill)
            assertTrue(state.previousFillTemperature.isFinite())
            val offset = when (state.timingSequence) {
                40 -> 0
                81 -> 4
                else -> 1
            }
            assertEquals(offset, state.fillSequenceOffset)
        }) { i -> i in 40..41 || i in 80..81 }
        checkRestart(load("holdout-clock-fill-day-seven")) { i -> i in 95..96 || i in 130..131 }
    }

    private fun checkRestart(
        fixture: Fixture,
        verifyBeforeRestart: (CareSensAirCalibrationState) -> Unit = {},
        restartAt: (Int) -> Boolean,
    ) {
        val records = CareSensAirScenarios.generate(fixture.spec)
        val straight = CareSensAirCalibration(fixture.spec.parameters)
        var resumed = CareSensAirCalibration(fixture.spec.parameters)
        records.forEachIndexed { i, record ->
            if (restartAt(i)) {
                verifyBeforeRestart(resumed.state)
                resumed = CareSensAirCalibration(
                    fixture.spec.parameters,
                    CareSensAirCalibrationState.fromBytes(resumed.state.toBytes())!!,
                )
            }
            val a = straight.process(record)
            val b = resumed.process(record)
            assertEquals("sequence at ${i + 1}", a.sequenceFinal, b.sequenceFinal)
            assertEquals("exactness at ${i + 1}", a.exact, b.exact)
            assertEquals("glucose at ${i + 1}", a.glucose, b.glucose, 0.0)
            assertEquals("trend at ${i + 1}", a.trend, b.trend, 0.0)
            assertEquals("dataType at ${i + 1}", a.dataType, b.dataType)
            assertEquals("error code at ${i + 1}", a.errorCode, b.errorCode)
            assertEquals("relative loss condition at ${i + 1}", straight.state.relativeCurrentLoss.triggered,
                resumed.state.relativeCurrentLoss.triggered)
            assertEquals("revised current at ${i + 1}", straight.state.revisedCurrent.revisedValue, resumed.state.revisedCurrent.revisedValue, 0.0)
            assertArrayEquals("history at ${i + 1}", a.history, b.history, 0.0)
        }
        assertArrayEquals(straight.state.toBytes(), resumed.state.toBytes())
    }

    @Test
    fun continuesFromTheVendorLibrarysState() = checkTakeover("vendor-states.bin.gz")

    @Test
    fun continuesFromVendorStateDuringDropoutsAndPreservesTheSpikeCutoffTie() =
        checkTakeover("vendor-dropout-takeover.bin.gz", checkFactoryAt = 1425)

    @Test
    fun continuesFromVendorStateBeforeRelativeLossAndDuringTheLatch() =
        checkTakeover("vendor-relative-loss.bin.gz")

    @Test
    fun importedPostFillStateCanProcessAnotherFill() =
        checkTakeover("clock-fill-boundaries-states.bin.gz")

    @Test
    fun continuesFromVendorStateBeforeAndDuringError1TemporaryBreak() =
        checkTakeover("vendor-err1-td.bin.gz")

    @Test
    fun restoresError1StateAcrossNoiseBreakAndTemporaryBreak() {
        checkRestart(load("err1-noise-break"), verifyBeforeRestart = { state ->
            assertTrue("expected active random-noise temporary break at input 479", state.error1.randomNoiseTempBreak)
        }) { i -> i == 479 }
        checkRestart(load("err1-temporary-break"), verifyBeforeRestart = { state ->
            assertTrue("expected latched TD error-1 state at input 1900", state.error1.tdAnyCond || state.error1.tdSumCond >= 2)
        }) { i -> i == 1900 }
    }

    private fun loadCheckpoints(resource: String): Pair<Fixture, Map<Int, ByteArray>> {
        val bytes = GZIPInputStream(javaClass.getResourceAsStream("/caresens/$resource")!!).readBytes()
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("CSAS1", String(ByteArray(5).also { b.get(it) }))
        val fixture = load(String(ByteArray(b.get().toInt()).also { b.get(it) }))
        val checkpoints = List(b.get().toInt()) {
            val after = b.int
            after to ByteArray(CareSensAirVendorState.SIZE).also { b.get(it) }
        }.toMap()
        return fixture to checkpoints
    }

    private fun checkTakeover(resource: String, checkFactoryAt: Int? = null) {
        val (fixture, checkpoints) = loadCheckpoints(resource)
        val records = CareSensAirScenarios.generate(fixture.spec)
        for ((after, block) in checkpoints) {
            val engine = CareSensAirCalibration(fixture.spec.parameters, CareSensAirVendorState.read(block, fixture.spec.parameters))
            for (i in after until records.size) {
                val want = fixture.expected[i]
                val got = engine.process(records[i])
                val at = "${fixture.name} from vendor state after $after, record ${i + 1}"
                assertEquals("$at sequence", want.sequenceFinal, got.sequenceFinal)
                assertEquals("$at data type", want.dataType, got.dataType)
                assertEquals("$at modelled error bits", want.errorCode and modelledErrors, got.errorCode)
                if (want.dataType == 2) continue
                if (i + 1 == checkFactoryAt) {
                    // Check to fixture resolution. The usual glucose tolerance misses the MAD tie.
                    assertEquals("$at factory glucose", want.factoryGlucose, got.intermediates.factoryGlucose.toFloat(), 0.0f)
                }
                close("$at glucose", want.glucose, got.glucose)
                assertTrue("$at should be exact", got.exact)
                close("$at trend", want.trend, got.trend)
                close("$at oldest history value", want.oldestHistory, got.history[0])
            }
        }
    }

    @Test
    fun shadowComparisonAcceptsTheReferenceAndSpotsADifference() {
        val bytes = GZIPInputStream(javaClass.getResourceAsStream("/caresens/vendor-states.bin.gz")!!).readBytes()
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        b.position(5)
        val fixture = load(String(ByteArray(b.get().toInt()).also { b.get(it) }))
        b.get()
        b.int // first block: after the third record
        val state = ByteArray(CareSensAirVendorState.SIZE).also { b.get(it) }
        val after = b.int
        val block = ByteArray(CareSensAirVendorState.SIZE).also { b.get(it) }
        val record = CareSensAirScenarios.generate(fixture.spec)[after]
        val want = fixture.expected[after]
        val device = ByteBuffer.allocate(CareSensAirFactoryParameters.BLOCK_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(5, fixture.spec.slope100).putFloat(434, fixture.spec.vref).putFloat(438, fixture.spec.eapp).array()
        val input = ByteBuffer.allocate(74).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(record.sequence.toShort()); putInt(record.timeSeconds.toInt())
            record.adc.forEach { putShort(it.toShort()) }; putDouble(record.temperatureC)
        }.array()
        fun output(glucose: Double) = ByteBuffer.allocate(155).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(2, want.sequenceFinal.toShort()); putDouble(68, glucose); putDouble(76, want.trend.toDouble())
            putShort(151, want.errorCode.toShort()); put(154, want.dataType.toByte())
        }.array()
        // Float fixture values: the engine's double result is within float rounding of them.
        val exact = CareSensAirCalibration(fixture.spec.parameters, CareSensAirVendorState.read(block, fixture.spec.parameters)).process(record)
        assertTrue(CareSensAirOpenCalibrationShadow.compare(device, block, input, output(exact.glucose), 1).matches)
        assertTrue(!CareSensAirOpenCalibrationShadow.compare(device, block, input, output(exact.glucose + 0.5), 1).matches)
        assertTrue(!CareSensAirOpenCalibrationShadow.compare(device, block, input, output(exact.glucose), 2).compared)
        close("glucose", want.glucose, exact.glucose)
        assertTrue(state.isNotEmpty())
    }

    @Test
    fun versionThreeKeepsExistingStateAndStartsNewDetectorHistoriesEmpty() {
        val state = CareSensAirCalibrationState().apply {
            count = 2000
            delayProfile = 2
            delayGlucose[23] = 94.0
        }
        // Version 3 ends after the three profile statistics. Version 4 appends both detectors.
        val bytes = state.toBytes().copyOf(2096)
        ByteBuffer.wrap(bytes).putInt(3)
        val restored = CareSensAirCalibrationState.fromBytes(bytes)!!
        assertEquals(2000, restored.count)
        assertEquals(2, restored.delayProfile)
        assertEquals(94.0, restored.delayGlucose[23], 0.0)
        assertEquals(0.0, restored.revisedCurrent.revisedValue, 0.0)
        assertTrue(restored.revisedCurrent.normal.isNaN())
        assertTrue(!restored.error16.latched)
    }

    @Test
    fun versionFourPreservesTheError4Latch() {
        val fixture = load("late-start-relative-loss")
        val records = CareSensAirScenarios.generate(fixture.spec)
        val engine = CareSensAirCalibration(fixture.spec.parameters)
        records.take(27).forEach { engine.process(it) }
        // Version 4 ends before the relative loss windows, fill bookkeeping, and error-1 state.
        val current = engine.state.toBytes()
        val bytes = current.copyOf(
            current.size - (5 + 5 + 24 + 4) * Double.SIZE_BYTES - Int.SIZE_BYTES - 1 - CareSensAirError1.SERIALIZED_BYTES,
        )
        ByteBuffer.wrap(bytes).putInt(4)
        val restored = CareSensAirCalibrationState.fromBytes(bytes)!!
        val resumed = CareSensAirCalibration(fixture.spec.parameters, restored)
        assertTrue(restored.lowError)
        assertEquals(CareSensAirCalibration.ERROR_LOW, resumed.process(records[27]).errorCode)
        assertTrue(!restored.relativeCurrentLoss.triggered)
    }

    @Test
    fun versionSixWithoutPriorAdcCannotResolveAnImmediateFill() {
        val fixture = load("clock-fill-boundaries")
        val parameters = fixture.spec.parameters
        val records = CareSensAirScenarios.generate(fixture.spec)
        val engine = CareSensAirCalibration(parameters)
        records.take(40).forEach { engine.process(it) }
        val state = engine.state.toBytes()
        val bytes = state.copyOf(state.size - 4 * Double.SIZE_BYTES - CareSensAirError1.SERIALIZED_BYTES)
        ByteBuffer.wrap(bytes).putInt(6)
        val restored = CareSensAirCalibration(parameters, CareSensAirCalibrationState.fromBytes(bytes)!!)
        assertTrue(!restored.process(records[40]).exact)
        assertTrue(!restored.process(records[41]).exact)
    }

    @Test
    fun damagedOrForeignStateIsRefused() {
        val bytes = CareSensAirCalibrationState().toBytes()
        assertEquals(null, CareSensAirCalibrationState.fromBytes(bytes.copyOf(bytes.size - 1)))
        assertEquals(null, CareSensAirCalibrationState.fromBytes(bytes + 0))
        bytes[3] = 99
        assertEquals(null, CareSensAirCalibrationState.fromBytes(bytes))
    }

    companion object {
        /** Enough JSON for the flat spec objects the generator writes. */
        fun parseFlatJson(text: String): Map<String, Any> {
            val out = LinkedHashMap<String, Any>()
            val body = text.trim().removePrefix("{").removeSuffix("}")
            val token = Regex("\"([^\"]+)\"\\s*:\\s*(\"[^\"]*\"|[-0-9.eE+]+)")
            for (m in token.findAll(body)) {
                val raw = m.groupValues[2]
                out[m.groupValues[1]] = when {
                    raw.startsWith("\"") -> raw.trim('"')
                    raw.contains('.') || raw.contains('e') || raw.contains('E') -> raw.toDouble()
                    else -> raw.toLong()
                }
            }
            return out
        }
    }
}
