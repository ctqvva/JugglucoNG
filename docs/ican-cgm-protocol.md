# iCan (SinoCare) CGM — BLE wire protocol notes

Protocol notes for `Common/src/main/java/tk/glucodata/drivers/icanhealth/`, assembled from three
independent sources:

1. the vendor Android SDK (`com.sinocare.cgm.cgm_sdk`, RU build 01.16.01.02 — plain-text dex);
2. driver logs from two live sensor families (`iCGM-t6` sensors, one activated with the vendor app
   and one with ours);
3. a PacketLogger capture of the **official iOS app** talking to a single `iCGM-t3` sensor
   (2026-09-26/27) — the vendor client's own traffic, used to validate the crypto, the history
   flow and the live-notification format.

Written 2026-10-19; §6 and §7 were corrected the same day after a field report from a user whose
`iCGM-t3` stopped serving glucose — the two claims those sections used to make ("byte 7 is a
constant", "a sensor without a code refuses history") turned out to be wider than the evidence. The
calibration fix for this driver is PR #635. The follow-ups first listed in issue #676 were moved
to issue #679 (provisioning) and have since landed: the `F6` warning (#687), live CBC (#694), the
backfill decision (#688) and our own `correctCode` write (#711, retried in #749) — see §6.

**Updated 2026-11-03** for what has landed since: §5, §6, §8, §9 and §11 now reflect the merged
driver instead of the plans of 2026-10-19.

**Conventions.** `TX` = phone → sensor, `RX` = sensor → phone. Handles are the ones the sensors in
those captures actually used, not spec defaults. All multi-byte integers are little-endian unless
stated otherwise. Claims are distinguished where it matters: directly observed bytes, deductions
from the vendor code, and working hypotheses that still need hardware confirmation (marked as such).

---

## 1. GATT map

The sensors expose the standard Continuous Glucose Monitoring service (`0x181F`) plus the standard
Device Information service (`0x180A`), and the vendor overloads some of the standard
characteristics with proprietary opcodes.

| handle | characteristic | access | used for |
| --- | --- | --- | --- |
| `0x0016` | `0x2AA7` CGM Measurement | notify | history batches (`SN…`) and the 19-byte live packet |
| `0x0017` | — CCCD of `0x2AA7` | write | `01 00` (notify) |
| `0x0021` | `0x2A52` Record Access Control Point | write | history requests (`F1 03 …`) |
| `0x0022` | — CCCD of `0x2A52` | write | `02 00` (indicate) |
| `0x0024` | `0x2AAC` (declared UUID) | write | vendor opcodes: auth + lifecycle (`F3`, `F4 10 …`, `F6`, `F7`, `F2`) |
| `0x0025` | — CCCD of `0x2AAC` | write | `02 00` (indicate) |
| `0x001B` | `0x2AA9` CGM Status | read | 6 bytes: time offset + status (see §7) |
| `0x001D` | `0x2AAA` CGM Session Start Time | read | 9 bytes: wall clock + zone byte (see §7) |
| `0x0028` | vendor | read | 2-byte ASCII model family, e.g. `69 33` = `"i3"` |
| `0x002A` | vendor | read | ASCII model, e.g. `"iCGM-t3"` |
| `0x002C` | vendor | read | ASCII sensor serial (24 B, zero-padded in the capture) |
| `0x0035` | vendor | read | 5-byte value, purpose unknown (`64 XX XX 16 00`) |
| DIS `0x2A24/0x2A25/0x2A28` | `0x180A` | read | model / serial / software version the driver keys its crypto family off |

`0x0004` (Service Changed) is written `02 00` by the vendor app on every connection; it is not part
of the CGM protocol.

The vendor opcode space is **not** the SIG's Specific Ops Control Point protocol — only the
characteristic UUID is standard. Likewise the RACP writes use a vendor opcode prefix (`F1`) instead
of the SIG's opcodes.

## 2. Connection flow (observed, official iOS app, ~65 connections)

```
connect → MTU exchange → service/characteristic discovery
  → TX CCCD 0x0004=0200, 0x0017=0100, 0x0022=0200, 0x0025=0200
  → RX identity reads: 0x0028 ("i3"), 0x002A ("iCGM-t3"), 0x002C (serial), 0x0035 (5 B)
  → RX 0x001B (CGM status) and 0x001D (session start time)
  → TX 0x0024 F3                 RX 06 F3 01 <4 B challenge>
  → TX 0x0024 F4 10 <16 B token> RX 1C F4 01 (accepted) | 1C F4 02 <payload> (rejected)
  → TX 0x0021 F1 03 <subtype> 01 <offset u16>      (history request)
                                 RX 0x0016 SN…        (encrypted batch)
                                 RX 0x0021 06 00 F1 01 (RACP complete)
  → at the next 3-minute boundary: RX 0x0016 19-byte live packet
  → disconnect
```

Nothing else is written in steady state: no code-state read, no calibration, no lifecycle command.

## 3. Authentication

* `TX 0x0024 F3` → `RX 06 F3 01 <challenge:4 B>`. The challenge is the session nonce; every
  encrypted frame in the session is IV'd from it (§9).
* The reply token is `F4 10 <16 B>`: AES-128-CBC/PKCS7, keyed with the auth key of the sensor's key
  family, IV = challenge-derived. The plaintext is 14 bytes — `F4 0C <12-byte user id>` — padded to
  16 by PKCS7 (`ICanHealthParser.deriveAuthToken`, `buildAuthPlaintext`). Getting this layout wrong
  (e.g. omitting the `F4 0C` prefix) yields a different token and fails authentication.
* `RX 1C F4 01` = accepted. `RX 1C F4 02 <payload>` = rejected; the payload carries the user id the
  sensor expects, which is what `ICanHealthParser.recoverUserIdFromAuthReject` uses to recover from
  a sensor that was started by a different app instance.
* The user id is an activation fingerprint: a sensor that has never seen a token accepts the first
  one it is given, and later rejects other ids. This is what lets the driver tell "started by our
  app" from "started by the vendor app" independently of `F6` (§6).
* The vendor app authenticates on every connection; auth is *not* part of provisioning.

## 4. History

### 4.1 Requests

```
TX 0x0021: F1 03 <subtype> 01 <offset u16 LE>
```

* `subtype 02` = glucose records, `subtype 01` = "original" records (glucose + current + temperature).
* `offset` is the **sequence number**, which equals minutes since the session started; the sensor
  produces one record every 3 minutes, so sequence numbers advance in steps of 3.
* `F1 01 <n>` is the vendor's "report all records" variant.
* Results come back as an indication on the RACP characteristic:
  `06 00 F1 01` = completed, `06 00 F1 02` = not supported, `06 00 F1 06` = no data,
  `06 00 F1 0A` = failed — see §6 for the one case that matters.

### 4.2 Batches

A batch arrives as a single notification on `0x2AA7`:

```
53 4E <size-3> 2A 52 <subtype> <ciphertext> <trailer>
```

The ciphertext is AES-128-CBC/PKCS7 with the session IV (§9) under the glucose key (`subtype 02`) or
the original-history key (`subtype 01`); the plaintext is

```
55 <baseSeq u16 LE> <records…> AA   + PKCS7 padding
```

Records are fixed-size: 2 bytes for `subtype 02`, 4 bytes for `subtype 01`.

* glucose record: `low | ((high & 0xF) << 8)` in hundredths of mmol/L; the high nibble is not part of
  the value. Some firmware needs the "direct" 16-bit form instead (`usesDirectSnHistoryGlucoseEncoding`).
* original record: current (u16) + temperature (u16, tenths of °C). The current field is **not** a
  plain glucose unit: the vendor XORs each byte with `0x88` and reads the result as a 5-digit
  supplier-formatted number (`decodeCurrentValue`; kept for internal use only).
* SN batch records are not obfuscated during warm-up: the official app's own stream shows the same
  low values at the start of a session, with the plain decode. The warm-up XOR (§5) applies to the
  live frame and to the single 16-byte encrypted history record.

### 4.3 Offsets and backfill

The vendor app requests from **its own last-known offset**, not from "now", and the sensor serves
holes behind the live edge. In the capture, the counter already read 42 while the request offset was
30, and one batch returned records 30, 33, 36, 39, 42. Subtypes 01 and 02 are tracked as two
independent tails, so one can lag the other.

NG requests from the earliest known missing slot, or from the first slot after its stored
edge. It records gaps before publishing the latest live edge and uses existing stored timestamps
to reconstruct interior gaps after a restart. Confirmed legacy timezone repair uses a separate
request and can accept overlaps. See [the history and BLE investigation](ican-history-recovery.md)
for release behavior, retry rules and the Android capture.

## 5. Live notifications

The 19-byte notification on `0x2AA7`:

```
<seq u16 LE> 02 <16-byte ciphertext>
```

Decrypted with AES-128-CBC/PKCS7, session IV, glucose key:

```
0D 80 <value 2 B> <seq u16 LE> 01 00 00 00 00 00 00 | 03 03 03
 │  │  │           │             │                     └ PKCS7 padding
 │  │  │           │             └ constant 0x0001 ("one new record")
 │  │  │           └ same sequence number as the outer header
 │  │  └ value field at `[2:4]` — see below
 │  └ 0x80 (launcher state: running)
 └ 0x0D = 13 = 16 − 3
```

* Verified against the capture: challenge `F1 18 6B D2` decrypts one `iCGM-t6` notification to
  `0D 80 0D 02 48 03 01 00 00 00 00 00 00 03 03 03` — six zero bytes, not seven.

* On `iCGM-t6` the value field is the glucose, in the same encoding as a history record: it matches
  the history record with the same sequence number exactly (verified against a batch decrypted from
  the same session).
* During warm-up (sequence below the profile's `warmupMinutes`, 120) the value field is XOR-obfuscated
  with two consecutive bytes of `LEGACY_HISTORY_GLUCOSE_XOR_TABLE_{OLD,NEW}`, starting at offset
  `challenge[0] % 62` — the **first** byte of this connection's `06 F3 01` challenge.
  `ICanHealthParser.decodeHistoryGlucoseBytes` undoes it.
* The live frames captured from the official app on the (global) `iCGM-t3` all fall inside warm-up
  (seq 18…117), which is why they first looked like a nonce with no relation to history. Undoing the
  XOR keyed on `challenge[0]` turns them into the history record at the same sequence exactly:
  seq 18 under `30 13 AA 84` → 5.97 mmol/L, seq 117 under `F8 93 7B 8C` → 3.85 mmol/L. The driver
  keyed the offset on `challenge[3]` from May 2026 until #731, which made every warm-up live reading
  wrong — in range and plausible at low glucose, out of range and discarded at higher glucose.
* The driver used to decrypt this frame with AES/ECB — that happened to preserve the glucose field
  (the IV only touches bytes 1/6/10/15) but corrupted the parsed `statusByte` and `currentValue`, and
  made the logged "flags" byte `0x80 ⊕ challenge[0]`. Fixed to CBC/PKCS7 in PR #694, with captured
  vectors as regression tests (`ICanHealthLiveCbcVectorTests`).

## 6. Provisioning: `correctCode`, and what a refused history request means

* A per-sensor calibration table (`correctCode`, 25 floats) is handed out by the vendor's server for
  a sensor serial and written into the sensor during the vendor app's activation/binding. Whether
  the **sensor** itself requires it for history is not established — see the confound below. The
  state is readable: `TX 0x0024 F6` → `RX 1C F6 01 <lo> <hi>`; `0xFFFF` means "no code written".
  Observed written values: 500, 510, 530, 600, 570 on a provisioned `iCGM-t3` (`1C F6 01 3A 02`),
  590 after the vendor CE activation of 2026-10-20, and 400 after our own write
  (#744); treat any value other than `0xFFFF` as provisioned. The value is the installed
  table's `x13` × 1000 (590 ↔ `x13 = 0.59` in the vendor SDK log, 400 ↔ the `0.40` our driver wrote); the
  sensor details show it as `F6 0x…, x13 …` (`ICanHealthConstants.formatCalibrationMarker`).
* The vendor app never asks for history before that code has been written — the gate is in the SDK
  (`hasWriteCorrectCode`, `onPrepareReadHistoryData`, `onWriteCorrectCodeCompleted`) — and the write
  happens during activation/binding, never during normal sync: the iOS capture contains no `F6` read
  and no `F2/F7` write at all, and history works there because the sensor was provisioned before the
  capture started.
* On the sensor side a refusal is `RX 06 00 F1 0A` (legacy `01` family: `06 00 01 0A`), i.e. status
  `0x0A` = "operation failed" rather than `0x06` = "no records found". What can be said about the
  In the early logs, frequent refusals were correlated with an unprovisioned sensor and a request
  from offset 3 on an advanced session. Those two conditions were confounded. The later #744
  trace shows an unprovisioned iCGM-t3 at day seven returning 3,171 records from the same
  offset. Identical i6 firmware also gave different outcomes on different transmitters (#242).
  The response identifies a refused request. It gives no reason for the refusal. #678 used
  a one-time live-edge retry, which could fill the tail while leaving the original hole.
  NG now defers the original range after refusal.
* Independent of that: the code table comes from the vendor's server, and the write into the sensor
  is implemented by packed (ijiami) native code — but both halves are more reachable than an earlier
  revision of this section claimed. The API paths and the data model are readable in the RU SDK
  (`sino-deviceaccess/sdk/authentication|check-device|cgm-code-encrypt`, a 25-float JSON code), the
  chunker uses the sensor's own `0xF3` challenge. The vendor passes the whole
  7-byte notification and the launcher-selected key family into the chunker.
  The write sequence is visible in Java, and the native packer can be invoked
  offline. On hardware, read `F6` to check the installed state. The vendor
  app's lifecycle operations act on the account's bound device.
* **What the driver does now.** It reads `F6` after auth and warns when it is `0xFFFF` (#687). For a
  fresh sensor with the full 13-character box serial it looks up the per-serial table
  (`ICanHealthCloudCode`), builds the three `F2 10 <16 B>` chunks itself (`ICanHealthCorrectCode`,
  `x13` from the box serial as the vendor SDK does) and writes them, each acked `1C F2 01` (#711).
  A lookup that returns the vendor's generic fallback table is never written. A sensor that already
  holds a table is not touched, except for the stall rescue below. Some unprovisioned sensors have
  stopped producing after about a week, and writing a table into a stalled one has revived it, so the
  driver retries the write (up to three attempts per stall, 20 min apart) while a sensor with a table stays
  silent for 10 min (#744, #749; `ICanHealthProvisioningPolicy.repairDecision`). That the factory
  `x13` gives correct glucose is not established: on the one sensor with a confirmed match the
  readings still ran high (see `ICanHealthProvisioningPolicyTests`).
* The cloud half of that plan is mapped as of 2026-10-19 (tracked in #679). All of the SDK's endpoints
  are plain `GET`s; `sino-deviceaccess/sdk/cgm-code-encrypt` takes `deviceSn`, `key`, `timestamp`,
  `sign`, and the server rejects the call without `deviceSn` and then `sign`. `sign` is an MD5-family
  digest over `appId=…&deviceSn=…&timestamp=…&key=…`, where `appId` and `key` come from native getters —
  the one piece with no readable implementation, so a capture of one real fetch is the remaining
  evidence. The response is doubly encrypted: `data.k` RSA-decrypts (1024-bit, PKCS#1; the public key
  is a literal in the SDK) to an `aesKey` string, and `data.v` is AES/CBC/PKCS7 with that key and its
  first 16 characters as the IV; the plaintext is `{"code":200,"data":{"code":"<25-float JSON>"}}`.
  Auth-family requests sign with `lowercaseHex(MD5(joined fields + "&salt=" + nonce + millis))` and
  carry an `appSignature` that is the uppercase-hex SHA1 of the APK signing certificate. None of this
  gates the write path: the hardware test writes a table directly and reads `F6` back. The vendor CE
  activation capture (2026-10-20) shows the order `1A` → session start time → three `F2` → RACP,
  with no `F7`, and `F6` first reads the new value at the next bind ~64 s later; an `F6` of `0xFFFF`
  read straight after the last `F2` ack is therefore not proof that the write failed.

### 6.1 CN i3, firmware 3.2.9 / software V01.00.07.00_B0006

The December 4 field trace covers two `iCGM-t3` sensors. Both received a 25-float
per-serial table that passed NG's generic-table check, and both authenticated. The
second sensor accepted `1A` and returned the written session time. Every one of
the 539 observed `F6` replies contained `FFFF`, with zero complete F2 chains.

| Trace event | First sensor | Second sensor |
|---|---:|---:|
| Chunk 1 scheduled in the GATT queue | 146 | 380 |
| Chunk 1 logged at GATT dispatch | 145 | 379 |
| Chunk 1 returned `1C F2 02` | 139 | 364 |
| Chunk 1 returned `1C F2 01`, then chunk 2 returned `1C F2 02` | 1 | 2 |
| Logged chunk 1 dispatches without an F2 result on that link | 5 | 13 |

NG logs a dispatch before calling Android's GATT write API. The peer's F2
reply is the confirmation of packet delivery in this trace.

#### Vendor provisioning key selection

The RU SDK's F2 call passes two independent flags into its profile builder and
packer. The profile builder selects 25 values when the BLE launcher serial's
hexadecimal field `substring(14, 16)` is `01`. It selects 15 values for the
observed `00`. The packer selects its newer key path when
`substring(10, 12)` is in `04..07`. The October 20 CE capture had selector
`07`. Both affected sensors have selector `03`, which selects the older
packer branch in the RU SDK. These fields come from the BLE launcher serial.
The short factory serial still supplies the box coefficient `x13`.

The Android 13 offline probe used the vendor builder and packer from
`luch-ru-cgm-0.1.0-vc39.apk` (SHA-256
`956f2e3f8454f9ffbf4a2cfd0a000834b34921df03adac7dccbe647a1fc8e5a4`).
With two synthetic factory serials, a synthetic table and three challenges per
serial, the 15-value profile produced three `F2 10 <16 B>` writes in both key
families. Changing only the family changed all three payloads in every case.
The probe's independent implementation of NG's encoding matched the newer
branch on all 18 chunks and the older branch on zero. The 25-value profile
produced five chunks for both families. The RU builder derived `x13` from
the short factory serial in both profile sizes.
Both launchers received the CE-verified newer-key encoding in the field
trace. This mismatch is the leading explanation for the F2 failures.

#### Partial acknowledgements and timing

Offline replay of the captured CE F2 bytes and all 527 logged NG dispatches
verified their fixed and challenge-dependent slots with NG's CE encoder.
The three first-chunk successes carried the same normalized first-block
profile as each sensor's rejected packets, using different challenges. Both
observed second chunks for the second sensor also normalized to the same
profile. The three successes were on authenticated reconnects, three logged
seconds after `F6`. Many first-chunk failures also occurred three seconds
after `F6`. Two successes had four RACP refusals before F2. In the third,
RACP traffic interleaved before chunk 2 reached GATT dispatch. The first
two proceeded from chunk 1 acknowledgement to chunk 2 dispatch in the same
logged second. The CE capture did that in 9–10 ms, compared with NG's
configured 250 ms queue delay. The field log has one-second resolution.
The traces establish `02` as a negative F2 result under NG's acknowledgement
handling. They give no device-side reason for it or for the three partial
successes.

The second activation ran on 1.3.3-Alpha. The table arrived in the same logged
second as the successful `1A` and session-time write. NG waited for its
20-second cloud-fetch recheck and then its three-second F2 delay. CE sent F2
3.04 seconds after its start acknowledgement. The effect of that difference
on a fresh CN activation remains open. The first CN activation F2 was
rejected before that link issued RACP, and later prompt reconnect writes
failed with and without preceding RACP traffic.

#### Retries and remaining evidence

On explicit rejection NG clears the in-flight chain. A new authenticated
`FFFF` read can immediately arm the ordinary provisioning route again.
The 20-minute stall-repair gate applies to a sensor with a table already
installed. It is bypassed on the ordinary route, even though dispatch records
the last write time. The shortest observed gaps between first-chunk dispatches
were 14 and 11 seconds, respectively. A cached table also clears the cloud
pending notice when the chain is armed, before a positive F6 readback.

The two releases in the trace logged 2,150 active RACP failures, plus four
wire-level `0A` indications outside that count. Their history client tried
both command families and retried at the live edge. The current driver's
history recovery changes from #1063 are separate from F2 rejection handling.
The sensor counters continued to advance after NG began rejecting out-of-range
values. The second sensor still reported 47% battery. The trace cannot
establish that missing calibration caused the upward drift or quantify
the battery cost of the retries.

The locally available CN artifact is `com.sino.care` 2.4.0 (47), SHA-256
`e05f2d17788201534af1fb7a8c8f97c0a363b7fb5c9960e38cbd626db7708279`.
Its packed DEX did not expose the F2 packer statically. The app crashed
with `SIGSEGV` during offline startup on Android 13 on two launches, before
the packer could be exercised. A successful CN vendor trace or direct encoder
output with a known profile, launcher serial and challenge would establish
whether its older branch matches the RU reference. A successful write should
be verified with all F2 acknowledgements and later F6 readback. The reference
and trace replay were performed offline.

#### Factory provisioning change

The three-chunk encoder selects the F2 key using the same raw launcher
serial field as the RU SDK. Auth, measurement and software calibration
continue to use their existing paths. The old and new F2 keys share the
same challenge mixing, fixed-point packing and framing. The regression
fixture `Common/src/test/resources/ican/provisioning-key-families.json`
contains all 36 vendor packets from six synthetic profile/challenge cases
in both key families. These vectors come directly from the pinned RU
vendor packer. The existing encoder vectors also cover the newer key.

An explicit F2 rejection backs off for 1, 2, 4, 8, 16, 32, then 60 minutes
between attempts. The deadline is scoped to the factory serial and survives
reconnects in the running process. A completed chain clears its rejection
streak. The installed-table stall repair retains its separate eligibility
and attempt limits. A cooldown expiry can retry via the queue on the same
eligible connection, or on a later authenticated reconnect. It requires no
new sensor session.

On a new sensor, the provisioning window opens after the `1A` success queues
the session-time write. On a running sensor, authenticated setup opens the
window. A matching cloud cache commit wakes the transport handler for the
current GATT connection and challenge. The first F2 stays on the serialized
queue and waits until at least three seconds after the window opened, so a
fast fetch can use the original window and a later fetch can proceed promptly.
The existing deferred cache check covers fetch completion without a valid
table. No provisioning timer sends BLE writes directly.

Hardware confirmation requires updating the installed phone app in place,
keeping the existing sensor registration and session. On a matching CN i3,
check for all three `1C F2 01` replies and then an `F6` marker other than
`FFFF` at readback or a later bind. Record any rejection stage and delay
before the next attempt. Vendor packet parity and queue tests establish
offline behavior. CN acceptance, glucose accuracy and recovery of an
already-affected sensor remain unverified on hardware.

### 6.2 Captured vendor activation (2026-10-20, CE `iCGM-t3`)

The first HCI capture of a vendor-app activation (CE 01.17.00.19, fresh `iCGM-t3`, SW 3.2.8 / HW
V01.02.01.00_B0001) settles the write sequence:

| t (relative) | Frame | Result |
|---|---|---|
| +0.7 s | `F6` read | `1C F6 01 FF FF` (no code) |
| +28 s | `1A` start | `1C 1A 01` |
| +31–32 s | `F2 10 <16 B>` ×3 | `1C F2 01` ×3 |
| next bind (64 s after the last ack) | `F6` read | `1C F6 01 4E 02` = 590 |

* The payload is **three 16-byte chunks**, 18 bytes per write including opcode and length; each write
  is acknowledged individually. All three fit the default 23-byte ATT MTU, so a large negotiated MTU
  is not required.
* There is **no `F7`** in the activation and no separate commit frame. The SDK's `F7` case is
  `writeInitParameter`, a different initialization path. Completion is tracked by the ack index
  (`hasWriteCorrectCode` when the index reaches `isNewLauncher ? 4 : 2`, i.e. 3 chunks on this device
  and 5 on the new-launcher variant; only the 3-chunk path is captured, the 5-chunk count is inferred
  from the SDK state machine).
* The first `590` was observed at the next bind, about 64 s after the last `F2` ack; there was no
  intervening `F6` read. That establishes when the new state was first *seen*, not that the device
  needs 64 s to commit — an immediate `0xFFFF` read-back after the last ack is therefore not proof
  of failure, and the write result should be kept separate from eventual code-state confirmation.
* The 48-byte wire payload is not the 25×4-byte table. Earlier attempts to decrypt it under CBC
  with the bundled session keys (zero/auth IVs, per-chunk, no padding, no float structure) are
  historical: the F2 writer is AES-128-ECB with the provisioning key over the aux XOR data
  plaintext, not CBC with a session key (`ICanHealthCorrectCode`, §8). The server-supplied table
  behind this capture is still unknown, so it cannot yet be re-encrypted byte-for-byte.

## 7. Session clock

`0x2AAA` (read once per connection) is 9 bytes:

```
<year u16 LE> <month> <day> <hour> <min> <sec> <zone> <dst>
```

* The wall clock is the **local time of the phone that started the session**, not UTC.
* Byte 7 is a zone offset in 15-minute units (`sint8`), and it is **not** a constant:
  * the vendor app's writer hard-codes `20` = +5:00 next to the wall clock (`j2.java:1115`),
    whatever the phone's zone is — an Aug 2026 Android at `+08` reading a vendor-started sensor
    shows `0x14`, and the `0x2AA9` counter contradicts that stored offset by exactly the 3 h that
    `+08` versus `+05` predicts (`drift=179min` in the driver's own warning);
  * every sensor this driver started itself stores its real zone — `0x20` (+08), `0x28` (+10) and
    `0x0C` (+03) in three different logs.
  So `20` reads as "written by the vendor app" *or* "a device genuinely at UTC+5:00", and the
  payload cannot tell the two apart. `parseSessionStartTime` treats `20` as unknown and resolves the
  wall clock in the device zone (PR #635 filters `TIME_ZONE_VENDOR_CONSTANT`) — correct whenever the
  reader is in the writer's zone, off by the difference in the remaining case. The vendor's own reader has a related problem: it reads
  the wall clock as `GMT+8` and never looks at bytes 7–8.
* The stored time is when the app *wrote* it (activation/binding), which is not necessarily when the
  sensor's session started — the count below is relative to the session, not to the write. A CN
  `iCGM-t3` activated by our app stored `10:27:58` while the counter put its session start 2 h 14 min
  later, at `12:42:11`; timestamps derived from the stored time lag the truth by that gap until the
  counter re-anchors them. That is what the driver's "request the whole session again for timezone
  repair" is for — and that request is exactly the refused pattern of §6.
* `0x2AA9` (CGM Status, 6 bytes) starts with the **time offset in minutes** — the same number as the
  history sequence number — followed by status/CRC bytes that our driver ignores. In one capture the
  last byte flipped from `00` to `01` about two hours into the session; the meaning is unconfirmed.

## 8. Crypto summary

Two key families, selected from the sensor serial / software version
(`ICanHealthConstants.resolveBundledKeyFamily`). Each family has a glucose key, an
original-history key and an auth key (`DEFAULT_{OLD,NEW}_{GLUCOSE,ORIGINAL_HISTORY,AUTH}_AES_KEY_ASCII`).

* Everything encrypted in a session uses **AES-128-CBC/PKCS7** with a 16-byte IV built from the
  session challenge: the four challenge bytes go to IV positions 1, 6, 10 and 15, everything else is
  zero (`ICanHealthParser.buildAuthIv`).
* The IV layout is why an ECB decrypt still yielded the right glucose (bytes 2–5 of the record are
  unaffected) — do not read that as evidence that ECB is correct anywhere in this protocol.
  `ICanHealthConstants` carried an outdated header comment claiming "glucose payloads:
  AES-128-ECB"; corrected to CBC/PKCS7 in PR #694.
* The auth token uses CBC/PKCS7 (`ICanHealthCrypto.encryptCbcPkcs7`). The
  `F2` writer uses one AES-128-ECB block per chunk with the launcher-selected
  provisioning key. It mixes the challenge into the plaintext
  (`ICanHealthCorrectCode`).

## 9. Lifecycle opcodes

None of these appear in steady-state traffic from either app:

* `0x1A` — start/session command (the byte our onboarding writes, `CMD_START_SENSOR`; earlier notes
  called it `F5`),
* `F2` — write the calibration table in chunks (three `F2 10 <16 B>` on the captured CE device, five on
  the vendor's "new launcher" variant), each acked `1C F2 01`; completion is the last ack, there is
  no commit frame. Implemented (§6),
* `F7` — the vendor's separate `writeInitParameter` path (ack `1C F7 01`), **not** a commit after
  `F2`; never seen in a capture and not implemented,
* `F6` — read the code state (see §6); requested after every successful auth,
* terminate flows reachable from the vendor app's sensor management, not from syncing; not
  implemented.

## 10. How the evidence was produced

* **Android**: HCI snoop logs from a rooted test phone, filtered to the driver's own log lines
  (`WIRE tx write …` / `WIRE rx notify …` in `adb logcat -s ICanHealth ICanHealthParser`). The
  driver logs both directions, which makes the vendor app unnecessary for protocol work.
* **iOS**: a PacketLogger (`.pklg`) capture. Useful facts when re-parsing one: HCI ACL frames carry a
  5-byte header (type, handle+flags, length) followed by an L2CAP header (length, CID); the ATT PDU
  starts at byte 9. ATT **read responses carry no handle** — pair `0x0A` requests with the following
  `0x0B` responses to attribute values. tshark's CGM dissector hides the vendor payloads, so parse
  the hex dump directly instead of trusting `-T fields -e btatt.value`.
* **Per-frame device attribution** matters as soon as a capture contains more than one sensor: match
  connection handles to addresses from the HCI connection events, then carry that mapping forward in
  time.
* The vendor SDK references in these notes (`j2.java` etc.) come from the RU build's plain-text dex;
  the current "pure iCan" build has the same SDK behind an ijiami-packed dex, so use the RU build for
  reading and the current build for behaviour.

## 11. Open questions

1. Whether the `iCGM-t3` live value field matches history after warm-up as it does during warm-up
   (§5); every captured `iCGM-t3` live frame so far falls inside warm-up.
2. The meaning of RACP `0x0A`. "No correct code" is ruled out as the whole story (§6, experiment 1);
   whether a provisioned sensor limits how far back it serves (experiment 2) is still open. The
   non-`0xFFFF` code states are the table's `x13` × 1000 (§6).
3. The 4 bytes after the time offset in `0x2AA9` (the byte our driver calls `launcherState`; `0x01`
   was seen on a stopped sensor and on the live `iCGM-t3`, `0x00` on working `iCGM-t6`s).
4. The vendor's `0x0035` read.
5. Whether the sensor serves arbitrarily old history ranges. The `0xFFFF` sensor of #744 served
   offset 3 on a seven-day session, so at least some sensors do. The earlier refusals of the
   driver's "timezone repair" re-read (offset 3, §6) are not explained yet.
6. Whether `0x01` (origin) and `0x02` (displayed) diverge after a fingerstick calibration, and
   whether the live field follows the calibrated value. Needs a capture from a calibrated sensor.
