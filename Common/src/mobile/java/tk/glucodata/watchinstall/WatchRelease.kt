package tk.glucodata.watchinstall

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONException
import tk.glucodata.BuildConfig
import tk.glucodata.WearBuildInfo
import tk.glucodata.update.ApkVerifier
import tk.glucodata.update.AvailableUpdate
import tk.glucodata.update.UpdateError
import tk.glucodata.update.UpdateArtifact
import tk.glucodata.update.UpdateDownloader
import tk.glucodata.update.UpdateSourceClient
import tk.glucodata.update.UpdateSourceClient.TextResponse
import java.io.File
import java.net.HttpURLConnection

internal class ReleaseFailure(val reason: UpdateError) : Exception()

internal object WatchRelease {
    private val digest = Regex("sha256:[0-9a-f]{64}")
    private val nightly = Regex("(?:Glucy|JugglucoNG)-nightly-[0-9]{4}-[0-9]{2}-[0-9]{2}-[0-9a-f]{7,40}-phone")

    // Nightlies can share both the version name and code. Pair assets within a
    // single release, anchored to the bytes of the running phone installation.
    fun match(
        list: JSONArray, phoneHash: String, version: String, packageId: String,
        repository: String = BuildConfig.UPDATE_REPO,
    ): AvailableUpdate? {
        val officialRepositories = setOf("ctqvva/Glucy", "ctqvva/JugglucoNG")
        val allowedRepositories = if (repository in officialRepositories) officialRepositories else setOf(repository)
        val suffix = when (packageId) {
            "tk.glucodata.ng" -> ".apk"
            "tk.glucodata.ng.dub" -> "-dub.apk"
            else -> return null
        }
        for (i in 0 until list.length()) {
            val release = list.getJSONObject(i)
            if (release.optBoolean("draft")) continue
            val assets = release.getJSONArray("assets")
            val files = List(assets.length()) { assets.getJSONObject(it) }
            val phone = files.singleOrNull { it.optString("digest") == "sha256:$phoneHash" } ?: continue
            val name = phone.getString("name")
            if (!name.endsWith(suffix)) continue
            val stem = name.removeSuffix(suffix)
            if (stem != "Glucy-$version" && stem != "JugglucoNG-$version" && !nightly.matches(stem)) continue
            val wear = stem.removeSuffix("-phone") + "-wear" + suffix
            val file = files.singleOrNull { it.optString("name") == wear } ?: continue
            val sha = file.optString("digest").takeIf(digest::matches) ?: continue
            val tag = release.getString("tag_name")
            val url = file.getString("browser_download_url")
            // Official aliases apply only to the official builds; forks keep their own origin.
            if (allowedRepositories.none { url == "https://github.com/$it/releases/download/$tag/$wear" }) continue
            val bytes = file.getLong("size")
            if (bytes <= 0L) continue
            return AvailableUpdate(version, BuildConfig.VERSION_CODE + 1_000_000, tag, "", 0L,
                release.optBoolean("prerelease"), UpdateArtifact(wear, url, bytes, sha.removePrefix("sha256:")))
        }
        return null
    }

    suspend fun prepare(context: Context, dir: File, progress: (Long, Long) -> Unit): File? {
        val file = if (BuildConfig.BUNDLED_WATCH) {
            // The outer signed APK authenticates the asset. Still check the
            // inner package, version and signers before enabling pairing.
            val companion = File(dir, "wear-companion.apk")
            context.assets.open(companion.name).use { input ->
                companion.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val size = input.read(buffer)
                        if (size < 0) break
                        output.write(buffer, 0, size)
                    }
                }
            }
            companion
        } else {
            download(context, dir, progress) ?: return null
        }
        val wearVersion = BuildConfig.VERSION_NAME.replace("-phone", "-wear")
        ApkVerifier.verifyWatch(context, file, BuildConfig.VERSION_CODE + 1_000_000, wearVersion)?.let {
            throw ReleaseFailure(it)
        }
        return file
    }

    /** Check the intended Wear APK without staging or installing it. */
    suspend fun expectedBuild(context: Context): WearBuildInfo? {
        if (BuildConfig.BUNDLED_WATCH) {
            val hash = context.assets.open("wear-companion.apk").use { WearBuildInfo.sha256(it) }
            return WearBuildInfo(BuildConfig.VERSION_CODE + 1_000_000, hash)
        }
        val release = findInstalledPhoneRelease(context) ?: return null
        return WearBuildInfo(release.versionCode ?: return null, release.artifact.sha256 ?: return null)
    }

    private suspend fun findInstalledPhoneRelease(context: Context): AvailableUpdate? {
        val installed = File(context.applicationInfo.sourceDir).inputStream().use { WearBuildInfo.sha256(it) }
        return findRelease(installed, context.packageName)
    }

    private suspend fun download(context: Context, dir: File, progress: (Long, Long) -> Unit): File? {
        val update = findInstalledPhoneRelease(context) ?: return null
        val result = UpdateDownloader.downloadTo(context, update, dir, progress)
        if (result is UpdateDownloader.Outcome.Failed) throw ReleaseFailure(result.error)
        return (result as UpdateDownloader.Outcome.Ok).file
    }

    internal suspend fun findRelease(
        installed: String,
        packageId: String,
        fetch: (String) -> TextResponse = UpdateSourceClient::releaseListing,
    ): AvailableUpdate? {
        val api = "https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases"
        // Also check the latest stable release when nightlies fill the first page.
        for (url in listOf("$api?per_page=50", "$api/latest")) {
            currentCoroutineContext().ensureActive()
            val latest = url.endsWith("/latest")
            val body = when (val response = fetch(url)) {
                is TextResponse.Ok -> response.body
                is TextResponse.Error -> {
                    // A repository with only prereleases has no latest stable release.
                    if (latest && response.httpCode == HttpURLConnection.HTTP_NOT_FOUND) return null
                    throw ReleaseFailure(response.error)
                }
            }
            try {
                val list = JSONArray(if (latest) "[$body]" else body)
                match(list, installed, BuildConfig.BASE_VERSION_NAME, packageId)?.let { return it }
            } catch (_: JSONException) {
                throw ReleaseFailure(UpdateError.PARSE)
            }
        }
        return null
    }
}
