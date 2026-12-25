package tk.glucodata

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.SensorOwnershipPolicy.Intent
import tk.glucodata.SensorOwnershipPolicy.PeerReport

/**
 * Phone and watch under automatic switching, each running the same decisions
 * SensorOwnershipRuntime runs: [resolvePeerStandDownStart] when a report
 * arrives, [resolvePeerStandDownConfirmed] when it is read, and
 * [resolveLocalOwnershipProof] for what each one announces. The policy tests
 * pin each rule alone; these pin what the two devices do to each other, which
 * is where "both stood down" and "neither took it" came from.
 */
class SensorOwnershipPairedTests {
    private val start = 1_800_000_000_000L
    private val confirmMs = 15_000L
    private val silentAfter = 11L * 60_000L

    private inner class Device(val isPhone: Boolean, val connectsPerReading: Boolean = false) {
        var released = false
        var gattConnected = false
        var seenAt: Long? = null
        var lastReadingMs = 0L
        private var peer: PeerReport? = null
        private var falseSince: Long? = null
        private var directLease: DirectWatchLease? = null

        fun read(now: Long) {
            seenAt = now
            lastReadingMs = now
        }

        fun owns(now: Long) = resolveLocalOwnershipProof(
            released = released,
            gattConnected = gattConnected,
            connectsPerReading = connectsPerReading,
            lastLocalReadingSeenAtMs = seenAt,
            nowMs = now,
            perReadingFreshMs = 11L * 60_000L,
            connectedStaleMs = 20L * 60_000L,
        )

        fun hear(from: Device, now: Long) {
            val owns = from.owns(now)
            falseSince = resolvePeerStandDownStart(peer?.owns, owns, falseSince, now)
            peer = PeerReport(owns = owns, lastReadingMs = from.lastReadingMs, receivedAtMs = now)
        }

        private fun served(now: Long): PeerReport? {
            val raw = peer ?: return null
            if (raw.owns) return raw
            if (resolvePeerStandDownConfirmed(falseSince, now, confirmMs)) {
                falseSince = null
                return raw
            }
            return raw.copy(owns = true)
        }

        /** One reconcile pass; returns whether this device reads the sensor. */
        fun reconcile(now: Long, intent: Intent = Intent.TAKE, yieldUntilMs: Long = 0L,
                      boundedDirect: Boolean = false, peerAvailable: Boolean = true): Boolean {
            val effectiveIntent = if (!isPhone && boundedDirect && intent == Intent.PREFER) {
                val currentPeer = served(now)?.takeIf { now - it.receivedAtMs in 0L..silentAfter }
                val lease = resolveDirectWatchLease(directLease, now, 180_000L, peerAvailable, currentPeer,
                    owns(now) && seenAt != null)
                directLease = lease
                if (lease.phase == DirectWatchPhase.PHONE_FALLBACK) Intent.NEVER else intent
            } else intent
            val shouldRead = SensorOwnershipPolicy.shouldReadLocally(
                isPhone = isPhone,
                intent = effectiveIntent,
                yieldUntilMs = yieldUntilMs,
                localHasConnection = owns(now),
                localLastReadingMs = lastReadingMs,
                peer = served(now),
                nowMs = now,
                peerSilentAfterMs = silentAfter,
            )
            if (!shouldRead && !released) {
                released = true
                gattConnected = false
                seenAt = null
            } else if (shouldRead && released) {
                released = false
            }
            return shouldRead
        }
    }

    private fun exchange(phone: Device, watch: Device, now: Long) {
        watch.hear(phone, now)
        phone.hear(watch, now)
    }

