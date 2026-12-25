# Ziki / BioeCare CGM (`BECGMCARE_`) — protocol notes

Static reverse engineering of the vendor app `com.cgm.app.debug` (`血糖助手` /
"Glucose Assistant", versionName `0.1.0-debug-ed3b3f9-dirty-debug`, versionCode 21),
which bundles the BioeCare CGM SDK `com.bioecare.cgm.sdk` v1.0.5. The APK was supplied
by the requester and is not kept in this repository. Driver source:
`Common/src/main/java/tk/glucodata/drivers/ziki/`.

There is no live hardware capture yet. Everything below is static RE, cross-checked
between `CGMDeviceManager`, `CGMCommandTask`, `CGMDeviceProfile`, the bundled
`对外API接口.md` and the app's own `DeviceCode`/`GluFormula` classes.

## Relation to the BioeCare driver branch

`feat/bioecare-cgm-drivers` adds separate drivers for the vendor's older line:
`BECGM` (BIOE), `SCGM` (`CGMProtocolV2`, `5A A5` framing) and `DN-` (NOVO). Those
notes live in `docs/bioe-cgm-protocol.md` and `docs/scgm-cgm-protocol.md` on that
branch.

Ziki is **not** one of those products:

| | Ziki (this driver) | BIOE branch |
| --- | --- | --- |
| Vendor app | `com.cgm.app.debug` 0.1.0 | `com.bioecare.cgm` 1.4.80 |
| SDK | `com.bioecare.cgm.sdk` 1.0.5 | app code |
| Advertised name | `BECGMCARE_<6 hex>` | `BECGM…` |
| GATT | fixed service `8653000A-…`, TX `8653000B-…`, RX `8653000C-…` | properties + `0000ffe1/ffe3` fallback |
| Live packet | 14 bytes, index at 12..13 | 12+ bytes, no index |
| Cloud | `apiKey`/`apiSecret` from the vendor platform, `/api/api-user` | user token, `/api/device/using/list` |
| K/B default | `3.63487` / `3.15434` | `0` / `0`, server or manual |

Both families share the `8A A8` preamble and the same ADC→nA→mmol formula, so the
Ziki driver borrows the BIOE branch's safety details (property discovery fallback,
heartbeat ignore, ADC sanitisation, manual K/B fallback) without sharing its
protocol parser or cloud client.

Merge coordination: this driver lives on the same branch as BIOE/SCGM/NOVO. The
BIOE driver's `matchesBioeName()` used `startsWith("BECGM")`, which also matches
`BECGMCARE_`; the branch now excludes `BECGMCARE_` in `BioeBleManager` so a Ziki
advert cannot be claimed by the BIOE callback. Native family codes on this branch
are BIOE 13, SCGM 14, NOVO 15 and ZIKI 12, leaving current main's managed Libre 3
code 9 untouched.

## 1. Onboarding parity

| Vendor path | Screen / class | What it does | Driver coverage |
| --- | --- | --- | --- |
| Scan the box QR code | `QrScanActivity` → ML Kit `Barcode` | Uppercases the raw value and strips `BECGMCARE_` (`DeviceCode.toShortCode`) | yes — `ZikiSetupWizard` fullscreen scanner |
| Type the 6-character code | `ConnectCodeActivity`, `bind_code` field, `InputFilter.AllCaps` + length 6, regex `^[0-9A-F]{6}$` | validates and binds | yes — same regex in `ZikiConstants.normalizeSensorCode` |
| Pick a nearby BLE patch | `ConnectCodeActivity` scan list, `CGMSDK.startScan()` | filters names starting with `BECGMCARE_`, shows code + RSSI | yes — wizard scans and lists `BECGMCARE_` names |
| Bind / quota | `CGMSDK.bindDevice` → `/bind`, consumes one quota | vendor account binding | no — open driver connects without vendor cloud |
| Rebind / replace patch | `SettingsActivity`, `PatchRetirement` | 15-day lifetime, unbind old, bind new | partial — adding a new code retires the old driver and clears its history cursor; no 15-day refusal |
| Auto-reconnect | `CGMKeepaliveBridge` / `CGMKeepaliveService` | keepalive foreground service | yes — driver reconnect with backoff and a 10-minute frame watchdog |
| Remove patch | `SettingsActivity` disconnect/remove | finish native record | yes — `terminateManagedSensor` / identity removal |

