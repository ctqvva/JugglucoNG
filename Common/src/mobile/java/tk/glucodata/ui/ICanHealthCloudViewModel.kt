package tk.glucodata.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.R
import tk.glucodata.data.HistoryRepository
import tk.glucodata.data.icanBackfillTrendIndex
import tk.glucodata.share.ican.EgvUpload
import tk.glucodata.share.ican.ICanHealthCloudBackfill
import tk.glucodata.share.ican.ICanHealthCloudClient
import tk.glucodata.share.ican.ICanHealthCloudQueue
import tk.glucodata.share.ican.ICanHealthCloudSettings
import tk.glucodata.share.ican.ICanHealthCloudUploader

/**
 * History import and sign-out belong to the app, not to the settings screen: leaving the
 * screen while Room is read, or while the token is being decrypted, must not cancel work
 * that has already been requested.
 */
private val icanAppScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

internal data class ICanHealthCloudUiState(
    val account: String = "",
    val password: String = "",
    val signedIn: Boolean = false,
    val enabled: Boolean = false,
    val pending: Int = 0,
    val lastSyncMs: Long = 0L,
    val lastError: String = "",
    val busy: Boolean = false,
    val syncing: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
) {
    val canSignIn: Boolean get() = !busy && account.isNotBlank() && password.isNotBlank()
}

/**
 * iCan settings state: the session, the upload switch and the last observed upload status.
 *
 * The account form only exists while no session is installed. That is what makes switching
 * accounts unambiguous: the previous session is explicitly signed out first, so a half-edited
 * account can never keep the old account's token (and its uploads) alive.
 *
 * Every Keystore-backed read happens on [io]; the per-second status poll uses
 * [ICanHealthCloudSettings.hasSession], which reads the encrypted token's presence without
 * decrypting it.
 */
