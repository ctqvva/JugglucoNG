@file:OptIn(ExperimentalMaterial3Api::class)

package tk.glucodata.ui.journal

import android.Manifest
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.scrollsUnderTopBar
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import tk.glucodata.R

private const val GEMMA_SIZE = "2.48 GB"
internal const val CHAT_GPT = "ChatGPT"
private const val GEMMA = "Gemma 4 E2B"
private const val NANO = "Gemini Nano"
private const val LOCAL_GPU = "GPU"
private enum class Provider { NANO, GEMMA, CHATGPT }

@Composable
internal fun MealPhotoAction(onConfirmed: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }, shapes = ButtonDefaults.shapes()) {
        Text(stringResource(R.string.meal_photo_title))
    }
    if (open) MealPhotoDialog({ open = false }) {
        open = false
        onConfirmed(it)
    }
}

@Composable
private fun MealPhotoDialog(dismiss: () -> Unit, confirm: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var photo by remember { mutableStateOf<Bitmap?>(null) }
    var foods by remember { mutableStateOf<MealResult?>(null) }
    var provider by remember { mutableStateOf(Provider.NANO) }
    val gemma = provider == Provider.GEMMA
    val cloud = provider == Provider.CHATGPT
    var modelReady by remember { mutableStateOf(context.mealModel().exists()) }
    var removeModel by remember { mutableStateOf(false) }
    var offerDownload by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<Float?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var download by remember { mutableStateOf(false) }
    var signedIn by remember { mutableStateOf(ChatGptSignIn.token() != null) }
    var registration by remember { mutableStateOf(ChatGptSignIn.Registration.NONE) }
    var loginDenied by remember { mutableStateOf<Int?>(null) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { context.cleanAbandonedMealDownload() }
    }
    // The local registration outlives the in-memory token. Allow switching accounts
    // even after a restart or if the session expires while the picker is open.
    LaunchedEffect(busy) {
        if (!busy) {
            try {
                registration = ChatGptSignIn.registrationState(context)
            } catch (_: Exception) {
                ensureActive()
                error = R.string.status_connection_failed
            }
        }
    }
    LaunchedEffect(signedIn) {
        if (signedIn) {
            ChatGptSignIn.expiresAt()?.let { delay(it - System.currentTimeMillis()) }
            signedIn = ChatGptSignIn.token() != null
        }
    }

    fun runTask(failure: Int = R.string.meal_photo_failed, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                action()
            } catch (_: NanoUnavailable) {
                error = R.string.meal_photo_unavailable
            } catch (_: Exception) {
                ensureActive()
                error = failure
            } finally {
                signedIn = ChatGptSignIn.token() != null
                busy = false
            }
        }
    }

    var cameraOpen by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) cameraOpen = true else error = R.string.meal_photo_read_error
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) runTask(R.string.meal_photo_read_error) { photo = readMealPhoto(context, uri) }
    }
    if (cameraOpen) {
        MealPhotoCamera(
            gemma = gemma, manual = cloud,
            onReview = { image, answer ->
                cameraOpen = false
                photo = image
                foods = answer
            },
            onDismiss = { cameraOpen = false },
            onFailure = {
                cameraOpen = false
                error = R.string.meal_photo_read_error
            },
            onCaptured = { jpeg ->
                cameraOpen = false
                runTask(R.string.meal_photo_read_error) {
                    photo = withContext(Dispatchers.IO) { decodeMealPhoto(jpeg) }
                }
            }
        )
        return
    }
    val result = foods
    if (result != null) {
        MealPhotoReview(requireNotNull(photo), result, { foods = null }, confirm)
        return
    }
    fun back() {
        if (photo != null && !busy) {
            photo = null
            error = null
        } else dismiss()
    }
    if (removeModel) AlertDialog(
        onDismissRequest = { removeModel = false },
        title = { Text(stringResource(R.string.deletequestion)) },
        text = { Text(GEMMA + " · " + GEMMA_SIZE) },
        confirmButton = {
            TextButton(onClick = {
                removeModel = false
                runTask {
                    withContext(Dispatchers.IO) {
                        val removed = context.mealModel().delete()
                        context.cleanAbandonedMealDownload()
                        check(removed)
                    }
                    if (gemma) provider = Provider.NANO
                    modelReady = false
                }
            }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.delete)) }
        },
        dismissButton = {
            TextButton(onClick = { removeModel = false }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
    if (offerDownload) AlertDialog(
        onDismissRequest = { offerDownload = false },
        title = { Text(GEMMA) },
        text = { Text(GEMMA_SIZE + " · GPU · Hugging Face") },
        confirmButton = {
            Button(shapes = ButtonDefaults.shapes(), onClick = {
                offerDownload = false
                runTask {
                    try {
                        progress = 0f
                        context.downloadMealModel { progress = it }
                        modelReady = true
                        provider = Provider.GEMMA
                    } finally { progress = null }
                }
            }) { Text(stringResource(R.string.app_updates_action_download)) }
        },
        dismissButton = {
            TextButton(onClick = { offerDownload = false }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
    MealScreen(R.string.meal_photo_heading, ::back) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState().scrollsUnderTopBar())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val bitmap = photo
            val prompt = mealPrompt(context.resources.configuration.locales[0].toLanguageTag())
            if (bitmap != null) MealPreview(bitmap)
            if (!busy) {
                Text(stringResource(R.string.model), style = MaterialTheme.typography.titleMedium)
                val local = stringResource(R.string.meal_local)
                fun select(next: Provider) {
                    provider = next
                    error = null
                }
                Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainer) {
                    Column(Modifier.selectableGroup()) {
                        ProviderRow(NANO, local, provider == Provider.NANO, { select(Provider.NANO) })
                        if (supportsMealModel()) {
                            HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                            if (modelReady) {
                                ProviderRow(GEMMA, "$local · $LOCAL_GPU", gemma, { select(Provider.GEMMA) }) {
                                    IconButton(onClick = { removeModel = true }, shapes = IconButtonDefaults.shapes()) {
                                        Icon(Symbols.DeleteFilled, contentDescription = stringResource(R.string.delete))
                                    }
                                }
                            } else {
                                TextButton(shapes = ButtonDefaults.shapes(), onClick = { offerDownload = true },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp)) {
                                    Icon(Symbols.DownloadFilled, contentDescription = stringResource(R.string.app_updates_action_download))
                                    Spacer(Modifier.width(12.dp))
                                    Text(GEMMA + " · " + GEMMA_SIZE, Modifier.weight(1f))
                                }
                            }
                        }
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                        ProviderRow(CHAT_GPT, stringResource(if (signedIn) R.string.mq_account_status_signed_in
                            else R.string.clarity_not_signed_in), cloud, { select(Provider.CHATGPT) })
                    }
                }
            }
            error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            when {
                busy -> {
                    val fraction = progress
                    if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                }
                bitmap == null -> {
                    PhotoButton(stringResource(R.string.meal_photo_camera), Symbols.PhotoCameraFilled, primary = true) {
                        if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                            cameraOpen = true
                        } else permission.launch(Manifest.permission.CAMERA)
                    }
                    PhotoButton(stringResource(R.string.select_gallery_button), Symbols.ImageFilled) {
                        try {
                            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        } catch (_: Exception) {
                            error = R.string.meal_photo_read_error
                        }
                    }
                }
                !cloud -> {
                    PhotoButton(stringResource(if (!gemma && download) R.string.meal_photo_download else R.string.meal_analyze),
                        primary = true) {
                        runTask {
                            val frame = withContext(Dispatchers.Default) { bitmap.modelSize() }
                            val session = if (gemma) MealEngine(context.applicationContext) else null
                            val answer = session.use { analyzeLocal(context, listOf(frame), it, download = download) }
                            download = answer == null
                            foods = answer
                        }
                    }
                }
            }
            if (!busy && cloud) {
                Text(stringResource(R.string.meal_photo_cloud), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                val denial = loginDenied
                if (!signedIn && denial != null) {
                    Text(stringResource(denial), color = MaterialTheme.colorScheme.error)
                } else if (!signedIn) {
                    if (registration == ChatGptSignIn.Registration.VERIFIED) {
                        Text(stringResource(R.string.meal_reauth), style = MaterialTheme.typography.bodyMedium)
                    }
                    PhotoButton(stringResource(R.string.meal_photo_login), primary = bitmap != null) {
                        runTask(R.string.status_connection_failed) {
                            try {
                                ChatGptSignIn.connect(context)
                            } catch (e: OpenAiHttpError) {
                                loginDenied = when (e.status) {
                                    403 -> R.string.meal_photo_login_denied
                                    429 -> R.string.meal_photo_login_limited
                                    else -> throw e
                                }
                            }
                        }
                    }
                } else if (bitmap != null) {
                    PhotoButton(stringResource(R.string.meal_photo_send), primary = true) {
                        val token = ChatGptSignIn.token()
                        if (token == null) {
                            signedIn = false
                            return@PhotoButton
                        }
                        runTask {
                            foods = withContext(Dispatchers.IO) {
                                val items = withTimeout(90_000) { parseMealEstimate(chatGptEstimate(token, bitmap.mealJpeg(), prompt)) }
                                val catalog = MealCatalog.get(context)
                                MealResult("", items.map { catalog.ground(MealIngredient(it.name, "unknown", it.grams)) }, items)
                            }
                        }
                    }
                }
                if (signedIn || registration == ChatGptSignIn.Registration.VERIFIED ||
                    (registration == ChatGptSignIn.Registration.PENDING && denial == null)
                ) TextButton(
                    onClick = {
                        runTask {
                            ChatGptSignIn.disconnect(context)
                            registration = ChatGptSignIn.Registration.NONE
                        }
                    },
                    shapes = ButtonDefaults.shapes()
                ) {
                    Text(stringResource(if (!signedIn) {
                        R.string.forget
                    } else R.string.mq_account_sign_out_action))
                }
                TextButton(
                    onClick = {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://openai.com/policies/privacy-policy/")))
                        } catch (_: Exception) { error = R.string.status_connection_failed }
                    },
                    shapes = ButtonDefaults.shapes()
                ) { Text(stringResource(R.string.meal_photo_privacy)) }
            }
            if (busy) TextButton(onClick = dismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
        }
    }
}

@Composable
internal fun MealScreen(title: Int, back: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        AppScaffold(
            modifier = Modifier.fillMaxSize().imePadding(),
            topBar = { AppTopBar(title = stringResource(title), onNavigateBack = back) }
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding), content = content)
        }
    }
}

@Composable
private fun ProviderRow(
    title: String, subtitle: String, selected: Boolean, choose: () -> Unit,
    trailing: @Composable () -> Unit = {}
) {
    Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).selectable(selected, role = Role.RadioButton, onClick = choose)
            .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RadioButton(selected, onClick = null)
            Column {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        trailing()
    }
}

@Composable
private fun PhotoButton(
    label: String, icon: ImageVector? = null, primary: Boolean = false, onClick: () -> Unit
) {
    Button(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        colors = if (primary) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
        shapes = ButtonDefaults.shapes()) {
        if (icon != null) {
            Icon(icon, contentDescription = null)
            Spacer(Modifier.width(8.dp))
        }
        Text(label)
    }
}
