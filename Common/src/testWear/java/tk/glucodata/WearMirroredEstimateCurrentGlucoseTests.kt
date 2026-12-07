package tk.glucodata

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.glucosecomplication.GlucoseComplicationData
import java.io.File

/**
 * End-to-end Wear verification that fresh synchronized Futan estimates flow through
 * [CurrentGlucoseSource] -> [CurrentDisplaySource] -> [GlucoseComplicationData]
 * (shared by complications, WatchRenderer watchface, GlucoseTileService tiles,
 * WearOngoingActivity and MainScreen) without writing estimates into native storage,
 * while calibration anchoring stays on authoritative readings.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = WearMirroredEstimateCurrentGlucoseTests.TestApp::class,
    shadows = [
        WearMirroredEstimateCurrentGlucoseTests.ShadowWearNatives::class,
        WearMirroredEstimateCurrentGlucoseTests.ShadowNoRefresh::class,
    ],
)
@ConscryptMode(ConscryptMode.Mode.OFF)
class WearMirroredEstimateCurrentGlucoseTests {

    class TestApp : Applic() {
        override fun onCreate() = Unit
    }

    @Implements(UiRefreshBus::class)
    class ShadowNoRefresh {
        companion object {
            @JvmStatic @Implementation fun requestDataRefresh() = Unit
            @JvmStatic @Implementation fun requestStatusRefresh() = Unit
        }
    }

    @Implements(Natives::class, callThroughByDefault = false)
    class ShadowWearNatives {
        companion object {
            var selectedSensor: String? = null
            var latestGlobal: strGlucose? = null
            val latestBySensor = LinkedHashMap<String, strGlucose>()
            val historyBySensor = LinkedHashMap<String, LongArray>()

            fun reset() {
                selectedSensor = null
                latestGlobal = null
                latestBySensor.clear()
                historyBySensor.clear()
            }

            @JvmStatic @Implementation fun __staticInitializer__() {}
            @JvmStatic @Implementation fun lastsensorname(): String? = selectedSensor
            @JvmStatic @Implementation fun activeSensors(): Array<String> =
                listOfNotNull(selectedSensor).toTypedArray()
            @JvmStatic @Implementation fun lastglucose(): strGlucose? = latestGlobal
            @JvmStatic @Implementation fun lastglucoseForSensor(serial: String?): strGlucose? =
                if (serial == null) null else latestBySensor[serial]
            @JvmStatic @Implementation fun getGlucoseHistoryForSensor(serial: String?, startSec: Long): LongArray? =
                if (serial == null) null else historyBySensor[serial]
            @JvmStatic @Implementation fun getSensorUiSnapshot(serial: String?): LongArray? = null
        }
    }

    private val futanSerial = "CB123412750817"
    private val otherSerial = "LIBRE_PEER_01"
    private var previousApp: Applic? = null
    private var previousUnit: Int = 0
    private lateinit var storeFile: File

    @Before
    fun setUp() {
        previousApp = Applic.app
        previousUnit = Applic.unit
        Applic.app = RuntimeEnvironment.getApplication() as TestApp
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().clear().commit()
        Applic.unit = 0
        storeFile = File.createTempFile("wear_mirrored_current_test", ".bin").apply { delete() }
        WearEstimateHistoryStore.fileOverrideForTests = storeFile
        WearEstimateHistoryStore.clearForTests()
        ShadowWearNatives.reset()
        SuperGattCallback.previousglucose = null
        SuperGattCallback.previousglucosereading = null
        SuperGattCallback.previousglucosevalue = 0f
        SuperGattCallback.previousglucosesensorid = null
        ManagedCurrentSensor.clear()
        SensorBluetooth.gattcallbacks.clear()
        SensorIdentity.invalidateCaches()
    }

    @After
    fun tearDown() {
        WearEstimateHistoryStore.clearForTests()
        WearEstimateHistoryStore.fileOverrideForTests = null
        storeFile.delete()
        ShadowWearNatives.reset()
        SuperGattCallback.previousglucose = null
        SuperGattCallback.previousglucosereading = null
        SuperGattCallback.previousglucosevalue = 0f
        SuperGattCallback.previousglucosesensorid = null
        ManagedCurrentSensor.clear()
        SensorBluetooth.gattcallbacks.clear()
        SensorIdentity.invalidateCaches()
        Applic.unit = previousUnit
        Applic.app = previousApp
    }

    @Test
    fun mirroredWatchCurrentGlucoseSourceAndComplicationsSurfaceFreshEstimateWhileCalibrationStaysAuthoritative() {
        val nowSec = System.currentTimeMillis() / 1000L
        val authSec = nowSec - 180L
        val estSec = nowSec - 30L
        val authMs = authSec * 1000L
        val estMs = estSec * 1000L

        // Watch has a 3-minute-old authoritative native reading for Futan (no local Futan driver).
        ShadowWearNatives.selectedSensor = futanSerial
        val authNative = strGlucose(authMs, "120", futanSerial, 0f, 1, 0)
        ShadowWearNatives.latestGlobal = authNative
        ShadowWearNatives.latestBySensor[futanSerial] = authNative
        ShadowWearNatives.historyBySensor[futanSerial] = longArrayOf(authSec, 1200L, 0L)

        // Companion watch receives a fresh EST1 estimate chunk from the phone (non-final -> coalesced IO).
        val estOnlyChunk = WearSync2.encodeChunk(
            serial = futanSerial,
            triples = LongArray(0),
            offset = 0,
            count = 0,
            final = false,
            libre3Grid = 0L,
            includeSealedTrailer = false,
            freezeEnabled = false,
            sealedMgdl10 = null,
            sealedViewModes = null,
            estimates = listOf(WearSync2.EstimateWireEntry(estSec, 1420, 0)),
        )
        WearSync2.handleChunkNow(estOnlyChunk, readsLocallyOverride = false)
        assertEquals(0, WearEstimateHistoryStore.writeCountForTests)

        // 1. CurrentGlucoseSource returns the fresh mirrored estimate (mg/dL) with SENSOR_ESTIMATE provenance.
        Applic.unit = 0
        val currentMgdl = CurrentGlucoseSource.getFresh(15 * 60_000L, futanSerial)
        assertNotNull(currentMgdl)
        assertEquals(estMs, currentMgdl!!.timeMillis)
        assertEquals(142.0f, currentMgdl.numericValue, 0.01f)
        assertEquals(GlucoseReadingSource.SENSOR_ESTIMATE, currentMgdl.source)

        // 2. CurrentDisplaySource.resolveCurrent surfaces the fresh estimate.
        val display = CurrentDisplaySource.resolveCurrent(15 * 60_000L, futanSerial)
        assertNotNull(display)
        assertEquals(estMs, display!!.timeMillis)
        assertEquals(142.0f, display.primaryValue, 0.01f)
        assertEquals(GlucoseReadingSource.SENSOR_ESTIMATE, display.source)

        // 3. Shared complication / watchface / tile consumer (GlucoseComplicationData.currentReading)
        //    immediately sees the fresh 142 mg/dL estimate instead of sticking on 120 mg/dL!
        val complication = GlucoseComplicationData.currentReading(futanSerial)
        assertNotNull(complication)
        assertEquals(estMs, complication!!.timeMillis)
        assertEquals(142.0f, complication.value, 0.01f)

        // 4. mmol/L unit conversion is preserved across CurrentGlucoseSource and GlucoseComplicationData.
        Applic.unit = 1
        val currentMmol = CurrentGlucoseSource.getFresh(15 * 60_000L, futanSerial)
        assertNotNull(currentMmol)
        assertEquals(142.0f / 18.0182f, currentMmol!!.numericValue, 0.01f)
        assertEquals(GlucoseReadingSource.SENSOR_ESTIMATE, currentMmol.source)
        val complicationMmol = GlucoseComplicationData.currentReading(futanSerial)
        assertNotNull(complicationMmol)
        assertEquals(estMs, complicationMmol!!.timeMillis)
        assertEquals(142.0f / 18.0182f, complicationMmol.value, 0.1f)
        Applic.unit = 0

        // 5. Calibration anchoring (resolveCurrentMeasured) ignores estimates and stays on authoritative 120 mg/dL.
        val measured = CurrentDisplaySource.resolveCurrentMeasured(15 * 60_000L, futanSerial)
        assertNotNull(measured)
        assertEquals(authMs, measured!!.timeMillis)
        assertEquals(120.0f, measured.primaryValue, 0.01f)
        assertFalse(measured.source == GlucoseReadingSource.SENSOR_ESTIMATE)

        // 6. Selected sensor isolation: selecting another sensor never returns Futan's estimate.
        val peerNative = strGlucose(authMs, "105", otherSerial, 0f, 1, 0)
        ShadowWearNatives.latestBySensor[otherSerial] = peerNative
        val peerCurrent = CurrentGlucoseSource.getFresh(15 * 60_000L, otherSerial)
        assertNotNull(peerCurrent)
        assertEquals(otherSerial, peerCurrent!!.sensorId)
        assertEquals(105.0f, peerCurrent.numericValue, 0.01f)
        assertEquals("native", peerCurrent.source)

        // 7. Freshness guard rejects estimate older than caller's maxAge.
        assertNull(CurrentGlucoseSource.getFresh(5_000L, futanSerial))

        // 8. Authoritative precedence: when a newer authoritative native reading arrives, it supersedes the estimate.
        val newerAuthSec = nowSec - 5L
        val newerAuthMs = newerAuthSec * 1000L
        val newerAuth = strGlucose(newerAuthMs, "148", futanSerial, 0f, 2, 0)
        ShadowWearNatives.latestGlobal = newerAuth
        ShadowWearNatives.latestBySensor[futanSerial] = newerAuth
        ShadowWearNatives.historyBySensor[futanSerial] = longArrayOf(authSec, 1200L, 0L, newerAuthSec, 1480L, 0L)

        val afterAuth = CurrentGlucoseSource.getFresh(15 * 60_000L, futanSerial)
        assertNotNull(afterAuth)
        assertEquals(newerAuthMs, afterAuth!!.timeMillis)
        assertEquals(148.0f, afterAuth.numericValue, 0.01f)
        assertEquals("native", afterAuth.source)

        val complicationAfterAuth = GlucoseComplicationData.currentReading(futanSerial)
        assertNotNull(complicationAfterAuth)
        assertEquals(newerAuthMs, complicationAfterAuth!!.timeMillis)
        assertEquals(148.0f, complicationAfterAuth.value, 0.01f)
    }
}
