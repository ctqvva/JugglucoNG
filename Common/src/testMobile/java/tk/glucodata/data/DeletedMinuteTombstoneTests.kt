package tk.glucodata.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.Applic
import tk.glucodata.SensorIdentity

/** Which tombstones a driver that re-reads its history counts as a deleted minute. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = DeletedMinuteTombstoneTests.TestApplication::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class DeletedMinuteTombstoneTests {
    class TestApplication : Applic() {
        override fun onCreate() = Unit
    }

    private lateinit var database: HistoryDatabase
    private lateinit var repository: HistoryRepository
    private var previousApp: Applic? = null
    private val serial = "X-000000TOMB"
    private val deletedAt = 1_700_000_040_000L

    @Before
    fun setUp() {
        previousApp = Applic.app
        Applic.app = ApplicationProvider.getApplicationContext<TestApplication>()
        SensorIdentity.invalidateCaches()
        database = Room.inMemoryDatabaseBuilder(Applic.app, HistoryDatabase::class.java)
            .allowMainThreadQueries().build()
        repository = HistoryRepository(database)
        HistoryRepository.resetTimestampIndexForTests()
    }

    @After
    fun tearDown() {
        if (::database.isInitialized) database.close()
        HistoryRepository.resetTimestampIndexForTests()
        Applic.app = previousApp
        SensorIdentity.invalidateCaches()
    }

    @Test
    fun aTombstoneDatedAfterItsOwnDeletionDoesNotCoverItsMinute() = runBlocking {
        val seen = deletedAt - 5 * 60_000L
        val justStored = deletedAt + 60_000L
        // Clear history over a row a dating fault had put three hours ahead.
        val future = deletedAt + 3 * 3_600_000L
        database.historyDao().insertDeletedReadings(listOf(seen, justStored, justStored + 1, future)
            .map { DeletedHistoryReading(it, serial, deletedAt) })
        val counted = repository.getDeletedHistoryTimestampsForSensor(serial, seen, future + 60_000L)
        assertEquals(listOf(seen, justStored), counted.sorted())
    }
}
