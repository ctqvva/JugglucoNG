# JugglucoNG watch face for Wear OS

A watch face in [Watch Face Format](https://developer.android.com/training/wearables/wff)
(WFF v2), because the legacy code-drawn Juggluco watch face does not
appear in the watch-face picker on Wear OS 6 — verified on a Xiaomi
Watch 5, where the Wear OS app and its complications work but the old
face cannot be selected.

This is a separate, resource-only package
(`tk.glucodata.ng.watchface`, `android:hasCode="false"`, no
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

Resource-only, built with `aapt2` only (no Gradle):

```sh
bash watchface/build.sh
```

Output: `watchface/build/JugglucoNG-watchface.apk`, signed with a
throwaway key generated during the build. That is a test build, not
a distribution build: a published watch face must be signed with the
project's release key so that updates install over it. Wiring this
package into `scripts/build-dist.sh` and the nightly/release
artifacts (for example as `JugglucoNG-<tag>-watchface.apk`) is a
maintainer decision and is not done here.

CI does not build this package yet: no workflow calls
`watchface/build.sh`, and the compile job assembles only `Common`.
What CI does run is `scripts/tests/test_watchface.py`, which checks
the format structure, that the preset providers exist in the wear
manifest with matching types, that every shipped locale has the
strings, and that the build script agrees with the manifest. Those
structural tests do not compile or link the APK, so a green CI run
does not by itself prove the package builds; adding a compile step
that runs `watchface/build.sh` is left to the maintainer.

## Install (test build)

1. Install the JugglucoNG Wear OS app on the watch first; the face
   only displays its complications.
2. Install `JugglucoNG-watchface.apk` on the watch, for example with
   Wear Installer 2 (`Custom APK`), the same way as the wear app.
   It is a separate package: it does not overwrite JugglucoNG on the
   phone or the watch and does not touch a running sensor. If
   Android shows anything unexpected, cancel and check.
3. On the watch, long-press the current watch face, swipe to the end,
   tap `+ / Add new` and choose **JugglucoNG watch face**.

Notes from hardware testing (Xiaomi Watch 5, Wear OS 6):

- Long-pressing the face shows only favourite faces. Other faces are
  not deleted; they are at the end of that list under
  `+ / Add new`, or in **Settings → Display → Watch face**.
- The first packages declared the sample's literal `CATEGORY_EMPTY`
  and `Editable=true` with customizable slots; after selecting the
  face, the Xiaomi picker then showed only this face and switching
  back was impossible until the package was uninstalled (verified
  twice). The package therefore declares no category (the documented
  default grouping), is not editable, and both slots are fixed to
  the JugglucoNG providers.
- Each test build is signed with a new throwaway key, so a new test
  build cannot install over an older one. Uninstall the old watch
  face package first (**Settings → Apps**, the small
  `tk.glucodata.ng.watchface` entry — not the JugglucoNG app itself),
  then install the new one.
- After installing with wireless debugging, turn **Wireless
  debugging** and **ADB debugging** back off on the watch.

## Limitations

- Requires Wear OS 5 / API 34 or newer (WFF v2). The legacy face
  remains the only option on older watches.
- The value refreshes with the complications, roughly once a minute,
  not every second.
- No unit is shown next to the value: the complication text does not
  carry one, and guessing mmol/L vs mg/dL would be wrong half the
  time.
- The preset providers name the release app
  (`tk.glucodata.ng`) and the slots are fixed, so with a debug
  (`.debug`) or DUB (`.dub`) wear app the slots stay empty; there is
  no editor to pick providers manually.
