package tk.glucodata.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import tk.glucodata.WatchInterop
import tk.glucodata.WearSensorClaimState

class WearOsStatusModelTests {

    private fun node(
        appInstalled: Boolean = true,
        appVersion: String? = "1.3.3",
        versionCode: Int? = 133,
        protocolMatches: Boolean = true,
        claimState: WearSensorClaimState? = WearSensorClaimState.PHONE_OWNS,
        directRequested: Boolean = false,
    ) = WatchInterop.WearNodeInfo(
        id = "watch-1",
        displayName = "Galaxy Watch5 Pro",
        isGalaxy = true,
        directSensorMode = 0,
        claimState = claimState,
        watchNumsMode = 0,
        appInstalled = appInstalled,
        directRequested = directRequested,
        appVersion = appVersion,
        versionCode = versionCode,
        protocolVersion = if (protocolMatches) 1 else 2,
        protocolMatches = protocolMatches,
    )

    @Test
    fun versionStatusDistinguishesMissingMismatchMatchingAndUnknown() {
        assertEquals(WearVersionStatus.UNKNOWN, deriveWearVersionStatus(null, "1.3.3", 133))
        assertEquals(
            WearVersionStatus.APP_MISSING,
            deriveWearVersionStatus(node(appInstalled = false), "1.3.3", 133),
        )
        assertEquals(
            WearVersionStatus.PROTOCOL_MISMATCH,
            deriveWearVersionStatus(node(protocolMatches = false), "1.3.3", 133),
        )
        assertEquals(
            WearVersionStatus.MATCHING,
            deriveWearVersionStatus(node(appVersion = "1.3.3", versionCode = 133), "1.3.3", 133),
        )
        assertEquals(
            WearVersionStatus.MISMATCH,
            deriveWearVersionStatus(node(appVersion = "1.2.0", versionCode = 120), "1.3.3", 133),
        )
        assertEquals(
            WearVersionStatus.UNKNOWN,
            deriveWearVersionStatus(node(appVersion = null, versionCode = null), "1.3.3", 133),
        )
    }

    @Test
    fun historyStatusDistinguishesFullHistoryLiveOnlyAndNotSynced() {
        assertEquals(
            WearHistoryStatus.NOT_SYNCED,
            deriveWearHistoryStatus(WatchInterop.WearSyncStatus(0L, 0L, 0L, 0L, 0L, 0L, 0L)),
        )
        assertEquals(
            WearHistoryStatus.LIVE_ONLY,
            deriveWearHistoryStatus(WatchInterop.WearSyncStatus(1_000L, 1L, 0L, 1_000L, 0L, 0L, 0L)),
        )
        assertEquals(
            WearHistoryStatus.UP_TO_DATE,
            deriveWearHistoryStatus(WatchInterop.WearSyncStatus(2_000L, 4L, 0L, 2_000L, 2_000L, 0L, 0L)),
        )
    }

    @Test
    fun settingsSyncRequiresBothPrefsAndAlerts() {
        assertEquals(
            WearSettingsSyncStatus.PENDING,
            deriveWearSettingsSyncStatus(WatchInterop.WearSyncStatus(0L, 0L, 0L, 0L, 0L, 1_000L, 0L)),
        )
        assertEquals(
            WearSettingsSyncStatus.SYNCHRONIZED,
            deriveWearSettingsSyncStatus(WatchInterop.WearSyncStatus(0L, 0L, 0L, 0L, 0L, 1_000L, 1_000L)),
        )
    }

    @Test
    fun sensorRouteReflectsConnectedSwitchingAutoAndPhone() {
        assertEquals(
            WearSensorRouteStatus.DIRECT_ON_WATCH,
            deriveWearSensorRouteStatus(
                node(claimState = WearSensorClaimState.CONNECTED, directRequested = true),
                directOnWatch = true,
                autoSwitch = false,
            ),
        )
        assertEquals(
            WearSensorRouteStatus.SWITCHING_TO_WATCH,
            deriveWearSensorRouteStatus(
                node(claimState = WearSensorClaimState.REQUESTING, directRequested = true),
                directOnWatch = true,
                autoSwitch = false,
            ),
        )
        assertEquals(
            WearSensorRouteStatus.VIA_PHONE_AUTO,
            deriveWearSensorRouteStatus(
                node(claimState = WearSensorClaimState.PHONE_OWNS),
                directOnWatch = false,
                autoSwitch = true,
            ),
        )
        assertEquals(
            WearSensorRouteStatus.VIA_PHONE,
            deriveWearSensorRouteStatus(
                node(claimState = WearSensorClaimState.PHONE_OWNS),
                directOnWatch = false,
                autoSwitch = false,
            ),
        )
    }

    @Test
    fun releasesPageUrlResolvesGithubRepoApiAndCustomSources() {
        assertEquals(
            "https://github.com/ctqvva/JugglucoNG/releases",
            wearReleasesPageUrl("https://github.com/ctqvva/JugglucoNG"),
        )
        assertEquals(
            "https://github.com/ctqvva/JugglucoNG/releases",
            wearReleasesPageUrl("https://api.github.com/repos/ctqvva/JugglucoNG/releases"),
        )
        assertEquals(
            "https://github.com/ctqvva/JugglucoNG/releases",
            wearReleasesPageUrl("https://github.com/ctqvva/JugglucoNG/releases/"),
        )
        assertEquals(
            "https://example.org/juggluco",
            wearReleasesPageUrl("https://example.org/juggluco/"),
        )
    }
}
