package tk.glucodata.share.ican

import android.content.Context
import tk.glucodata.share.ican.ICanHealthCloudClient.UploadResult

class ICanHealthCloudUploader(
    private val client: ICanHealthCloudClient,
    private val settings: ICanHealthCloudSettings,
    private val queue: ICanHealthCloudQueue,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {

    data class Row(val serial: String, val timeMs: Long, val mgdl: Int, val trendIndex: Int)

    @Synchronized
    fun flush(maxBatches: Int = Int.MAX_VALUE): FlushResult {
        var session = settings.session()
        if (session.token.isBlank()) return FlushResult.Unauthorized(0)
        if (!settings.enabled) return FlushResult.Disabled(0)
        val all = synchronized(ICanHealthCloudSettings.sessionLock) {
            val now = settings.session()
            if (now.accountKey != session.accountKey) return FlushResult.Unauthorized(0)
            session = now
            queue.peek()
        }
        var uploadedTotal = 0
        var batchesProcessed = 0
        var reloginCount = 0
        var refreshed = false
        for ((serial, items) in all.groupBy { it.serial }) {
            val ordered = items.sortedWith(compareByDescending<EgvUpload> { it.priority }.thenBy { it.timeMs })
            for (batch in ordered.chunked(BATCH_SIZE)) {
                var attempt = 0
                while (true) {
                    synchronized(ICanHealthCloudSettings.sessionLock) {
                        if (!settings.enabled) return FlushResult.Disabled(uploadedTotal)
                        val now = settings.session()
                        if (now.accountKey != session.accountKey) return FlushResult.Unauthorized(uploadedTotal)
                        session = now
                    }
                    val result = client.uploadGlucose(session.token, serial, batch)
                    synchronized(ICanHealthCloudSettings.sessionLock) {
                        val now = settings.session()
                        if (now.accountKey != session.accountKey) return FlushResult.Unauthorized(uploadedTotal)
                        session = now
                        if (result is UploadResult.Ok) {
                            queue.remove(batch)
                            uploadedTotal += batch.size
                            settings.lastSyncMs = maxOf(settings.lastSyncMs, batch.maxOf { it.timeMs })
                            batchesProcessed++
                            if (batchesProcessed >= maxBatches && queue.peek().isNotEmpty()) {
                                return FlushResult.More(uploadedTotal)
                            }
                        }
                    }
                    if (result is UploadResult.Ok) break
                    result as UploadResult.Failed
                    if (result.kind == ICanHealthCloudError.Kind.UNAUTHORIZED) {
                        val outcome = if (reloginCount < MAX_RELOGINS && !refreshed && settings.enabled) relogin(session) else ReloginOutcome.NotAvailable
                        when (outcome) {
                            is ReloginOutcome.Renewed -> {
                                reloginCount++
                                refreshed = true
                                session = outcome.session
                                continue
                            }
                            is ReloginOutcome.Transient -> return FlushResult.Transient(uploadedTotal, outcome.code, outcome.message)
                            else -> {
                                synchronized(ICanHealthCloudSettings.sessionLock) {
                                    if (settings.session() == session) settings.token = ""
                                }
                                return FlushResult.Unauthorized(uploadedTotal)
                            }
                        }
                    }
                    attempt++
                    if (result.kind != ICanHealthCloudError.Kind.TRANSIENT || attempt >= MAX_RETRIES) {
                        return FlushResult.Failed(uploadedTotal, result.code, result.message, result.kind)
                    }
                    sleep(backoffMs(attempt))
                }
            }
        }
        return FlushResult.Success(uploadedTotal)
    }

    private sealed class ReloginOutcome {
        data class Renewed(val session: ICanHealthCloudSettings.Session) : ReloginOutcome()
        data class Transient(val code: Int, val message: String) : ReloginOutcome()
        object Rejected : ReloginOutcome()
        object NotAvailable : ReloginOutcome()
    }

    private fun relogin(session: ICanHealthCloudSettings.Session): ReloginOutcome {
        val (account, password, refreshToken) = synchronized(ICanHealthCloudSettings.sessionLock) {
            if (!settings.enabled || settings.session() != session) return ReloginOutcome.NotAvailable
            Triple(settings.account, settings.password, settings.refreshToken)
        }
        // Prefer the refresh token: a readable token can renew the session even when the
        // stored password is unavailable, and it does not re-hash the credentials.
        if (refreshToken.isNotBlank()) {
            when (val refreshed = client.refresh(refreshToken)) {
                is ICanHealthCloudClient.LoginResult.Ok -> return storeRelogin(session, refreshed)
                is ICanHealthCloudClient.LoginResult.Failed ->
                    if (refreshed.kind == ICanHealthCloudError.Kind.TRANSIENT || refreshed.code <= 0) {
                        return ReloginOutcome.Transient(refreshed.code, refreshed.message)
                    }
            }
        }
        if (account.isBlank() || password.isBlank()) return ReloginOutcome.NotAvailable
        val result = client.login(account, password)
        if (result !is ICanHealthCloudClient.LoginResult.Ok) {
            // A temporary login outage must not wipe the stored session; the caller keeps
            // the (possibly still valid) token and retries later.
            if (result is ICanHealthCloudClient.LoginResult.Failed &&
                (result.kind == ICanHealthCloudError.Kind.TRANSIENT || result.code <= 0)
            ) {
                return ReloginOutcome.Transient(result.code, result.message)
            }
            return ReloginOutcome.Rejected
        }
        return storeRelogin(session, result)
    }

    private fun storeRelogin(
        session: ICanHealthCloudSettings.Session,
        result: ICanHealthCloudClient.LoginResult.Ok,
    ): ReloginOutcome = synchronized(ICanHealthCloudSettings.sessionLock) {
        if (!settings.enabled || settings.session() != session) return ReloginOutcome.NotAvailable
        // Automatic refresh may replace the token, never the patient owning the queued data.
        if (result.model.userId.isNotBlank() && settings.userId.isNotBlank() &&
            result.model.userId != settings.userId) return ReloginOutcome.NotAvailable
        if (result.model.tenantId.isNotBlank() && settings.tenantId.isNotBlank() &&
            result.model.tenantId != settings.tenantId) return ReloginOutcome.NotAvailable
        settings.token = result.sessionId
        if (result.model.refreshToken.isNotEmpty()) settings.refreshToken = result.model.refreshToken
        ReloginOutcome.Renewed(settings.session())
    }

    sealed class FlushResult(
        open val uploaded: Int = 0,
        open val success: Boolean = false,
        open val unauthorized: Boolean = false,
        open val code: Int = 0,
        open val message: String = "",
    ) {
        data class More(override val uploaded: Int = 0) : FlushResult(uploaded, false, false, 0, "")
        data class Success(override val uploaded: Int = 0) : FlushResult(uploaded, true, false, 0, "")
        data class Ok(override val uploaded: Int = 0) : FlushResult(uploaded, true, false, 0, "")
        data class Completed(override val uploaded: Int = 0) : FlushResult(uploaded, true, false, 0, "")
        data class Done(override val uploaded: Int = 0) : FlushResult(uploaded, true, false, 0, "")
        data class Finished(override val uploaded: Int = 0) : FlushResult(uploaded, true, false, 0, "")
        data class Unauthorized(override val uploaded: Int = 0, override val message: String = "") :
            FlushResult(uploaded, false, true, 401, message)
        data class AuthFailed(override val uploaded: Int = 0, override val message: String = "") :
            FlushResult(uploaded, false, true, 401, message)
        data class Unauthenticated(override val uploaded: Int = 0, override val message: String = "") :
            FlushResult(uploaded, false, true, 401, message)
        data class Disabled(override val uploaded: Int = 0) :
            FlushResult(uploaded, false, false, 0, "disabled")
        data class Failed(
            override val uploaded: Int = 0,
            override val code: Int = 0,
            override val message: String = "",
            val kind: ICanHealthCloudError.Kind? = null,
        ) : FlushResult(uploaded, false, false, code, message)
        data class Error(override val uploaded: Int = 0, override val code: Int = 0, override val message: String = "") :
            FlushResult(uploaded, false, false, code, message)
        data class Transient(override val uploaded: Int = 0, override val code: Int = 0, override val message: String = "") :
            FlushResult(uploaded, false, false, code, message)
        object Empty : FlushResult(0, true, false, 0, "")
    }

    companion object {
        private const val LOG_ID = "ICanHealthCloud"
        private const val THREAD_NAME = "ICanHealthCloudSend"
        private const val BATCH_SIZE = 60
        private const val BATCHES_PER_RUN = 1
        private const val MAX_RETRIES = 3
        private const val MAX_RELOGINS = 2
        private const val INITIAL_BACKOFF_MS = 100L
        private const val RETRY_DELAY_MS = 5L * 60_000L

        private val executor: java.util.concurrent.ScheduledExecutorService =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, THREAD_NAME)
            }

        private val lock = Any()
        private var state: State? = null
        private var scheduledFlush: java.util.concurrent.ScheduledFuture<*>? = null
        private var scheduledAtMs = 0L

        private class State(
            val queue: ICanHealthCloudQueue,
            val client: ICanHealthCloudClient,
            val settings: ICanHealthCloudSettings,
        )

        /**
         * A batch is safe once every requested row is in the durable queue, even when
         * enqueueAll() added no new rows (duplicate replay). The cursor write is fenced
         * by the same session lock and account key as the enqueue, so a concurrent
         * login switch cannot publish the previous account's progress.
         */
        internal fun durableBackfillRows(
            queue: ICanHealthCloudQueue,
            settings: ICanHealthCloudSettings,
            rows: List<EgvUpload>,
            expectedAccountKey: String?,
        ): Boolean = synchronized(ICanHealthCloudSettings.sessionLock) {
            if (!settings.enabled || settings.token.isBlank() ||
                (expectedAccountKey != null && settings.accountKey != expectedAccountKey)
            ) return false
            val queuedKeys = queue.peek().map { it.serial to it.timeMs }.toHashSet()
            if (!queue.hasUnpersistedRows() && rows.all { (it.serial to it.timeMs) in queuedKeys }) {
                if (rows.isNotEmpty()) {
                    settings.backfillProgressMs = maxOf(
                        settings.backfillProgressMs, rows.maxOf { it.timeMs },
                    )
                }
                return true
            }
            false
        }

        @JvmStatic
        fun onHistoryStored(
            sensorSerial: String,
            rows: List<ICanHealthCloudUploader.Row>,
            expectedAccountKey: String? = null,
        ): Boolean {
            if (sensorSerial.isEmpty() || rows.isEmpty()) return false
            try {
                val context = tk.glucodata.Applic.app ?: return false
                if (!ICanHealthCloudSettings.isEnabled(context)) return false
                val current = stateFor(context)
                val accepted = synchronized(ICanHealthCloudSettings.sessionLock) {
                    if (!current.settings.enabled || (expectedAccountKey != null &&
                        current.settings.accountKey != expectedAccountKey)) return false
                    current.queue.enqueueAll(
                        rows.filter { it.mgdl > 0 }.map {
                            EgvUpload(it.serial, it.timeMs, it.mgdl, it.trendIndex)
                        },
                    )
                }
                if (current.queue.hasUnpersistedRows()) {
                    executor.execute { runCatching { current.queue.persistNow() } }
                }
                if (current.queue.size() > 0) {
                    requestFlush(context)
                }
                return accepted > 0 && !current.queue.hasUnpersistedRows()
            } catch (error: Throwable) {
                tk.glucodata.Log.stack(LOG_ID, "onHistoryStored", error)
                return false
            }
        }

        @JvmStatic
        fun onLiveReading(sensorSerial: String, timeMs: Long, mgdl: Int, trendIndex: Int) {
            if (sensorSerial.isEmpty() || mgdl <= 0 || timeMs <= 0L) return
            try {
                val context = tk.glucodata.Applic.app ?: return
                if (!ICanHealthCloudSettings.isEnabled(context)) return
                val appContext = context.applicationContext
                val accountKey = ICanHealthCloudSettings(appContext).session().accountKey
                synchronized(lock) {
                    executor.execute {
                        try {
                            val current = stateFor(appContext)
                            synchronized(ICanHealthCloudSettings.sessionLock) {
                                if (!current.settings.enabled || current.settings.accountKey != accountKey) return@execute
                                current.queue.enqueue(
                                    EgvUpload(sensorSerial, timeMs, mgdl, trendIndex, priority = 1),
                                )
                            }
                            requestFlush(appContext)
                        } catch (error: Throwable) {
                            tk.glucodata.Log.stack(LOG_ID, "onLiveReading", error)
                        }
                    }
                }
            } catch (error: Throwable) {
                tk.glucodata.Log.stack(LOG_ID, "onLiveReading", error)
            }
        }

        @JvmStatic
        fun resume(context: Context) {
            try {
                val appContext = context.applicationContext
                if (!ICanHealthCloudSettings.isEnabled(appContext)) return
                val current = stateFor(appContext)
                if (current.settings.token.isBlank()) return
                current.queue.persistNow()
                if (current.queue.size() > 0) requestFlush(appContext)
            } catch (error: Throwable) {
                tk.glucodata.Log.stack(LOG_ID, "resume", error)
            }
        }

        private fun stateFor(context: Context): State {
            synchronized(lock) {
                state?.let { return it }
                val settings = ICanHealthCloudSettings(context.applicationContext)
                val queue = ICanHealthCloudQueue.shared(context.applicationContext)
                val client = ICanHealthCloudClient()
                val created = State(queue, client, settings)
                state = created
                return created
            }
        }

        /**
         * A pending flush is never replaced by automatic work: a scheduled cooldown must not be
         * cut short by the next live reading (new data simply waits queued for it), and a pending
         * immediate flush already fires no later than any new request. An explicit user "Sync now"
         * passes [replacePending] and may start the attempt immediately.
         */
        internal fun resolveFlushRequest(
            pendingDueAtMs: Long,
            newDelayMs: Long,
            nowMs: Long,
            replacePending: Boolean = false,
        ): Long? = if (!replacePending && pendingDueAtMs > 0L) null else newDelayMs

        /** A finished flush may only update the account it started under. */
        internal fun appliesToAccount(flushAccountKey: String, currentAccountKey: String): Boolean =
            flushAccountKey == currentAccountKey

        private fun requestFlush(
            context: Context,
            delayMs: Long = 0L,
            replacePending: Boolean = false,
        ) {
            val appContext = context.applicationContext
            synchronized(lock) {
                val now = System.currentTimeMillis()
                val delay = resolveFlushRequest(scheduledAtMs, delayMs, now, replacePending) ?: return
                scheduledFlush?.cancel(false)
                scheduledAtMs = now + delay
                scheduledFlush = executor.schedule({ runFlush(appContext) }, delay, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        }

        /**
         * User-initiated sync: unlike live and history data it may replace a scheduled retry,
         * so the button never appears to do nothing during the five-minute cooldown.
         */
        @JvmStatic
        fun syncNow(context: Context) {
            try {
                val appContext = context.applicationContext
                if (!ICanHealthCloudSettings.isEnabled(appContext)) return
                val current = stateFor(appContext)
                if (current.settings.token.isBlank()) return
                current.queue.persistNow()
                if (current.queue.size() <= 0) return
                requestFlush(appContext, replacePending = true)
            } catch (error: Throwable) {
                tk.glucodata.Log.stack(LOG_ID, "syncNow", error)
            }
        }

        private fun runFlush(context: Context) {
            synchronized(lock) {
                scheduledAtMs = 0L
                scheduledFlush = null
            }
            try {
                val current = stateFor(context)
                // A flush belongs to the account it started under. The session can be replaced
                // while the request is in flight; its result must not paint the new account's
                // status or schedule its retry.
                val flushAccountKey = current.settings.accountKey
                val result = ICanHealthCloudUploader(current.client, current.settings, current.queue).flush(BATCHES_PER_RUN)
                if (!appliesToAccount(flushAccountKey, current.settings.accountKey)) return
                when {
                    result.success || result is ICanHealthCloudUploader.FlushResult.More ->
                        current.settings.clearSyncError()
                    result !is ICanHealthCloudUploader.FlushResult.Disabled ->
                        current.settings.recordSyncError(result.code, result.message)
                }
                if (result is FlushResult.More) {
                    requestFlush(context)
                    return
                }
                val transient = result is FlushResult.Failed && (result.code <= 0 || result.code == 408 || result.code == 429 || result.code in 500..599) ||
                    result is FlushResult.Transient
                if (transient) {
                    requestFlush(context, RETRY_DELAY_MS)
                }
            } catch (error: Throwable) {
                tk.glucodata.Log.stack(LOG_ID, "runFlush", error)
            }
        }

        private fun backoffMs(attempt: Int): Long {
            return INITIAL_BACKOFF_MS * (1L shl (attempt - 1).coerceIn(0, 10))
        }
    }
}

typealias FlushResult = ICanHealthCloudUploader.FlushResult