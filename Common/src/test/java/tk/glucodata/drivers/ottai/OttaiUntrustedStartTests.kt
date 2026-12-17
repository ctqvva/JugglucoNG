package tk.glucodata.drivers.ottai

import android.bluetooth.BluetoothGatt
import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.math.abs
import java.lang.reflect.Proxy
import tk.glucodata.Applic
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.HistoryRepositoryBridge
import tk.glucodata.SuperGattCallback

/** History is dated only from a start the driver can trust. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OttaiRemovalTestApplication::class,
    shadows = [OttaiRemovalNatives::class, OttaiRecoveryGatt::class])
class OttaiUntrustedStartTests {
    private val start = 1_793_223_480_000L
    private val minute = 60_000L
    private lateinit var manager: OttaiBleManager

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication() as Applic
        Applic.app = context
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().clear().commit()
        OttaiRemovalNatives.reset()
        OttaiRecoveryGatt.requests.clear()
        manager = OttaiBleManager("70D07EDCB416", 0L)
        set("materials", OttaiRegistry.DeviceMaterials("", "x", "", start, "E1.1.4", 0))
    }

    @After
    fun tearDown() {
        field(SuperGattCallback::class.java, "stop").setBoolean(manager, true)
        manager.close()
    }

    @Test
    fun historyIsNotDatedFromTheProvisionalStart() {
        // A sensor activated in the vendor app: the cloud has no start, only a guess from cgm-info.
        set("materials", (get("materials") as OttaiRegistry.DeviceMaterials).copy(activeTimeMs = 0L))
        set("provisionalActiveTimeMs", System.currentTimeMillis() - 2 * 3_600_000L)
        assertEquals(0L, invoke("resolveSampleTimeMs", reading(5), false, 0L))
        assertFalse(invoke("canJudgeHistory") as Boolean)
        streaming()
        invoke("runInitialHistoryBackfill")
        // Nothing requested yet; the next live read anchors the start and the probe retries.
        assertTrue(OttaiRecoveryGatt.requests.isEmpty())
        assertEquals(1, get("initialHistoryAttempt"))
        assertEquals(0L, get("streamStartTimeMs"))
    }

    @Test
    fun aConfirmedStartStillDatesHistory() {
        assertEquals(start + 5 * minute, invoke("resolveSampleTimeMs", reading(5), false, 0L))
        assertTrue(invoke("canJudgeHistory") as Boolean)
    }

    @Test
    fun aConfirmedStartDatesHistoryBeforeAnyLiveFrame() {
        val confirmed = System.currentTimeMillis() - 2 * 3_600_000L
        set("materials", (get("materials") as OttaiRegistry.DeviceMaterials).copy(activeTimeMs = confirmed))
        streaming()
        val bridge = field(HistoryRepositoryAccess::class.java, "bridge")
        val oldBridge = bridge.get(HistoryRepositoryAccess)
        // An empty store: everything since the start is missing.
        HistoryRepositoryAccess.register(Proxy.newProxyInstance(
            HistoryRepositoryBridge::class.java.classLoader, arrayOf(HistoryRepositoryBridge::class.java),
        ) { _, method, _ -> if (method.name.endsWith("TimestampsForSensorBlocking")) LongArray(0) else null } as HistoryRepositoryBridge)
        try {
            invoke("runInitialHistoryBackfill")
        } finally {
            bridge.set(HistoryRepositoryAccess, oldBridge)
        }
        // No probe for a live read: the confirmed start anchors the history range at once.
        assertEquals(0, get("initialHistoryAttempt"))
        assertEquals(confirmed, get("streamStartTimeMs"))
        assertEquals(0, OttaiRecoveryGatt.requests.firstOrNull()?.first)
        assertEquals(confirmed + 30 * minute, invoke("resolveSampleTimeMs", reading(30), false, 0L))
    }

    @Test
    fun aVendorStartedSensorIsDatedFromItsFirstLiveFrameEvenWhenThatFrameIsLate() {
        val now = System.currentTimeMillis()
        // Started two days ago in the vendor app; cgm-info says two hours.
        val trueStart = now - 2_885 * minute
        val provisional = now - 2 * 3_600_000L
        set("materials", (get("materials") as OttaiRegistry.DeviceMaterials).copy(activeTimeMs = 0L))
        set("provisionalActiveTimeMs", provisional)
        // The first live frame comes 40 s late; its own time is the provisional plus its runtime.
        live(2_880, trueStart + 2_880 * minute + 40_000L, provisional)
        assertTrue(invoke("canJudgeHistory") as Boolean)
        assertEquals(trueStart + 40_000L, get("streamStartTimeMs"))
        // Two frames on time take the delay back, and confirm a start near the true one.
        live(2_881, trueStart + 2_881 * minute + 4_000L, provisional)
        live(2_882, trueStart + 2_882 * minute + 4_000L, provisional)
        assertEquals(trueStart + 4_000L, get("streamStartTimeMs"))
        val confirmed = (get("materials") as OttaiRegistry.DeviceMaterials).activeTimeMs
        assertTrue("confirmed $confirmed vs $trueStart", abs(confirmed - trueStart) <= minute)
        // History is dated from that anchor, not from the provisional.
        assertEquals(trueStart + 4_000L + 100 * minute, invoke("resolveSampleTimeMs", reading(100), false, 0L))
    }

    // The wall clock at the last frame, net of clock steps: elapsedRealtime keeps pace with it.
    private var lastWallMs = 0L

    /** A live frame arriving at [arrivalMs] after the phone clock was stepped by [stepMs]. */
    private fun live(n: Int, arrivalMs: Long, activeTimeMs: Long, stepMs: Long = 0L): Any? {
        val wallMs = arrivalMs - stepMs
        if (lastWallMs > 0L) {
            assertTrue("elapsedRealtime cannot go back", wallMs >= lastWallMs)
            ShadowSystemClock.advanceBy(Duration.ofMillis(wallMs - lastWallMs))
        }
        lastWallMs = wallMs
        val r = OttaiReading(OttaiRecord(n, 0, n * 60, 13_411, 33.8, ByteArray(12)), 7.2, activeTimeMs + n * minute, true)
        return invoke("emitReading", r, true, arrivalMs, listOf(r), 0, false)
    }

    private fun streaming() {
        set("phase", OttaiBleManager::class.java.declaredClasses.single { it.simpleName == "Phase" }
            .enumConstants!!.single { it.toString() == "STREAMING" })
        set("sessionKeyHex", "00".repeat(16))
        set("commandStatus", 3)
        field(SuperGattCallback::class.java, "mBluetoothGatt").set(manager, Shadow.newInstanceOf(BluetoothGatt::class.java))
    }

    private fun reading(n: Int) = OttaiReading(
        OttaiRecord(n, 0, n * 60, 13_411, 33.8, ByteArray(12)), 7.2, start + n * minute, true,
    )

    private fun field(type: Class<*>, name: String) = type.getDeclaredField(name).apply { isAccessible = true }
    // Trailing parameters the caller leaves out (optional callbacks) are passed as null.
    private fun invoke(name: String, vararg args: Any): Any? {
        val method = OttaiBleManager::class.java.declaredMethods.single { it.name == name }.apply { isAccessible = true }
        return method.invoke(manager, *args, *arrayOfNulls<Any>(method.parameterCount - args.size))
    }
    private fun set(name: String, value: Any) = field(OttaiBleManager::class.java, name).set(manager, value)
    private fun get(name: String): Any? = field(OttaiBleManager::class.java, name).get(manager)
}
