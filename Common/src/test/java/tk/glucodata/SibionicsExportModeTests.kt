package tk.glucodata

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.drivers.ManagedSensorViewModeStore
import tk.glucodata.drivers.sibionics.SibionicsBleManager
import tk.glucodata.drivers.sibionics.SibionicsRegistry

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [SibionicsExportNative::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class SibionicsExportModeTests {
    private val sensor = "SIBI:0683013AQT9"
    private val drivers = mutableListOf<SibionicsBleManager>()
    private var previousApp: Applic? = null
    private var previousUnit = 0

    @Before
    fun setUp() {
        previousApp = Applic.app
        previousUnit = Applic.unit
        Applic.app = RuntimeEnvironment.getApplication() as Applic
        Applic.unit = 0
        Applic.app.getSharedPreferences("managed_sensor_view_modes", 0).edit().clear().commit()
        SensorBluetooth.gattcallbacks.clear()
        SensorIdentity.invalidateCaches()
        SibionicsExportNative.modes.clear()
    }

    @After
    fun tearDown() {
        SensorBluetooth.gattcallbacks.clear()
        drivers.forEach { it.close() }
        CalibrationAccess.unregisterForTests()
        SensorIdentity.invalidateCaches()
        Applic.app = previousApp
        Applic.unit = previousUnit
    }

    private fun driver() = SibionicsBleManager(sensor, 0L).also { drivers += it }

    @Test
    fun provisionedCallbackRefreshesNewerSameSessionCheckpointAtConnectionBoundary() {
        val registry = tk.glucodata.drivers.sibionics.SibionicsRegistry
        val context = Applic.app
        val start = 1_760_000_000_000L
        registry.saveStartTimeMs(context, sensor, start)
        val setup = registry.localHandoffSetup(context, sensor)
        val algorithm = tk.glucodata.drivers.sibionics.SibionicsAlgorithmContext(sensor)
        val variant = registry.loadVariant(context, sensor)
        val shortCode = registry.loadShortCode(context, sensor)
        val sensitivity = tk.glucodata.drivers.sibionics.SibionicsSensitivity.sensitivityFor(
            shortCode, variant, registry.loadProbeCode(context, sensor),
        )
        algorithm.configure(shortCode, sensitivity, variant)
        fun input(index: Int) = algorithm.process(
            5.2f + index * 0.01f, 33f, index,
            tk.glucodata.drivers.sibionics.SibionicsAlgorithmMode.REPLAY,
        )
        (1..9).forEach { input(it) }
        registry.saveAlgorithmCheckpoint(context, sensor, 10, algorithm.snapshot())
        val callback = driver()
        callback.restoreFromPersistence(context)
        SensorBluetooth.gattcallbacks.add(callback)
        val cursor = SibionicsBleManager::class.java.getDeclaredField("lastIndex").apply { isAccessible = true }
        val consume = SibionicsBleManager::class.java.getDeclaredMethod("consumeHandoffCheckpoint").apply { isAccessible = true }
        assertEquals(10, cursor.getInt(callback))
        (10..14).forEach { input(it) }
        val state = algorithm.snapshot()
        callback.stageHandoffCheckpoint(SibionicsRegistry.HandoffCheckpoint(start, 15, state, setup))
        // Provisioning must not mutate the callback until a new connection starts.
        assertEquals(10, cursor.getInt(callback))
        consume.invoke(callback)
        assertEquals(15, cursor.getInt(callback))
        assertEquals(15, registry.loadLastIndex(context, sensor))
        val restored = SibionicsBleManager::class.java.getDeclaredField("algorithm").apply { isAccessible = true }
            .get(callback) as tk.glucodata.drivers.sibionics.SibionicsAlgorithmContext
        assertEquals(input(15), restored.process(
            5.2f + 15 * 0.01f, 33f, 15,
            tk.glucodata.drivers.sibionics.SibionicsAlgorithmMode.REPLAY,
        ), 0f)
        callback.stageHandoffCheckpoint(SibionicsRegistry.HandoffCheckpoint(start, 12, state, setup))
        callback.stageHandoffCheckpoint(SibionicsRegistry.HandoffCheckpoint(start + 60_000, 20, state, setup))
        consume.invoke(callback)
        assertEquals(15, cursor.getInt(callback))
        callback.stageHandoffCheckpoint(SibionicsRegistry.HandoffCheckpoint(start, 16, null, setup))
        consume.invoke(callback)
        val recovery = SibionicsBleManager::class.java.getDeclaredField("startupRecoveryIndex").apply { isAccessible = true }
        assertEquals(16, recovery.getInt(callback))
        assertEquals(null, registry.loadAlgorithmState(context, sensor))
    }

    @Test
    fun acknowledgedCheckpointSurvivesCallbackRecreationWithoutChangingActiveSetup() {
        val registry = SibionicsRegistry
        val context = Applic.app
        val start = 1_760_000_000_000L
        val settings = registry.prefs(context)
        val variant = registry.loadVariant(context, sensor)
        val code = registry.loadShortCode(context, sensor)
        val record = "$sensor||test|${variant.id}|$code||"
        settings.edit().putStringSet(registry.HANDOFF_RECORDS_KEY, setOf(record)).commit()
        registry.saveStartTimeMs(context, sensor, start)
        val setup = registry.localHandoffSetup(context, sensor)
        val source = tk.glucodata.drivers.sibionics.SibionicsAlgorithmContext(sensor)
        source.configure(code, tk.glucodata.drivers.sibionics.SibionicsSensitivity.sensitivityFor(code, variant), variant, setup.selection)
        fun input(index: Int) = source.process(5.2f + index * 0.01f, 33f, index,
            tk.glucodata.drivers.sibionics.SibionicsAlgorithmMode.REPLAY)
        (1..9).forEach { input(it) }
        val originalState = source.snapshot()
        registry.saveAlgorithmCheckpoint(context, sensor, 10, originalState)
        val receiving = driver().also { it.restoreFromPersistence(context) }
        SensorBluetooth.gattcallbacks.add(receiving)
        (10..14).forEach { input(it) }
        val incomingState = source.snapshot()
        val clazz = SibionicsBleManager::class.java
        fun field(name: String) = clazz.getDeclaredField(name).apply { isAccessible = true }
        fun payload(cursor: Int, shortCode: String = code): ByteArray {
            val entries = org.json.JSONArray()
            fun entry(key: String, type: String, value: Any) {
                entries.put(org.json.JSONObject().put("prefs", "tk.glucodata_preferences")
                    .put("key", key).put("type", type).put("value", value))
            }
            entry("sibionics_managed_last_index_$sensor", "int", cursor)
            entry("sibionics_managed_start_time_$sensor", "long", start)
            entry("sibionics_managed_algorithm_state_$sensor", "string", java.util.Base64.getEncoder().encodeToString(incomingState))
            entry("sibionics_managed_short_code_$sensor", "string", shortCode)
            entry("sibionics_managed_variant_$sensor", "string", variant.id)
            entry("sibionics_managed_algorithm_selection_$sensor", "int", setup.selection.storageId)
            entry("sibionics_managed_sensors", "stringSet", org.json.JSONArray(listOf(record.replace(code, shortCode))))
            return org.json.JSONObject().put("version", 1).put("takeover", true).put("refresh", true)
                .put("managedSensorId", sensor).put("entries", entries).toString().toByteArray()
        }
        val ticket = WearDirectSetup.Ticket(1L, sensor)
        val wire = WearDirectSetup.requestPayload(payload(15), ticket)
        var applications = 0
        fun receive() = WearDirectSetup.applyReceived(context, "phone-gs1", wire, ticket,
            ready = { ManagedSensorHandoff.directReceiptReady(context, wire, sensor) }) {
            applications++
            ManagedSensorHandoff.applyIncomingForDirect(context, wire, sensor)
        }
        assertEquals(true, receive()?.applied)
        assertEquals(1, applications)
        assertEquals(10, field("lastIndex").getInt(receiving))
        assertEquals(10, registry.loadLastIndex(context, sensor))
        assertTrue(originalState.contentEquals(registry.loadAlgorithmState(context, sensor)!!))
        assertEquals(15, registry.loadPendingHandoffCheckpoint(context, sensor)?.nextIndex)
        assertTrue(incomingState.contentEquals(registry.loadPendingHandoffCheckpoint(context, sensor)?.state!!))
        fun ready(bytes: ByteArray) = ManagedSensorHandoff.sibionicsCheckpointReady(context, sensor,
            org.json.JSONObject(bytes.toString(Charsets.UTF_8)).getJSONArray("entries"))
        assertTrue(ready(payload(15)))
        assertEquals(false, ready(payload(18)))
        assertEquals(false, ready(payload(15, "DIFFERENT")))
        registry.saveAlgorithmSelection(context, sensor, setup.selection.withCalibration(!setup.selection.calibrationEnabled))
        assertEquals(false, ready(payload(15)))
        assertEquals(false, receive()?.applied)
        assertEquals(1, applications) // duplicate must not replay setup
        registry.saveAlgorithmSelection(context, sensor, setup.selection)
        assertTrue(ready(payload(15)))
        assertEquals(true, receive()?.applied)
        assertEquals(1, applications)
        assertTrue(ManagedSensorHandoff.applyIncomingForDirect(context, payload(12), sensor))
        assertEquals(15, registry.loadPendingHandoffCheckpoint(context, sensor)?.nextIndex)
        assertEquals(false, ManagedSensorHandoff.applyIncomingForDirect(context, payload(18, "DIFFERENT"), sensor))
        assertEquals(15, registry.loadPendingHandoffCheckpoint(context, sensor)?.nextIndex)
        assertEquals(setup, registry.localHandoffSetup(context, sensor))
        assertEquals(setOf(record), settings.getStringSet(registry.HANDOFF_RECORDS_KEY, emptySet()))
        assertEquals(10, registry.loadLastIndex(context, sensor))
        assertEquals(false, ManagedSensorHandoff.exportsKeyForSensor("local_pending_sibionics_handoff_v1_$sensor", sensor))
        // Process recreation loses the callback and its entire in-memory state.
        // No second setup transfer is needed before the actual route/connection.
        SensorBluetooth.gattcallbacks.remove(receiving)
        receiving.close()
        drivers.remove(receiving)
        val restarted = driver().also { it.restoreFromPersistence(context) }
        SensorBluetooth.gattcallbacks.add(restarted)
        assertEquals(10, field("lastIndex").getInt(restarted))
        assertTrue(ready(payload(15)))
        // A retransmitted acknowledged setup after callback recreation must
        // return the durable receipt rather than applying the payload again.
        assertEquals(true, receive()?.applied)
        assertEquals(1, applications)
        restarted.connectDevice(0)
        assertEquals(15, field("lastIndex").getInt(restarted))
        assertEquals(15, registry.loadLastIndex(context, sensor))
        assertEquals(null, registry.loadPendingHandoffCheckpoint(context, sensor))
        assertTrue(ready(payload(15)))
        assertEquals(true, receive()?.applied)
        assertEquals(1, applications)
        val restored = field("algorithm").get(restarted) as tk.glucodata.drivers.sibionics.SibionicsAlgorithmContext
        assertTrue(restored.hasExactContinuation(15))
        assertEquals(input(15), restored.process(5.2f + 15 * 0.01f, 33f, 15,
            tk.glucodata.drivers.sibionics.SibionicsAlgorithmMode.REPLAY), 0f)
        assertTrue(restarted.stageHandoffCheckpoint(SibionicsRegistry.HandoffCheckpoint(start, 15, incomingState, setup)))
        assertEquals(null, registry.loadPendingHandoffCheckpoint(context, sensor))
        // A newer in-memory cursor that has not been persisted is not a durable
        // no-op. Keep the sender's intermediate exact checkpoint as recovery.
        field("lastIndex").setInt(restarted, 17)
        assertTrue(restarted.stageHandoffCheckpoint(SibionicsRegistry.HandoffCheckpoint(start, 16, source.snapshot(), setup)))
        assertEquals(16, registry.loadPendingHandoffCheckpoint(context, sensor)?.nextIndex)
        assertEquals(17, field("lastIndex").getInt(restarted))
        assertEquals(15, registry.loadLastIndex(context, sensor))
        assertTrue(registry.saveSessionRestart(context, sensor, ByteArray(0)))
        assertEquals(null, registry.loadPendingHandoffCheckpoint(context, sensor))
    }

    @Test
    fun warmupProvisionedCallbackDurablyAdoptsFirstPeerContinuation() {
        val registry = SibionicsRegistry
        val context = Applic.app
        val start = System.currentTimeMillis() - 15 * 60_000L
        val initialSetup = registry.localHandoffSetup(context, sensor)
        val record = "$sensor||test|${initialSetup.variant.id}|${initialSetup.shortCode}||"
        fun payload(anchor: Long, cursor: Int, state: ByteArray? = null, code: String = initialSetup.shortCode): ByteArray {
            val entries = org.json.JSONArray()
            fun entry(key: String, type: String, value: Any) {
                entries.put(org.json.JSONObject().put("prefs", "tk.glucodata_preferences")
                    .put("key", key).put("type", type).put("value", value))
            }
            entry("sibionics_managed_start_time_$sensor", "long", anchor)
            entry("sibionics_managed_last_index_$sensor", "int", cursor)
            if (state != null) entry("sibionics_managed_algorithm_state_$sensor", "string", java.util.Base64.getEncoder().encodeToString(state))
            entry("sibionics_managed_short_code_$sensor", "string", code)
            entry("sibionics_managed_variant_$sensor", "string", initialSetup.variant.id)
            entry("sibionics_managed_algorithm_selection_$sensor", "int", initialSetup.selection.storageId)
            entry("sibionics_managed_sensors", "stringSet", org.json.JSONArray(listOf(record.replace(initialSetup.shortCode, code))))
            return org.json.JSONObject().put("version", 1).put("takeover", true).put("refresh", true)
                .put("managedSensorId", sensor).put("entries", entries).toString().toByteArray()
        }
        fun apply(bytes: ByteArray) = ManagedSensorHandoff.applyIncomingForDirect(context, bytes, sensor)
        fun ready(bytes: ByteArray) = ManagedSensorHandoff.sibionicsCheckpointReady(context, sensor,
            org.json.JSONObject(bytes.toString(Charsets.UTF_8)).getJSONArray("entries"))
        fun restored(): SibionicsBleManager = (registry.createRestoredCallback(context, sensor, 0L) as SibionicsBleManager)
            .also { drivers += it; SensorBluetooth.gattcallbacks.add(it) }
        fun field(name: String) = SibionicsBleManager::class.java.getDeclaredField(name).apply { isAccessible = true }
        // The normal standby provisioning frame materializes the warm-up callback
        // before any later acknowledged Direct route attempts to acquire it.
        val standby = org.json.JSONObject(payload(0L, 0).toString(Charsets.UTF_8)).put("version", 2)
        assertTrue(ManagedSensorHandoff.applyIncoming(context, standby.toString().toByteArray()))
        val callback = restored()
        assertEquals(0L, field("startTimeMs").getLong(callback))
        assertEquals(0, field("lastIndex").getInt(callback))
        val setup = registry.localHandoffSetup(context, sensor)
        val source = tk.glucodata.drivers.sibionics.SibionicsAlgorithmContext(sensor)
        source.configure(setup.shortCode, tk.glucodata.drivers.sibionics.SibionicsSensitivity.sensitivityFor(
            setup.shortCode, setup.variant, setup.probeCode), setup.variant, setup.selection)
        fun input(index: Int) = source.process(rawMmol = 6f, temperatureC = 34f, index = index,
            mode = tk.glucodata.drivers.sibionics.SibionicsAlgorithmMode.REPLAY,
            impedance = 2900f, eventTimeMs = start + index * 60_000L)
        (1..14).forEach { input(it) }
        assertTrue(source.hasExactContinuation(15))
        val state = source.snapshot()
        val continuation = payload(start, 15, state)
        // An unknown anchor alone is not permission to replace local progress;
        // staging checks both the running driver and its durable cursor.
        field("startupRecoveryIndex").setInt(callback, 12)
        assertEquals(false, apply(continuation))
        field("startupRecoveryIndex").setInt(callback, 0)
        registry.saveLastIndex(context, sensor, 12)
        assertEquals(false, apply(continuation))
        registry.saveLastIndex(context, sensor, 0)
        field("startTimeMs").setLong(callback, start + 60_000L)
        assertEquals(false, apply(continuation))
        field("startTimeMs").setLong(callback, 0L)
        registry.saveStartTimeMs(context, sensor, start + 60_000L)
        assertEquals(false, apply(continuation))
        registry.clearStartTimeMs(context, sensor)
        assertEquals(null, registry.loadPendingHandoffCheckpoint(context, sensor))
        // Use the acknowledged setup receiver itself: successful transport is
        // not an ACK unless the exact continuation was durably staged.
        val ticket = WearDirectSetup.Ticket(1L, sensor)
        val wire = WearDirectSetup.requestPayload(continuation, ticket)
        var applications = 0
        fun receive() = WearDirectSetup.applyReceived(context, "phone-gs1-warmup", wire, ticket,
            ready = { ManagedSensorHandoff.directReceiptReady(context, wire, sensor) }) {
            applications++
            apply(wire)
        }
        assertEquals(true, receive()?.applied)
        assertEquals(1, applications)
        assertTrue(ready(continuation))
        assertEquals(true, receive()?.applied)
        assertEquals(1, applications)
        // A contradictory local session invalidates duplicate readiness; the
        // durable receipt is not a permanent substitute for validation.
        registry.saveStartTimeMs(context, sensor, start + 60_000L)
        assertEquals(false, receive()?.applied)
        assertEquals(1, applications)
        registry.clearStartTimeMs(context, sensor)
        assertEquals(true, receive()?.applied)
        assertEquals(1, applications)
        assertEquals(0L, registry.loadStartTimeMs(context, sensor))
        assertEquals(0, registry.loadLastIndex(context, sensor))
        assertEquals(0L, field("startTimeMs").getLong(callback))
        assertEquals(0, field("lastIndex").getInt(callback))
        assertEquals(start, registry.loadPendingHandoffCheckpoint(context, sensor)?.startMs)
        assertTrue(state.contentEquals(registry.loadPendingHandoffCheckpoint(context, sensor)?.state!!))
        // A contradictory anchor or setup cannot replace the accepted stage.
        assertEquals(false, apply(payload(start + 60_000L, 16, state)))
        assertEquals(false, apply(payload(start, 16, state, "DIFFERENT")))
        assertEquals(false, ready(payload(start + 60_000L, 16, state)))
        assertEquals(false, ready(payload(start, 16, state)))
        assertTrue(apply(payload(start, 12, state)))
        assertEquals(15, registry.loadPendingHandoffCheckpoint(context, sensor)?.nextIndex)
        // Recreate the callback while the active anchor and cursor are still zero.
        SensorBluetooth.gattcallbacks.remove(callback)
        callback.close()
        drivers.remove(callback)
        val watch = restored()
        assertEquals(0L, field("startTimeMs").getLong(watch))
        assertTrue(ready(continuation))
        assertEquals(true, receive()?.applied)
        assertEquals(1, applications)
        watch.connectDevice(0)
        assertEquals(start, field("startTimeMs").getLong(watch))
        assertEquals(15, field("lastIndex").getInt(watch))
        assertEquals(start, registry.loadStartTimeMs(context, sensor))
        assertEquals(15, registry.loadLastIndex(context, sensor))
        assertTrue(state.contentEquals(registry.loadAlgorithmState(context, sensor)!!))
        assertEquals(null, registry.loadPendingHandoffCheckpoint(context, sensor))
        assertTrue(ready(continuation))
        assertEquals(true, receive()?.applied)
        assertEquals(1, applications)
        assertEquals(null, SensorOwnershipRuntime.localReadingArrivalMs(sensor, start + 14 * 60_000L))
        val algorithm = field("algorithm").get(watch) as tk.glucodata.drivers.sibionics.SibionicsAlgorithmContext
        assertTrue(algorithm.hasExactContinuation(15))
        assertEquals(input(15), algorithm.process(rawMmol = 6f, temperatureC = 34f, index = 15,
            mode = tk.glucodata.drivers.sibionics.SibionicsAlgorithmMode.REPLAY,
            impedance = 2900f, eventTimeMs = start + 15 * 60_000L), 0f)
        assertEquals(false, apply(payload(start + 60_000L, 16, source.snapshot())))
        assertEquals(start, registry.loadStartTimeMs(context, sensor))
    }

    @Test
    fun warmupCheckpointCannotOverwriteLocalSessionEstablishedBeforeConnect() {
        val registry = SibionicsRegistry
        val context = Applic.app
        val start = System.currentTimeMillis() - 15 * 60_000L
        val setup = registry.localHandoffSetup(context, sensor)
        val callback = driver().also { it.restoreFromPersistence(context) }
        SensorBluetooth.gattcallbacks.add(callback)
        val checkpoint = SibionicsRegistry.HandoffCheckpoint(start, 15, null, setup)
        assertTrue(callback.stageHandoffCheckpoint(checkpoint))
        // Between setup and the next connection, the local collector can
        // durably establish its own session. The stage must not change it.
        SensorBluetooth.gattcallbacks.remove(callback)
        callback.close()
        drivers.remove(callback)
        val localStart = start + 60_000L
        registry.saveStartTimeMs(context, sensor, localStart)
        registry.saveLastIndex(context, sensor, 4)
        val restarted = driver().also { it.restoreFromPersistence(context) }
        SensorBluetooth.gattcallbacks.add(restarted)
        restarted.connectDevice(0)
        fun field(name: String) = SibionicsBleManager::class.java.getDeclaredField(name).apply { isAccessible = true }
        assertEquals(localStart, field("startTimeMs").getLong(restarted))
        assertEquals(4, field("lastIndex").getInt(restarted))
        assertEquals(localStart, registry.loadStartTimeMs(context, sensor))
        assertEquals(4, registry.loadLastIndex(context, sensor))
        assertEquals(null, registry.loadPendingHandoffCheckpoint(context, sensor))
    }

    @Test
    fun exactAdaptiveHandoffPrioritizesActualLivePollOverOptionalJournalRebuild() {
        val registry = SibionicsRegistry
        val context = Applic.app
        val now = System.currentTimeMillis()
        val start = now - 15 * 60_000L
        registry.saveStartTimeMs(context, sensor, start)
        val selection = tk.glucodata.drivers.sibionics.SibionicsAlgorithmSelection.ADAPTIVE_V2
        registry.saveAlgorithmSelection(context, sensor, selection)
        val setup = registry.localHandoffSetup(context, sensor)
        val source = tk.glucodata.drivers.sibionics.SibionicsAlgorithmContext(sensor)
        val sensitivity = tk.glucodata.drivers.sibionics.SibionicsSensitivity.sensitivityFor(
            setup.shortCode, setup.variant, setup.probeCode,
        )
        source.configure(setup.shortCode, sensitivity, setup.variant, selection)
        fun input(index: Int) = source.process(
            rawMmol = 6f, temperatureC = 34f, index = index,
            mode = tk.glucodata.drivers.sibionics.SibionicsAlgorithmMode.REPLAY,
            impedance = 2900f, eventTimeMs = start + index * 60_000L,
        )
        (1..9).forEach { input(it) }
        assertTrue(source.hasExactContinuation(10))
        registry.saveAlgorithmCheckpoint(context, sensor, 10, source.snapshot())
        val callback = driver()
        callback.restoreFromPersistence(context)
        SensorBluetooth.gattcallbacks.add(callback)
        (10..14).forEach { input(it) }
        assertTrue(source.hasExactContinuation(15))
        val clazz = SibionicsBleManager::class.java
        fun field(name: String) = clazz.getDeclaredField(name).apply { isAccessible = true }
        fun method(name: String) = clazz.getDeclaredMethod(name).apply { isAccessible = true }
        // Ordinary restoration of an exact local cursor is not a handoff.
        assertEquals(false, field("pendingHandoffLivePriority").getBoolean(callback))
        callback.stageHandoffCheckpoint(SibionicsRegistry.HandoffCheckpoint(start, 15, source.snapshot(), setup))
        method("consumeHandoffCheckpoint").invoke(callback)
        // No discovered peripheral yet: the real driver entry point must not
        // consume the reservation while its connection cannot be scheduled.
        assertEquals(false, callback.connectDevice(0))
        assertTrue(field("pendingHandoffLivePriority").getBoolean(callback))
        // The real connectDevice path begins the reservation only once its
        // shared connection request was scheduled. Simulate that boundary.
        method("beginPendingHandoffLivePriority").invoke(callback)
        assertEquals(15, field("lastIndex").getInt(callback))
        val before = field("rebuildGeneration").getLong(callback)
        val page = clazz.getDeclaredMethod("processChineseEntries", List::class.java).apply { isAccessible = true }
        fun entry(unreceived: Int) = tk.glucodata.drivers.sibionics.SibionicsProtocol.ChineseEntry(
            index = 14, rawTemperature = 340, rawImpedance = 2900, rawGlucose = 60,
            status = 0, numOfUnreceived = unreceived, addTimeSeconds = 0,
        )
        // Old history behind the accepted exact checkpoint is only journal
        // input. It cannot kick off the forced custom-model rebuild before
        // the first genuinely new local measurement.
        page.invoke(callback, listOf(entry(1)))
        assertEquals(before, field("rebuildGeneration").getLong(callback))
        assertEquals(15, field("lastIndex").getInt(callback))
        assertTrue(field("rebuildAfterNextSourceSample").getBoolean(callback))

        // A prior optional source-gap turn may still be pending. Preserve it,
        // but the ordinary 60-second polling path must request the live cursor.
        field("journalBackfillFromIndex").setInt(callback, 1)
        field("journalBackfillTurn").setBoolean(callback, true)
        val next = method("nextDataRequestIndex")
        assertEquals(15, next.invoke(callback))
        assertTrue(field("journalBackfillTurn").getBoolean(callback))
        // Repeated terminal flag from the sensor's previous index is not
        // accepted live; it must not end the reservation or schedule a rebuild.
        page.invoke(callback, listOf(entry(0)))
        assertEquals(before, field("rebuildGeneration").getLong(callback))
        assertEquals(15, next.invoke(callback))
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(60))
        assertEquals(15, next.invoke(callback))
        assertTrue(field("journalBackfillTurn").getBoolean(callback))

        // No real live measurement arrived: after the single bounded window,
        // let the normal pending gap/rebuild path resume. No cursor rewind.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(76))
        assertEquals(1, next.invoke(callback))
        assertEquals(15, field("lastIndex").getInt(callback))
        page.invoke(callback, listOf(entry(1)))
        assertTrue(field("rebuildGeneration").getLong(callback) > before)

        // The import that creates a callback also explicitly identifies its
        // incoming checkpoint. Its reservation is not repeated on restore.
        registry.noteProvisionedPeerCheckpoint(sensor, SibionicsRegistry.HandoffCheckpoint(start, 15, source.snapshot(), setup))
        val newlyProvisioned = driver()
        newlyProvisioned.restoreFromPersistence(context)
        assertTrue(field("pendingHandoffLivePriority").getBoolean(newlyProvisioned))
        val normalRestore = driver()
        normalRestore.restoreFromPersistence(context)
        assertEquals(false, field("pendingHandoffLivePriority").getBoolean(normalRestore))
    }

    @Test
    fun exactChineseHandoffArmsRealJournalGapAndAlternatesWithoutRewindingOrPublishingHistory() {
        val registry = SibionicsRegistry
        val context = Applic.app
        val now = System.currentTimeMillis()
        val start = now - 15 * 60_000L
        val variant = tk.glucodata.drivers.sibionics.SibionicsConstants.Variant.CHINESE
        val selection = tk.glucodata.drivers.sibionics.SibionicsAlgorithmSelection.ADAPTIVE_V2
        registry.saveVariant(context, sensor, variant)
        registry.saveShortCode(context, sensor, "46HU804EBJ4")
        registry.saveAlgorithmSensitivityOverride(context, sensor, 1.4f)
        registry.saveAlgorithmSelection(context, sensor, selection)
        registry.saveStartTimeMs(context, sensor, start)
        registry.saveProtocolMode(context, sensor, tk.glucodata.drivers.sibionics.SibionicsConstants.ProtocolMode.CHINESE)
        val setup = registry.localHandoffSetup(context, sensor)
        val source = tk.glucodata.drivers.sibionics.SibionicsAlgorithmContext(sensor)
        source.configure(setup.shortCode, 1.4f, variant, selection)
        fun input(index: Int) = source.process(6f, 34f, index,
            tk.glucodata.drivers.sibionics.SibionicsAlgorithmMode.REPLAY,
            impedance = 2900f, eventTimeMs = start + index * 60_000L)
        (1..9).forEach { input(it) }
        registry.saveAlgorithmCheckpoint(context, sensor, 10, source.snapshot())
        val callback = driver().also { it.restoreFromPersistence(context) }
        val clazz = SibionicsBleManager::class.java
        fun field(name: String) = clazz.getDeclaredField(name).apply { isAccessible = true }
        fun method(name: String) = clazz.getDeclaredMethod(name).apply { isAccessible = true }
        val journal = field("sampleJournal").get(callback) as tk.glucodata.drivers.sibionics.SibionicsSampleJournal
        fun sample(index: Int) = tk.glucodata.drivers.sibionics.SibionicsSourceSample(index,
            start + index * 60_000L, 6f, 34f, 2900f, variant.ordinal)
        journal.appendAll((1..11).map(::sample))
        (10..14).forEach { input(it) }
        val checkpoint = SibionicsRegistry.HandoffCheckpoint(start, 15, source.snapshot(), setup)
        callback.stageHandoffCheckpoint(checkpoint)
        method("consumeHandoffCheckpoint").invoke(callback)
        assertEquals(15, field("lastIndex").getInt(callback))
        val before = (field("algorithm").get(callback) as tk.glucodata.drivers.sibionics.SibionicsAlgorithmContext).snapshot()
        val rebuildGeneration = field("rebuildGeneration").getLong(callback)
        method("beginPendingHandoffLivePriority").invoke(callback)
        assertEquals(12, field("journalBackfillFromIndex").getInt(callback))
        val next = method("nextDataRequestIndex")
        assertEquals(12, next.invoke(callback))
        assertTrue(field("connectionRequestedBackfillPage").getBoolean(callback))
        val receive = clazz.getDeclaredMethod("handleChinese", tk.glucodata.drivers.sibionics.SibionicsProtocol.ParseResult::class.java)
            .apply { isAccessible = true }
        receive.invoke(callback, tk.glucodata.drivers.sibionics.SibionicsProtocol.ParseResult.ChineseData(listOf(
            tk.glucodata.drivers.sibionics.SibionicsProtocol.ChineseEntry(12, 340, 2900, 60, 0, 3, 0))))
        assertEquals(13, field("journalBackfillFromIndex").getInt(callback))
        assertTrue(journal.snapshot().any { it.index == 12 })
        assertEquals(15, field("lastIndex").getInt(callback))
        assertEquals(15, registry.loadLastIndex(context, sensor))
        assertEquals(-1, field("lastLiveIndexSeen").getInt(callback))
        assertEquals(14, field("lastLiveAlgorithmIndexSeen").getInt(callback))
        assertEquals(0, field("unrequestedPageConnections").getInt(callback))
        assertEquals(false, field("algorithmRehydrating").getBoolean(callback))
        assertEquals(rebuildGeneration, field("rebuildGeneration").getLong(callback))
        assertTrue(before.contentEquals((field("algorithm").get(callback) as tk.glucodata.drivers.sibionics.SibionicsAlgorithmContext).snapshot()))
        assertTrue(field("rebuildAfterNextSourceSample").getBoolean(callback))
        assertEquals(15, next.invoke(callback))
        assertEquals(false, field("connectionRequestedBackfillPage").getBoolean(callback))
        assertEquals(13, next.invoke(callback))

        // A fully present journal leaves the exact current request untouched.
        journal.appendAll((13..14).map(::sample))
        registry.noteProvisionedPeerCheckpoint(sensor, checkpoint)
        val complete = driver().also { it.restoreFromPersistence(context) }
        assertTrue(field("pendingHandoffLivePriority").getBoolean(complete))
        method("beginPendingHandoffLivePriority").invoke(complete)
        assertEquals(-1, field("journalBackfillFromIndex").getInt(complete))
        assertEquals(15, next.invoke(complete))

        // A stock algorithm must not start optional historical requests even
        // when an exact peer checkpoint crosses a genuine missing raw slot.
        journal.clear()
        val stock = tk.glucodata.drivers.sibionics.SibionicsAlgorithmSelection.STOCK
        registry.saveAlgorithmSelection(context, sensor, stock)
        val stockSource = tk.glucodata.drivers.sibionics.SibionicsAlgorithmContext(sensor)
        stockSource.configure(setup.shortCode, 1.4f, variant, stock)
        (1..14).forEach { index -> stockSource.process(6f, 34f, index,
            tk.glucodata.drivers.sibionics.SibionicsAlgorithmMode.REPLAY) }
        val stockCheckpoint = checkpoint.copy(state = stockSource.snapshot(), setup = registry.localHandoffSetup(context, sensor))
        registry.saveHandoffCheckpoint(context, sensor, stockCheckpoint)
        registry.noteProvisionedPeerCheckpoint(sensor, stockCheckpoint)
        val stockDriver = driver().also { it.restoreFromPersistence(context) }
        assertTrue(field("pendingHandoffLivePriority").getBoolean(stockDriver))
        method("beginPendingHandoffLivePriority").invoke(stockDriver)
        assertEquals(-1, field("journalBackfillFromIndex").getInt(stockDriver))
        assertEquals(15, next.invoke(stockDriver))
    }

    @Test
    fun rejectedHandoffKeepsPersistedAlgorithmSetupAndSameSensorRecord() {
        val registry = SibionicsRegistry
        val context = Applic.app
        val start = 1_760_000_000_000L
        val settings = registry.prefs(context)
        val localVariant = registry.loadVariant(context, sensor)
        val localCode = registry.loadShortCode(context, sensor)
        val record = "$sensor|AA:BB:CC:DD:EE:FF|test|${localVariant.id}|$localCode||"
        settings.edit().putStringSet(registry.HANDOFF_RECORDS_KEY, setOf(record)).commit()
        registry.saveStartTimeMs(context, sensor, start)
        val setup = registry.localHandoffSetup(context, sensor)
        val algorithm = tk.glucodata.drivers.sibionics.SibionicsAlgorithmContext(sensor)
        val sensitivity = tk.glucodata.drivers.sibionics.SibionicsSensitivity.sensitivityFor(
            setup.shortCode, setup.variant, setup.probeCode,
        )
        algorithm.configure(setup.shortCode, sensitivity, setup.variant, setup.selection)
        val state = algorithm.snapshot()
        registry.saveAlgorithmCheckpoint(context, sensor, 10, state)
        val callback = driver()
        callback.restoreFromPersistence(context)
        SensorBluetooth.gattcallbacks.add(callback)

        val entries = org.json.JSONArray()
        fun entry(key: String, type: String, value: Any) {
            entries.put(org.json.JSONObject().put("prefs", "tk.glucodata_preferences")
                .put("key", key).put("type", type).put("value", value))
        }
        entry("sibionics_managed_start_time_$sensor", "long", start)
        entry("sibionics_managed_last_index_$sensor", "int", 15)
        entry("sibionics_managed_algorithm_state_$sensor", "string", java.util.Base64.getEncoder().encodeToString(state))
        entry("sibionics_managed_algorithm_sensitivity_$sensor", "float", 1.44)
        entry("sibionics_managed_algorithm_selection_$sensor", "int", 8)
        entry("sibionics_managed_short_code_$sensor", "string", "DIFFERENT")
        val genericKey = "sibionics_managed_last_reading_time_$sensor"
        val priorReadingTime = settings.getLong(genericKey, 0L)
        entry(genericKey, "long", start + 40_000L)
        entry("sibionics_managed_sensors", "stringSet", org.json.JSONArray(listOf(record.replace(localCode, "DIFFERENT"))))
        val payload = org.json.JSONObject().put("version", 1).put("takeover", true).put("refresh", true)
            .put("managedSensorId", sensor).put("entries", entries).toString().toByteArray()
        assertEquals(false, ManagedSensorHandoff.applyIncomingForDirect(context, payload, sensor))
        assertEquals(priorReadingTime, settings.getLong(genericKey, 0L))
        assertEquals(null, registry.loadPendingHandoffCheckpoint(context, sensor))
        assertEquals(setup, registry.localHandoffSetup(context, sensor))
        assertEquals(setOf(record), settings.getStringSet(registry.HANDOFF_RECORDS_KEY, emptySet()))
        assertTrue(ManagedSensorHandoff.applyIncoming(context, payload))
        assertEquals(setup, registry.localHandoffSetup(context, sensor))
        assertEquals(setOf(record), settings.getStringSet(registry.HANDOFF_RECORDS_KEY, emptySet()))
        val consume = SibionicsBleManager::class.java.getDeclaredMethod("consumeHandoffCheckpoint").apply { isAccessible = true }
        consume.invoke(callback)
        assertEquals(10, registry.loadLastIndex(context, sensor))
        assertTrue(state.contentEquals(registry.loadAlgorithmState(context, sensor)!!))
    }

    @Test
    fun adoptionRechecksCursorAfterWaitingForConcurrentRebuildCommit() {
        val registry = SibionicsRegistry
        val context = Applic.app
        val start = 1_760_000_000_000L
        registry.saveStartTimeMs(context, sensor, start)
        val setup = registry.localHandoffSetup(context, sensor)
        val algorithm = tk.glucodata.drivers.sibionics.SibionicsAlgorithmContext(sensor)
        val sensitivity = tk.glucodata.drivers.sibionics.SibionicsSensitivity.sensitivityFor(
            setup.shortCode, setup.variant, setup.probeCode,
        )
        algorithm.configure(setup.shortCode, sensitivity, setup.variant, setup.selection)
        registry.saveAlgorithmCheckpoint(context, sensor, 10, algorithm.snapshot())
        val callback = driver()
        callback.restoreFromPersistence(context)
        val clazz = SibionicsBleManager::class.java
        val cursor = clazz.getDeclaredField("lastIndex").apply { isAccessible = true }
        val lock = clazz.getDeclaredField("algorithmLock").apply { isAccessible = true }.get(callback)
        val consume = clazz.getDeclaredMethod("consumeHandoffCheckpoint").apply { isAccessible = true }
        callback.stageHandoffCheckpoint(SibionicsRegistry.HandoffCheckpoint(start, 15, algorithm.snapshot(), setup))
        val error = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val finished = java.util.concurrent.CountDownLatch(1)
        val worker = Thread {
            try { consume.invoke(callback) }
            catch (t: Throwable) { error.set(t) }
            finally { finished.countDown() }
        }
        synchronized(lock) {
            // Hold the exact lock used by a rebuild commit while adoption
            // reaches the same boundary. A completed newer rebuild must win.
            val threads = java.lang.management.ManagementFactory.getThreadMXBean()
            val owner = Thread.currentThread().id
            val monitor = System.identityHashCode(lock)
            fun waitingForRebuildLock(): Boolean {
                val info = threads.getThreadInfo(worker.id) ?: return false
                return info.threadState == Thread.State.BLOCKED && info.lockOwnerId == owner &&
                    info.lockInfo?.identityHashCode == monitor
            }
            worker.start()
            val until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (!waitingForRebuildLock() && finished.count != 0L && System.nanoTime() < until) {
                Thread.sleep(1)
            }
            // A transient block on any unrelated monitor does not prove that
            // adoption reached the concurrent rebuild's commit boundary.
            assertTrue("adoption waits on the rebuild's exact monitor", waitingForRebuildLock())
            assertEquals(10, cursor.getInt(callback))
            cursor.setInt(callback, 20)
        }
        assertTrue(finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(null, error.get())
        assertEquals(20, cursor.getInt(callback))
        assertEquals(10, registry.loadLastIndex(context, sensor))
    }

    @Test
    fun rebuildCommitsRejectedFinalSourceAndDoesNotWriteAfterCursorAdvances() {
        val context = Applic.app
        val start = 1_760_000_000_000L
        val variant = tk.glucodata.drivers.sibionics.SibionicsConstants.Variant.CHINESE
        SibionicsRegistry.saveVariant(context, sensor, variant)
        SibionicsRegistry.saveShortCode(context, sensor, "46HU804EBJ4")
        SibionicsRegistry.saveAlgorithmSensitivityOverride(context, sensor, 1.4f)
        SibionicsRegistry.saveAlgorithmSelection(context, sensor,
            tk.glucodata.drivers.sibionics.SibionicsAlgorithmSelection.STOCK_CALIBRATED)
        SibionicsRegistry.saveStartTimeMs(context, sensor, start)
        ManagedSensorViewModeStore.write(context, sensor, 3)
        val callback = driver().also { it.restoreFromPersistence(context) }
        val clazz = SibionicsBleManager::class.java
        fun field(name: String) = clazz.getDeclaredField(name).apply { isAccessible = true }
        val cursor = field("lastIndex")
        val generation = field("rebuildGeneration")
        val journal = field("sampleJournal").get(callback) as tk.glucodata.drivers.sibionics.SibionicsSampleJournal
        val process = clazz.getDeclaredMethod("processEntry", Int::class.javaPrimitiveType,
            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType, Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        val rebuild = clazz.getDeclaredMethod("rebuildAlgorithmLocally", Long::class.javaPrimitiveType).apply { isAccessible = true }
        var adoptDuringReplay = false
        CalibrationAccess.register(object : CalibrationProvider {
            override fun hasActiveCalibration(isRawMode: Boolean, sensorId: String?) = true
            override fun getCalibratedValue(value: Float, timestamp: Long, isRawMode: Boolean,
                emitDiagnostics: Boolean, sensorId: String?) = value
            override fun getIntegratedCalibratedSeries(values: FloatArray, timestamps: LongArray,
                isRawMode: Boolean, sensorId: String?): FloatArray {
                if (adoptDuringReplay && values.size > 1) cursor.setInt(callback, 12)
                return FloatArray(values.size) { if (timestamps[it] == start + 8 * 60_000L) 18_000f else 102.6f }
            }
        })
        val bridgeField = HistoryRepositoryAccess::class.java.getDeclaredField("bridge").apply { isAccessible = true }
        val oldBridge = bridgeField.get(HistoryRepositoryAccess)
        var writes = 0
        HistoryRepositoryAccess.register(java.lang.reflect.Proxy.newProxyInstance(
            HistoryRepositoryBridge::class.java.classLoader, arrayOf(HistoryRepositoryBridge::class.java),
        ) { _, method, _ -> when (method.name) {
            "storeHistoryBatchBlocking" -> true.also { writes++ }
            else -> null
        } } as HistoryRepositoryBridge)
        try {
            for (index in 1..8) {
                val timestamp = start + index * 60_000L
                journal.append(tk.glucodata.drivers.sibionics.SibionicsSourceSample(index, timestamp, 8f, 34f, 1_000f, variant.ordinal))
                val emitted = process.invoke(callback, index, 8f, 144f, 34f, 1_000f, timestamp, true)
                if (index == 8) assertEquals(null, emitted) else assertTrue(emitted != null)
            }
            assertEquals(9, cursor.getInt(callback))
            val before = generation.getLong(callback)
            rebuild.invoke(callback, before)
            assertEquals(9, cursor.getInt(callback))
            assertEquals(9, SibionicsRegistry.loadLastIndex(context, sensor))
            assertEquals(7, field("lastLiveIndexSeen").getInt(callback))
            assertEquals(8, field("lastLiveAlgorithmIndexSeen").getInt(callback))
            assertEquals(before, generation.getLong(callback)) // unchanged input must not schedule another rebuild
            assertEquals(1, writes)
            adoptDuringReplay = true
            rebuild.invoke(callback, before)
            assertEquals(12, cursor.getInt(callback))
            assertEquals(1, writes) // stale result must not write history before rejecting the cursor
        } finally { bridgeField.set(HistoryRepositoryAccess, oldBridge) }
    }

    @Test
    fun liveDriverWinsAndSwitchingPrimaryUpdatesNativeDespiteZeroUiPointer() {
        val driver = driver()
        SensorBluetooth.gattcallbacks.add(driver)
        SibionicsExportNative.modes[sensor] = 0
        driver.viewMode = 2
        // Deliberately stale preference: the live driver is the UI's first source.
        ManagedSensorViewModeStore.write(Applic.app, sensor, 1)
        assertEquals(0L, driver.getManagedUiSnapshot().dataptr)
        assertEquals(2, CurrentDisplaySource.resolveViewModeForNativeExport(sensor, 0))

        assertTrue(CurrentDisplaySource.setViewModeForSensor(sensor, 3))

        assertEquals(3, driver.viewMode)
        assertEquals(3, SibionicsExportNative.modes[sensor])
        assertEquals(3, CurrentDisplaySource.resolveViewModeForSensor(sensor))
        assertEquals(3, CurrentDisplaySource.resolveViewModeForNativeExport(sensor, 0))
    }

    @Test
    fun changingModeWithoutALiveDriverUpdatesTheExistingMirror() {
        SibionicsExportNative.modes[sensor] = 0
        assertTrue(CurrentDisplaySource.setViewModeForSensor(sensor, 1))
        assertEquals(1, SibionicsExportNative.modes[sensor])
        assertEquals(1, CurrentDisplaySource.resolveViewModeForNativeExport(sensor, 0))
    }

    @Test
    fun savedModeSurvivesDriverRestartAndMirrorRecreation() {
        val first = driver()
        first.viewMode = 3 // no shell exists yet
        assertTrue(SibionicsExportNative.modes.isEmpty())
        val restarted = driver()
        assertEquals(3, restarted.viewMode)
        assertEquals(3, CurrentDisplaySource.resolveViewModeForNativeExport(sensor, 0))
        SibionicsExportNative.modes[sensor] = 0
        restarted.restoreFromPersistence(Applic.app)
        assertEquals(3, SibionicsExportNative.modes[sensor])

        // Exercise the production mirror entry point without BLE protocol traffic.
        SibionicsExportNative.modes.clear()
        val readingClass = Class.forName("tk.glucodata.drivers.sibionics.SibionicsBleManager\$EmittedReading")
        val constructor = readingClass.declaredConstructors.single { it.parameterCount == 8 }
            .apply { isAccessible = true }
        val reading = constructor.newInstance(1_760_000_000_000L, 110f, 160f, 32f, 1000f, 1, true, null)
        val mirror = SibionicsBleManager::class.java.getDeclaredMethod("mirrorReadingsIntoNative", List::class.java)
            .apply { isAccessible = true }
        assertEquals(true, mirror.invoke(restarted, listOf(reading)))
        assertEquals(3, SibionicsExportNative.modes[sensor])
    }

    @Test
    fun nativeOnlySensorsKeepTheirModeAndAnotherSensorsChoiceCannotOverrideIt() {
        ManagedSensorViewModeStore.write(Applic.app, sensor, 3)
        for (nativeMode in 0..3) {
            assertEquals(nativeMode, CurrentDisplaySource.resolveViewModeForNativeExport("LEGACY:0683013AQT9", nativeMode))
            assertEquals(nativeMode, CurrentDisplaySource.resolveViewModeForNativeExport(null, nativeMode))
        }
        // A saved Auto choice must also override a stale native Raw mode.
        ManagedSensorViewModeStore.write(Applic.app, sensor, 0)
        assertEquals(0, CurrentDisplaySource.resolveViewModeForNativeExport(sensor, 3))
    }

    @Test
    fun nativeBridgeResolvesSelectedModeButExplicitModeBackfillKeepsItsContract() {
        CalibrationAccess.register(object : CalibrationProvider {
            override fun hasActiveCalibration(isRawMode: Boolean, sensorId: String?): Boolean {
                assertEquals(sensor, sensorId)
                return true
            }
            override fun getCalibratedValue(value: Float, timestamp: Long, isRawMode: Boolean,
                emitDiagnostics: Boolean, sensorId: String?): Float = value + if (isRawMode) -20f else 15f
        })
        for (mode in 0..3) {
            ManagedSensorViewModeStore.write(Applic.app, sensor, mode)
            val expected = if (mode == 1 || mode == 3) 140 else 125
            assertEquals(expected, NightscoutCalibration.resolveNativeExportedValueMgdl(sensor, 0, 110, 89, 1L))
            assertEquals(expected, NightscoutCalibration.getNightscoutCalibrationOverride(sensor, 0, 110, 89, 1L))
            assertEquals(125, NightscoutCalibration.resolveExportedValueMgdl(sensor, 0, 110, 89, 1L))
        }
        assertEquals(110, NightscoutCalibration.resolveNativeExportedValueMgdl(sensor, 0, 110, 0, 1L))
    }
}

@Implements(value = Natives::class, callThroughByDefault = false)
class SibionicsExportNative {
    companion object {
        val modes = mutableMapOf<String, Int>()
        @JvmStatic @Implementation fun __staticInitializer__() {}
        @JvmStatic @Implementation fun setSensorViewMode(id: String, mode: Int): Boolean {
            if (!modes.containsKey(id)) return false
            modes[id] = mode
            return true
        }
        @JvmStatic @Implementation fun ensureSensorShell(id: String, start: Long): Long {
            modes.putIfAbsent(id, 0)
            return start
        }
        @JvmStatic @Implementation fun hasSensorStreamCapacity(id: String, count: Int) = true
        @JvmStatic @Implementation fun addGlucoseStreamBatchWithRawTemp(
            times: LongArray, values: FloatArray, raws: FloatArray, temperatures: FloatArray, id: String,
        ): Int {
            assertEquals(3, modes[id]) // mode is restored before any batch becomes exportable
            return times.size
        }
    }
}
