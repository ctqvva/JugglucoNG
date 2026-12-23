package tk.glucodata.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class WearJournalNavigationTests {
    @Test fun eitherJournalTypePreservesSelectedReadingTimestamp() {
        val time = 1798010000000L
        assertEquals("journaltype?reading=$time", journalTypeRoute(time))
        assertEquals("journalentry?insulin=1&reading=$time", journalEntryRoute(true, time))
        assertEquals("journalentry?insulin=0&reading=$time", journalEntryRoute(false, time))
    }

    @Test fun dedicatedJournalStillUsesCurrentTimeAtSave() {
        assertEquals("journalentry?insulin=1&reading=0", journalEntryRoute(true, 0L))
        assertEquals("journalentry?insulin=0&reading=0", journalEntryRoute(false, 0L))
    }
}
