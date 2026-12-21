package tk.glucodata.drivers.sibionics

import android.content.Context
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tk.glucodata.Applic

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = SibionicsObservationExportTests.TestApplication::class)
class SibionicsObservationExportTests {
    class TestApplication : Applic() {
        override fun onCreate() {}
    }

    private val sensor = "SIBI:0683013AQT9"
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        Applic.app = context as Applic
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
            .edit().clear().commit()
        File(context.filesDir, "sibionics-managed").deleteRecursively()
    }

    @Test
    fun contiguousJournalMapsEachTimestampToItsStockObservation() {
        val samples = (1..8).map(::sample)
        writeJournal(samples)
        saveConfiguration(selection = SibionicsAlgorithmSelection.ADAPTIVE_V2)

        val series = requireNotNull(SibionicsObservationExport.observationsForExport(context, sensor))

        assertEquals(stockObservations(samples), series.timestampMsToMgdl)
        assertEquals(SibionicsAlgorithmSelection.ADAPTIVE_V2, series.algorithmSelection)
        assertEquals(SibionicsConstants.Variant.CHINESE, series.variant)
        assertEquals(SHORT_CODE, series.shortCode)
        assertEquals(SENSITIVITY, series.sensitivity)
    }

    @Test
    fun flaggedSampleCannotReuseThePreviousObservation() {
        // Seven consecutive jumps trigger V115G's abnormal-current guard.
        val samples = (1..28).map { index ->
            if (index <= 21) sample(index)
            else sample(index).copy(rawMmol = listOf(14f, 20f, 8f)[(index - 22) % 3])
        }
        writeJournal(samples)
        saveConfiguration()
        val replay = SibionicsAlgorithmRebuilder.replayStock(
            sensor, samples, SibionicsConstants.Variant.CHINESE, SHORT_CODE, SENSITIVITY,
        )
        assertEquals(28, replay.validSources.last().index)
        assertEquals(27, replay.sensorObservations.last()?.sensorAgeMinutes)
        val series = requireNotNull(SibionicsObservationExport.observationsForExport(context, sensor))
        assertTrue(series.timestampMsToMgdl.containsKey(sample(27).timestampMs))
        assertNull(series.timestampMsToMgdl[sample(28).timestampMs])
    }

    @Test
    fun missingVariantReturnsNull() {
        writeJournal((1..4).map(::sample))
        SibionicsRegistry.saveShortCode(context, sensor, SHORT_CODE)

        assertNull(SibionicsObservationExport.observationsForExport(context, sensor))
    }

    @Test
    fun retainedVariantAloneCannotSupplyReplayConfiguration() {
        writeJournal((1..8).map(::sample))
        SibionicsRegistry.saveVariant(context, sensor, SibionicsConstants.Variant.CHINESE)
        assertNull(SibionicsObservationExport.observationsForExport(context, sensor))
        SibionicsRegistry.saveShortCode(context, sensor, "????")
        assertNull(SibionicsObservationExport.observationsForExport(context, sensor))
    }

    @Test
    fun conflictingIndexIsRejectedBeforeFolding() {
        writeJournal((1..8).map(::sample))
        writeJournal(listOf(sample(1).copy(rawMmol = 10f)))
        saveConfiguration()
        assertNull(SibionicsObservationExport.observationsForExport(context, sensor))
    }

    @Test
    fun duplicateTimestampCannotIdentifyAnObservation() {
        writeJournal(listOf(sample(1), sample(2).copy(timestampMs = sample(1).timestampMs)))
        saveConfiguration()
        assertNull(SibionicsObservationExport.observationsForExport(context, sensor))
    }

    @Test
    fun missingJournalReturnsNull() {
        saveConfiguration()

        assertNull(SibionicsObservationExport.observationsForExport(context, sensor))
    }

    @Test
    fun nonContiguousJournalReturnsNull() {
        writeJournal(listOf(sample(1), sample(2), sample(4)))
        saveConfiguration()

        assertNull(SibionicsObservationExport.observationsForExport(context, sensor))
    }

    @Test
    fun aTornTailIsLeftUntouchedOnTheLiveJournal() {
        writeJournal((1..4).map(::sample))
        saveConfiguration()
        val journal = journalFile()
        // A torn tail written by a concurrent kill; the journal's own reader
        // would truncate it on the live file. The export must not.
        journal.appendBytes(byteArrayOf(1, 2, 3))
        val bytesBefore = journal.readBytes()

        SibionicsObservationExport.observationsForExport(context, sensor)

        assertEquals(bytesBefore.size.toLong(), journal.length())
        assertTrue(journal.readBytes().contentEquals(bytesBefore))
        assertEquals(1, journal.parentFile!!.list()!!.size)
    }

    private fun sample(index: Int) = SibionicsSourceSample(
        index = index,
        timestampMs = 1_700_000_000_000L + index * SibionicsConstants.READING_INTERVAL_MS,
        rawMmol = 8f,
        temperatureC = 34f,
        impedance = 1_000f,
        variantId = SibionicsConstants.Variant.CHINESE.ordinal,
    )

    private fun writeJournal(samples: List<SibionicsSourceSample>) {
        assertTrue(SibionicsSampleJournal(journalFile()).appendAll(samples) > 0)
    }

    private fun journalFile(): File = SibionicsSampleJournal.fileFor(context, sensor)

    private fun saveConfiguration(
        selection: SibionicsAlgorithmSelection = SibionicsAlgorithmSelection.STOCK_CALIBRATED,
    ) {
        SibionicsRegistry.saveVariant(context, sensor, SibionicsConstants.Variant.CHINESE)
        SibionicsRegistry.saveShortCode(context, sensor, SHORT_CODE)
        SibionicsRegistry.saveAlgorithmSensitivityOverride(context, sensor, SENSITIVITY)
        SibionicsRegistry.saveAlgorithmSelection(context, sensor, selection)
    }

    private fun stockObservations(samples: List<SibionicsSourceSample>): Map<Long, Float> {
        val replay = SibionicsAlgorithmContext(sensor).also {
            it.configure(
                SHORT_CODE,
                SENSITIVITY,
                SibionicsConstants.Variant.CHINESE,
                SibionicsAlgorithmSelection.STOCK,
            )
        }
        val observations = LinkedHashMap<Long, Float>()
        samples.forEach { sample ->
            val stock = replay.processStock(
                rawMmol = sample.rawMmol,
                temperatureC = sample.temperatureC,
                index = sample.index,
                mode = SibionicsAlgorithmMode.REPLAY,
            )
            val stockMgdl = stock * SibionicsConstants.MGDL_PER_MMOLL
            if (!stock.isFinite() || stock <= 0f ||
                !SibionicsConstants.isValidAlgorithmGlucoseMgdl(stockMgdl)
            ) {
                return@forEach
            }
            val observation = replay.latestSensorObservation() ?: return@forEach
            if (!observation.calibratedMmol.isFinite() || observation.calibratedMmol <= 0f) return@forEach
            observations[sample.timestampMs] = observation.calibratedMmol * SibionicsConstants.MGDL_PER_MMOLL
        }
        return observations
    }

    private companion object {
        const val SHORT_CODE = "46HU804EBJ4"
        const val SENSITIVITY = 1.4f
    }
}
