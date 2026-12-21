package tk.glucodata.drivers.ottai

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SyaiUploaderTests {
    private fun sample(n: Int) = SyaiUploadQueue.entry(
        OttaiRecord(n, 3010, n * 60, 17000, 32.25,
            byteArrayOf(0, 0, n.toByte(), (n shr 8).toByte(), -1, -128, 0, 0, 0, 0, 0, 0)),
        5.25f, 1700000000123L, 1700000123456L,
    )

    @Test fun syaiKitFieldsAndCheckpointPreserveSensorUnitsAndDates() {
        val queue = SyaiUploadQueue()
        listOf(0, 4, 5).forEach { queue.add(sample(it)) }
        val batch = queue.prepare("sensor", true) { stock, _, _ -> stock }
        val body = SyaiUploadQueue.body(72, "E1.1.4(V1.7.S2530.1)", batch)
        assertEquals(72, body.getInt("deviceId"))
        assertEquals("V1.7.S2530.1", body.getString("embeddedSoftVersion"))
        val rows = body.getJSONArray("dataList")
        assertEquals(4, rows.length())
        val row = rows.getJSONObject(2)
        assertEquals(14, row.length())
        assertEquals(1, row.getInt("dataType"))
        assertEquals(5, row.getInt("frontIdx"))
        assertEquals(300, row.getInt("runSec"))
        assertEquals(3010, row.getInt("voltage"))
        assertEquals(17000, row.getInt("current"))
        assertEquals(32.3, row.getDouble("temperature"), 0.0)
        assertEquals(1700000000123L, row.getLong("time"))
        assertEquals(1700000123456L, row.getLong("timeAppReceive"))
        assertEquals(0, row.getInt("glucoseStatus"))
        assertSame(JSONObject.NULL, row.get("alignId"))
        for (key in listOf("glucose", "cgmGlucose", "adjGlucose")) assertEquals(5.3, row.getDouble(key), 0.0)
        assertEquals("[0,0,5,0,255,128,0,0,0,0,0,0]", row.getJSONArray("origin").toString())
        val checkpoint = rows.getJSONObject(3)
        assertEquals(2, checkpoint.getInt("dataType"))
        assertSame(JSONObject.NULL, checkpoint.get("origin"))
        assertEquals(5, checkpoint.getInt("frontIdx"))
        assertEquals("V1.5", SyaiUploadQueue.body(1, " V1.5 ", listOf(row)).getString("embeddedSoftVersion"))
    }

    @Test fun userCalibrationUsesSampleTimeAndSurvivesRetryAndUnitChanges() {
        for (isMmol in listOf(true, false)) {
            val queue = SyaiUploadQueue()
            queue.add(sample(5))
            val batch = queue.prepare("sensor", isMmol) { value, time, sensor ->
                assertEquals("sensor", sensor)
                assertEquals(1700000000123L, time)
                assertEquals(if (isMmol) 5.25f else 94.5f, value, 0f)
                value + if (isMmol) 1f else 18f
            }
            val rows = SyaiUploadQueue.body(72, "V1.5", batch).getJSONArray("dataList")
            repeat(2) { i ->
                val row = rows.getJSONObject(i)
                assertEquals(14, row.length())
                for (field in listOf("glucose", "cgmGlucose", "adjGlucose")) {
                    assertEquals(6.3, row.getDouble(field), 0.0)
                }
            }
            val restored = SyaiUploadQueue(JSONObject(queue.snapshot().toString()))
            restored.add(sample(5))
            val retry = restored.prepare("sensor", !isMmol) { _, _, _ -> error("already calibrated") }
            assertEquals(6.3, retry.single().getDouble("glucose"), 0.0)
        }
    }

    @Test fun failedCalibrationKeepsPendingSample() {
        val queue = SyaiUploadQueue()
        queue.add(sample(4))
        assertTrue(runCatching { queue.prepare("sensor", true) { _, _, _ -> error("provider offline") } }.isFailure)
        assertTrue(queue.prepare("sensor", true) { _, _, _ -> Float.NaN }.isEmpty())
        assertTrue(queue.prepare("sensor", false) { _, _, _ -> 0.5f }.isEmpty())
        assertTrue(queue.hasPending)
        val restored = SyaiUploadQueue(JSONObject(queue.snapshot().toString()))
        assertEquals(6.0, restored.prepare("sensor", true) { _, _, _ -> 6f }.single().getDouble("glucose"), 0.0)
    }

    @Test fun invalidFirstPageDoesNotBlockLaterReadingsOrLosePendingCounters() {
        val queue = SyaiUploadQueue()
        for (n in 1..401) queue.add(sample(n).put("time", n.toLong()))
        val batch = queue.prepare("sensor", true) { stock, time, _ -> if (time <= 200) 0f else stock }
        assertEquals((201..400).toList(), batch.map { it.getInt("frontIdx") })
        queue.acknowledge(batch)
        val restored = SyaiUploadQueue(JSONObject(queue.snapshot().toString()))
        val last = restored.prepare("sensor", true) { stock, time, _ -> if (time <= 200) 0f else stock }
        assertEquals(401, last.single().getInt("frontIdx"))
        restored.acknowledge(last)
        val recovered = restored.prepare("sensor", true) { _, _, _ -> 4.5f }
        assertEquals((1..200).toList(), recovered.map { it.getInt("frontIdx") })
        restored.acknowledge(recovered)
        assertFalse(restored.hasPending)
    }

    @Test fun previouslyFrozenZeroIsReevaluatedFromStock() {
        val queue = SyaiUploadQueue()
        queue.add(sample(5).put("resolvedMmol", 0.0))
        val batch = queue.prepare("sensor", true) { stock, _, _ -> stock + 1f }
        assertEquals(6.3, batch.single().getDouble("glucose"), 0.0)
    }

    @Test fun replayAfterRestartOnlyRetriesUnconfirmedRecords() {
        val queue = SyaiUploadQueue()
        queue.add(sample(12))
        queue.add(sample(12))
        queue.add(sample(9))
        val restored = SyaiUploadQueue(JSONObject(queue.snapshot().toString()))
        val batch = restored.batch()
        assertEquals(listOf(12, 9), batch.map { it.getInt("frontIdx") })
        restored.add(sample(13))
        restored.acknowledge(batch)
        val again = SyaiUploadQueue(JSONObject(restored.snapshot().toString()))
        again.add(sample(12))
        assertEquals(13, again.batch().single().getInt("frontIdx"))
    }

    @Test fun fullReplaySurvivesRestartAndDrainsInBoundedBatches() {
        val queue = SyaiUploadQueue()
        for (n in 0..4000) queue.add(sample(n))
        queue.add(sample(65535))
        val restored = SyaiUploadQueue(JSONObject(queue.snapshot().toString()))
        assertEquals(200, restored.batch().size)
        val delivered = mutableListOf<Int>()
        while (true) {
            val batch = restored.batch()
            if (batch.isEmpty()) break
            delivered += batch.map { it.getInt("frontIdx") }
            restored.acknowledge(batch)
        }
        assertEquals((0..4000).toList() + 65535, delivered)
    }

    @Test fun onlyConfirmedMatchingBindingReceivesGlucose() {
        var posted: JSONObject? = null
        fun upload(binding: String, accepted: Boolean = true) = OttaiCloudClient.uploadBoundSyai(
            "001122334455", listOf(sample(23)), { "V1.5" },
        ) { path, body ->
            if (path == OttaiConstants.EP_GET_BIND_DEVICE) JSONObject(binding)
            else {
                assertEquals(OttaiRegionalTransport.SYAI_UPLOAD_PATH, path)
                posted = body
                if (accepted) JSONObject().put("code", "SUCCESS") else null
            }
        }
        for (binding in listOf("""{"data":null}""", """{"data":{"mac":"001122334456","id":72}}""",
            """{"data":{"mac":"001122334455","id":0}}""")) {
            assertEquals(SyaiUploadStatus.UNBOUND, upload(binding))
            assertNull(posted)
        }
        val binding = """{"data":{"cgmDeviceRespVO":{"mac":"00:11:22:33:44:55","id":73}}}"""
        assertEquals(SyaiUploadStatus.ERROR, upload(binding, accepted = false))
        assertEquals(SyaiUploadStatus.SENT, upload(binding))
        assertEquals(73, posted!!.getInt("deviceId"))
        assertEquals("V1.5", posted!!.getString("embeddedSoftVersion"))
    }

    @Test fun removalRevokesOnlyUnambiguousUploadConsent() {
        val first = OttaiRegistry.SensorRecord("001122334455", "", "")
        val other = OttaiRegistry.SensorRecord("AABBC2334455", "", "")
        assertTrue(first.sensorId in OttaiRegistry.uploadIdsToClear("2334455", listOf(first)))
        assertEquals(setOf("2334455"), OttaiRegistry.uploadIdsToClear("2334455", listOf(first, other)))
        assertEquals(setOf(first.sensorId), OttaiRegistry.uploadIdsToClear("00:11:22:33:44:55", listOf(first, other)))
    }

    @Test fun onlyOriginalSyaiPhoneAccountCanSend() {
        val target = SyaiUploadTarget("001122334455", "42")
        fun session(user: String = "42", token: String = "jwt", base: String = OttaiConstants.API_BASE_SYAI,
                    profile: OttaiRegistry.SessionProfile = OttaiRegistry.SessionProfile.SYAI_PHONE) =
            OttaiRegistry.CloudSession(base, profile, user, token)
        assertTrue(target.matches(session()))
        assertFalse(target.matches(session(user = "43")))
        assertFalse(target.matches(session(token = "")))
        assertFalse(target.matches(session(base = OttaiConstants.API_BASE_GLOBAL)))
        assertFalse(target.matches(session(profile = OttaiRegistry.SessionProfile.WATCH)))
        assertNotEquals(target.key, SyaiUploadTarget("001122334455", "43").key)
        assertNotEquals(target.key, SyaiUploadTarget("001122334456", "42").key)
    }
}
