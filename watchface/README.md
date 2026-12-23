# JugglucoNG watch face for Wear OS

A watch face in [Watch Face Format](https://developer.android.com/training/wearables/wff)
(WFF v4), because the legacy code-drawn Juggluco watch face does not
appear in the watch-face picker on Wear OS 6 — verified on a Xiaomi
Watch 5, where the Wear OS app and its complications work but the old
face cannot be selected.

The face is delivered through
[Watch Face Push](https://developer.android.com/training/wearables/watch-face-push):
every wear build bundles it as `assets/default_watchface.apk` with a
validation token in the app manifest
(`DEFAULT_WATCHFACE_VALIDATION_TOKEN`), so the system installs it
alongside the app and it appears in the picker carousel like a Play
watch face. It is not set active automatically; the user picks it in
the picker. When the app is updated with a newer bundled face,
`BundledWatchFaceReceiver` pushes the update on
`MY_PACKAGE_REPLACED`.

A standalone sideloaded WFF package is deliberately not shipped: on
the Xiaomi Watch 5 (Wear OS 6) it installs, appears in the picker,
can be selected and shows value and chart — but after selecting it,
no other watch face can be selected any more, and the picker only
recovers after uninstalling the face package (verified on device,
three times, including a build with no declared category,
`Editable=false` and fixed slots). Watch Face Push is the supported
installation route outside Play.

The face package itself is resource-only
(`<app package>.watchfacepush.glucose`, `android:hasCode="false"`, no
permissions). It never talks to the sensor and cannot disturb the
running app. Glucose and the chart come from the complication data
sources the JugglucoNG Wear OS app already provides, preset as the
default providers, so the face shows data right after installation
with no manual complication picking:

- **Glucose slot** — the dedicated `BundledFaceValueDataSourceService`
  photo-image timeline displays up to three selected sensor values and arrows,
  with no timestamp under fresh readings. A fourth or later selection stays
  visible in the chart and is indicated by an overflow count. Each displayed
  reading expires independently; a missing reading shows the existing
  localized “No value” label instead of a stale number.
- **Chart slot** — `BundledFaceChartDataSourceService` renders directly at
  the wide slot aspect, with the existing target-range band and out-of-range
  colouring. When enabled, matching fresh predictions for the displayed
  sensor lanes extend their traces as dashed lines; they expire independently.
- **Date** — the system day/date source uses the device's regional formatting.
- **Optional slots** — four customizable complications; the original two keep
  their battery and step-count defaults and selections. Two compact slots beside the clock
  start empty. The larger pair below the taller chart supports ranged and goal-progress providers
  as well as text and images.

Typography is IBM Plex Sans, the font the app ships, as two static
weights in `res/font/` — Light for the clock and captions, Bold for
the glucose value, so the reading wins the glance over the time. The
static files were instantiated from the app's variable font
(`Common/src/main/res/font/ibm_plex_sans_var.ttf`, SIL Open Font
License 1.1, named in the fonts' name tables).

The face shows time and date above the glucose readout, then the chart
and optional complications. Ambient mode shows only time and glucose, dimmed
to match. Glucose and chart taps open JugglucoNG; the optional complications
use their own provider's tap action.

## Build

The Gradle build does this per wear variant (see `Common/build.gradle`):
`watchface/build.sh` builds the face with `aapt2` for the variant's
applicationId — so `.debug`/`.dub`/`.dub2` builds bundle a face whose
package and preset providers match their own app package — signs it
with the app's signing config, and validates it with Google's
`validator-push-cli`. The validation token is bound to the exact APK
and app package, so it is generated at build time into a generated
`default_wf_token` string resource and never committed. A validation
failure fails the wear build, so CI assembling the wear variants also
proves the face builds and validates.

Manual build of just the face package:

```sh
bash watchface/build.sh
```

Output: `watchface/build/default_watchface.apk`, signed with a
throwaway key unless `KEYSTORE_*` is set. That output is for
inspection only — do not sideload it (see above); install the wear
app and let the system install the bundled face.

`scripts/tests/test_watchface.py` checks the format structure, that
the preset providers exist in the wear manifest with matching types,
that every shipped locale has the strings, that the build script,
manifest, Gradle wiring and the update receiver agree on package
names and version, and that no standalone face artifact is produced.

## Install

1. Install the JugglucoNG Wear OS app on the watch (Wear OS 6). The
   face is installed with it; nothing else to install.
2. On the watch, long-press the current watch face, swipe to the end,
   tap `+ / Add new` and choose **JugglucoNG watch face**.
3. Switching back to another face works the same way; if it does not,
   that is a bug — uninstalling the wear app removes the face too.

Notes from hardware testing (Xiaomi Watch 5, Wear OS 6):

- Long-pressing the face shows only favourite faces. Other faces are
  not deleted; they are at the end of that list under
  `+ / Add new`, or in **Settings → Display → Watch face**.
- The standalone packages first declared the sample's literal
  `CATEGORY_EMPTY` and `Editable=true` with customizable slots, then
  no category with `Editable=false` and fixed slots; both locked the
  picker after selection until uninstall. The face therefore still
  declares no category and is delivered by Watch Face Push, not
  sideloaded. It is editable again, but only the two bottom slots
  are customizable; the glucose and chart slots stay fixed to the
  JugglucoNG providers. Switching away from the pushed face in the
  picker still needs confirming on the Xiaomi Watch 5 once a nightly
  carries it.
- After installing with wireless debugging, turn **Wireless
  debugging** and **ADB debugging** back off on the watch.

## Limitations

- Watch Face Push requires Wear OS 6. The face package itself needs
  API 36 or newer (WFF v4); on older watches the legacy face and the
  complications remain the options, and the bundled APK is simply
  never installed.
- Wear OS 6 allows one Watch Face Push slot per app; this face uses
  it, so no second pushed face can coexist.
- The value refreshes with the complications, roughly once a minute,
  not every second.
- No unit is shown next to the value: the complication text does not
  carry one, and guessing mmol/L vs mg/dL would be wrong half the
  time.
