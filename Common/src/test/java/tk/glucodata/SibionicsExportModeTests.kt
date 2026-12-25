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
        entry("sibionics_managed_sensors", "stringSet", org.json.JSONArray(listOf(record.replace(localCode, "DIFFERENT"))))
        val payload = org.json.JSONObject().put("version", 1).put("takeover", true).put("refresh", true)
            .put("managedSensorId", sensor).put("entries", entries).toString().toByteArray()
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
            worker.start()
            val until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (worker.state != Thread.State.BLOCKED && finished.count != 0L && System.nanoTime() < until) {
                Thread.yield()
            }
            assertEquals(Thread.State.BLOCKED, worker.state)
            assertEquals(10, cursor.getInt(callback))
            cursor.setInt(callback, 20)
        }
        assertTrue(finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(null, error.get())
        assertEquals(20, cursor.getInt(callback))
        assertEquals(10, registry.loadLastIndex(context, sensor))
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
