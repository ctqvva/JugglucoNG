package tk.glucodata.drivers.icanhealth

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import androidx.room.Room
import java.lang.reflect.Proxy
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import tk.glucodata.Applic
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.HistoryReplaceOutcome
import tk.glucodata.HistoryRepositoryBridge
import tk.glucodata.HistorySyncBridge
import tk.glucodata.HistorySyncBridgeAccess
import tk.glucodata.SuperGattCallback
import tk.glucodata.data.HistoryDatabase
import tk.glucodata.data.HistoryReading
import tk.glucodata.data.HistoryRepository

/** RACP completion, reconnect and retry through the real manager, with Room refusing writes on demand. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ICanRebindApplication::class,
    shadows = [ICanRebindNatives::class, ICanHistoryGatt::class])
class ICanHealthHistoryPersistenceTests {
    private val sensor = "7BF00099C663AABB"
    private val runningSequence = 480
    private val startMs = System.currentTimeMillis() - 60L * 60_000L
    private lateinit var context: Applic
    private lateinit var manager: ICanHealthBleManager
    private lateinit var gatt: BluetoothGatt
    private lateinit var racp: BluetoothGattCharacteristic
    private lateinit var handler: Handler
    private lateinit var historyWorker: Handler
    private var oldHistoryBridge: Any? = null
    private var oldSyncBridge: Any? = null

    private var roomFails = true
    private var writes = 0
    private var replacements = 0
    private var nativeMerges = 0
    private var roomReadable = true
    private var deletedByUser = false
    private val deletedMinutes = mutableSetOf<Long>()
    private val rows = sortedMapOf<Long, Float>()
    private val writtenTo = ArrayList<Any?>()
    private var duringWrite: () -> Unit = {}
    private var duringCoverageRead: () -> Unit = {}
    private var roomWriter: ((LongArray, FloatArray) -> LongArray)? = null

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication() as Applic
        Applic.app = context
        prefs().edit().clear()
            .putInt(ICanHealthConstants.PREF_HISTORY_TZ_REPAIR_PREFIX + sensor,
                ICanHealthConstants.HISTORY_TIMEZONE_REPAIR_GENERATION)
            .commit()
        oldHistoryBridge = bridgeField(HistoryRepositoryAccess::class.java).get(HistoryRepositoryAccess)
        oldSyncBridge = bridgeField(HistorySyncBridgeAccess::class.java).get(HistorySyncBridgeAccess)
        HistoryRepositoryAccess.register(proxy(HistoryRepositoryBridge::class.java) { name, args ->
            when (name) {
                "storeMissingHistoryBatchBlocking" -> {
                    writes++
                    writtenTo += args[0]
                    duringWrite()
                    if (roomFails) null else {
                        val timestamps = args[1] as LongArray
                        val values = args[2] as FloatArray
                        roomWriter?.invoke(timestamps, values) ?: timestamps.indices.filter { index ->
                            rows.keys.none { it / 60_000L == timestamps[index] / 60_000L }
                        }.map { index ->
                            timestamps[index].also { rows[it] = values[index] }
                        }.toLongArray()
                    }
                }
                "replaceHistoryIntervalsBlocking" -> {
                    replacements++
                    if (roomFails) {
                        HistoryReplaceOutcome.FAILED
                    } else {
                        val timestamps = args[1] as LongArray
                        val values = args[2] as FloatArray
                        @Suppress("UNCHECKED_CAST")
                        val intervals = args[4] as List<LongRange>
                        intervals.forEach { rows.subMap(it.first, it.last + 1L).clear() }
                        timestamps.indices.forEach { rows[timestamps[it]] = values[it] }
                        HistoryReplaceOutcome.REPLACED
                    }
                }
                "getHistoryForNotificationForSensor" -> emptyList<tk.glucodata.GlucosePoint>()
                "getLatestTimestampForSensorBlocking" -> rows.keys.lastOrNull() ?: 0L
                "getHistoryTimestampsForSensorBlocking" -> {
                    duringCoverageRead()
                    if (roomReadable) rows.keys.filter { it in (args[1] as Long)..(args[2] as Long) }.toLongArray()
                    else null
                }
                "getDeletedHistoryTimestampsForSensorBlocking" -> deletedMinutes.toLongArray()
                "isMinuteDeletedByUserBlocking" -> deletedByUser
                else -> null
            }
        })
        HistorySyncBridgeAccess.register(proxy(HistorySyncBridge::class.java) { name, _ ->
            if (name == "mergeFullSyncForSensor") nativeMerges++
            null
        })
        manager = ICanHealthBleManager(sensor, 0L)
        handler = get("handler") as Handler
        shadowOf(handler.looper).pause()
        historyWorker = get("historyWorker") as Handler
        shadowOf(historyWorker.looper).pause()
        racp = BluetoothGattCharacteristic(ICanHealthConstants.RACP, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
        connect()
    }

    @After fun tearDown() {
        manager.destroy()
        bridgeField(HistoryRepositoryAccess::class.java).set(HistoryRepositoryAccess, oldHistoryBridge)
        bridgeField(HistorySyncBridgeAccess::class.java).set(HistorySyncBridgeAccess, oldSyncBridge)
    }

    @Test fun aFailedRoomWriteMovesNeitherTheCounterNorTheCoveredEdge() {
        transfer(3, 6, 9)
        assertEquals(1, writes)
        assertEquals(0, get("glucoseHistoryImportedRecordCount"))
        assertEquals(-1, get("persistedCoveredSequence"))
        assertEquals(-1, prefs().getInt(ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX + sensor, -1))
        assertTrue(unsaved())
        assertEquals("the native merge is skipped for this sensor and cannot stand in", 0, nativeMerges)
        assertEquals(ICanHealthBleManager.Phase.STREAMING, manager.phase)
    }

    @Test fun aStoredBatchMovesBoth() {
        roomFails = false
        transfer(3, 6, 9)
        assertEquals(3, get("glucoseHistoryImportedRecordCount"))
        assertEquals(9, prefs().getInt(ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX + sensor, -1))
        assertEquals(listOf(3, 6, 9).map(::timeOf), rows.keys.toList())
        assertFalse(unsaved())
    }

    @Test fun theBatchIsRetriedUntilRoomTakesIt() {
        transfer(3, 6, 9)
        shadowOf(historyWorker.looper).idleFor(Duration.ofSeconds(31))
        assertEquals(2, writes)
        shadowOf(historyWorker.looper).idleFor(Duration.ofSeconds(31))
        assertEquals("repeated failures back off", 2, writes)
        shadowOf(historyWorker.looper).idleFor(Duration.ofSeconds(31))
        assertEquals(3, writes)
        assertTrue(unsaved())
        assertTrue(rows.isEmpty())

        roomFails = false
        shadowOf(historyWorker.looper).idleFor(Duration.ofSeconds(121))
        assertEquals(listOf(3, 6, 9).map(::timeOf), rows.keys.toList())
        assertEquals(9, get("persistedCoveredSequence"))
        assertFalse(unsaved())
        shadowOf(historyWorker.looper).idleFor(Duration.ofHours(1))
        assertEquals("nothing left to retry", 4, writes)
    }

    @Test fun theBatchSurvivesAReconnectAndIsWrittenBeforeTheNextRequest() {
        transfer(3, 6, 9)
        disconnect()
        assertTrue(unsaved())
        // A live reading arrived meanwhile: from here on the sensor is never asked for seq 3..9 again.
        set("lastHandledLiveSequence", 15)
        roomFails = false
        connect()
        requestHistory()
        assertTrue(unsaved())
        assertTrue(radio().writes.isEmpty())
        shadowOf(historyWorker.looper).idleFor(Duration.ofSeconds(31))
        assertEquals(listOf(3, 6, 9).map(::timeOf), rows.keys.toList())
        assertFalse(unsaved())
        assertTrue(radio().writes.isEmpty())
    }

    @Test fun decodedRowsAlreadyStoredOrDeletedDontThrottleTheWholeSensor() {
        roomFails = false
        rows[timeOf(3)] = 110f
        deletedMinutes += timeOf(6)
        begin()
        receive(0L, 3, 6)
        complete()
        assertEquals(mapOf(timeOf(3) to 110f), rows)
        assertEquals(0, get("glucoseHistoryImportedRecordCount"))
        assertEquals(0L, get("historyRetryAtMs"))
    }

    @Test fun localWriteFailureBlocksTransfersWithoutThrottlingTheWholeSensor() {
        transfer(3, 6, 9)
        assertTrue(unsaved())
        assertEquals(0L, get("historyRetryAtMs"))
        requestHistory()
        assertTrue(radio().historyStarts().isEmpty())
    }

    @Test fun aLocalRetryPreservesAnExistingLiveMinute() {
        transfer(3, 6, 9)
        val live = timeOf(6) / 60_000L * 60_000L
        rows[live] = 123f
        roomFails = false
        shadowOf(historyWorker.looper).idleFor(Duration.ofSeconds(31))
        assertEquals(listOf(timeOf(3), live, timeOf(9)), rows.keys.toList())
        assertEquals(123f, rows[live])
        assertEquals(2, get("glucoseHistoryImportedRecordCount"))
        assertTrue(radio().writes.isEmpty())
    }

    @Test fun aTransferCutByADisconnectIsNotStoredAndIsRequestedAgain() {
        roomFails = false
        begin()
        receive(0L, 3, 6)
        disconnect()
        assertFalse(unsaved())
        assertEquals(0, writes)
        connect()
        requestHistory()
        assertTrue(radio().writes.isEmpty())
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(61))
        shadowOf(historyWorker.looper).idle()
        assertEquals(listOf(3), radio().historyStarts())
        receive(0L, 3, 6, 9)
        complete()
        assertEquals(listOf(3, 6, 9).map(::timeOf), rows.keys.toList())
    }

    @Test fun aSoftDisconnectKeepsTheBatchButRemovingTheSensorDropsIt() {
        transfer(3, 6, 9)
        manager.softDisconnect()
        assertTrue(unsaved())
        manager.terminateManagedSensor(false)
        assertFalse(unsaved())
        roomFails = false
        shadowOf(historyWorker.looper).idleFor(Duration.ofHours(1))
        assertTrue(rows.isEmpty())
    }

    @Test fun aRefusedTransactionalRepairIsRetriedWithoutTouchingNewerLiveRows() {
        prefs().edit().putInt(ICanHealthConstants.PREF_HISTORY_TZ_REPAIR_PREFIX + sensor, -1).commit()
        set("historyRepairTransfer", true)
        val sequences = (1..30).map { it * 3 }.toIntArray()
        val ghostMs = timeOf(4)
        rows[ghostMs] = 300f
        transfer(*sequences)

        assertEquals(1, replacements)
        assertEquals(mapOf(ghostMs to 300f), rows)
        assertEquals(0, get("glucoseHistoryImportedRecordCount"))
        assertTrue(get("historyTzRepairPending") as Boolean)
        assertTrue(unsaved())

        val liveMs = timeOf(100)
        rows[liveMs] = 120f
        roomFails = false
        shadowOf(historyWorker.looper).idleFor(Duration.ofSeconds(31))
        assertEquals(2, replacements)
        assertEquals(sequences.map(::timeOf) + liveMs, rows.keys.toList())
        assertFalse(unsaved())
        assertFalse(get("historyTzRepairPending") as Boolean)
    }

    @Test fun aMissingFrozenEdgeIsRequestedAndStoredWithItsOriginalTime() {
        roomFails = false
        val timestamp = seedFrozenEdge()
        assertEquals(runningSequence, queryCoverageOnly())
        begin()
        deliverMeasurement(runningSequence)
        assertEquals(0L, get("lastGlucoseReceiptRealtimeMs"))
        assertEquals(0L, get("latestDriverReadingTimestampMs"))
        complete()

        assertEquals(listOf(timestamp), rows.keys.toList())
        assertNull(queryCoverageOnly())
    }

    @Test fun alternatePhaseStoredOrDeletedEdgeClearsPendingCoverage() {
        val timestamp = seedFrozenEdge()
        @Suppress("UNCHECKED_CAST")
        val missing = get("missingHistory") as MutableMap<Int, Long>
        for (alternate in listOf(timestamp - 40_000L, timestamp - 68_000L, timestamp + 68_000L)) {
            set("sessionStartEpochMs", alternate - runningSequence * 60_000L)
            assertTrue(timestamp / 60_000L != alternate / 60_000L)
            for (deleted in listOf(false, true)) {
                rows.clear()
                deletedMinutes.clear()
                if (deleted) deletedMinutes += alternate else rows[alternate] = 100f
                missing[runningSequence] = timestamp
                queryCoverageOnly()
                assertTrue(runningSequence in (get("coveredHistorySequences") as Set<*>))
                assertNull(get("missingHistoryEdge"))
                assertFalse(missing.containsKey(runningSequence))
            }
        }
        // A genuinely absent slot must still be requested.
        rows.clear()
        deletedMinutes.clear()
        assertEquals(runningSequence, queryCoverageOnly())
    }

    @Test fun reacquiredPhoneKeepsPeerPhaseAndImportsOnlyTheMissingReading() {
        roomFails = false
        val edge = installEdge(runningSequence, 9)
        // The watch has synced two later records while the phone's own covered
        // sequence is still older. One came from the other timestamp phase.
        val peerPhase = edge + 180_000L + 68_000L
        val missing = edge + 360_000L
        val peerTail = edge + 540_000L
        rows[edge] = 110f
        rows[peerPhase] = 120f
        rows[peerTail] = 130f
        set("sessionStartEpochMs", edge - runningSequence * 60_000L + 68_000L)

        requestHistory()
        assertEquals(listOf(runningSequence + 6), radio().historyStarts())
        deliverSnHistory(runningSequence + 6, 678, 789)
        assertEquals(1, (get("historyImport") as ICanHealthHistoryImport).incomingCount)
        complete()
        assertEquals(listOf(edge, peerPhase, missing, peerTail), rows.keys.toList())
        assertEquals(120f, rows[peerPhase])
        assertEquals(130f, rows[peerTail])
        assertNull(queryCoverageOnly())

        // The driver must not date a genuine new reading into the future.
        // Its receipt advances with the real three-minute cadence.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(3))
        val now = System.currentTimeMillis()
        val futureHistory = manager.javaClass.getDeclaredMethod("resolveHistoryTimestampMs", Int::class.java, Long::class.java)
            .apply { isAccessible = true }
        assertNull(futureHistory.invoke(manager, runningSequence + 15, now))
        deliverMeasurement(runningSequence + 12)
        // The helper parses and encrypts the packet before the manager samples
        // its receipt clock; Robolectric can advance that clock by a millisecond.
        val receipt = get("lastGlucoseReceiptRealtimeMs") as Long
        assertTrue(receipt >= now)
        val projected = peerTail + 180_000L
        val expected = minOf(projected, receipt)
        assertEquals(expected, get("latestDriverReadingTimestampMs"))
        assertEquals(expected, get("persistedCoveredTimestampMs"))
    }

    @Test fun aStoredDeletedOrUnreadableFrozenEdgeDoesNotReopenCoverage() {
        val timestamp = seedFrozenEdge()
        rows[timestamp - 100] = 100f
        assertNull(queryCoverageOnly())
        rows.clear()
        deletedByUser = true
        assertNull(queryCoverageOnly())
        deletedByUser = false
        roomReadable = false
        assertNull(queryCoverageOnly())
    }

    @Test fun uninterruptedStreamingKeepsHistoryQuietOnAFreshSensor() {
        prefs().edit().remove(ICanHealthConstants.PREF_HISTORY_TZ_REPAIR_PREFIX + sensor).commit()
        val timestamp = installEdge(runningSequence, 0)
        rows[timestamp] = 100f
        requestHistory()
        deliverMeasurement(runningSequence)
        assertFalse(call("historyTimezoneRepairPending") as Boolean)
        assertTrue(radio().historyStarts().isEmpty())
    }

    @Test fun reconnectRequestsTheFirstMissedSlotAndStopsWhenTheGapIsStored() {
        roomFails = false
        val timestamp = installEdge(runningSequence, 9)
        rows[timestamp] = 110f
        rows[timestamp + 9 * 60_000L] = 120f
        requestHistory()
        assertEquals(listOf(483), radio().historyStarts())
        deliverMeasurement(483)
        deliverMeasurement(486)
        deliverMeasurement(489)
        complete()
        assertEquals(listOf(timestamp, timestamp + 3 * 60_000L, timestamp + 6 * 60_000L,
            timestamp + 9 * 60_000L), rows.keys.toList())
        assertEquals(120f, rows[timestamp + 9 * 60_000L])
        set("historyRetryAtMs", 0L)
        requestHistory()
        assertEquals(listOf(483), radio().historyStarts())
    }

    @Test fun aProcessRestartReconstructsAnInteriorGapFromRoom() {
        roomFails = false
        val timestamp = installEdge(runningSequence, 0)
        rows[timestamp - 9 * 60_000L] = 110f
        rows[timestamp] = 120f
        manager.destroy()
        manager = ICanHealthBleManager(sensor, 0L)
        handler = get("handler") as Handler
        shadowOf(handler.looper).pause()
        historyWorker = get("historyWorker") as Handler
        shadowOf(historyWorker.looper).pause()
        connect()
        set("currentSequenceNumber", runningSequence)
        set("sessionStartEpochMs", timestamp - runningSequence * 60_000L)
        requestHistory()
        assertEquals(listOf(474), radio().historyStarts())
        deliverMeasurement(474)
        deliverMeasurement(477)
        complete()
        assertEquals(listOf(timestamp - 9 * 60_000L, timestamp - 6 * 60_000L,
            timestamp - 3 * 60_000L, timestamp), rows.keys.toList())
    }

    @Test fun gapsDuringTransferAndCooldownSurvivePartialAndDuplicateOnlyBatches() {
        roomFails = false
        val timestamp = installEdge(runningSequence, 30)
        rows[timestamp] = 110f
        requestHistory()
        assertEquals(listOf(483), radio().historyStarts())
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(3))
        deliverMeasurement(513) // live advances while the first request is still in progress
        deliverMeasurement(483)
        complete()
        assertEquals(0L, get("historyRetryAtMs"))
        assertEquals(listOf(timestamp, timestamp + 3 * 60_000L), rows.keys.toList())

        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(9))
        deliverMeasurement(522) // a separate gap opens during the cooldown
        shadowOf(historyWorker.looper).idle()
        assertEquals(listOf(483, 486), radio().historyStarts())
        deliverMeasurement(483) // duplicate-only response cannot erase seq 486 or the second gap
        complete()
        assertEquals(Duration.ofMinutes(1).toMillis(), remainingHistorySlotCooldown(486))
        assertEquals(0L, get("historyRetryAtMs"))
        val pending = get("missingHistory") as Map<*, *>
        assertTrue(486 in pending)
        assertTrue(516 in pending)
        assertTrue(519 in pending)
        assertFalse(483 in pending)
        assertEquals(0, get("glucoseHistoryImportedRecordCount"))
    }

    @Test fun newRecentLiveGapDoesNotInheritAnOlderNoDataCooldown() {
        roomFails = false
        val oldEdge = installEdge(runningSequence, 90)
        rows[oldEdge] = 110f
        requestHistory()
        assertEquals(listOf(483), radio().historyStarts())
        complete(ICanHealthConstants.RACP_RESULT_NO_DATA)
        assertEquals(Duration.ofMinutes(30).toMillis(), remainingHistorySlotCooldown(483))
        assertEquals(0L, get("historyRetryAtMs"))

        // Establish a newer live edge without manufacturing any intervening gaps in the fixture.
        set("lastHandledLiveSequence", 570)
        set("lastHandledLiveTimestampMs", oldEdge + 90 * 60_000L)
        set("historyCoverageChecked", true)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(9))
        deliverMeasurement(579)
        assertEquals(listOf(483, 573), radio().historyStarts())
        complete(ICanHealthConstants.RACP_RESULT_NO_DATA)
        assertEquals(Duration.ofMinutes(1).toMillis(), remainingHistorySlotCooldown(573))
        assertTrue(remainingHistorySlotCooldown(483) > Duration.ofMinutes(20).toMillis())
        requestHistory()
        assertEquals(listOf(483, 573), radio().historyStarts())
    }

    @Test fun anExplicitProtocolRefusalStillThrottlesNewLiveGaps() {
        val edge = installEdge(runningSequence, 3)
        rows[edge] = 110f
        set("preferLegacyHistory", true)
        requestHistory()
        assertEquals(listOf(483), radio().historyStarts())
        complete(ICanHealthConstants.RACP_RESULT_FAILED)
        assertEquals(Duration.ofHours(1).toMillis(), remainingHistoryCooldown())

        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(3))
        deliverMeasurement(486)
        assertTrue(483 in (get("missingHistory") as Map<*, *>))
        assertEquals(listOf(483), radio().historyStarts())
        assertEquals(Duration.ofMinutes(57).toMillis(), remainingHistoryCooldown())
    }

    @Test fun firstLiveReadingDoesNotHideRequestedHistoryWhenOnlyStorageHasAnEdge() {
        val tail = requestAfterStoredTailWithoutDriverEdge()
        deliverMeasurement(492)
        assertEquals(492, get("persistedCoveredSequence"))

        deliverSnHistory(483, 832, 678, 789)
        complete()

        assertEquals((0..9 step 3).map { tail + it * 60_000L }, rows.keys.toList())
        assertEquals(110f, rows[tail])
        assertEquals(3, get("glucoseHistoryImportedRecordCount"))
    }

    @Test fun missingRangeFromStoredTailSurvivesInterruptionAndPartialRecovery() {
        val tail = requestAfterStoredTailWithoutDriverEdge()
        deliverMeasurement(492)
        deliverSnHistory(483, 832)
        val pending = get("missingHistory") as Map<*, *>
        disconnect()
        assertEquals(listOf(tail), rows.keys.toList())
        assertEquals(setOf(483, 486, 489), pending.keys)

        connect()
        set("currentSequenceNumber", 492)
        set("sessionStartEpochMs", tail - 480 * 60_000L)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(1))
        requestHistory()
        assertEquals(listOf(483), radio().historyStarts())
        deliverSnHistory(483, 832)
        complete()
        assertEquals(setOf(486, 489), pending.keys)

        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(30))
        requestHistory()
        assertEquals(listOf(483, 486), radio().historyStarts())
        deliverSnHistory(486, 678, 789)
        complete()
        assertEquals((0..9 step 3).map { tail + it * 60_000L }, rows.keys.toList())
        assertTrue(pending.isEmpty())
    }

    private fun requestAfterStoredTailWithoutDriverEdge(): Long {
        roomFails = false
        val now = System.currentTimeMillis()
        val tail = now - 12 * 60_000L
        rows[tail] = 110f
        set("currentSequenceNumber", 492)
        set("currentSequenceObservedAtMs", now)
        set("sessionStartEpochMs", tail - 480 * 60_000L)
        assertEquals(-1, get("persistedCoveredSequence"))

        requestHistory()

        assertEquals(480, get("storedHistoryTailSequence"))
        assertEquals(listOf(483), radio().historyStarts())
        return tail
    }

    @Test fun refusalKeepsTheOriginalOffsetAndCooldownAcrossReconnects() {
        val timestamp = installEdge(runningSequence, 12)
        rows[timestamp] = 110f
        requestHistory()
        assertEquals(listOf(483), radio().historyStarts())
        complete(ICanHealthConstants.RACP_RESULT_FAILED)
        assertEquals(listOf(483, 483), radio().historyStarts())
        assertEquals(listOf(0xF1, 0x01), radio().historyFamilies())
        complete(ICanHealthConstants.RACP_RESULT_FAILED)
        assertEquals(listOf(483, 483), radio().historyStarts())
        repeat(3) {
            disconnect()
            connect()
            set("currentSequenceNumber", 492)
            set("sessionStartEpochMs", timestamp - runningSequence * 60_000L)
            requestHistory()
            assertTrue(radio().historyStarts().isEmpty())
        }
        set("historyRetryAtMs", 0L)
        requestHistory()
        assertEquals(listOf(483), radio().historyStarts())
        assertEquals(listOf(0xF1), radio().historyFamilies())
        complete(ICanHealthConstants.RACP_RESULT_FAILED)
        assertEquals(listOf(483), radio().historyStarts())

        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofHours(6))
        requestHistory()
        assertEquals(listOf(483, 483), radio().historyStarts())
        complete(ICanHealthConstants.RACP_RESULT_FAILED)
        assertEquals(listOf(483, 483, 483), radio().historyStarts())
        assertEquals(listOf(0xF1, 0xF1, 0x01), radio().historyFamilies())
    }

    @Test fun aSuccessfulSameOffsetProbeSelectsLegacyAcrossReconnect() {
        val timestamp = installEdge(runningSequence, 12)
        rows[timestamp] = 110f
        requestHistory()
        complete(ICanHealthConstants.RACP_RESULT_FAILED)
        assertEquals(listOf(483, 483), radio().historyStarts())
        assertEquals(listOf(0xF1, 0x01), radio().historyFamilies())
        complete()
        disconnect()
        connect()
        set("currentSequenceNumber", 492)
        set("sessionStartEpochMs", timestamp - runningSequence * 60_000L)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(30))
        requestHistory()
        assertEquals(listOf(483), radio().historyStarts())
        assertEquals(listOf(0x01), radio().historyFamilies())
    }

    @Test fun coverageReadsRunOnTheWorkerWithoutHoldingTheCallbackLock() {
        val timestamp = installEdge(runningSequence, 12)
        rows[timestamp] = 110f
        var reads = 0
        duringCoverageRead = {
            assertFalse(Thread.holdsLock(manager))
            reads++
        }
        call("requestHistoryBackfill")
        assertEquals(0, reads)
        assertTrue(radio().historyStarts().isEmpty())
        shadowOf(historyWorker.looper).idle()
        assertTrue(reads > 0)
        assertEquals(listOf(483), radio().historyStarts())
    }

    @Test fun theInitialPullSurvivesFirstLiveDeliveryWhileCoverageIsRead() {
        val now = System.currentTimeMillis()
        set("currentSequenceNumber", runningSequence)
        set("sessionStartEpochMs", now - runningSequence * 60_000L)
        duringCoverageRead = {
            duringCoverageRead = {}
            deliverMeasurement(runningSequence)
        }
        requestHistory()
        assertTrue((get("lastGlucoseReceiptRealtimeMs") as Long) > 0L)
        assertEquals(listOf(3), radio().historyStarts())
    }

    @Test fun theInitialPullSurvivesFirstLiveAlreadyInStorageWhenTheWorkerStarts() {
        val now = System.currentTimeMillis()
        set("currentSequenceNumber", runningSequence)
        set("sessionStartEpochMs", now - runningSequence * 60_000L)
        call("requestHistoryBackfill")
        deliverMeasurement(runningSequence)
        val liveTimestamp = get("persistedCoveredTimestampMs") as Long
        assertTrue(liveTimestamp > 0L)
        rows[liveTimestamp] = 100f
        shadowOf(historyWorker.looper).idle()
        assertEquals(listOf(3), radio().historyStarts())
    }

    @Test fun aLiveReadingDuringSetupDoesNotHideTheBacklogAfterInterruptionOrRefusal() {
        val now = System.currentTimeMillis()
        val sessionStart = now - runningSequence * 60_000L
        set("currentSequenceNumber", runningSequence)
        set("sessionStartEpochMs", sessionStart)
        set("phase", ICanHealthBleManager.Phase.POST_AUTH_SETUP)
        set("gattOpActive", true)
        deliverMeasurement(runningSequence)
        rows[get("persistedCoveredTimestampMs") as Long] = 100f
        assertTrue(radio().historyStarts().isEmpty())
        set("gattOpActive", false)
        call("maybeHandleQueueDrained")
        shadowOf(historyWorker.looper).idle()
        assertEquals(listOf(3), radio().historyStarts())

        disconnect()
        connect()
        set("currentSequenceNumber", runningSequence)
        set("sessionStartEpochMs", sessionStart)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(1))
        requestHistory()
        assertEquals(listOf(3), radio().historyStarts())
        complete(ICanHealthConstants.RACP_RESULT_FAILED)
        complete(ICanHealthConstants.RACP_RESULT_FAILED)
        assertTrue(get("initialHistoryPullPending") as Boolean)

        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofHours(1))
        requestHistory()
        assertEquals(listOf(3, 3, 3), radio().historyStarts())
        complete(ICanHealthConstants.RACP_RESULT_NO_DATA)
        assertFalse(get("initialHistoryPullPending") as Boolean)
    }

    @Test fun theInitialBacklogRemainsPendingUntilTheLocalRetryStoresIt() {
        val now = System.currentTimeMillis()
        set("currentSequenceNumber", runningSequence)
        set("sessionStartEpochMs", now - runningSequence * 60_000L)
        requestHistory()
        assertEquals(listOf(3), radio().historyStarts())
        deliverSnHistory(3, 832)
        complete()
        assertTrue(get("initialHistoryPullPending") as Boolean)
        assertTrue(unsaved())
        roomFails = false
        shadowOf(historyWorker.looper).idleFor(Duration.ofSeconds(31))
        assertFalse(unsaved())
        assertFalse(get("initialHistoryPullPending") as Boolean)
        assertEquals(listOf(3), radio().historyStarts())
        assertTrue("unfilled offset from the same attempted range must be paced",
            remainingHistorySlotCooldown(6) > 0L)
    }

    @Test fun coveredSnRecordsAreSkippedBeforeStorageAndOnlyTheMissingReadingReachesRoom() {
        val minutesAhead = 12
        val timestamp = installEdge(runningSequence, minutesAhead)
        val times = (0..minutesAhead step 3).map { timestamp + it * 60_000L }
        val missing = times[2]
        for (time in times.filterNot { it == missing }) rows[time] = 115f
        roomFails = false
        val db = Room.inMemoryDatabaseBuilder(context, HistoryDatabase::class.java).allowMainThreadQueries().build()
        try {
            val repository = HistoryRepository(db)
            fun reading(time: Long, glucose: Float) = HistoryReading(
                timestamp = time, sensorSerial = sensor, value = glucose, rawValue = 0f, rate = null,
                firstStoredAt = timestamp,
            )
            runBlocking { db.historyDao().insertAll(rows.map { (time, glucose) -> reading(time, glucose) }) }
            roomWriter = { incomingTimes, incomingValues ->
                assertEquals(listOf(missing), incomingTimes.toList())
                runBlocking {
                    var stored = emptyList<HistoryReading>()
                    repository.replaceSensorBuckets(
                        sensor, incomingTimes.indices.map { reading(incomingTimes[it], incomingValues[it]) },
                        60_000L, preserveExistingBuckets = true, onStored = { stored = it },
                    )
                    stored.map { it.timestamp }.toLongArray()
                }
            }
            requestHistory()
            assertEquals(listOf(runningSequence + 6), radio().historyStarts())
            assertEquals(listOf(0xF1), radio().historyFamilies())
            deliverSnHistory(runningSequence + 6, 832, 678, 789)
            assertEquals(1, (get("historyImport") as ICanHealthHistoryImport).incomingCount)
            complete()
            val stored = runBlocking { db.historyDao().getReadingsSinceForSensor(sensor, 0L) }
            assertEquals(times, stored.map { it.timestamp })
            assertEquals(8.32f * ICanHealthConstants.MMOL_TO_MGDL, stored[2].value, 0.001f)
            assertEquals(List(4) { 115f }, stored.filterNot { it.timestamp == missing }.map { it.value })
        } finally {
            db.close()
        }
    }

    @Test fun temperatureProbeWaitsForFreshLiveIdleWindowAndNeverStartsDuringGlucoseRecovery() {
        val timestamp = installEdge(runningSequence, 0)
        set("modernHistoryAvailable", true)
        set("lastHandledLiveSequence", runningSequence)
        set("lastHandledLiveTimestampMs", timestamp)
        set("lastLiveGlucoseElapsedMs", android.os.SystemClock.elapsedRealtime())
        set("shouldRequestAuthenticatedHistoryBackfill", false)
        call("maybeRequestTemperatureHistory")
        assertTrue(radio().writes.isEmpty())

        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        set("shouldRequestAuthenticatedHistoryBackfill", true)
        call("maybeRequestTemperatureHistory")
        assertTrue(radio().writes.isEmpty())
        set("shouldRequestAuthenticatedHistoryBackfill", false)
        call("maybeRequestTemperatureHistory")
        assertEquals(1, radio().writes.size)
        assertEquals(1, radio().writes.single()[2].toInt())
        assertTrue(get("temperatureProbeActive") as Boolean)
        complete()
        assertFalse(get("temperatureProbeActive") as Boolean)
        call("maybeRequestTemperatureHistory")
        assertEquals(1, radio().writes.size)
    }

    @Test fun temperatureStoreDoesNotResolveShortAliasBySidecarContents() {
        val now = System.currentTimeMillis()
        val sample = ICanTemperatureStore.Sample(now, 34.5f)
        ICanTemperatureStore.append(context, sensor, listOf(sample))
        assertEquals(listOf(sample), ICanTemperatureStore.load(context, sensor))
        val alias = ICanHealthConstants.nativeShortSensorAlias(sensor)!!
        assertTrue(ICanTemperatureStore.load(context, alias).isEmpty())
    }

    @Test fun aNewLiveGapAfterACompletedCatchUpIsRequestedImmediately() {
        roomFails = false
        val now = System.currentTimeMillis()
        // Place 480..492 cleanly in the past so distinct sequences land on distinct minutes without
        // colliding with Robolectric's non-advancing System.currentTimeMillis().
        val sessionStart = now - (runningSequence + 12) * 60_000L
        val edgeTime = sessionStart + runningSequence * 60_000L
        rows[edgeTime] = 110f
        prefs().edit()
            .putInt(ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX + sensor, runningSequence)
            .putLong(ICanHealthConstants.PREF_HISTORY_EDGE_TIMESTAMP_PREFIX + sensor, edgeTime)
            .commit()
        manager.javaClass.getDeclaredMethod("loadPersistedCoveredEdge", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(manager, true)
        set("currentSequenceNumber", runningSequence + 3)
        set("currentSequenceObservedAtMs", now)
        set("sessionStartEpochMs", sessionStart)

        // Recover seq 483 cleanly — all known missing history is now satisfied.
        requestHistory()
        assertEquals(listOf(483), radio().historyStarts())
        deliverSnHistory(483, 832)
        complete()
        assertEquals(0L, get("historyRetryAtMs"))
        assertEquals(listOf(edgeTime, edgeTime + 3 * 60_000L), rows.keys.toList())

        // Next live reading (486) arrives normally, then one reading (489) is missed and 492 arrives
        // well inside the old 10-minute progress cooldown.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(3))
        deliverMeasurement(486)
        rows[get("persistedCoveredTimestampMs") as Long] = 115f
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        deliverMeasurement(492)
        shadowOf(historyWorker.looper).idle()
        assertEquals(listOf(483, 489), radio().historyStarts())
        deliverSnHistory(489, 789)
        complete()
        assertTrue((get("missingHistory") as Map<*, *>).isEmpty())
        assertEquals(4, rows.size)
    }

    @Test fun aReconnectAfterAMissedReadingWindowProbesStatusOnceWithoutSpamming() {
        roomFails = false
        val statusChar = BluetoothGattCharacteristic(
            ICanHealthConstants.CGM_STATUS, BluetoothGattCharacteristic.PROPERTY_READ, 0,
        )
        radio().service!!.addCharacteristic(statusChar)
        set("charStatus", statusChar)
        set("vendorModelName", "i3")
        set("vendorFirmwareVersion", "1.0")
        set("vendorSoftwareVersion", "1.0")
        set("serialFromDevice", sensor)
        val edgeTime = installEdge(runningSequence, 0)
        rows[edgeTime] = 110f
        // Receive a live reading to establish cadence and monotonic receipt time.
        deliverMeasurement(runningSequence + 3)

        // Probe before the next 3-minute reading window.
        val repairState = get("repairState") as ICanHealthRepairState
        val probeBeforeWindow = android.os.SystemClock.elapsedRealtime() + 140_000L
        repairState.statusProbeRequested(probeBeforeWindow)

        // Reconnect 7s past the 3-minute reading window (only 47s after the prior probe).
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(187))
        set("postAuthSetupStarted", false)
        set("gattOpActive", false)
        manager.javaClass.getDeclaredMethod("startPostAuthSetup", String::class.java)
            .apply { isAccessible = true }.invoke(manager, "test-missed-window")
        assertEquals(listOf(ICanHealthConstants.CGM_STATUS), radio().reads)

        // Immediate reconnect 8s later in the same window must stay throttled.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(8))
        set("postAuthSetupStarted", false)
        set("gattOpActive", false)
        manager.javaClass.getDeclaredMethod("startPostAuthSetup", String::class.java)
            .apply { isAccessible = true }.invoke(manager, "test-same-window")
        assertEquals(listOf(ICanHealthConstants.CGM_STATUS), radio().reads)
    }

    @Test fun reconnectHistoryUsesCoveredCadenceWhenTheSessionClockIsAhead() {
        roomFails = false
        val now = System.currentTimeMillis()
        val edgeTime = now - 183_000L
        rows[edgeTime] = 110f
        prefs().edit()
            .putInt(ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX + sensor, runningSequence)
            .putLong(ICanHealthConstants.PREF_HISTORY_EDGE_TIMESTAMP_PREFIX + sensor, edgeTime)
            .commit()
        manager.javaClass.getDeclaredMethod("loadPersistedCoveredEdge", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(manager, true)
        val recoveredSequence = runningSequence + 3
        set("currentSequenceNumber", recoveredSequence)
        set("currentSequenceObservedAtMs", now)
        // The sensor returns this slot now, but its session clock dates it 24 seconds ahead.
        set("sessionStartEpochMs", now + 24_000L - recoveredSequence * 60_000L)

        requestHistory()
        assertEquals(listOf(recoveredSequence), radio().historyStarts())
        deliverSnHistory(recoveredSequence, 832)
        complete()

        assertEquals(listOf(edgeTime, edgeTime + 180_000L), rows.keys.toList())
        assertEquals(1, writes)
        assertEquals(0L, get("lastGlucoseReceiptRealtimeMs"))
        assertTrue((get("historySlotRetries") as Map<*, *>).isEmpty())
    }

    @Test fun aPersistentlyUnanchoredRecentRecordStaysBoundedAndReopensOnLiveGapAnchor() {
        roomFails = false
        val now = System.currentTimeMillis()
        val edgeTime = now - 3 * 60_000L
        rows[edgeTime] = 110f
        prefs().edit()
            .putInt(ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX + sensor, runningSequence)
            .putLong(ICanHealthConstants.PREF_HISTORY_EDGE_TIMESTAMP_PREFIX + sensor, edgeTime)
            .commit()
        manager.javaClass.getDeclaredMethod("loadPersistedCoveredEdge", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(manager, true)
        // Session timeline sits 90s ahead (within MAX_SESSION_TIMESTAMP_FUTURE_DRIFT_MS, but > now),
        // beyond the one-sequence-minute agreement required to use the covered-edge fallback.
        set("currentSequenceNumber", runningSequence + 3)
        set("currentSequenceObservedAtMs", now)
        set("sessionStartEpochMs", now + 90_000L - (runningSequence + 3) * 60_000L)

        // Attempt 1 -> 60s transient retry.
        requestHistory()
        deliverSnHistory(483, 832)
        complete()
        assertEquals(Duration.ofSeconds(60).toMillis(), remainingHistorySlotCooldown(483))
        assertEquals(0L, get("historyRetryAtMs"))

        // Attempt 2 -> 5m transient retry.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(60))
        requestHistory()
        deliverSnHistory(483, 832)
        complete()
        assertEquals(Duration.ofMinutes(5).toMillis(), remainingHistorySlotCooldown(483))
        assertEquals(0L, get("historyRetryAtMs"))

        // Attempt 3 -> still recent, so the slot remains capped at five minutes.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        requestHistory()
        deliverSnHistory(483, 832)
        complete()
        assertEquals(Duration.ofMinutes(5).toMillis(), remainingHistorySlotCooldown(483))
        assertEquals(0L, get("historyRetryAtMs"))

        // A live reading for 486 establishes a reception-based anchor for gap 483 and reopens it immediately.
        deliverMeasurement(486)
        shadowOf(historyWorker.looper).idle()
        assertEquals(listOf(483, 483, 483, 483), radio().historyStarts())
        deliverSnHistory(483, 832)
        complete()
        assertTrue((get("missingHistory") as Map<*, *>).isEmpty())
        assertEquals(2, rows.size)
    }

    @Test fun passiveConnectionStatusReflectsUnestablishedConnectAttemptsAccurately() {
        val disconnected = context.getString(tk.glucodata.R.string.status_disconnected)
        val connecting = context.getString(tk.glucodata.R.string.connecting)
        val connected = context.getString(tk.glucodata.R.string.status_connected)

        // Active streaming link with connected GATT reports Connected.
        assertEquals(connected, manager.getPassiveConnectionStatus())

        // In-flight connectGatt() (mBluetoothGatt != null while phase == IDLE) must report Connecting, not Connected.
        set("phase", ICanHealthBleManager.Phase.IDLE)
        set("connectedGatt", null)
        assertEquals(connecting, manager.getPassiveConnectionStatus())

        // Post-auth setup before streaming also reports Connecting.
        set("phase", ICanHealthBleManager.Phase.POST_AUTH_SETUP)
        assertEquals(connecting, manager.getPassiveConnectionStatus())

        // Fully idle with no active GATT reports Disconnected.
        set("phase", ICanHealthBleManager.Phase.IDLE)
        SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }
            .set(manager, null)
        assertEquals(disconnected, manager.getPassiveConnectionStatus())

        // Paused manager always reports Disconnected.
        set("phase", ICanHealthBleManager.Phase.STREAMING)
        SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }
            .set(manager, gatt)
        set("uiPaused", true)
        assertEquals(disconnected, manager.getPassiveConnectionStatus())
    }

    @Test fun aMissedSlotBacksOffAcrossReconnectsAndLetsANewerLiveGapRunFirst() {
        val timestamp = installEdge(runningSequence + 12, 0)
        for (offset in listOf(0, -3, -9, -12)) rows[timestamp + offset * 60_000L] = 110f
        val badSlot = runningSequence + 6
        requestHistory()
        assertEquals(listOf(badSlot), radio().historyStarts())
        deliverSnHistory(badSlot, 0, 832, 832)
        complete()
        assertEquals(0, writes)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(30))
        requestHistory()
        assertEquals(listOf(badSlot, badSlot), radio().historyStarts())
        deliverSnHistory(badSlot + 3, 832, 832) // the original slot was omitted entirely
        complete()
        assertEquals(0, writes)

        disconnect()
        connect()
        set("currentSequenceNumber", runningSequence + 12)
        set("sessionStartEpochMs", timestamp - (runningSequence + 12) * 60_000L)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(1))
        requestHistory()
        assertTrue(radio().historyStarts().isEmpty())
        deliverMeasurement(runningSequence + 18)
        assertEquals(listOf(runningSequence + 15), radio().historyStarts())
        complete()
        assertTrue(badSlot in (get("missingHistory") as Map<*, *>))
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(1))
        requestHistory()
        assertEquals(listOf(runningSequence + 15, badSlot), radio().historyStarts())
    }

    @Test fun existingCoverageStillPreventsAnInitialPullWhenLiveArrivesDuringTheScan() {
        val now = System.currentTimeMillis()
        set("currentSequenceNumber", runningSequence)
        set("sessionStartEpochMs", now - runningSequence * 60_000L)
        rows[now - 3 * 60_000L] = 110f
        call("requestHistoryBackfill")
        deliverMeasurement(runningSequence)
        val liveTimestamp = get("persistedCoveredTimestampMs") as Long
        assertTrue(liveTimestamp > 0L)
        rows[liveTimestamp] = 100f
        shadowOf(historyWorker.looper).idle()
        assertTrue(radio().historyStarts().isEmpty())
    }

    @Test fun coverageFromADisconnectedGattIsDiscarded() {
        val timestamp = installEdge(runningSequence, 12)
        rows[timestamp] = 110f
        val oldRadio = radio()
        duringCoverageRead = {
            duringCoverageRead = {}
            disconnect()
            connect()
        }
        requestHistory()
        assertTrue(oldRadio.historyStarts().isEmpty())
        assertTrue(radio().historyStarts().isEmpty())
        assertFalse(get("historyCoverageChecked") as Boolean)
    }

    @Test fun aMissingTerminalLeavesTheLiveLinkRunningAndBlocksMoreRacpOnThatGatt() {
        val timestamp = installEdge(runningSequence, 12)
        rows[timestamp] = 110f
        requestHistory()
        manager.onCharacteristicWrite(gatt, racp, BluetoothGatt.GATT_SUCCESS)
        shadowOf(handler.looper).idleFor(Duration.ofMinutes(4))
        assertTrue(get("historyTimedOutThisConnection") as Boolean)
        assertEquals(0, radio().disconnects)
        assertEquals(ICanHealthBleManager.Phase.STREAMING, manager.phase)
        deliverMeasurement(495)
        assertTrue((get("lastGlucoseReceiptRealtimeMs") as Long) > 0)
        requestHistory()
        assertEquals(listOf(483), radio().historyStarts())
    }

    @Test fun aConfirmedSkewedLegacyEdgeCanRequestAndStoreOverlap() {
        prefs().edit().remove(ICanHealthConstants.PREF_HISTORY_TZ_REPAIR_PREFIX + sensor).commit()
        roomFails = false
        val timestamp = installEdge(runningSequence, 0)
        set("sessionStartEpochMs", timestamp - runningSequence * 60_000L - 3 * 60 * 60_000L)
        val sessionStart = timestamp - runningSequence * 60_000L
        rows[sessionStart - 2 * 60 * 60_000L] = 300f
        rows[timestamp] = 123f
        requestHistory()
        assertTrue(call("historyTimezoneRepairPending") as Boolean)
        assertEquals(listOf(3), radio().historyStarts())
        (50..73).forEach { deliverMeasurement(it * 3) }
        complete()
        assertEquals(1, replacements)
        assertFalse(call("historyTimezoneRepairPending") as Boolean)
        assertEquals(123f, rows[timestamp])
        assertTrue(rows.keys.none { it > System.currentTimeMillis() })
    }

    @Test fun failedLegacyRepairKeepsItsCooldownAfterTheManagerIsRecreated() {
        prefs().edit().putInt(ICanHealthConstants.PREF_HISTORY_TZ_REPAIR_PREFIX + sensor, -1).commit()
        val timestamp = installEdge(runningSequence, 0)
        rows[timestamp] = 100f
        requestHistory()
        assertEquals(listOf(3), radio().historyStarts())
        complete(ICanHealthConstants.RACP_RESULT_FAILED)
        complete(ICanHealthConstants.RACP_RESULT_FAILED)

        manager.destroy()
        manager = ICanHealthBleManager(sensor, 0L)
        handler = get("handler") as Handler
        shadowOf(handler.looper).pause()
        historyWorker = get("historyWorker") as Handler
        shadowOf(historyWorker.looper).pause()
        connect()
        set("currentSequenceNumber", runningSequence)
        set("sessionStartEpochMs", timestamp - runningSequence * 60_000L)
        requestHistory()
        assertTrue(call("historyTimezoneRepairPending") as Boolean)
        assertTrue(radio().historyStarts().isEmpty())
    }

    private fun installEdge(sequence: Int, sensorIsAheadByMinutes: Int): Long {
        val observed = System.currentTimeMillis()
        val timestamp = observed - sensorIsAheadByMinutes * 60_000L
        prefs().edit()
            .putInt(ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX + sensor, sequence)
            .putLong(ICanHealthConstants.PREF_HISTORY_EDGE_TIMESTAMP_PREFIX + sensor, timestamp)
            .commit()
        manager.javaClass.getDeclaredMethod("loadPersistedCoveredEdge", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(manager, true)
        set("currentSequenceNumber", sequence + sensorIsAheadByMinutes)
        set("sessionStartEpochMs", timestamp - sequence * 60_000L)
        set("currentSequenceObservedAtMs", observed)
        return timestamp
    }

    @Test fun priorityReturnsToBalancedAfterSetupAndAfterHistory() {
        val timestamp = installEdge(runningSequence, 0)
        rows[timestamp] = 100f
        set("phase", ICanHealthBleManager.Phase.POST_AUTH_SETUP)
        val high = BluetoothGatt.CONNECTION_PRIORITY_HIGH
        val balanced = BluetoothGatt.CONNECTION_PRIORITY_BALANCED
        manager.javaClass.getDeclaredMethod("requestConnectionPriority", Int::class.java, String::class.java)
            .apply { isAccessible = true }.invoke(manager, high, "setup")
        call("maybeHandleQueueDrained")
        shadowOf(historyWorker.looper).idle()
        assertEquals(listOf(high, balanced), radio().priorityRequests)
        assertTrue(radio().historyStarts().isEmpty())

        rows.clear()
        rows[installEdge(runningSequence, 9)] = 100f
        set("historyCoverageChecked", false)
        set("shouldRequestAuthenticatedHistoryBackfill", true)
        requestHistory()
        assertEquals(listOf(runningSequence + 3), radio().historyStarts())
        assertEquals(listOf(high, balanced, high), radio().priorityRequests)
        complete(ICanHealthConstants.RACP_RESULT_FAILED)
        complete(ICanHealthConstants.RACP_RESULT_FAILED)
        call("maybeHandleQueueDrained")
        assertEquals(listOf(high, balanced, high, balanced), radio().priorityRequests)
    }

    @Test fun setupKeepsHighWhileImmediateCoverageCanStartATransfer() {
        rows[installEdge(runningSequence, 9)] = 100f
        val high = BluetoothGatt.CONNECTION_PRIORITY_HIGH
        val balanced = BluetoothGatt.CONNECTION_PRIORITY_BALANCED
        set("phase", ICanHealthBleManager.Phase.POST_AUTH_SETUP)
        manager.javaClass.getDeclaredMethod("requestConnectionPriority", Int::class.java, String::class.java)
            .apply { isAccessible = true }.invoke(manager, high, "setup")
        call("maybeHandleQueueDrained")
        assertEquals(listOf(high), radio().priorityRequests)
        shadowOf(historyWorker.looper).idle()
        assertEquals(listOf(runningSequence + 3), radio().historyStarts())
        assertEquals(listOf(high), radio().priorityRequests)
        complete()
        assertEquals(listOf(high, balanced), radio().priorityRequests)
    }

    @Test fun setupHighStillExpiresWhenTheCoverageWorkerIsSlow() {
        rows[installEdge(runningSequence, 0)] = 100f
        val high = BluetoothGatt.CONNECTION_PRIORITY_HIGH
        val balanced = BluetoothGatt.CONNECTION_PRIORITY_BALANCED
        set("phase", ICanHealthBleManager.Phase.POST_AUTH_SETUP)
        manager.javaClass.getDeclaredMethod("requestConnectionPriority", Int::class.java, String::class.java)
            .apply { isAccessible = true }.invoke(manager, high, "setup")
        handler.postDelayed(get("setupPriorityTimeout") as Runnable, 30_000L)
        call("maybeHandleQueueDrained")
        assertEquals(listOf(high), radio().priorityRequests)
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(30))
        assertEquals(listOf(high, balanced), radio().priorityRequests)
        shadowOf(historyWorker.looper).idle()
        assertTrue(radio().historyStarts().isEmpty())
    }

    @Test fun aRejectedBalancedRequestGetsOneDeferredRetry() {
        val balanced = BluetoothGatt.CONNECTION_PRIORITY_BALANCED
        set("charRacp", null)
        radio().priorityResult = { false }
        repeat(3) { call("maybeHandleQueueDrained") }
        assertEquals(listOf(balanced), radio().priorityRequests)
        assertNull(get("acceptedConnectionPriority"))
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(5))
        assertEquals(listOf(balanced, balanced), radio().priorityRequests)
        repeat(3) { call("maybeHandleQueueDrained") }
        shadowOf(handler.looper).idleFor(Duration.ofMinutes(1))
        assertEquals(listOf(balanced, balanced), radio().priorityRequests)
        assertNull(get("acceptedConnectionPriority"))
    }

    @Test fun aThrowingBalancedRequestCanBeAcceptedOnRetry() {
        val balanced = BluetoothGatt.CONNECTION_PRIORITY_BALANCED
        set("charRacp", null)
        radio().priorityResult = {
            if (radio().priorityRequests.size == 1) throw IllegalStateException("GATT busy")
            true
        }
        call("maybeHandleQueueDrained")
        assertNull(get("acceptedConnectionPriority"))
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(5))
        assertEquals(listOf(balanced, balanced), radio().priorityRequests)
        assertEquals(balanced, get("acceptedConnectionPriority"))
    }

    @Test fun aRunningConnectionWithNoFirstReadingTimesOut() {
        set("charRacp", null)
        set("phase", ICanHealthBleManager.Phase.POST_AUTH_SETUP)
        call("maybeHandleQueueDrained")
        val radio = Shadow.extract<ICanHistoryGatt>(gatt)
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(209))
        assertEquals(0, radio.disconnects)
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(1))
        assertEquals(1, radio.disconnects)
    }

    @Test fun repeatedFrozenReadingsNeitherRefreshNorRestampTheStream() {
        val timestamp = seedFrozenEdge()
        rows[timestamp] = 100f
        set("phase", ICanHealthBleManager.Phase.POST_AUTH_SETUP)
        call("maybeHandleQueueDrained")
        val radio = Shadow.extract<ICanHistoryGatt>(gatt)
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(180))
        deliverMeasurement(runningSequence)
        deliverMeasurement(runningSequence)
        assertEquals(0, radio.disconnects)
        assertEquals(0L, get("lastGlucoseReceiptRealtimeMs"))
        assertEquals(timestamp, get("persistedCoveredTimestampMs"))
        assertEquals(0L, get("latestDriverReadingTimestampMs"))
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(30))
        assertEquals(1, radio.disconnects)
    }

    @Test fun anAdvancingLiveReadingStartsANewWatchdogWindow() {
        set("charRacp", null)
        set("currentSequenceNumber", runningSequence)
        set("sessionStartEpochMs", System.currentTimeMillis() - runningSequence * 60_000L)
        set("phase", ICanHealthBleManager.Phase.POST_AUTH_SETUP)
        call("maybeHandleQueueDrained")
        val radio = Shadow.extract<ICanHistoryGatt>(gatt)
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(180))
        deliverMeasurement(runningSequence + 3)
        assertTrue((get("lastGlucoseReceiptRealtimeMs") as Long) > 0L)
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(209))
        assertEquals(0, radio.disconnects)
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(1))
        assertEquals(1, radio.disconnects)
    }

    @Test fun distinctCoveredHistoryKeepsTheTransferAliveButRepeatsDoNot() {
        val timestamp = seedFrozenEdge()
        rows[timestamp] = 100f
        set("phase", ICanHealthBleManager.Phase.POST_AUTH_SETUP)
        call("maybeHandleQueueDrained")
        begin()
        val radio = Shadow.extract<ICanHistoryGatt>(gatt)
        val first = runningSequence - 9
        val second = runningSequence - 12

        shadowOf(handler.looper).idleFor(Duration.ofSeconds(180))
        deliverMeasurement(first)
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(30))
        assertEquals(0, radio.disconnects)
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(150))
        deliverMeasurement(second)
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(30))
        assertEquals(0, radio.disconnects)
        assertEquals(0, (get("historyImport") as ICanHealthHistoryImport).incomingCount)
        assertEquals(0L, get("lastGlucoseReceiptRealtimeMs"))

        shadowOf(handler.looper).idleFor(Duration.ofSeconds(110))
        deliverMeasurement(first)
        deliverMeasurement(second)
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(69))
        assertEquals(0, radio.disconnects)
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(1))
        assertEquals(1, radio.disconnects)
    }

    @Suppress("DEPRECATION")
    @Test fun aRetryDoesNotHoldUpTheGattSerialCallbackOrWriteToTheNewSensor() {
        val other = "7BF00099C663CCDD"
        prefs().edit().putInt(ICanHealthConstants.PREF_HISTORY_TZ_REPAIR_PREFIX + other,
            ICanHealthConstants.HISTORY_TIMEZONE_REPAIR_GENERATION).commit()
        transfer(3, 6, 9)
        roomFails = false
        duringWrite = {
            assertFalse(Thread.holdsLock(manager))
            val connecting = Thread {
                manager.onCharacteristicRead(gatt, serialCharacteristic(other), BluetoothGatt.GATT_SUCCESS)
            }
            connecting.start()
            connecting.join(5_000L)
            assertFalse("a DIS callback must return before storage does", connecting.isAlive)
            assertEquals(sensor, manager.SerialNumber)
        }
        shadowOf(historyWorker.looper).idleFor(Duration.ofSeconds(31))

        assertEquals(other, manager.SerialNumber)
        assertEquals(listOf<Any?>(sensor, sensor), writtenTo)
        assertEquals(9, prefs().getInt(ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX + sensor, -1))
        assertEquals(-1, prefs().getInt(ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX + other, -1))
        assertFalse(unsaved())
        shadowOf(historyWorker.looper).idleFor(Duration.ofHours(1))
        assertEquals("nothing is owed to the new sensor", 2, writes)
    }

    @Suppress("DEPRECATION")
    @Test fun aDeferredGattSerialReadCannotChangeTheIdentityOfTheReplacementLink() {
        val other = "7BF00099C663CCDD"
        roomFails = false
        begin()
        receive(0L, 3, 6, 9)
        complete(settle = false)
        assertEquals("terminal indication returned before storage started", 0, writes)
        duringWrite = {
            assertFalse(Thread.holdsLock(manager))
            val previousGatt = gatt
            val replacing = Thread {
                manager.onCharacteristicRead(previousGatt, serialCharacteristic(other), BluetoothGatt.GATT_SUCCESS)
                disconnect()
                connect()
            }
            replacing.start()
            replacing.join(5_000L)
            assertFalse("callbacks and replacement link can advance while Room is blocked", replacing.isAlive)
        }
        shadowOf(historyWorker.looper).idle()
        assertEquals(sensor, manager.SerialNumber)
        assertEquals(listOf<Any?>(sensor), writtenTo)
        assertEquals(listOf(3, 6, 9).map(::timeOf), rows.keys.toList())
    }

    @Suppress("DEPRECATION")
    private fun serialCharacteristic(serial: String) = BluetoothGattCharacteristic(
        ICanHealthConstants.SERIAL_NUMBER, BluetoothGattCharacteristic.PROPERTY_READ, 0,
    ).apply { value = serial.toByteArray() }

    @Test fun aBatchStillWaitingWhenAnotherSensorConnectsIsNeverWrittenToIt() {
        transfer(3, 6, 9)
        manager.javaClass.getDeclaredMethod("handleResolvedSerial", String::class.java)
            .apply { isAccessible = true }.invoke(manager, "7BF00099C663CCDD")
        roomFails = false
        shadowOf(historyWorker.looper).idleFor(Duration.ofHours(1))
        assertTrue(rows.isEmpty())
        assertEquals(1, writes)
    }

    @Test fun removingTheSensorWaitsForTheWriteAlreadyRunning() {
        transfer(3, 6, 9)
        roomFails = false
        lateinit var removal: Thread
        duringWrite = { removal = startBlocked { manager.terminateManagedSensor(true) } }
        shadowOf(historyWorker.looper).idleFor(Duration.ofSeconds(31))
        removal.join(10_000L)
        assertFalse(removal.isAlive)
        assertFalse(unsaved())
        shadowOf(historyWorker.looper).idleFor(Duration.ofHours(1))
        assertEquals(2, writes)
    }

    /** Runs [action] on another thread and returns once it waits for the write lock. */
    private fun startBlocked(action: () -> Unit): Thread = Thread(action).apply {
        start()
        val deadline = System.nanoTime() + 5_000_000_000L
        while (state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(1L)
        assertEquals(Thread.State.WAITING, state)
    }

    private fun seedFrozenEdge(): Long {
        val timestamp = ((System.currentTimeMillis() - 12 * 60_000L) / 60_000L) * 60_000L + 30_000L
        prefs().edit()
            .putInt(ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX + sensor, runningSequence)
            .putLong(ICanHealthConstants.PREF_HISTORY_EDGE_TIMESTAMP_PREFIX + sensor, timestamp)
            .commit()
        manager.javaClass.getDeclaredMethod("loadPersistedCoveredEdge", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(manager, true)
        set("currentSequenceNumber", runningSequence)
        set("sessionStartEpochMs", timestamp - runningSequence * 60_000L)
        set("currentSequenceObservedAtMs", System.currentTimeMillis())
        return timestamp
    }

    @Suppress("DEPRECATION")
    private fun deliverMeasurement(sequence: Int) {
        val challenge = byteArrayOf(0x21, 0x33, 0x45, 0x57)
        val iv = ByteArray(16).apply {
            this[1] = challenge[0]
            this[6] = challenge[1]
            this[10] = challenge[2]
            this[15] = challenge[3]
        }
        val key = ICanHealthCrypto.keyFromASCII(ICanHealthConstants.DEFAULT_NEW_GLUCOSE_AES_KEY_ASCII)!!
        val low = sequence.toByte()
        val high = (sequence ushr 8).toByte()
        val plaintext = byteArrayOf(0x0D, 0x80.toByte(), 0xE4.toByte(), 0x01, low, high, 0x01, 0, 0, 0, 0, 0, 0)
        set("aesKey", key)
        set("lastAuthChallenge", challenge)
        val characteristic = BluetoothGattCharacteristic(
            ICanHealthConstants.CGM_MEASUREMENT, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0,
        )
        characteristic.value = byteArrayOf(low, high, ICanHealthConstants.MEASUREMENT_TYPE_BYTE) +
            ICanHealthCrypto.encryptCbcPkcs7(plaintext, key, iv)!!
        manager.onCharacteristicChanged(gatt, characteristic)
    }

    @Suppress("DEPRECATION")
    private fun deliverSnHistory(firstSequence: Int, vararg glucoseHundredthsMmol: Int) {
        val challenge = byteArrayOf(0x21, 0x33, 0x45, 0x57)
        val iv = ByteArray(16).apply {
            this[1] = challenge[0]
            this[6] = challenge[1]
            this[10] = challenge[2]
            this[15] = challenge[3]
        }
        val key = ICanHealthCrypto.keyFromASCII(ICanHealthConstants.resolveBundledGlucoseKey(null, null))!!
        val plaintext = ByteArray(4 + 2 * glucoseHundredthsMmol.size)
        plaintext[0] = 0x55
        plaintext[1] = firstSequence.toByte()
        plaintext[2] = (firstSequence ushr 8).toByte()
        glucoseHundredthsMmol.forEachIndexed { index, value ->
            plaintext[3 + 2 * index] = value.toByte()
            plaintext[4 + 2 * index] = (value ushr 8).toByte()
        }
        plaintext[plaintext.lastIndex] = 0xAA.toByte()
        val ciphertext = ICanHealthCrypto.encryptCbcPkcs7(plaintext, key, iv)!!
        set("lastAuthChallenge", challenge)
        val characteristic = BluetoothGattCharacteristic(
            ICanHealthConstants.CGM_MEASUREMENT, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0,
        )
        characteristic.value = byteArrayOf(
            0x53, 0x4E, (ciphertext.size + 4).toByte(), 0x2A, 0x52, ICanHealthConstants.SN_HISTORY_SUBTYPE_GLUCOSE.toByte(),
        ) + ciphertext + byteArrayOf(0)
        manager.onCharacteristicChanged(gatt, characteristic)
    }

    private fun transfer(vararg sequences: Int) {
        begin()
        // The abbreviated fixture bypasses beginHistoryBackfillPhase and its range snapshot.
        set("pendingGlucoseHistoryStartSequence", sequences.first())
        set("historyRequestedThroughSequence", get("currentSequenceNumber") as Int)
        receive(0L, *sequences)
        complete()
    }

    private fun begin() {
        set("historyBackfillRequested", true)
        set("phase", ICanHealthBleManager.Phase.STREAMING)
        val phase = Class.forName(manager.javaClass.name + "\$HistoryBackfillPhase").enumConstants!!
            .first { (it as Enum<*>).name == "GLUCOSE" }
        set("historyBackfillPhase", phase)
    }

    private fun receive(shiftMs: Long, vararg sequences: Int) = sequences.forEach {
        manager.javaClass.getDeclaredMethod("recordHistoryBackfillSample", Int::class.java, Long::class.java,
            Float::class.java, Float::class.java, Float::class.java).apply { isAccessible = true }
            .invoke(manager, it, timeOf(it) + shiftMs, 100f, Float.NaN, Float.NaN)
    }

    @Suppress("DEPRECATION")
    private fun complete(result: Int = ICanHealthConstants.RACP_RESULT_SUCCESS, settle: Boolean = true) {
        if (get("gattOpActive") == true) {
            manager.onCharacteristicWrite(gatt, racp, BluetoothGatt.GATT_SUCCESS)
        }
        racp.value = byteArrayOf(0x06, 0x00, 0xF1.toByte(), result.toByte())
        manager.onCharacteristicChanged(gatt, racp)
        if (settle) shadowOf(historyWorker.looper).idle()
    }

    private fun connect() {
        gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        Shadow.extract<ICanHistoryGatt>(gatt).service =
            BluetoothGattService(ICanHealthConstants.CGM_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
                .apply { addCharacteristic(racp) }
        SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }
            .set(manager, gatt)
        set("charRacp", racp)
        set("cgmService", radio().service)
        set("isAuthenticated", true)
        set("phase", ICanHealthBleManager.Phase.STREAMING)
        set("shouldRequestAuthenticatedHistoryBackfill", true)
        set("currentSequenceObservedAtMs", System.currentTimeMillis())
        set("historyCoverageChecked", false)
        set("launcherState", ICanHealthConstants.LAUNCHER_STATE_RUNNING)
        set("currentSequenceNumber", 60)
        set("sessionStartEpochMs", startMs)
    }

    private fun disconnect() {
        set("uiPaused", true) // no radio: only the state the disconnect leaves behind matters here
        manager.onConnectionStateChange(gatt, 8, BluetoothProfile.STATE_DISCONNECTED)
        set("uiPaused", false)
    }

    private fun requestHistory() {
        call("requestHistoryBackfill")
        shadowOf(historyWorker.looper).idle()
    }

    private fun queryCoverageOnly(): Any? {
        set("shouldRequestAuthenticatedHistoryBackfill", false)
        manager.javaClass.getDeclaredMethod("startHistoryCoverageQuery", BluetoothGatt::class.java)
            .apply { isAccessible = true }.invoke(manager, gatt)
        shadowOf(historyWorker.looper).idle()
        return call("resolveAutomaticGlucoseHistoryStartSequence")
    }

    private fun remainingHistoryCooldown() =
        (get("historyRetryAtMs") as Long) - android.os.SystemClock.elapsedRealtime()

    private fun remainingHistorySlotCooldown(sequence: Int): Long {
        val retry = (get("historySlotRetries") as Map<*, *>)[sequence]!!
        return retry.javaClass.getDeclaredField("atMs").apply { isAccessible = true }.getLong(retry) -
            android.os.SystemClock.elapsedRealtime()
    }

    private fun radio(): ICanHistoryGatt = Shadow.extract(gatt)

    private fun timeOf(sequence: Int) = startMs + sequence * 60_000L

    private fun unsaved() = (get("historyImport") as ICanHealthHistoryImport).hasUnsaved()

    private fun prefs() = context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)

    private fun bridgeField(type: Class<*>) = type.getDeclaredField("bridge").apply { isAccessible = true }

    private fun <T> proxy(type: Class<T>, answer: (String, Array<Any?>) -> Any?): T = type.cast(
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            answer(method.name, args ?: emptyArray())
        },
    )!!

    private fun call(name: String) = manager.javaClass.getDeclaredMethod(name)
        .apply { isAccessible = true }.invoke(manager)

    private fun get(name: String): Any? = manager.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(manager)

    private fun set(name: String, value: Any?) = manager.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.set(manager, value)
}