class ICanHealthCloudViewModel @JvmOverloads constructor(
    application: Application,
    private val client: ICanHealthCloudClient = ICanHealthCloudClient(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : AndroidViewModel(application) {
    private val settings = ICanHealthCloudSettings(application)
    private val mutableState = MutableStateFlow(ICanHealthCloudUiState())
    internal val state = mutableState.asStateFlow()
    private var actionGeneration = 0

    private fun queue(): ICanHealthCloudQueue = ICanHealthCloudQueue.shared(getApplication())

    init {
        viewModelScope.launch {
            val (account, password) = withContext(io) {
                val storedPassword = if (settings.hasSession()) "" else settings.password
                settings.account to storedPassword
            }
            mutableState.update { it.copy(account = account, password = password) }
        }
        viewModelScope.launch {
            while (true) {
                refreshNow()
                delay(STATUS_POLL_MS)
            }
        }
    }

    private fun text(id: Int, vararg args: Any): String =
        getApplication<Application>().getString(id, *args)

    /** Re-reads what the session and the uploader persisted, off the main thread. */
    internal fun refresh() {
        viewModelScope.launch { refreshNow() }
    }

    private suspend fun refreshNow() {
        val stored = withContext(io) {
            StoredStatus(
                session = settings.hasSession(),
                enabled = settings.enabled,
                pending = queue().size(),
                lastSyncMs = settings.lastSyncMs,
                lastError = settings.lastError,
            )
        }
        val wasSignedIn = mutableState.value.signedIn
        val recoveredPassword = if (wasSignedIn && !stored.session && mutableState.value.password.isBlank()) {
            withContext(io) { settings.password }
        } else {
            null
        }
        mutableState.update {
            it.copy(
                signedIn = stored.session,
                enabled = stored.enabled,
                pending = stored.pending,
                lastSyncMs = stored.lastSyncMs,
                lastError = stored.lastError,
                password = recoveredPassword ?: it.password,
            )
        }
    }

    fun accountChanged(value: String) {
        if (mutableState.value.busy || mutableState.value.signedIn) return
        mutableState.update { it.copy(account = value, error = null, notice = null) }
    }

    fun passwordChanged(value: String) {
        if (mutableState.value.busy || mutableState.value.signedIn) return
        mutableState.update { it.copy(password = value, error = null, notice = null) }
    }

    fun signIn() {
        val input = mutableState.value
        if (input.signedIn || !input.canSignIn) return
        val loginAccount = input.account.trim()
        val loginPassword = input.password
        val generation = ++actionGeneration
        mutableState.update { it.copy(busy = true, error = null, notice = null) }
        refresh()
        viewModelScope.launch {
            val result = withContext(io) { client.login(loginAccount, loginPassword) }
            if (generation != actionGeneration) return@launch
            when (result) {
                is ICanHealthCloudClient.LoginResult.Ok -> {
                    val saved = withContext(io) {
                        runCatching { settings.installLogin(loginAccount, loginPassword, result) }
                    }
                    if (saved.isFailure) {
                        mutableState.update {
                            it.copy(busy = false, error = text(R.string.ican_health_secure_storage_failed))
                        }
                        return@launch
                    }
                    withContext(io) {
                        if (settings.backfillProgressMs <= 0L) {
                            settings.backfillProgressMs = ICanHealthCloudBackfill.historyStart(
                                settings, System.currentTimeMillis(),
                            )
                        }
                        settings.clearSyncError()
                    }
                    mutableState.update {
                        it.copy(
                            busy = false,
                            signedIn = true,
                            account = loginAccount,
                            password = "",
                            error = null,
                            notice = null,
                        )
                    }
                    startBackfill()
                    refresh()
                }
                is ICanHealthCloudClient.LoginResult.Failed -> {
                    mutableState.update {
                        it.copy(
                            busy = false,
                            error = text(
                                R.string.ican_health_login_failed,
                                result.message.ifBlank { result.kind.name },
                            ),
                        )
                    }
                }
            }
        }
    }

    fun signOut() {
        if (mutableState.value.busy) return
        val generation = ++actionGeneration
        mutableState.update { it.copy(busy = true, error = null, notice = null) }
        // App-owned: a sign-out requested by the user must finish even if the screen closes
        // while the token is being decrypted. Local state is cleared before the network call.
        icanAppScope.launch {
            val token = runCatching { settings.token }.getOrDefault("")
            runCatching { settings.signOut() }
            if (generation != actionGeneration) return@launch
            mutableState.update {
                it.copy(
                    busy = false,
                    signedIn = false,
                    enabled = false,
                    password = "",
                    lastError = "",
                    error = null,
                    notice = null,
                )
            }
            refreshNow()
            if (token.isNotBlank()) {
                runCatching { client.logout(token) }
            }
        }
    }

    fun setEnabled(value: Boolean) {
        val input = mutableState.value
        if (input.busy || !input.signedIn || input.enabled == value) return
        settings.enabled = value
        mutableState.update { it.copy(enabled = value, error = null) }
        if (!value) return
        icanAppScope.launch {
            if (settings.backfillProgressMs <= 0L) {
                settings.backfillProgressMs = ICanHealthCloudBackfill.historyStart(
                    settings, System.currentTimeMillis(),
                )
            }
            startBackfill()
            ICanHealthCloudUploader.resume(getApplication())
            refreshNow()
        }
    }

    /** Asks the background uploader for an immediate flush and lets the status settle. */
    fun syncNow() {
        val input = mutableState.value
        if (input.busy || input.syncing || !input.signedIn || !input.enabled) return
        mutableState.update { it.copy(syncing = true, error = null) }
        icanAppScope.launch { ICanHealthCloudUploader.syncNow(getApplication()) }
        viewModelScope.launch {
            delay(SYNC_FEEDBACK_MS)
            mutableState.update { it.copy(syncing = false) }
            refresh()
        }
    }

    /**
     * The history of every locally owned sensor from the durable backfill cursor, queued with the
     * account that was signed in when the upload was started.
     */
    private fun startBackfill() {
        // App-owned: a Room read or a queue write must not be cut short by leaving settings.
        icanAppScope.launch {
            runCatching {
                if (!settings.enabled || !settings.hasSession()) return@runCatching
                val since = settings.backfillProgressMs.takeIf { it > 0L } ?: return@runCatching
                val expectedAccountKey = settings.accountKey
                val bySensor = HistoryRepository(getApplication()).storedReadingsByMinuteBySensorSince(since)
                val uploads = ArrayList<EgvUpload>()
                val historyRows = ArrayList<ICanHealthCloudUploader.Row>()
                for ((roomSerial, readingsByMinute) in bySensor) {
                    val rows = readingsByMinute.values.map {
                        tk.glucodata.XdripBackfill.Row(
                            it.timestamp, it.value, it.rawValue, it.rate, it.firstStoredAt,
                        )
                    }
                    val rateByTime = rows.associateBy({ it.timeMs }, { it.rate })
                    val displayed = tk.glucodata.XdripBackfill.displayedRows(roomSerial, rows)
                    for (row in displayed) {
                        if (row.mgdl <= 0) continue
                        val trend = icanBackfillTrendIndex(rateByTime[row.timeMs])
                        uploads += EgvUpload(roomSerial, row.timeMs, row.mgdl, trend)
                        historyRows += ICanHealthCloudUploader.Row(roomSerial, row.timeMs, row.mgdl, trend)
                    }
                }
                ICanHealthCloudUploader.onHistoryStored(
                    historyRows.firstOrNull()?.serial ?: return@runCatching,
                    historyRows,
                    expectedAccountKey = expectedAccountKey,
                )
                ICanHealthCloudUploader.durableBackfillRows(
                    queue(), settings, uploads, expectedAccountKey,
                )
            }
        }
    }

    private data class StoredStatus(
        val session: Boolean,
        val enabled: Boolean,
        val pending: Int,
        val lastSyncMs: Long,
        val lastError: String,
    )

    private companion object {
        const val STATUS_POLL_MS = 1_000L
        const val SYNC_FEEDBACK_MS = 1_200L
    }
}
