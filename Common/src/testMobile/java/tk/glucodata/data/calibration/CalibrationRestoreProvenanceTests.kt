package tk.glucodata.data.calibration

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.data.ExportPackageExporter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class CalibrationRestoreProvenanceTests {
    private val now = 1_700_000_000_000L
    private val sensor = "SENSOR-A"

    private fun restored(id: Int, entryId: Long) = CalibrationEntity(
        id = id,
        timestamp = now - 10 * 60_000L,
        sensorId = sensor,
        sensorValue = 100f,
        sensorValueRaw = 96f,
        userValue = 112f,
        journalEntryId = entryId,
        valueUnit = 0,
    )

    @Test
    fun aCalibrationRestoredWithoutItsJournalSurvivesTheNextSync() {
        // Calibrations-only restore: the package has the derived point but
        // not its finger stick. Detaching the missing link at import keeps
        // the point standalone, so reconciliation does not read the absent
        // journal entry as a deletion.
        val point = restored(id = 3, entryId = 42L)
        val detached = ExportPackageExporter
            .detachCalibrationsFromMissingJournalEntries(listOf(point), emptySet())
        // The journal point fitted both lanes; detaching only the link
        // would leave an auto-only manual point and lose the raw
        // correction, so it is restored as one standalone row per lane.
        assertEquals(2, detached.size)
        assertTrue(detached.all { it.journalEntryId == null })
        assertEquals(setOf(false, true), detached.map { it.isRawMode }.toSet())
        assertTrue(detached.any { CalibrationManager.matchesMode(it, isRawMode = false) })
        assertTrue(detached.any { CalibrationManager.matchesMode(it, isRawMode = true) })

        val result = JournalCalibrationPolicy.plan(
            entries = emptyList(),
            history = emptyList(),
            existing = detached,
            sensorId = sensor,
            isMmol = false,
            nowMillis = now,
            matchesSensor = { a, b -> a == b },
            dismissedTimestamps = emptySet(),
        )
        assertTrue(result.isEmpty)
    }

    @Test
    fun restoredCalibrationOnlyKeepsLinksRestoredFromTheSamePackage() {
        // A calibrations-only restore from another installation: local
        // entry 42 exists there too, but it is an unrelated stick that was
        // not in the package, so the link must not survive. Entry 43 was
        // restored from the same package, so its link stays.
        val rows = ExportPackageExporter.detachCalibrationsFromMissingJournalEntries(
            listOf(restored(id = 3, entryId = 42L), restored(id = 4, entryId = 43L)),
            restoredJournalEntryIds = setOf(43L),
        )

        assertEquals(listOf(43L), rows.mapNotNull { it.journalEntryId })
        assertEquals(2, rows.count { it.journalEntryId == null })
        assertEquals(
            setOf(false, true),
            rows.filter { it.journalEntryId == null }.map { it.isRawMode }.toSet(),
        )
    }

    @Test
    fun restoringTheSameCalibrationOnlyPackageTwiceDoesNotDoubleTheCorrection() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            CalibrationDatabase::class.java,
        ).allowMainThreadQueries().build()
        try {
            val dao = database.calibrationDao()
            // The package parser supplies no database id, so each restore
            // presents the same derived point as a fresh row.
            val packageRows = listOf(restored(id = 0, entryId = 42L))

            assertEquals(
                2,
                ExportPackageExporter.importCalibrationRows(database, packageRows, emptySet()),
            )
            var stored = dao.getAllSync()
            assertEquals(2, stored.size)
            assertEquals(1, stored.count { it.isEnabled && CalibrationManager.matchesMode(it, false) })
            assertEquals(1, stored.count { it.isEnabled && CalibrationManager.matchesMode(it, true) })

            // The user disables the auto-lane point between restores. The
            // second restore must neither re-enable it nor add an enabled
            // twin beside it.
            val autoPoint = stored.single { !it.isRawMode }
            dao.update(autoPoint.copy(isEnabled = false))

            assertEquals(
                0,
                ExportPackageExporter.importCalibrationRows(database, packageRows, emptySet()),
            )
            stored = dao.getAllSync()
            assertEquals(2, stored.size)
            assertEquals(0, stored.count { it.isEnabled && CalibrationManager.matchesMode(it, false) })
            assertEquals(1, stored.count { it.isEnabled && CalibrationManager.matchesMode(it, true) })
        } finally {
            database.close()
        }
    }

    @Test
    fun repeatSafeRestoreKeepsDistinctIdenticalCorrections() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            CalibrationDatabase::class.java,
        ).allowMainThreadQueries().build()
        try {
            val dao = database.calibrationDao()
            // Two distinct derived corrections that happen to carry the
            // same values: matching by count restores both pairs, and a
            // repeated restore adds neither again.
            val packageRows = listOf(
                restored(id = 0, entryId = 42L),
                restored(id = 0, entryId = 43L),
            )

            assertEquals(
                4,
                ExportPackageExporter.importCalibrationRows(database, packageRows, emptySet()),
            )
            assertEquals(4, dao.getAllSync().size)
            assertEquals(
                0,
                ExportPackageExporter.importCalibrationRows(database, packageRows, emptySet()),
            )
            assertEquals(4, dao.getAllSync().size)
        } finally {
            database.close()
        }
    }
}
