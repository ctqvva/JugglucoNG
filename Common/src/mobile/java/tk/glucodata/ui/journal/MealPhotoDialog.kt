@file:OptIn(ExperimentalMaterial3Api::class)

package tk.glucodata.ui.journal

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import tk.glucodata.R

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
    var foods by remember { mutableStateOf<List<EstimatedFood>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var download by remember { mutableStateOf(false) }
    var signedIn by remember { mutableStateOf(ChatGptSignIn.token() != null) }
    var registered by remember { mutableStateOf(false) }

    // The local registration outlives the in-memory token. Allow switching accounts
    // even after a restart or if the session expires while the picker is open.
    LaunchedEffect(busy) {
        if (!busy) {
            try {
                registered = ChatGptSignIn.hasRegistration(context)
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

    var capture by remember { mutableStateOf<File?>(null) }
    DisposableEffect(Unit) { onDispose { capture?.delete() } }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val file = capture ?: return@rememberLauncherForActivityResult
        if (!success) {
            file.delete()
            capture = null
        } else runTask(R.string.meal_photo_read_error) {
            try {
                val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
                photo = readMealPhoto(context, uri)
            } finally {
                file.delete()
                capture = null
            }
        }
    }
    fun takePhoto() {
        try {
            val folder = File(context.cacheDir, "exports/mealPhoto").apply { mkdirs() }
            folder.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 3_600_000 }?.forEach { it.delete() }
            val file = File.createTempFile("meal-", ".jpg", folder)
            capture = file
            camera.launch(FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file))
        } catch (_: Exception) {
            capture?.delete()
            capture = null
            error = R.string.meal_photo_read_error
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) takePhoto() else error = R.string.meal_photo_read_error
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) runTask(R.string.meal_photo_read_error) { photo = readMealPhoto(context, uri) }
    }
    val result = foods
    if (result != null) {
        MealPhotoReview(requireNotNull(photo), result, dismiss, confirm)
        return
    }
    AlertDialog(
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp),
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.meal_photo_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val bitmap = photo
                val prompt = mealPrompt(context.resources.configuration.locales[0].toLanguageTag())
                if (bitmap != null) Image(
                    bitmap.asImageBitmap(), contentDescription = stringResource(R.string.photo),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp)
                )
                error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                when {
                    busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    bitmap == null -> {
                        PhotoButton(stringResource(R.string.meal_photo_camera)) {
                            if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                takePhoto()
                            } else permission.launch(Manifest.permission.CAMERA)
                        }
                        PhotoButton(stringResource(R.string.select_gallery_button)) {
                            try {
                                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            } catch (_: Exception) {
                                error = R.string.meal_photo_read_error
                            }
                        }
                    }
                    else -> {
                        PhotoButton(if (download) stringResource(R.string.meal_photo_download) else stringResource(R.string.meal_photo_nano)) {
                            runTask {
                                val answer = withContext(Dispatchers.IO) {
                                    withTimeout(if (download) 600_000L else 90_000L) { nanoEstimate(bitmap, prompt, download) }
                                }
                                download = answer == null
                                if (answer != null) foods = parseMealEstimate(answer)
                            }
                        }
                    }
                }
                if (!busy) {
                    Text(stringResource(R.string.meal_photo_cloud))
                    if (!signedIn) {
                        PhotoButton(stringResource(R.string.meal_photo_login)) {
                            runTask(R.string.status_connection_failed) { ChatGptSignIn.connect(context) }
                        }
                    } else if (bitmap != null) {
                        PhotoButton(stringResource(R.string.meal_photo_send)) {
                            val token = ChatGptSignIn.token()
                            if (token == null) {
                                signedIn = false
                                return@PhotoButton
                            }
                            runTask {
                                foods = withContext(Dispatchers.IO) {
                                    withTimeout(90_000) { parseMealEstimate(chatGptEstimate(token, bitmap.mealJpeg(), prompt)) }
                                }
                            }
                        }
                    } else {
                        Text(stringResource(R.string.mq_account_status_signed_in))
                    }
                    if (registered || signedIn) TextButton(
                        onClick = { runTask { ChatGptSignIn.disconnect(context) } },
                        shapes = ButtonDefaults.shapes()
                    ) { Text(stringResource(R.string.mq_account_sign_out_action)) }
                    TextButton(
                        onClick = {
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://openai.com/policies/privacy-policy/")))
                            } catch (_: Exception) { error = R.string.status_connection_failed }
                        },
                        shapes = ButtonDefaults.shapes()
                    ) { Text(stringResource(R.string.meal_photo_privacy)) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = dismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
        }
    )
}

@Composable
internal fun MealPhotoReview(bitmap: Bitmap, result: List<EstimatedFood>, dismiss: () -> Unit, confirm: (String) -> Unit) {
    var total by remember { mutableStateOf("") }
    var discard by remember { mutableStateOf(false) }
    fun close() { if (total.isBlank()) dismiss() else discard = true }
    val confirmed = confirmedCarbs(total)
    AlertDialog(
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp),
        onDismissRequest = ::close,
        title = { Text(stringResource(R.string.meal_photo_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Image(
                    bitmap.asImageBitmap(), contentDescription = stringResource(R.string.photo),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 144.dp)
                )
                Text(stringResource(R.string.meal_photo_warning), color = MaterialTheme.colorScheme.error)
                result.forEach { food ->
                    Text(stringResource(R.string.meal_photo_item, food.name, food.grams, food.low, food.high))
                }
                Text(
                    stringResource(R.string.meal_photo_range, result.sumOf { it.low }, result.sumOf { it.high }),
                    style = MaterialTheme.typography.titleMedium
                )
                OutlinedTextField(
                    value = total, onValueChange = { total = it }, singleLine = true,
                    label = { Text(stringResource(R.string.meal_photo_total)) },
                    isError = total.isNotEmpty() && confirmed == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = confirmed != null, onClick = { confirmed?.let(confirm) }, shapes = ButtonDefaults.shapes()
            ) { Text(stringResource(R.string.confirm)) }
        },
        dismissButton = {
            TextButton(onClick = ::close, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
        }
    )
    if (discard) AlertDialog(
        onDismissRequest = { discard = false },
        title = { Text(stringResource(R.string.lumiflex_discard_changes_title)) },
        confirmButton = {
            TextButton(onClick = dismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.app_updates_action_discard)) }
        },
        dismissButton = {
            TextButton(onClick = { discard = false }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
        }
    )
}

@Composable
private fun PhotoButton(label: String, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) {
        Text(label)
    }
}