    @Test
    fun failedDirectAcquisitionGivesPhoneExclusiveFallbackAndOnlyRetriesItsAssignedLane() {
        val primaryPhone = Device(true)
        val primaryWatch = Device(false)
        val secondaryPhone = Device(true)
        val secondaryWatch = Device(false)
        primaryPhone.gattConnected = true
        primaryPhone.read(start)
        secondaryPhone.gattConnected = true
        secondaryPhone.read(start)
        exchange(primaryPhone, primaryWatch, start)
        exchange(secondaryPhone, secondaryWatch, start)
        assertFalse(secondaryWatch.reconcile(start))
        fun checkSecondary(t: Long) {
            secondaryPhone.read(t)
            exchange(secondaryPhone, secondaryWatch, t)
            assertTrue(secondaryPhone.reconcile(t))
            assertFalse(secondaryWatch.reconcile(t))
        }
        val window = resolveYieldWindow(Intent.YIELD, false, false, null, start, 180_000, 900_000)
        assertFalse(primaryPhone.reconcile(start, Intent.YIELD, window.deadlineMs))
        assertTrue(primaryWatch.reconcile(start, Intent.PREFER, boundedDirect = true))
        primaryWatch.gattConnected = true  // GATT never delivers a reading
        exchange(primaryPhone, primaryWatch, start + 60_000)
        assertTrue(primaryWatch.reconcile(start + 60_000, Intent.PREFER, boundedDirect = true))
        checkSecondary(start + 60_000)

        // At the deadline the phone hasn't yet accepted anything. Watch must
        // nevertheless relinquish BLE so the phone can attempt exclusively.
        val expired = start + 180_000
        exchange(primaryPhone, primaryWatch, expired)
        assertTrue(primaryPhone.reconcile(expired, Intent.YIELD, window.deadlineMs))
        assertFalse(primaryWatch.reconcile(expired, Intent.PREFER, boundedDirect = true))
        assertTrue(primaryWatch.released)
        checkSecondary(expired)
        primaryPhone.gattConnected = true
        val proof = expired + 60_000
        primaryPhone.read(proof)
        exchange(primaryPhone, primaryWatch, proof)
        assertFalse(primaryWatch.reconcile(proof, Intent.PREFER, boundedDirect = true))
        // Repeated reports don't restart the acquisition lease; the phone holds
        // the lane until its actual scheduled attempt to offer it back.
        repeat(5) { n ->
            val t = proof + (n + 1) * 60_000L
            exchange(primaryPhone, primaryWatch, t)
            assertFalse(primaryWatch.reconcile(t, Intent.PREFER, boundedDirect = true))
            checkSecondary(t)
        }

        val retry = start + 900_000
        primaryPhone.read(retry - 1_000)
        val secondWindow = resolveYieldWindow(Intent.YIELD, false, false, start, retry, 180_000, 900_000)
        assertFalse(primaryPhone.reconcile(retry, Intent.YIELD, secondWindow.deadlineMs))
        exchange(primaryPhone, primaryWatch, retry)
        assertFalse(primaryWatch.reconcile(retry, Intent.PREFER, boundedDirect = true))
        assertTrue(primaryWatch.reconcile(retry + confirmMs, Intent.PREFER, boundedDirect = true))
        primaryWatch.gattConnected = true
        primaryWatch.read(retry + 60_000)
        exchange(primaryPhone, primaryWatch, retry + 60_000)
        assertFalse(primaryPhone.reconcile(retry + 60_000, Intent.YIELD))
        assertTrue(primaryWatch.reconcile(retry + 60_000, Intent.PREFER, boundedDirect = true))
        checkSecondary(retry + 60_000)

        // Losing a proven watch lane also gives the phone noncompeting recovery.
        primaryWatch.gattConnected = false
        assertFalse(primaryWatch.reconcile(retry + 61_000, Intent.PREFER, boundedDirect = true))
        // But loss of the peer never leaves the watch paused for its lease.
        assertTrue(primaryWatch.reconcile(retry + 62_000, Intent.PREFER, boundedDirect = true, peerAvailable = false))
        checkSecondary(retry + 62_000)
    }

    @Test
    fun failedPhoneRecoveryDoesNotLeaveDirectWatchOffForeverWithoutFreshProof() {
        val watch = Device(false)
        val phone = Device(true)
        exchange(phone, watch, start)
        assertTrue(watch.reconcile(start, Intent.PREFER, boundedDirect = true))
        val failed = start + 180_000
        exchange(phone, watch, failed)
        assertFalse(watch.reconcile(failed, Intent.PREFER, boundedDirect = true))
        repeat(2) { n ->
            val t = failed + (n + 1) * 60_000L
            exchange(phone, watch, t)
            assertFalse(watch.reconcile(t, Intent.PREFER, boundedDirect = true))
        }
        val retry = failed + 180_000
        exchange(phone, watch, retry)
        assertTrue(watch.reconcile(retry, Intent.PREFER, boundedDirect = true))
    }

