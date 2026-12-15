package tk.glucodata.drivers.ottai

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OttaiCorrectionPersistenceWiringTests {

    @Test
    fun provisionalCorrectionUsesAtomicRetimeWithoutAUserDeletion() {
        val manager = source("Common/src/main/java/tk/glucodata/drivers/ottai/OttaiBleManager.kt")
        val storage = manager.substringAfter("private fun storeDecodedReadings(")
            .substringBefore("private fun mirrorHistoryIntoNative(")
        val repository = source("Common/src/mobile/java/tk/glucodata/data/HistoryRepository.kt")
        val replacement = repository.substringAfter("suspend fun replaceProvisionalHistory(")
            .substringBefore("private suspend fun voidRecordsOfDisplacedSensorHistory")

        assertTrue(manager.contains("replaceProvisionalHistoryAsync("))
        assertTrue(manager.contains("correctsProvisionalHistory = currentDecision.replacesProvisionalTail || provisionalAnchorShifted"))
        assertFalse(storage.contains("deleteReadingsForSensorAfter"))
        assertTrue(replacement.contains("deleteSensorReadingsAtTimestamps("))
        // No deletion is invented for the discarded minutes, but a user's own tombstone moves
        // with its sample instead of being dropped or left to suppress a neighbour.
        assertTrue(replacement.contains("oldTimestamp in deletedProvisional"))
        assertTrue(replacement.contains("deleteTombstonesAtTimestamp("))
        assertTrue(replacement.indexOf("deleteTombstonesAtTimestamp(") < replacement.indexOf("insertDeletedReadings("))
    }

    @Test
    fun provisionalRetimeTakesItsPlaceInTheBatchWriterOrder() {
        val repository = source("Common/src/mobile/java/tk/glucodata/data/HistoryRepository.kt")
        val replacement = repository.substringAfter("suspend fun replaceProvisionalHistory(")
            .substringBefore("private suspend fun voidRecordsOfDisplacedSensorHistory")

        val ticket = replacement.indexOf("batchWriter.ticket()")
        val exclusive = replacement.indexOf("batchWriter.exclusive")
        val transaction = replacement.indexOf("database.withTransaction")
        val supersede = replacement.indexOf("batchWriter.supersede(")
        val discard = replacement.indexOf("batchWriter.discard(")
        assertTrue("ticket before exclusive", ticket >= 0 && ticket < exclusive)
        assertTrue("exclusive before the transaction", exclusive < transaction)
        assertTrue("supersede and discard after the transaction", transaction < supersede && supersede < discard)
    }

    @Test
    fun repairRetimesTheWholeProvisionalBatchAndAddsTheNewerLiveRecord() {
        val minute = 60_000L
        val oldTail = 1_800_120_000_000L
        val repair = buildOttaiProvisionalHistoryRepair(
            provisional = listOf(
                OttaiProvisionalHistoryPoint(40, oldTail - 2 * minute, 100f),
                OttaiProvisionalHistoryPoint(41, oldTail - minute, 101f),
            ),
            correctedDataNo = 42,
            provisionalTimestampMs = oldTail,
            correctedTimestampMs = oldTail - minute,
            correctedMgdl = 103f,
        )!!

        assertArrayEquals(
            longArrayOf(oldTail - 2 * minute, oldTail - minute, oldTail),
            repair.provisionalTimestamps,
        )
        assertArrayEquals(
            longArrayOf(oldTail - 3 * minute, oldTail - 2 * minute, oldTail - minute),
            repair.correctedTimestamps,
        )
        assertArrayEquals(floatArrayOf(100f, 101f, 103f), repair.valuesMgdl, 0f)
        assertArrayEquals(intArrayOf(40, 41, 42), repair.dataNos)
    }

    @Test
    fun deferredNativeReconciliationRunsFromRoomCompletion() {
        val manager = source("Common/src/main/java/tk/glucodata/drivers/ottai/OttaiBleManager.kt")
        val storage = manager.substringAfter("private fun storeDecodedReadings(")
            .substringBefore("private fun mirrorHistoryIntoNative(")

        assertTrue(storage.contains("storeSensorHistoryBatchWithCompletionAsync("))
        assertTrue(storage.contains("onProvisionalHistoryWriteFinished(id, stored)"))
        assertTrue(manager.contains("requestNativeReconcileAfterRoomWrite(id)"))
    }

    @Test
    fun repositoryCompletionRunsAfterTheRequestedRoomOperation() {
        val repository = source("Common/src/mobile/java/tk/glucodata/data/HistoryRepository.kt")
        val batch = repository.substringAfter("fun storeHistoryBatchWithCompletionAsync(")
            .substringBefore("fun storeHistoryBatchWithSourceAsync(")
        val replacement = repository.substringAfter("fun replaceProvisionalHistoryAsync(")
            .substringBefore("fun storeHistoryBatchWithSourceAsync(")

        assertTrue(batch.indexOf("storeHistoryBatchWithSourceBlocking(") in 0 until batch.indexOf("completion.complete(stored)"))
        assertTrue(replacement.indexOf("HistoryRepository().replaceProvisionalHistory(") in
            0 until replacement.lastIndexOf("completion.complete(stored)"))
    }

    @Test
    fun publicationWatermarkDoesNotCommitOnGattCallback() {
        val registry = source("Common/src/main/java/tk/glucodata/drivers/ottai/OttaiRegistry.kt")
        val save = registry.substringAfter("fun saveLastPublishedGlucoseAtMs")
            .substringBefore("The sensor's learned BLE record layout")

        assertTrue(save.contains(".apply()"))
        assertFalse(save.contains(".commit()"))
    }

    private fun source(relative: String): String {
        var dir = File(System.getProperty("user.dir") ?: ".")
        repeat(8) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile ?: return@repeat
        }
        error("Could not locate $relative")
    }
}
