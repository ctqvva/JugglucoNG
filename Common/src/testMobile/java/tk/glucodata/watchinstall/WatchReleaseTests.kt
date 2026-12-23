package tk.glucodata.watchinstall

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import tk.glucodata.update.UpdateError
import tk.glucodata.update.UpdateSourceClient.TextResponse

class WatchReleaseTests {
    private val hash = "a".repeat(64)
    private val wearHash = "b".repeat(64)
    private val pkg = "tk.glucodata.ng"
    private val nightly = "JugglucoNG-nightly-2026-12-21-012345abcdef"

    private fun release(phone: String, watch: String, sha: String = wearHash) = """
        {"tag_name":"tag","assets":[
          {"name":"$phone.apk","digest":"sha256:$hash"},
          {"name":"$watch.apk","size":12345,"digest":"sha256:$sha",
          "browser_download_url":"https://github.com/ctqvva/JugglucoNG/releases/download/tag/$watch.apk"}
        ]}
    """.trimIndent()

    @Test fun quotaErrorsOnEitherLookupStopImmediately() {
        for (limitAt in 1..2) {
            var requests = 0
            val failure = assertThrows(ReleaseFailure::class.java) {
                runBlocking {
                    WatchRelease.findRelease(hash, pkg) {
                        if (++requests == limitAt) TextResponse.Error(UpdateError.RATE_LIMITED)
                        else TextResponse.Ok("[]")
                    }
                }
            }
            assertEquals(UpdateError.RATE_LIMITED, failure.reason)
            assertEquals(limitAt, requests)
        }
    }

    @Test fun distinguishesMissingStableReleaseFromMalformedResponseAndNetworkFailure() {
        fun lookup(response: TextResponse) = runBlocking {
            WatchRelease.findRelease(hash, pkg) { url ->
                if (url.endsWith("/latest")) response else TextResponse.Ok("[]")
            }
        }
        assertNull(lookup(TextResponse.Error(UpdateError.NETWORK, 404)))
        assertEquals(UpdateError.NETWORK, assertThrows(ReleaseFailure::class.java) {
            lookup(TextResponse.Error(UpdateError.NETWORK))
        }.reason)
        assertEquals(UpdateError.PARSE, assertThrows(ReleaseFailure::class.java) {
            lookup(TextResponse.Ok("invalid"))
        }.reason)
    }

    @Test fun requiresRunningBinaryAndExactSibling() {
        val listing = JSONArray("[${release("$nightly-phone-dub", "$nightly-wear-dub")}]")
        assertNull(WatchRelease.match(listing, hash, "1.2", pkg))
        assertNull(WatchRelease.match(listing, wearHash, "1.2", "$pkg.dub"))
        val result = WatchRelease.match(listing, hash, "1.2", "$pkg.dub")!!
        assertEquals("$nightly-wear-dub.apk", result.artifact.fileName)
        assertEquals(wearHash, result.artifact.sha256)
        assertNull(WatchRelease.match(listing, hash, "1.2", "$pkg.debug"))
    }

    @Test fun matchesRenamedGlucyReleaseAssetsWithoutCrossingBrandOrVariant() {
        for (prefix in listOf("Glucy", "JugglucoNG")) {
            for ((variant, packageId) in listOf("" to pkg, "-dub" to "$pkg.dub")) {
                for (nightlyBuild in listOf(false, true)) {
                    val stem = if (nightlyBuild) "$prefix-nightly-2026-12-21-012345abcdef" else "$prefix-1.2"
                    val phone = stem + (if (nightlyBuild) "-phone" else "") + variant
                    val watch = "$stem-wear$variant"
                    val listing = JSONArray("[${release(phone, watch)}]")
                    assertEquals("$watch.apk", WatchRelease.match(listing, hash, "1.2", packageId)?.artifact?.fileName)
                    val wrongPrefix = if (prefix == "Glucy") "JugglucoNG" else "Glucy"
                    assertNull(WatchRelease.match(JSONArray("[${release(phone, watch.replace(prefix, wrongPrefix))}]"), hash, "1.2", packageId))
                }
            }
        }
    }

    @Test fun forkReleaseOnlyAcceptsItsConfiguredRepository() {
        val official = release("Glucy-1.2", "Glucy-1.2-wear")
        val fork = "example/GlucyFork"
        fun match(json: String, repository: String) = WatchRelease.match(JSONArray("[$json]"), hash, "1.2", pkg, repository)
        val forkRelease = official.replace("ctqvva/JugglucoNG", fork)
        assertNotNull(match(forkRelease, fork))
        assertNull(match(official, fork))
        assertNull(match(official.replace("ctqvva/JugglucoNG", "ctqvva/Glucy"), fork))
        assertNull(match(forkRelease, "ctqvva/Glucy"))
        assertNotNull(match(official, "ctqvva/Glucy"))
        assertNotNull(match(official.replace("ctqvva/JugglucoNG", "ctqvva/Glucy"), "ctqvva/JugglucoNG"))
    }

    @Test fun rejectsOtherBuildsAndMissingOrRedirectedAssets() {
        val named = release("JugglucoNG-1.2", "JugglucoNG-1.2-wear")
        fun match(json: String) = WatchRelease.match(JSONArray("[$json]"), hash, "1.2", pkg)
        assertNotNull(match(named))
        assertNotNull(match(named.replace("ctqvva/JugglucoNG", "ctqvva/Glucy")))
        assertNull(match(named.replace("ctqvva/JugglucoNG", "other/Glucy")))
        assertNull(match(named.replace("github.com", "example.org")))
        assertNull(match(named.replace(wearHash, "")))
        assertNull(match(named.replace("1.2", "1.3")))
        assertNull(match(release("$nightly-phone", "$nightly-other-wear")))
    }
}