    @Test
    fun repeatedOldPhoneSampleCannotExtendFailedFallbackLease() {
        val old = PeerReport(true, start - 60_000, start)
        val acquisition = resolveDirectWatchLease(null, start, 180_000, true, old, false)
        val fallback = resolveDirectWatchLease(acquisition, start + 180_000, 180_000, true,
            old.copy(receivedAtMs = start + 180_000), false)
        assertEquals(DirectWatchPhase.PHONE_FALLBACK, fallback.phase)
        assertFalse(fallback.phoneProved)
        val repeated = resolveDirectWatchLease(fallback, start + 240_000, 180_000, true,
            old.copy(receivedAtMs = start + 240_000), false)
        assertEquals(fallback, repeated)
        assertEquals(DirectWatchPhase.ACQUIRING,
            resolveDirectWatchLease(repeated, start + 360_000, 180_000, true,
                old.copy(receivedAtMs = start + 360_000), false).phase)
    }

    @Test
    fun staleDiscoveryAndRepeatedOnceProvenSampleCannotKeepWatchDeferred() {
        val acquisition = resolveDirectWatchLease(null, start, 180_000, true,
            PeerReport(false, 0, start), false)
        val fallback = resolveDirectWatchLease(acquisition, start + 180_000, 180_000, true,
            PeerReport(false, 0, start + 180_000), false)
        val actual = PeerReport(true, start + 240_000, start + 240_000)
        val proven = resolveDirectWatchLease(fallback, start + 240_000, 180_000, true, actual, false)
        assertTrue(proven.phoneProved)
        // Capability still lists a phone but its proof is no longer current.
        assertEquals(DirectWatchPhase.ACQUIRING,
            resolveDirectWatchLease(proven, start + 900_000, 180_000, true, null, false).phase)
        // Even fresh-arrival heartbeats of the same accepted sample do not
        // advance the proof's deadline. A newer sample would keep it.
        val beforeDeadline = resolveDirectWatchLease(proven, start + 899_999, 180_000, true,
            actual.copy(receivedAtMs = start + 899_999), false)
        assertEquals(proven, beforeDeadline)
        assertEquals(DirectWatchPhase.ACQUIRING,
            resolveDirectWatchLease(beforeDeadline, start + 900_000, 180_000, true,
                actual.copy(receivedAtMs = start + 900_000), false).phase)
        assertEquals(DirectWatchPhase.PHONE_FALLBACK,
            resolveDirectWatchLease(beforeDeadline, start + 900_000, 180_000, true,
                actual.copy(lastReadingMs = start + 899_000, receivedAtMs = start + 900_000), false).phase)
    }

    @Test
    fun automaticSecondaryCanReturnWithoutDisruptingAnUnrelatedDirectLane() {
        val phone = Device(isPhone = true)
        val watch = Device(isPhone = false)
        val otherWatchLane = Device(isPhone = false)
        watch.gattConnected = true
        watch.read(start)
        otherWatchLane.gattConnected = true
        otherWatchLane.read(start)
        exchange(phone, watch, start)
        assertFalse(phone.reconcile(start))
        assertTrue(watch.reconcile(start))
        val deadline = start + 180_000L
        // The phone's per-sensor return command makes the automatic lane
        // yield, while it prefers acquisition on the phone for the bounded window.
        assertTrue(phone.reconcile(start + 1, phoneReturnIntent(Intent.TAKE, deadline, start + 1)))
        assertFalse(watch.reconcile(start + 1, Intent.YIELD, deadline))
        assertTrue(otherWatchLane.reconcile(start + 1, Intent.PREFER))
        assertEquals(Intent.YIELD, phoneReturnIntent(Intent.YIELD, deadline, start + 1)) // Direct wins
        assertEquals(Intent.TAKE, phoneReturnIntent(Intent.TAKE, null, start + 1)) // other lane unchanged
        phone.gattConnected = true
        phone.read(start + 60_000L)
        exchange(phone, watch, start + 60_000L)
        assertTrue(phone.reconcile(start + 60_000L, Intent.PREFER))
        assertFalse(watch.reconcile(start + 60_000L))
        assertEquals(Intent.TAKE, phoneReturnIntent(Intent.TAKE, deadline, deadline))
    }

