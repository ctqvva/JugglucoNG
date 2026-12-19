package tk.glucodata.ui

import tk.glucodata.ui.components.RevealSettingsSearchAnchor
import androidx.compose.foundation.lazy.rememberLazyListState
import tk.glucodata.ui.components.IconButtonTooltip
import androidx.compose.material3.IconButtonDefaults
import android.widget.Toast
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.JournalTreatmentUploadAccess
import tk.glucodata.Natives
import tk.glucodata.NightPost
import tk.glucodata.NightscoutTokenGrant
import tk.glucodata.R
import tk.glucodata.data.journal.JournalSyncFailure
import tk.glucodata.data.journal.JournalSyncStatus
import tk.glucodata.data.journal.JournalTreatmentUploader
import tk.glucodata.drivers.nightscout.NightscoutFollowerPollPolicy
import tk.glucodata.drivers.nightscout.NightscoutFollowerRegistry
import tk.glucodata.drivers.nightscout.NightscoutModePreference
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.MasterSwitchCard
import tk.glucodata.ui.components.SettingsSwitchItem
import tk.glucodata.ui.components.SettingsChoice
import tk.glucodata.ui.components.SettingsControlsCard
import tk.glucodata.ui.components.cardShape
import tk.glucodata.ui.util.ConnectedButtonGroup
import tk.glucodata.ui.symbols.Symbols

// Sealed result for test connection so we don't parse strings
private sealed class TestState {
    object Idle : TestState()
    object Testing : TestState()
    data class Ok(val code: Int) : TestState()
    data class Err(val message: String) : TestState()
}

/**
 * Outcome of a forced token exchange. The permissions are shown because they are the point:
 * a role fixed on the server is only in effect once a token carries it.
 */
private sealed class TokenState {
    object Idle : TokenState()
    object Refreshing : TokenState()
    data class Ok(val expiresAtMillis: Long, val permissions: List<String>) : TokenState()
    data class Err(val message: String) : TokenState()
}

private enum class NightscoutHelp { GENERAL, POLLING }

private val SHA1_SECRET_REGEX = Regex("^[0-9a-fA-F]{40}$")

/** "HTTP 403" reads the same in every locale; a request that never got an answer does not. */
internal fun failureDetail(context: android.content.Context, code: Int, message: String = ""): String {
    val base = when {
        code > 0 -> "HTTP $code"
        code == NightPost.ERROR_INVALID_URL || code == NightPost.ERROR_CONFIG ->
            context.getString(R.string.nightscout_status_treatments_invalid_config)
        else -> context.getString(R.string.nightscout_status_treatments_no_response)
    }
    val trimmed = message.trim()
    return if (trimmed.isEmpty() || trimmed.equals(base, ignoreCase = true)) {
        base
    } else {
        "$base, $trimmed"
    }
}
/**
 * The test must probe the same API family the uploader is configured for: servers that
 * keep the two auth schemes apart refuse a v3 Bearer token on a v1 endpoint, which makes
 * a correctly working v3 setup look broken.
 */
internal fun nightscoutTestEndpointPath(useV3: Boolean): String =
    if (useV3) "api/v3/status" else "api/v1/status.json"

internal fun nightscoutTestUsesV3(
    mode: NightscoutModePreference.Mode,
    uploadV3: Boolean,
    followV3: Boolean
): Boolean = if (mode == NightscoutModePreference.Mode.FOLLOW) followV3 else uploadV3

internal fun nightscoutResponseDetail(body: String): String {
    return NightscoutTokenGrant.refusalMessage(body)
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(240)
}

private fun applyNightscoutTestAuth(
    connection: java.net.HttpURLConnection,
    baseUrl: String,
    secret: String,
    useV3: Boolean
) {
    val trimmed = secret.trim()
    if (trimmed.isEmpty()) return
    val alreadyBearer = trimmed.startsWith("Bearer ", ignoreCase = true) ||
        trimmed.startsWith("token=", ignoreCase = true)
    if (useV3 && !alreadyBearer && !SHA1_SECRET_REGEX.matches(trimmed)) {
        val encodedSecret = java.net.URLEncoder.encode(trimmed, Charsets.UTF_8.name())
        val tokenConnection = (java.net.URL("$baseUrl/api/v2/authorization/request/$encodedSecret").openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
        }
        try {
            if (tokenConnection.responseCode in 200..299) {
                val body = tokenConnection.inputStream.bufferedReader().use { it.readText() }
                val token = org.json.JSONObject(body).optString("token")
                if (token.isNotBlank()) {
                    connection.setRequestProperty("Authorization", "Bearer $token")
                    return
                }
            }
        } catch (_: Exception) {
            // Fall back to the v1/follower auth header below.
        } finally {
            tokenConnection.disconnect()
        }
    }
    NightscoutFollowerRegistry.applyAuth(connection, trimmed)
}

/** Whether either Nightscout direction is live, the way this screen's master switch reads it. */
internal fun isNightscoutActive(context: android.content.Context): Boolean =
    Natives.getuseuploader() || NightscoutFollowerRegistry.loadConfig(context).enabled

/**
 * Flip the configured Nightscout link on or off from outside this screen. Works from what is
 * stored rather than from what a screen is holding, so the settings row and the master switch
 * here always land on the same state.
 */
