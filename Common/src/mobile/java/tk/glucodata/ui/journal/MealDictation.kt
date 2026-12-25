@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package tk.glucodata.ui.journal

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import tk.glucodata.R

@Composable
internal fun MealDictation(onText: (String) -> Unit) {
    val context = LocalContext.current
    if (Build.VERSION.SDK_INT < 31 || !remember { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }) return
    var recognizer by remember { mutableStateOf<SpeechRecognizer?>(null) }
    var error by remember { mutableStateOf(false) }
    val current by rememberUpdatedState(onText)
    fun release() {
        val active = recognizer
        recognizer = null
        active?.destroy()
    }
    LifecycleResumeEffect(Unit) { onPauseOrDispose { release() } }
    fun listen() {
        if (recognizer != null) return
        error = false
        try {
            val speech = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            recognizer = speech
            speech.setRecognitionListener(object : RecognitionListener {
                fun update(bundle: Bundle?) {
                    if (recognizer !== speech) return
                    bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let(current)
                }
                override fun onResults(results: Bundle?) { update(results); if (recognizer === speech) release() }
                override fun onPartialResults(partialResults: Bundle?) = update(partialResults)
                override fun onError(code: Int) { if (recognizer === speech) { error = true; release() } }
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            speech.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM))
        } catch (_: RuntimeException) { release(); error = true }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) listen() else error = true
    }
    TextButton(onClick = {
        if (recognizer != null) release()
        else if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) listen()
        else permission.launch(Manifest.permission.RECORD_AUDIO)
    }, shapes = ButtonDefaults.shapes()) {
        Text(stringResource(if (recognizer == null) R.string.meal_speak else R.string.cancel))
    }
    if (error) Text(stringResource(R.string.meal_hint_failed))
}
