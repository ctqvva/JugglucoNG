package tk.glucodata.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tk.glucodata.Applic
import tk.glucodata.SensorIdentity
import tk.glucodata.data.calibration.CalibrationManager
import tk.glucodata.drivers.aidex.AiDexSampleJournal
import tk.glucodata.drivers.aidex.AiDexSourceJournalBackup
import tk.glucodata.drivers.aidex.AiDexSourceSample
import tk.glucodata.drivers.sibionics.SibionicsAlgorithmSelection
import tk.glucodata.drivers.sibionics.SibionicsConstants
import tk.glucodata.drivers.sibionics.SibionicsObservationExport
import tk.glucodata.drivers.sibionics.SibionicsRegistry
import tk.glucodata.drivers.sibionics.SibionicsSampleJournal
import tk.glucodata.drivers.sibionics.SibionicsSourceSample

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ExportObservationJoinTests.TestApplication::class)
class ExportObservationJoinTests {
    class TestApplication : Applic() {
        override fun onCreate() = Unit
    }

    private lateinit var context: Context
    private lateinit var join: ExportObservationJoin
    private val base = 1_700_000_000_000L
    private val aidexStart = 1_790_000_040_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        Applic.app = context as Applic
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("AiDexNativePrefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        File(context.filesDir, "sibionics-managed").deleteRecursively()
        File(context.filesDir, "aidex-managed").deleteRecursively()
        context.getSharedPreferences("calibration_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("calibration_sensor_enablement_migrated", true).commit()
        SensorIdentity.invalidateCaches()
        CalibrationManager.init(context)
        join = ExportObservationJoin(context)
    }

    @After
    fun tearDown() {
        SensorIdentity.invalidateCaches()
    }

    @Test
    fun sibionicsReadingJoinsWhenTheRoomSerialDiffersFromTheDriverId() {
        val driverId = SibionicsRegistry.ensureSensorRecord(
            context, "SIBI:0683013AQT9", null, "0683013AQT9", SibionicsConstants.Variant.CHINESE,
        ).sensorId
        val roomSerial = "0683013AQT9"
        assertNotEquals(roomSerial, driverId)
        SensorIdentity.invalidateCaches()
        assertEquals(driverId, SensorIdentity.resolveAppSensorId(roomSerial))

        assertTrue(
            SibionicsSampleJournal(sibionicsJournal(driverId))
                .appendAll((1..20).map(::sibionicsSample)) > 0
        )
        SibionicsRegistry.saveShortCode(context, driverId, "46HU804EBJ4")
        SibionicsRegistry.saveAlgorithmSensitivityOverride(context, driverId, 1.4f)
        SibionicsRegistry.saveAlgorithmSelection(context, driverId, SibionicsAlgorithmSelection.ADAPTIVE_V2)

        val series = requireNotNull(SibionicsObservationExport.observationsForExport(context, driverId))
        val (timestamp, expectedMgdl) = series.timestampMsToMgdl.entries.first()
        val reading = reading(roomSerial, timestamp)

        val observation = requireNotNull(join.observationFor(reading))

        assertEquals(expectedMgdl, observation.mgdl, 0f)
        assertEquals("vendor-calibrated-observation", observation.stage)
        assertEquals("reconstructed", observation.provenance)
        assertEquals("stock-replay/chinese", observation.algorithm)
    }

    @Test
    fun observationEqualToTheDisplayedValueIsStillEmitted() {
        val serial = "X-222227EQ001"
        val factory = 123f
        writeAiDex(serial, AiDexSourceSample(aidexStart, aidexStart, factory, 80f, Float.NaN, AiDexSourceSample.LIVE))
        val reading = HistoryReading(
            timestamp = aidexStart,
            sensorSerial = serial,
            value = factory,
            rawValue = factory,
            rate = null,
        )

        val observation = requireNotNull(join.observationFor(reading))

        assertEquals(factory, observation.mgdl, 0f)
        assertEquals("retained", observation.provenance)
        assertEquals("stock-factory", observation.algorithm)
        val json = with(ExportPackageExporter) { reading.toJson(false, { 0 }, { null }, observation) }
        assertEquals(factory.toDouble(), json.getJSONObject("observation").getDouble("mgdl"), 0.001)
        assertEquals("vendor-calibrated-observation", json.getJSONObject("observation").getString("stage"))
    }

    @Test
    fun readingWithoutDriverDataHasNoObservationKey() {
        val reading = reading("SIBI:000000NONE", base)

        assertNull(join.observationFor(reading))

        val json = with(ExportPackageExporter) {
            reading.toJson(false, { 0 }, { null }, join.observationFor(reading))
        }
        assertFalse(json.has("observation"))
    }

    @Test
    fun unknownSensorFamilyYieldsNullWithoutAProviderError() {
        assertNull(join.observationFor(reading("MQ-0000000000AA", base)))
        assertNull(join.observationFor(reading("not-a-sensor", base)))
    }

    @Test
    fun anytimeSensorStaysUnavailableByConstruction() {
        assertNull(join.observationFor(reading("SN72ABCDEF12", base)))
    }

    @Test
    fun olderSeriesAreEvictedAndCanBeReadAgain() {
        val serial = "X-222227GOOD01"
        val first = reading(serial, aidexStart)
        writeAiDex(serial, AiDexSourceSample(aidexStart, aidexStart, 111f, 80f))
        assertEquals(111f, join.observationFor(first)?.mgdl)
        writeAiDex(serial, AiDexSourceSample(aidexStart, aidexStart, 113f, 80f))
        assertEquals(111f, join.observationFor(first)?.mgdl)
        repeat(4) { assertNull(join.observationFor(reading("unknown-$it", aidexStart))) }
        assertEquals(113f, join.observationFor(first)?.mgdl)
    }

    @Test
    fun providerFailureYieldsNullAndTheExportContinues() {
        val broken = "X-222227BROKEN"
        val brokenJournal = AiDexSourceJournalBackup.file(context.filesDir, broken)
        brokenJournal.parentFile?.mkdirs()
        brokenJournal.writeBytes(ByteArray(44))
        val good = "X-222227GOOD01"
        writeAiDex(good, AiDexSourceSample(aidexStart, aidexStart, 111f, 80f, Float.NaN, AiDexSourceSample.LIVE))

        assertTrue(brokenJournal.setReadable(false))
        try {
            assertNull(join.observationFor(reading(broken, aidexStart)))
        } finally {
            brokenJournal.setReadable(true)
        }

        assertNotNull(join.observationFor(reading(good, aidexStart)))
    }

    @Test
    fun exportRoundTripsWithTheOptionalObservationObject() {
        val reading = HistoryReading(
            timestamp = base,
            sensorSerial = "X-222227RND001",
            value = 100f,
            rawValue = 101f,
            rate = null,
        )
        val observation = ExportedObservation(
            mgdl = 98.5f,
            stage = "vendor-calibrated-observation",
            provenance = "retained",
            algorithm = "stock-factory",
        )
        val readingJson = with(ExportPackageExporter) {
            reading.toJson(false, { 0 }, { null }, observation)
        }
        val payload = JSONObject()
            .put("schema", ExportPackageExporter.SCHEMA)
            .put("schemaVersion", 1)
            .put("sections", JSONArray().put("history"))
            .put(
                "history",
                JSONObject()
                    .put("readings", JSONArray().put(readingJson))
                    .put("journalEntries", JSONArray())
                    .put("journalInsulinPresets", JSONArray())
                    .put("journalFoods", JSONArray())
            )
        val encoded = ByteArrayOutputStream().also { output ->
            runBlocking { ExportPackageCodec.writeJson(output, payload, ExportCompression.GZIP) }
        }.toByteArray()
        val decoded = JSONObject(ExportPackageCodec.readUtf8(ByteArrayInputStream(encoded)))

        val summary = ExportPackageExporter.validateBackupPayload(decoded)

        assertEquals(1, summary.historyReadings)
        assertEquals(
            98.5,
            decoded.getJSONObject("history").getJSONArray("readings")
                .getJSONObject(0).getJSONObject("observation").getDouble("mgdl"),
            0.001,
        )
    }

    private fun reading(serial: String, timestamp: Long) = HistoryReading(
        timestamp = timestamp,
        sensorSerial = serial,
        value = 100f,
        rawValue = 100f,
        rate = null,
    )

    private fun writeAiDex(serial: String, sample: AiDexSourceSample) {
        AiDexSampleJournal(AiDexSourceJournalBackup.file(context.filesDir, serial))
            .appendAll(listOf(sample))
    }

    private fun sibionicsSample(index: Int) = SibionicsSourceSample(
        index = index,
        timestampMs = base + index * SibionicsConstants.READING_INTERVAL_MS,
        rawMmol = 8f,
        temperatureC = 34f,
        impedance = 1_000f,
        variantId = SibionicsConstants.Variant.CHINESE.ordinal,
    )

    private fun sibionicsJournal(sensorId: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(sensorId.toByteArray(Charsets.UTF_8))
            .take(12)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return File(context.filesDir, "sibionics-managed/$digest/source-samples-v1.bin")
    }
}