internal fun setNightscoutActive(context: android.content.Context, active: Boolean) {
    val config = NightscoutFollowerRegistry.loadConfig(context)
    val mode = NightscoutModePreference.load(
        context = context,
        legacyUploaderActive = Natives.getuseuploader(),
        legacyFollowerEnabled = config.enabled,
    )
    val url = Natives.getnightuploadurl().orEmpty()
    val secret = Natives.getnightuploadsecret().orEmpty()
    val normalizedUrl = NightscoutFollowerRegistry.normalizeUrl(url)
    val uploadActive = active && mode == NightscoutModePreference.Mode.UPLOAD
    val followActive = active && mode == NightscoutModePreference.Mode.FOLLOW

    NightPost.saveNightUploaderConfig(url.trim(), secret.trim(), uploadActive, Natives.getnightscoutV3())
    // The stored failure describes the old settings; keep it off the screen until the next
    // attempt has run under the new ones.
    NightPost.clearDeviceStatusOutcome()
    when {
        followActive && normalizedUrl.isNotBlank() ->
            NightscoutFollowerRegistry.enableFollowerSensor(
                context, normalizedUrl, secret, useV3 = config.useV3
            )
        followActive ->
            NightscoutFollowerRegistry.saveConfig(
                context, enabled = true, url = normalizedUrl, secret = secret, useV3 = config.useV3
            )
        else -> {
            if (config.enabled) NightscoutFollowerRegistry.disableFollowerSensor(context)
            NightscoutFollowerRegistry.saveConfig(
                context, enabled = false, url = normalizedUrl, secret = secret, useV3 = config.useV3
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NightscoutSettingsScreen(navController: NavController) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    var url by rememberSaveable { mutableStateOf(Natives.getnightuploadurl() ?: "") }
    var secret by rememberSaveable { mutableStateOf(Natives.getnightuploadsecret() ?: "") }
    val initialUploaderActive = remember { Natives.getuseuploader() }
    val followerConfig = remember { NightscoutFollowerRegistry.loadConfig(context) }
    var isActive by rememberSaveable { mutableStateOf(initialUploaderActive || followerConfig.enabled) }
    var sendTreatments by rememberSaveable { mutableStateOf(Natives.getpostTreatments()) }
    var sendLongInsulin by rememberSaveable { mutableStateOf(JournalTreatmentUploader.getSendLongInsulin()) }
    var followerSendTreatments by rememberSaveable {
        mutableStateOf(NightscoutFollowerRegistry.loadSendTreatments(context))
    }
    var receiveTreatments by rememberSaveable { mutableStateOf(JournalTreatmentUploader.getReceiveTreatments()) }
    var uploadIob by rememberSaveable { mutableStateOf(NightPost.getUploadIob()) }
    var uploadSensorStart by rememberSaveable { mutableStateOf(NightPost.getUploadSensorStart()) }
    // The journal is switched on and off on its own screen, so once per visit is enough.
    val journalEnabled = remember(context) { tk.glucodata.JournalEnabled.isOn(context) }
    var isV3 by rememberSaveable { mutableStateOf(Natives.getnightscoutV3()) }
    var followerV3 by rememberSaveable { mutableStateOf(followerConfig.useV3) }
    var showSecret by rememberSaveable { mutableStateOf(false) }
    var lastResponseCode by rememberSaveable { mutableStateOf(0) }
    var lastResponseBody by rememberSaveable { mutableStateOf("") }
    var lastAttemptTime by rememberSaveable { mutableStateOf(0L) }
    var lastSuccessTime by rememberSaveable { mutableStateOf(0L) }
    var retryMinutes by rememberSaveable { mutableStateOf(0) }
    var uploaderRunning by rememberSaveable { mutableStateOf(false) }
    var treatmentSync by remember { mutableStateOf(JournalSyncStatus.state()) }
    var deviceStatusOutcome by rememberSaveable { mutableStateOf(NightPost.DEVICE_STATUS_NONE) }
    var deviceStatusCode by rememberSaveable { mutableStateOf(0) }
    var testState by remember { mutableStateOf<TestState>(TestState.Idle) }
    var tokenState by remember { mutableStateOf<TokenState>(TokenState.Idle) }
    var help by rememberSaveable { mutableStateOf<NightscoutHelp?>(null) }

    var mode by rememberSaveable {
        mutableStateOf(
            NightscoutModePreference.load(
                context = context,
                legacyUploaderActive = initialUploaderActive,
                legacyFollowerEnabled = followerConfig.enabled,
            )
        )
    }

    fun persistSettings(connectFollower: Boolean = false) {
        val previousUrl = Natives.getnightuploadurl().orEmpty().trim()
        val previousSecret = Natives.getnightuploadsecret().orEmpty().trim()
        val previousV3 = Natives.getnightscoutV3()
        val previousFollowerV3 = NightscoutFollowerRegistry.loadConfig(context).useV3

        NightscoutModePreference.save(context, mode)
        val uploadActive = isActive && mode == NightscoutModePreference.Mode.UPLOAD
        val followActive = isActive && mode == NightscoutModePreference.Mode.FOLLOW
        val normalizedUrl = NightscoutFollowerRegistry.normalizeUrl(url)

        NightPost.saveNightUploaderConfig(url.trim(), secret.trim(), uploadActive, isV3)
        // The old device-status failure describes the old settings; keep it off the screen
        // until the next attempt has run under the new ones.
        NightPost.clearDeviceStatusOutcome()
        deviceStatusOutcome = NightPost.DEVICE_STATUS_NONE
        Natives.setpostTreatments(sendTreatments)
        JournalTreatmentUploader.setSendLongInsulin(sendLongInsulin)
        JournalTreatmentUploader.setReceiveTreatments(receiveTreatments)
        if (followActive) {
            if (normalizedUrl.isBlank()) {
                NightscoutFollowerRegistry.saveConfig(context, enabled = true, url = normalizedUrl, secret = secret, useV3 = followerV3)
            } else if (connectFollower) {
                NightscoutFollowerRegistry.enableFollowerSensor(context, normalizedUrl, secret, useV3 = followerV3)
            } else {
                NightscoutFollowerRegistry.saveConfig(context, enabled = true, url = normalizedUrl, secret = secret, useV3 = followerV3)
            }
        } else {
            if (NightscoutFollowerRegistry.loadConfig(context).enabled) {
                NightscoutFollowerRegistry.disableFollowerSensor(context)
            }
            NightscoutFollowerRegistry.saveConfig(context, enabled = false, url = normalizedUrl, secret = secret, useV3 = followerV3)
        }
        val effectiveV3 = if (mode == NightscoutModePreference.Mode.FOLLOW) followerV3 else isV3
        val effectivePrevV3 = if (mode == NightscoutModePreference.Mode.FOLLOW) previousFollowerV3 else previousV3
        val configChanged =
            NightscoutTokenGrant.normalizeServerUrlPreservingPathCase(url) !=
                NightscoutTokenGrant.normalizeServerUrlPreservingPathCase(previousUrl) ||
                secret.trim() != previousSecret ||
                effectiveV3 != effectivePrevV3
        if (configChanged) {
            JournalTreatmentUploadAccess.onDeleteRetryReset(wakeIfPending = true)
        }
    }

    fun refreshStatus() {
        lastResponseCode = Natives.getnightscoutlastresponsecode()
        lastResponseBody = NightPost.getLastNativeUploadResponseBody()
        lastAttemptTime = Natives.getnightscoutlastattempttime()
        lastSuccessTime = Natives.getnightscoutlastsuccesstime()
        retryMinutes = Natives.getnightscoutretryminutes()
        uploaderRunning = Natives.getnightscoutuploaderrunning()
        treatmentSync = JournalSyncStatus.state()
        deviceStatusOutcome = NightPost.getDeviceStatusOutcome()
        deviceStatusCode = NightPost.getDeviceStatusLastCode()
    }

    fun requireUrl(): Boolean {
        if (NightscoutFollowerRegistry.normalizeUrl(url).isBlank()) {
            Toast.makeText(context, context.getString(R.string.nightscout_follow_url_required), Toast.LENGTH_SHORT).show()
            return false
        }
        return true
    }

    fun testConnection() {
        if (!requireUrl()) return
        testState = TestState.Testing
        coroutineScope.launch {
            testState = withContext(Dispatchers.IO) {
                try {
                    val baseUrl = NightscoutFollowerRegistry.normalizeUrl(url)
                    val testV3 = nightscoutTestUsesV3(mode, uploadV3 = isV3, followV3 = followerV3)
                    val path = nightscoutTestEndpointPath(testV3)
                    val conn = (java.net.URL("$baseUrl/$path").openConnection() as java.net.HttpURLConnection).apply {
                        connectTimeout = 10_000
                        readTimeout = 10_000
                        requestMethod = "GET"
                        setRequestProperty("Accept", "application/json")
                    }
                    applyNightscoutTestAuth(conn, baseUrl, secret, testV3)
                    val code = conn.responseCode
                    conn.disconnect()
                    // A bare status code sends people debugging the server; the endpoint says
                    // which API family answered.
                    if (code in 200..299) TestState.Ok(code) else TestState.Err("HTTP $code ($path)")
                } catch (e: Exception) {
                    TestState.Err(e.localizedMessage?.take(80) ?: context.getString(R.string.status_connection_failed))
                }
            }
        }
    }

    fun refreshToken() {
        if (!requireUrl()) return
        tokenState = TokenState.Refreshing
        // The exchange reads the stored URL and access token, so what is on screen has to be
        // stored first -- the same as "Send now" does.
        persistSettings()
        coroutineScope.launch {
            tokenState = withContext(Dispatchers.IO) {
                try {
                    val exchange = NightPost.refreshToken()
                    val grant = exchange.grant()
                    if (grant != null) {
                        JournalTreatmentUploadAccess.onDeleteRetryReset(wakeIfPending = true)
                        TokenState.Ok(grant.expiresAtMillis, grant.permissions)
                    } else {
                        TokenState.Err(exchange.error().ifBlank { context.getString(R.string.status_connection_failed) })
                    }
                } catch (e: Exception) {
                    TokenState.Err(e.localizedMessage?.take(80) ?: context.getString(R.string.status_connection_failed))
                }
            }
        }
    }

    // Status polling stops when the screen leaves the foreground; composition alone would
    // otherwise keep it hitting the uploader status every 5s in the background.
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(isActive, mode, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                refreshStatus()
                delay(if (isActive && mode == NightscoutModePreference.Mode.UPLOAD) 5_000L else 15_000L)
            }
        }
    }

    DisposableEffect(Unit) {
        refreshStatus()
        onDispose { persistSettings(connectFollower = isActive && mode == NightscoutModePreference.Mode.FOLLOW) }
    }

    fun formatStatusTime(epochSeconds: Long): String {
        if (epochSeconds <= 0L) return context.getString(R.string.nightscout_status_never)
        return java.text.DateFormat.getDateTimeInstance(
            java.text.DateFormat.SHORT,
            java.text.DateFormat.SHORT,
            java.util.Locale.getDefault()
        ).format(java.util.Date(epochSeconds * 1000L))
    }

    // The native uploader reports seconds; the journal sync status is in millis.
    fun formatStatusMillis(epochMillis: Long): String = formatStatusTime(epochMillis / 1000L)

    val uploaderSummary = when {
        !isActive || mode != NightscoutModePreference.Mode.UPLOAD -> context.getString(R.string.nightscout_status_paused)
        uploaderRunning -> context.getString(R.string.nightscout_status_running)
        retryMinutes > 0 -> context.getString(R.string.nightscout_status_retry_in, retryMinutes)
        else -> context.getString(R.string.nightscout_status_waiting)
    }
    val responseSummary = when {
        !isActive || mode != NightscoutModePreference.Mode.UPLOAD -> context.getString(R.string.nightscout_status_paused)
        lastResponseCode == 0 && lastAttemptTime <= 0L -> context.getString(R.string.nightscout_status_waiting)
        lastResponseCode == -2 -> context.getString(R.string.nightscout_status_response_invalid_url)
        lastResponseCode in 200..299 -> context.getString(R.string.nightscout_status_response_ok, lastResponseCode)
        lastResponseCode == 404 -> context.getString(R.string.nightscout_status_response_404)
        lastResponseCode == 413 -> context.getString(R.string.nightscout_status_response_413)
        lastResponseCode > 0 -> {
            val detail = nightscoutResponseDetail(lastResponseBody)
            if (detail.isBlank()) {
                context.getString(R.string.nightscout_status_response_error, lastResponseCode)
            } else {
                context.getString(
                    R.string.nightscout_status_response_error_detail,
                    lastResponseCode,
                    detail
                )
            }
        }
        else -> context.getString(R.string.nightscout_status_waiting)
    }

    val treatmentsChannelActive = isActive && journalEnabled && (
        (mode == NightscoutModePreference.Mode.UPLOAD && sendTreatments) ||
            (mode == NightscoutModePreference.Mode.FOLLOW && followerSendTreatments)
    )
    // The lines above report the native entries uploader only, so they can read HTTP 200 while
    // the JVM-side treatment path has been rejected for days (issue #191).
    val treatmentSummary: String? = when {
        // Off with the journal: nothing is sent then, so an old failure would stay up for good.
        !treatmentsChannelActive -> null
        treatmentSync.failure == JournalSyncFailure.UPLOAD -> context.getString(
            R.string.nightscout_status_treatments_upload_failing,
            formatStatusMillis(treatmentSync.failingSince),
            failureDetail(context, treatmentSync.failureCode),
            formatStatusMillis(treatmentSync.lastAttemptAt)
        )
        treatmentSync.failure == JournalSyncFailure.DELETE -> context.getString(
            R.string.nightscout_status_treatments_delete_failing,
            formatStatusMillis(treatmentSync.failingSince),
            failureDetail(context, treatmentSync.failureCode, treatmentSync.pendingDeleteLastError),
            formatStatusMillis(treatmentSync.lastAttemptAt)
        )
        treatmentSync.lastSuccessAt > 0L -> context.getString(
            R.string.nightscout_status_treatments_ok,
            formatStatusMillis(treatmentSync.lastSuccessAt)
        )
        mode == NightscoutModePreference.Mode.UPLOAD -> context.getString(R.string.nightscout_status_treatments_never)
        else -> null
    }

    val pendingDeletesSummary: String? = when {
        !treatmentsChannelActive || !treatmentSync.hasUnresolvedDeletes -> null
        treatmentSync.pendingDeleteAuthBlocked -> context.getString(
            R.string.nightscout_status_pending_deletes_auth,
            treatmentSync.pendingDeleteCount,
        )
        treatmentSync.pendingDeleteConfigBlocked -> context.getString(
            R.string.nightscout_status_pending_deletes_config,
            treatmentSync.pendingDeleteCount,
        )
        treatmentSync.pendingDeleteNextRetryAt > 0L -> context.getString(
            R.string.nightscout_status_pending_deletes_retry,
            treatmentSync.pendingDeleteCount,
            formatStatusMillis(treatmentSync.pendingDeleteNextRetryAt),
        )
        else -> context.getString(
            R.string.nightscout_status_pending_deletes_queued,
            treatmentSync.pendingDeleteCount,
        )
    }

    // The lines above report the native entries uploader only; the devicestatus channel
    // (IOB) fails on its own, and a "no token" skip must not read like a server rejection.
    val deviceStatusSummary: String? = when {
        !isActive || mode != NightscoutModePreference.Mode.UPLOAD || !journalEnabled || !uploadIob -> null
        deviceStatusOutcome == NightPost.DEVICE_STATUS_NO_TOKEN ->
            context.getString(R.string.nightscout_status_iob_no_token)
        deviceStatusOutcome == NightPost.DEVICE_STATUS_REJECTED -> context.getString(
            R.string.nightscout_status_iob_rejected,
            if (deviceStatusCode > 0) "HTTP $deviceStatusCode" else context.getString(R.string.status_connection_failed)
        )
        else -> null
    }

    val masterSubtitle = when (mode) {
        NightscoutModePreference.Mode.UPLOAD -> if (isActive) {
            context.getString(R.string.nightscout_upload_active)
        } else {
            context.getString(R.string.nightscout_upload_paused)
        }
        NightscoutModePreference.Mode.FOLLOW -> when {
            !isActive -> context.getString(R.string.nightscout_follow_status_paused)
            NightscoutFollowerRegistry.normalizeUrl(url).isBlank() -> context.getString(R.string.nightscout_follow_status_config_needed)
            else -> context.getString(R.string.nightscout_follow_status_following)
        }
    }

    AppScaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            AppTopBar(
                title = stringResource(R.string.nightscout_settings_title),
                onNavigateBack = { navController.popBackStack() },
                actions = {
                    NightscoutHelpButton(stringResource(R.string.nightscout_settings_title)) {
                        help = NightscoutHelp.GENERAL
                    }
                },
            )
        }
    ) { padding ->
        val listState = rememberLazyListState().scrollsUnderTopBar()
        // Each mode lists only the rows it has, or an absent one would page to the end.
        RevealSettingsSearchAnchor(
            listState,
            buildSet {
                val upload = mode == NightscoutModePreference.Mode.UPLOAD
                if (journalEnabled) {
                    add(SettingsSearchAnchors.NIGHTSCOUT_SEND_TREATMENTS)
                    if (if (upload) sendTreatments else followerSendTreatments) {
                        add(SettingsSearchAnchors.forRow(R.string.nightscout_send_long_insulin))
                    }
                    if (upload) {
                        add(SettingsSearchAnchors.NIGHTSCOUT_RECEIVE_TREATMENTS)
                        add(SettingsSearchAnchors.NIGHTSCOUT_UPLOAD_IOB)
                    }
                }
                if (upload) {
                    add(SettingsSearchAnchors.forRow(R.string.nightscout_upload_sensor_start))
                    add(SettingsSearchAnchors.NIGHTSCOUT_V3)
                } else {
                    add(SettingsSearchAnchors.forRow(R.string.nightscout_follow_interval_title))
                    add(SettingsSearchAnchors.forRow(R.string.nightscout_follow_use_v3_api))
                }
            }
        )
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item("nightscout_master") {
                MasterSwitchCard(
                    title = stringResource(R.string.active),
                    subtitle = masterSubtitle,
                    checked = isActive,
                    onCheckedChange = { enabled ->
                        isActive = enabled
                        persistSettings(connectFollower = enabled && mode == NightscoutModePreference.Mode.FOLLOW)
                    },
                    icon = Symbols.CloudUploadFilled
                )
            }

            item("nightscout_mode_group") {
                ConnectedButtonGroup(
                    options = listOf(NightscoutModePreference.Mode.UPLOAD, NightscoutModePreference.Mode.FOLLOW),
                    selectedOption = mode,
                    onOptionSelected = { selectedMode ->
                        if (selectedMode == mode) return@ConnectedButtonGroup
                        mode = selectedMode
                        persistSettings(connectFollower = isActive && selectedMode == NightscoutModePreference.Mode.FOLLOW)
                        testState = TestState.Idle
                    },
                    label = {},
                    labelText = { selectedMode ->
                        when (selectedMode) {
                            NightscoutModePreference.Mode.UPLOAD -> context.getString(R.string.nightscout_mode_upload)
                            NightscoutModePreference.Mode.FOLLOW -> context.getString(R.string.nightscout_mode_follow)
                        }
                    },
                    icon = { selectedMode ->
                        when (selectedMode) {
                            NightscoutModePreference.Mode.UPLOAD -> Symbols.CloudUploadFilled
                            NightscoutModePreference.Mode.FOLLOW -> Symbols.LinkFilled
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    itemHeight = 48.dp,
                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    unselectedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // URL + secret are shared by upload and follow.
            item("nightscout_connection_card") {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                    shape = cardShape(CardPosition.SINGLE),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedTextField(
                            value = url,
                            onValueChange = { newUrl ->
                                url = newUrl
                                testState = TestState.Idle
                            },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text(stringResource(R.string.nightscout_url_label)) },
                            placeholder = { Text(stringResource(R.string.nightscout_url_placeholder)) },
                            leadingIcon = { Icon(Symbols.LinkFilled, contentDescription = null) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next)
                        )
                        OutlinedTextField(
                            value = secret,
                            onValueChange = { secret = it; testState = TestState.Idle },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text(stringResource(R.string.nightscout_secret_label)) },
                            leadingIcon = { Icon(Symbols.KeyFilled, contentDescription = null) },
                            visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { persistSettings(connectFollower = isActive && mode == NightscoutModePreference.Mode.FOLLOW) }),
                            trailingIcon = {
                                IconButtonTooltip(if (showSecret) stringResource(R.string.hide_password) else stringResource(R.string.show_password)) {
                                    IconButton(onClick = { showSecret = !showSecret }, shapes = IconButtonDefaults.shapes()) {
                                        Icon(
                                            imageVector = if (showSecret) Symbols.VisibilityOffFilled else Symbols.VisibilityFilled,
                                            contentDescription = if (showSecret) stringResource(R.string.hide_password) else stringResource(R.string.show_password)
                                        )
                                    }
                                }
                            }
                        )
                    }
                }
            }

            // Test the API selected for the current direction.
            item("nightscout_test") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val showTokenAction = mode == NightscoutModePreference.Mode.UPLOAD && isV3
                    val testAction: @Composable (Modifier) -> Unit = { actionModifier ->
                        OutlinedButton(
                            onClick = { testConnection() },
                            enabled = isActive && testState !is TestState.Testing,
                            modifier = actionModifier.heightIn(min = 56.dp),
                            shapes = ButtonDefaults.shapes(),
                            contentPadding = ButtonDefaults.ContentPadding
                        ) {
                            if (testState is TestState.Testing) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.nightscout_test_testing))
                            } else {
                                Icon(Symbols.NetworkCheckFilled, contentDescription = null)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.nightscout_test_connection))
                            }
                        }
                    }
                    val tokenAction: @Composable (Modifier) -> Unit = { actionModifier ->
                        OutlinedButton(
                            onClick = { refreshToken() },
                            enabled = isActive && tokenState !is TokenState.Refreshing,
                            modifier = actionModifier.heightIn(min = 56.dp),
                            shapes = ButtonDefaults.shapes(),
                            contentPadding = ButtonDefaults.ContentPadding
                        ) {
                            if (tokenState is TokenState.Refreshing) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.nightscout_token_refreshing))
                            } else {
                                Icon(Symbols.RefreshFilled, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.nightscout_refresh_token))
                            }
                        }
                    }
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val density = LocalDensity.current
                        val textMeasurer = rememberTextMeasurer()
                        val actionStyle = MaterialTheme.typography.labelLarge
                        val labels = listOf(
                            stringResource(if (testState is TestState.Testing) R.string.nightscout_test_testing else R.string.nightscout_test_connection),
                            stringResource(if (tokenState is TokenState.Refreshing) R.string.nightscout_token_refreshing else R.string.nightscout_refresh_token)
                        )
                        val widestLabel = with(density) {
                            labels.maxOf { textMeasurer.measure(it, style = actionStyle).size.width }.toDp()
                        }
                        // Each button needs its label, a 24dp icon, an 8dp gap and 48dp padding.
                        val requiredRowWidth = (widestLabel + 80.dp) * 2 + 8.dp
                        if (showTokenAction && maxWidth < requiredRowWidth) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                testAction(Modifier.fillMaxWidth())
                                tokenAction(Modifier.fillMaxWidth())
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                testAction(Modifier.weight(1f).fillMaxHeight())
                                if (showTokenAction) tokenAction(Modifier.weight(1f).fillMaxHeight())
                            }
                        }
                    }
                    if (mode == NightscoutModePreference.Mode.UPLOAD && isV3) {
                        when (val t = tokenState) {
                            is TokenState.Ok -> Text(
                                text = stringResource(
                                    R.string.nightscout_token_ok,
                                    formatStatusTime(t.expiresAtMillis / 1000L),
                                    t.permissions.joinToString(", ").ifEmpty { "-" }
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 4.dp)
                            )
                            is TokenState.Err -> Text(
                                stringResource(R.string.nightscout_token_error, t.message),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(horizontal = 4.dp)
                            )
                            else -> {}
                        }
                    }
                    when (val s = testState) {
                        is TestState.Ok -> Text(
                            text = stringResource(R.string.nightscout_test_ok, s.code),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 4.dp)
                        )
                        is TestState.Err -> Text(
                            text = stringResource(R.string.nightscout_test_error, s.message),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 4.dp)
                        )
                        else -> {}
                    }
                }
            }

            // Follow-only items
            if (mode == NightscoutModePreference.Mode.FOLLOW) {
                item("nightscout_follow_interval") {
                    // How often it asks is the whole of what a follower does, and every poll
                    // is a wake-up on a phone with no sensor of its own to pay for it.
                    var pollMinutes by remember {
                        mutableStateOf(NightscoutFollowerRegistry.loadPollMinutes(context))
                    }
                    SettingsControlsCard {
                        SettingsChoice(
                            title = stringResource(R.string.nightscout_follow_interval_title),
                            searchAnchor = SettingsSearchAnchors.forRow(R.string.nightscout_follow_interval_title),
                            options = NightscoutFollowerPollPolicy.CHOICES_MINUTES,
                            labels = NightscoutFollowerPollPolicy.CHOICES_MINUTES.map {
                                stringResource(R.string.minutes_short_format, it)
                            },
                            selectedOption = pollMinutes,
                            onOptionSelected = { minutes ->
                                pollMinutes = minutes
                                NightscoutFollowerRegistry.savePollMinutes(context, minutes)
                            },
                            maxItemsPerRow = 3,
                            titleTrailingContent = {
                                NightscoutHelpButton(stringResource(R.string.nightscout_follow_interval_title)) {
                                    help = NightscoutHelp.POLLING
                                }
                            }
                        )
                    }
                }

                if (journalEnabled) item("nightscout_follow_send_treatments") {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        SettingsSwitchItem(
                            title = stringResource(R.string.nightscout_send_treatments),
                            subtitle = stringResource(R.string.nightscout_send_amounts_desc),
                            checked = followerSendTreatments,
                            onCheckedChange = {
                                // The pass sends to the stored server, so what is on screen has
                                // to be stored first, as leaving the screen would.
                                persistSettings(connectFollower = isActive)
                                followerSendTreatments = it
                                NightscoutFollowerRegistry.saveSendTreatments(context, it)
                                if (it) JournalTreatmentUploadAccess.sendAsFollower()
                            },
                            icon = Symbols.MedicationFilled,
                            iconTint = MaterialTheme.colorScheme.primary,
                            enabled = isActive,
                            position = if (followerSendTreatments) CardPosition.TOP else CardPosition.SINGLE,
                            searchAnchor = SettingsSearchAnchors.NIGHTSCOUT_SEND_TREATMENTS
                        )
                        if (followerSendTreatments) {
                            SettingsSwitchItem(
                                title = stringResource(R.string.nightscout_send_long_insulin),
                                searchAnchor = SettingsSearchAnchors.forRow(R.string.nightscout_send_long_insulin),
                                subtitle = stringResource(R.string.nightscout_send_long_insulin_desc),
                                checked = sendLongInsulin,
                                onCheckedChange = {
                                    persistSettings(connectFollower = isActive)
                                    sendLongInsulin = it
                                    JournalTreatmentUploader.setSendLongInsulin(it)
                                    if (it) JournalTreatmentUploadAccess.sendAsFollower()
                                },
                                icon = Symbols.MedicationFilled,
                                iconTint = MaterialTheme.colorScheme.tertiary,
                                enabled = isActive,
                                position = CardPosition.BOTTOM
                            )
                        }
                        if (followerSendTreatments && (treatmentSync.isFailing || pendingDeletesSummary != null)) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                                shape = cardShape(CardPosition.SINGLE),
                                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (treatmentSummary != null) {
                                        Text(
                                            text = treatmentSummary,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                    if (pendingDeletesSummary != null) {
                                        Text(
                                            text = pendingDeletesSummary,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            persistSettings(connectFollower = isActive)
                                            JournalTreatmentUploadAccess.onDeleteRetryReset(wakeIfPending = false)
                                            JournalTreatmentUploadAccess.sendAsFollower()
                                            refreshStatus()
                                            Toast.makeText(context, context.getString(R.string.sending_now), Toast.LENGTH_SHORT).show()
                                        },
                                        enabled = isActive,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 56.dp),
                                        shapes = ButtonDefaults.shapes(),
                                        contentPadding = ButtonDefaults.ContentPadding
                                    ) {
                                        Icon(Symbols.SendFilled, contentDescription = null)
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(stringResource(R.string.sendnow))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Upload-only items
            if (mode == NightscoutModePreference.Mode.UPLOAD) {
                item("nightscout_status_card") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .alpha(if (isActive) 1f else 0.6f),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                        shape = cardShape(CardPosition.SINGLE),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(text = stringResource(R.string.status), style = MaterialTheme.typography.titleMedium)
                            Text(text = uploaderSummary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                            Text(
                                text = responseSummary,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isActive && lastResponseCode != 0 && lastResponseCode !in 200..299) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                            Text(
                                text = stringResource(R.string.nightscout_status_last_attempt, formatStatusTime(lastAttemptTime)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = stringResource(R.string.nightscout_status_last_success, formatStatusTime(lastSuccessTime)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (treatmentSummary != null) {
                                Text(
                                    text = treatmentSummary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (treatmentSync.isFailing) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                            if (pendingDeletesSummary != null) {
                                Text(
                                    text = pendingDeletesSummary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                            if (deviceStatusSummary != null) {
                                Text(
                                    text = deviceStatusSummary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }

                item("nightscout_options_group") {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        // Every row here but the API one is the journal's: without the journal
                        // there is nothing for them to send or to import into.
                        if (journalEnabled) {
                            SettingsSwitchItem(
                                title = stringResource(R.string.nightscout_send_treatments),
                                subtitle = stringResource(R.string.nightscout_send_amounts_desc),
                                checked = sendTreatments,
                                onCheckedChange = {
                                    sendTreatments = it
                                    Natives.setpostTreatments(it)
                                },
                                icon = Symbols.MedicationFilled,
                                iconTint = MaterialTheme.colorScheme.primary,
                                enabled = isActive,
                                position = CardPosition.TOP,
                                searchAnchor = SettingsSearchAnchors.NIGHTSCOUT_SEND_TREATMENTS
                            )
                            if (sendTreatments) {
                                SettingsSwitchItem(
                                    title = stringResource(R.string.nightscout_send_long_insulin),
                                    searchAnchor = SettingsSearchAnchors.forRow(R.string.nightscout_send_long_insulin),
                                    subtitle = stringResource(R.string.nightscout_send_long_insulin_desc),
                                    checked = sendLongInsulin,
                                    onCheckedChange = {
                                        sendLongInsulin = it
                                        JournalTreatmentUploader.setSendLongInsulin(it)
                                        if (it) Natives.wakeuploader()
                                    },
                                    icon = Symbols.MedicationFilled,
                                    iconTint = MaterialTheme.colorScheme.tertiary,
                                    enabled = isActive,
                                    position = CardPosition.MIDDLE
                                )
                            }
                            SettingsSwitchItem(
                                title = stringResource(R.string.nightscout_receive_amounts),
                                subtitle = stringResource(R.string.nightscout_receive_amounts_desc),
                                checked = receiveTreatments,
                                onCheckedChange = {
                                    receiveTreatments = it
                                    JournalTreatmentUploader.setReceiveTreatments(it)
                                },
                                icon = Symbols.CloudDownloadFilled,
                                iconTint = MaterialTheme.colorScheme.secondary,
                                enabled = isActive,
                                position = CardPosition.MIDDLE,
                                searchAnchor = SettingsSearchAnchors.NIGHTSCOUT_RECEIVE_TREATMENTS
                            )
                            SettingsSwitchItem(
                                title = stringResource(R.string.nightscout_upload_iob),
                                subtitle = stringResource(R.string.nightscout_upload_iob_desc),
                                checked = uploadIob,
                                onCheckedChange = {
                                    uploadIob = it
                                    NightPost.setUploadIob(it)
                                    if (it) Natives.wakeuploader()
                                },
                                icon = Symbols.CloudUploadFilled,
                                iconTint = MaterialTheme.colorScheme.secondary,
                                enabled = isActive,
                                position = CardPosition.MIDDLE,
                                searchAnchor = SettingsSearchAnchors.NIGHTSCOUT_UPLOAD_IOB
                            )
                        }
                        // Sensor metadata, not a journal entry: stays with the journal off.
                        SettingsSwitchItem(
                            title = stringResource(R.string.nightscout_upload_sensor_start),
                            searchAnchor = SettingsSearchAnchors.forRow(R.string.nightscout_upload_sensor_start),
                            subtitle = stringResource(R.string.nightscout_upload_sensor_start_desc),
                            checked = uploadSensorStart,
                            onCheckedChange = {
                                uploadSensorStart = it
                                NightPost.setUploadSensorStart(it)
                                if (it) Natives.wakeuploader()
                            },
                            icon = Symbols.CloudUploadFilled,
                            iconTint = MaterialTheme.colorScheme.secondary,
                            enabled = isActive,
                            position = if (journalEnabled) CardPosition.MIDDLE else CardPosition.TOP
                        )
                        SettingsSwitchItem(
                            title = stringResource(R.string.nightscout_use_v3_api),
                            subtitle = stringResource(R.string.nightscout_use_v3_api_desc),
                            checked = isV3,
                            onCheckedChange = {
                                isV3 = it
                                testState = TestState.Idle
                            },
                            icon = Symbols.ApiFilled,
                            iconTint = MaterialTheme.colorScheme.secondary,
                            enabled = isActive,
                            position = CardPosition.BOTTOM,
                            searchAnchor = SettingsSearchAnchors.NIGHTSCOUT_V3
                        )
                    }
                }

                item("nightscout_send_now") {
                    Button(
                        onClick = {
                            persistSettings()
                            JournalTreatmentUploadAccess.onDeleteRetryReset(wakeIfPending = false)
                            Natives.wakeuploader()
                            refreshStatus()
                            Toast.makeText(context, context.getString(R.string.sending_now), Toast.LENGTH_SHORT).show()
                        },
                        enabled = isActive,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                        ),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding
                    ) {
                        Icon(Symbols.SendFilled, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.sendnow))
                    }
                }

                item("nightscout_resend_reset") {
                    OutlinedButton(
                        onClick = {
                            persistSettings()
                            JournalTreatmentUploadAccess.onDeleteRetryReset(wakeIfPending = false)
                            Natives.resetuploader()
                            refreshStatus()
                            Toast.makeText(context, context.getString(R.string.resend_triggered), Toast.LENGTH_SHORT).show()
                        },
                        enabled = isActive,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.ContentPadding
                    ) {
                        Icon(Symbols.RefreshFilled, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.nightscout_resend_data))
                    }
                }
            }

            if (mode == NightscoutModePreference.Mode.FOLLOW) {
                item("nightscout_follow_options_group") {
                    SettingsSwitchItem(
                        title = stringResource(R.string.nightscout_follow_use_v3_api),
                        searchAnchor = SettingsSearchAnchors.forRow(R.string.nightscout_follow_use_v3_api),
                        subtitle = stringResource(R.string.nightscout_follow_use_v3_api_desc),
                        checked = followerV3,
                        onCheckedChange = {
                            followerV3 = it
                            persistSettings(connectFollower = isActive)
                            testState = TestState.Idle
                        },
                        icon = Symbols.ApiFilled,
                        iconTint = MaterialTheme.colorScheme.secondary,
                        enabled = isActive,
                        position = CardPosition.SINGLE
                    )
                }
            }
        }
    }

    help?.let { topic ->
        val useV3 = if (mode == NightscoutModePreference.Mode.FOLLOW) followerV3 else isV3
        val title = stringResource(when (topic) {
            NightscoutHelp.GENERAL -> R.string.nightscout_settings_title
            NightscoutHelp.POLLING -> R.string.nightscout_follow_interval_title
        })
        AlertDialog(
            onDismissRequest = { help = null },
            title = { Text(title) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    when (topic) {
                        NightscoutHelp.POLLING -> {
                            Text(stringResource(R.string.nightscout_follow_interval_desc))
                            Text(stringResource(R.string.nightscout_follow_interval_doze))
                        }
                        NightscoutHelp.GENERAL -> {
                            Text(stringResource(R.string.nightscout_api_help))
                            if (mode == NightscoutModePreference.Mode.UPLOAD) {
                                Text(stringResource(R.string.nightscout_iob_help))
                            }
                            if (useV3) {
                                Text(
                                    stringResource(R.string.nightscout_permissions_title),
                                    style = MaterialTheme.typography.titleSmall
                                )
                                SelectionContainer {
                                    Text(stringResource(
                                        if (mode == NightscoutModePreference.Mode.FOLLOW) R.string.nightscout_permissions_follow
                                        else R.string.nightscout_permissions_upload
                                    ))
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { help = null }, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) { Text(stringResource(R.string.close)) }
            }
        )
    }
}

@Composable
private fun NightscoutHelpButton(topic: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(48.dp), shapes = IconButtonDefaults.shapes()) {
        Icon(
            Symbols.Help,
            contentDescription = "$topic: ${stringResource(R.string.help)}",
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
