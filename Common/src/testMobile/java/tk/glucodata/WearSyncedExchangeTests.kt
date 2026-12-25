package tk.glucodata

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = WearSyncedExchangeTests.TestApplication::class,
    shadows = [WearSyncedExchangeTests.NativeInputs::class, WearSyncedExchangeTests.CompanionOn::class,
        WearSyncedExchangeTests.ExchangeSink::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class WearSyncedExchangeTests {
    class TestApplication : Applic() {
        override fun onCreate() {}
    }

    @Implements(value = GoogleServices::class, callThroughByDefault = true)
    class CompanionOn {
        companion object {
            @JvmStatic @Implementation fun isPlayServicesAvailable(context: Context?): Boolean = true
        }
    }

    @Implements(value = Natives::class, callThroughByDefault = false)
    class NativeInputs {
        companion object {
            var primary: String? = null
            var sensors = emptyArray<String>()
            val imports = mutableListOf<String>()
            var nightscoutWakes = 0
            @JvmStatic @Implementation fun getSoundType() = 0
            @JvmStatic @Implementation fun lastsensorname(): String? = primary
            @JvmStatic @Implementation fun activeSensors(): Array<String> = sensors
            @JvmStatic @Implementation fun getuseuploader() = true
            @JvmStatic @Implementation fun wakeNightscoutForLiveReading(source: String, timestamp: Long): Boolean {
                nightscoutWakes++
                return true
            }
            @JvmStatic @Implementation fun importWearGlucoseStreamBatchWithRawTemp(
                times: LongArray, glucose: FloatArray, raws: FloatArray, temps: FloatArray, serial: String,
                localOwner: Boolean, sourceOrigin: Long, repairOnly: Boolean,
            ): Int { imports += serial; return times.size }
        }
    }

    @Implements(value = SuperGattCallback::class, callThroughByDefault = true)
    class ExchangeSink {
        companion object {
            val published = mutableListOf<String>()
            @JvmStatic @Implementation fun emitExchangeOutputs(serial: String, gl: Float, rate: Float, alarm: Int,
                timestamp: Long, sensorStart: Long, timeSec: Long, generation: Int, primaryText: String, pushToPeer: Boolean) {
                published += serial
            }
        }
    }

    @Test fun secondaryWatchTailStoresBothLanesButOnlySelectedPrimaryReachesExchange() {
        val primary = "TESTPRIMARY"
        val secondary = "TESTSECONDARY"
        val context = RuntimeEnvironment.getApplication() as TestApplication
        val oldApp = Applic.app
        val oldFormat = Notify.pureglucoseformat
        val bridgeField = HistoryRepositoryAccess::class.java.getDeclaredField("bridge").apply { isAccessible = true }
        val oldBridge = bridgeField.get(null)
        val batches = mutableListOf<String>()
        val current = mutableListOf<String>()
        Applic.app = context
        Notify.pureglucoseformat = "%.1f"
        ManagedCurrentSensor.invalidate()
        context.packageManager.setComponentEnabledSetting(ComponentName(context, "tk.glucodata.MessageReceiver"),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        NativeInputs.primary = primary
        NativeInputs.sensors = arrayOf(primary, secondary)
        NativeInputs.imports.clear()
        NativeInputs.nightscoutWakes = 0
        ExchangeSink.published.clear()
        SensorIdentity.invalidateCaches()
        HistoryRepositoryAccess.register(Proxy.newProxyInstance(HistoryRepositoryBridge::class.java.classLoader,
            arrayOf(HistoryRepositoryBridge::class.java)) { _, method, args ->
            when (method.name) {
                "storeHistoryBatchAsync" -> { batches += args[0] as String; HistoryWriteOutcome.PERSISTED }
                "storeCurrentReadingAsync" -> { current += args[4] as String; null }
                "getHistoryForNotificationForSensor" -> emptyList<GlucosePoint>()
                else -> null
            }
        } as HistoryRepositoryBridge)
        try {
            val now = System.currentTimeMillis() / 1000L - 180L
            fun receive(id: String, second: Long) {
                val chunk = WearSync2.encodeChunk(id, longArrayOf(second, 1230L, 0L), 0, 1, true, 0L,
                    false, false, null, null, watchLiveEnd = true)
                WearSync2.handleChunkNow(chunk, readsLocallyOverride = false)
            }
            receive(secondary, now - 60L)
            receive(primary, now)
            assertEquals(listOf(primary), ExchangeSink.published)
            assertEquals(listOf(secondary, primary), NativeInputs.imports)
            assertEquals(listOf(secondary, primary), batches)
            assertEquals(listOf(secondary, primary), current)
            assertEquals(2, NativeInputs.nightscoutWakes)

            // Changing the selected primary reverses promotion, not the history lanes.
            NativeInputs.primary = secondary
            SensorIdentity.invalidateCaches()
            receive(primary, now + 60L)
            receive(secondary, now + 120L)
            assertEquals(listOf(primary, secondary), ExchangeSink.published)
            assertEquals(listOf(secondary, primary, primary, secondary), NativeInputs.imports)
            assertEquals(NativeInputs.imports, batches)
            assertEquals(NativeInputs.imports, current)
            assertEquals(4, NativeInputs.nightscoutWakes)
        } finally {
            bridgeField.set(null, oldBridge)
            NativeInputs.primary = null
            NativeInputs.sensors = emptyArray()
            SensorIdentity.invalidateCaches()
            Notify.pureglucoseformat = oldFormat
            Applic.app = oldApp
            ManagedCurrentSensor.invalidate()
        }
    }
}
