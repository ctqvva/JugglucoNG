package tk.glucodata.drivers.medtrum

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implements
import tk.glucodata.Applic
import tk.glucodata.Log
import tk.glucodata.ManagedCurrentSensor
import tk.glucodata.ManagedSensorHandoff
import tk.glucodata.Natives
import tk.glucodata.SensorBluetooth
import tk.glucodata.SensorIdentity
import tk.glucodata.SensorOwnershipRuntime
import tk.glucodata.SuperGattCallback

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = MedtrumHandoffTests.TestApplication::class,
    shadows = [MedtrumHandoffTests.NativeSink::class],
)
@ConscryptMode(ConscryptMode.Mode.OFF)
class MedtrumHandoffTests {

    class TestApplication : Applic() {
        override fun onCreate() {}
    }

    @Implements(value = Natives::class, callThroughByDefault = false)
    class NativeSink

    private lateinit var context: Context
    private val serialLong = 493008040L
    private val sensorId = MedtrumPersistence.canonicalSensorId(serialLong)

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext<TestApplication>()
        Applic.app = context as Applic
        Log.doLog = false
        MedtrumPersistence.clear(context)
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().clear().commit()
        ManagedCurrentSensor.clear()
        SensorBluetooth.gattcallbacks.clear()
        clearOwnershipLocalReadings()
        SensorIdentity.invalidateCaches()
    }

    @After
    fun tearDown() {
        MedtrumPersistence.clear(context)
        ManagedCurrentSensor.clear()
        SensorBluetooth.gattcallbacks.clear()
        clearOwnershipLocalReadings()
        SensorIdentity.invalidateCaches()
    }

    private fun clearOwnershipLocalReadings() {
        listOf("localReadings", "localReadingSeenAt").forEach { fieldName ->
            val field = SensorOwnershipRuntime::class.java.getDeclaredField(fieldName)
            field.isAccessible = true
            (field.get(SensorOwnershipRuntime) as MutableMap<*, *>).clear()
        }
    }

    @Test
    fun handoffTransfersMedtrumSetupAndCreatesCallbackOnWatch() {
        val startMs = 1_795_000_000_000L
        MedtrumPersistence.setSerialNumber(context, serialLong)
        MedtrumPersistence.setSensorId(context, sensorId)
        MedtrumPersistence.setLastBtAddress(context, "AA:BB:CC:DD:EE:FF")
        MedtrumPersistence.setLegacyAuth(context, true)
        MedtrumPersistence.setSensorStartMs(context, startMs)
        MedtrumPersistence.setSessionKey(context, "patch-42:100")
        MedtrumPersistence.setPendingArchive(context, "archive-old", startMs - 1000L)
        ManagedCurrentSensor.set(sensorId)
        SensorIdentity.invalidateCaches()

        val payload = ManagedSensorHandoff.createOutgoingPayload(context, refresh = true)
        val jsonText = String(payload, Charsets.UTF_8)
        assertTrue(jsonText.contains(MedtrumPersistence.PREFS_NAME))
        assertFalse(jsonText.contains("medtrum_pending_calibration_archive"))

        // Simulate a fresh watch with no Medtrum preferences yet.
        MedtrumPersistence.clear(context)
        ManagedCurrentSensor.clear()
        SensorIdentity.invalidateCaches()
        assertEquals("", MedtrumPersistence.getSensorId(context))

        assertTrue(ManagedSensorHandoff.applyIncoming(context, payload))

        assertEquals(serialLong, MedtrumPersistence.getSerialNumber(context))
        assertEquals(sensorId, MedtrumPersistence.getSensorId(context))
        assertEquals("AA:BB:CC:DD:EE:FF", MedtrumPersistence.getLastBtAddress(context))
        assertTrue(MedtrumPersistence.isLegacyAuth(context))
        assertEquals(startMs, MedtrumPersistence.getSensorStartMs(context))
        assertEquals("patch-42:100", MedtrumPersistence.getSessionKey(context))
        assertEquals("", MedtrumPersistence.getPendingArchive(context))
        assertEquals(sensorId, ManagedCurrentSensor.get())

        val callback = MedtrumIdentityAdapter.createManagedCallback(context, sensorId, 0L)
        assertNotNull("watch must reconstruct MedtrumBleManager after handoff", callback)
        assertEquals("AA:BB:CC:DD:EE:FF", callback?.mActiveDeviceAddress)
    }

    @Test
    fun handoffClearsStaleFieldsWhenReplacingAnInactiveMedtrumTransmitter() {
        // Phone has a newer Medtrum transmitter with no learned address/auth/session yet.
        MedtrumPersistence.setSerialNumber(context, serialLong)
        MedtrumPersistence.setSensorId(context, sensorId)
        ManagedCurrentSensor.set(sensorId)
        SensorIdentity.invalidateCaches()

        val payload = ManagedSensorHandoff.createOutgoingPayload(context, refresh = true)

        // Watch held an older, inactive Medtrum transmitter with leftover fields.
        val oldSerial = 177195435L
        MedtrumPersistence.setSerialNumber(context, oldSerial)
        MedtrumPersistence.setSensorId(context, MedtrumPersistence.canonicalSensorId(oldSerial))
        MedtrumPersistence.setLastBtAddress(context, "11:22:33:44:55:66")
        MedtrumPersistence.setLegacyAuth(context, true)
        MedtrumPersistence.setSensorStartMs(context, 1_700_000_000_000L)
        MedtrumPersistence.setSessionKey(context, "old-session")
        MedtrumPersistence.setPendingArchive(context, "old-archive", 1_700_000_000_000L)
        ManagedCurrentSensor.clear()
        SensorIdentity.invalidateCaches()

        assertTrue(ManagedSensorHandoff.applyIncoming(context, payload))

        assertEquals(serialLong, MedtrumPersistence.getSerialNumber(context))
        assertEquals(sensorId, MedtrumPersistence.getSensorId(context))
        assertEquals("", MedtrumPersistence.getLastBtAddress(context))
        assertFalse(MedtrumPersistence.isLegacyAuth(context))
        assertEquals(0L, MedtrumPersistence.getSensorStartMs(context))
        assertEquals("", MedtrumPersistence.getSessionKey(context))
        assertEquals("", MedtrumPersistence.getPendingArchive(context))
    }

    @Test
    fun handoffDoesNotExportMedtrumWhenAnotherSensorIsSelected() {
        MedtrumPersistence.setSerialNumber(context, serialLong)
        MedtrumPersistence.setSensorId(context, sensorId)
        MedtrumPersistence.setLastBtAddress(context, "AA:BB:CC:DD:EE:FF")
        val otherSensor = "SIBI:46HU804EBJ4"
        SensorBluetooth.gattcallbacks.add(object : SuperGattCallback(otherSensor, 0L, 4) {
            override fun matchDeviceName(deviceName: String?, address: String?): Boolean = false
            override fun getService(): java.util.UUID? = null
        })
        ManagedCurrentSensor.set(otherSensor)
        SensorIdentity.invalidateCaches()

        val payload = ManagedSensorHandoff.createOutgoingPayload(context, refresh = true)
        val jsonText = String(payload, Charsets.UTF_8)
        assertFalse(jsonText.contains(MedtrumPersistence.PREFS_NAME))
    }

    @Test
    fun handoffDoesNotOverwriteActiveLocalMedtrumSession() {
        val otherSerial = 177195435L
        val otherId = MedtrumPersistence.canonicalSensorId(otherSerial)
        MedtrumPersistence.setSerialNumber(context, otherSerial)
        MedtrumPersistence.setSensorId(context, otherId)
        MedtrumPersistence.setLastBtAddress(context, "11:22:33:44:55:66")
        ManagedCurrentSensor.set(otherId)
        SensorIdentity.invalidateCaches()

        val payload = ManagedSensorHandoff.createOutgoingPayload(context, refresh = true)

        // Watch is actively reading its own Medtrum sensor locally.
        MedtrumPersistence.setSerialNumber(context, serialLong)
        MedtrumPersistence.setSensorId(context, sensorId)
        MedtrumPersistence.setLastBtAddress(context, "AA:BB:CC:DD:EE:FF")
        ManagedCurrentSensor.set(sensorId)
        val activeCallback = object : SuperGattCallback(sensorId, 0L, 4) {
            override fun connectsPerReading(): Boolean = true
            override fun matchDeviceName(deviceName: String?, address: String?): Boolean = false
            override fun getService(): java.util.UUID? = null
        }
        SensorBluetooth.gattcallbacks.add(activeCallback)
        SensorOwnershipRuntime.noteLocalReading(sensorId, System.currentTimeMillis())
        SensorIdentity.invalidateCaches()

        ManagedSensorHandoff.applyIncoming(context, payload)

        assertEquals(serialLong, MedtrumPersistence.getSerialNumber(context))
        assertEquals(sensorId, MedtrumPersistence.getSensorId(context))
        assertEquals("AA:BB:CC:DD:EE:FF", MedtrumPersistence.getLastBtAddress(context))
        assertEquals(sensorId, ManagedCurrentSensor.get())
    }
}
