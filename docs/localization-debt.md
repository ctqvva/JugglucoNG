# Localization debt

What is still English, mistranslated or unguarded after the #1048 follow-up (language page,
font weights, calibration algorithm names, Anytime/Medtrum/Ottai status lines). Counts are
from 2026-11-29 on `main` + that change. Regenerate them before relying on a number.

## Why the guardrails missed the #1048 reports

| Report | Why nothing caught it |
|---|---|
| Language picker: every name English except Spanish | `ui-guardrails.py` `text_literal` only matches a literal written straight into `Text("…")`. The names sat in `listOf("English" to "en", …)` and reached `Text(name)` through a variable. The list also duplicated `locales_config.xml` by hand, and nothing compared the two. |
| Font weight "Light" shown as "浅色" (light colour) | The string *was* translated, correctly for its key: the selectors borrowed `theme_light`. No rule looks at what a key means where it is used. |
| Sensor card "Connected" (Anytime) | Driver status lines live in `src/main/java/.../drivers/`. The UI guardrail scans `src/mobile/java/.../ui/` only, and the text flows to the card through `ManagedSensorUiSnapshot`, never through a `Text("…")` literal. |
| "Adaptive Ensemble (Recommended)" | The names were enum constructor arguments in `data/calibration/CalibrationManager.kt`, outside `ui/`, handed to `Text(text = algorithm.title)`. |
| (all of the above) | `SettingsCopyLocalizationTests` checks a fixed list of keys for presence and non-English values. It cannot see text that never became a key. |

## What guards them now

- `LocalizationGuardrailTests` (JVM, `Common/src/test`):
  `locales_config.xml` lists exactly the shipped `values-*` translations; every key added here
  is translated in every locale with its placeholders; the three font-weight choices use the
  `font_weight_*` keys; `theme_*` strings stay in the theme setting; the Anytime, Medtrum and
  Ottai `getDetailedBleStatus()` bodies contain no bare `-> "Text"` / `else "Text"` labels.
- `AppLanguagesTests`: the picker's list *is* `locales_config.xml`; every language has a
  native name; Simplified Chinese is named as such; locale matching and the Language row's
  summary.
- `CalibrationAlgorithmStringsTests`: storage values, log names and English text unchanged;
  titles translated.
- `ui-guardrails.py` `text_property_literal`: English literals passed as `title =`,
  `subtitle =`, `summary =`, `description =`, `supportingText =`, `error =` or `message =`
  in `ui/`. Product names are allowed by marker; the three Anytime wizard hits have been localized.

The Spanish native text (`esjugglucotext.cpp`) is guarded by `SpanishNativeTextTests`: no
literal left identical to English, default labels and shortcuts within their 11-byte buffer.
That buffer is overrun today by default labels in be, iw, pt, uk and zh (`mklabels()` `strcpy`).

Still not guarded: text built outside `ui/` (drivers, data, `src/main` Java), English assigned
to `constatstatusstr`, and a key reused with a different meaning anywhere but font weight.

## Shared code (`Common/src/main`)

**Driver status lines still in English.** Each needs care, because some are compared in logic.

