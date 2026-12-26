@file:OptIn(ExperimentalMaterial3Api::class)

package tk.glucodata.ui.journal

import android.Manifest
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.components.SettingsChoice
import tk.glucodata.ui.components.SettingsControlsCard
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.components.StableModalBottomSheet
import tk.glucodata.ui.components.CardPosition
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
import kotlinx.coroutines.Dispatchers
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
    IconButton(onClick = { open = true }, shapes = IconButtonDefaults.shapes()) {
        Icon(Symbols.PhotoCameraFilled, contentDescription = stringResource(R.string.meal_photo_title))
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
    var signedIn by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(true) }
    var account by remember { mutableStateOf(false) }
    var registration by remember { mutableStateOf(ChatGptSignIn.Registration.NONE) }
    var loginDenied by remember { mutableStateOf<Int?>(null) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { context.cleanAbandonedMealDownload() }
    }
    // A cached result or rate limit can complete within one frame. A busy flag
    // alone misses those transitions and can leave the account controls hidden.
    var accountRevision by remember { mutableStateOf(0) }
    LaunchedEffect(accountRevision) {
        try {
            registration = ChatGptSignIn.registrationState(context)
            signedIn = ChatGptSignIn.signedIn(context)
        } catch (_: Exception) {
            ensureActive()
            error = R.string.status_connection_failed
        } finally { checking = false }
    }
    fun runTask(failure: Int = R.string.meal_photo_failed, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                action()
            } catch (e: OpenAiHttpError) {
                error = if (e.status == 429) R.string.meal_photo_login_limited else R.string.status_connection_failed
            } catch (_: MealGpuTimeout) {
                error = R.string.meal_gpu_timeout
            } catch (_: NanoUnavailable) {
                error = R.string.meal_photo_unavailable
            } catch (_: Exception) {
                ensureActive()
                error = failure
            } finally {
                checking = true
                accountRevision++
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
    MealScreen(R.string.meal_photo_heading, ::back, dirty = photo != null && !busy) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val bitmap = photo
            val prompt = mealPrompt(context.resources.configuration.locales[0].toLanguageTag())
            if (bitmap != null) MealPreview(bitmap)
            if (!busy) {
                val options = Provider.entries.filter { it != Provider.GEMMA || supportsMealModel() }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SettingsControlsCard(position = if (gemma) CardPosition.TOP else CardPosition.SINGLE) {
                        SettingsChoice(
                            title = when (provider) {
                                Provider.NANO -> NANO + " · " + stringResource(R.string.meal_local)
                                Provider.GEMMA -> "$GEMMA · $LOCAL_GPU"
                                Provider.CHATGPT -> stringResource(if (signedIn) R.string.mq_account_status_signed_in
                                    else R.string.clarity_not_signed_in)
                            },
                            titleTrailingContent = if (cloud) {
                                {
                                    IconButton(onClick = { account = true }, shapes = IconButtonDefaults.shapes()) {
                                        Icon(Symbols.InfoFilled, stringResource(R.string.mq_account_section_credentials))
                                    }
                                }
                            } else null,
                            maxItemsPerRow = with(androidx.compose.ui.platform.LocalConfiguration.current) {
                                if (screenWidthDp < 280 * fontScale) 2 else options.size
                            },
                            options = options, labels = options.map {
                                when (it) {
                                    Provider.NANO -> "Nano"
                                    Provider.GEMMA -> "Gemma"
                                    Provider.CHATGPT -> CHAT_GPT
                                }
                            }, selectedOption = provider, onOptionSelected = {
                                provider = it
                                error = null
                            }
                        )
                    }
                    if (gemma) SettingsItem(
                        title = if (modelReady) stringResource(R.string.meal_local) else "$GEMMA · $GEMMA_SIZE",
                        subtitle = if (modelReady) GEMMA_SIZE else null,
                        position = CardPosition.BOTTOM,
                        onClick = { if (modelReady) removeModel = true else offerDownload = true },
                        trailingContent = {
                            Icon(if (modelReady) Symbols.DeleteFilled else Symbols.DownloadFilled,
                                stringResource(if (modelReady) R.string.delete else R.string.app_updates_action_download))
                        }
                    )
                }
            }
            error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            when {
                busy -> {
                    val fraction = progress
                    if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                }
                gemma && !modelReady -> Unit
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
            if (!busy && cloud && !checking) {
                if (bitmap != null) Text(stringResource(R.string.meal_photo_cloud), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                val denial = loginDenied
                if (!signedIn && denial != null) {
                    Text(stringResource(denial), color = MaterialTheme.colorScheme.error)
                } else if (!signedIn) {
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
                        runTask(R.string.status_connection_failed) {
                            val token = ChatGptSignIn.access(context)
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            foods = withContext(Dispatchers.IO) {
                                val items = withTimeout(90_000) { parseMealEstimate(chatGptEstimate(token, bitmap.mealJpeg(), prompt)) }
                                val catalog = MealCatalog.get(context)
                                MealResult("", items.map { catalog.ground(MealIngredient(it.name, "unknown", it.grams)) }, items)
                            }
                        }
                    }
                }
                if (account) AlertDialog(
                    onDismissRequest = { account = false },
                    title = { Text(CHAT_GPT) },
                    text = { Text(stringResource(R.string.meal_photo_cloud)) },
                    confirmButton = {
                        TextButton(onClick = {
                            account = false
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://openai.com/policies/privacy-policy/")))
                            } catch (_: Exception) { error = R.string.status_connection_failed }
                        }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.meal_photo_privacy)) }
                    },
                    dismissButton = {
                        if (registration != ChatGptSignIn.Registration.NONE) TextButton(
                            onClick = {
                                account = false
                                runTask {
                                    if (!ChatGptSignIn.disconnect(context, forget = !signedIn)) error = R.string.meal_revoke_failed
                                    signedIn = false
                                }
                            }, shapes = ButtonDefaults.shapes()
                        ) { Text(stringResource(if (signedIn) R.string.mq_account_sign_out_action else R.string.forget)) }
                    }
                )
            }
            if (busy) TextButton(onClick = dismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
        }
    }
}

@Composable
internal fun MealScreen(
    title: Int, back: () -> Unit, dirty: Boolean = false, action: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit
) {
    val latestBack by androidx.compose.runtime.rememberUpdatedState(back)
    val protect by androidx.compose.runtime.rememberUpdatedState(dirty)
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { target ->
        if (target == SheetValue.Hidden && protect) {
            latestBack()
            false
        } else true
    })
    StableModalBottomSheet(onDismissRequest = back, sheetState = state, adaptiveHeight = true) {
        Column(Modifier.fillMaxWidth().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(title), style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
                action()
                IconButton(onClick = back, shapes = IconButtonDefaults.shapes()) {
                    Icon(Symbols.CloseFilled, stringResource(R.string.close))
                }
            }
            content()
        }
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
