package tk.glucodata.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.R
import tk.glucodata.share.ican.FollowerFriends
import tk.glucodata.share.ican.ICanHealthCloudClient
import tk.glucodata.share.ican.ICanHealthCloudFollowerManager
import tk.glucodata.share.ican.ICanHealthCloudSettings

internal enum class ICanFollowerOperation { INVITE, REMOVE }

internal data class ICanHealthCloudFollowersUiState(
    val followers: List<FollowerFriends> = emptyList(),
    val loading: Boolean = false,
    val operation: ICanFollowerOperation? = null,
    val removalId: String? = null,
    val loadFailed: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
    val email: String = "",
    val phone: String = "",
    val areaCode: String = "7",
    val name: String = "",
) {
    val busy: Boolean get() = operation != null
    val blocked: Boolean get() = loading || busy
    val canInvite: Boolean get() = !blocked && (email.isNotBlank() || phone.isNotBlank())
}

/**
 * Follower list and its two write operations. A single operation at a time is enforced here
 * rather than by disabling buttons alone, so a repeated tap cannot start a second request.
 */
class ICanHealthCloudFollowersViewModel @JvmOverloads constructor(
    application: Application,
    private val manager: ICanHealthCloudFollowerManager = ICanHealthCloudFollowerManager(
        ICanHealthCloudClient(), ICanHealthCloudSettings(application),
    ),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : AndroidViewModel(application) {
    private val mutableState = MutableStateFlow(ICanHealthCloudFollowersUiState())
    internal val state = mutableState.asStateFlow()
    private var loadGeneration = 0

    init {
        refresh()
    }

    private fun text(id: Int, vararg args: Any): String =
        getApplication<Application>().getString(id, *args)

    fun refresh() {
        if (!mutableState.value.blocked) {
            val generation = ++loadGeneration
            mutableState.update { it.copy(loading = true, loadFailed = false) }
            viewModelScope.launch {
                val result = withContext(io) { runCatching { manager.list() } }
                if (generation != loadGeneration) return@launch
                result.fold(
                    onSuccess = { rows ->
                        mutableState.update {
                            it.copy(loading = false, loadFailed = false, followers = rows, error = null)
                        }
                    },
                    onFailure = { failure ->
                        mutableState.update {
                            it.copy(
                                loading = false,
                                loadFailed = true,
                                error = loadError(failure),
                            )
                        }
                    },
                )
            }
        }
    }

    fun emailChanged(value: String) {
        if (mutableState.value.blocked) return
        mutableState.update { it.copy(email = value, error = null, notice = null) }
    }

    fun phoneChanged(value: String) {
        if (mutableState.value.blocked) return
        mutableState.update { it.copy(phone = value, error = null, notice = null) }
    }

    fun areaCodeChanged(value: String) {
        if (mutableState.value.blocked) return
        mutableState.update {
            it.copy(areaCode = value.filter { ch -> ch.isDigit() }.take(4), error = null, notice = null)
        }
    }

    fun nameChanged(value: String) {
        if (mutableState.value.blocked) return
        mutableState.update { it.copy(name = value, error = null, notice = null) }
    }

    fun invite() {
        val input = mutableState.value
        if (!input.canInvite) return
        mutableState.update { it.copy(operation = ICanFollowerOperation.INVITE, error = null, notice = null) }
        viewModelScope.launch {
            val result = withContext(io) {
                runCatching {
                    manager.invite(
                        input.email.trim(),
                        input.phone.filter { ch -> ch.isDigit() },
                        input.areaCode.filter { ch -> ch.isDigit() },
                        input.name.trim(),
                    )
                }
            }
            mutableState.update {
                when {
                    result.isFailure || result.getOrNull() == null -> it.copy(
                        operation = null,
                        error = operationError(R.string.ican_health_invite_failed, result.exceptionOrNull()),
                    )
                    else -> it.copy(
                        operation = null,
                        email = "",
                        phone = "",
                        name = "",
                        notice = text(R.string.ican_health_invited),
                    )
                }
            }
            if (result.isSuccess && result.getOrNull() != null) refresh()
        }
    }

    fun remove(id: String) {
        val input = mutableState.value
        if (input.blocked || input.followers.none { it.id == id }) return
        mutableState.update {
            it.copy(operation = ICanFollowerOperation.REMOVE, removalId = id, error = null, notice = null)
        }
        viewModelScope.launch {
            val result = withContext(io) { runCatching { manager.remove(id) } }
            mutableState.update {
                when {
                    result.isFailure || result.getOrNull() != true -> it.copy(
                        operation = null,
                        removalId = null,
                        error = operationError(R.string.ican_health_remove_failed, result.exceptionOrNull()),
                    )
                    else -> it.copy(
                        operation = null,
                        removalId = null,
                        followers = it.followers.filterNot { row -> row.id == id },
                        notice = text(R.string.ican_health_removed),
                    )
                }
            }
            if (result.getOrNull() == true) refresh()
        }
    }

    private fun operationError(fallback: Int, failure: Throwable?): String =
        if (failure is ICanHealthCloudClient.SessionExpired) {
            text(R.string.ican_health_login_failed, "")
        } else {
            text(fallback, failure?.message ?: "")
        }

    private fun loadError(failure: Throwable): String =
        if (failure is ICanHealthCloudClient.SessionExpired) {
            text(R.string.ican_health_login_failed, "")
        } else {
            text(R.string.ican_health_follower_load_failed, failure.message ?: "")
        }
}
