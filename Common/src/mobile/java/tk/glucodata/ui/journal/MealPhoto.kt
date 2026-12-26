package tk.glucodata.ui.journal

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.content
import com.google.mlkit.genai.prompt.Candidate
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

@OptIn(com.google.mlkit.genai.common.ExperimentalGenAiApi::class)
internal suspend fun nanoMeal(frames: List<Bitmap>, prompt: String, download: Boolean): MealPlate? {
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
        require(frames.size <= 2)
        // Use the ordinary prompt API for Nano versions without typed generation.
        val request = when (frames.size) {
            0 -> generateContentRequest(TextPart(prompt)) {}
            1 -> generateContentRequest(ImagePart(frames.single()), TextPart(prompt)) {}
            else -> generateContentRequest(content {
                frames.forEach { image(it) }
                text(prompt)
            }) {}
        }
        val candidate = model.generateContent(request).candidates.single()
        check(candidate.finishReason == null || candidate.finishReason == Candidate.FinishReason.STOP)
        return readPlate(candidate.text)
    } finally {
        model.close()
    }
}

internal class NanoUnavailable : Exception()
