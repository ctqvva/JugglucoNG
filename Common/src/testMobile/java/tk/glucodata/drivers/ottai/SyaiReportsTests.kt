package tk.glucodata.drivers.ottai

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SyaiReportsTests {
    @Test fun listAndDates() {
        val fields = SyaiReports.list("42", 2)
        assertEquals("42", fields.getString("userId"))
        assertEquals(2, fields.getInt("pageNumber"))
        assertEquals(10, fields.getInt("pageSize"))
        val page = SyaiReports.Page(JSONObject("""{"totalPage":2,"items":[{"deviceId":7,"bindTime":1700000000,
            "realUnbindTime":0,"unBindTime":1700100000000,"url":null}]}"""))
        assertEquals(1700000000000L, page.items.single().start)
        assertEquals(1700100000000L, page.items.single().end)
        assertEquals(2, page.total)
        assertTrue(runCatching { SyaiReports.Page(JSONObject("""{"totalPage":1,"items":[{}]}""")) }.isFailure)
    }

    @Test fun secureFileAndTokenFallback() {
        for (link in listOf("", "http://example.org", "https://user@example.org", "file:///tmp/x", "/x"))
            assertNull(SyaiReports.pdfUrl(link))
        val row = SyaiReports.Item(JSONObject("""{"deviceId":4,"url":"https://example.org/old"}"""))
        val pdf = "%PDF-test".toByteArray()
        val data = SyaiReports.download(row, { id ->
            assertEquals(4L, id)
            "https://example.org/new?t=a%2Bb"
        }) { if (it.path == "/old") "not PDF".toByteArray() else pdf }
        assertArrayEquals(pdf, data)
        assertArrayEquals(pdf, SyaiReports.download(row, { error("unused") }) { pdf })
        assertNull(SyaiReports.download(row, { "http://example.org/invalid" }) { null })
    }
}
