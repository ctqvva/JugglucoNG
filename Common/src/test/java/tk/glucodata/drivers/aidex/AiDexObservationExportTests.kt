package tk.glucodata.drivers.aidex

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
@Config(sdk = [34], application = AiDexObservationExportTests.TestApplication::class)
class AiDexObservationExportTests {
    class TestApplication : Applic() {
        override fun onCreate() {}
    }

    private val sensor = "X-test"
    private val start = 1_790_000_000_000L
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "aidex-managed").deleteRecursively()
    }

    private fun sample(minute: Int, factory: Float = 100f) =
        AiDexSourceSample(start + minute * 60_000L, start, factory, 80f, Float.NaN, AiDexSourceSample.LIVE)

    private fun writeJournal(vararg samples: AiDexSourceSample) {
        AiDexSampleJournal(AiDexSourceJournalBackup.file(context.filesDir, sensor)).appendAll(samples.toList())
    }

    @Test
    fun journalSamplesMapEachMinuteToItsFactoryValue() {
        writeJournal(sample(0, 101f), sample(1, 102f), sample(3, 103f))

        val series = requireNotNull(AiDexObservationExport.observationsForExport(context, sensor))

        assertEquals(
            mapOf(
                start / 60_000L to 101f,
                start / 60_000L + 1 to 102f,
                start / 60_000L + 3 to 103f,
            ),
            series.minuteToFactoryMgDl,
        )
    }

    @Test
    fun missingJournalYieldsNull() {
        assertNull(AiDexObservationExport.observationsForExport(context, sensor))
    }

    @Test
    fun aTornTailIsLeftUntouchedOnTheLiveJournal() {
        writeJournal(sample(0, 101f), sample(1, 102f))
        val journal = AiDexSourceJournalBackup.file(context.filesDir, sensor)
        // A torn tail written by a concurrent kill; the journal's own reader
        // would truncate or quarantine the live file. The export must not.
        journal.appendBytes(byteArrayOf(9, 9, 9))
        val bytesBefore = journal.readBytes()

        AiDexObservationExport.observationsForExport(context, sensor)

        assertTrue(journal.readBytes().contentEquals(bytesBefore))
        assertEquals(1, journal.parentFile!!.list()!!.size)
    }

    @Test
    fun corruptJournalIsNeitherQuarantinedNorCopied() {
        writeJournal(sample(0, 101f))
        val journal = AiDexSourceJournalBackup.file(context.filesDir, sensor)
        // A full corrupt record would trigger recovery in the operational reader.
        journal.appendBytes(ByteArray(journal.length().toInt()) { 0x7f })
        val bytesBefore = journal.readBytes()

        assertNull(AiDexObservationExport.observationsForExport(context, sensor))

        assertTrue(journal.readBytes().contentEquals(bytesBefore))
        assertEquals(1, journal.parentFile!!.list()!!.size)
        assertTrue(
            context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("aidex-obs") },
        )
    }

    @Test
    fun conflictingSessionsOmitOnlyTheAmbiguousMinute() {
        writeJournal(sample(0), sample(1))
        writeJournal(sample(0, 110f).copy(sessionStartMs = start - 60_000L))
        val series = requireNotNull(AiDexObservationExport.observationsForExport(context, sensor))
        assertEquals(mapOf(start / 60_000L + 1 to 100f), series.minuteToFactoryMgDl)
    }

    @Test
    fun duplicateMinuteKeepsTheLastSample() {
        assertEquals(
            mapOf(start / 60_000L to 120f),
            AiDexObservationExport.seriesOf(listOf(sample(0, 110f), sample(0, 120f))),
        )
    }

    @Test
    fun invalidFactoryValueOmitsOnlyItsMinute() {
        assertEquals(
            mapOf(start / 60_000L to 100f, start / 60_000L + 3 to 104f),
            AiDexObservationExport.seriesOf(
                listOf(sample(0, 100f), sample(1, Float.NaN), sample(2, 0f), sample(3, 104f)),
            ),
        )
    }
}
