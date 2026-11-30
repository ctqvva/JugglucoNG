package tk.glucodata.drivers.sibionics.gs3

import android.content.Context
import android.os.Handler
import android.os.Looper
import tk.glucodata.HistorySyncAccess
import tk.glucodata.Log
import tk.glucodata.drivers.sibionics.SibionicsConstants
import tk.glucodata.drivers.sibionics.SibionicsRegistry
import java.util.concurrent.Executors

class SibionicsGs3V3BleManager(
    context: Context,
    private val sensorId: String,
    private val address: String,
    private val serial: String,
    mac: ByteArray,
    registrationKey: ByteArray,
    accountId: ByteArray,
    softwareRevision: String,
    private val activatedAtMs: Long,
) {
    companion object {
        const val STEP_TIMEOUT_MS = 15_000L
        const val STREAM_STALE_MS = 90_000L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val storeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SibionicsGs3V3-store")
    }
    private val appContext: Context = context.applicationContext
    private val indexLock = Any()
    private var lastIndex = SibionicsRegistry.loadLastIndex(appContext, sensorId)
    private var started = false
    private var closed = false
    private var lastEventAtMs = System.currentTimeMillis()

    private val stepTimeoutRunnable = Runnable {
        if (SibionicsGs3V3ManagerPolicy.shouldRunStepTimeout(started, closed, state)) {
            link.onStepTimeout()
        }
    }

    private val streamWatchdogRunnable = Runnable {
        if (closed || state != SibionicsGs3V3Session.State.STREAMING) return@Runnable
        val idleMs = System.currentTimeMillis() - lastEventAtMs
        if (SibionicsGs3V3ManagerPolicy.shouldExpireStream(state, idleMs, STREAM_STALE_MS)) {
            terminate()
        } else {
            scheduleStreamWatchdog()
        }
    }

    val state: SibionicsGs3V3Session.State get() = link.state
    val isClosed: Boolean get() = closed
    val isRunning: Boolean get() = started && !closed

    private val session = SibionicsGs3V3Session(
        mac,
        registrationKey,
        accountId,
        softwareRevision,
        { System.currentTimeMillis() },
        lastIndex,
    )

    private val transport = SibionicsGs3V3BleTransport(serial)
    private val link = SibionicsGs3V3Link(
        session,
        transport,
        { runnable -> mainHandler.post(runnable) },
    ) { event -> mainHandler.post { onEvent(event) } }

    fun start() {
        if (started || closed) return
        started = true
        lastEventAtMs = System.currentTimeMillis()
        transport.connect(address, link::onNotification)
        link.start()
        scheduleStepTimeout()
    }

    fun stop() {
        terminate()
    }

    private fun terminate() {
        if (closed) return
        closed = true
        mainHandler.removeCallbacks(stepTimeoutRunnable)
        mainHandler.removeCallbacks(streamWatchdogRunnable)
        SibionicsGs3V3ManagerPolicy.releaseTransport(transport)
        synchronized(indexLock) {
            storeExecutor.shutdown()
        }
    }

    fun onStepTimeout() {
        mainHandler.post(stepTimeoutRunnable)
    }

    private fun scheduleStepTimeout() {
        mainHandler.removeCallbacks(stepTimeoutRunnable)
        mainHandler.postDelayed(stepTimeoutRunnable, STEP_TIMEOUT_MS)
    }

    private fun scheduleStreamWatchdog() {
        mainHandler.removeCallbacks(streamWatchdogRunnable)
        val idleMs = System.currentTimeMillis() - lastEventAtMs
        mainHandler.postDelayed(streamWatchdogRunnable, maxOf(0L, STREAM_STALE_MS - idleMs))
    }

    private fun onEvent(event: SibionicsGs3V3Link.Event) {
        if (closed) return
        lastEventAtMs = System.currentTimeMillis()
        mainHandler.removeCallbacks(stepTimeoutRunnable)
        mainHandler.removeCallbacks(streamWatchdogRunnable)
        when (event) {
            is SibionicsGs3V3Link.Event.Page -> onPage(event.page)
            is SibionicsGs3V3Link.Event.Note -> Log.i(SibionicsConstants.TAG, event.text)
            is SibionicsGs3V3Link.Event.Failed -> {
                Log.w(SibionicsConstants.TAG, event.reason)
                terminate()
                return
            }
            is SibionicsGs3V3Link.Event.HistoryEnded -> Log.i(SibionicsConstants.TAG, "history ended")
            is SibionicsGs3V3Link.Event.HistoryRefused -> Log.w(
                SibionicsConstants.TAG,
                "history refused status=${event.status} detail=${event.detail}",
            )
        }
        if (state == SibionicsGs3V3Session.State.STREAMING) scheduleStreamWatchdog()
        else scheduleStepTimeout()
    }

    private fun onPage(page: SibionicsGs3V3Page.Page) {
        // Conversion and the index snapshot stay on the event thread; only the blocking
        // store runs on the single store thread, so pages cannot be persisted out of order.
        synchronized(indexLock) {
            if (closed) return
            val batch = SibionicsGs3V3Readings.fromPage(
                page,
                activatedAtMs,
                System.currentTimeMillis(),
                lastIndex,
            )
            val skipped = page.records.size - batch.timestamps.size
            if (skipped > 0) {
                Log.w(
                    SibionicsConstants.TAG,
                    "skipped $skipped readings from page cmd=${page.cmd} start=${page.startIndex}",
                )
            }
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
                        synchronized(indexLock) {
                            lastIndex = maxOf(lastIndex, batch.nextIndex)
                            SibionicsRegistry.saveLastIndex(appContext, sensorId, lastIndex)
                        }
                    }
                }
            }
        }
    }
}

// Pure seams for the manager's main-thread lifecycle decisions, kept unit-testable without Robolectric.
internal object SibionicsGs3V3ManagerPolicy {
    fun shouldRunStepTimeout(
        started: Boolean,
        closed: Boolean,
        state: SibionicsGs3V3Session.State,
    ): Boolean = started && !closed && state != SibionicsGs3V3Session.State.STREAMING

    fun shouldExpireStream(
        state: SibionicsGs3V3Session.State,
        idleMs: Long,
        staleMs: Long,
    ): Boolean = state == SibionicsGs3V3Session.State.STREAMING && idleMs >= staleMs

    fun releaseTransport(transport: SibionicsGs3V3Transport) {
        transport.disconnect()
        transport.close()
    }
}