    @Test
    fun explicitReturnUnderAutoYieldsOnlyUntilPhoneProvesItOrDeadlineExpires() {
        val window = 3 * 60_000L
        fun phase(now: Long, peer: PeerReport? = null, gone: Boolean = false) =
            watchReturnPhase(start, now, window, gone, peer, start)
        assertEquals(WatchReturnPhase.WAITING, phase(start + 1))
        assertEquals(WatchReturnPhase.WAITING, phase(start + 100, PeerReport(true, start, start - 1)))
        assertEquals(WatchReturnPhase.WAITING, phase(start + 100, PeerReport(true, 0, start + 80)))
        assertEquals(WatchReturnPhase.WAITING, phase(start + 100, PeerReport(true, start, start + 80)))
        assertEquals(WatchReturnPhase.WAITING, watchReturnPhase(start, start + 100, window, false, PeerReport(true, 12, start + 80), null))
        assertEquals(WatchReturnPhase.COMPLETE, watchReturnPhase(start, start + 100, window, false, PeerReport(true, 12, start + 80), 11))
        assertEquals(WatchReturnPhase.COMPLETE, phase(start + 100, PeerReport(true, start + 60, start + 80)))
        assertEquals(WatchReturnPhase.FALLBACK, phase(start + window, PeerReport(true, 0, start + window)))
        assertEquals(WatchReturnPhase.FALLBACK, phase(start + window + 60_000, PeerReport(true, start, start + window + 60_000)))
        assertEquals(WatchReturnPhase.FALLBACK, phase(start + 100, gone = true))
        assertEquals(WatchReturnPhase.FALLBACK, watchReturnPhase(start, start + 101, window, false,
            PeerReport(true, 0, start + 101), start, alreadyFailed = true)) // reappearing peer cannot extend yield

        assertEquals(WatchReturnPhase.COMPLETE, phase(start + window + 60_000, PeerReport(true, start + 60, start + window + 60_000)))
    }

    @Test
    fun twoIdleDevicesStartingTogetherDoNotBothStandDown() {
        val phone = Device(isPhone = true)
        val watch = Device(isPhone = false)
        exchange(phone, watch, start)
        // Each one's first "I don't have it" used to be held as "I have it" for
        // fifteen seconds, and both let go of a sensor neither was reading.
        assertTrue(phone.reconcile(start))
        assertTrue(watch.reconcile(start))
    }

    @Test
    fun theWatchWaitsOutAReadingPhonesBlipThenTakesOver() {
        val phone = Device(isPhone = true)
        val watch = Device(isPhone = false)
        phone.gattConnected = true
        phone.read(start)
        exchange(phone, watch, start)
        assertFalse(watch.reconcile(start))
        assertTrue(phone.reconcile(start))

        // The phone's link drops. A blip must not start a takeover...
        val drop = start + 60_000L
        phone.gattConnected = false
        exchange(phone, watch, drop)
        assertFalse(watch.reconcile(drop + 5_000L))
        // ...but a real loss does, once the grace has passed.
        assertTrue(watch.reconcile(drop + confirmMs))
    }

