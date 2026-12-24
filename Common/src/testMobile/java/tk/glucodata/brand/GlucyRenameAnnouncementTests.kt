package tk.glucodata.brand

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlucyRenameAnnouncementTests {
    @Test
    fun `recent upgrades see the banner only until they dismiss it`() {
        assertTrue(GlucyRenameAnnouncement.isEligible(1034, 100, 200, 201, false))
        assertFalse(GlucyRenameAnnouncement.isEligible(1034, 100, 200, 201, true))
    }

    @Test
    fun `fresh installs and unknown package timestamps do not see the banner`() {
        assertFalse(GlucyRenameAnnouncement.isEligible(1034, 200, 200, 201, false))
        assertFalse(GlucyRenameAnnouncement.isEligible(1034, 0, 200, 201, false))
    }

    @Test
    fun `the notice expires and does not return on subsequent release lines`() {
        assertFalse(GlucyRenameAnnouncement.isEligible(1034, 100, 200, 200 + 14L * 86400_000, false))
        assertFalse(GlucyRenameAnnouncement.isEligible(1035, 100, 200, 201, false))
        assertFalse(GlucyRenameAnnouncement.isEligible(1034, 100, 200, 199, false))
    }
}
