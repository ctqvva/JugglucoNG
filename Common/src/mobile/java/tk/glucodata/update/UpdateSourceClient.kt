package tk.glucodata.update

import android.os.Build
import tk.glucodata.BuildConfig
import tk.glucodata.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Fetches release metadata from whatever source the user has configured — this project's GitHub
 * releases by default, or a fork, mirror or self-hosted manifest.
 *
 * There is no host allowlist, on purpose. The source is the user's explicit choice, and the
 * check that actually protects them is elsewhere: an APK must carry this install's signing
 * certificate to replace it (see [ApkVerifier]), which no third party can forge. What is still
 * enforced here is worth keeping though:
 *  - HTTPS only, including after redirects;
 *  - for a GitHub source, download URLs come from the API's asset listing rather than from a
 *    field inside `update-manifest.json`, so a tampered manifest cannot redirect the download;
 *  - response bodies are size-capped, so a hostile or broken endpoint cannot exhaust memory.
 */
object UpdateSourceClient {

    private const val LOG_TAG = "AppUpdate"

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 20_000

    private const val MAX_RELEASES = 15
    private const val MAX_METADATA_BYTES = 512 * 1024

    /**
     * The mirror's file listing is a full HTML page with a row per folder, nightlies included,
     * so it grows every day. The usual cap would stop the backup working after a few months.
     */
    private const val MAX_LISTING_BYTES = 4 * 1024 * 1024

    /** Release folders tried on the mirror, newest first (see [SourceForgeReleases.newestRegularReleases]). */
    private const val MIRROR_RELEASE_CANDIDATES = 3

    /**
     * Failures that say "we did not get GitHub's answer", as opposed to "GitHub answered and has
     * nothing". PARSE belongs here: on the GitHub path it only means the 200 body was not a
     * releases array, which is what a filtering proxy's block page looks like. NO_ARTIFACT does
     * not, since the mirror carries the same builds.
     */
    private val BACKUP_ERRORS = setOf(UpdateError.NETWORK, UpdateError.RATE_LIMITED, UpdateError.PARSE)

    val userAgent: String = "JugglucoNG/${BuildConfig.BASE_VERSION_NAME} (Android)"

    /**
     * Looks for something newer than the running build at [source] (any https URL).
     *
     * Pre-releases are skipped. The project publishes everything as a full release, so a channel
     * setting would have been a picker with one real option; if that changes, filter here.
     *
     * When [source] is this project's own GitHub repo and GitHub cannot be reached, the
     * SourceForge mirror is asked instead (see [checkBackup]). A source the user typed in is
     * never second-guessed: if it is down, that is what they are told.
     */
    fun check(source: String): UpdateCheckResult {
        return when (val resolved = UpdateSource.resolve(source)) {
            null -> UpdateCheckResult.Failed(UpdateError.PARSE)
            is UpdateSource.Resolved.GithubReleases -> {
                val result = checkGithub(resolved.apiUrl)
                if (result is UpdateCheckResult.Failed &&
                    shouldTryBackup(source, AppUpdateSettings.defaultUpdateSource, result.error)
                ) {
                    afterBackup(result, checkBackup())
                } else {
                    result
                }
            }
            is UpdateSource.Resolved.Document -> checkDocument(resolved.url)
        }
    }

    /**
     * Only for the default GitHub source, and only when GitHub's answer could not be obtained or read.
     *
     * Compared as typed, not as resolved: `https://api.github.com/repos/<default>/releases`
     * resolves to the same endpoint as the default, but a user who entered that URL chose it.
     */
    internal fun shouldTryBackup(source: String, defaultSource: String, error: UpdateError): Boolean =
        UpdateSource.sanitize(source) == UpdateSource.sanitize(defaultSource) && error in BACKUP_ERRORS

    /**
     * The mirror only replaces GitHub's failure when it produced a verdict. Any failure of its
     * own (unreadable, or readable but without a build for this variant, which can just be
     * sync lag) leaves GitHub's error in place: "rate limited" says what to do, a second,
     * vaguer error does not.
     */
    internal fun afterBackup(primary: UpdateCheckResult.Failed, backup: UpdateCheckResult?): UpdateCheckResult =
        if (backup == null || backup is UpdateCheckResult.Failed) primary else backup