The vendor refuses a patch after 15 days and hides the first 60 minutes of readings.
This driver deliberately does not infer expiry or suppress warm-up readings; it
records the estimated start time and publishes every plausible reading. Those
product rules need explicit maintainer approval before being enforced.

## 2. Transport

* Service `8653000A-43E6-47B7-9CB0-5FC21D4AE340`
* TX/notify `8653000B-43E6-47B7-9CB0-5FC21D4AE340`
* RX/write `8653000C-43E6-47B7-9CB0-5FC21D4AE340`
* Standard CCCD `00002902-0000-1000-8000-00805f9b34fb`
* Advertised name prefix `BECGMCARE_`, six hexadecimal payload characters
* The vendor SDK calls `enableBonded`/`createBond` before using the channels. The
  driver does the same and waits for `BOND_BONDED` (with a bounded fallback).
* Writes use `WRITE_TYPE_DEFAULT` when the characteristic supports it, otherwise
  `WRITE_TYPE_NO_RESPONSE`; commands are serialised one at a time.
* The driver asks for MTU 517 and reassembles notifications by the command's
  expected length, so a 100-sample flash chunk survives a small MTU.

## 3. Framing

Every frame starts with `8A A8`; there is no CRC, length byte or transaction id.

```
TX/RX: 8A A8 <cmd> <payload…>
```

Commands used here: `0x02` realtime, `0x03` inquiry local, `0x04` local page,
`0x09` inquire flash, `0x0A` get flash page, `0x0C` calibration parameters.
`0xFF` is the vendor's one-byte heartbeat and is ignored.

### Realtime `0x02`

| offset | field |
| --- | --- |
| 0..1 | `8A A8` |
| 2 | `02` |
| 4..5 | ADC, big-endian u16 |
| 8..9 | battery raw, big-endian u16; mV = raw / 4096 × 3600 |
| 10..11 | NTC raw, big-endian u16; °C = raw / 100 |
| 12..13 | sample index, big-endian u16 |

Length 14. The vendor app doc also mentions unknown bytes at 6..7.

### Flash inquiry `0x09`

Request: `8A A8 09 00 00 00` (the vendor SDK sends no start index).

| offset | field |
| --- | --- |
| 4..5 | query position, **little-endian** u16 |
| 6..7 | stored sample count, big-endian u16 |

### Flash page `0x0A`

Request: `8A A8 0A 00 <pos lo> <pos hi> <count lo> <count hi>`; position and count
are little-endian, count is capped at 100.

| offset | field |
| --- | --- |
| 4..5 | start position, little-endian u16 |
| 6..7 | sample count, **big-endian** u16 |
| 8.. | `count` ADC words, big-endian u16 |

The mixed endianness is in `CGMCommandTask.handleInquiryFlashData()` and
`handleGetFlashData()`; it is intentional here, not a transcription error.

### Local history `0x03` / `0x04`

`0x03` carries `hasPackage` at 4, total count at 5..6 and package count at 7..8.
`0x04` carries a 1-based package index at 3..4, valid count at 5..6 and ADC words
at 7... The current SDK fetches flash history instead; the parsers are kept for
firmware variants but no request is sent.

### Calibration `0x0C`

The vendor SDK parses a 16-bit K at 3..4 and a 16-bit B at 5..6, both big-endian,
then negates B. The parser only accepts values in the same order of magnitude as
the defaults (`0.1 < K ≤ 100`, `|B| ≤ 100`); the vendor parser itself does not
appear to be exercised in the normal connect path.

## 4. Glucose conversion

`LinearRegression.adc2naBIOE()` and `calY()`:

```
nA   = ((1.8 * adc / 4096) - 0.34) * 1000 / 30 * 100
mmol = (nA / 100) * K - B
```

The SDK ships `K = 3.63487`, `B = 3.15434`. The vendor app normally fetches a
per-sensor K/B from its platform (`/get-kb`) and falls back to `K = 1, B = 0` when
that call fails. This open driver has no vendor credentials, so it uses the
shipped defaults, accepts a device-pushed `0x0C` pair when plausible, and lets the
setup wizard store manual K/B values. Manual values are the recommended path when
the vendor's coefficients are known.