@Implements(value = BluetoothGatt::class, callThroughByDefault = false)
class ICanHistoryGatt {
    var service: BluetoothGattService? = null
    var disconnects = 0
    val writes = mutableListOf<ByteArray>()
    val reads = mutableListOf<java.util.UUID>()
    val priorityRequests = mutableListOf<Int>()
    var priorityResult: () -> Boolean = { true }
    @Implementation fun requestConnectionPriority(priority: Int): Boolean {
        priorityRequests += priority
        return priorityResult()
    }
    fun historyStarts() = writes.map { (it[4].toInt() and 0xFF) or ((it[5].toInt() and 0xFF) shl 8) }
    @Implementation fun writeCharacteristic(characteristic: BluetoothGattCharacteristic): Boolean {
        writes += characteristic.value.copyOf()
        return true
    }
    @Implementation fun readCharacteristic(characteristic: BluetoothGattCharacteristic): Boolean {
        reads += characteristic.uuid
        return true
    }
    fun historyFamilies() = writes.map { it[0].toInt() and 0xFF }
    @Implementation fun getDevice(): BluetoothDevice? = null
    @Implementation fun getService(uuid: java.util.UUID): BluetoothGattService? = service
    @Implementation fun disconnect() { disconnects++ }
    @Implementation fun close() {}
}
