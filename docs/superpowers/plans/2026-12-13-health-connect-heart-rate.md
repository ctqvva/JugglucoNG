# Health Connect Heart Rate on the Chart — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Read heart rate (average, minimum, maximum) from Health Connect and show it on the Dashboard and Journal glucose charts in a view that the user selects: Off, Line, Strip or Tooltip only.

**Architecture:** Heart rate follows the existing steps path: an in-memory day-page cache in `ActivityChartHistory`, a refresh loop in `rememberActivityChartHistory`, a `remember…` hook in `InteractiveGlucoseChart`, and a draw function beside `drawActivityRibbon`. The selected view is a preference that `DashboardViewModel` owns and passes down. Pure logic lives in one new file with JVM tests.

**Tech Stack:** Kotlin, Jetpack Compose, `androidx.health.connect:connect-client:1.1.0`, JUnit4 (JVM, `testMobile`).

**Spec:** `docs/superpowers/specs/2026-12-13-health-connect-heart-rate-design.md`

## Global Constraints

- Phone only: all code in `Common/src/mobile`, tests in `Common/src/testMobile`. No change in `src/main` code, `src/wear` or native code.
- No storage: no Room entity, no migration, no journal entry, no schema JSON change.
- Default view is **Off**. With Off, no new permission request and no new Health Connect read.
- Heart rate never changes the glucose Y range, the glucose line, alerts or readings.
- `READ_HEART_RATE` is requested alone and is never added to `healthConnectActivityPermissions`.
- Scale 40–200 bpm, values outside are clamped. Minimum bucket 5 minutes. Tooltip reach 10 minutes. Line breaks at a gap of more than two buckets.
- Heart rate shows only where steps show (`healthConnectActivity == true`).
- New strings in `Common/src/main/res/values/strings.xml` and all 17 `values-*` beside it (be de es fr hu it mn nl pl pt pt-rBR ru so sv tr uk zh), translated.
- Composables do not read `SharedPreferences`, `Natives` or `Applic` (architecture gate).
- Commits without `Co-Authored-By` trailers. Tests: fakes, no real time, sentence-style names.

## Review Focus

1. A day with no heart rate data (watch not worn): the aggregate returns buckets with null averages. Expected: no line, no band, no tooltip row, no crash. → Task 1 test `aBucketWithoutAnAverageIsDropped`.
2. A value outside 40–200 bpm (for example 35 or 220 during a sprint). Expected: drawn at the edge, never outside the layer. → Task 1 test `valuesOutsideTheScaleAreClampedToItsEdges`.
3. Permission denied after the user selected Line. Expected: steps and workouts continue, the heart rate layer is empty, the setting subtitle says that permission is needed. → Task 3 test `heartRatePermissionIsNotPartOfTheActivityRequest` and Task 4 subtitle.
4. A short chart (collapsed card) where the strip does not fit. Expected: no strip, glucose unchanged. → Task 1 test `theStripIsNotDrawnWhenTheChartIsTooShort`.
5. A stored preference value from a future or broken build. Expected: Off. → Task 1 test `anUnknownStoredViewReadsAsOff`.

---

### Task 1: Heart rate model and pure chart logic

**Files:**
- Create: `Common/src/mobile/java/tk/glucodata/ui/HeartRateChart.kt`
- Test: `Common/src/testMobile/java/tk/glucodata/ui/HeartRateChartTests.kt`

