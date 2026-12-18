# ROC gate for journal-derived calibration points — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A journal-derived calibration point whose sensor lane was moving faster than 1.0 mg/dL/min at the finger-stick moment is inserted disabled, so a lag-contaminated pair cannot steer the fit immediately.

**Architecture:** Pure policy change inside `JournalCalibrationPolicy.plan` (src/mobile, already the sole owner of journal→point pairing). A least-squares slope over the stored readings within ±15 min of the entry decides whether the new row lands `isEnabled=false`. No Room schema change, no UI change, no `CalibrationMath` change; the existing re-pair merge (user's on/off wins) is left untouched and pins the gate to first-insert only.

**Tech Stack:** Kotlin, JUnit4 (`Common/src/testMobile`), Gradle flavoured unit tests.

**Spec:** `docs/superpowers/specs/2026-12-18-journal-roc-gate-design.md`

## Global Constraints

- Threshold constant: `ROC_GATE_THRESHOLD_MGDL_PER_MIN = 1.0f`; slope window: `ROC_WINDOW_MS = 15L * 60_000L` (both public on `JournalCalibrationPolicy`, pinned by tests).
- The slope is computed on the same lane the point pairs against: `autoValue` when finite and > 0, else `rawValue` when finite and > 0; readings with neither lane are skipped.
- Display unit is mmol ⇒ convert slope with the existing `MGDL_PER_MMOL = 18.0182f` before comparing to the mg/dL threshold.
- < 2 usable readings inside the window ⇒ slope is unknown ⇒ point is allowed (gate must not fire on evidence it does not have).
- The gate sets `isEnabled` only on the **insert** path. The existing merge (`row.copy(id = current.id, isEnabled = current.isEnabled)`) already keeps a re-pair from overriding the stored toggle — do not weaken it.
- Manual calibrations (`journalEntryId == null`) are never gated.
- No comments in code beyond KDoc in the style the file already uses.

## Review Focus

- **mmol display unit:** a mmol user's fast rise (~0.11 mmol/L/min ≈ 2 mg/dL/min) must trip a threshold written in mg/dL — without conversion the gate is dead for mmol users. Pinned by `gatesOnFastRiseMeasuredInMmolHistory`.
- **Sparse window:** a lone reading near the entry must not produce a slope the gate can use; disabling every point near a history gap would be worse than the lag error. Pinned by `allowsAPointWhenTheSlopeWindowHasTooFewReadings`.
- **Raw-fallback lane sources:** a source with no usable auto lane must still be gated via `rawValue`, matching the pairing fallback. Pinned by `gatesOnAFastRiseInTheRawLaneWhenAutoIsUnavailable`.
- **User's toggle wins on re-pair:** an existing enabled row re-paired against fast-moving history must stay enabled; the gate never retro-disables. Pinned by `anEnabledRowKeepsItsUsersToggleWhenARePairWouldGateIt`.
- **One-sided window near `now`:** history may stop at `now`, leaving the ±15 min window populated only before the entry; ≥2 one-sided readings are still evidence and the gate must still fire. Pinned by `gatesWhenTheWindowHasReadingsOnlyBeforeTheEntry`.

---

### Task 1: ROC gate in `JournalCalibrationPolicy`

**Files:**
- Modify: `Common/src/mobile/java/tk/glucodata/data/calibration/JournalCalibrationPolicy.kt`
- Test: `Common/src/testMobile/java/tk/glucodata/data/calibration/JournalCalibrationPolicyTests.kt`

**Interfaces:**
- Consumes: `JournalCalibrationPolicy.SensorLanes(timestamp, autoValue, rawValue)`; `MGDL_PER_MMOL`; the existing `plan(...)` signature — unchanged.
- Produces: `JournalCalibrationPolicy.ROC_WINDOW_MS: Long`, `JournalCalibrationPolicy.ROC_GATE_THRESHOLD_MGDL_PER_MIN: Float`, and `internal fun JournalCalibrationPolicy.slopeMgdlPerMinute(orderedHistory: List<SensorLanes>, timestamp: Long, isMmol: Boolean): Float?` (null ⇒ unknown). Nothing outside the policy object calls them.

- [ ] **Step 1: Write the failing tests** — add to `JournalCalibrationPolicyTests.kt` (reuse its `entry`, `minutesAgo`, `plan` helpers):

```kotlin
/** History rising [riseMgdlPerMin] mg/dL/min, a reading every 5 minutes for 60 min. */
private fun risingHistory(riseMgdlPerMin: Float) =
    (0..12).map { step ->
        val minutes = step * 5L
        JournalCalibrationPolicy.SensorLanes(
            timestamp = minutesAgo(minutes),
            autoValue = 100f + riseMgdlPerMin * (60f - minutes),
            rawValue = 96f + riseMgdlPerMin * (60f - minutes),
        )
    }

@Test
fun gatesAJournalPointTakenOnAFastRise() {
    val result = plan(
        entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 150f)),
        history = risingHistory(2f),
    )
    assertEquals(1, result.inserts.size)
    assertFalse(result.inserts.single().isEnabled)
}

@Test
fun gatesAJournalPointTakenOnAFastFall() {
    val result = plan(
        entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 80f)),
        history = risingHistory(-2f),
    )
    assertFalse(result.inserts.single().isEnabled)
}

@Test
fun keepsAJournalPointTakenOnFlatGlucose() {
    val result = plan(
        entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 120f)),
        history = risingHistory(0.3f),
    )
    assertTrue(result.inserts.single().isEnabled)
}

@Test
fun gatesOnFastRiseMeasuredInMmolHistory() {
    // A 2 mg/dL/min rise expressed in mmol/L: divide the values, not the rate.
    val mmolHistory = risingHistory(2f).map {
        it.copy(autoValue = it.autoValue / 18.0182f, rawValue = it.rawValue / 18.0182f)
    }
    val result = plan(
        entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 150f)),
        history = mmolHistory,
        isMmol = true,
    )
    assertFalse(result.inserts.single().isEnabled)
}

@Test
fun allowsAPointWhenTheSlopeWindowHasTooFewReadings() {
    val sparse = listOf(
        JournalCalibrationPolicy.SensorLanes(minutesAgo(10), 100f, 96f),
        JournalCalibrationPolicy.SensorLanes(minutesAgo(40), 100f, 96f),
    )
    val result = plan(
        entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 120f)),
        history = sparse,
    )
    assertTrue(result.inserts.single().isEnabled)
}

@Test
fun gatesOnAFastRiseInTheRawLaneWhenAutoIsUnavailable() {
    val rawOnly = risingHistory(2f).map {
        it.copy(autoValue = Float.NaN, rawValue = it.rawValue)
    }
    val result = plan(
        entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 150f)),
        history = rawOnly,
    )
    assertFalse(result.inserts.single().isEnabled)
}

@Test
fun anEnabledRowKeepsItsUsersToggleWhenARePairWouldGateIt() {
    val enabled = CalibrationEntity(
        id = 7,
        timestamp = minutesAgo(10),
        sensorId = sensor,
        sensorValue = 100f,
        sensorValueRaw = 96f,
        userValue = 120f,
        isEnabled = true,
        journalEntryId = 1L,
    )
    val result = plan(
        entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 150f)),
        existing = listOf(enabled),
        history = risingHistory(2f),
    )
    assertTrue(result.updates.single().isEnabled)
}

@Test
fun gatesWhenTheWindowHasReadingsOnlyBeforeTheEntry() {
    val oneSided = (0..5).map { step ->
        val minutes = 10L + step * 5L   // readings at t-35..t-10, nothing after the entry
        JournalCalibrationPolicy.SensorLanes(
            timestamp = minutesAgo(minutes),
            autoValue = 100f + 2f * (35f - minutes),
            rawValue = 96f + 2f * (35f - minutes),
        )
    }
    val result = plan(
        entries = listOf(entry(id = 1L, timestamp = minutesAgo(10), mgdl = 150f)),
        history = oneSided,
    )
    assertFalse(result.inserts.single().isEnabled)
}
```

Also assert the flat case still pairs in the existing `pairsAnEntryWithTheSensorLanesFromTheSameMoment` by adding `assertTrue(point.isEnabled)` to it.

- [ ] **Step 2: Run to verify red**

Run: `./gradlew :Common:testMobileDebugUnitTest --tests "tk.glucodata.data.calibration.JournalCalibrationPolicyTests" > /tmp/juggluco-test-run.log 2>&1; tail -40 /tmp/juggluco-test-run.log`
Expected: new tests FAIL (gate does not exist; inserts are enabled), old tests PASS.

- [ ] **Step 3: Implement the gate in `JournalCalibrationPolicy.kt`**

Add public constants `ROC_WINDOW_MS = 15L * 60_000L` and `ROC_GATE_THRESHOLD_MGDL_PER_MIN = 1.0f` with KDoc stating the rule (a pair taken while the sensor lane moves faster than this carries `lag × rate` error into the fit, so it is recorded disabled). Add:

```kotlin
/**
 * Least-squares slope of the pairing lane around [timestamp], in mg/dL per
 * minute, or null when the window holds fewer than two usable readings.
 */
internal fun slopeMgdlPerMinute(
    orderedHistory: List<SensorLanes>,
    timestamp: Long,
    isMmol: Boolean,
): Float?
```

Body: collect readings with `abs(t - timestamp) <= ROC_WINDOW_MS`; usable value = `autoValue` finite and > 0, else `rawValue` finite and > 0, else skip; return null under two points; least squares over (minutes, value); multiply by `MGDL_PER_MMOL` when `isMmol`. In `plan(...)`, after `nearestLanes` succeeds and before building the entity, compute `val gated = slopeMgdlPerMinute(...)?.let { abs(it) > ROC_GATE_THRESHOLD_MGDL_PER_MIN } == true` and pass `isEnabled = !gated` to the new `CalibrationEntity`. Do not touch the merge at `:133`.

- [ ] **Step 4: Run to verify green**

Same command as Step 2. Expected: whole `JournalCalibrationPolicyTests` class PASS.

- [ ] **Step 5: Mutation check**

Temporarily replace `abs(it) > ROC_GATE_THRESHOLD_MGDL_PER_MIN` with `false` and re-run: `gatesAJournalPointTakenOnAFastRise`, `gatesAJournalPointTakenOnAFastFall`, `gatesOnFastRiseMeasuredInMmolHistory`, `gatesOnAFastRiseInTheRawLaneWhenAutoIsUnavailable`, `gatesWhenTheWindowHasReadingsOnlyBeforeTheEntry` must go red. Restore.

- [ ] **Step 6: Run the full calibration suite (both lanes of it) and the manager policy tests**

Run: `./gradlew :Common:testMobileDebugUnitTest --tests "tk.glucodata.data.calibration.*" > /tmp/juggluco-test-run.log 2>&1; tail -40 /tmp/juggluco-test-run.log`
Expected: PASS — no sibling policy/manager test depends on gated points being enabled.

- [ ] **Step 7: Commit**

```bash
git add Common/src/mobile/java/tk/glucodata/data/calibration/JournalCalibrationPolicy.kt \
        Common/src/testMobile/java/tk/glucodata/data/calibration/JournalCalibrationPolicyTests.kt
git commit -m "Gate journal-derived calibration points on fast sensor movement (ROC > 1 mg/dL/min)"
```