    /**
     * Same question as [checkGithub], asked of the SourceForge mirror: newest regular release
     * folder, then the usual manifest and variant matching. Null when there is no mirror
     * configured or it could not be read, so the caller can keep the original error.
     */
    private fun checkBackup(): UpdateCheckResult? {
        val project = SourceForgeReleases.project(BuildConfig.UPDATE_BACKUP_SOURCE) ?: return null
        Log.i(LOG_TAG, "GitHub unreachable, checking the SourceForge mirror")

        val listing = (getText(project.filesUrl, accept = "text/html", maxBytes = MAX_LISTING_BYTES)
                as? TextResponse.Ok)?.body ?: return null
        val folders = SourceForgeReleases.newestRegularReleases(
            SourceForgeReleases.parseFolders(listing),
            MIRROR_RELEASE_CANDIDATES
        )
        if (folders.isEmpty()) return null

        // Lazy: the second and third folder are only fetched if the newer ones have no build
        // for this variant.
        val fetched = HashMap<String, GithubReleaseParser.Release>()
        val releases = folders.asSequence().mapNotNull { folder ->
            val feed = (getText(project.folderFeedUrl(folder), accept = "application/rss+xml")
                    as? TextResponse.Ok)?.body ?: return@mapNotNull null
            SourceForgeReleases.parseFolderRelease(folder, feed)?.also { fetched[folder] = it }
        }.iterator()
        // No readable folder at all is a failed backup, not "nothing newer".
        if (!releases.hasNext()) return null

        val result = resolveRelease(releases.asSequence())
        if (result is UpdateCheckResult.Available && result.update.notes.isBlank()) {
            // The notes live in README.md; only worth a request once there is something to show.
            val readme = fetched[result.update.tagName]?.asset("README.md")
                ?.takeIf { isDownloadableUrl(it.downloadUrl) }
            val notes = readme?.let { (getText(it.downloadUrl, accept = "text/plain") as? TextResponse.Ok)?.body }
            if (!notes.isNullOrBlank()) {
                return UpdateCheckResult.Available(result.update.copy(notes = notes))
            }
        }
        return result
    }

    /** A source that is not a releases API: one document, shape decides how it is read. */
    private fun checkDocument(url: String): UpdateCheckResult {
        val body = when (val response = getText(url, accept = "application/json")) {
            is TextResponse.Ok -> response.body
            is TextResponse.Error -> return UpdateCheckResult.Failed(response.error)
        }
        val trimmed = body.trimStart()
        // A releases array can be served from anywhere — a mirror, a proxy, a cached copy.
        if (trimmed.startsWith("[")) return releasesResult(body, assetUrlsFromApi = true)

        val manifest = GithubReleaseParser.parseManifest(body)
            ?: return UpdateCheckResult.Failed(UpdateError.PARSE)
        val update = GithubReleaseParser.fromManifest(
            manifest = manifest,
            manifestUrl = url,
            applicationId = BuildConfig.APPLICATION_ID,
            deviceSdk = Build.VERSION.SDK_INT
        ) ?: return UpdateCheckResult.Failed(UpdateError.NO_ARTIFACT)
        return verdictFor(update)
    }

    private fun checkGithub(apiUrl: String): UpdateCheckResult {
        val separator = if (apiUrl.contains('?')) "&" else "?"
        val body = when (val response = getText(
            url = "$apiUrl${separator}per_page=$MAX_RELEASES",
            accept = "application/vnd.github+json"
        )) {
            is TextResponse.Ok -> response.body
            is TextResponse.Error -> return UpdateCheckResult.Failed(response.error)
        }
        return releasesResult(body, assetUrlsFromApi = true)
    }

    private fun releasesResult(body: String, assetUrlsFromApi: Boolean): UpdateCheckResult {
        val releases = runCatching { GithubReleaseParser.parseReleases(body) }.getOrNull()
            ?: return UpdateCheckResult.Failed(UpdateError.PARSE)
        return resolveRelease(releases.asSequence())
    }