**Interfaces:**
- Produces:
  - `enum class HeartRateChartView(val storageValue: String) { OFF("off"), LINE("line"), STRIP("strip"), TOOLTIP("tooltip"); companion object { fun fromStorage(value: String?): HeartRateChartView } }`
  - `val HeartRateChartView.draws: Boolean` (LINE or STRIP) and `val HeartRateChartView.showsTooltip: Boolean` (not OFF)
  - `data class HeartRateBucket(val start: Long, val end: Long, val avg: Int, val min: Int, val max: Int)`
  - `fun heartRateBucket(start: Long, end: Long, avg: Long?, min: Long?, max: Long?): HeartRateBucket?` — null when `avg` is null or `end <= start`; a null min or max takes the value of `avg`.
  - `fun heartRateDays(center: Long, duration: Long, now: Long): List<ActivityStepDay>` — `activityStepDays(...)` with each `bucketMinutes` raised to at least 5.
  - `const val HEART_RATE_MIN_BPM = 40`, `const val HEART_RATE_MAX_BPM = 200`
  - `fun heartRateY(bpm: Int, top: Float, height: Float): Float` — 200 maps to `top`, 40 to `top + height`, clamped.
  - `fun heartRateRuns(buckets: List<HeartRateBucket>): List<List<HeartRateBucket>>` — sorted by start; a new run starts when the gap to the previous bucket end is more than two bucket lengths.
  - `fun heartRateAt(buckets: List<HeartRateBucket>, time: Long, reachMs: Long = 10 * 60_000L): HeartRateBucket?` — the bucket that contains `time`, else the nearest bucket whose edge is within `reachMs`, else null.
  - `fun heartRateStripBounds(chartHeightPx: Float, density: Float): ClosedFloatingPointRange<Float>?` — top = `activityRibbonBottom` + 4 dp, height 28 dp; null when the bottom is more than `chartHeightPx`.

- [ ] **Step 1: Write the failing tests** in `HeartRateChartTests.kt`:
  - `anUnknownStoredViewReadsAsOff`: `fromStorage(null)`, `fromStorage("")`, `fromStorage("bars")` all `== OFF`; `fromStorage("line") == LINE`.
  - `aBucketWithoutAnAverageIsDropped`: `heartRateBucket(0, 300_000, null, 60, 90) == null`.
  - `aMissingMinimumOrMaximumTakesTheAverage`: `heartRateBucket(0, 300_000, 80, null, null) == HeartRateBucket(0, 300_000, 80, 80, 80)`.
  - `bucketsAreNeverShorterThanFiveMinutes`: for duration 1 h, every `heartRateDays(...).bucketMinutes == 5`; for 24 h, `== 15`.
  - `valuesOutsideTheScaleAreClampedToItsEdges`: `heartRateY(220, 10f, 100f) == 10f`, `heartRateY(35, 10f, 100f) == 110f`, `heartRateY(120, 0f, 160f) == 80f`.
  - `aGapOfMoreThanTwoBucketsBreaksTheLine`: 5-min buckets at 0, 5, 10 min and at 30 min → 2 runs; buckets at 0 and 15 min (gap = 2 buckets) → 1 run.
  - `theTooltipUsesTheBucketThatContainsTheTime`: bucket 0–5 min, time 2 min → that bucket.
  - `theTooltipFindsNothingFartherThanTenMinutes`: bucket 0–5 min, time 16 min → null; time 14 min → the bucket.
  - `theStripIsNotDrawnWhenTheChartIsTooShort`: density 1f, chart height 100f → null; chart height 400f → range from 108f to 136f (`activityRibbonBottom` = 104 dp).

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew :Common:testMobileDebugUnitTest --tests 'tk.glucodata.ui.HeartRateChartTests'`
Expected: COMPILE FAILED (symbols not defined).

- [ ] **Step 3: Implement the interfaces above in `HeartRateChart.kt`.**

- [ ] **Step 4: Run tests to verify they pass** (same command). Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add Common/src/mobile/java/tk/glucodata/ui/HeartRateChart.kt Common/src/testMobile/java/tk/glucodata/ui/HeartRateChartTests.kt
git commit -m "Add heart rate chart model and scale logic"
```

### Task 2: Heart rate day-page cache

**Files:**
- Create: `Common/src/mobile/java/tk/glucodata/ui/HeartRateCache.kt`
- Modify: `Common/src/mobile/java/tk/glucodata/ui/ActivityChartHistory.kt`
- Test: `Common/src/testMobile/java/tk/glucodata/ui/HeartRateCacheTests.kt`

