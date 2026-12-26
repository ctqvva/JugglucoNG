package tk.glucodata

import org.junit.Assert.*
import org.junit.Test

class OwnershipLeaseCheckTests {
    private val checks = OwnershipLeaseCheck { 17L }
    private val holder = OwnershipLeaseCheck.Scope("watch", 9L, 3_000L, 300_000L)

    @Test fun checksOnceOnlyWhenTheExpectedAdvanceDidNotArriveAndDoesNotHoldPastTheLease() {
        assertEquals(285_000L, checks.plan("id", "lane", holder, 100_000L).checkAt)
        assertNull(checks.plan("id", "lane", holder, 284_999L).send)
        val query = checks.plan("id", "lane", holder, 285_000L).send!!
        assertEquals(query, OwnershipLeaseCheck.decode(OwnershipLeaseCheck.encode(query)))
        assertNull(checks.plan("id", "lane", holder, 296_000L).send)
        assertNull(checks.plan("id", "lane", holder, 300_000L).send)
        assertNull(checks.observedAt("id", "watch", query.copy(answer = 6_000), holder, 300_001, 240_000))
    }

    @Test fun delayedRealAnswerUsesTheOriginalReadingAgeInsteadOfRenewingFromArrival() {
        val query = checks.plan("id", "lane", holder, 286_000).send!!
        val reply = query.copy(answer = 6_000, ageMs = 60_000)
        assertEquals(reply, OwnershipLeaseCheck.decode(OwnershipLeaseCheck.encode(reply)))
        assertEquals(226_000L, checks.observedAt("id", "watch", reply, holder, 296_000, 240_000))
        assertNull(checks.observedAt("id", "watch", reply.copy(ageMs = 230_000), holder, 296_000, 240_000))
        assertNull(checks.observedAt("id", "watch", query.copy(answer = 3_700), holder, 296_000, 240_000))
    }

    @Test fun unsolicitedRepeatedOrRetiredProofNeverOpensACollectorOrBindsARoute() {
        val query = checks.plan("id", "lane", holder, 286_000).send!!
        val reply = query.copy(answer = 7_000)
        for (different in listOf(null, holder.copy(generation = 10), holder.copy(node = "other"), holder.copy(sample = 5_000)))
            assertNull(checks.observedAt("id", "watch", reply, different, 287_000, 240_000))
        assertNull(checks.observedAt("id", "second-watch", reply, holder, 287_000, 240_000))
        assertNull(checks.observedAt("id", "watch", reply.copy(token = 18), holder, 287_000, 240_000))
        assertNull(checks.observedAt("sibling", "watch", reply, holder, 287_000, 240_000))
        checks.plan("id", "lane", null, 287_000) // radio loss / return
        assertNull(checks.observedAt("id", "watch", reply, holder, 288_000, 240_000))
    }

    @Test fun ordinaryTrafficAndMalformedFramesAreNotOwnershipQueries() {
        assertNull(OwnershipLeaseCheck.decode(byteArrayOf(1, 1, 0)))
        val valid = OwnershipLeaseCheck.encode(OwnershipLeaseCheck.Frame("lane", 0, 3_000, 9L))
        assertNull(OwnershipLeaseCheck.decode(valid.copyOf(valid.size - 1)))
        assertNull(OwnershipLeaseCheck.decode(valid + 0.toByte()))
        assertNull(OwnershipLeaseCheck.decode(OwnershipLeaseCheck.encode(OwnershipLeaseCheck.Frame("lane", 0, 3_000, 9L, 3_500))))
    }
}
