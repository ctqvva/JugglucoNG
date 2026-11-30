package tk.glucodata.drivers.sibionics.gs3

import android.os.Handler
import android.os.Looper
import tk.glucodata.Applic
import tk.glucodata.HistorySyncAccess
import tk.glucodata.Log
import tk.glucodata.drivers.sibionics.SibionicsConstants
import tk.glucodata.drivers.sibionics.SibionicsRegistry
import java.util.concurrent.Executors

class SibionicsGs3V3BleManager(
    private val sensorId: String,
    private val address: String,
    private val serial: String,
    mac: ByteArray,
    registrationKey: ByteArray,
    accountId: ByteArray,
    softwareRevision: String,
    private val activatedAtMs: Long,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val storeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SibionicsGs3V3-store")
    }
    private var lastIndex = Applic.app?.let { SibionicsRegistry.loadLastIndex(it, sensorId) } ?: 0
    private var started = false
    private var closed = false

    val isClosed: Boolean get() = closed
    val isRunning: Boolean get() = started && !closed

    private val session = SibionicsGs3V3Session(
        mac,
        registrationKey,
        accountId,
        softwareRevision,
    ) { System.currentTimeMillis() }

    private val transport = SibionicsGs3V3BleTransport(serial)
    private val link = SibionicsGs3V3Link(
        session,
        transport,
        { runnable -> mainHandler.post(runnable) },
    ) { event -> mainHandler.post { onEvent(event) } }

    fun start() {
        if (started || closed) return
        started = true
        transport.connect(address, link::onNotification)
        link.start()
    }

    fun stop() {
        closed = true
        transport.disconnect()
        storeExecutor.shutdown()
    }

    fun onStepTimeout() {
        mainHandler.post { link.onStepTimeout() }
    }

    private fun onEvent(event: SibionicsGs3V3Link.Event) {
        if (closed) return
        when (event) {
            is SibionicsGs3V3Link.Event.Page -> onPage(event.page)
            is SibionicsGs3V3Link.Event.Note -> Log.i(SibionicsConstants.TAG, event.text)
            is SibionicsGs3V3Link.Event.Failed -> Log.w(SibionicsConstants.TAG, event.reason)
            is SibionicsGs3V3Link.Event.HistoryEnded -> Log.i(SibionicsConstants.TAG, "history ended")
            is SibionicsGs3V3Link.Event.HistoryRefused -> Log.w(
                SibionicsConstants.TAG,
                "history refused status=${event.status} detail=${event.detail}",
            )
        }
    }

    private fun onPage(page: SibionicsGs3V3Page.Page) {
        // Conversion and the index snapshot stay on the event thread; only the blocking
        // store runs on the single store thread, so pages cannot be persisted out of order.
        val batch = SibionicsGs3V3Readings.fromPage(
            page,
            activatedAtMs,
            System.currentTimeMillis(),
            lastIndex,
        )
        if (batch.timestamps.isEmpty()) return
        storeExecutor.execute {
            val stored = runCatching {
                HistorySyncAccess.storeSensorHistoryBatchBlocking(
                    serial,
                    batch.timestamps,
                    batch.valuesMgdl,
                    batch.rawMgdl,
                )
            }.getOrDefault(false)
            if (stored) {
                mainHandler.post {
                    lastIndex = maxOf(lastIndex, batch.nextIndex)
                    Applic.app?.let { SibionicsRegistry.saveLastIndex(it, sensorId, lastIndex) }
                }
            }
        }
    }
}