The vendor display clamps to 1.1..33.3 mmol/L. The driver publishes any finite
value in `(0, 40]` mmol/L and leaves display clamping and user calibration to the
shared Juggluco pipeline. It does not apply the vendor's `rateFollow` smoothing.

## 5. History and timestamps

* The newest flash sample is anchored to the time of the `0x09` answer.
* Sample `i` is `anchor - (count - 1 - i) * 60_000 ms`; the sensor records one
  sample per minute.
* A persisted cursor (`next position`) makes reconnects resume from the next
  unfetched sample. A cursor more than one page beyond the flash count is treated
  as a sensor reset and restarted at zero.
* Pages are fetched sequentially; the next request is sent only after the previous
  page is stored. A 15-second timeout retries twice, then aborts without advancing
  the cursor.
* History is stored in Room through `VirtualGlucoseSensorBridge.importHistory`,
  mirrored into the native record and stamped with
  `ManagedSensorUiFamily.ZIKI.nativeCode` (12, chosen above the LIBRE3 9 and the
  BioeCare branch's 9/10/11 so both branches can merge without relabelling).
* The first flash dump also estimates the patch start time; the setup record is
  used until then. The 15-day lifetime is not enforced.

## 6. Unverified

* Physical notification size and whether the firmware ever uses `0x03`/`0x04`
  instead of `0x09`/`0x0A`.
* The real meaning of bytes 6..7 in `0x02`, and of the query position in `0x09`.
* Whether a fresh patch requires bonding on every phone, and whether the sensor
  accepts a manual K/B pair from the vendor app's account.
* Whether manual K/B values from the vendor's cloud are the shipped defaults plus a
  small per-sensor correction; without credentials this cannot be checked.
* The `0x0C` encoding: the vendor parser looks unused, so the driver only accepts
  values that survive a plausibility gate.

## 7. First hardware run (2026-12-07)

Two exported connection logs from a real patch showed three transport problems;
none of the raw logs (sensor code, BLE address) is stored in the repository.

* The advertised name ended with two U+FFFD replacement characters after the
  six-character code. The strict `DeviceCode` regex rejects that, so the scanner
  and the driver now read the first six valid characters after `BECGMCARE_`
  (`normalizeBroadcastName`); QR/manual onboarding stays strict.
* MTU negotiated to 260 ms, and the phone already reported `bond=12`
  (`BOND_BONDED`). On several attempts the driver requested MTU immediately after
  connect and called `discoverServices()` 250 ms later; `onServicesDiscovered`
  never arrived and the link sat until the 10-minute watchdog. The driver now
  discovers services first, requests MTU from `onServicesDiscovered`, waits 600 ms
  before the CCCD write, and has a 30-second setup deadline.
* When discovery did complete, the CCCD write returned status 129. That points at
  a stale bond/encryption state inherited from another app or an earlier firmware.
  The driver now removes the bond (hidden `removeBond` via reflection), waits for
  the state to leave `BOND_BONDED`, reconnects, and re-pairs; it gives up after two
  recovery rounds.

These changes have not yet been retested against the physical patch. Until they
are, the driver remains experimental and the K/B caveat above still applies.

A later report showed the patch connecting but the start/end date landing a month
early. The vendor SDK reads the `0x09`/`0x0A` position and count fields
little-endian; parsing them big-endian inflated the sample count (wrong start) and
made `expectedFrameLength` wait for a ~51 KB page, so real replies and all later
frames stayed buffered. The parser now matches the SDK, and the flash count is
still not trusted beyond the patch's rated 15 days.

The 15-day clamp itself caused a follow-up bug: once a patch outlives its rating,
`now - 15 days` creeps past the real start, and clamping the date to "today" made
the sensor look brand new every day ("продляется на новый срок"). The start policy
now:

* keeps the **live-index estimate unconditionally** (the index counts minutes of
  actual wear, so it stays honest even past the rating);
* discards flash-derived estimates older than `now - 15 days`;
* keeps the later-wins rule for flash estimates so a small live index corrects an
  inflated flash count;
* sets the expected end to start + 15 days from the real start — a patch that
  outlives its rating simply shows an end date in the past instead of renewing.

The logs print `Flash window start=... total=...`, `Live index corrected the
sensor start to ...`, and per-frame `RX <len> bytes cmd=0x..` lines.
