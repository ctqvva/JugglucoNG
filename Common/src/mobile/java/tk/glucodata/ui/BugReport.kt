package tk.glucodata.ui

/**
 * A user-written problem report, assembled on the phone and handed to the
 * user's own mail/share app, or copied for a GitHub issue the user opens
 * and submits themselves. Nothing is sent automatically: the app has no
 * report server, and diagnostics can contain health data, so the user
 * always reviews and confirms the send.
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

// "Authorization: Basic <base64>" / "Authorization: <token>": the whole value
// after the label is a credential, however many words it has.
private val AUTHORIZATION_VALUE = Regex("""(?i)\b(authorization\s*[=:]\s*)\S+(?:\s+\S+)?""")
private val BEARER = Regex("""(?i)\bBearer\s+\S+""")

// JSON-style quoted pairs, as logged for example by the Nightscout token
// exchange: {"token":"..."} — the closing quote after the key must not
// defeat the match, and the value may itself be quoted.
private val QUOTED_SECRET = Regex(
    """(?i)(["'](?:password|passwd|token|secret|api[_-]?key|authorization)["']\s*:\s*")([^"]*)(")"""
)
private val SECRET_VALUE = Regex(
    """(?i)\b(password|passwd|token|secret|api[_-]?key|authorization)\b(\s*[=:]\s*|\s+)["']?\S+"""
)

// LibreView login is logged as two bare words after the marker:
// "postgetauth <login> <password>".
private val POSTGETAUTH = Regex("""(?i)\b(postgetauth)\s+\S+\s+\S+""")

private val SENSOR_ID = Regex(
    """(?i)\b(sensor(?:Id|_id)?\s*[=:]\s*|serial(?:number|_number|_id)?\s*[=:]?\s*|serial\s+number\s*[=:]?\s*)\S+"""
)

// Bare sensor serials start many log lines with no label at all
// ("<serial> no complete packet ..."). A long token mixing letters and
// digits is treated as an identifier; plain words, glucose values and
// timestamps do not match.
private val BARE_SERIAL = Regex(
    """\b(?=[A-Za-z0-9]*\d)(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]{9,}\b"""
)

/**
 * Best-effort removal of identifiers and credentials from shared diagnostics.
 * This is a safety net, not a guarantee: glucose values and timestamps stay,
 * because a report without them is usually useless, and the user is told to
 * review the bundle before sending.
 *
 * Order matters: complete authorization values and Bearer tokens go first,
 * otherwise a generic secret match eats the word "Bearer" and leaves the
 * credential behind.
 */
internal fun redactSensitive(text: String): String = text
    .replace(MAC_ADDRESS, "[mac]")
    .replace(AUTHORIZATION_VALUE) { "${it.groupValues[1]}[redacted]" }
    .replace(BEARER, "Bearer [redacted]")
    .replace(QUOTED_SECRET) { "${it.groupValues[1]}[redacted]${it.groupValues[3]}" }
    .replace(SECRET_VALUE) { "${it.groupValues[1]}${it.groupValues[2]}[redacted]" }
    .replace(POSTGETAUTH) { "${it.groupValues[1]} [redacted] [redacted]" }
    .replace(SENSOR_ID) { "${it.groupValues[1]}[sensor]" }
    .replace(BARE_SERIAL, "[sensor]")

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

/**
 * Blank new-issue page. The report text itself is never put in the URL:
 * opening a prefilled form would hand the draft to GitHub before the user
 * confirms anything. Instead the text is copied to the clipboard by an
 * explicit tap and the user pastes it into the issue they submit.
 */
internal const val GITHUB_NEW_ISSUE_URL = "https://github.com/ctqvva/JugglucoNG/issues/new"

/** Report text for the clipboard, for pasting into a GitHub issue. */
internal fun githubReportText(input: BugReportInput, header: String): String {
    val title = (if (input.critical) "[critical] " else "") + input.title.trim()
    return buildBugReportText(input.copy(title = title), header, emptyList()) +
        "\n_Diagnostic logs were recorded in the app and can be attached " +
        "from Settings → Advanced → Debug logs → Report a problem → Share._\n"
}
