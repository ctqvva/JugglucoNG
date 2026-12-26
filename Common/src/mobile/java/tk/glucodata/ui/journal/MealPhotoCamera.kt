@file:OptIn(ExperimentalMaterial3Api::class)

package tk.glucodata.ui.journal

import android.util.Size
import android.graphics.Bitmap
import android.hardware.SensorManager
import android.hardware.camera2.CameraManager
import androidx.camera.core.Camera
import androidx.camera.core.TorchState
import androidx.lifecycle.Observer
import tk.glucodata.ui.symbols.Symbols
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.ImageAnalysis
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import tk.glucodata.ui.components.StableModalBottomSheet
import tk.glucodata.ui.components.AdaptiveButtonRow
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
    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    var torch by remember { mutableStateOf(false) }
    DisposableEffect(boundCamera, owner) {
        val lens = boundCamera
        val observer = Observer<Int> { torch = it == TorchState.ON }
        lens?.cameraInfo?.torchState?.observe(owner, observer)
        onDispose {
            lens?.cameraInfo?.torchState?.removeObserver(observer)
            if (lens?.cameraInfo?.hasFlashUnit() == true) lens.cameraControl.enableTorch(false)
        }
    }
    var capturing by remember { mutableStateOf(false) }
    fun fail(e: Exception) {
        Log.w("MealPhoto", "Camera failed: ${e.javaClass.simpleName}")
        camera = null
        onFailure()
    }

    val scope = rememberCoroutineScope()
    var live by remember { mutableStateOf<MealResult?>(null) }
    var first by remember { mutableStateOf<Bitmap?>(null) }
    var firstView by remember { mutableStateOf<MealView?>(null) }
    var currentFrame by remember { mutableStateOf<Bitmap?>(null) }
    var processing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var timedOut by remember { mutableStateOf(false) }
    DisposableEffect(view, owner, gemma, manual) {
        var disposed = false
        var session: MealEngine? = null
        var analysisJob: kotlinx.coroutines.Job? = null
        val executor = Executors.newSingleThreadExecutor()
        lateinit var frames: MealFrames
        frames = MealFrames(context.getSystemService(SensorManager::class.java),
            context.getSystemService(CameraManager::class.java)) { bitmap, angle ->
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
                        val result = analyzeLocal(context, input, session, prior = live?.plate,
                            views = listOfNotNull(firstView, angle)) ?: error("Download required")
                        ensureActive()
                        if (first == null) { first = bitmap; firstView = angle }
                        currentFrame = bitmap
                        live = result
                        accepted = true
                    } catch (e: Exception) {
                        ensureActive()
                        timedOut = e is MealGpuTimeout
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
                    boundCamera = if (manual) {
                        cameras.bindToLifecycle(owner, lens, preview, capture)
                    } else try {
                        cameras.bindToLifecycle(owner, lens, preview, capture, analysis).also {
                            owner.lifecycle.addObserver(observer)
                        }
                    } catch (_: IllegalArgumentException) {
                        cameras.unbind(preview, capture, analysis)
                        failed = true
                        cameras.bindToLifecycle(owner, lens, preview, capture)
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
        live, processing, failed || manual, { live?.let { onReview(requireNotNull(currentFrame), it) } },
        timedOut = timedOut, torch = torch, onTorch = boundCamera?.takeIf { it.cameraInfo.hasFlashUnit() }?.let { lens ->
            { enabled -> lens.cameraControl.enableTorch(enabled) }
        }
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
    onReview: () -> Unit = {}, timedOut: Boolean = false, torch: Boolean = false, onTorch: ((Boolean) -> Unit)? = null,
    onCapture: () -> Unit
) {
    StableModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        adaptiveHeight = true
    ) {
        Column(Modifier.fillMaxHeight(0.9f), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
                Box(Modifier.fillMaxWidth(0.82f).aspectRatio(1f)
                    .border(2.dp, MaterialTheme.colorScheme.surfaceBright.copy(alpha = 0.65f), RoundedCornerShape(32.dp)))
                if (onTorch != null) FilledIconToggleButton(
                    checked = torch, onCheckedChange = onTorch, enabled = ready,
                    modifier = Modifier.align(Alignment.TopEnd).padding(16.dp),
                    shapes = IconButtonDefaults.toggleableShapes()
                ) {
                    Icon(if (torch) Symbols.FlashOnFilled else Symbols.FlashOffFilled, stringResource(R.string.flash))
                }
                Column(Modifier.align(Alignment.BottomCenter).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (processing) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (result != null) {
                        MacroSummary(result.lines, onReview)
                    } else if (timedOut || (!failed && !processing)) {
                        Surface(shape = MaterialTheme.shapes.extraLarge) {
                            Text(stringResource(if (timedOut) R.string.meal_gpu_timeout else R.string.meal_hold),
                                Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                        }
                    }
                }
            }
            AdaptiveButtonRow(Modifier.fillMaxWidth().padding(16.dp)) {
                FilledTonalButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
                Button(enabled = ready, onClick = onCapture, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.meal_photo_camera))
                }
            }
        }
    }
}
