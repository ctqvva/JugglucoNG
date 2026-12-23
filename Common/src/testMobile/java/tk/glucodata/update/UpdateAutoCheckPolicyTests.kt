package tk.glucodata.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateAutoCheckPolicyTests {
    private val firstInstall = 5_000L

    private fun enabled(
        explicit: Boolean? = null,
        introAnswered: Boolean = false,
        officialSource: Boolean = true,
        default: Boolean = true,
    ) = UpdateAutoCheckPolicy.enabled(explicit, introAnswered, default, officialSource)

    @Test fun freshOfficialInstallHasAutomaticChecksEnabled() {
        assertTrue(UpdateAutoCheckPolicy.defaultEnabled(firstInstall, firstInstall))
        assertTrue(enabled())
    }

    @Test fun updatedOrUnknownInstallsNeverGetTheDefault() {
        assertFalse(UpdateAutoCheckPolicy.defaultEnabled(firstInstall, firstInstall + 1))
        assertFalse(UpdateAutoCheckPolicy.defaultEnabled(0L, 0L))
        assertFalse(enabled(default = false))
    }

    @Test fun existingChoicesOverrideFreshInstallDefault() {
        assertFalse(enabled(explicit = false))
        assertFalse(enabled(introAnswered = true))
        assertTrue(enabled(explicit = true, introAnswered = true))
        assertTrue(enabled(explicit = true, default = false))
    }

    @Test fun onlyExplicitOptInCanCheckCustomSources() {
        assertFalse(enabled(officialSource = false))
        assertTrue(enabled(explicit = true, officialSource = false))
        assertTrue(UpdateAutoCheckPolicy.isOfficialSource("https://github.com/ctqvva/Glucy"))
        assertTrue(UpdateAutoCheckPolicy.isOfficialSource("https://github.com/ctqvva/JugglucoNG"))
        assertFalse(UpdateAutoCheckPolicy.isOfficialSource("https://github.com/example/Glucy"))
    }

    @Test fun selectedIntervalsArePreservedAndInvalidValuesUseDailyDefault() {
        assertEquals(24, UpdateAutoCheckPolicy.DEFAULT_INTERVAL_HOURS)
        assertEquals(listOf(24, 48, 72, 168), UpdateAutoCheckPolicy.INTERVAL_HOURS)
        for (hours in UpdateAutoCheckPolicy.INTERVAL_HOURS) {
            assertEquals(hours, UpdateAutoCheckPolicy.intervalHours(hours))
        }
        for (invalid in listOf(-1, 0, 1, 12, 1440, Int.MAX_VALUE)) {
            assertEquals(24, UpdateAutoCheckPolicy.intervalHours(invalid))
        }
    }
}
