package tk.glucodata.drivers.ottai

import android.content.Context
import android.os.SystemClock
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import tk.glucodata.Applic
import tk.glucodata.SuperGattCallback

/** Live dating and publication across a phone clock step, through the manager. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OttaiRemovalTestApplication::class, shadows = [OttaiRemovalNatives::class])
class OttaiClockStepManagerTests {
    private val start = 1_793_223_480_000L
    private val minute = 60_000L
    // Wall clock minus elapsedRealtime before any step.
    private val clock = start - minute
    private lateinit var manager: OttaiBleManager

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication() as Applic
        Applic.app = context
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().clear().commit()
        OttaiRemovalNatives.reset()
        manager = OttaiBleManager("70D07EDCB416", 0L)
        set("materials", OttaiRegistry.DeviceMaterials("", "x", "", start, "E1.1.4", 0))
    }

    @After
    fun tearDown() {
        field(SuperGattCallback::class.java, "stop").setBoolean(manager, true)
        manager.close()
    }

    @Test
    fun liveResumesAfterAForwardClockStepOnceTwoCountersAgree() {
        anchoredAt(lastDataNo = 100)
        val step = 3_600_000L
        assertFalse(bool(emit(101, start + 101 * minute + 4_000L + step, step)!!, "publishCurrent"))
        assertEquals(start, get("streamStartTimeMs"))
        // Dated on the old clock, 101 is neither stored nor read back as history.
        assertEquals("", holes())
        val arrival = start + 102 * minute + 4_000L + step
        val second = emit(102, arrival, step)!!
        // The anchor moves by the step: the record keeps its 4 s delivery lag.
        assertEquals(start + 102 * minute + step, long(second, "sampleMs"))
        assertTrue(bool(second, "publishCurrent"))
        assertTrue(bool(second, "persist"))
        assertEquals(start + step, get("streamStartTimeMs"))
        // History dates on the new clock too, once two notifies show the moved anchor carries no
        // lag. The record the step held is not read back: the moved anchor can still carry the
        // lag of the record that seeded it.
        assertEquals(0L, invoke("resolveSampleTimeMs", reading(100), false, 0L))
        emit(103, start + 103 * minute + 4_000L + step, step, notify = true)
        emit(104, start + 104 * minute + 4_000L + step, step, notify = true)
        assertEquals(start + step + 100 * minute, invoke("resolveSampleTimeMs", reading(100), false, 0L))
        // The probation over, the next notify sets the anchor's phase at its arrival.
        emit(105, start + 105 * minute + 4_000L + step, step, notify = true)
        assertEquals(start + step + 4_000L + 100 * minute, invoke("resolveSampleTimeMs", reading(100), false, 0L))
        assertEquals("", holes())
    }

    @Test
    fun historyAfterAStepFromALateLiveSeedWaitsForTheArrivalCorrection() {
        // A sensor with no confirmed start, two days in; it started 30 s into a minute, so a
        // notify's start lies a minute below an anchor 45 s late.
        val trueStart = (System.currentTimeMillis() / minute - 2_880) * minute + 30_000L
        set("materials", OttaiRegistry.DeviceMaterials("", "x", "", 0L, "E1.1.4", 0))
        // A poll read 45 s after its record seeded the anchor at its arrival ('live': no lag noted).
        anchoredAt(lastDataNo = 2_800, startMs = trueStart + 45_000L)
        val step = 3_600_000L
        // Network time steps the clock; 2801 is held, 2802 lost, 2803 confirms.
        emit(2_801, trueStart + 2_801 * minute + 4_000L + step, step, notify = true)
        emit(2_803, trueStart + 2_803 * minute + 4_000L + step, step, notify = true)
        assertEquals(trueStart + step + 45_000L, get("streamStartTimeMs"))
        // Dated now, 2802 would land in 2803's minute: it waits, and the start is not confirmed.
        assertTrue(invoke("historyAwaitsArrivalCheck") as Boolean)
        assertEquals(0L, invoke("resolveSampleTimeMs", reading(2_802), false, 0L))
        assertEquals(0L, (get("materials") as OttaiRegistry.DeviceMaterials).activeTimeMs)
        // The next notify takes the delay back and confirms the start; the one after agrees, and
        // history is dated again.
        emit(2_804, trueStart + 2_804 * minute + 4_000L + step, step, notify = true)
        assertEquals(trueStart + step + 4_000L, get("streamStartTimeMs"))
        assertEquals(trueStart + step + 4_000L, (get("materials") as OttaiRegistry.DeviceMaterials).activeTimeMs)
        emit(2_805, trueStart + 2_805 * minute + 4_000L + step, step, notify = true)
        assertFalse(invoke("historyAwaitsArrivalCheck") as Boolean)
        assertEquals(trueStart + step + 4_000L + 2_802 * minute, invoke("resolveSampleTimeMs", reading(2_802), false, 0L))
    }

    @Test
    fun aForwardClockStepInsideWarmupPublishesTheFirstRecordPastItInAMinuteByMinuteStream() {
        anchoredAt(lastDataNo = 3)
        val step = 3_600_000L
        // Every confirmation inside warmup is refused; none may cost the record after it.
        for (n in 4..9) assertNull(emit(n, start + n * minute + 4_000L + step, step))
        val first = emit(10, start + 10 * minute + 4_000L + step, step)!!
        assertTrue(bool(first, "publishCurrent"))
        assertTrue(bool(first, "persist"))
        assertEquals(start + step, get("streamStartTimeMs"))
    }

    @Test
    fun liveIsPublishedAgainRightAfterABackwardClockStep() {
        anchoredAt(lastDataNo = 100)
        assertTrue(bool(emit(101, start + 101 * minute + 4_000L)!!, "publishCurrent"))
        val step = -3_600_000L
        val arrival = start + 102 * minute + 4_000L + step
        val first = emit(102, arrival, step)!!
        // Dated where the step puts it, not at its arrival.
        assertEquals(start + 102 * minute + step, long(first, "sampleMs"))
        assertTrue(bool(first, "publishCurrent"))
        assertTrue(bool(first, "persist"))
        val next = start + 103 * minute + 4_000L + step
        emit(103, next, step)
        assertEquals(start + step, get("streamStartTimeMs"))
    }

    @Test
    fun aForwardClockStepInsideWarmupDoesNotSkipIt() {
        anchoredAt(lastDataNo = 3)
        val step = 3_600_000L
        assertNull(emit(4, start + 4 * minute + 4_000L + step, step))
        // The second counter confirms the step, but the record is refused for warmup: the anchor
        // stays where it was.
        assertNull(emit(5, start + 5 * minute + 4_000L + step, step))
        assertEquals(start, get("streamStartTimeMs"))
        // A warmup minute read later as history is still refused.
        val missed = reading(6)
        assertNull(invoke("emitReading", missed, false, 0L, listOf(missed), 0, false))
        // Warmup ends where it would have without the step, and the first record past it moves
        // the anchor.
        assertNull(emit(9, start + 9 * minute + 4_000L + step, step))
        assertTrue(bool(emit(10, start + 10 * minute + 4_000L + step, step)!!, "publishCurrent"))
        assertEquals(start + step, get("streamStartTimeMs"))
    }

    @Test
    fun warmupIsWithheldAfterARestartThatFollowsAForwardClockStep() = restartInsideWarmupAfter(3_600_000L)

    @Test
    fun warmupEndsOnTimeAfterARestartThatFollowsABackwardClockStep() = restartInsideWarmupAfter(-3_600_000L)

    private fun restartInsideWarmupAfter(step: Long) {
        anchoredAt(lastDataNo = 3)
        assertNull(emit(4, start + 4 * minute + 4_000L + step, step))
        assertNull(emit(5, start + 5 * minute + 4_000L + step, step))
        // The process restarts; only the persisted start comes back.
        field(SuperGattCallback::class.java, "stop").setBoolean(manager, true)
        manager.close()
        manager = OttaiBleManager("70D07EDCB416", 0L)
        set("materials", OttaiRegistry.DeviceMaterials("", "x", "", start, "E1.1.4", 0))
        assertNull(emit(6, start + 6 * minute + 4_000L + step, step))
        for (n in 0..9) {
            val missed = reading(n)
            assertNull("replayed dataNo=$n", invoke("emitReading", missed, false, 0L, listOf(missed), 0, false))
        }
        assertTrue(bool(emit(10, start + 10 * minute + 4_000L + step, step)!!, "publishCurrent"))
    }

    @Test
    fun aStartFromTheCloudIsNotMovedByTheCorrectionOfAWrongClock() {
        // A two-day-old sensor whose start came from the cloud; the phone booted 30 days behind.
        val behind = 30L * 24 * 60 * minute
        anchoredAt(lastDataNo = 2880, startMs = start - behind, clockOffsetMs = clock - behind)
        // One record off the anchor proves nothing: neither shown nor stored at its old date.
        val first = emit(2881, start + 2881 * minute + 4_000L)!!
        assertFalse(bool(first, "publishCurrent"))
        assertFalse(bool(first, "persist"))
        val resumed = emit(2882, start + 2882 * minute + 4_000L)!!
        assertEquals(start + 2882 * minute, long(resumed, "sampleMs"))
        assertTrue(bool(resumed, "publishCurrent"))
        // 2881, held by the step, is not read back (see liveResumesAfterAForwardClockStepOnceTwoCountersAgree).
        assertEquals("", holes())
    }

    @Test
    fun aStepRightAfterTheAnchorIsSeededIsStillMeasured() {
        // The phone booted on a wrong clock, and network time came in before the second record.
        emit(100, start + 100 * minute + 4_000L)
        assertEquals(start, get("streamStartTimeMs"))
        val step = 3_600_000L
        emit(101, start + 101 * minute + 4_000L + step, step)
        val arrival = start + 102 * minute + 4_000L + step
        assertTrue(bool(emit(102, arrival, step)!!, "publishCurrent"))
        // The seed dated 100 at its monitor time, 4 s before it arrived: the step is measured from there.
        assertEquals(arrival - 102 * minute, get("streamStartTimeMs"))
    }

    @Test
    fun aStalledBurstAfterASmallStepMovesTheAnchorByTheStepAlone() {
        anchoredAt(lastDataNo = 100)
        val step = 40_000L
        emit(101, start + 101 * minute + 4_000L + step, step) // 44 s off: still on the anchor
        // Then the callback thread stalls; two frames, 210 s and 150 s late, come in together.
        val stalled = start + 102 * minute + 250_000L
        emit(102, stalled, step)
        val late = emit(103, stalled + 5L, step)!!
        assertEquals(start + step, get("streamStartTimeMs"))
        assertEquals(start + 103 * minute + step, long(late, "sampleMs"))
        // The 150 s the stall added is not taken for clock: a later stall with no step stays put.
        emit(107, start + 107 * minute + 4_000L + step, step)
        val again = start + 108 * minute + 245_000L + step
        emit(108, again, step)
        emit(109, again + 5L, step)
        assertEquals(start + step, get("streamStartTimeMs"))
        // Nor is it taken for clock when the next step comes.
        val second = step + 3_600_000L
        emit(113, start + 113 * minute + 4_000L + second, second)
        emit(114, start + 114 * minute + 4_000L + second, second)
        assertEquals(start + second, get("streamStartTimeMs"))
    }

    @Test
    fun recordsDeliveredLateInOneBurstKeepTheirAnchorDates() {
        anchoredAt(lastDataNo = 100)
        // The callback thread stalled five minutes with the link up; the wall clock did not move.
        val late = start + 106 * minute + 4_000L
        emit(101, late)
        val second = emit(102, late + 5L)!!
        assertEquals(start, get("streamStartTimeMs"))
        assertEquals(start + 102 * minute, long(second, "sampleMs"))
        assertFalse(bool(second, "publishCurrent"))
        assertFalse(bool(second, "persist"))
        // Not stored live, both are read back as history at those dates.
        assertEquals(hole(101, 102) + ", " + hole(102, 103), holes())
    }

    @Test
    fun aLateFrameOfSeveralRecordsLeavesItsOlderOnesToTheLiveGap() {
        anchoredAt(lastDataNo = 100)
        val late = start + 106 * minute + 4_000L
        ShadowSystemClock.advanceBy(Duration.ofMillis(late - clock - SystemClock.elapsedRealtime()))
        val frame = (101..103).map(::reading)
        for ((index, r) in frame.withIndex()) invoke("emitReading", r, true, late, frame, index, false)
        // The payload's live gap ledgers 101 and 102; the frame itself adds only its newest.
        assertEquals(hole(103, 104), holes())
    }

    @Test
    fun theNewestFrameOfABurstAfterAStepBackIsPublished() {
        anchoredAt(lastDataNo = 100)
        emit(101, start + 101 * minute + 4_000L)
        val step = -3_600_000L
        // 102 comes 70 s late, 103 with it, 10 s after its time.
        val burst = start + 102 * minute + 70_000L + step
        assertEquals(start + 102 * minute + step, long(emit(102, burst, step)!!, "sampleMs"))
        val newest = emit(103, burst + 5L, step)!!
        assertEquals(start + 103 * minute + step, long(newest, "sampleMs"))
        assertTrue(bool(newest, "publishCurrent"))
        assertEquals(start + step, get("streamStartTimeMs"))
    }

    @Test
    fun aStepAfterTheArrivalCorrectionIsMeasuredFromTheCorrectedAnchor() {
        emit(100, start + 100 * minute + 4_000L)
        assertEquals(start, get("streamStartTimeMs"))
        // Set back 62 s: frames now come before the anchor, and it is corrected 58 s down.
        val back = -62_000L
        emit(101, start + 101 * minute + 4_000L + back, back)
        emit(102, start + 102 * minute + 4_000L + back, back)
        assertEquals(start - 58_000L, get("streamStartTimeMs"))
        // Then an hour forward, with frames 5 s slower than before.
        val step = back + 3_600_000L
        emit(103, start + 103 * minute + 9_000L + step, step)
        assertTrue(bool(emit(104, start + 104 * minute + 9_000L + step, step)!!, "publishCurrent"))
        assertEquals(start - 58_000L + 3_600_000L, get("streamStartTimeMs"))
    }

    @Test
    fun aStepAfterAnAnchorFromTheSensorClockIsMeasuredFromWhereTheAnchorDatedIt() {
        // The phone ran 96 s fast: the sensor's own time seeds the anchor 100 s before arrival.
        emit(100, start + 100 * minute + 100_000L)
        assertEquals(start, get("streamStartTimeMs"))
        // Network time sets the phone right, then the clock goes an hour forward.
        val fixed = -96_000L
        emit(101, start + 101 * minute + 4_000L, fixed)
        val step = fixed + 3_600_000L
        emit(102, start + 102 * minute + 4_000L + 3_600_000L, step)
        val arrival = start + 103 * minute + 4_000L + 3_600_000L
        assertTrue(bool(emit(103, arrival, step)!!, "publishCurrent"))
        assertEquals(arrival - 103 * minute, get("streamStartTimeMs"))
    }

    @Test
    fun historyAfterAStepFromALateSeedWaitsForTheArrivalCorrection() {
        // The first live frame was a poll read 64 s after its record: the sensor's time seeds it.
        // (A notify's start then lies a minute earlier, so only the arrival correction can fix it.)
        emit(100, start + 100 * minute + 64_000L)
        emit(101, start + 101 * minute + 4_000L)
        val step = 3_600_000L
        emit(102, start + 102 * minute + 4_000L + step, step)
        emit(103, start + 103 * minute + 4_000L + step, step)
        // Moved with the seed's lag: dated now, a history record would land in the next one's minute.
        assertEquals(start + step + 64_000L, get("streamStartTimeMs"))
        assertTrue(invoke("historyAwaitsArrivalCheck") as Boolean)
        assertEquals(0L, invoke("resolveSampleTimeMs", reading(90), false, 0L))
        // The next notify takes the lag back; the one after it agrees, and history is dated again.
        emit(104, start + 104 * minute + 4_000L + step, step, notify = true)
        assertEquals(start + step + 4_000L, get("streamStartTimeMs"))
        assertTrue(invoke("historyAwaitsArrivalCheck") as Boolean)
        emit(105, start + 105 * minute + 4_000L + step, step, notify = true)
        assertFalse(invoke("historyAwaitsArrivalCheck") as Boolean)
        assertEquals(start + step + 4_000L + 90 * minute, invoke("resolveSampleTimeMs", reading(90), false, 0L))
    }

    @Test
    fun historyAfterAStepFromASeedOnAWrongClockWaitsOnlyForTwoNotifies() {
        // The phone ran 96 s fast when the sensor's own time seeded the anchor; network time fixed it.
        emit(100, start + 100 * minute + 100_000L)
        emit(101, start + 101 * minute + 4_000L, -96_000L)
        val step = 3_504_000L
        emit(102, start + 102 * minute + 4_000L + 3_600_000L, step)
        val arrival = start + 103 * minute + 4_000L + 3_600_000L
        emit(103, arrival, step, notify = true)
        assertEquals(arrival - 103 * minute, get("streamStartTimeMs"))
        // Read again, the confirming record shows nothing new.
        emit(103, arrival + 30L, step, notify = true)
        assertTrue(invoke("historyAwaitsArrivalCheck") as Boolean)
        // The anchor was right: the confirming notify and the next one agree with it, and end the wait.
        emit(104, start + 104 * minute + 4_000L + 3_600_000L, step, notify = true)
        assertEquals(arrival - 103 * minute, get("streamStartTimeMs"))
        assertFalse(invoke("historyAwaitsArrivalCheck") as Boolean)
    }

    @Test
    fun aReReadALatePollOrANotifyAfterAGapDoNotEndTheProbation() {
        // Seeded by a poll read 64 s late, so a notify's start lies in the next minute down.
        emit(100, start + 100 * minute + 64_000L)
        emit(101, start + 101 * minute + 4_000L)
        val step = 3_600_000L
        emit(102, start + 102 * minute + 4_000L + step, step)
        val confirming = start + 103 * minute + 4_000L + step
        emit(103, confirming, step)
        assertEquals(start + step + 64_000L, get("streamStartTimeMs"))
        assertTrue(invoke("historyAwaitsArrivalCheck") as Boolean)
        // The confirming record again, by its notify.
        emit(103, confirming + 30L, step, notify = true)
        // The next record polled more than a minute late.
        emit(104, start + 104 * minute + 70_000L + step, step)
        // After four minutes without the link, a notify with nothing to pair with.
        emit(108, start + 108 * minute + 4_000L + step, step, notify = true)
        assertEquals(start + step + 64_000L, get("streamStartTimeMs"))
        assertTrue(invoke("historyAwaitsArrivalCheck") as Boolean)
        assertEquals(0L, invoke("resolveSampleTimeMs", reading(90), false, 0L))
        // The next notify pairs with it and takes the lag back; the one after agrees.
        emit(109, start + 109 * minute + 4_000L + step, step, notify = true)
        assertEquals(start + step + 4_000L, get("streamStartTimeMs"))
        assertTrue(invoke("historyAwaitsArrivalCheck") as Boolean)
        emit(110, start + 110 * minute + 4_000L + step, step, notify = true)
        assertFalse(invoke("historyAwaitsArrivalCheck") as Boolean)
    }

    @Test
    fun aProbationWithoutNotifiesLapsesAfterTenFrames() {
        emit(100, start + 100 * minute + 64_000L)
        emit(101, start + 101 * minute + 4_000L)
        val step = 3_600_000L
        emit(102, start + 102 * minute + 4_000L + step, step)
        emit(103, start + 103 * minute + 4_000L + step, step)
        // Only polls, each a little later than the anchor dates it: none shows the anchor's lag.
        for (n in 104..111) emit(n, start + n * minute + 70_000L + step, step)
        assertTrue(invoke("historyAwaitsArrivalCheck") as Boolean)
        emit(112, start + 112 * minute + 70_000L + step, step)
        assertFalse(invoke("historyAwaitsArrivalCheck") as Boolean)
    }

    @Test
    fun aStalledBurstAfterALateSeedAndAStepEndsOnTheOnTimeRecords() {
        // The first live frame was a poll read 55 s after its record: the sensor's time seeds it.
        emit(100, start + 100 * minute + 55_000L)
        assertEquals(start, get("streamStartTimeMs"))
        emit(101, start + 101 * minute + 4_000L)
        // An hour forward, then 102 and 103 come together, 160 s and 100 s late.
        val step = 3_600_000L
        val burst = start + 102 * minute + 160_000L + step
        emit(102, burst, step)
        emit(103, burst + 5L, step)
        // Moved by the step as measured from the seed, not by the burst's delay.
        assertEquals(start + step + 55_000L, get("streamStartTimeMs"))
        // The arrival correction then takes the seed's delay back.
        emit(105, start + 105 * minute + 4_000L + step, step)
        val arrival = start + 106 * minute + 4_000L + step
        assertTrue(bool(emit(106, arrival, step)!!, "publishCurrent"))
        assertEquals(arrival - 106 * minute, get("streamStartTimeMs"))
    }

    @Test
    fun aConfirmingFrameStalledPastTheWindowDoesNotKeepTheSeedLagInTheMovedAnchor() {
        // A poll read 110 s after its record seeds the anchor at the sensor's time.
        emit(100, start + 100 * minute + 110_000L)
        // An hour forward, then a stall: 101 and 102 come together, 300 s and 240 s late.
        val step = 3_600_000L
        val burst = start + 101 * minute + 300_000L + step
        emit(101, burst, step)
        val stale = emit(102, burst + 5L, step)!!
        assertFalse(bool(stale, "publishCurrent"))
        assertFalse(bool(stale, "persist"))
        assertEquals(start + step + 110_000L, get("streamStartTimeMs"))
        // The stalled delivery of the frame that confirmed the step bounds nothing: the records
        // that come on time take the seed's delay back.
        emit(107, start + 107 * minute + 4_000L + step, step)
        val arrival = start + 108 * minute + 4_000L + step
        emit(108, arrival, step)
        assertEquals(arrival - 108 * minute, get("streamStartTimeMs"))
    }

    @Test
    fun finishingTheHistoryWaitCannotMakeStaleLiveDataCurrent() {
        emit(100, start + 100 * minute + 110_000L)
        val step = 3_600_000L
        for (n in 101..103) emit(n, start + n * minute + step + 120_000L, step, notify = true)
        assertFalse(invoke("historyAwaitsArrivalCheck") as Boolean)
        val stale = emit(104, start + 104 * minute + step + 240_000L, step)!!
        assertFalse(bool(stale, "publishCurrent"))
        assertFalse(bool(stale, "persist"))
    }

    @Test
    fun aConfirmingFrameStalledLessThanTheSeedLagPastTheMovedAnchorDoesNotKeepIt() {
        emit(100, start + 100 * minute + 110_000L)
        // The confirming 102 comes 130 s late: only 20 s after the moved anchor, itself 110 s late, dates it.
        val step = 3_600_000L
        val burst = start + 101 * minute + 190_000L + step
        emit(101, burst, step)
        emit(102, burst + 5L, step)
        assertEquals(start + step + 110_000L, get("streamStartTimeMs"))
        emit(105, start + 105 * minute + 4_000L + step, step)
        val arrival = start + 106 * minute + 4_000L + step
        emit(106, arrival, step)
        assertEquals(arrival - 106 * minute, get("streamStartTimeMs"))
    }

    @Test
    fun aFrameStalledOnTheProbationDoesNotNarrowTheCorrection() {
        emit(100, start + 100 * minute + 110_000L)
        // Network time nudges the clock 30 s back: followed, so the step below carries it too.
        val nudge = -30_000L
        emit(102, start + 102 * minute + 4_000L + nudge, nudge)
        val step = nudge + 3_600_000L
        emit(103, start + 103 * minute + 4_000L + step, step)
        emit(104, start + 104 * minute + 4_000L + step, step)
        // The moved anchor is 140 s late; 105 then comes alone, 210 s late.
        emit(105, start + 105 * minute + 210_000L + step, step)
        emit(109, start + 109 * minute + 4_000L + step, step)
        val arrival = start + 110 * minute + 4_000L + step
        emit(110, arrival, step)
        assertEquals(arrival - 110 * minute, get("streamStartTimeMs"))
    }

    @Test
    fun aNotifyStalledOnTheProbationSetsNoPhase() {
        // A poll read 80 s late seeds the anchor; no notify has set its phase yet.
        emit(100, start + 100 * minute + 80_000L)
        val step = 3_600_000L
        emit(102, start + 102 * minute + 4_000L + step, step)
        emit(103, start + 103 * minute + 4_000L + step, step)
        // A notify 75 s late lands in the moved anchor's minute; on time, it would set the phase.
        emit(104, start + 104 * minute + 75_000L + step, step, notify = true)
        emit(106, start + 106 * minute + 4_000L + step, step, notify = true)
        val arrival = start + 107 * minute + 4_000L + step
        emit(107, arrival, step, notify = true)
        assertEquals(arrival - 107 * minute, get("streamStartTimeMs"))
    }

    @Test
    fun twoNotifiesOfOneStalledBurstDoNotEndTheProbation() {
        // A live frame's arrival seeded the anchor 45 s late (no lag noted); its phase is known.
        anchoredAt(lastDataNo = 100, startMs = start + 45_000L)
        set("streamNotifyPhaseKnown", true)
        val step = 3_600_000L
        emit(101, start + 101 * minute + 4_000L + step, step, notify = true)
        emit(102, start + 102 * minute + 4_000L + step, step, notify = true)
        assertEquals(start + step + 45_000L, get("streamStartTimeMs"))
        // A callback stall: 103 and 104 come together, 110 s and 50 s late. Both came no earlier
        // than the anchor dates them, but one burst is one piece of evidence.
        val burst = start + 103 * minute + 110_000L + step
        emit(103, burst, step, notify = true)
        emit(104, burst + 5L, step, notify = true)
        assertTrue(invoke("historyAwaitsArrivalCheck") as Boolean)
        // On-time notifies correct the anchor, and one of them ends the wait.
        emit(106, start + 106 * minute + 4_000L + step, step, notify = true)
        val arrival = start + 107 * minute + 4_000L + step
        emit(107, arrival, step, notify = true)
        assertEquals(arrival - 107 * minute, get("streamStartTimeMs"))
        assertFalse(invoke("historyAwaitsArrivalCheck") as Boolean)
    }

    @Test
    fun aLateNotifyThatConfirmsAStepDoesNotSetTheMovedAnchorsPhase() {
        emit(100, start + 100 * minute + 110_000L)
        val step = 3_600_000L
        // The stalled burst is pushed notifies, 175 s and 115 s late: the second lands in the
        // moved anchor's minute but says nothing about its phase.
        val burst = start + 101 * minute + 175_000L + step
        emit(101, burst, step, notify = true)
        emit(102, burst + 5L, step, notify = true)
        assertEquals(start + step + 110_000L, get("streamStartTimeMs"))
        emit(105, start + 105 * minute + 4_000L + step, step, notify = true)
        val arrival = start + 106 * minute + 4_000L + step
        emit(106, arrival, step, notify = true)
        assertEquals(arrival - 106 * minute, get("streamStartTimeMs"))
    }

    @Test
    fun aFirstFrameStalledPastTheWindowAfterAStepBackIsNotPublishedAsCurrent() {
        anchoredAt(lastDataNo = 100)
        emit(101, start + 101 * minute + 4_000L)
        val step = -3_600_000L
        // 102 comes 200 s late, 103 with it, 140 s late.
        val burst = start + 102 * minute + 200_000L + step
        val stale = emit(102, burst, step)!!
        assertEquals(start + 102 * minute + step, long(stale, "sampleMs"))
        assertFalse(bool(stale, "publishCurrent"))
        val newest = emit(103, burst + 5L, step)!!
        assertEquals(start + 103 * minute + step, long(newest, "sampleMs"))
        assertTrue(bool(newest, "publishCurrent"))
    }

    @Test
    fun aCounterOneAheadThatEndsTheArrivalCorrectionDoesNotDateALaterStepEarly() {
        emit(100, start + 100 * minute + 4_000L)
        val back = -62_000L
        emit(101, start + 101 * minute + 4_000L + back, back)
        // The real 102 carries 103; with 101 it still corrects the anchor 58 s down.
        emit(103, start + 102 * minute + 4_000L + back, back)
        assertEquals(start - 58_000L, get("streamStartTimeMs"))
        val step = back + 3_600_000L
        emit(104, start + 104 * minute + 4_000L + step, step)
        emit(105, start + 105 * minute + 4_000L + step, step)
        assertEquals(start - 58_000L + 3_600_000L, get("streamStartTimeMs"))
    }

    @Test
    fun aStalledBurstAfterALatePollSeedWithNoStepDoesNotMoveTheAnchor() {
        // The phone clock is right; the first live frame was a poll read 100 s after its record.
        emit(100, start + 100 * minute + 100_000L)
        assertEquals(start, get("streamStartTimeMs"))
        emit(102, start + 102 * minute + 4_000L)
        val stalled = start + 103 * minute + 250_000L
        emit(103, stalled)
        emit(104, stalled + 5L)
        assertEquals(start, get("streamStartTimeMs"))
    }

    @Test
    fun aSeedPolledLateIsTakenBackAfterAStepOnceRecordsComeOnTime() {
        // The first live frame was a poll read 110 s after its record: the sensor's time seeds it.
        emit(100, start + 100 * minute + 110_000L)
        assertEquals(start, get("streamStartTimeMs"))
        emit(102, start + 102 * minute + 4_000L)
        val step = 3_600_000L
        emit(103, start + 103 * minute + 4_000L + step, step)
        emit(104, start + 104 * minute + 4_000L + step, step)
        // Moved by the step as measured from the seed, the seed's delay with it.
        assertEquals(start + step + 110_000L, get("streamStartTimeMs"))
        // Two records on time take all of that delay back, not just one record's worth.
        emit(105, start + 105 * minute + 4_000L + step, step)
        emit(106, start + 106 * minute + 4_000L + step, step)
        assertEquals(start + step + 4_000L, get("streamStartTimeMs"))
        // A record delivered 200 s late is then not passed off as current.
        assertFalse(bool(emit(107, start + 107 * minute + 200_000L + step, step)!!, "publishCurrent"))
    }

    private fun holes() = (get("historyHoles") as Collection<*>).joinToString()
    private fun hole(start: Int, endExclusive: Int) = "HistoryHole(start=$start, endExclusive=$endExclusive, attempts=0)"

    private fun anchoredAt(lastDataNo: Int, startMs: Long = start, clockOffsetMs: Long = clock) {
        set("streamStartTimeMs", startMs)
        set("streamStartReliable", true)
        set("lastDataNo", lastDataNo)
        (get("clockStepReanchor") as OttaiClockStep.Reanchor).noteAnchorClock(clockOffsetMs)
    }

    /** [stepMs]: how far the wall clock was stepped; elapsedRealtime keeps pace with it otherwise. */
    private fun emit(n: Int, arrival: Long, stepMs: Long = 0L, notify: Boolean = false): Any? {
        val advanceMs = arrival - stepMs - clock - SystemClock.elapsedRealtime()
        assertTrue("elapsedRealtime cannot go back", advanceMs >= 0L)
        ShadowSystemClock.advanceBy(Duration.ofMillis(advanceMs))
        val r = reading(n)
        return invoke("emitReading", r, true, arrival, listOf(r), 0, notify)
    }

    private fun reading(n: Int) = OttaiReading(
        OttaiRecord(n, 0, n * 60, 13_411, 33.8, ByteArray(12)), 7.2, start + n * minute, true,
    )

    private fun long(emitted: Any, name: String) = emitted.javaClass.getDeclaredField(name).apply { isAccessible = true }.getLong(emitted)
    private fun bool(emitted: Any, name: String) = emitted.javaClass.getDeclaredField(name).apply { isAccessible = true }.getBoolean(emitted)
    private fun field(type: Class<*>, name: String) = type.getDeclaredField(name).apply { isAccessible = true }
    // Trailing parameters the caller leaves out (optional callbacks) are passed as null.
    private fun invoke(name: String, vararg args: Any): Any? {
        val method = OttaiBleManager::class.java.declaredMethods.single { it.name == name }.apply { isAccessible = true }
        return method.invoke(manager, *args, *arrayOfNulls<Any>(method.parameterCount - args.size))
    }
    private fun set(name: String, value: Any) = field(OttaiBleManager::class.java, name).set(manager, value)
    private fun get(name: String): Any? = field(OttaiBleManager::class.java, name).get(manager)
}