**Interfaces:**
- Consumes: `HeartRateBucket`, `ActivityStepDay`, `ACTIVITY_HISTORY_MS`, `ACTIVITY_REFRESH_MS` (Task 1 and existing).
- Produces:
  - `internal class HeartRateCache` with the same shape as `ActivityStepCache`: `val changes: StateFlow<Map<ActivityStepDay, Page>>`, `suspend fun refresh(days, now, isCurrent = { true }, read: suspend (start: Long, end: Long, bucketMinutes: Long) -> List<HeartRateBucket>?)`, `suspend fun clear()`, `fun buckets(days, snapshot = …): List<HeartRateBucket>`. Copy the shape; do not change `ActivityStepCache` (no refactor in this PR, P5).
  - In `ActivityChartHistory`: `val heartRate = HeartRateCache()`, `val heartRateReadable = MutableStateFlow(false)`, `fun requestHeartRate(days: List<ActivityStepDay>)`, `suspend fun refreshRequestedHeartRate(now: Long, read: …)`, `suspend fun awaitNextHeartRateRefresh()`. Use a separate conflated channel from steps.

- [ ] **Step 1: Write the failing tests** — mirror `ActivityStepCacheTests`:
  - `aFreshDayIsNotReadAgainWithinTheRefreshInterval`: refresh day D at `now`, again at `now + 5_000` → reader called once for D.
  - `aFailedReadKeepsTheOldPage`: first read returns one bucket, second read (after `ACTIVITY_REFRESH_MS`) returns null → `buckets([D])` still has that bucket.
  - `daysOlderThanTheHistoryWindowAreDropped`: a page for `now - 15 days` disappears after the next refresh.
  - `requestingHeartRateDoesNotWakeTheStepsRefresh`: `requestHeartRate(days)` then `awaitNextStepRefresh()` under a fake that times out → the steps channel stays empty.

- [ ] **Step 2: Run to verify fail**: `./gradlew :Common:testMobileDebugUnitTest --tests 'tk.glucodata.ui.HeartRateCacheTests'` → COMPILE FAILED.

- [ ] **Step 3: Implement `HeartRateCache` and the `ActivityChartHistory` members.**

- [ ] **Step 4: Run to verify pass** (same command, plus `--tests 'tk.glucodata.ui.ActivityStepCacheTests'`). Expected: PASS.

- [ ] **Step 5: Commit** — `git commit -m "Cache Health Connect heart rate by day for the chart"`

### Task 3: Read heart rate from Health Connect

**Files:**
- Create: `Common/src/mobile/java/tk/glucodata/HealthConnectHeartRate.kt`
- Modify: `Common/src/mobile/AndroidManifest.xml` (add `<uses-permission android:name="android.permission.health.READ_HEART_RATE"/>` beside `READ_STEPS`)
- Modify: `Common/src/mobile/java/tk/glucodata/ui/HealthConnectActivityRibbon.kt` (`rememberActivityChartHistory`, new `rememberHealthConnectHeartRate`)
- Modify: `Common/src/mobile/java/tk/glucodata/ui/MainNavigation.kt:835` (pass the heart rate flag)
- Test: `Common/src/testMobile/java/tk/glucodata/HealthConnectHeartRateTests.kt`

**Interfaces:**
- Consumes: `HeartRateBucket`, `heartRateBucket(...)`, `heartRateDays(...)`, `ActivityChartHistory` heart rate members.
- Produces:
  - `object HealthConnectHeartRate { val readPermission: String; suspend fun isGranted(context: Context): Boolean; fun request(activity: MainActivity?) }` — `request` calls `activity?.permHealth?.request(setOf(readPermission))`; `isGranted` returns false below SDK 28 or when the SDK is not available.
  - `internal suspend fun readHeartRateBuckets(client: HealthConnectClient, start: Long, end: Long, bucketMinutes: Long): List<HeartRateBucket>` — `aggregateGroupByDuration` with `HeartRateRecord.BPM_AVG`, `BPM_MIN`, `BPM_MAX`, mapped through `heartRateBucket` and clipped to `start..end` (as `readStepBuckets`).
  - `rememberActivityChartHistory(enabled: Boolean, chartVisible: Boolean, heartRate: Boolean)` — when `heartRate` is true, it also launches `refreshChartHeartRate(context, history)`, a copy of `refreshChartSteps` that checks only `READ_HEART_RATE` and sets `heartRateReadable`.
  - `@Composable internal fun rememberHealthConnectHeartRate(enabled: Boolean, center: Long, duration: Long): List<HeartRateBucket>` — same shape as `rememberHealthConnectSteps`, with `heartRateDays`.

