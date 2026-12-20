@file:OptIn(ExperimentalMaterial3Api::class)

package tk.glucodata.ui.journal

import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
@Composable
internal fun MealPhotoCamera(onDismiss: () -> Unit, onFailure: () -> Unit, onCaptured: (ByteArray) -> Unit) {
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

    DisposableEffect(view, owner) {
        val preview = Preview.Builder().build()
        val capture = ImageCapture.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setResolutionStrategy(
                ResolutionStrategy(Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
            ).build())
            .build()
        var provider: ProcessCameraProvider? = null
        var disposed = false
        val future = try {
            ProcessCameraProvider.getInstance(context)
        } catch (e: Exception) {
            fail(e)
            return@DisposableEffect onDispose { }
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
                    cameras.bindToLifecycle(owner, lens, preview, capture)
                    camera = capture
                } catch (e: Exception) {
                    fail(e)
                }
            }
        }, main)
        onDispose {
            disposed = true
            camera = null
            provider?.unbind(preview, capture)
        }
    }

    MealPhotoViewfinder(view, camera != null && !capturing, onDismiss) {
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
internal fun MealPhotoViewfinder(view: PreviewView, ready: Boolean, onDismiss: () -> Unit, onCapture: () -> Unit) {
    AlertDialog(
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp),
        onDismissRequest = onDismiss,
        text = {
            AndroidView(factory = { view }, modifier = Modifier.fillMaxWidth().height(440.dp))
        },
        confirmButton = {
            FilledTonalButton(
                enabled = ready,
                shapes = ButtonDefaults.shapes(),
                onClick = onCapture
            ) { Text(stringResource(R.string.meal_photo_camera)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
        }
    )
}
