# Dreisam CGM — native BLE driver design for JugglucoNG

Date: 2026-11-30
Status: design; implementation follows the Futan / Instara workflow.

## Intent and why

The user wants a JugglucoNG driver for the **Dreisam CGM** sensor/transmitter, by analogy with the
Futan and Instara driver sessions. The initial app found on the phone was `com.dreisam.bsapp.follow`
(Dreisam Care), a cloud-only follower; the user rejected it. The real CGM app,
`com.dreisam.bsapp.international` v1.1.9 (APK supplied by the user as `Dreisam_1.1.9.apks`), was
decompiled with jadx/apktool. It is a Bluetooth receiver for the sensor transmitter, so the driver
is a **managed BLE driver**, not a cloud follower.

## Goals

- Self-contained Kotlin driver under `tk.glucodata.drivers.dreisam` (no JNI, no copied vendor code).
- Scan/connect by the vendor's BLE UART service, subscribe to notifications, run the vendor
  command handshake, publish live glucose and download history.
- Reproduce the vendor's sensor-code → quadratic-coefficients calibration and 2–30 mmol/L clamp.
- Persist sensor code, last index and connection state; restore on app start through the identity
  registry. Add setup UI so the user can enter the 9-character code.
- Wire family/vendor/kind/source/registry/manifest/settings and add offline JVM tests for frames,
  parsing, calibration and state policy.

## Non-goals

- No cloud login, follow/friend APIs, reports, Alipush/GMS push, screenshots/UI parity, firmware
  update or reset flows.
- No vendor algorithm binary: the vendor app has no domain-specific `.so`; all math is in dex.
- No live validation without a Dreisam transmitter; hardware checklist stays open, as with Instara.

## Anti-goals

- Publishing outside the standard funnel (Room + native mirror + stock lane).
- Guessing units: vendor stores mmol/L, clamped 2–30; one conversion constant only.
- trusting a frame without checksum validation when the protocol version is known.

## Evidence (see `~/…/dreisam-re/CGM_PROTOCOL.md`, outside the repo)

- Service/characteristics: `FFE0` notify `FFE4`, `FFE5` write `FFE9`, device info `180A`/`2A25`.
- Frame: `preamble[2] | cmd | len | payload | checksum`, preamble by protocol version
  (default 1 = `3C 3C`, checksum = byte sum). Command byte at frame offset 2, payload at 4.
- Commands: `0x01` set time, `0x05` reset, `0x0A` heartbeat enable, `0x81` read time,
  `0x82` realtime, `0x83` history page, `0x8A` heartbeat, `0x90` algorithm.
- Heartbeat: runtime u16@4, index u16@6, 1-min raw u16@8, 3-min raw u16@10.
- History: date bytes @4..9, total index u16@10, start u16@12, count u8@14, raw u16s from @15.
- Glucose mmol/L = `clamp(round2(k*x*x + b*x + v), 2, 30)` with `x = raw/100`.
- Coefficients `k,b,v` decoded from the 9-char sensor code (base-32 mantissa + decimal exponent),
  or from the `0x90` algorithm key when it equals `"7D633B1A"`.

## Implementation shape

- Family code **11** (9 = Instara and 10 = Futan are claimed by other branches); kind
  `MANAGED_KIND_BASE | 11`.
- `src/main` only for driver code; settings screen in `src/mobile`; no Wear settings.
- Pure objects: `DreisamProtocol` (frame codec/CRC), `DreisamCalibration` (sensor code → k/b/v),
  `DreisamParser` (heartbeat/history → readings), `DreisamConstants`, `DreisamFollowerPollPolicy`.
- BLE manager/registry/identity adapter follow the established managed-driver pattern.
- Publish with `VirtualGlucoseSensorBridge` using `GlucoseReadingSource.DREISAM`,
  `nativeFamily = DREISAM` and `mirrorToNative = true` (no native sensor backing), stock lane.

## Vendor onboarding parity (2026-12-02)