- [ ] **Step 1: Write the failing test** `heartRatePermissionIsNotPartOfTheActivityRequest`: `healthConnectActivityPermissions(emptySet(), supportsBackground = true).missing` does not contain `HealthConnectHeartRate.readPermission`; `HealthConnectHeartRate.readPermission == HealthPermission.getReadPermission(HeartRateRecord::class)`.

- [ ] **Step 2: Run to verify fail**: `./gradlew :Common:testMobileDebugUnitTest --tests 'tk.glucodata.HealthConnectHeartRateTests'` → COMPILE FAILED.

- [ ] **Step 3: Implement the interfaces.** In `MainNavigation`, pass `heartRate = heartRateChartView != HeartRateChartView.OFF` (collected from the view model of Task 4; until Task 4, pass `false`).

- [ ] **Step 4: Run to verify pass** (same command). Expected: PASS.

- [ ] **Step 5: Commit** — `git commit -m "Read heart rate aggregates from Health Connect for the chart"`

### Task 4: Setting, view model and strings

**Files:**
- Modify: `Common/src/mobile/java/tk/glucodata/ui/viewmodel/DashboardViewModel.kt` (beside `journalHealthConnectActivityEnabled`, around lines 509 and 1991)
- Modify: `Common/src/mobile/java/tk/glucodata/ui/journal/JournalSettingsScreen.kt` (import section, after the `journal_import_health_activity` switch, around line 380)
- Modify: `Common/src/mobile/java/tk/glucodata/ui/SettingsSearchIndex.kt` (new anchor `JOURNAL_HEART_RATE = "journal/heart-rate"` and an index entry with term "Heart rate")
- Modify: `Common/src/mobile/java/tk/glucodata/ui/MainNavigation.kt` (collect the view, replace the `false` from Task 3)
- Modify: `Common/src/main/res/values/strings.xml` and the 17 `values-*/strings.xml`

**Interfaces:**
- Consumes: `HeartRateChartView`, `HealthConnectHeartRate`.
- Produces:
  - `DashboardViewModel.heartRateChartView: StateFlow<HeartRateChartView>` — loaded from key `dashboard_chart_heart_rate_view` in `tk.glucodata_preferences` through `HeartRateChartView.fromStorage`.
  - `DashboardViewModel.setHeartRateChartView(view: HeartRateChartView)` — saves `view.storageValue`; when `view != OFF`, launches a check and calls `HealthConnectHeartRate.request(MainActivity.thisone)` if not granted.
  - `DashboardViewModel.heartRatePermissionGranted: StateFlow<Boolean>` and `fun refreshHeartRatePermission()`; the settings screen calls it when it resumes.
  - Strings: `heart_rate_chart_title` "Heart rate on chart", `heart_rate_chart_desc` "Heart rate from Health Connect", `heart_rate_chart_off` "Off", `heart_rate_chart_line` "Line", `heart_rate_chart_strip` "Strip", `heart_rate_chart_tooltip` "Tooltip", `heart_rate_chart_permission_needed` "Allow heart rate in Health Connect", `heart_rate_tooltip_value` "%1$d bpm (%2$d–%3$d)".

- [ ] **Step 1: Add the strings to all 18 files**, translated. Then run `python3 scripts/ui-guardrails.py`. Expected: no new hits.

- [ ] **Step 2: Add the view model members.**

- [ ] **Step 3: Add the settings UI.** Show a `SettingsChoice` with the four options only when `journalHealthConnectActivityEnabled` is true. Under it, show `heart_rate_chart_permission_needed` when the view is not Off and `heartRatePermissionGranted` is false.

- [ ] **Step 4: Build**: `./gradlew :Common:assembleMobileDebug -PjugglucoAbi=arm64-v8a`. Expected: BUILD SUCCESSFUL. Run `./gradlew :Common:testMobileDebugUnitTest --tests 'tk.glucodata.arch.*'`. Expected: PASS.