    @Test
    fun directRoundTripAndAutomaticLossLeaveTheOtherPhoneSensorCollecting() {
        val primaryPhone = Device(true)
        val primaryWatch = Device(false)
        val secondaryPhone = Device(true)
        val secondaryWatch = Device(false)
        for (pair in listOf(primaryPhone to primaryWatch, secondaryPhone to secondaryWatch)) {
            pair.first.gattConnected = true
            pair.first.read(start)
            exchange(pair.first, pair.second, start)
            assertFalse(pair.second.reconcile(start))
        }
        fun checkSecondary(t: Long) {
            secondaryPhone.read(t)
            exchange(secondaryPhone, secondaryWatch, t)
            assertTrue(secondaryPhone.reconcile(t))
            assertTrue(secondaryPhone.owns(t))
            assertFalse(secondaryWatch.reconcile(t))
        }
        // The user assigns the primary, not the secondary. A grant is a release,
        // not an assertion that the receiving device already has a measurement.
        val grant = start + 1_000
        val window = resolveYieldWindow(Intent.YIELD, false, false, null, grant, 180_000, 900_000)
        assertFalse(primaryPhone.reconcile(grant, Intent.YIELD, window.deadlineMs))
        assertTrue(primaryWatch.reconcile(grant, Intent.PREFER))
        assertFalse(primaryWatch.owns(grant))
        checkSecondary(grant)
        val firstWatch = grant + 65_000
        primaryWatch.gattConnected = true
        primaryWatch.read(firstWatch)
        exchange(primaryPhone, primaryWatch, firstWatch)
        assertFalse(primaryPhone.reconcile(firstWatch, Intent.YIELD))
        assertTrue(primaryWatch.owns(firstWatch))
        checkSecondary(firstWatch)
        // The watch loses the primary. Confirmation debounce ends, and the spent
        // grant cannot turn into a second three-minute gap on the phone.
        val acknowledged = resolveYieldWindow(Intent.YIELD, true, false, grant, firstWatch, 180_000, 900_000)
        primaryWatch.gattConnected = false
        val drop = firstWatch + 10_000
        exchange(primaryPhone, primaryWatch, drop)
        assertFalse(primaryPhone.reconcile(drop + 1, Intent.YIELD))
        val retry = resolveYieldWindow(Intent.YIELD, false, false, acknowledged.startedAtMs,
            drop + confirmMs, 180_000, 900_000, acknowledged.completed)
        assertTrue(primaryPhone.reconcile(drop + confirmMs, Intent.YIELD, retry.deadlineMs))
        primaryPhone.gattConnected = true
        primaryPhone.read(drop + confirmMs + 1)
        exchange(primaryPhone, primaryWatch, drop + confirmMs + 1)
        // User returns the primary to normal phone ownership; automatic standby waits.
        assertFalse(primaryWatch.reconcile(drop + confirmMs + 1))
        assertTrue(primaryPhone.owns(drop + confirmMs + 1))
        checkSecondary(drop + confirmMs + 1)
    }

    @Test
    fun aG7PhoneBetweenReadingsKeepsTheWatchOff() {
        val phone = Device(isPhone = true, connectsPerReading = true)
        val watch = Device(isPhone = false)
        phone.read(start)
        // Three minutes later the G7 has hung up, as it does after every reading.
        val between = start + 3L * 60_000L
        exchange(phone, watch, between)
        assertFalse(watch.reconcile(between + confirmMs))
        assertTrue(phone.reconcile(between + confirmMs))
    }

    @Test
    fun aLinkThatDeliversNothingLetsTheWatchTryInTheEnd() {
        val phone = Device(isPhone = true)
        val watch = Device(isPhone = false)
        phone.gattConnected = true
        phone.read(start)
        exchange(phone, watch, start)
        assertFalse(watch.reconcile(start))

        // Still connected, nothing accepted for over twenty minutes.
        val dead = start + 21L * 60_000L
        exchange(phone, watch, dead)
        assertFalse(watch.reconcile(dead))
        assertTrue(watch.reconcile(dead + confirmMs))
        // The phone keeps reading too, until one of them proves it has it.
        assertTrue(phone.reconcile(dead + confirmMs))
    }

    @Test
    fun theDeviceThatGotTheSensorKeepsItAndTheOtherStandsDown() {
        val phone = Device(isPhone = true)
        val watch = Device(isPhone = false)
        exchange(phone, watch, start)
        assertTrue(phone.reconcile(start))
        assertTrue(watch.reconcile(start))

        // The watch's connection lands first and a reading arrives.
        val got = start + 40_000L
        watch.gattConnected = true
        watch.read(got)
        exchange(phone, watch, got)
        assertFalse(phone.reconcile(got))
        assertTrue(watch.reconcile(got))
    }
}