| Where | What | Why it was left |
|---|---|---|
| `drivers/aidex/native/ble/AiDexBleManager.kt` | ~26 status literals ("Connected", "Disconnected", "Connecting...", "Scanning for broadcasts...", "Fetching history... n/m", "Waiting for first valid reading") | The driver compares its own status text (`constatstatusstr == "Connected"`, `== CONNECTED_BROADCAST_FALLBACK_STATUS`). Labels need separating from state before translating, or the comparisons break. |
| `drivers/sibionics/SibionicsBleManager.kt:3011-3039` | Phase labels "Discovering", "Subscribing", "Probing", "Authenticating", "Activating", "Syncing time", "Requesting data", "Reset queued/sent" | Sibionics step texts are owner sign-off territory (#993). |
| `drivers/mq/` | "Searching", "Idle", "Connecting", "Connected", "Waiting for first packet", follower "Waiting for share approval" | MQ is out of scope. |
| `drivers/icanhealth/ICanHealthBleManager.kt:5107-5108` | "Missed n reading windows — brute-forcing reconnect", "Still acquiring first stable cadence" | Diagnostic wording; decide whether it is user-facing before translating. |
| `SensorBluetooth.java:794` | "Searching for sensors" | `ManagedSensorStatusPolicy` and Sibionics match it in English. ("Bluetooth off" here and in AiDex now uses `status_bluetooth_off`; Anytime's end-cycle lines are translated.) |
| `SuperGattCallback.java:289,440` | "Loss of signal", "Status=<n>" | Compared in logic (`"Loss of signal".equals(…)`, `startsWith("Status=")`); Ottai shows a translated `lossOfSignalText()` instead. |
| `share/DexcomShareUploader.kt:374` | `Result(true, "Connected")` | Check where the result text is shown. |

**Translations.** Of 3491 translatable default strings in `src/main/res`:

| Locale | Missing (English fallback) | Same as English* |
|---|---:|---:|
| be | 109 | 209 |
| de | 75 | 163 |
| es | 56† | 202 |
| fr | 170 | 323 |
| hu | 83 | 114 |
| it | 180 | 352 |
| mn | 92 | 651 |
| nl | 154 | 271 |
| pl | 151 | 178 |
| pt | 172 | 318 |
| ru | 83 | 158 |
| so | 91 | 144 |
| sv | 165 | 263 |
| tr | 155 | 203 |
| uk | 109 | 212 |
| zh | 165 | 183 |

\* Upper bound: includes product names, units and words that are the same in that language.
zh is being completed in #1048.
† es, recounted 2026-12-20: the 56 are the help-page title keys (`about`, `alarmhelp`, …), left out on
purpose because an es value in `src/main/res` would hide the translated HTML help page of the same key.

Known mistranslations and untranslated values seen while doing this:

- Fixed in #1127: theme labels and calibration algorithm names no longer fall back to English in the affected locales.
- `regular` / `medium` are now unused (the font weights have their own keys). Several of their
  translations meant "regular as in periodic" (be "Рэгулярны", nl "Regelmatig", tr "Düzenli",
  pl "Regularne"). Left in place so #1048 does not conflict; delete them after it merges.
  The same goes for `spanish` and `select_language`, used only by the old language dialog.
- `languagename` was the language's own name in hu ("Magyar") and mn ("Монгол хэл"), a leftover
  of the legacy spinner, so the Settings row read "Magyar" instead of "Language". Fixed here
  ("Nyelv", "Хэл").
- Seen on the sensor card after the first round and fixed with it: "Sensors", "Disconnect",
  "Reconnect", "Reset sensor", "Started" and "Auto reset", and the three confirmation dialogs
  those buttons open, were English in be, fr, it, nl, pl, pt, sv, tr, uk and zh. uk `settings`
  was the abbreviation "Налашт."; it is now "Параметри", which fits the navigation bar where
  "Налаштування" would be cut off. be `languagename` was lower-case "мова". be, ru and uk
  `system_default` said "System settings"; they now say "as in the system".
- Second device round: `enabled_status`/`disabled_status` (on/off on the alert, journal,
  calibration and mirror screens) were English in the same ten locales. A paused sensor's
  chip borrowed "Disabled"; it now says "Paused" (`sensor_status_paused`), like the button. The Sensors tab read `sensor`, which several languages keep singular because
  the NFC scan message says "Sensor <name> ready in …", so it said "Sensor" over a screen titled
  "Sensory"; it now reads `sensors_title` like the screen.
- Fixed in #1127: the remaining sensor-management labels and descriptions in this block, including reset, forgetting a sensor, keeping calibration data, and the empty sensor screen, are translated across all shipped locales.

## Phone (`Common/src/mobile`)

- `res/`: 57 translatable strings; ru, so, sv and mn have none of them (`values-ru` etc. do not
  exist under `src/mobile/res`), hu is missing 56. es has the help pages translated
  (`values-es/html.xml`, phone and Wear); `tools/check-es-help.py` lists pages whose English
  changed since, `--update` records them after re-translating.
- `res/values-pl/html.xml` is not valid UTF-8 (byte 0xB9 at offset 83574, probably a
  Windows-1250 "ą"). Android reads it, but tools that parse resources as UTF-8 choke on it.
- Fixed: `ui/setup/AnytimeSetupWizard.kt` QR validation errors and success summary use resources
  in all shipped locales; the `text_property_literal` baseline is now zero.
- `ui/calibration/CalibrationListScreen.kt:994` shows `CalibrationDiagnostics.note`, which
  `CalibrationManager` fills with English ("Waiting for the next calibrated reading" and the
  computation notes).
- `data/calibration/CalibrationManager.kt` import/mirror messages ("Imported n calibration(s)
  for …", "No target sensor found in profile") may reach a toast through
  `import_failed_with_error`.
- `settings/Settings.java` (legacy View UI) keeps its own `supportedlanguages` list for the old
  language spinner; it is not reachable from the Compose settings, so it was not unified with
  `locales_config.xml`.

## Wear (`Common/src/wear`)

- `res/`: 78 translatable strings. it, mn, pt, ru, so, sv and zh have none (no
  `src/wear/res/values-<lang>`); the rest miss 41–52. zh is being added in #1048.
- Source is clean of `Text("…")` literals; English appears only as `getOrDefault(…)` fallbacks
  (`ChartComplicationBase.kt`).
