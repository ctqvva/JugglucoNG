package tk.glucodata.ui.journal

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Candidate
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Read one bounded snapshot. A provider may return different data on a second open.
internal suspend fun readMealPhoto(context: Context, uri: Uri): Bitmap = withContext(Dispatchers.IO) {
    require(uri.scheme == "content")
    val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16384)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(output.size() + count <= 16 * 1024 * 1024)
            output.write(buffer, 0, count)
        }
        output.toByteArray()
    }
    decodeMealPhoto(bytes)
}

internal fun decodeMealPhoto(bytes: ByteArray): Bitmap {
    require(bytes.size in 1..16 * 1024 * 1024)
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    require(options.outWidth in 1..32768 && options.outHeight in 1..32768)
    // BitmapFactory treats the default zero as 1, but does not update the field.
    val longEdge = maxOf(options.outWidth, options.outHeight)
    options.inSampleSize = 1
    while (longEdge > 1024 * options.inSampleSize) options.inSampleSize *= 2
    options.inJustDecodeBounds = false
    val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
    val exif = ExifInterface(bytes.inputStream())
    val transform = Matrix().apply {
        if (exif.isFlipped) postScale(-1f, 1f)
        postRotate(exif.rotationDegrees.toFloat())
    }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, transform, true)
}

// Encode only the pixels shown in the preview. Never pass the original URI or EXIF to a provider.
internal fun Bitmap.mealJpeg(): ByteArray = ByteArrayOutputStream().use {
    check(compress(Bitmap.CompressFormat.JPEG, 85, it))
    it.toByteArray()
}

// A null result asks the UI for explicit download permission. No cloud fallback.
internal suspend fun nanoEstimate(bitmap: Bitmap, prompt: String, download: Boolean): String? {
    val model = Generation.getClient()
    try {
        when (model.checkStatus()) {
            FeatureStatus.DOWNLOADABLE, FeatureStatus.DOWNLOADING -> {
                if (!download) return null
                model.download().collect {}
                check(model.checkStatus() == FeatureStatus.AVAILABLE)
            }
            FeatureStatus.AVAILABLE -> Unit
            else -> throw NanoUnavailable()
        }
        val request = generateContentRequest(ImagePart(bitmap), TextPart(prompt)) {}
        val answer = model.generateContent(request).candidates.single()
        check(answer.finishReason == null || answer.finishReason == Candidate.FinishReason.STOP)
        return answer.text
    } finally {
        model.close()
    }
}

internal class NanoUnavailable : Exception()
