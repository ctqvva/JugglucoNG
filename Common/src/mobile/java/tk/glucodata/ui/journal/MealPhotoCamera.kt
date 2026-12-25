@file:OptIn(ExperimentalMaterial3Api::class)

package tk.glucodata.ui.journal

import android.util.Size
import android.graphics.Bitmap
import android.hardware.SensorManager
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.ImageAnalysis
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.util.concurrent.Executors
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.ByteArrayOutputStream
import tk.glucodata.Log
import tk.glucodata.R

// Some devices have a usable camera but no activity for ACTION_IMAGE_CAPTURE.
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
@Composable
internal fun MealPhotoCamera(
    gemma: Boolean, manual: Boolean, onReview: (Bitmap, MealResult) -> Unit,
    onDismiss: () -> Unit, onFailure: () -> Unit, onCaptured: (ByteArray) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val main = ContextCompat.getMainExecutor(context)
    val view = remember(context) {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
        }
    }
    var camera by remember { mutableStateOf<ImageCapture?>(null) }
    var capturing by remember { mutableStateOf(false) }
    fun fail(e: Exception) {
        Log.w("MealPhoto", "Camera failed: ${e.javaClass.simpleName}")
        camera = null
        onFailure()
    }

    val scope = rememberCoroutineScope()
    var live by remember { mutableStateOf<MealResult?>(null) }
    var first by remember { mutableStateOf<Bitmap?>(null) }
    var currentFrame by remember { mutableStateOf<Bitmap?>(null) }
    var processing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    DisposableEffect(view, owner, gemma, manual) {
        var disposed = false
        var session: MealEngine? = null
        var analysisJob: kotlinx.coroutines.Job? = null
        val executor = Executors.newSingleThreadExecutor()
        lateinit var frames: MealFrames
        frames = MealFrames(context.getSystemService(SensorManager::class.java)) { bitmap ->
            main.execute {
                if (disposed || capturing || processing || (gemma && session == null) ||
                    !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                ) {
                    frames.rollback()
                    return@execute
                }
                processing = true
                analysisJob = scope.launch {
                    var accepted = false
                    try {
                        val input = listOfNotNull(first, bitmap)
                        val result = analyzeLocal(context, input, session, prior = live?.plate) ?: error("Download required")
                        ensureActive()
                        if (first == null) first = bitmap
                        currentFrame = bitmap
                        live = result
                        accepted = true
                    } catch (_: Exception) {
                        ensureActive()
                        // A real provider failure falls back to the manual shutter.
                        failed = true
                        frames.paused = true
                    } finally {
                        processing = false
                        // Release a pending slot on cancellation, even if already resumed.
                        if (accepted) frames.commit() else frames.rollback()
                    }
                }
            }
        }
        val builder = Preview.Builder()
        Camera2Interop.Extender(builder).setSessionCaptureCallback(frames)
        val preview = builder.build()
        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(ResolutionSelector.Builder().setResolutionStrategy(
                ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
            ).build()).build()
        analysis.setAnalyzer(executor, frames)
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    if (gemma) session = MealEngine(context.applicationContext)
                }
                Lifecycle.Event.ON_STOP -> {
                    analysisJob?.cancel()
                    session?.close()
                    session = null
                }
                Lifecycle.Event.ON_RESUME -> {
                    frames.paused = failed
                    frames.start()
                }
                Lifecycle.Event.ON_PAUSE -> frames.stop()
                else -> Unit
            }
        }
        val capture = ImageCapture.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setResolutionStrategy(
                ResolutionStrategy(Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
            ).build())
            .build()
        var provider: ProcessCameraProvider? = null
        val future = try {
            ProcessCameraProvider.getInstance(context)
        } catch (e: Exception) {
            fail(e)
            return@DisposableEffect onDispose { executor.shutdown() }
        }
        future.addListener({
            if (!disposed) {
                try {
                    val cameras = future.get()
                    provider = cameras
                    val lens = if (cameras.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                        CameraSelector.DEFAULT_BACK_CAMERA
                    } else CameraSelector.DEFAULT_FRONT_CAMERA
                    preview.setSurfaceProvider(view.surfaceProvider)
                    if (manual) {
                        cameras.bindToLifecycle(owner, lens, preview, capture)
                    } else try {
                        cameras.bindToLifecycle(owner, lens, preview, capture, analysis)
                        owner.lifecycle.addObserver(observer)
                    } catch (_: IllegalArgumentException) {
                        cameras.unbind(preview, capture, analysis)
                        cameras.bindToLifecycle(owner, lens, preview, capture)
                        failed = true
                    }
                    camera = capture
                } catch (e: Exception) {
                    fail(e)
                }
            }
        }, main)
        onDispose {
            disposed = true
            analysisJob?.cancel()
            session?.close()
            camera = null
            owner.lifecycle.removeObserver(observer)
            frames.stop()
            analysis.clearAnalyzer()
            provider?.unbind(preview, capture, analysis)
            executor.shutdown()
        }
    }

    MealPhotoViewfinder(view, camera != null && !capturing, onDismiss,
        live, processing, failed || manual, { live?.let { onReview(requireNotNull(currentFrame), it) } }
    ) {
        val current = camera ?: return@MealPhotoViewfinder
        if (capturing) return@MealPhotoViewfinder
        capturing = true
        val bytes = ByteArrayOutputStream()
        val output = ImageCapture.OutputFileOptions.Builder(bytes).build()
        try {
            view.display?.let { current.targetRotation = it.rotation }
            current.takePicture(output, main, object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                    if (camera === current) onCaptured(bytes.toByteArray())
                }

                override fun onError(exception: ImageCaptureException) {
                    if (camera === current) fail(exception)
                }
            })
        } catch (e: Exception) {
            fail(e)
        }
    }
}

@Composable
internal fun MealPhotoViewfinder(
    view: PreviewView, ready: Boolean, onDismiss: () -> Unit,
    result: MealResult? = null, processing: Boolean = false, failed: Boolean = false,
    onReview: () -> Unit = {}, onCapture: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
                    Box(Modifier.fillMaxWidth(0.82f).aspectRatio(1f)
                        .border(2.dp, MaterialTheme.colorScheme.surfaceBright.copy(alpha = 0.65f), RoundedCornerShape(32.dp)))
                    Column(Modifier.align(Alignment.BottomCenter).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (processing) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (result != null) {
                            MacroSummary(result.lines, onReview)
                        } else if (!failed) {
                            Surface(shape = MaterialTheme.shapes.extraLarge) {
                                Text(stringResource(R.string.meal_hold), Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                            }
                        }
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(12.dp)) {
                    TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
                    Button(enabled = ready, onClick = onCapture, shapes = ButtonDefaults.shapes()) {
                        Text(stringResource(R.string.meal_photo_camera))
                    }
                }
            }
        }
    }
}
