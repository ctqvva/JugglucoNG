# JugglucoNG watch face for Wear OS

A watch face in [Watch Face Format](https://developer.android.com/training/wearables/wff)
(WFF v2), because the legacy code-drawn Juggluco watch face does not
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

- **Glucose slot** — `ArrowValueDataSourceService` as `SHORT_TEXT`.
  The text is the value only; the trend arrow is the monochromatic
  image and the title is the time the reading was taken, and all
  three are rendered, so the age of the value is visible at a glance.
  With no current reading — including a stale one past the app's
  glucose timeout — the provider sends its "no value" text and no
  arrow, and the complication data carries a valid-time range ending
  at the reading's deadline (`GlucoseComplicationData`), so a stale
  value is never presented as current even if no later update
  callback arrives.
- **Chart slot** — `ChartDataSourceService` as `PHOTO_IMAGE` (the
  wear manifest lists the type by its legacy name `LARGE_IMAGE`).

The face shows time and date at the top, the large glucose value with
trend arrow in the middle, the chart under it, and battery and steps
at the bottom. In ambient (always-on) mode only the time and the
glucose value stay, dimmed. Tapping a slot runs the provider's tap
action and opens JugglucoNG on the watch.

The value colour is deliberately neutral. `SHORT_TEXT` carries no
range information, so colouring the value green would claim "in
range" for every reading. Colour by range would need the provider to
expose it (for example via `RANGED_VALUE`) and is left for a follow-up.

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
  declares no category, is not editable, and both slots are fixed to
  the JugglucoNG providers — and it is delivered by Watch Face Push,
  not sideloaded.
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
