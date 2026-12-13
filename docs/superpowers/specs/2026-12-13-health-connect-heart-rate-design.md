# Health Connect heart rate on the glucose chart

Date: 2026-12-13. Branch: `health-connect-steps-hr`. Phone only (`src/mobile`).

## Intent

The user wears a Galaxy Watch. Samsung Health writes the heart rate from the watch to
Health Connect. xDrip reads it from there and shows heart rate beside glucose. The user
wants the same in JugglucoNG, so that they can see heart rate and glucose change at the
same time.

Steps and workouts from Health Connect are on the chart already (`HealthConnectActivityRibbon`,
`ActivityChartHistory`, `ActivityStepCache`). Heart rate is the only missing part.

## Goals

- Read heart rate from Health Connect and show it on the glucose chart of the Dashboard and
  the Journal: the same charts that show steps now. History browse shows no steps today and is
  out of scope (builder-check call).
- One setting selects the view: **Off**, **Line**, **Strip** or **Tooltip only**.
- The chart tooltip shows the heart rate at the selected time in every view except Off.

## Non-goals

- No storage. The app keeps no copy of heart rate. No Room table, no migration, no
  journal entries. Health Connect stays the only owner of the data (P4).
- No heart rate in statistics, alerts, predictions, exchange outputs or Nightscout.
- No watch work. The watch has no Health Connect.
- No change to steps, workouts or the journal import.

## Anti-goals

- Heart rate must never change the glucose Y range, the glucose line, the alerts or any
  reading. It is a separate layer with its own scale.
- A missing or denied heart rate permission must not stop steps, workouts or the glucose
  export to Health Connect.

## Approaches considered

1. **Read live from Health Connect into an in-memory cache (chosen).** The cache follows
   `ActivityStepCache`. No storage and no migration. The data is visible only while the
   chart is on the screen and only for the Health Connect history window.
2. **Store heart rate in a Room table.** This gives offline history and future use in
   statistics. It needs a migration and a maintainer review. It is too large for this need.
3. **Send heart rate from the JugglucoNG watch app.** The watch face reads the heart rate
   sensor already. This needs a phone↔watch protocol change. It is not necessary, because the
   data is in Health Connect.

The user selected approach 1. The user asked for all three views with a setting, not one
fixed view.

## Design

### Setting

- A new single-choice setting, **Heart rate on chart**: Off / Line / Strip / Tooltip only.
  Default: **Off**. With Off, the app behaves exactly as now and asks for no permission.
- Location: Journal settings, in the import section, directly below **Health Connect
  activity**. It is enabled only when that toggle is on, because the chart cache owner
  (`rememberActivityChartHistory` in `MainNavigation`) exists only then.
- Storage: `SharedPreferences` `tk.glucodata_preferences`, the same file as the activity
  toggle. The view model reads it and passes it down. Composables do not read preferences
  (architecture gate). An unknown stored value reads as Off.
- Heart rate uses the same visibility gate as steps (the `healthConnectActivity` flag): if the
  user hides the ACTIVITY type on the Dashboard or filters it out in the Journal, heart rate is
  hidden too (builder-check call).
- When `READ_HEART_RATE` is not granted and the view is not Off, the setting subtitle says that
  Health Connect permission is needed. Selecting a view again asks again. The setting does not
  change back to Off by itself (builder-check call).
- When the user selects a value other than Off and `READ_HEART_RATE` is not granted, the app
  requests only `READ_HEART_RATE` through `MainActivity.permHealth`. Do not add it to
  `healthConnectActivityPermissions`, because that set is requested again each time the
  activity toggle is set to on.

### Permission

- Add `android.permission.health.READ_HEART_RATE` to `Common/src/mobile/AndroidManifest.xml`.
- The chart reader checks only `READ_HEART_RATE` (the same per-type check as
  `activityReader`). Without it, the heart rate layer is empty and nothing else changes.

### Reading

- `aggregateGroupByDuration` with `HeartRateRecord.BPM_AVG`, `BPM_MIN` and `BPM_MAX`.
  Aggregation merges the data from all apps that write heart rate. A bucket keeps all three
  values (user decision, 2026-12-13).
- Bucket size follows the visible duration, as `activityStepDays` does for steps, but with a
  minimum bucket of 5 minutes.
- Cache: a `HeartRateCache` beside `ActivityStepCache` in `ActivityChartHistory`, with the
  same day pages, the same 14-day window, the same refresh interval and the same
  `repeatOnLifecycle(RESUMED)` loop. Read failures and time-outs return null and keep the
  old page, as the steps reader does.

### Views

- **Line:** a thin, faint line of the average in its own colour across the full plot height,
  behind the glucose line. A fainter band around it shows the minimum-to-maximum range of each
  bucket. Fixed scale 40–200 bpm (values outside are clamped). A gap of more than two
  buckets breaks the line.
- **Strip:** a narrow band (about 28 dp) with its own 40–200 bpm scale. It draws the same
  average line and minimum-to-maximum band as Line. It must not cover the
  workout chips or the steps ribbon. If the chart is too short for the band, the band is not
  drawn (the same rule as `activityRibbonBottom`).
- **Tooltip only:** no drawing.
- **Tooltip (all views except Off):** when the user selects a time on the chart, the tooltip
  adds the average bpm and the range of the bucket that contains that time, with a heart icon,
  for example `92 bpm (78–110)`. If there is
  no bucket within 10 minutes, it shows nothing.

### Strings

New strings go into `Common/src/main/res/values/strings.xml` and every `values-*` beside it,
translated, because the journal settings strings are there. Expected: the setting title, the
four option labels, a short description, a "permission needed" subtitle and the tooltip format
(`%1$d bpm (%2$d–%3$d)`).

## Testing

- JVM unit tests for the pure parts: bucket mapping from the aggregate result (all three values,
  and a bucket with no data), bucket size
  for each duration, the bpm-to-Y scale and clamp, line breaks at gaps, the nearest-bucket
  lookup for the tooltip, the setting parse (unknown value is Off), and the heart rate
  permission that stays out of the activity permission set.
- Fakes, not mocks. No real time.
- Both unit suites, `assembleMobileDebug` and `assembleWearDebug`. Check on the device with
  the `.debug` build only, never over the installed `tk.glucodata.ng`.

## Review notes

- No behaviour change while the setting is Off (the default).
- Not in the §8.3 list: no driver, glucose timestamp, calibration, alert, storage or
  phone↔watch change.

## Left to the builder

- Exact colours, line width, strip position and the heart icon, within
  `docs/ui-style-guide.md`.
- Whether the heart rate cache shares code with `ActivityStepCache` or copies its shape.
- The exact option labels and their translations.
