package tk.glucodata.drivers.futan

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

class FutanShadowEstimatorTests {

    private data class CapturedRecord(
        val order: Int,
        val tempC: Float,
        val adc: FloatArray,
        val oracle: Float,
    )

    private data class OracleFixture(
        val k: Float,
        val b: Float,
        val p: Float,
        val records: List<CapturedRecord>,
    )

    private fun loadOracleFixture(): OracleFixture {
        val relative = "src/test/resources/futan/v2116-captured-oracle.json"
        val file = listOf(File(relative), File("Common", relative), File("../Common", relative))
            .firstOrNull { it.isFile }
            ?: error("v2116-captured-oracle.json not found")
        val root = JSONObject(file.readText())
        val arr = root.getJSONArray("records")
        val records = ArrayList<CapturedRecord>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            val adcArr = item.getJSONArray("adc")
            val adc = FloatArray(adcArr.length()) { adcArr.getDouble(it).toFloat() }
            records += CapturedRecord(
                order = item.getInt("order"),
                tempC = item.getDouble("temp").toFloat(),
                adc = adc,
                oracle = item.getDouble("oracle").toFloat(),
            )
        }
        return OracleFixture(
            k = root.getDouble("k").toFloat(),
            b = root.getDouble("b").toFloat(),
            p = root.getDouble("p").toFloat(),
            records = records,
        )
    }

    private fun encryptAesCtr(key: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(FutanProtocol.IV))
        return cipher.doFinal(plaintext)
    }

    private fun frameSettingsResponse(subcode: Int, payload: ByteArray): ByteArray {
        val body = ByteArray(6 + payload.size)
        body[0] = 0x02
        body[1] = (body.size + 2).toByte()
        body[2] = 0x4A
        body[3] = subcode.toByte()
        body[4] = 0x00
        System.arraycopy(payload, 0, body, 5, payload.size)
        body[body.lastIndex] = 0x03
        val crc = FutanProtocol.crc16(body)
        return body + byteArrayOf((crc and 0xFF).toByte(), ((crc ushr 8) and 0xFF).toByte())
    }

    private fun buildCurrentPlaintext(
        order: Int,
        state: Int,
        battery: Int,
        tempAdc: Int,
        glucoseAdc: Int,
    ): ByteArray = byteArrayOf(
        (order and 0xFF).toByte(),
        ((order ushr 8) and 0xFF).toByte(),
        (state and 0xFF).toByte(),
        ((state ushr 8) and 0xFF).toByte(),
        (battery and 0xFF).toByte(),
        ((battery ushr 8) and 0xFF).toByte(),
        (tempAdc and 0xFF).toByte(),
        ((tempAdc ushr 8) and 0xFF).toByte(),
        (glucoseAdc and 0xFF).toByte(),
        ((glucoseAdc ushr 8) and 0xFF).toByte(),
    )

    @Test
    fun updateIntervalEnumContractAndDefault() {
        assertEquals(FutanUpdateInterval.MIN_1, FutanUpdateInterval.DEFAULT)
        assertEquals(60, FutanUpdateInterval.DEFAULT_SECONDS)
        assertEquals(listOf(15, 30, 60, 120, 180, 300), FutanUpdateInterval.entries.map { it.seconds })
        assertTrue(FutanUpdateInterval.SEC_15.requiresSubCurrentPolling)
        assertTrue(FutanUpdateInterval.SEC_30.requiresSubCurrentPolling)
        assertTrue(FutanUpdateInterval.MIN_1.requiresSubCurrentPolling)
        assertTrue(FutanUpdateInterval.MIN_2.requiresSubCurrentPolling)
        assertTrue(FutanUpdateInterval.MIN_3.requiresSubCurrentPolling)
        assertFalse(FutanUpdateInterval.MIN_5.requiresSubCurrentPolling)
        assertEquals(FutanUpdateInterval.DEFAULT, FutanUpdateInterval.fromSeconds(0))
        assertEquals(FutanUpdateInterval.DEFAULT, FutanUpdateInterval.fromSeconds(45))
        assertEquals(FutanUpdateInterval.MIN_5, FutanUpdateInterval.fromSeconds(300))
    }

    @Test
    fun subCurrentProtocolAndSessionRoundTrip() {
        val sn = "CB123412750817"
        val keyHex = "0102030405060708"
        val mac = "AA:BB:CC:DD:EE:FF"
        val session = FutanSession(sn, keyHex, mac, activationMs = 0L, initialLastIndex = -1, requestPortableSerial = false)

        // Not authorized yet -> no SUB_CURRENT command emitted
        assertTrue(session.requestCurrentSample().isEmpty())

        session.onConnected()
        session.onPacket(FutanProtocol.Packet.AuthOk)
        val cmdActions = session.requestCurrentSample()
        assertEquals(1, cmdActions.size)
        val write = cmdActions.single() as FutanSession.Action.Write
        assertEquals(FutanSession.Target.SETTINGS, write.target)
        assertEquals(FutanProtocol.SUB_CURRENT, write.bytes[3].toInt() and 0xFF)

        val authKeyBytes = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08)
        val aesKey = FutanProtocol.deriveAesKey(authKeyBytes)
        val plain = buildCurrentPlaintext(order = 1204, state = 3, battery = 87, tempAdc = 3358, glucoseAdc = 461)
        val frame = frameSettingsResponse(FutanProtocol.SUB_CURRENT, encryptAesCtr(aesKey, plain))
        val packet = FutanProtocol.parseNotification(frame, fromAuth = false)
        assertNotNull(packet)
        val actions = session.onPacket(packet!!)
        val sample = (actions.single() as FutanSession.Action.CurrentSample).sample
        assertEquals(1204, sample.orderNumber)
        assertEquals(3, sample.state)
        assertEquals(87, sample.battery)
        assertEquals(3358, sample.tempAdc)
        assertEquals(461, sample.glucoseAdc)
    }

    @Test
    fun causalReplayAcross15s30s60s120s180sPreservesAuthoritativeStateAndBoundsErrors() {
        val fixture = loadOracleFixture()
        val auth = FutanAlgorithm()
        val authOutputs = FloatArray(fixture.records.size)
        val authSnapshots = Array(fixture.records.size) { FutanAlgorithm().snapshot() }
        for (i in fixture.records.indices) {
            val rec = fixture.records[i]
            authOutputs[i] = auth.sequence(rec.adc, rec.tempC, fixture.k, fixture.b, rec.order + 1, fixture.p)
            authSnapshots[i] = auth.snapshot()
            if (rec.order >= FutanPublish.FIRST_PUBLISHED_ORDER) {
                assertEquals("Oracle parity at order=${rec.order}", rec.oracle, authOutputs[i], 1e-4f)
            }
        }

        val intervals = listOf(
            FutanUpdateInterval.SEC_15,
            FutanUpdateInterval.SEC_30,
            FutanUpdateInterval.MIN_1,
            FutanUpdateInterval.MIN_2,
            FutanUpdateInterval.MIN_3,
        )
        val maxAllowedMaeLin = mapOf(
            FutanUpdateInterval.SEC_15 to 0.030,
            FutanUpdateInterval.SEC_30 to 0.030,
            FutanUpdateInterval.MIN_1 to 0.035,
            FutanUpdateInterval.MIN_2 to 0.045,
            FutanUpdateInterval.MIN_3 to 0.055,
        )
        val maxAllowedDeclineMae = mapOf(
            FutanUpdateInterval.SEC_15 to 0.060,
            FutanUpdateInterval.SEC_30 to 0.065,
            FutanUpdateInterval.MIN_1 to 0.070,
            FutanUpdateInterval.MIN_2 to 0.095,
            FutanUpdateInterval.MIN_3 to 0.125,
        )

        val baseTimeMs = 1_750_000_000_000L
        for (interval in intervals) {
            val estimator = FutanShadowEstimator()
            var allErrSum = 0.0
            var allCount = 0
            var rejG = 0
            var rejA = 0
            var declineErrSum = 0.0
            var declineCount = 0
            var discreteCount = 0
            var discreteErrSum = 0.0
            var bndSum = 0.0
            var bndCount = 0

            for (i in FutanPublish.FIRST_PUBLISHED_ORDER until fixture.records.size - 1) {
                val cur = fixture.records[i]
                val nxt = fixture.records[i + 1]
                val anchorTs = baseTimeMs + cur.order * FutanShadowEstimator.AUTHORITATIVE_INTERVAL_MS
                val nextTs = baseTimeMs + nxt.order * FutanShadowEstimator.AUTHORITATIVE_INTERVAL_MS
                val snapBefore = authSnapshots[i]
                val state59Before = snapBefore.state[59]
                val kalmanXBefore = snapBefore.kalmanX

                estimator.onAuthoritativeRecord(
                    FutanShadowEstimator.Anchor(
                        order = cur.order,
                        recordTimestampMs = anchorTs,
                        receivedAtMs = anchorTs,
                        authoritativeMmol = authOutputs[i],
                        temperatureC = cur.tempC,
                        adc20 = cur.adc,
                        snapshot = snapBefore,
                        k = fixture.k,
                        b = fixture.b,
                        p = fixture.p,
                    ),
                )

                val y0 = authOutputs[i]
                val y5 = authOutputs[i + 1]
                val dy = y5 - y0
                val isDiscrete = abs(authSnapshots[i + 1].gV4 - snapBefore.gV4) > 0.05f ||
                    abs(authSnapshots[i + 1].gV2 - snapBefore.gV2) > 0.02f ||
                    ((y0 < 5.5f) != (y5 < 5.5f))

                var prevTs = anchorTs
                var lastEstMmol = y0
                var tSec = interval.seconds
                while (tSec < 300) {
                    val slot = ((tSec - 1) / 15).coerceIn(0, 19)
                    val sample = FutanProtocol.FutanCurrentSample(
                        orderNumber = cur.order,
                        state = 3,
                        battery = 90,
                        tempAdc = (cur.tempC * 100f).toInt(),
                        glucoseAdc = (nxt.adc[slot] * 100f).toInt(),
                    )
                    val nowMs = anchorTs + tSec * 1_000L
                    val evalResult = estimator.evaluate(sample, nowMs)
                    val rawAdc = nxt.adc[slot]
                    if (rawAdc <= FutanShadowEstimator.MIN_VALID_ADC || rawAdc >= FutanShadowEstimator.MAX_VALID_ADC) {
                        assertTrue("Out-of-range ADC ($rawAdc) must be rejected", evalResult is FutanShadowEstimator.EstimateResult.Rejected)
                        tSec += interval.seconds
                        continue
                    }
                    if (evalResult is FutanShadowEstimator.EstimateResult.Rejected &&
                        (evalResult.reason == "module_g_discontinuity" || evalResult.reason == "shadow_abnormal")
                    ) {
                        if (evalResult.reason == "module_g_discontinuity") rejG++ else rejA++
                        tSec += interval.seconds
                        continue
                    }
                    assertTrue(
                        "Expected accepted estimate at interval=${interval.seconds}s order=${cur.order} t=${tSec}s, got $evalResult",
                        evalResult is FutanShadowEstimator.EstimateResult.Accepted,
                    )
                    val est = (evalResult as FutanShadowEstimator.EstimateResult.Accepted).estimate
                    assertTrue("Timestamp must advance monotonically", est.timestampMs > prevTs)
                    assertTrue("Timestamp must remain strictly before next authoritative 5m record", est.timestampMs < nextTs)
                    prevTs = est.timestampMs
                    lastEstMmol = est.mmol

                    val frac = tSec / 300.0
                    val lin = y0 + frac * dy
                    val absErr = abs(est.mmol - lin)
                    allErrSum += absErr
                    allCount++
                    if (dy <= -0.30f) {
                        declineErrSum += absErr
                        declineCount++
                    }
                    if (isDiscrete) {
                        discreteErrSum += absErr
                        discreteCount++
                    }
                    tSec += interval.seconds
                }
                bndSum += abs(lastEstMmol - y5)
                bndCount++

                // Authoritative snapshot passed into the anchor must never be mutated
                assertEquals(state59Before, snapBefore.state[59], 0.0)
                assertEquals(kalmanXBefore, snapBefore.kalmanX, 0f)
            }

            val maeLin = allErrSum / allCount
            val declineMae = declineErrSum / declineCount
            val discreteMae = discreteErrSum / discreteCount
            val bndMae = bndSum / bndCount
            assertTrue(
                "interval=${interval.seconds}s MAE_lin=$maeLin exceeded ${maxAllowedMaeLin[interval]} (allCount=$allCount rejG=$rejG rejA=$rejA)",
                maeLin <= maxAllowedMaeLin[interval]!!,
            )
            assertTrue(
                "interval=${interval.seconds}s rapid decline MAE=$declineMae exceeded ${maxAllowedDeclineMae[interval]}",
                declineMae <= maxAllowedDeclineMae[interval]!!,
            )
            assertTrue(
                "interval=${interval.seconds}s discrete transition MAE=$discreteMae unexpectedly high",
                discreteMae <= 0.20,
            )
            assertTrue(
                "interval=${interval.seconds}s boundary MAE=$bndMae unexpectedly high",
                bndMae <= 0.10,
            )
        }
    }

    @Test
    fun singleSampleSpikeRejectionAndRecoveryAcrossAllIntervals() {
        val k = 0.681f
        val b = 0.468f
        val p = FutanAlgorithm.VENDOR_P
        val tempC = 33.0f
        val steadyAdc = 4.0f
        val steady20 = FloatArray(20) { steadyAdc }

        val auth = FutanAlgorithm()
        var y0 = 0f
        for (order in 1..621) {
            y0 = auth.sequence(steady20, tempC, k, b, order, p)
        }
        val snap = auth.snapshot()
        val anchorTs = 1_750_000_000_000L

        val spikes = listOf(0.5f, 0.8f, 1.5f, -0.5f, -0.8f)
        val intervals = listOf(
            FutanUpdateInterval.SEC_15,
            FutanUpdateInterval.SEC_30,
            FutanUpdateInterval.MIN_1,
            FutanUpdateInterval.MIN_2,
            FutanUpdateInterval.MIN_3,
        )

        for (interval in intervals) {
            for (spike in spikes) {
                val estimator = FutanShadowEstimator()
                estimator.onAuthoritativeRecord(
                    FutanShadowEstimator.Anchor(
                        order = 620,
                        recordTimestampMs = anchorTs,
                        receivedAtMs = anchorTs,
                        authoritativeMmol = y0,
                        temperatureC = tempC,
                        adc20 = steady20,
                        snapshot = snap,
                        k = k,
                        b = b,
                        p = p,
                    ),
                )
                val firstEst = estimator.estimate(
                    FutanProtocol.FutanCurrentSample(
                        orderNumber = 620,
                        state = 3,
                        battery = 85,
                        tempAdc = (tempC * 100f).toInt(),
                        glucoseAdc = ((steadyAdc + spike) * 100f).toInt(),
                    ),
                    nowMs = anchorTs + interval.intervalMs,
                )
                assertNotNull(firstEst)
                assertEquals(
                    "Spike $spike at interval=${interval.seconds}s should be rejected",
                    y0,
                    firstEst!!.mmol,
                    0.02f,
                )

                // If a second poll fits inside 5 minutes, normal sample recovers cleanly
                if (interval.seconds * 2 < 300) {
                    val secondEst = estimator.estimate(
                        FutanProtocol.FutanCurrentSample(
                            orderNumber = 620,
                            state = 3,
                            battery = 85,
                            tempAdc = (tempC * 100f).toInt(),
                            glucoseAdc = (steadyAdc * 100f).toInt(),
                        ),
                        nowMs = anchorTs + interval.intervalMs * 2L,
                    )
                    assertNotNull(secondEst)
                    assertEquals(y0, secondEst!!.mmol, 0.02f)
                }
            }
        }
    }

    @Test
    fun rapidDeclineAcross5Point5PostProcessingCliffRemainsBoundedAndCausal() {
        val k = 0.681f
        val b = 0.468f
        val p = FutanAlgorithm.VENDOR_P
        val tempC = 33.0f
        val auth = FutanAlgorithm()

        // Warm up to steady ~6.3 mmol/L on Day 3+ (Q = 0.8)
        val high20 = FloatArray(20) { 5.8f }
        for (order in 1..620) {
            auth.sequence(high20, tempC, k, b, order, p)
        }
        val y0 = auth.sequence(high20, tempC, k, b, 621, p)
        val snap0 = auth.snapshot()
        assertTrue("Expected starting glucose above 5.5 cliff, got $y0", y0 > 5.8f)

        // Rapid decline across the 5.5 mmol/L (* 1.08) boundary over 5 minutes
        val falling20 = FloatArray(20) { idx -> 5.8f - (idx + 1) * 0.08f }
        val authCopy = FutanAlgorithm().apply { restore(snap0) }
        val y5 = authCopy.sequence(falling20, tempC, k, b, 622, p)
        assertTrue("Expected authoritative decline below 5.5, got $y5", y5 < y0 - 0.35f)

        val anchorTs = 1_750_000_000_000L
        val estimator = FutanShadowEstimator()
        estimator.onAuthoritativeRecord(
            FutanShadowEstimator.Anchor(
                order = 620,
                recordTimestampMs = anchorTs,
                receivedAtMs = anchorTs,
                authoritativeMmol = y0,
                temperatureC = tempC,
                adc20 = high20,
                snapshot = snap0,
                k = k,
                b = b,
                p = p,
            ),
        )

        var lastMmol = y0
        for (tSec in listOf(60, 120, 180, 240)) {
            val slot = (tSec - 1) / 15
            val est = estimator.estimate(
                FutanProtocol.FutanCurrentSample(
                    orderNumber = 620,
                    state = 3,
                    battery = 85,
                    tempAdc = (tempC * 100f).toInt(),
                    glucoseAdc = (falling20[slot] * 100f).toInt(),
                ),
                nowMs = anchorTs + tSec * 1_000L,
            )!!
            assertTrue("Estimate during decline must stay below start + small margin", est.mmol <= y0 + 0.05f)
            assertTrue("Estimate during decline must not undershoot target wildly", est.mmol >= y5 - 0.35f)
            lastMmol = est.mmol
        }
        assertTrue("By m=4 estimator must track downward toward y5 ($lastMmol vs $y0->$y5)", lastMmol < y0 - 0.25f)
    }

    @Test
    fun midIntervalCadenceSwitchAndSafetyGuards() {
        val k = 0.681f
        val b = 0.468f
        val p = FutanAlgorithm.VENDOR_P
        val tempC = 33.5f
        val auth = FutanAlgorithm()
        val adc20 = FloatArray(20) { 4.4f }
        var y0 = 0f
        for (order in 1..621) y0 = auth.sequence(adc20, tempC, k, b, order, p)
        val snap = auth.snapshot()
        val anchorTs = 1_750_000_000_000L

        val estimator = FutanShadowEstimator()
        // Warmup orders (< 12) must never anchor
        estimator.onAuthoritativeRecord(
            FutanShadowEstimator.Anchor(
                order = 11,
                recordTimestampMs = anchorTs,
                receivedAtMs = anchorTs,
                authoritativeMmol = y0,
                temperatureC = tempC,
                adc20 = adc20,
                snapshot = snap,
                k = k,
                b = b,
                p = p,
            ),
        )
        assertFalse(estimator.hasAnchor())

        // Anchor post-warmup order 620
        estimator.onAuthoritativeRecord(
            FutanShadowEstimator.Anchor(
                order = 620,
                recordTimestampMs = anchorTs,
                receivedAtMs = anchorTs,
                authoritativeMmol = y0,
                temperatureC = tempC,
                adc20 = adc20,
                snapshot = snap,
                k = k,
                b = b,
                p = p,
            ),
        )
        assertTrue(estimator.hasAnchor())

        // Wrong orderNumber rejected
        assertEquals(
            FutanShadowEstimator.EstimateResult.Rejected("order_mismatch"),
            estimator.evaluate(
                FutanProtocol.FutanCurrentSample(619, 3, 85, 3350, 450),
                nowMs = anchorTs + 60_000L,
            ),
        )

        // Zero ADC with valid order/state/battery/temp must NEVER publish as glucose
        assertEquals(
            FutanShadowEstimator.EstimateResult.Rejected("zero_adc"),
            estimator.evaluate(
                FutanProtocol.FutanCurrentSample(620, 3, 85, 3350, 0),
                nowMs = anchorTs + 15_000L,
            ),
        )
        assertNull(
            estimator.estimate(
                FutanProtocol.FutanCurrentSample(620, 3, 85, 3350, 0),
                nowMs = anchorTs + 30_000L,
            ),
        )

        // Switching cadence mid-interval (60s -> 15s -> 30s) seamlessly accumulates samples without reset
        val e1 = estimator.estimate(FutanProtocol.FutanCurrentSample(620, 3, 85, 3350, 450), anchorTs + 60_000L)
        val e2 = estimator.estimate(FutanProtocol.FutanCurrentSample(620, 3, 85, 3350, 455), anchorTs + 75_000L)
        val e3 = estimator.estimate(FutanProtocol.FutanCurrentSample(620, 3, 85, 3350, 460), anchorTs + 105_000L)
        assertNotNull(e1)
        assertNotNull(e2)
        assertNotNull(e3)
        assertEquals(1, e1!!.sampleCount)
        assertEquals(2, e2!!.sampleCount)
        assertEquals(3, e3!!.sampleCount)
        assertTrue(e1.timestampMs < e2.timestampMs && e2.timestampMs < e3.timestampMs)

        // Out-of-range temperature falls back to anchor temp instead of crashing or rejecting
        val eBadTemp = estimator.estimate(FutanProtocol.FutanCurrentSample(620, 3, 85, 0, 465), anchorTs + 135_000L)
        assertNotNull(eBadTemp)

        // After 5 minutes without a new authoritative record, estimation stops automatically
        assertNull(
            estimator.estimate(
                FutanProtocol.FutanCurrentSample(620, 3, 85, 3350, 470),
                nowMs = anchorTs + FutanShadowEstimator.AUTHORITATIVE_INTERVAL_MS,
            ),
        )
    }

    @Test
    fun moduleGDiscreteDiscontinuityIsRejectedWhileSmoothDecayIsPreserved() {
        val fixture = loadOracleFixture()
        val k = fixture.k
        val b = fixture.b
        val p = fixture.p
        val tempC = 33.0f

        // Replay the real captured oracle fixture until the first authoritative Day-1 discrete
        // moduleG gV4 step jump (|ΔgV4| >= 0.25), and verify FutanShadowEstimator rejects the
        // shadow discontinuity before the authoritative 5-minute record confirms it.
        val auth = FutanAlgorithm()
        var jumpIndex = -1
        var snapBeforeJump: FutanAlgorithm.Snapshot? = null
        var yBeforeJump = 0f
        for (i in fixture.records.indices) {
            val rec = fixture.records[i]
            val prevSnap = auth.snapshot()
            val y = auth.sequence(rec.adc, rec.tempC, k, b, rec.order + 1, p)
            val afterSnap = auth.snapshot()
            if (rec.order in (FutanPublish.FIRST_PUBLISHED_ORDER + 1) until FutanShadowEstimator.MODULE_G_DECAY_START_ORDER &&
                abs(afterSnap.gV4 - prevSnap.gV4) >= FutanShadowEstimator.MODULE_G_OFFSET_STEP_THRESHOLD
            ) {
                jumpIndex = i
                snapBeforeJump = prevSnap
                break
            }
            yBeforeJump = y
        }
        assertTrue("Expected real captured oracle fixture to contain a discrete moduleG gV4 jump", jumpIndex > 0)
        val cur = fixture.records[jumpIndex - 1]
        val nxt = fixture.records[jumpIndex]

        val anchorTs = 1_750_000_000_000L
        val estimator = FutanShadowEstimator()
        estimator.onAuthoritativeRecord(
            FutanShadowEstimator.Anchor(
                order = cur.order,
                recordTimestampMs = anchorTs,
                receivedAtMs = anchorTs,
                authoritativeMmol = yBeforeJump,
                temperatureC = cur.tempC,
                adc20 = cur.adc,
                snapshot = snapBeforeJump!!,
                k = k,
                b = b,
                p = p,
            ),
        )

        var sawDiscontinuity = false
        for (tSec in 15 until 300 step 15) {
            val slot = (tSec - 1) / 15
            val res = estimator.evaluate(
                FutanProtocol.FutanCurrentSample(
                    orderNumber = cur.order,
                    state = 3,
                    battery = 90,
                    tempAdc = (nxt.tempC * 100f).toInt(),
                    glucoseAdc = (nxt.adc[slot] * 100f).toInt(),
                ),
                nowMs = anchorTs + tSec * 1_000L,
            )
            if (res == FutanShadowEstimator.EstimateResult.Rejected("module_g_discontinuity")) {
                sawDiscontinuity = true
                break
            }
        }
        assertTrue("Expected discrete moduleG gV4 jump at order=${nxt.order} to be rejected with module_g_discontinuity", sawDiscontinuity)

        // Smooth moduleG decay at order 588..600 must NOT be rejected.
        val decayAlg = FutanAlgorithm()
        var y587 = 0f
        for (order in 1..587) {
            val adcVal = if (order in 20..30) 2.5f else 4.2f
            y587 = decayAlg.sequence(FloatArray(20) { adcVal }, tempC, k, b, order, p)
        }
        val snap587 = decayAlg.snapshot()
        val decayEstimator = FutanShadowEstimator()
        decayEstimator.onAuthoritativeRecord(
            FutanShadowEstimator.Anchor(
                order = 586,
                recordTimestampMs = anchorTs,
                receivedAtMs = anchorTs,
                authoritativeMmol = y587,
                temperatureC = tempC,
                adc20 = FloatArray(20) { 4.2f },
                snapshot = snap587,
                k = k,
                b = b,
                p = p,
            ),
        )
        val decayResult = decayEstimator.evaluate(
            FutanProtocol.FutanCurrentSample(586, 3, 90, (tempC * 100f).toInt(), 420),
            nowMs = anchorTs + 60_000L,
        )
        assertTrue("Expected smooth decay step at order 588 to be accepted, got $decayResult", decayResult is FutanShadowEstimator.EstimateResult.Accepted)
    }

    @Test
    fun abnormalShadowOutputIsRejectedWithoutPoisoningWindowAndRapidDeclineStaysAccepted() {
        val k = 0.681f
        val b = 0.468f
        val p = FutanAlgorithm.VENDOR_P
        val tempC = 33.0f
        val steady20 = FloatArray(20) { 4.5f }

        val auth = FutanAlgorithm()
        var y0 = 0f
        for (order in 1..621) y0 = auth.sequence(steady20, tempC, k, b, order, p)
        val snap0 = auth.snapshot()
        val anchorTs = 1_750_000_000_000L

        val estimator = FutanShadowEstimator()
        estimator.onAuthoritativeRecord(
            FutanShadowEstimator.Anchor(
                order = 620,
                recordTimestampMs = anchorTs,
                receivedAtMs = anchorTs,
                authoritativeMmol = y0,
                temperatureC = tempC,
                adc20 = steady20,
                snapshot = snap0,
                k = k,
                b = b,
                p = p,
            ),
        )

        // Massive 11°C temperature jump triggers moduleA temperature abnormality (maBuf4[9] == 1)
        val abnormalTemp = estimator.evaluate(
            FutanProtocol.FutanCurrentSample(620, 3, 90, 4450, 450),
            nowMs = anchorTs + 60_000L,
        )
        assertEquals(FutanShadowEstimator.EstimateResult.Rejected("shadow_abnormal"), abnormalTemp)

        // Rejected poll must NOT poison observedBySlot: subsequent clean poll succeeds with sampleCount = 1
        val cleanAfter = estimator.evaluate(
            FutanProtocol.FutanCurrentSample(620, 3, 90, 3300, 452),
            nowMs = anchorTs + 75_000L,
        )
        assertTrue("Expected clean poll after rejection to succeed, got $cleanAfter", cleanAfter is FutanShadowEstimator.EstimateResult.Accepted)
        assertEquals(1, (cleanAfter as FutanShadowEstimator.EstimateResult.Accepted).estimate.sampleCount)

        // Genuine rapid decline that triggers moduleB (lastSensorInvalidFlag == 1) must STILL be accepted
        // so real hypoglycemia drops are never suppressed.
        // Build an anchor after a gentle rise so mbBuf has d2 > 0, then drop cleanly (< 35% rel so
        // moduleA stays clean while Kalman drop d1 < -0.556 flips moduleB == 1).
        val risingAlg = FutanAlgorithm()
        val baseHigh = FloatArray(20) { 6.0f }
        for (order in 1..619) risingAlg.sequence(baseHigh, tempC, k, b, order, p)
        risingAlg.sequence(FloatArray(20) { 6.2f }, tempC, k, b, 620, p)
        val riseAdc20 = FloatArray(20) { 6.4f }
        val yRise = risingAlg.sequence(riseAdc20, tempC, k, b, 621, p)
        val snapRise = risingAlg.snapshot()

        val dropEstimator = FutanShadowEstimator()
        dropEstimator.onAuthoritativeRecord(
            FutanShadowEstimator.Anchor(
                order = 620,
                recordTimestampMs = anchorTs,
                receivedAtMs = anchorTs,
                authoritativeMmol = yRise,
                temperatureC = tempC,
                adc20 = riseAdc20,
                snapshot = snapRise,
                k = k,
                b = b,
                p = p,
            ),
        )
        var sawModuleBFlag = false
        val dropSamples = listOf(580, 540, 500, 460)
        for ((idx, adcInt) in dropSamples.withIndex()) {
            val tSec = (idx + 1) * 60
            val res = dropEstimator.evaluate(
                FutanProtocol.FutanCurrentSample(620, 3, 90, 3300, adcInt),
                nowMs = anchorTs + tSec * 1_000L,
            )
            assertTrue("Rapid decline poll at t=${tSec}s must remain accepted, got $res", res is FutanShadowEstimator.EstimateResult.Accepted)
            val checkAlg = FutanAlgorithm().apply { restore(snapRise) }
            val slot = (tSec - 1) / 15
            val obs = (0..idx).associate { ((it + 1) * 60 - 1) / 15 to dropSamples[it] * 0.01f }
            checkAlg.sequence(FutanShadowEstimator.buildRollingWindow(riseAdc20, obs, slot), tempC, k, b, 622, p)
            if (checkAlg.lastSensorInvalidFlag != 0) sawModuleBFlag = true
        }
        assertTrue("Expected rapid decline fixture to exercise moduleB flag", sawModuleBFlag)
    }

    @Test
    fun sparseMissingPollsAndBackwardClockDoNotInventOrCorruptEstimates() {
        val k = 0.681f
        val b = 0.468f
        val p = FutanAlgorithm.VENDOR_P
        val tempC = 33.2f
        val steady20 = FloatArray(20) { 4.3f }

        val auth = FutanAlgorithm()
        var y0 = 0f
        for (order in 1..621) y0 = auth.sequence(steady20, tempC, k, b, order, p)
        val snap0 = auth.snapshot()
        val anchorTs = 1_750_000_000_000L

        val estimator = FutanShadowEstimator()
        estimator.onAuthoritativeRecord(
            FutanShadowEstimator.Anchor(
                order = 620,
                recordTimestampMs = anchorTs,
                receivedAtMs = anchorTs,
                authoritativeMmol = y0,
                temperatureC = tempC,
                adc20 = steady20,
                snapshot = snap0,
                k = k,
                b = b,
                p = p,
            ),
        )

        // All polls missed for 4 minutes; a single late poll at t=240s still produces 1 causal estimate
        val lateResult = estimator.evaluate(
            FutanProtocol.FutanCurrentSample(620, 3, 88, 3320, 445),
            nowMs = anchorTs + 240_000L,
        )
        assertTrue(lateResult is FutanShadowEstimator.EstimateResult.Accepted)
        val late = (lateResult as FutanShadowEstimator.EstimateResult.Accepted).estimate
        assertEquals(1, late.sampleCount)
        assertEquals(anchorTs + 240_000L, late.timestampMs)
        assertEquals(0.8f, late.blendFraction, 0.001f)

        // Backward wall-clock jump after t=240s must be rejected without corrupting state
        val backward = estimator.evaluate(
            FutanProtocol.FutanCurrentSample(620, 3, 88, 3320, 448),
            nowMs = anchorTs + 180_000L,
        )
        assertEquals(FutanShadowEstimator.EstimateResult.Rejected("timestamp_out_of_window"), backward)

        // Forward poll at t=270s still works cleanly with monotonic timestamp
        val forward = estimator.evaluate(
            FutanProtocol.FutanCurrentSample(620, 3, 88, 3320, 450),
            nowMs = anchorTs + 270_000L,
        )
        assertTrue(forward is FutanShadowEstimator.EstimateResult.Accepted)
        val fwdEst = (forward as FutanShadowEstimator.EstimateResult.Accepted).estimate
        assertEquals(2, fwdEst.sampleCount)
        assertTrue(fwdEst.timestampMs > late.timestampMs)
    }
}
