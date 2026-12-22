package tk.glucodata.ui

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import tk.glucodata.WearBuildInfo
import tk.glucodata.BuildConfig

class WatchBuildComparisonTests {
    private val current = WearBuildInfo(1_001_035, "a".repeat(64))

    @Test fun previewIsShortLivedAndScopedToTheSelectedNode() {
        val check = WatchBuildCheck(WatchBuildComparison.Matching, current.versionCode)
        val preview = WatchBuildPreview("one", check, 1000)
        assertTrue(preview.isRecent("one", 16_000))
        assertFalse(preview.isRecent("one", 16_001))
        assertFalse(preview.isRecent("other", 1001))
        assertFalse(preview.isRecent("one", 999))
        val nodes = tk.glucodata.WatchInterop.WearNodesPreview(emptyList(), 1000)
        assertNotNull(nodes.recent(16_000))
        assertNull(nodes.recent(16_001))
        assertNull(nodes.recent(999))
    }

    @Test fun exactArtifactWinsEvenWhenNightlyVersionCodesAreEqual() {
        assertEquals(WatchBuildComparison.Matching, compareWatchBuild(current, current))
        assertEquals(WatchBuildComparison.Different,
            compareWatchBuild(current.copy(sha256 = "b".repeat(64)), current))
        assertEquals(WatchBuildComparison.Newer,
            compareWatchBuild(current.copy(versionCode = current.versionCode + 1), current))
    }

    @Test fun olderPeerOrMissingArtifactDoesNotPretendToBeCurrent() {
        assertEquals(WatchBuildComparison.Unknown, compareWatchBuild(null, current))
        assertEquals(WatchBuildComparison.NoMatchingApk, compareWatchBuild(current, null))
    }

    @Test fun sameReleaseDifferentBuildCanShowVersionWithoutAHandshake() {
        val watchCode = BuildConfig.VERSION_CODE + 1_000_000
        assertEquals(BuildConfig.BASE_VERSION_NAME,
            displayedWatchRelease(WatchBuildComparison.Different, null, watchCode))
        assertEquals("older-release",
            displayedWatchRelease(WatchBuildComparison.Different, "older-release", watchCode - 1))
        assertNull(displayedWatchRelease(WatchBuildComparison.Different, null, watchCode - 1))
        assertNull(displayedWatchRelease(WatchBuildComparison.Unknown, null, null))
        assertEquals(BuildConfig.BASE_VERSION_NAME,
            displayedWatchRelease(WatchBuildComparison.Matching, "stale", watchCode))
    }

    @Test fun replyRequiresAValidVersionAndExactHashLength() = runBlocking {
        assertTrue(WearBuildInfo.isRequest(WearBuildInfo.request()))
        assertFalse(WearBuildInfo.isRequest(byteArrayOf()))
        assertEquals(current, WearBuildInfo.decode(current.encode()))
        assertNull(WearBuildInfo.decode(current.encode().copyOf(36)))
        assertNull(WearBuildInfo.decode(current.encode().also { it[0] = 2 }))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            WearBuildInfo.sha256("abc".byteInputStream()))
    }
}
