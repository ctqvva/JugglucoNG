package tk.glucodata.data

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
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import tk.glucodata.Applic
import tk.glucodata.Natives
import tk.glucodata.SensorIdentity

/** Lets Notify's static initializer link when the repository requests a UI refresh. */
@Implements(value = Natives::class, callThroughByDefault = false)
class ProvisionalHistoryNatives {
    companion object {
        @JvmStatic
        @Implementation
        fun __staticInitializer__() {}

        @JvmStatic
        @Implementation
        fun getSoundType(): Int = 0
    }
}

/**
 * The provisional-anchor retime is an internal correction, but a reading the user deleted must
 * stay deleted: its tombstone follows the sample to the corrected minute and must not suppress
 * the neighbour that moves onto the vacated one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = DeleteReadingUndoTests.TestApplication::class,
    shadows = [ProvisionalHistoryNatives::class],
)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ProvisionalHistoryReplacementTests {
    private lateinit var database: HistoryDatabase
    private lateinit var repository: HistoryRepository
    private lateinit var dao: HistoryDao
    private var previousApp: Applic? = null
    private val serial = "X-000000TEST"
    private val base = 1_700_000_040_000L
    private val minute = 60_000L

    @Before
    fun setUp() {
        previousApp = Applic.app
        Applic.app = ApplicationProvider.getApplicationContext<DeleteReadingUndoTests.TestApplication>()
        SensorIdentity.invalidateCaches()
        database = Room.inMemoryDatabaseBuilder(Applic.app, HistoryDatabase::class.java)
            .allowMainThreadQueries().build()
        repository = HistoryRepository(database)
        dao = database.historyDao()
        HistoryRepository.resetTimestampIndexForTests()
    }

    @After
    fun tearDown() {
        if (::database.isInitialized) database.close()
        HistoryRepository.resetTimestampIndexForTests()
        Applic.app = previousApp
        SensorIdentity.invalidateCaches()
    }

    private fun row(timestamp: Long, value: Float) = HistoryReading(
        timestamp = timestamp,
        sensorSerial = serial,
        value = value,
        rawValue = value - 1f,
        rate = null,
        firstStoredAt = base,
    )

    @Test
    fun userDeletedProvisionalSampleStaysDeletedAtItsCorrectedMinute() = runBlocking {
        dao.insertAll(listOf(row(base, 100f)))
        dao.insertDeletedReadings(listOf(DeletedHistoryReading(base, serial, deletedAt = 1L)))

        assertTrue(
            repository.replaceProvisionalHistory(
                serial,
                longArrayOf(base),
                longArrayOf(base + 2 * minute),
                floatArrayOf(101f),
                floatArrayOf(0f),
            ),
        )

        assertTrue(
            dao.getSensorReadingsAtTimestamps(serial, listOf(base, base + 2 * minute)).isEmpty(),
        )
        assertEquals(
            setOf(base + 2 * minute),
            dao.getDeletedTimestampsForSensor(serial, listOf(base, base + 2 * minute)).toSet(),
        )
    }

    @Test
    fun neighbourMovesOntoADeletedProvisionalMinute() = runBlocking {
        dao.insertAll(listOf(row(base, 100f), row(base + minute, 101f)))
        dao.insertDeletedReadings(listOf(DeletedHistoryReading(base, serial, deletedAt = 1L)))

        assertTrue(
            repository.replaceProvisionalHistory(
                serial,
                longArrayOf(base, base + minute),
                longArrayOf(base + 2 * minute, base),
                floatArrayOf(102f, 101f),
                floatArrayOf(0f, 0f),
            ),
        )

        val rows = dao.getSensorReadingsAtTimestamps(serial, listOf(base, base + minute, base + 2 * minute))
        assertEquals(listOf(base), rows.map { it.timestamp })
        assertEquals(101f, rows.single().value)
        assertEquals(
            setOf(base + 2 * minute),
            dao.getDeletedTimestampsForSensor(serial, listOf(base, base + minute, base + 2 * minute)).toSet(),
        )
    }
}