- [ ] **Step 5: Commit** — `git commit -m "Add the heart rate chart setting"`

### Task 5: Draw heart rate and add it to the tooltip

**Files:**
- Modify: `Common/src/mobile/java/tk/glucodata/ui/HeartRateChart.kt` (draw functions)
- Modify: `Common/src/mobile/java/tk/glucodata/ui/DashboardChart.kt` — parameter on `DashboardChartSection` (line ~843) and `InteractiveGlucoseChart` (line ~1094); data near `rememberHealthConnectSteps` (line ~1551); draw after `drawActivityRibbon` (line ~3161); tooltip row after `tooltipPeerRows` (line ~5432).
- Modify: `Common/src/mobile/java/tk/glucodata/ui/DashboardScreen.kt` (two `DashboardChartSection` calls, lines ~1885 and ~2160), `Common/src/mobile/java/tk/glucodata/ui/journal/JournalScreen.kt` (line ~245).
- Test: `Common/src/testMobile/java/tk/glucodata/ui/HeartRateChartTests.kt`

**Interfaces:**
- Consumes: Tasks 1–4.
- Produces:
  - Parameter `heartRateView: HeartRateChartView = HeartRateChartView.OFF` on `DashboardChartSection` and `InteractiveGlucoseChart`. The effective view is `OFF` when `healthConnectActivity` is false.
  - `internal fun DrawScope.drawHeartRate(runs: List<List<HeartRateBucket>>, top: Float, height: Float, viewportStart: Long, viewportEnd: Long, dataWidth: Float, color: Color, timeToX: (Long) -> Float)` — a min–max band at low alpha, then the average as a thin line, clipped to `dataWidth`. Line view: `top = 0f`, `height = chartHeight`. Strip view: `heartRateStripBounds(...)`; skip when null.
  - `internal fun heartRateTooltipValues(buckets: List<HeartRateBucket>, time: Long): Triple<Int, Int, Int>?` — `(avg, min, max)` from `heartRateAt`.

- [ ] **Step 1: Write the failing test** `theTooltipShowsAverageMinimumAndMaximum`: one bucket (0–5 min, 92, 78, 110), time 3 min → `Triple(92, 78, 110)`; time 30 min → null.

- [ ] **Step 2: Run to verify fail**: `./gradlew :Common:testMobileDebugUnitTest --tests 'tk.glucodata.ui.HeartRateChartTests'` → COMPILE FAILED.

- [ ] **Step 3: Implement** the draw function, the chart wiring and the tooltip row (a heart symbol from `tk.glucodata.ui.symbols.Symbols` if one exists, else `Icons.Default.Favorite`; text `heart_rate_tooltip_value`). Draw heart rate before the glucose line, so glucose stays on top.

- [ ] **Step 4: Run to verify pass** (same command). Expected: PASS.

- [ ] **Step 5: Commit** — `git commit -m "Draw Health Connect heart rate on the glucose chart"`

### Task 6: Full verification and device check

- [ ] **Step 1:** `./gradlew :Common:testMobileDebugUnitTest :Common:testWearDebugUnitTest` → BUILD SUCCESSFUL.
- [ ] **Step 2:** `./gradlew :Common:assembleMobileDebug :Common:assembleWearDebug` → BUILD SUCCESSFUL.
- [ ] **Step 3:** `python3 scripts/ui-guardrails.py` and `git diff --check main` → no new hits, no output.
- [ ] **Step 4:** Install the `.debug` build on the phone (`adb -s RFCW32ADW9L install -r Common/build/outputs/apk/mobile/debug/*arm64*.apk`), never over `tk.glucodata.ng`. Turn on journal and Health Connect activity, select Line, allow heart rate. Check: the line and band show where Samsung Health has data; Strip shows below the steps ribbon; Tooltip only draws nothing and the tooltip shows `92 bpm (78–110)`-style text; Off removes everything; steps still show.
- [ ] **Step 5:** Open the PR. Description: what it adds, "no behaviour change while the setting is Off", the suites and builds that ran, and the device check result.
