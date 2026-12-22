package tk.glucodata.wearupload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
