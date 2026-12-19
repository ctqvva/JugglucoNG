package tk.glucodata.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateAutoCheckPolicyTests {
    private val firstInstall = 5_000L
    private val defaultCheckAt = UpdateAutoCheckPolicy.defaultCheckAt(firstInstall, firstInstall)

    private fun delay(
        explicit: Boolean? = null,
        introAnswered: Boolean = false,
        officialSource: Boolean = true,
        now: Long = firstInstall,
        checkAt: Long = defaultCheckAt
    ) = UpdateAutoCheckPolicy.delayMillis(explicit, introAnswered, checkAt, officialSource, now)

    @Test fun freshInstallDoesNotCheckUntilExactlyThreeDaysHaveElapsed() {
        assertEquals(72L * 60 * 60 * 1_000, defaultCheckAt - firstInstall)
        assertEquals(72L * 60 * 60 * 1_000, delay())
        assertEquals(1L, delay(now = defaultCheckAt - 1))
        assertEquals(0L, delay(now = defaultCheckAt))
        assertEquals(0L, delay(now = defaultCheckAt + 1))
    }

    @Test fun updatedOrUnknownInstallsNeverGetTheDefault() {
        for (checkAt in listOf(
            UpdateAutoCheckPolicy.defaultCheckAt(firstInstall, firstInstall + 1),
            UpdateAutoCheckPolicy.defaultCheckAt(0L, 0L)
        )) {
            assertEquals(0L, checkAt)
            assertNull(delay(checkAt = checkAt))
        }
    }

    @Test fun existingChoicesOverrideEvenAFreshInstallDefault() {
        assertNull(delay(explicit = false))
        assertNull(delay(introAnswered = true))
        assertEquals(0L, delay(explicit = true, introAnswered = true))
        assertEquals(0L, delay(explicit = true, checkAt = 0L))
    }

    @Test fun onlyExplicitOptInCanCheckCustomSources() {
        assertNull(delay(officialSource = false, now = defaultCheckAt))
        assertEquals(0L, delay(explicit = true, officialSource = false))
        assertTrue(UpdateAutoCheckPolicy.isOfficialSource("https://github.com/ctqvva/Glucy"))
        assertTrue(UpdateAutoCheckPolicy.isOfficialSource("https://github.com/ctqvva/JugglucoNG"))
        assertFalse(UpdateAutoCheckPolicy.isOfficialSource("https://github.com/example/Glucy"))
    }

    @Test fun aBackwardClockCannotScheduleAnUnboundedDelay() {
        assertEquals(UpdateAutoCheckPolicy.DEFAULT_DELAY_MS, delay(now = firstInstall - 1L))
    }
}
