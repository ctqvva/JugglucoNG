package tk.glucodata.wearupload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WearDebugUploadInjectionTest {
    @Test
    fun savesAddressWithEmptyToken() {
        assertEquals("https://a" to "", WearDebugUploadInjection.parseSave(" https://a ", null))
    }

    @Test
    fun keepsWhitespaceTrimmedOnBothParts() {
        assertEquals("https://a" to "s3cret", WearDebugUploadInjection.parseSave(" https://a\n", " s3cret "))
    }

    @Test
    fun rejectsMissingOrBlankAddress() {
        assertNull(WearDebugUploadInjection.parseSave(null, "s3cret"))
        assertNull(WearDebugUploadInjection.parseSave("   ", "s3cret"))
    }

    @Test
    fun classifiesPayloadAndUploaderRejectionsAsDeterministic() {
        val rejections = listOf(
            WearNightscoutUploader.PendingOnPreviousServer(),
            WearNightscoutUploader.NativeUploaderEnabled(),
            WearUploadConfig.InvalidAddress(),
            WearUploadConfig.InvalidToken(),
        )
        rejections.forEach { rejection ->
            assertTrue(
                "expected deterministic: ${rejection::class.simpleName}",
                WearDebugUploadInjection.isDeterministicRejection(rejection),
            )
        }
    }

    @Test
    fun classifiesUnexpectedFailuresAsRetriable() {
        val retriable = listOf(
            java.io.IOException("keystore unavailable"),
            RuntimeException("sqlite locked"),
            IllegalStateException("anything else"),
        )
        retriable.forEach { failure ->
            assertFalse(
                "expected retriable: ${failure::class.simpleName}",
                WearDebugUploadInjection.isDeterministicRejection(failure),
            )
        }
    }
}
