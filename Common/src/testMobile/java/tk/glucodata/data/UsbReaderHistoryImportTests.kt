package tk.glucodata.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.Applic
import tk.glucodata.GlucoseReadingSource

@RunWith(RobolectricTestRunner::class)
@Config(application = UsbReaderHistoryImportTests.TestApplication::class, sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class UsbReaderHistoryImportTests {
    class TestApplication : Applic() {
        override fun onCreate() = Unit
    }

    private lateinit var database: HistoryDatabase
    private lateinit var repository: HistoryRepository
    private var previousApp: Applic? = null
    private val serial = HistoryRepository.IMPORTED_SENSOR_SERIAL
    private val base = 1_700_000_040_000L
    private fun at(minute: Int) = base + minute * 60_000L

    @Before
    fun setUp() {
        previousApp = Applic.app
        val context = ApplicationProvider.getApplicationContext<Context>()
        Applic.app = context as TestApplication
        database = Room.inMemoryDatabaseBuilder(context, HistoryDatabase::class.java).allowMainThreadQueries().build()
        repository = HistoryRepository(database)
    }

    @After
    fun tearDown() {
        database.close()
        Applic.app = previousApp
    }

    @Test
    fun stalePreviewPreservesExistingCsvRowsAndNewDeletionTombstones() = runBlocking {
        val dao = database.historyDao()
        val preview = listOf(at(0) to 190, at(1) to 191, at(2) to 192)
        dao.insert(HistoryReading(
            timestamp = at(0), sensorSerial = serial, value = 110f, rawValue = 110f, rate = null,
            source = GlucoseReadingSource.IMPORT, firstStoredAt = at(3),
        ))
        dao.insertDeletedReadings(listOf(DeletedHistoryReading(at(1), serial, at(3))))

        assertEquals(1, repository.insertMissingImportedReadings(preview))
        assertEquals(0, repository.insertMissingImportedReadings(preview))
        val rows = dao.getReadingsSinceForSensor(serial, base)
        assertEquals(listOf(at(0) to 110f, at(2) to 192f), rows.map { it.timestamp to it.value })
        assertEquals(at(3), rows.first().firstStoredAt)
        assertEquals(listOf(at(1)), dao.getDeletedTimestampsForSensor(serial, listOf(at(1))))
    }

    @Test
    fun writeFailureRollsBackTheBatchAndCanBeRetried() = runBlocking {
        val db = database.openHelper.writableDatabase
        db.execSQL("""
            CREATE TRIGGER reject_test_batch BEFORE INSERT ON history_readings
            WHEN NEW.timestamp = ${at(1)}
            BEGIN SELECT RAISE(ABORT, 'test write failed'); END
        """.trimIndent())
        val preview = listOf(at(0) to 100, at(1) to 110)
        assertTrue(runCatching { repository.insertMissingImportedReadings(preview) }.isFailure)
        assertTrue(database.historyDao().getReadingsSinceForSensor(serial, base).isEmpty())
        db.execSQL("DROP TRIGGER reject_test_batch")
        assertEquals(2, repository.insertMissingImportedReadings(preview))
    }
}
