package tk.glucodata.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
    fun `redaction removes quoted json tokens and authorization values`() {
        val log = """{"token":"nightscout-secret-1","expires":123} """ +
            "Authorization: Bearer bearer-secret-2 " +
            "Authorization: Basic basic-secret-3 " +
            "token=\"quoted-secret-4\""
        val redacted = redactSensitive(log)
        assertFalse(redacted.contains("nightscout-secret-1"))
        assertFalse(redacted.contains("bearer-secret-2"))
        assertFalse(redacted.contains("basic-secret-3"))
        assertFalse(redacted.contains("quoted-secret-4"))
        assertTrue(redacted.contains("\"expires\":123"))
    }

    @Test
    fun `redaction removes bare serials and libreview credentials`() {
        val log = "0M000123ABC no complete packet for 60s, reconnecting\n" +
            "SerialNumber 3MH00XYZ99 disconnect\n" +
            "postgetauth user@example.com hunter2\n" +
            "postgetauth: status=200 glucose 5.4"
        val redacted = redactSensitive(log)
        assertFalse(redacted.contains("0M000123ABC"))
        assertFalse(redacted.contains("3MH00XYZ99"))
        assertFalse(redacted.contains("user@example.com"))
        assertFalse(redacted.contains("hunter2"))
        assertTrue(redacted.contains("postgetauth: status=200"))
        assertTrue(redacted.contains("glucose 5.4"))
    }

    @Test
    fun `github path copies text and opens a blank issue`() {
        // The report must not travel in the URL: opening the form would
        // hand the draft to GitHub before the user confirms submission.
        assertEquals(
            "https://github.com/ctqvva/JugglucoNG/issues/new",
            GITHUB_NEW_ISSUE_URL,
        )
        val text = githubReportText(input, "# Juggluco 1.0\n")
        assertTrue(text.startsWith("# [critical] Sensor does not connect"))
        assertTrue(text.contains("## What happened"))
    }
}
