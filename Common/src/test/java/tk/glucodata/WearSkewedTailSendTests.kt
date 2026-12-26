package tk.glucodata

import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** Exercise native history + an actual accepted local receipt -> selected wire tail. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = WearSkewedTailSendTests.TestApplication::class,
    shadows = [WearSkewedTailSendTests.NativeHistory::class, AutoOwnershipTransportTests.Transport::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class WearSkewedTailSendTests {
    class TestApplication : Applic() {
        override fun onCreate() {}
    }

    @Implements(value = Natives::class, callThroughByDefault = false)
    class NativeHistory {
        companion object {
            var rows = LongArray(0)
            @JvmStatic @Implementation fun getSoundType() = 0
            @JvmStatic @Implementation fun getGlucoseHistoryForSensor(serial: String, fromSec: Long): LongArray =
                rows.toList().chunked(3).filter { it.first() > fromSec }.flatten().toLongArray()
        }
    }

    @Test fun liveTailIncludesTheAcceptedSkewedEndButNotMateriallyFutureHistory() {
        val serial = "TAILSKEW"
        val key = serial.lowercase()
        val app = RuntimeEnvironment.getApplication() as TestApplication
        val savedApp = Applic.app
        val now = System.currentTimeMillis()
        val liveSec = now / 1000L + 5L
        val oldSec = liveSec - 60L
        val futureSec = liveSec + 60L
        val receiptField = SensorOwnershipRuntime::class.java.getDeclaredField("localReadingSeenAt").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val receipts = receiptField.get(SensorOwnershipRuntime) as ConcurrentHashMap<String, SensorOwnershipRuntime.LocalReadingReceipt>
        val readingsField = SensorOwnershipRuntime::class.java.getDeclaredField("localReadings").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val readings = readingsField.get(SensorOwnershipRuntime) as ConcurrentHashMap<String, Long>
        val savedReceipt = receipts.put(key, SensorOwnershipRuntime.LocalReadingReceipt(oldSec * 1000L, now - 1_000L))
        val savedReading = readings[key]
        Applic.app = app
        NativeHistory.rows = longArrayOf(oldSec, 1000L, 900L, liveSec, 1200L, 1100L, futureSec, 1400L, 1300L)
        AutoOwnershipTransportTests.Transport.chunks.clear()
        try {
            SensorOwnershipRuntime.noteLocalReading(serial, liveSec * 1000L)
            val serve = WearSync2::class.java.declaredMethods.single { it.name == "serveSensorSince" }.apply { isAccessible = true }
            assertEquals(true, serve.invoke(WearSync2, serial, oldSec - 1L, false, null, true))
            val buf = ByteBuffer.wrap(AutoOwnershipTransportTests.Transport.chunks.single())
            assertEquals(1, buf.get().toInt())
            assertEquals("Final exact accepted reading is live", 1 or 16 or (if (Applic.isWearable) 0 else 8), buf.get().toInt())
            assertEquals(2, buf.short.toInt())
            val serialLength = buf.get().toInt()
            buf.position(buf.position() + serialLength)
            assertEquals(oldSec, buf.long)
            assertEquals(1000, buf.int)
            assertEquals(900, buf.int)
            assertEquals(liveSec, buf.long)
            assertEquals(1200, buf.int)
            assertEquals(1100, buf.int)
        } finally {
            NativeHistory.rows = LongArray(0)
            AutoOwnershipTransportTests.Transport.chunks.clear()
            if (savedReceipt == null) receipts.remove(key) else receipts[key] = savedReceipt
            if (savedReading == null) readings.remove(key) else readings[key] = savedReading
            Applic.app = savedApp
            SensorIdentity.invalidateCaches()
        }
    }
}
