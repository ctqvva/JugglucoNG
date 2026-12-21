package tk.glucodata.ui

import java.net.URLEncoder

/**
 * A user-written problem report, assembled on the phone and handed to the
 * user's own mail/share app or to a prefilled GitHub issue. Nothing is sent
 * automatically: the app has no report server, and diagnostics can contain
 * health data, so the user always reviews and confirms the send.
 */
internal data class BugReportInput(
    val title: String = "",
    val whatHappened: String = "",
    val expected: String = "",
    val steps: String = "",
    val sensor: String = "",
    val critical: Boolean = false,
) {
    val isValid: Boolean
        get() = title.isNotBlank() && whatHappened.isNotBlank()
}

private val MAC_ADDRESS = Regex("""\b(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}\b""")
private val SENSOR_ID = Regex("""(?i)\b(sensor(?:Id|_id)?\s*[=:]\s*)\S+""")
private val SECRET_VALUE = Regex(
    """(?i)\b(password|passwd|token|secret|api[_-]?key|authorization)\b(\s*[=:]\s*|\s+)\S+"""
)
private val BEARER = Regex("""(?i)\bBearer\s+\S+""")

/**
 * Best-effort removal of identifiers and credentials from shared diagnostics.
 * This is a safety net, not a guarantee: glucose values and timestamps stay,
 * because a report without them is usually useless, and the user is told to
 * review the bundle before sending.
 */
internal fun redactSensitive(text: String): String = text
    .replace(MAC_ADDRESS, "[mac]")
    .replace(SENSOR_ID) { "${it.groupValues[1]}[sensor]" }
    .replace(SECRET_VALUE) { "${it.groupValues[1]}${it.groupValues[2]}[redacted]" }
    .replace(BEARER, "Bearer [redacted]")

internal fun buildBugReportText(
    input: BugReportInput,
    header: String,
    logSections: List<Pair<String, String>>,
): String = buildString {
    append("# ").append(input.title.trim()).append("\n\n")
    if (input.critical) append("Severity: critical — the app/sensor is not usable\n\n")
    append(header)
    if (!header.endsWith("\n")) append('\n')
    append("\n## What happened\n").append(input.whatHappened.trim()).append('\n')
    if (input.expected.isNotBlank()) {
        append("\n## Expected\n").append(input.expected.trim()).append('\n')
    }
    if (input.steps.isNotBlank()) {
        append("\n## Steps to reproduce\n").append(input.steps.trim()).append('\n')
    }
    if (input.sensor.isNotBlank()) {
        append("\n## Sensor\n").append(input.sensor.trim()).append('\n')
    }
    for ((name, content) in logSections) {
        if (content.isBlank()) continue
        append("\n## ").append(name).append("\n```\n")
        append(redactSensitive(content).trimEnd()).append("\n```\n")
    }
}

private const val GITHUB_BODY_LIMIT = 6000

/** Prefilled new-issue URL. Attachments cannot ride along in a URL, so the
 * body says the log bundle is available from the share action instead. */
internal fun githubIssueUrl(input: BugReportInput, header: String): String {
    var body = buildBugReportText(input, header, emptyList()) +
        "\n_Diagnostic logs were recorded in the app and can be attached " +
        "from Settings → Advanced → Debug logs → Report a problem → Share._\n"
    if (body.length > GITHUB_BODY_LIMIT) {
        body = body.take(GITHUB_BODY_LIMIT) + "\n…[truncated]\n"
    }
    val title = (if (input.critical) "[critical] " else "") + input.title.trim()
    fun enc(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    return "https://github.com/ctqvva/JugglucoNG/issues/new" +
        "?title=${enc(title)}&body=${enc(body)}"
}