| Path | Vendor class / evidence | What it does | Our driver |
|---|---|---|---|
| QR scan | `ActivateSensorActivity` → `IdentifySensorCodeActivity` → `QRCodeScanActivity` (`isBindingDevice=true`), `u7/t0.f()` | Cleans payload by `[^A-Za-z0-9_-]`, ≤20 bytes, asks BLE/location, binds SN in cloud, filters BLE scan by `device_sn` | **да**: `DreisamCode.fromQr()` + settings "Scan QR code" button via `rememberUnifiedQrScanLauncher` |
| Manual code | `QRCodeScanActivity:350` → `InputConnectCodeActivity`; `strings.xml:858,1153` | Types device SN/code by hand | **да**: settings text field with the same 9-char validation |
| NFC tap | Manifest and `com.dls.xt` have no NFC permission/tech handling | Path absent in the vendor app | **нет (не требуется)**: vendor has no NFC onboarding |
| BLE scan list | `HomeActivity.b2()` (`startScanDevice`), `j8/w.q()` filters by `device_sn`, `BleDlsXTManager.Y0()` | Reconnect/connect to the already-bound transmitter; no free-form device picker, identity is the SN | **да**: scan filter `FFE0`, serial read + verification before handshake |
| Auto-detect / restore | `DisconnectReconnectReceiver`, `HeartbeatFallbackWorker`, `BleDlsXTManager` inner reconnect at `:1054,:1098` | Reopens the bound link after reboot/drop | **да**: `ManagedSensorIdentityRegistry` restores `DreisamBleManager`; scan deadline + generation guard |
| Rebind / replace | `BloodSugarDeviceHistoryActivity:443-444` unbind + `ActivateSensorActivity`, bind errors `41002/42001/42002` | Unbind old sensor, activate a new one; duplicate/already-activated errors | **да**: "Forget sensor" terminates the callback, `saveCode` on a changed code resets identity/cursor/activation |

All static paths are accounted for. Live behaviour of the QR payload format remains unvalidated without a transmitter; that is a hardware check, not an unanalysed onboarding path.

## Open items

- New-algorithm key branch (`"7D633B1A"`): exact coefficient derivation not yet traced; v1 uses the
  9-char code path and records the key for later.
- Preamble versions 2/3 CRC tables and live packet captures need a real transmitter.
- Time-sync/history-gap repair (vendor uses a 360 s threshold) is simplified in v1: publish by
  the packet's own timestamps and let Juggluco de-duplicate by (sensor, minute).

## Builder-check resolutions (2026-11-30)

1. **Sensor identity.** `sensorId = DREISAM-` + SHA-256 of `code + "|" + serial` (9-char code plus
   the `2A25` device serial when read; before the first connect, code only). The raw code and MAC
   are never used as Room keys and never persisted in plaintext. The wizard captures the code; the
   serial is read from the transmitter during the first session and folded into the id then. MAC is
   not persisted as identity.
2. **Time anchor (revised after review).** `0x81` gives device time (date bytes 4..9) and runtime
   minutes (u16@10); activation time = device time − runtime·60, persisted in prefs. History
   reading time = activation + (startIndex + i − 1)·180 s. If no activation is stored, the packet
   date is used only to derive an anchor relative to the page's own last sample, so pages never
   collapse onto the same timestamps. GATT writes are queued through `onCharacteristicWrite`.
3. **History index.** The index counts 3-minute samples, starting at `1` (the vendor itself maps
   `0 → 1`). Request pages of 70; advance by the number of raws actually received; stop when a page
   is short or `start > totalIndex`. State is persisted so reconnect resumes at the last index.
4. **Set-time.** First connect sends the 6-byte legacy form (year-2000, month, day, hour, min, sec)
   after `0x81`; `0x90` is then read and the algorithm key persisted. On later connects, when a
   valid 17-byte key is stored, the 23-byte form is used. No circular dependency.
5. **Phone-only.** The driver is active only on the mobile flavour (guard registration/start with
   the app's wear check); the watch receives readings through the existing phone→watch handoff.
   `src/main` placement is for shared build/test access, not for starting a watch-side BLE session.
