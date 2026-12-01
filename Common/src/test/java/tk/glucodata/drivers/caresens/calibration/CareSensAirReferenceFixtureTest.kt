package tk.glucodata.drivers.caresens.calibration

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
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
        if (expected.toDouble() == actual) return
        if (expected.isNaN() && actual.isNaN()) return
        if (!expected.isFinite() || !actual.isFinite() ||
            Math.abs(expected - actual) > 1e-4 * Math.max(1.0, Math.abs(actual))
        ) {
            fail("$what: reference $expected, engine $actual")
        }
    }

    @Test
    fun fixtureComparisonRequiresMatchingNonFiniteValues() {
        val values = listOf(123.0f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)
        for (expected in values) {
            for (actual in values) {
                val label = "reference $expected, engine $actual"
                if (expected.compareTo(actual) == 0) {
                    close(label, expected, actual.toDouble())
                } else {
                    assertThrows(label, AssertionError::class.java) {
                        close(label, expected, actual.toDouble())
                    }
                }
            }
        }
        close("within fixture tolerance", 123.0f, 123.001)
        assertThrows(AssertionError::class.java) {
            close("outside fixture tolerance", 123.0f, 123.1)
        }
    }

    /** Error checks the engine reproduces; the others are listed in the documentation. */
    private val modelledErrors =
        CareSensAirCalibration.ERROR_NOISE or CareSensAirCalibration.ERROR_HIGH or
            CareSensAirCalibration.ERROR_LOW or CareSensAirCalibration.ERROR_SENSITIVITY or
            CareSensAirCalibration.ERROR_TIMING or CareSensAirCalibration.ERROR_PARAMETERS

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
    fun lossTrendsGateError16BeforeThePermanentLatch() {
        val resource = "/caresens/vendor-err16-loss-trends.bin.gz"
        val bytes = GZIPInputStream(javaClass.getResourceAsStream(resource)!!).use { it.readBytes() }
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun readLabel() = ByteArray(data.get().toInt() and 0xff).also { data.get(it) }.decodeToString()
        repeat(data.int) {
            val inputLabel = readLabel()
            val parameters = CareSensAirFactoryParameters(data.float, data.float, data.float)
            val variants = data.get().toInt() and 0xff
            val vendor = ByteArray(CareSensAirVendorState.SIZE).also { data.get(it) }
            val record = CareSensAirCalibration.Record(
                data.short.toInt() and 0xffff,
                data.int.toLong() and 0xffffffffL,
                IntArray(30) { data.short.toInt() and 0xffff },
                data.double,
            )
            repeat(variants) {
                val label = "$inputLabel ${readLabel()}"
                val conditions = data.get().toInt()
                val latched = data.get().toInt() == 1
                val checkpoint = vendor.copyOf()
                repeat(data.short.toInt() and 0xffff) { checkpoint[data.int] = data.get() }
                val imported = CareSensAirVendorState.read(checkpoint, parameters)
                val restored = CareSensAirCalibrationState.fromBytes(imported.toBytes())!!
                for (state in listOf(imported, restored)) {
                    val result = CareSensAirCalibration(parameters, state).process(record)
                    assertTrue(label, result.exact)
                    assertEquals("$label conditions", conditions, state.error16.conditions)
                    assertEquals("$label latch", latched, state.error16.latched)
                    assertEquals("$label emitted bit 16", latched, result.errorCode and CareSensAirCalibration.ERROR_SENSITIVITY != 0)
                }
            }
        }
        assertEquals(0, data.remaining())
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
            assertEquals("relative loss conditions at ${i + 1}", straight.state.relativeCurrentLoss.conditions,
                resumed.state.relativeCurrentLoss.conditions)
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
    fun sustainedLossConditionsAndRecoveryLatchSurviveRestartAndTakeover() {
        val fixture = load("err4-sustained-loss-clock-fill")
        checkRestart(fixture) { i -> i in 34..35 || i in 40..42 || i in 49..50 || i in 1305..1306 }
        checkTakeover("vendor-err4-sustained-loss.bin.gz")
        val engine = CareSensAirCalibration(fixture.spec.parameters)
        CareSensAirScenarios.generate(fixture.spec).take(50).forEachIndexed { i, record ->
            val result = engine.process(record)
            when (i + 1) {
                35 -> assertEquals(8 or 16, engine.state.relativeCurrentLoss.conditions)
                41 -> assertEquals(4 or 8 or 16, engine.state.relativeCurrentLoss.conditions)
                in 42..49 -> {
                    assertEquals(0, engine.state.relativeCurrentLoss.conditions)
                    assertEquals(CareSensAirCalibration.ERROR_LOW, result.errorCode)
                    assertTrue(result.glucose in 241.0..361.0)
                }
                50 -> assertEquals(0, result.errorCode)
            }
        }
    }

    @Test
    fun importedPostFillStateCanProcessAnotherFill() =
        checkTakeover("clock-fill-boundaries-states.bin.gz")

    @Test
    fun continuesFromVendorStateBeforeAndDuringError1TemporaryBreak() =
        checkTakeover("vendor-err1-td.bin.gz")

    @Test
    fun continuesFromVendorStateBeforeAndDuringError2AndDelayFlag() =
        checkTakeover("vendor-err2.bin.gz")

    @Test
    fun rapidRiseDelayBranchesMatchAfterVendorTakeoverAndRestart() {
        checkTakeover("vendor-err2-delay-onset.bin.gz")
        checkTakeover("vendor-err2-delay-release.bin.gz")
        checkRestart(load("err2-delay-either-rate")) { i -> i in 574..576 }
        checkRestart(load("err2-delay-oldest-glucose")) { i -> i in 909..912 }
        for ((name, activeAt, releasedAt) in listOf(
            Triple("err2-delay-either-rate", 575, -1),
            Triple("err2-delay-oldest-glucose", 910, 911),
        )) {
            val fixture = load(name)
            val engine = CareSensAirCalibration(fixture.spec.parameters)
            CareSensAirScenarios.generate(fixture.spec).forEachIndexed { i, record ->
                engine.process(record)
                if (i + 1 == activeAt) assertTrue("$name active at $activeAt", engine.state.error2.delayFlag)
                if (i + 1 == releasedAt) assertTrue("$name released at $releasedAt", !engine.state.error2.delayFlag)
            }
        }
    }

    @Test
    fun restoresError2StateAcrossOnsetDelayFlagAndRecovery() {
        checkRestart(load("err2-high3-plateau"), verifyBeforeRestart = { state ->
            assertEquals(state.previousSequence >= 512, state.error2.latched)
        }) { i -> i == 511 || i == 512 || i == 705 }
        checkRestart(load("err2-sat-plateau"), verifyBeforeRestart = { state ->
            assertEquals(state.previousSequence >= 506, state.error2.latched)
        }) { i -> i == 505 || i == 506 || i == 710 }
        checkRestart(load("holdout-err2-slope-delay"), verifyBeforeRestart = { state ->
            if (state.count == 605) assertTrue("expected active err2_delay_flag at input 605", state.error2.delayFlag)
        }) { i -> i == 605 || i == 615 || i == 805 }
    }

    @Test
    fun restoresError1StateAcrossNoiseBreakAndTemporaryBreak() {
        checkRestart(load("err1-noise-break"), verifyBeforeRestart = { state ->
            assertTrue("expected active random-noise temporary break at input 479", state.error1.randomNoiseTempBreak)
        }) { i -> i == 479 }
        checkRestart(load("err1-temporary-break"), verifyBeforeRestart = { state ->
            assertTrue("expected latched TD error-1 state at input 1900", state.error1.tdAnyCond || state.error1.tdSumCond >= 2)
        }) { i -> i == 1900 }
    }

    @Test
    fun equalMinuteTimestampsPreserveExistingTdLatchAndPreventNewEpisodes() {
        checkTdAtEqualTimes("err1-td-equal-minute-times", 2598, expectedTd = true) { i ->
            i in 1256..1257 || i in 2597..2598
        }
        checkTdAtEqualTimes("err1-td-equal-minute-times-unlatched", 1207, expectedTd = false) { i ->
            i in 1206..1207 || i in 1448..1449
        }
    }

    private fun checkTdAtEqualTimes(name: String, input: Int, expectedTd: Boolean, restartAt: (Int) -> Boolean) {
        val fixture = load(name)
        checkRestart(fixture, restartAt = restartAt)
        val engine = CareSensAirCalibration(fixture.spec.parameters)
        val records = CareSensAirScenarios.generate(fixture.spec)
        records.take(input - 1).forEach { engine.process(it) }
        val result = engine.process(records[input - 1])
        val times = engine.state.error1.time1Min
        assertTrue((1 until times.size).any { times[it - 1] == times[it] })
        assertEquals(expectedTd, engine.state.error1.resultTd)
        assertEquals(fixture.expected[input - 1].errorCode, result.errorCode)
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
    fun ordinaryNoiseDoesNotRelatchFromSamplesOutsideTheSequenceWindow() {
        val fixture = load("err1-noise-window-after-gaps")
        checkRestart(fixture) { i -> i in 698..700 || i == 724 }
        checkTakeover("vendor-err1-noise-window.bin.gz")
        val engine = CareSensAirCalibration(fixture.spec.parameters)
        CareSensAirScenarios.generate(fixture.spec).take(724).forEachIndexed { index, record ->
            val result = engine.process(record)
            if (index in 699..723) assertEquals("input ${index + 1}", 0, result.errorCode)
            if (index in 710..723) assertTrue(result.glucose > 35.0 && result.glucose < 505.0)
        }
    }

    @Test
    fun shadowComparisonChecksNewestOutputAfterFilling() {
        val (fixture, checkpoints) = loadCheckpoints("clock-fill-boundaries-states.bin.gz")
        val after = 80
        val block = checkpoints.getValue(after)
        val record = CareSensAirScenarios.generate(fixture.spec)[after]
        val want = fixture.expected[after]
        val (device, input) = packShadowInput(fixture, record)
        val count = 4
        val last = (count - 1) * 155
        val outputs = javaClass.getResourceAsStream("/caresens/vendor-shadow-fill-outputs.bin")!!.use { it.readBytes() }
        val packed = ByteBuffer.wrap(outputs).order(ByteOrder.LITTLE_ENDIAN)
        val glucose = packed.getDouble(last + 68)
        val history = packed.getDouble(last + 103)
        fun compare(n: Int = count) =
            CareSensAirOpenCalibrationShadow.compare(device, block, input, packed.array(), n)
        val matched = compare()
        assertTrue(matched.detail, matched.compared && matched.matches)
        assertTrue(!compare(1).matches)
        assertTrue(!compare(0).compared)
        packed.putDouble(last + 68, Double.NaN)
        assertTrue(compare().detail.contains("glucose vendor=NaN"))
        packed.putDouble(last + 68, glucose)
        packed.putShort(last + 151, (want.errorCode or 2).toShort())
        assertTrue(compare().detail.contains("raw error"))
        assertTrue(compare().detail.contains("publication eligibility vendor=false engine=true"))
        packed.putShort(last + 151, want.errorCode.toShort())
        packed.putDouble(last + 103, Double.POSITIVE_INFINITY)
        assertTrue(compare().detail.contains("history[0]"))
        packed.putDouble(last + 103, history)
        assertTrue(compare().matches)
    }

    @Test
    fun shadowComparisonAcceptsHighSignalDelayAndRecoveryLatch() {
        val (fixture, checkpoints) = loadCheckpoints("vendor-err2.bin.gz")
        val records = CareSensAirScenarios.generate(fixture.spec)
        val packed = GZIPInputStream(javaClass.getResourceAsStream("/caresens/vendor-shadow-err2-output.bin.gz")!!)
            .use { it.readBytes() }
        for ((slot, after) in listOf(605, 810).withIndex()) {
            val (device, input) = packShadowInput(fixture, records[after])
            val outputs = packed.copyOfRange(slot * 155, (slot + 1) * 155)
            val state = checkpoints.getValue(after)
            fun compare() = CareSensAirOpenCalibrationShadow.compare(device, state, input, outputs, 1)
            val comparison = compare()
            assertTrue(comparison.detail, comparison.compared && comparison.matches)
            if (slot == 0) {
                assertEquals(4, outputs[154].toInt())
                outputs[154] = 0
                assertTrue(compare().detail.contains("data type"))
            } else {
                assertEquals(2, outputs[151].toInt())
                outputs[151] = 0
                assertTrue(compare().detail.contains("publication eligibility vendor=true engine=false"))
            }
        }
    }

    private fun packShadowInput(fixture: Fixture, record: CareSensAirCalibration.Record): Pair<ByteArray, ByteArray> {
        val device = ByteBuffer.allocate(CareSensAirFactoryParameters.BLOCK_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(5, fixture.spec.slope100).putFloat(434, fixture.spec.vref).putFloat(438, fixture.spec.eapp).array()
        val input = ByteBuffer.allocate(74).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(record.sequence.toShort()); putInt(record.timeSeconds.toInt())
            record.adc.forEach { putShort(it.toShort()) }; putDouble(record.temperatureC)
        }.array()
        return device to input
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
        // Version 4 ends before the relative loss windows, fill bookkeeping, error-1, and error-2 state.
        val current = engine.state.toBytes()
        val bytes = current.copyOf(
            current.size - (5 + 5 + 24 + 4) * Double.SIZE_BYTES - Int.SIZE_BYTES - 1 -
                CareSensAirError1.SERIALIZED_BYTES - CareSensAirRelativeCurrentLoss.EXTENDED_BYTES -
                CareSensAirError2.SERIALIZED_BYTES - CareSensAirError16.MODE_SERIALIZED_BYTES,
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
        val bytes = state.copyOf(
            state.size - 4 * Double.SIZE_BYTES - CareSensAirError1.SERIALIZED_BYTES -
                CareSensAirRelativeCurrentLoss.EXTENDED_BYTES - CareSensAirError2.SERIALIZED_BYTES -
                CareSensAirError16.MODE_SERIALIZED_BYTES,
        )
        ByteBuffer.wrap(bytes).putInt(6)
        val restored = CareSensAirCalibration(parameters, CareSensAirCalibrationState.fromBytes(bytes)!!)
        assertTrue(!restored.process(records[40]).exact)
        assertTrue(!restored.process(records[41]).exact)
    }

    @Test
    fun versionSevenRetainsFillSupportButLacksError1History() {
        val fixture = load("err1-temporary-break")
        val parameters = fixture.spec.parameters
        val records = CareSensAirScenarios.generate(fixture.spec)
        val engine = CareSensAirCalibration(parameters)
        records.take(1900).forEach { engine.process(it) }
        val bytes = engine.state.toBytes()
        val legacy = bytes.copyOf(bytes.size - CareSensAirError1.SERIALIZED_BYTES -
            CareSensAirRelativeCurrentLoss.EXTENDED_BYTES - CareSensAirError2.SERIALIZED_BYTES -
            CareSensAirError16.MODE_SERIALIZED_BYTES)
        ByteBuffer.wrap(legacy).putInt(7)
        val restored = CareSensAirCalibrationState.fromBytes(legacy)!!
        assertArrayEquals(engine.state.previousFillMeans, restored.previousFillMeans, 0.0)
        assertEquals(engine.state.previousFillTemperature, restored.previousFillTemperature, 0.0)
        assertTrue(engine.state.error1.tdAnyCond || engine.state.error1.tdSumCond >= 2)
        assertTrue(!restored.error1.tdAnyCond)
        assertEquals(0, restored.error1.tdSumCond)
    }

    @Test
    fun versionEightPreservesActiveLatchButLacksTheLongerHistory() {
        val fixture = load("err4-sustained-loss-clock-fill")
        val records = CareSensAirScenarios.generate(fixture.spec)
        val engine = CareSensAirCalibration(fixture.spec.parameters)
        records.take(34).forEach { engine.process(it) }
        val checkpoint = engine.state.toBytes()
        val legacy = checkpoint.copyOf(checkpoint.size -
            CareSensAirRelativeCurrentLoss.EXTENDED_BYTES - CareSensAirError2.SERIALIZED_BYTES -
            CareSensAirError16.MODE_SERIALIZED_BYTES)
        ByteBuffer.wrap(legacy).putInt(8)
        val restored = CareSensAirCalibration(fixture.spec.parameters, CareSensAirCalibrationState.fromBytes(legacy)!!)
        assertEquals(0, restored.process(records[34]).errorCode)
        assertEquals(CareSensAirCalibration.ERROR_LOW, engine.process(records[34]).errorCode)

        val latched = engine.state.toBytes()
        val legacyLatched = latched.copyOf(latched.size -
            CareSensAirRelativeCurrentLoss.EXTENDED_BYTES - CareSensAirError2.SERIALIZED_BYTES -
            CareSensAirError16.MODE_SERIALIZED_BYTES)
        ByteBuffer.wrap(legacyLatched).putInt(8)
        assertTrue(CareSensAirCalibrationState.fromBytes(legacyLatched)!!.lowError)
    }

    @Test
    fun versionNineRetainsError1SupportButLacksError2History() {
        val fixture = load("err2-high3-plateau")
        val parameters = fixture.spec.parameters
        val records = CareSensAirScenarios.generate(fixture.spec)
        val engine = CareSensAirCalibration(parameters)
        records.take(520).forEach { engine.process(it) }
        val bytes = engine.state.toBytes()
        val format10 = bytes.copyOf(bytes.size - CareSensAirError16.MODE_SERIALIZED_BYTES)
        ByteBuffer.wrap(format10).putInt(10)
        assertTrue(CareSensAirCalibrationState.fromBytes(format10)!!.error2.latched)
        val legacy = format10.copyOf(format10.size - CareSensAirError2.SERIALIZED_BYTES)
        ByteBuffer.wrap(legacy).putInt(9)
        val restored = CareSensAirCalibrationState.fromBytes(legacy)!!
        assertTrue(engine.state.error2.latched)
        assertTrue(!restored.error2.latched)
        assertTrue(restored.error2.cummax.isNaN())
    }

    @Test
    fun formatNineReadsThePrLayoutAndRejectsTheExperimentalError2Layout() {
        val fixture = load("err4-sustained-loss-clock-fill")
        val records = CareSensAirScenarios.generate(fixture.spec)
        val engine = CareSensAirCalibration(fixture.spec.parameters)
        records.take(40).forEach { engine.process(it) }
        val current = engine.state.toBytes()
        assertEquals(11, ByteBuffer.wrap(current).getInt())
        val modeStart = current.size - CareSensAirError16.MODE_SERIALIZED_BYTES
        val error2Start = modeStart - CareSensAirError2.SERIALIZED_BYTES
        val pr = current.copyOf(error2Start)
        ByteBuffer.wrap(pr).putInt(9)
        val restored = CareSensAirCalibrationState.fromBytes(pr)!!
        val resumed = CareSensAirCalibration(fixture.spec.parameters, restored)
        assertEquals(CareSensAirCalibration.ERROR_LOW, resumed.process(records[40]).errorCode)
        assertEquals(4 or 8 or 16, restored.relativeCurrentLoss.conditions)

        val error4Start = error2Start - CareSensAirRelativeCurrentLoss.EXTENDED_BYTES
        val experimental = current.copyOf(error4Start) + current.copyOfRange(error2Start, modeStart)
        ByteBuffer.wrap(experimental).putInt(9)
        assertEquals(null, CareSensAirCalibrationState.fromBytes(experimental))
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
