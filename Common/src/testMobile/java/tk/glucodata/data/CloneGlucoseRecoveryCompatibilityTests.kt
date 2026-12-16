package tk.glucodata.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.CloneRecoveryDirection
import tk.glucodata.CloneRecoveryMode
import tk.glucodata.CloneRecoveryPackageIO
import tk.glucodata.GlucoseReadingSource

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class CloneGlucoseRecoveryCompatibilityTests {
    @Test
    fun aMixedHistoryPackageIsReadableByNumericOnlyV1Peers() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, HistoryDatabase::class.java).build()
        try {
            val owner = ReadingDisplay(60_000L, "sensor", ReadingDisplay.RELEASED, 1, 42L, 120_000L)
            // More than one export page of non-numeric markers must not hide a later value.
            val owners = (1..501).map { owner.copy(timestamp = it * 60_000L) }
            val covered = owner.copy(timestamp = 502 * 60_000L, displayMgdl = ReadingDisplay.COVERED)
            val display = owner.copy(timestamp = 503 * 60_000L, displayMgdl = 121f)
            val dao = database.readingDisplayDao()
            dao.sealAll(owners + covered + display)
            val raw = HistoryReading(
                timestamp = owner.timestamp,
                sensorSerial = owner.sensorSerial,
                value = 105f,
                rawValue = 104f,
                rate = null,
                source = GlucoseReadingSource.SENSOR,
                firstStoredAt = owner.recordedAt,
            )
            database.historyDao().insert(raw)

            val file = File.createTempFile("clone-v1-", ".gz", context.cacheDir)
            try {
                for (direction in CloneRecoveryDirection.entries) {
                    val manifest = CloneHistoryRecoveryStore(database).createPackage(
                        file,
                        direction,
                        CloneRecoveryMode.ONLY_MISSING,
                    )
                    assertEquals(1, manifest.protocolVersion)
                    assertEquals(1L, manifest.recordCounts[CloneGlucoseRecoveryRecords.READING])
                    assertEquals(1L, manifest.recordCounts[CloneGlucoseRecoveryRecords.DISPLAY])
                    val readings = mutableListOf<HistoryReading>()
                    val displays = mutableListOf<ReadingDisplay>()
                    val validate = CloneGlucoseRecoveryRecords.orderedValidator()
                    CloneRecoveryPackageIO.visitValidated(file, manifest, recordValidator = { record ->
                        if (record.type == CloneGlucoseRecoveryRecords.DISPLAY) {
                            // The pre-#1147 decoder requires a positive finite JSON number.
                            val value = (record.payload.get("displayMgdl") as? Number)?.toFloat()
                            require(value != null && value.isFinite() && value > 0f)
                        }
                        validate(record)
                    }) { record ->
                        when (record.type) {
                            CloneGlucoseRecoveryRecords.READING ->
                                readings += CloneGlucoseRecoveryRecords.decodeReading(record.payload)
                            CloneGlucoseRecoveryRecords.DISPLAY ->
                                displays += CloneGlucoseRecoveryRecords.decodeDisplay(record.payload)
                            else -> error("Unexpected record type: ${record.type}")
                        }
                    }
                    assertEquals(listOf(raw), readings)
                    assertEquals(listOf(display), displays)
                }
                assertEquals(owners + display, dao.getAllSince(owner.timestamp))
            } finally {
                file.delete()
            }
        } finally {
            database.close()
        }
    }
}
