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
import tk.glucodata.Applic

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = IcanBackfillMultiSensorTests.TestApplication::class)
class IcanBackfillMultiSensorTests {
    class TestApplication : Applic() {
        override fun onCreate() = Unit
    }

    private lateinit var database: HistoryDatabase
    private lateinit var repository: HistoryRepository
    private var previousApp: Applic? = null
    private val base = 1_700_000_000_000L

    @Before
    fun setUp() {
        previousApp = Applic.app
        Applic.app = ApplicationProvider.getApplicationContext<TestApplication>()
        database = Room.inMemoryDatabaseBuilder(Applic.app, HistoryDatabase::class.java)
            .allowMainThreadQueries().build()
        repository = HistoryRepository(database)
    }

    @After
    fun tearDown() {
        if (::database.isInitialized) database.close()
        Applic.app = previousApp
    }

    private fun reading(
        serial: String,
        minute: Int,
        value: Float,
        source: String = tk.glucodata.GlucoseReadingSource.SENSOR,
    ) = HistoryReading(
        timestamp = base + minute * 60_000L,
        sensorSerial = serial,
        value = value,
        rawValue = value,
        rate = null,
        source = source,
    )

    @Test
    fun groupsEverySensorAndSkipsImportedRows() = runBlocking {
        database.historyDao().insertAll(
            listOf(
                reading("OLD-SENSOR", 0, 100f),
                reading("NEW-SENSOR", 5, 110f),
                reading(HistoryRepository.IMPORTED_SENSOR_SERIAL, 6, 120f),
            )
        )

        val bySensor = repository.storedReadingsByMinuteBySensorSince(base)

        assertEquals(setOf("OLD-SENSOR", "NEW-SENSOR"), bySensor.keys)
        assertEquals(100f, bySensor.getValue("OLD-SENSOR").values.single().value)
        assertEquals(110f, bySensor.getValue("NEW-SENSOR").values.single().value)
    }

    @Test
    fun followedAndClonedRowsAreNotDeviceBackfill() = runBlocking {
        val source = tk.glucodata.GlucoseReadingSource
        database.historyDao().insertAll(
            listOf(
                reading("OWN-SENSOR", 0, 100f),
                reading("OWN-SENSOR", 3, 105f, source.NIGHTSCOUT),
                reading("NS-FOLLOW", 1, 110f, source.NIGHTSCOUT),
                reading("API-FOLLOW", 2, 120f, source.API),
                reading("MQ-FOLLOW", 4, 130f, source.MQ_FOLLOWER),
                reading("LUMI-FOLLOW", 5, 140f, source.LUMIFLEX_FOLLOWER),
                reading("CLONE-SENSOR", 7, 150f, source.CLONE),
                reading(HistoryRepository.IMPORTED_SENSOR_SERIAL, 8, 160f, source.IMPORT),
            )
        )

        val bySensor = repository.storedReadingsByMinuteBySensorSince(base)

        assertEquals(setOf("OWN-SENSOR"), bySensor.keys)
        assertEquals(listOf(100f), bySensor.getValue("OWN-SENSOR").values.map { it.value })
    }
}