    /** Picks the update out of [releases] (newest first), skipping pre-releases. */
    private fun resolveRelease(releases: Sequence<GithubReleaseParser.Release>): UpdateCheckResult {
        val candidates = releases.filterNot { it.prerelease }.iterator()
        if (!candidates.hasNext()) return UpdateCheckResult.UpToDate

        // Only the newest release matters. Walking further back would mean offering an older
        // build than the newest published one, which is never what the user wants.
        for (release in candidates) {
            val manifest = release.asset(GithubReleaseParser.MANIFEST_ASSET)
                ?.let { fetchManifest(it.downloadUrl) }
            val update = GithubReleaseParser.toAvailableUpdate(
                release = release,
                manifest = manifest,
                applicationId = BuildConfig.APPLICATION_ID,
                deviceSdk = Build.VERSION.SDK_INT
            ) ?: continue

            if (!isDownloadableUrl(update.artifact.downloadUrl)) {
                Log.w(LOG_TAG, "rejecting release asset with a non-https URL")
                return UpdateCheckResult.Failed(UpdateError.NO_ARTIFACT)
            }
            return verdictFor(update)
        }
        return UpdateCheckResult.Failed(UpdateError.NO_ARTIFACT)
    }

    private fun verdictFor(update: AvailableUpdate): UpdateCheckResult =
        if (GithubReleaseParser.isNewerThanInstalled(
                update = update,
                installedVersionCode = BuildConfig.VERSION_CODE,
                installedVersionName = BuildConfig.BASE_VERSION_NAME
            )
        ) {
            UpdateCheckResult.Available(update)
        } else {
            UpdateCheckResult.UpToDate
        }

    private fun fetchManifest(url: String): GithubReleaseParser.UpdateManifest? {
        if (!isDownloadableUrl(url)) return null
        val response = getText(url, accept = "application/json")
        if (response !is TextResponse.Ok) return null
        return GithubReleaseParser.parseManifest(response.body)
    }

    /** The only transport rule left: it has to be HTTPS. */
    fun isDownloadableUrl(url: String): Boolean =
        runCatching { URL(url).protocol.equals("https", ignoreCase = true) }.getOrDefault(false)

    internal fun releaseListing(url: String): TextResponse =
        getText(url, "application/vnd.github+json", MAX_LISTING_BYTES)

    internal sealed interface TextResponse {
        data class Ok(val body: String) : TextResponse
        data class Error(val error: UpdateError, val httpCode: Int? = null) : TextResponse
    }

    private fun getText(url: String, accept: String, maxBytes: Int = MAX_METADATA_BYTES): TextResponse {
        var connection: HttpURLConnection? = null
        return try {
            connection = openConnection(url)
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", accept)
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            val code = connection.responseCode
            when {
                code == HttpURLConnection.HTTP_OK -> {
                    TextResponse.Ok(connection.inputStream.readCapped(maxBytes))
                }
                // GitHub answers an exhausted anonymous quota with 403/429 and a zeroed
                // X-RateLimit-Remaining. Worth telling apart from a real outage: the user just
                // has to wait, and a retry loop would make it worse.
                (code == 403 || code == 429) && connection.getHeaderField("X-RateLimit-Remaining") == "0" -> {
                    TextResponse.Error(UpdateError.RATE_LIMITED)
                }
                else -> {
                    Log.w(LOG_TAG, "update metadata request failed, HTTP $code")
                    TextResponse.Error(UpdateError.NETWORK, code)
                }
            }
        } catch (_: Exception) {
            TextResponse.Error(UpdateError.NETWORK)
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    /** Opens an HTTPS connection with our headers and timeouts. Plain HTTP is refused. */
    internal fun openConnection(url: String): HttpURLConnection {
        val parsed = URL(url)
        require(parsed.protocol == "https") { "refusing non-https update URL" }
        val connection = parsed.openConnection() as HttpURLConnection
        require(connection is HttpsURLConnection) { "refusing non-TLS update connection" }
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", userAgent)
        return connection
    }

    private fun InputStream.readCapped(maxBytes: Int): String = use { input ->
        val buffer = ByteArray(16 * 1024)
        val bytes = ByteArrayOutputStream()
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            if (bytes.size() + read > maxBytes) throw IOException("update metadata too large")
            bytes.write(buffer, 0, read)
        }
        bytes.toString(Charsets.UTF_8.name())
    }
}
