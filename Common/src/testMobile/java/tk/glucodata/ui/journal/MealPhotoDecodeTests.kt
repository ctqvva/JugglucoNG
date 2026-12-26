package tk.glucodata.ui.journal

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], application = Application::class)
class MealPhotoDecodeTests {
    private fun preview(width: Int, height: Int): Bitmap {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://photos/meal.jpg")
        val source = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        shadowOf(context.contentResolver).registerInputStream(uri, source.mealJpeg().inputStream())
        return runBlocking { readMealPhoto(context, uri) }
    }

    @Test fun smallJpegKeepsItsDimensions() {
        val bitmap = preview(640, 480)
        assertEquals(640, bitmap.width)
        assertEquals(480, bitmap.height)
    }

    @Test fun inMemoryCameraJpegRotatesOnceAndDropsMetadataBeforeSharing() {
        val file = File.createTempFile("capture", ".jpg", RuntimeEnvironment.getApplication().cacheDir)
        try {
            file.writeBytes(Bitmap.createBitmap(1280, 960, Bitmap.Config.ARGB_8888).mealJpeg())
            ExifInterface(file).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                setAttribute(ExifInterface.TAG_MAKE, "fixture")
                saveAttributes()
            }
            val bitmap = decodeMealPhoto(file.readBytes())
            assertEquals(480, bitmap.width)
            assertEquals(640, bitmap.height)
            val output = ExifInterface(bitmap.mealJpeg().inputStream())
            assertEquals(0, output.rotationDegrees)
            assertNull(output.getAttribute(ExifInterface.TAG_MAKE))
        } finally {
            file.delete()
        }
    }

    @Test fun portraitJpegIsSampledDownToPreviewSize() {
        val bitmap = preview(1536, 2048)
        assertEquals(768, bitmap.width)
        assertEquals(1024, bitmap.height)
    }
}
