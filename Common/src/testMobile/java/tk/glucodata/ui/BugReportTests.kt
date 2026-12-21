package tk.glucodata.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder

class BugReportTests {

    private val input = BugReportInput(
        title = "Sensor does not connect",
        whatHappened = "Values stopped after the update.",
        expected = "Values keep coming.",
        steps = "1. Open the app\n2. Wait",
        sensor = "Instara G1, day 3",
        critical = true,
    )

    @Test
    fun `title and description are required`() {
        assertTrue(input.isValid)
        assertFalse(input.copy(title = " ").isValid)
        assertFalse(input.copy(whatHappened = "").isValid)
    }

    @Test
    fun `report text carries fields header and logs`() {
        val text = buildBugReportText(
            input,
            "# Juggluco 1.0\n",
            listOf("Trace.log" to "line one\nline two\n", "Logcat" to "  "),
        )
        assertTrue(text.contains("# Sensor does not connect"))
        assertTrue(text.contains("Severity: critical"))
        assertTrue(text.contains("## What happened\nValues stopped"))
        assertTrue(text.contains("## Expected\nValues keep coming."))
        assertTrue(text.contains("## Sensor\nInstara G1, day 3"))
        assertTrue(text.contains("## Trace.log\n```\nline one\nline two\n```"))
        assertFalse(text.contains("## Logcat"))
    }

    @Test
    fun `optional empty sections are omitted`() {
        val text = buildBugReportText(
            BugReportInput(title = "T", whatHappened = "W"),
            "",
            emptyList(),
        )
        assertFalse(text.contains("## Expected"))
        assertFalse(text.contains("Severity"))
    }

    @Test
    fun `redaction removes mac sensor id and secrets but keeps values`() {
        val log = "connect AA:BB:CC:DD:EE:FF sensor=81000D333404A glucose 5.4 " +
            "token=abc123 password: hunter2 Authorization Bearer xyz"
        val redacted = redactSensitive(log)
        assertFalse(redacted.contains("AA:BB"))
        assertFalse(redacted.contains("81000D333404A"))
        assertFalse(redacted.contains("abc123"))
        assertFalse(redacted.contains("hunter2"))
        assertFalse(redacted.contains("xyz"))
        assertTrue(redacted.contains("glucose 5.4"))
    }

    @Test
    fun `github url is prefilled encoded and bounded`() {
        val url = githubIssueUrl(
            input.copy(whatHappened = "x".repeat(20_000)),
            "# Juggluco 1.0\n",
        )
        assertTrue(url.startsWith("https://github.com/ctqvva/JugglucoNG/issues/new?title="))
        val query = url.substringAfter('?').split('&').associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        assertEquals("[critical] Sensor does not connect", query["title"])
        assertTrue(query.getValue("body").contains("## What happened"))
        assertTrue(query.getValue("body").length < 7_000)
    }
}
