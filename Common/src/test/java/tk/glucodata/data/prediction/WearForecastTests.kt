package tk.glucodata.data.prediction

import java.io.File
import org.junit.Assert.*
import org.junit.Test
import tk.glucodata.WearCalibrationMode
import tk.glucodata.WearCalibrationPayload

class WearForecastTests {
    private val second = 1_800_000_123L
    private val anchor = WearForecastAnchor("sensor-A", second, 1100, 2, false, 25L, 7, 1120, 1080)

    @Test
    fun requestAndBothLanesRoundTrip() {
        val request = WearForecast.encodeRequest(anchor)
        assertEquals(anchor, WearForecast.decodeRequest(request))
        val lines = WearForecastLines(line(112f, 130.3f), line(108f, 90.2f))
        val reply = WearForecast.encodeReply(anchor, lines)
        assertEquals(19, reply.size)
        assertEquals(lines, WearForecast.decodeReply(reply, anchor))
    }

    @Test
    fun exactWireSecondAndLaneValueMustMatch() {
        val timestamp = second * 1000
        assertTrue(anchor.matchesReading(timestamp + 999, 1109))
        assertTrue(anchor.matchesReading(timestamp, 1100))
        assertFalse(anchor.copy(measuredAuto = 1105).matchesReading(timestamp, 1109))
        assertFalse(anchor.matchesReading(timestamp - 1, 1100))
        assertFalse(anchor.matchesReading(timestamp + 1000, 1100))
        assertFalse(anchor.matchesReading(timestamp, 1110))
        val wrongTime = line(112f, 130f).map { it.copy(timestamp = it.timestamp - 60_000) }
        val wrongLane = line(112f, 130f)
        val reply = WearForecast.encodeReply(anchor, WearForecastLines(wrongTime, wrongLane))
        assertEquals(WearForecastLines(), WearForecast.decodeReply(reply, anchor))
    }

    @Test
    fun onlyARecentlyObservedReadingCanAnchorTheForecast() {
        val timestamp = second * 1000
        assertTrue(anchor.isFresh(timestamp + 330_000, 330_000))
        assertFalse(anchor.isFresh(timestamp + 330_001, 330_000))
        assertFalse(anchor.isFresh(timestamp - 1, 330_000))
    }

    @Test
    fun mmolForecastUsesTheSamePrecisionAsTheOtherLane() {
        val mmol = anchor.copy(isMmol = true)
        val points = line(112f / 18.0182f, 130.3f / 18.0182f)
        val response = WearForecast.encodeReply(mmol, WearForecastLines(points))
        val restored = WearForecast.decodeReply(response, mmol)!!.auto
        points.zip(restored).forEach { (expected, actual) ->
            assertEquals(expected.timestamp, actual.timestamp)
            assertEquals(expected.value, actual.value, 0.001f)
        }
    }

    @Test
    fun unsupportedAndMalformedMessagesLeaveExistingForecastAvailable() {
        val request = WearForecast.encodeRequest(anchor)
        val reply = WearForecast.encodeReply(anchor, WearForecastLines(line(112f, 130f)))
        assertNull(WearForecast.decodeRequest(request.copyOf().apply { this[0] = 2 }))
        assertNull(WearForecast.decodeRequest(request.copyOf(request.size - 1)))
        assertNull(WearForecast.decodeReply(byteArrayOf(), anchor))
        assertNull(WearForecast.decodeReply(reply.copyOf().apply { this[0] = 2 }, anchor))
        assertNull(WearForecast.decodeReply(reply + 0.toByte(), anchor))
        assertNull(WearForecast.decodeReply(reply.copyOf().apply { this[7] = 0; this[6] = 0 }, anchor))
    }

    @Test
    fun calibrationResendDoesNotInvalidateTheFitButAnEditedAnchorDoes() {
        val payload = WearCalibrationPayload(
            "sensor-A", 1, false, false,
            WearCalibrationMode(doubleArrayOf(100.0, 110.0, 1000.0)),
            WearCalibrationMode(DoubleArray(0)),
        )
        val original = WearForecastTransport.calibrationKey(payload)
        assertEquals(original, WearForecastTransport.calibrationKey(payload.copy(revision = 2)))
        assertNotEquals(original, WearForecastTransport.calibrationKey(
            payload.copy(auto = WearCalibrationMode(doubleArrayOf(100.0, 115.0, 1000.0))),
        ))
        assertNotEquals(original, WearForecastTransport.calibrationKey(payload.copy(overwriteSensorValues = true)))
    }

    @Test
    fun onlyThePhoneAdvertisesTheRpcRoute() {
        val module = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "src/mobile/AndroidManifest.xml").isFile }
        val manifest = File(module, "src/mobile/AndroidManifest.xml").readText()
        val receiver = manifest.substringAfter("android:name=\".MessageReceiver\"").substringBefore("</service>")
        val rpcFilter = receiver.substringAfter("com.google.android.gms.wearable.REQUEST_RECEIVED")
            .substringBefore("</intent-filter>")
        assertTrue(rpcFilter.contains("android:path=\"${WearForecast.PATH}\""))
        assertTrue(File(module, "src/mobile/res/values/wear.xml").readText().contains(WearForecast.CAPABILITY))
        assertFalse(File(module, "src/wear/res/values/wear.xml").readText().contains(WearForecast.CAPABILITY))
    }

    private fun line(first: Float, secondValue: Float) = listOf(
        GlucosePredictionPoint(second * 1000, first, Float.NaN),
        GlucosePredictionPoint(second * 1000 + 300_000, secondValue, Float.NaN),
    )
}
