# Sibionics GS1 Pro — V3 BLE wire protocol (offline reverse engineering)

Protocol notes for the Sibionics **GS1 Pro** sensor, recovered from the vendor
Android app. **Nothing here has been confirmed against a live sensor.** The
reference implementation is `tools/sibionics-gs1pro-v3-reference.py` (pure
Python, self-testing); §12 lists what a first hardware trace must confirm.

## Provenance and method

Source material: the unpacked vendor build
`com.sibionics.gstoc` **01.15.01.00** (versionCode 18). Two facts shaped the
method:

- `classes.dex` is packer-protected (NetEase NeSEC): the dex header declares
  30 classes / ~64 KiB with a 46 MB payload appended. The payload is seven
  appended dexes whose **only encrypted parts are the 112-byte header and
  the string_id table**; every other section (including `string_data` and
  each dex's tail `map_list`) is plaintext. `tools/sibionics-v3-oracle/
  rebuild_packed_dex.py` rebuilds valid dexes from the map + a rescan of
  `string_data`, after which jadx decompiles them (the `com.sisensing.
  cxmsdk.*` classes in dex4 have additionally corrupted `class_data`
  offsets and do not decode — callers still do). Java-side findings from
  the recovered dexes are collected in §4.1/§5.1; full session sequencing
  (timers, step order in the connection manager) is only partially
  recovered.
- `lib/arm64-v8a/libcxm_protocol.so` is **not** packed and exports full
  symbols (`sdk_*` builders, `sdk_spilt_data` parser, `V3ProtocolJNI`
  wrappers, cJSON converters). The protocol below comes from disassembly of
  that library, cross-checked by **executing the vendor functions under
  Unicorn emulation** with stubbed libc/JNI (builders, `sdk_register_key`,
  `sdk_spilt_data` all run end-to-end). Where a statement is emulation
  ground truth it matched the disassembly; the Python reference model
  reproduces every emulated vector byte-for-byte.

Confidence markers: **[emu]** executed in the vendor binary, **[static]**
disassembly only, **[GS3]** carried over from the GS3 CN notes
(`docs/sibionics-gs3-cn-protocol.md` on `feature/GS3`, itself unverified on
hardware), **[hw]** needs a physical GS1 Pro.

**Conventions.** `TX` = phone → sensor, `RX` = sensor → phone. Multi-byte
integers are little-endian. Frame offsets are absolute (`frame[0]` is the
length byte).

## 1. Transport and identity

Same family transport as the other Sibionics sensors **[GS3]**:

| Role | UUID |
| --- | --- |
| Service | `0000ff30-0000-1000-8000-00805f9b34fb` |
| Notify | `0000ff31-…` |
| Write | `0000ff32-…` |
| CCCD | `00002902-…` |

The 6-byte **identity MAC** feeds the auth packet (§5) and the
`REGISTERED_V3` IV (§3). It is not necessarily the BLE address **[GS3]**:
the GS3 CN vendor flow reads it from Device Information `0x180A`/`0x2A25`
or from the advertisement (manufacturer `0x55AA` / service `0x5347`).
For the captured GS1 Pro in the field log (BLE `F1:5A:E2:87:7F:B7`) the IV
that decrypts its responses is the **reversed BLE address**
`B7 7F 87 E2 5A F1` + 10 zero bytes **[emu, §11]** — i.e. the same byte
order the V120 auth packet uses for the MAC. The recovered Java confirms
the mechanism: both IV and auth MAC come from `E5.a(macAddressString)`,
which strips separators and reverses the byte pairs (§5.1). The MAC
string is the SDK's stored device MAC; whether it is ever replaced by a
`0x2A25` identity on GS1 Pro is **[hw]**.

The standard Battery Service characteristic (`0x180F`/`0x2A19`) answers on
GS1 Pro before authentication (100 % in the log) — usable pre-auth, as with
the other managed drivers.

## 2. Framing

```
byte 0      len    bytes before the CRC
byte 1      cmd
byte 2..    payload
byte len    crc8   (-sum(bytes[0..len-1])) & 0xFF
```

Total frame length is `len + 1`. The **whole frame, length byte and CRC
included, is encrypted as one buffer**, so there is no visible length
prefix on air. A valid plaintext frame satisfies `plain[0] == len(plain)-1`
and the CRC sum. Frames up to 250 bytes are copied by the parser
(`memcpy_chk` bound 250) **[emu]**.

## 3. Crypto

| Mode | Use | Key / IV |
| --- | --- | --- |
| `PLAIN` | builder flag 0; parser mode 0 | — |
| `REGISTERED_V3` | builder flag 1; parser mode 1 | AES-128-OFB, key `01 38 0B 9A 00 5B 02 5D CD 9E C3 99 09 37 AA E8`, IV = identity MAC (6 B) + 10 zero bytes |

- AES is used as an OFB keystream (`block = AES-ECB(key, block)` per
  16-byte block, XOR). Encryption and decryption are the same operation
  **[emu]**.
- The 16-byte key is byte-for-byte the existing V120 RC4 master key
  (`SibionicsProtocol.masterKey`). The vendor helper
  `AesFixedIvXorWithKey(key, iv, in, out, len)` takes the key and IV as
  separate arguments; for frame traffic the key is that constant (`.rodata
  0x5b910` in this build) and the IV is a 16-byte global at `.bss 0x172880`
  populated by `sdk_register_key` (§4) **[emu]**.
- **The native parser accepts only these two modes.** With mode 1 it
  AES-decrypts the input in place with `REGISTERED_V3`; with mode 0 it
  treats the buffer as plaintext. Zero-IV AES and RC4 frames are rejected
  in both modes **[emu]** (contrast GS3 CN, where the vendor Java decode
  also tries `AES_OFB_ZERO` and RC4 — **[GS3]**, §13).
- A second AES layer exists for one glucose field (§10).

## 4. Key registration (`sdk_register_key`)

`sdk_register_key(hexRegistration, hexLen, appId, iv16)` **[emu]**:

1. Copies the 16-byte IV into the global at `.bss 0x172880`.
2. Hex-decodes the registration blob, RC4-decrypts it with the master key,
   verifies the trailing ASCII text starts with `appId` (same derivation
   as JugglucoNG's `deriveSessionKey`), and stores bytes `[6:22]` as the
   session key at `.bss 0x172890`.
3. Returns `1` on success, `-1` on any mismatch (wrong app id, wrong
   flavour's blob, short blob); on failure the session global stays zeroed
   (the IV copy has already happened).

Known flavour examples (already in `SibionicsConstants`): CN
(`com.sisensing.sisensingcgm`) → session `GKSHGDU0TYA456G4`; EU
(`com.sisensing.sijoy`) → `THE544U0TYITE461` **[emu]**.

**The GS1 Pro flavour's registration blob is not recovered.** The Java
flow (recovered dexes) is **[emu-like static]**:

- The hex blob ("appKey") is selected from the SDK config list by
  **product-line + region code** (`DeviceProductLineMatcher`), where the
  product line is the device model number and the region is the last
  `-`/` `/`_`-separated token of the device name/record. The config
  (`SdkConfig`, ACCESS_TOKEN auth mode, expiring) is fetched from the
  vendor backend and cached locally (`StorageManager`); no appKey values
  exist as plaintext in the APK. Whether the cached/seeded form
  (`assets/nedata.db`) can be decrypted offline is unresolved — its
  reader classes are among the undecodable `cxmsdk.*` set.
- The `appId` argument is simply the **running app's package name**
  (`com.sibionics.gstoc` in this build; SDK fallback
  `com.sibionics.cxmsdk`).
- The IV argument is the device MAC string with separators stripped,
  hex-parsed **in reverse byte order**, zero-padded to 16 bytes
  (the same bytes that go into the auth packet, §5.1) **[static]**.

So the machinery is flavour-parameterised by (blob, packageName), and a
future experimental build must obtain a (blob, appId) pair the GS1 Pro
firmware accepts — most plausibly by capturing the official app's
`nativeRegisterKey` arguments (Frida; no account login is obviously
required for the SDK to reach registration) or by trying a known pair
and observing the sensor's reply **[hw]**. Everything else in this
document is independent of that blob.

## 5. TX builders (JNI-exposed in this build)

All builders share one shape **[emu]**: `flag` (0 = PLAIN frame, 1 =
REGISTERED_V3), payload arguments, output buffer, capacity (the JNI
wrappers always pass 50). They return the packet length, or `-2` on bad
arguments / insufficient capacity. The session key in the auth packet is
read from the §4 global, not passed in.

| Builder (JNI) | Plaintext frame | Notes |
| --- | --- | --- |
| `nativeBuildAuthIdCommand` → `sdk_authid(flag, subarg, mac6, nonce, nonceLen, out, cap)` | `25 E2 <subarg> <mac6> <session16> <nonce12> CRC` (38 B) | `nonceLen ≤ 12` (else `-2`), zero-padded to 12. The JNI layer requires `len(mac)==6` and `len(nonce)<13`. See §5.1 for what the vendor Java actually passes |
| `nativeBuildActivateCommand` → `sdk_active(flag, time32, nonce, nonceLen, sensA4, sensB4, out, cap)` | `1A 34 <time32> <nonce12> <sensA4> <sensB4> CRC` (27 B) | "dual-sens" BindIn variant |
| `nativeBuildActivateSingleSensCommand` → `sdk_active_single_sens(flag, time32, nonce, nonceLen, sens4, out, cap)` | `16 38 <time32> <nonce12> <sens4> CRC` (23 B) | |
| `nativeBuildActivateNoSensCommand` → `sdk_active_nosens(flag, time32, nonce, nonceLen, out, cap)` | `12 35 <time32> <nonce12> CRC` (19 B) | the GS3 CN "BindIn" **[GS3]** |
| `nativeBuildDeviceStopCommand` → `sdk_stop_device(flag, out, cap)` | `03 E0 00 CRC` (4 B) | |
| `nativeBuildSystemInfoQueryCommand` → `sdk_query_devinfo(flag, subtype, out, cap)` | `03 F0 <subtype> CRC` (4 B) | subtype 18's query is built by `sdk_nfctag_examinfo` (same bytes, §9) |
| `nativeBuildGetSingleDataCommand` → `sdk_get_single_data(flag, a, b, out, cap)` | `06 30 <a u16LE> <b u16LE> CRC` (7 B) | `a` = start index; `b` semantics **[hw]** (0 in the GS3 CN flow) |
| `nativeBuildGetSingleEffectiveDataCommand` → `sdk_get_single_effective_data(flag, a, b, out, cap)` | `06 39 <a u16LE> <b u16LE> CRC` (7 B) | the GS3 CN "GetData V3" **[GS3]** |

### 5.1 What the vendor Java actually passes

Recovered from the rebuilt dexes **[static]**:

- **Auth `subarg`** = the Java `deviceType` parameter; the production
  GS1 Pro flow passes **0**. (The GS3 CN doc's byte-2 `0x00` matches.)
- **Auth mac** = device MAC string parsed by `E5.a`: separators stripped,
  12 hex chars → 6 bytes **reversed** (protocol order, same bytes as the
  §4 IV head). Invalid MAC → `0xFF`×6.
- **Auth nonce / BindIn identity** = `userIdBytes(userId)`:
  - all-digits userId parsing as `long` → 12-byte big-endian zero-padded u64;
  - otherwise → first 12 bytes of `SHA-256(userId UTF-8)`;
  - empty userId → exception.
  (The GS3 CN doc's "fixed nonce `1C7C8BDB4E02…`" is superseded by this
  derivation — it must have been one captured userId's output. Note the
  trailing zeros in that constant fit neither branch cleanly, so treat
  the doc value as unverified.)
- **Auth success criterion** (vendor parser): `u16reply_ack_type == 0xC0E3`
  **and** `u8reply_ack_resule == 1`. The captured cmd-0 frame fails both.
- **BindIn identity field** = the same `userIdBytes(userId)` (the Java
  parameter is named `deviceId` but carries these bytes), with
  `timestamp` = current/server-adjusted unix seconds.
- **Sens fields** (0x38/0x34) = the 4 ASCII characters of the sensitivity
  code string (trimmed, `0x`/spaces stripped, upper-cased), exactly as
  JugglucoNG's sensitivity short codes look. The vendor substitutes
  binary zeros for malformed codes; our core returns null instead —
  reject invalid codes at the integration boundary, never activate
  with a fabricated sensitivity. Provenance in our driver: only the
  `(240)` field of a scanned UDI label (its last 4 characters — the
  tail of the printed connection code, e.g. `TV9X**458C**` → `458C`)
  is persisted as the sens token at setup; Bluetooth-list and manual
  setups carry none, so activation stays disabled for them. The token
  is passed through as ASCII without requiring the legacy numeric
  sensitivity decoder to accept it.
- **GS1 Pro activation is the with-sensitivity variant**: the flow checks
  the model number (from `0x2A25`) against prefixes `GS1P`/`GS1H`
  (`isGS1Pro`); GS1 Pro → single/dual-sensitivity BindIn, others → none.
  The single-sens coroutine (cmd 0x38) is fully recovered; the dual path
  (cmd 0x34, both sens required) exists in the dispatcher.
- **GetData-effective**: `startIndex` (default 0) and `count`
  (default 10; `count == 0` is displayed as 65535 by the vendor logger).
  The second u16 in `06 39 …` is therefore a **count**, despite the GS3
  CN doc's `00 00` observation.

## 6. TX builders (library-only; no JNI entry in this build)

Present and exported in `libcxm_protocol.so` but unreachable from this
build's Java layer (no `V3ProtocolJNI` wrapper). Formats **[emu]** with
flag 0; flag 1 encrypts identically to §5:

| Function | Plaintext frame |
| --- | --- |
| `sdk_restart(flag, arg, out, cap)` | `03 10 <arg> CRC` |
| `sdk_device_check(flag, out, cap)` | `03 E1 00 CRC` |
| `sdk_powerdown_device(flag, out, cap)` | `03 F6 00 CRC` |
| `sdk_query_dissinfo(flag, out, cap)` | `03 F1 00 CRC` |
| `sdk_get_double_data(flag, a, b, out, cap)` | `06 31 <a u16LE> <b u16LE> CRC` |
| `sdk_get_double_effective_data(flag, a, b, out, cap)` | `06 3A <a u16LE> <b u16LE> CRC` |
| `sdk_set_secretkey(flag, arg, key16, out, cap)` | `13 04 <arg> <key16> CRC` (20 B) |
| `sdk_set_name(flag, namePtr, nameLen, out, cap)` | `<nameLen+3> 11 <nameLen> <name> CRC` |

Quirk: `sdk_nfctag_examinfo(flag, out, cap)` builds the 4-byte SysInfo
subtype-18 query `03 F0 12 CRC` from a `.rodata` constant. In encrypted
mode (flag 1) it encrypts its stack buffer but **never copies it to `out`**
— it returns 4 with the caller's buffer untouched (plain mode copies
correctly) **[emu]**. Treat the encrypted path as a vendor bug; build the
4-byte frame directly if needed.

## 7. RX dispatch (`sdk_spilt_data` via `nativeParseResponse`)

`sdk_spilt_data(in, len, outType*, outBuf, encrypted, deviceType)`:

- `encrypted & 1`: decrypts `in` **in place** with REGISTERED_V3 (the JNI
  wrapper releases the Java array with `JNI_ABORT`, discarding this).
- Copies at most 250 bytes, then dispatches on `cmd = buf[1]`.
- Returns **1** for a single object, the **record count** for glucose
  pages, **0** for deviceType mismatch / empty page, **-2** for null
  arguments, **-3** for invalid cmd/length/CRC **[emu]**.
- On success `outBuf` holds cJSON text: one object, or several record
  objects joined by `,` with no surrounding brackets. The JNI wrapper
  scans out each `{…}` object and returns them as Java strings.

`deviceType`: 1 = GS glucose, 2 = ketone, 3 = KS3 dual (glucose+ketone)
**[emu]**. The wrapper's retry chain (§11) tries encrypted/plain ×
deviceType parses in a fixed order; a GS1 Pro integration should call the
parser with deviceType 1 (and plain as fallback), matching the vendor UI
flow for a glucose-only sensor **[hw]**.

### 7.1 Command dispatch table

| RX cmd | Frame | Meaning | `*outType` | Return |
| --- | --- | --- | --- | --- |
| `0x00`,`0x04`,`0x10`,`0x11`,`0x30`,`0x31`,`0x32`,`0x33`,`0x36`,`0x37`,`0x39`,`0x3A` (len 4) | ACK (§8) | `0xC00D` | 1 |
| `0xE0` (len 4) | ACK, reply type `0xC0E1` | `0xC00D` | 1 |
| `0xE2` (len 4) | ACK, reply type `0xC0E3` (auth) | `0xC00D` | 1 |
| `0x34`/`0x35`/`0x38` (len 9) | active-ACK (§8) | `0xC038`/`0xC039`/`0xC045` | 1 (else -3, type preset) |
| `0xE1` (len 16) | device check (§8) | `0xC035` | 1 (else -3, type preset) |
| `0xF0` | SysInfo reply (§9), subtype at `frame[2]` | `0xC00B + subtype*0x10` | 1 |
| `0x30`/`0x32`/`0x36`/`0x39` (len > 4) | glucose page (§10), deviceType 1/2 (`0x36` = cached) | `0xC033`/`0xC133`/`0xC036`/`0xC135` | record count |
| `0x3A` (len > 4) | dual glucose+ketone page (§10), deviceType 3 only | `0xC136` | record count |
| `0x31`/`0x33`/`0x37` (len > 4) | — | — | 0 |
| anything else (incl. `0xE3`, `0xF1`) | — | — | -3 |

Sensor ACKs carry the **same cmd byte as the request**; the
`u16reply_ack_type` in the ACK JSON is `(requestCmd | 0xC000) + 1` for most
commands (table in §8), mapped by the native parser — there is no `+1`
cmd byte on the wire. This differs from the GS3 CN Kotlin parser, which
assumed `replyType = 0xC000 | ackCmd` **[GS3]**.

## 8. ACKs, device check, active-ACK

**Generic ACK** (len 4): `04 <cmd> <result> <arg> CRC`. JSON:
`{u16reply_ack_type, u8reply_ack_resule, u8error_code}`. `reply_ack_type`
by RX cmd (emulated): `00→0xC001, 04→0xC005, 10→0xC011, 11→0xC012,
30→0xC031, 31→0xC032, 32→0xC031, 33→0xC032, 36→0xC031, 37→0xC032,
39→0xC03A, 3A→0xC03B, E0→0xC0E1, E2→0xC0E3`.

`error_code` is **not** the wire `arg` byte (the raw byte is preserved as
`arg` in our parser). When `result != 0` it is 0. When `result == 0` it is
translated per reply type **[emu sweep]**. Success polarity is per command
in the vendor Java: auth and BindIn succeed only on `result == 1`; the
history ACK (`0xC03A`) likewise treats `result == 1` as success and
`result == 0` (translated error, e.g. arg 5 → error 5 "startIndex ahead
of sensor data or session not released") as refusal **[static: vendor
P9/Bd]**. GS3 EU firmware uses the opposite history polarity in #1053 —
a genuine per-variant divergence (§13.1):

| Reply type | arg → error_code |
| --- | --- |
| `0xC001` (cmd 00) | always 11 |
| `0xC005` (cmd 04) | 5→7, else 255 |
| `0xC011` (cmd 10) | 4→2, 5→6, else 255 |
| `0xC012` (cmd 11) | 4→14, 5→15, else 255 |
| `0xC031`/`0xC032`/`0xC03A`/`0xC03B` | 4→2, 5→5, 6→13, else 255 |
| `0xC0E1` (cmd E0) | 4→18, else 255 |
| `0xC0E3` (cmd E2, auth) | 2→8, 3→9, 4→25, else 255 |

**Active-ACK** (len 9, reply to BindIn 0x34/0x35/0x38):
`09 <cmd> <result> <err> <itime i32> <init_time u8> CRC`.
JSON `{u8reply_ack_resule, u8error_code, itime, init_time}`. `error_code`
is the wire byte only when `result == 0`, else 0 **[emu]**.

**Device check** (cmd `0xE1`, len 16, reply to `03 E1 00 CRC`):
`current1 u16@f2, temp u16@f4, dump u16@f6, ce_voltage u16@f8,
re_voltage u16@f10, current2 u16@f12, result u8@f14, errocode u8@f15`
(CRC at f16; note `result`/`errocode` field names are the vendor's).

## 9. SysInfo replies (cmd 0xF0)

The query (§5) and reply share cmd `0xF0`; the subtype is `frame[2]` and
payload starts at `frame[3]`. A subtype-18 query
(`03 F0 12 CRC`) is built by `sdk_nfctag_examinfo`. Reply type code is
`0xC00B + subtype*0x10`. Field offsets below are absolute frame offsets
**[emu]** (strings are NUL-terminated within their fields). The vendor
parser zero-pads short frames; **our parser deliberately does not** — it
enforces a per-subtype minimum frame size (highest field end + CRC) and
rejects shorter frames as malformed, so a truncated subtype-3 can never
fabricate `iactivation_time = 0` for clock-gated activation. Subtype 13
additionally preserves the raw 12 binding-ID bytes (`ID_raw`) alongside
the string form.

| Sub | Fields (frame offsets) | Struct (vendor name) |
| --- | --- | --- |
| 1 | `u16sens` string f3..6 (4 chars) — deviceType 1/2 only | `sdk_glouse_sens_t` |
| 2 | `u8activation` u8 f3 | `sdk_activation_t` |
| 3 | `u16startover_time` u16 f3; `iactivation_time` i32 f5; `icurrent_time` i32 f9; `ilast_time` i32 f13; `u16last_index` u16 f17 | `sdk_time_t` |
| 4 | `u8storage_status` f3; `u16storage_number` u16 f4; `u8config_times` f6; `u8key_times` f7 | `sdk_storage_t` |
| 5 | `icurrent0` i32 f3; `icurrent1` i32 f7; `itemp0` i32 f11; `itemp1` i32 f15 | `sdk_factory_param_t` |
| 6 | `u8secret_key_num` f3; `p8secret_key1` 16 B f4; `p8secret_key2` 16 B f20 | `sdk_secret_key_t` |
| 7 | `u8reset_iswatchdog` f3; `u8reset_times` f4; `u8reset_synchron` f5; `u16reset_index` u16 f6; `ireset_time_stamp` i32 f8 | `sdk_restart_t` |
| 8 | `lower` u16 f3; `upper` u16 f5 | `sdk_glouse_limit_t` |
| 9 | `state` u8 f3 | `sdk_stal_t` |
| 10 | `state` u8 f3 | `sdk_wtd_t` |
| 11 | `u16sens1` string f3..6; `u16sens2` string f7..10 — deviceType 3 only | `sdk_glouse_ketone_sens_t` |
| 12 | `day` f3 (u8); `max_index` u16 f4 | `sdk_life_t` |
| 13 | `bind_state` f3; `ID` string f4..15 (12 B) | `sdk_id_state_t` |
| 14 | `sn_exist` f3; `sn` string f4..27 (24 B) | `sdk_sn_t` |
| 15 | `device_state` u8 f3 | `sdk_devstate_t` |
| 16 | `OTA_times` u8 f3 | `sdk_otatimes_t` |
| 17 | `init_time` u8 f3 | `sdk_inittime_t` |
| 18 | §9.1 | `sdk_nfc_t` |

### 9.1 Subtype 18 — NFC exam info

`index` f3, `exam_state` f4, `con_state` f5, `nfc_info_state` f6,
`wname_state` f7, `wactive_state` f8, `is_actived` f9, `sens` u16 f10,
`SN` string f12..31 (20 B), f32 unused, `region` string f33..35 (3 B),
`usage_period` f36, `sn_state` f37, `region_state` f38 **[emu]**. This is
the sensor-side record the phone reads after an NFC tap; whether the NFC
tag carries any of it (vs. the sensor merely exposing it over BLE) is
**[hw]** — the native library parses NFC tag bytes only through this
subtype-18 struct and `sdk_nfctag_examinfo` (a query builder, §6).

## 10. Glucose pages

Page frame: `[len] [cmd] [count] [start u16] [records…] [trailer u16] [crc]`,
`len = count*recordSize + 7` (only the CRC byte is excluded from
`len`; total frame size is `count*recordSize + 8` bytes for the 16-byte record). Record `i` has
`index = start + i` and `reindex = trailer + count - 1 - i` (records from
the newest, `reindex 0` = current) **[emu]**. One record per minute is the
family assumption **[GS3]**.

**GS record (deviceType 1/2, cmd 0x30/0x32/0x36/0x39, 16 bytes):**

| Offset | Field | Meaning |
| --- | --- | --- |
| 0 | `temp` u16 | raw temperature |
| 2 | `dump` u16 | raw impedance/dump (vendor name) |
| 4 | `current` u16 | finished glucose, mmol/L × 10 |
| 6 | `display_glucose` u16 (dev1) / `display_ketone` (dev2) | |
| 8 | `algorithm_glucose` u16 (dev1) / `algorithm_ketone` (dev2) | second AES layer, §10.1 |
| 10 | flags A | `trend = b & 7`, `present_cstate = (b>>3)&1`, `algorithm_cstate = b>>4` |
| 11 | flags B | `tstate = b&3`, `dstate = (b>>2)&7`, `algorithm_reserved = b>>5` |
| 12 | `ce_voltage` u16 | |
| 14 | `re_voltage` u16 | |

**KS3 dual record (deviceType 3, cmd 0x3A, 24 bytes):** `temp` u16@0,
`dump` u16@2, `current1` u16@4, `current2` u16@6, `display_glucose` u16@8,
`display_ketone` u16@10, `algorithm_glucose` u16@12, flagsA@14
(`g_trend`/`present_gcstate`/`algorithm_gcstate`, same bit layout),
flagsB@15 (`tstate`/`dstate`/`algorithm_reserved1`), `algorithm_ketone`
u16@16, kflags@18 (`k_trend`/`present_kcstate`/`algorithm_kcstate`),
`algorithm_reserved2` u8@19, `ce_voltage` u16@20, `re_voltage` u16@22
**[emu]**.

### 10.1 Algorithm-glucose layer

`nativeDecryptAlgorithmGlucose` decrypts a byte string **in place** with
AES-OFB, key `11 B8 AB 00 01 4B 2A 5F CB 91 F3 AA 99 27 BF E0`, IV zero
**[emu]** (both constants sit in `.rodata` at `0x5b7bd`/`0x5b7cd` in this
build). The native parser does **not** apply it — it reports the raw
`algorithm_*` u16s, and the Java layer decrypts them via this JNI call.
Which field a GS1 Pro integration should publish (finished `current` vs
decrypted `algorithm_glucose`) is a Java-flow question **[hw]**; see the
GS3 CN discrepancy in §13.

## 11. `nativeParseResponse` retry chain and the captured 5-byte response

The JNI wrapper `nativeParseResponse(data, deviceType)` tries, in order,
stopping at the first parse with result > 0 **[static]**:

| # | Mode | deviceType to parser | Label in vendor logs |
| --- | --- | --- | --- |
| 1 | encrypted | 2 if caller deviceType==3 else 1 | `GS-GLUCOSE-enc` / `UNK-GLUCOSE-enc` / `KS3-KETONE-enc` |
| 2 | plain | 1 | `GS-GLUCOSE-plain` / `UNK-GLUCOSE-plain` / `KS3-KETONE-plain` |
| 3 | encrypted | 2 | `UNK-KETONE-enc` |
| 4 | plain | 2 | `UNK-KETONE-plain` |
| 5 | encrypted | 3 | `UNK-DUAL-enc` |
| 6 | plain | caller's deviceType | `UNK-DUAL-plain` |

**The captured GS1 Pro response.** In the field log
(`juggluco-connection-SIBID22605TV9X-20261211-150909.txt`), every V120
auth attempt draws the identical 5-byte reply. Under the old driver it
RC4-decrypts to nonsense (`3A 6B 85 B0 A8`, rejected on length). Under
`REGISTERED_V3` with IV = reversed BLE MAC + 10 zeros it decrypts to a
valid frame — verified by direct emulation of `AesFixedIvXorWithKey`
re-encrypting it byte-for-byte **[emu]**:

```
wire:      1D 9C EA 69 A0
plaintext: 04 00 00 00 FC      len=4, cmd=0x00, result=0, arg=0, crc=0xFC
```

Parsed by `sdk_spilt_data` (deviceType 1): result 1, type `0xC00D`,
`{u16reply_ack_type: 0xC001, u8reply_ack_resule: 0, u8error_code: 11}`.
I.e. the GS1 Pro firmware, fed a V120 RC4 auth packet it cannot validate
under V3 framing, answers with a generic **cmd-0x00 error ACK**
(REGISTERED_V3-encrypted). It is invariant across auth variants because
the sensor never gets as far as checking them. Do not accept this frame as
a successful authentication under any circumstances.

## 12. To confirm on hardware

1. **Registration pair the firmware accepts.** The Java side is now
   known (§4): appKey from SdkConfig by productLine+region, appId =
   package name. Still unknown: the GS1 Pro appKey value, and whether
   the firmware derives its expected session key from that same
   (blob, appId) pair or from a fixed flavour pair. Capture via Frida
   on `nativeRegisterKey` (likely pre-login) or trial against hardware.
2. **Java session sequence beyond activation**: SysInfo subtypes queried
   during connect, when BindIn runs vs. AuthId (the recovered activation
   coroutine checks "already activated" state first), GetData cmd
   (0x30 vs 0x39) and timers. The connection-manager dex is only
   partially recovered.
3. **Which cipher the sensor accepts first** (REGISTERED_V3 vs PLAIN
   fallback) and whether it ever expects the V2/RC4 fallback the GS3 CN
   Java flow has — the native parser here cannot read RC4 replies at all.
4. **userId choice for a third-party driver.** Auth nonce and BindIn
   identity are both `userIdBytes(userId)` (§5.1). A JugglucoNG driver
   must pick a stable userId; whether the sensor accepts first-bind from
   an arbitrary userId (and rejects rebind to a different one) is [hw].
5. **Glucose record interpretation on GS1 Pro firmware** (§13): the
   native parser's 16-byte layout vs. the GS3 CN Java layout, and which
   of `current` / decrypted `algorithm_glucose` is the finished value.
6. **Live vs history**: which cmd (0x30/0x32/0x39) carries live readings
   on GS1 Pro, the trailer semantics, and the record interval.
7. **NFC**: subtype-18 contents vs. an actual NFC tag dump (does the tag
   carry SN/key material, or only trigger the flow?).
8. **MTU/fragmentation**: the 38-byte auth write and page reassembly over
   the default 23-byte MTU (stream ciphers make prefix decryption valid).
9. **GS3 EU divergences** (§13.1): numeric account-ID padding, subtype-3
   prefix byte, F1 info replies, history second-field semantics, record
   cadence/forwarding gates — settle each against GS1 Pro captures
   before adopting GS3 EU session policy wholesale.

### First-build protocol (experimental GS1 Pro driver)

Implemented as `SibionicsGs1ProBleManager` + `SibionicsGs1ProSession`
(variant `GS1PRO_CN`, QR/Bluetooth setup, CN→EU→PLAIN registration
candidates, persistent generated userId). Hardware round 1 confirmed:
CN REGISTERED auth succeeds first attempt; advertised identity is the
QR-derived `D22605TV9X`; 0x2A24 reports `GS1p-…`; 0x2A25 reports the
protocol-order MAC (`B7:7F:87:E2:5A:F1`), **not** the UDI (21) serial —
identity verification therefore uses advertised identity + model +
protocol-MAC consistency, never (21) vs 0x2A25 equality. The sensor
reported `iactivation_time=0` (factory-new) and refused history until
activated. Display-field readings are stored to Room + native mirror
for graphs with all three fields logged. The driver follows the
established Sibionics lifecycle (current snapshot, Room current row,
standard live path); an explicit validation gate
(`isGs1ProValidated`, default false) holds unvalidated readings to
on-device presentation only — no alarms/AID/external publication,
native `noExternalOutput` flag set — until hardware validation opens
it. Storage is gated on positively
verified identity (advertised-identity/bound-address match plus
serial or protocol-MAC consistency): unverified connections are
diagnostic/read-only only, and there is no automatic discovery
fallback — a record with no derivable identity (manual serial entry)
connects only after explicit Bluetooth selection. The storage
cursor advances only when both the native mirror and Room writes
succeed; any failure reconnects without advancing, and a failed
generation blocks later pages so no page can advance the cursor past
an earlier failure (on Wear, which has no Room bridge, the native
mirror alone is the store). Only authoritative sensor-clock anchors
(clock `iactivation_time` / activation ACK) are used and persisted —
estimated anchors are never committed. The native shell carries the
per-sensor `noExternalOutput` flag (independent of managed family,
which stays SIBIONICS): every native history consumer — Nightscout
uploader, web feed/server, LibreView predicates, multi-sensor
exports — skips flagged sensors, so unvalidated readings cannot
leave the device via the mirror or Room-side native history. The protocol below is what that build
executes:

1. Generate a persistent random numeric userId once per sensor
   (stored with the sensor record; never regenerated per connection).
2. Read software revision + model number; log them, gate nothing yet.
3. Register trial (blob, appId) pairs (§12.1) and send AuthId
   (REGISTERED first, PLAIN fallback logged); record accept/reject
   per pair. No retries with different identities in one session.
4. Query SysInfo subtype 3 (clock) **before** any BindIn. If
   `iactivation_time != 0`, treat the sensor as activated: attach
   read-only, do **not** rebind or reactivate.
5. Only on a factory-new sensor (`iactivation_time == 0`): BindIn
   single-sens (0x38) with the stored userIdBytes and the sensitivity
   code from the user's label/QR — never an invented default. If no
   sensitivity code is available, stop and log; do not activate blind.
6. Stream pages logging **all three** glucose fields (`current`,
   `display`, decrypted `algorithm`) plus index/reindex/flags and
   wall-clock arrival times, publishing nothing externally. From this,
   settle cadence (index vs. time), which field is authoritative,
   sentinel values, and warmup behaviour before any values are shown
   as glucose.

## 13. Comparison with the GS3 CN work (`feature/GS3`)

The GS3 CN driver notes (`docs/sibionics-gs3-cn-protocol.md`, from the
older CN app's Java) describe the same fundamental protocol — this build's
`sdk_*` cluster *is* that protocol's native implementation, now also
exposed to GS1 Pro via `V3ProtocolJNI`. Shared, verified here:
len/cmd/CRC framing, REGISTERED_V3 (master-key AES-OFB, MAC IV), session
derivation and CN session key, userIdBytes identity derivation (§5.1),
glucose key, AuthId frame shape, BindIn 0x35, SysInfo query shape,
GetData-effective 0x39.

Differences found (native GS1 Pro build vs. GS3 CN Java notes):

| Area | GS3 CN notes [GS3] | This build [emu] |
| --- | --- | --- |
| Frame cipher fallbacks on RX | plain → current → REGISTERED → zero-IV → RC4 | only REGISTERED or plain (per parse attempt); zero-IV/RC4 rejected |
| V2 fallback commands (Auth 0x01, GetData 0x14, IdBind 0x13, Time 0x03, Activate 0x0F) | used after V3 auth fails | **absent** from this build's V3 JNI surface |
| ACK reply type | assumed `0xC000 \| ackCmd` | per-cmd table (§8); sensor repeats request cmd |
| Glucose record | glucose×10 AES-layered at +4..5; trend at +14 | `current` raw at +4; trend bits at +10; `algorithm_*` at +8 (layer in §10.1, applied by Java) |
| SysInfo replies | subtypes 15/1/7 only; cmd F0 or F1 accepted | subtypes 1..18 (§9); cmd F0 only (F1 rejected) |
| BindIn variants | 0x35 only | also 0x38 (1 sens field) and 0x34 (2 sens fields) |
| GetData | 0x39 (V3) / 0x14 (V2) | 0x39 effective / 0x30 single / 0x31+0x3A double (library-only) |
| Auth/BindIn identity field | fixed nonce `1C7C8BDB4E02…` | `userIdBytes(userId)` derivation (§5.1); auth success = reply `0xC0E3` + result **1** |

Whether the GS3 CN *firmware* record layout genuinely differs from
GS1 Pro's, or the older Java parse was simply reading a different
firmware's records, is exactly hardware-checklist item 5. Do not merge
the two drivers' record parsers until a GS1 Pro capture settles it.

### 13.1 Comparison with GS3 EU (#1053)

PR #1053 is a managed AES-OFB V3 implementation for GS3 EU (derived from
the independent SibionicsKit captures, not from the vendor Java). Its
core (`drivers/sibionics/gs3/`, unwired at head) corroborates most of
this spec — same transport key, same frame, same AuthId/BindIn shapes,
same 16-byte record layout, auth ACK requiring status 1, and an
XOR `0x2CFC` algorithm mask that is exactly the first two AES-OFB
keystream bytes of §10.1. Session policy there is capture-derived:
firmware-generation gate (`_V3.` in software revision), clock-gated
activation (activate only when subtype-3 `activationSeconds == 0` and
none known; otherwise attach read-only; clock timeout also attaches
read-only), history cursor handling, and forwarding gates
(`display < 0xFF00`, `display >= 10`, not `presentCState`,
`index % 5 == 0`, warmup/wear windows, `mmol = display/10`).

Discrepancies to settle on hardware before consolidating (do not paper
over them by merging code):

| Area | #1053 (GS3 EU) | Vendor Java / this build (GS1 Pro) |
| --- | --- | --- |
| Numeric account-ID padding | BE u64 in bytes **[0..7]**, zeros after (`encode("12345")` = `…30 39 00 00 00 00`) | BE u64 in bytes **[4..11]**, zeros before. Direct conflict; #1053 tests are synthetic self-consistent, so treat theirs as unverified. If the sensor treats the 12 bytes as opaque, either works standalone — takeover/interop differs |
| MAC byte order | caller-supplied bytes used verbatim for IV + auth payload | `E5.a(macString)` reverses pairs (protocol order) for both |
| History 2nd u16 | always 0 ("mandatory") | Java passes a **count** (default 10) |
| History ACK polarity | `status 0` = ended/ok, nonzero = refused | vendor Java: `result 1` = success, `0` = refusal with translated error (arg 5 → "startIndex ahead") |
| Subtype-3 clock reply | strips a leading `0x03` byte on the 17+ byte form | vendor parser does **not** strip (values shift by one byte) [emu] — GS1 Pro firmware presumably sends the unprefixed form |
| Info replies | accepts cmd `0xF1` then re-queries | vendor parser rejects `0xF1` (-3) [emu] |
| Cached pages | cmd `0x36` pages | confirmed in vendor parser too (type `0xC036`) [emu] |
| Glucose forwarded | **display** field (record +6), sentinel `>= 0xFF00` = none | Hardware + vendor-app analysis (2026-12-12/13): display valid every 5th record; the vendor app displays it verbatim and feeds decrypted `algorithm` (== display) to its forecast. Whether GS1 Pro firmware internally matches the GS1-classic V115G pipeline exactly remains a hypothesis — what is evidenced is that display is the firmware's emitted calibrated output and decrypted `current` (+4) is a per-minute intermediate biased up to +25% vs display/reference GS1, with no constant ratio or offset. JugglucoNG Auto therefore applies the GS1-classic live delta mechanism (`SibionicsAlgorithmContext.liveValue`) anchored on the firmware display itself: per-minute Auto = decrypted current + delta, delta = (display − current) at the most recent display anchor at-or-before the record (never a future anchor; max correction age 15 records; floor anchor at the watermark persisted with its index; late anchors revise earlier evaluations). Capture quantification (next-tick predictions): raw bias +0.7/+1.9 mmol/L vs delta-carry +0.2/−0.5 mmol/L (n=2 ticks; proportional correction indistinguishable at this sample size). Raw lane = unmodified decrypted current. Warm-up records carry `dstate=2` (normal `dstate=1`) |
| Record cadence | value every 5th record (`index % 5`), 60 s/record timestamps | Confirmed on hardware: 60 s packets (59.5–60.5 s), display every 5th record, anchor + index×60 s agrees with arrival within <1 s |
| mmol→mg/dL | `18.01559` | JugglucoNG family factor is `18.0` — pick deliberately at integration time |

Consolidation shape that falls out of this: one shared V3 codec core
(this file's Kotlin implementation), variant-specific registration
material, session policy (clock-gated activation, forwarding gates),
and glucose-field choice. BLE managers stay separate until the
discrepancies above are settled by captures.

## Appendix: key test vectors

Generated by emulating the vendor library; the reference script asserts
all of them (and more) — `python3 tools/sibionics-gs1pro-v3-reference.py`.
The emulation harness itself is preserved in `tools/sibionics-v3-oracle/`
(`regenerate_vectors.py` re-derives these vectors from a supplied
`libcxm_protocol.so`; `rebuild_packed_dex.py` recovers the Java dexes
from a packed `classes.dex`). The Kotlin core in
`SibionicsV3Protocol.kt` is tested against the same vectors by
`SibionicsV3ProtocolTest` (mobile + wear unit tests).
Test inputs: MAC `F1:5A:E2:87:7F:B7`, IV = reversed MAC + 10 zero bytes,
CN session key, nonce `1C7C8BDB4E02000000000000`.

| Case | Bytes |
| --- | --- |
| AuthId PLAIN | `25 E2 00 F1 5A E2 87 7F B7 47 4B 53 48 47 44 55 30 54 59 41 34 35 36 47 34 1C 7C 8B DB 4E 02 00 00 00 00 00 00 7C` |
| AuthId REGISTERED | `3C 7E EA 98 06 01 DF FC 6D 2C 8D AE 6D A8 C1 ED 5E AF 75 EC 49 F3 B8 D5 C5 34 52 F0 77 3A E7 76 33 22 5E 10 31 37` |
| BindIn (0x35) PLAIN, time `0x11223344` | `12 35 44 33 22 11 1C 7C 8B DB 4E 02 00 00 00 00 00 00 C1` |
| GetData-effective PLAIN, a=`0x1234`, b=`0x5678` | `06 39 34 12 78 56 AD` |
| Stop REGISTERED | `1A 7C EA 74` |
| Captured error ACK (wire → plain) | `1D 9C EA 69 A0` → `04 00 00 00 FC` |
| Glucose layer: `37 00` encrypted | `CB 2C` |
