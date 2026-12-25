# Sibionics GS3 CN — BLE wire protocol and managed driver

Protocol notes for the managed GS3 CN driver in
`Common/src/main/java/tk/glucodata/drivers/sibionics/` (`SibionicsGs3*`). The protocol comes from
static analysis of the Chinese vendor app; nothing here has been confirmed against a live sensor
yet. §8 lists what the first hardware trace must confirm.

**Conventions.** `TX` = phone → sensor, `RX` = sensor → phone. Multi-byte integers are
little-endian. "Vendor" refers to the decompiled vendor driver; where this driver deliberately does
something else, it says so.

GS3 CN is **not** the international GS3 (`Variant.GS3`, legacy native subtype 4, V120/RC4 with the
`com.sisensing.gs3` key). It pairs with the CN app (`com.sisensing.sisensingcgm`), so its session key
is the one the existing CN registration key derives (`GKSHGDU0TYA456G4`), and it speaks the
AES-framed protocol below. It is a separate variant, `Variant.GS3_CN` (id `gs3cn`), with no legacy
subtype. The international GS3 stays on the legacy native path; `SibionicsLegacyMigration` still
skips it.

| Concern | File |
| --- | --- |
| Crypto, framing, packet builders, frame parsing | `SibionicsGs3Protocol.kt` |
| Handshake/streaming state machine (no Android) | `SibionicsGs3Session.kt` |
| Identity MAC from `0x2A25` / advertisement | `SibionicsGs3Identity.kt` |
| GATT, timers, storage, UI | `SibionicsGs3BleManager.kt` |
| Record routing (`createRestoredCallback`), identity persistence | `SibionicsRegistry.kt` |

---

## 1. Transport and identity

| Role | UUID |
| --- | --- |
| Service | `0000ff30-0000-1000-8000-00805f9b34fb` |
| Notify | `0000ff31-…` |
| Write | `0000ff32-…` |
| CCCD | `00002902-…` |

The 6-byte **identity MAC** goes into the auth packet and the `REGISTERED_V3` IV. It comes from
the sensor, never from the BLE address:

1. Device Information `0x180A` / Serial Number String `0x2A25`, read on every connection before
   notifications are enabled. Text forms `AA:BB:…`, `AA-BB-…` and a free-standing run of twelve hex
   digits are accepted; a 6-byte non-text value is taken as the MAC itself.
2. Advertisement: manufacturer data for company `0x55AA`, else service data for UUID `0x5347` —
   the first six bytes of the payload.

The last identity seen is persisted per sensor. With no identity at all the driver does **not**
handshake: it scans the saved address for an advertisement carrying one and retries.

No MTU request is made (vendor behaviour); `onMtuChanged` is logged.

In a December 2026 field trace, discovery took over five seconds and a previously streaming
address temporarily returned success without FF30. A manual reconnect to that same address
restored the full layout and backfilled the gap. Keep only one discovery in flight per link.
Retry a refused, failed or incomplete discovery as in §5. A timeout closes the link before retrying.

If the final attempt completes with an incomplete layout and at least one earlier attempt on
that link did too, reject an unverified address until explicit reconnect. An address that already
exposed FF30/FF31/FF32 to this manager gets one fresh connection instead. Repeated incomplete
layouts then defer to the shared periodic reconnect. A complete layout resets this allowance.
A saved address alone does not establish compatibility, and the identity and handshake checks
still apply on every connection.

Auth frames carry the session key, so their bytes are never logged — only the first two bytes and
the length. (In `PLAIN` the wire bytes are the key itself; the encrypted forms are reversible with
the constants in this file.)

## 2. Framing and crypto

```
byte 0      len    bytes before the CRC
byte 1      cmd
byte 2..    payload
byte len    crc8   (-sum(bytes[0..len-1])) & 0xFF
```

Total length `len + 1`. The whole frame, length and CRC included, is encrypted as one buffer.

| Cipher | Use | Key / IV |
| --- | --- | --- |
| `PLAIN` | first V3 fallback | — |
| `REGISTERED_V3` | default | AES-128 key `01 38 0B 9A 00 5B 02 5D CD 9E C3 99 09 37 AA E8`, IV = MAC + 10 zero bytes |
| `AES_OFB_ZERO` | decode fallback | same key, zero IV |
| `RC4` | V2 fallback | RC4 with the same 16 bytes (the existing V120 master key) |

AES is used as an OFB keystream (`iv = AES-ECB(key, iv)` per 16-byte block, XOR onto the input);
the unit tests pin it to the JCE's own `AES/OFB/NoPadding`. Outgoing frames use the session's
current cipher. Incoming notifications are tried as plain, current, `REGISTERED_V3`,
`AES_OFB_ZERO`, `RC4`; the first buffer whose length byte and CRC agree wins.

Every cipher is a stream cipher, so a frame split over several notifications (only possible on the
default 23-byte MTU) decrypts once its fragments are concatenated. The session holds a full
20-byte notification that does not decode for up to 1 s and retries it with the next one.

Session key `GKSHGDU0TYA456G4`, glucose key `11 B8 AB 00 01 4B 2A 5F CB 91 F3 AA 99 27 BF E0`,
fixed nonce `1C 7C 8B DB 4E 02 00 00 00 00 00 00`.

## 3. Handshake

ACK frames are `04 <cmd> <result> <arg> CRC` (BindIn uses a 10-byte form `09 <cmd> <result> <err>
<itime32> <initTime8> CRC`). On the wire, the sensor echoes the **request `cmd` byte** itself
(confirmed on hardware by `Ack(cmd=0xE2, result=1, arg=0)` and by `libcxm_protocol.so` emulation);
the vendor native parser translates wire `cmd` to an internal `u16reply_ack_type`
(`0x35 → 0xC039`, `0x38 → 0xC045`, otherwise `(cmd | 0xC000) + 1`). On V3, `result == 1` is
success and `result == 0` is refusal (`arg` carries the error code).

| TX | Plaintext | Wire ACK cmd (internal type) |
| --- | --- | --- |
| Auth V3 | `25 E2 00 <mac 6> <session 16> <nonce 12> CRC` | `0xE2`, `result=1` (`0xC0E3`) |
| Auth V2 | `19 01 00 <mac 6> <session 16> CRC` | `0x01` (`0xC002`) |
| BindIn | `12 35 <time32> <nonce 12> CRC` | `0x35` / `0x38`, `result=1` (`0xC039` / `0xC045`) |
| SysInfo | `03 F0 <subtype> CRC` (`03 F0 03 0A`, `03 F0 0F FE`, `03 F0 01 0C`, `03 F0 07 06`) | reply with that subtype |
| IdBind | `0F 13 <seq> <nonce 12> CRC` | `0x13` (`0xC014`) |
| Activate | `06 0F <time32> CRC` | `0x0F` (`0xC010`) |
| Time | `06 03 <time32> CRC` | `0x03` (`0xC004`) |
| GetData V3 | `06 39 <start16> 00 00 CRC` | `0x39` (`0xC03A`), data as `0x39` |
| GetData V2 | `06 14 <start16> 00 00 CRC` | `0x14` (`0xC015`), data as `0x32` |

```
V3: Auth V3 -> SysInfo(3) -> (BindIn if activationTime == 0) -> SysInfo(15) -> GetData V3 -> STREAMING
V2: Auth V2 -> IdBind(seq 1) -> SysInfo(1) -> SysInfo(7) -> Activate -> Time -> GetData V2 -> STREAMING
```

On V3, `SysInfo(3)` (clock query: `startover`, `activationTime`, `currentTime`, `lastTime`,
`lastIndex`) runs before `BindIn`: an already-activated sensor (`activationTime != 0`) or one
whose clock reply is missing/unparsed attaches read-only and skips `BindIn`. Only a valid
`SysInfo(3)` reply with `activationTime == 0` sends `BindIn`.

Auth falls back V3/`REGISTERED_V3` → the same V3 frame in `PLAIN` → V2/`RC4` → failed. A step is
taken when the reply is an unexpected or refused ACK (`result != 1` on V3), when it decodes under
no cipher, or after 5 s of silence (our deadline; the vendor relies on its general watchdog). Pages
and SysInfo replies arriving before auth are ignored, not counted as an answer.

IdBind: result `2` is a sensor bound to another account (fail); `0` continues; anything else
retries once with `seq = 2`, then fails. Other ACKs advance on their type, as the vendor does;
`result`/`arg` are logged. After auth each handshake step has a 15 s deadline; a missed one fails
the connection, and a failed connection retries after 60 s. Every request actually sent gets its
own deadline (the IdBind `seq = 2` retry included); a notification that is ignored does not extend
the current one.

The data request starts at `cursor == 0 ? 1 : cursor + 1`; after each contiguous non-empty page the
cursor advances to the page's highest record index (kept monotonic here) and is persisted with the
sensor.

## 4. Glucose pages

```
len, cmd, count, startLo, startHi, records[count * 16], lastLo, lastHi, crc
len = count * 16 + 7
```

`cmd` is `0x32` (V2, live) or `0x39` (V3, history). Per record `i` (16 bytes at `5 + 16 i`):

| Record offset | Frame offset (record 0) | Meaning |
| --- | --- | --- |
| 4..5 | 9..10 | `current` (1-min uncalibrated intermediate, Raw lane), mmol/L × 10, LE, AES-OFB with glucose key and zero IV |
| 6..7 | 11..12 | `display_glucose` (firmware-calibrated output), plain LE u16, valid every 5th index (`idx % 5 == 0`), `0xFF01` sentinel in between |
| 8..9 | 13..14 | `algorithm_glucose` (repeats last `display_glucose`), AES-OFB with glucose key and zero IV |
| 10 | 15 | V3 flags A: `trend = b10 & 7` (`0` falling rapidly, `1` falling, `2` stable, `3` rising, `4` rising rapidly, `5`/other `NOT_DETERMINED`), `presentCstate = (b10 >> 3) & 1`, `algorithmCstate = b10 >> 4` |
| 11 | 16 | V3 flags B: `ts = b11 & 3`, `dstate = (b11 >> 2) & 7` (`2` warm-up, `1` active) |
| 14..15 | 19..20 | `re_voltage` (`0x2B61` on hardware; not V120 trend flags) |

Index = `start + i`. Age in records: `0x39` → `(last + count - 1) - i`, so the trailer is the
number of records the sensor holds beyond the page; `0x32` → 0 (vendor). A multi-record `0x32`
page is counted back from its newest record here so its readings do not share a minute.

Values of 0 or above 50 mmol/L are dropped. One reading per minute is assumed (the Sibionics
family's interval).

**Timestamps.** A record's time is `start time + index × 60 s`. The start time is derived from the
newest record in the first stored page (`now − age × 60 s − index × 60 s`) and persisted alongside
a minimum valid index (`anchorMinIndex`).
- Forward phone-clock corrections (`> 3 min` on a new live record) advance the anchor forward,
  raise persisted `anchorMinIndex` past already-stored indices, and retain the pre-shift anchor
  (`previousStartTimeMs`) so already-stored indices (`<= cursor`) are never rewritten while missing
  backfill (`cursor < index < anchorMinIndex`) keeps its pre-shift timestamps.
- Backward phone-clock rollbacks (`< −3 min`) keep the anchor fixed while `now` still overlaps
  previously stored minutes (`now < latestReadingTimeMs + 1 min`), holding future-dated pages
  without advancing the cursor or disconnecting. Once `now` moves past `latestReadingTimeMs + 1 min`,
  the anchor re-aligns to `now` and raises `anchorMinIndex` past any colliding indices; missing
  pre-shift backfill stays strictly before the post-shift boundary (`anchor + minIndex × 60 s`) so
  overlapped rollback indices never collide with post-shift minutes.
- Unsolicited `0x32` live pushes only advance `cursor` when contiguous with stored history
  (`startIndex <= cursor + 1`), preventing live pushes during backfill from skipping unstored ranges.
- Validated live readings publish immediately even if Room/native history persistence fails, while
  `cursor` stays behind the failed write for the next stale-data retry.

## 5. Timers

| Timer | Value | Action |
| --- | --- | --- |
| Service discovery callback | 9 s | reconnect on silence |
| Service discovery retry | 3 s, max 2 | retry after refusal, error or incomplete layout (§1) |
| Write callback | 4 s | reconnect (see below) |
| Write retry | 120 ms (25 attempts) | retry a write the stack refused |
| Stale data | 90 s | > 180 s without a page: disconnect; else request the next page |
| Connect callback | 20 s | scan for the saved address's advertisement, then connect (`SibionicsBleManager` value; replaces the vendor's 90 s × 2ⁿ) |
| Advertisement scan | 25 s | after a failed or silent connect, and when no identity is known |
| High priority cap | 3 s after the first notification (+2 s settle) | relax to `BALANCED`; a live reading relaxes it sooner |
| Link watchdog | max(180 s, 3 × 60 s + 15 s) | no notification at all: reconnect |
| Auth step | 5 s | next auth fallback |
| Handshake step | 15 s | fail the connection |

Connection handling deliberately follows `SibionicsBleManager`, not the vendor notes, where they
differ: those values carry fixes learned on real Sibionics sensors that the vendor driver lacks.
Holding `CONNECTION_PRIORITY_HIGH` through a long transfer dropped the link with status 147 about
nine seconds into every connection, and some post-boot Bluetooth stacks will not connect to a saved
address until its advertisement has been seen again. The policy helpers are shared
(`SibionicsSessionPolicy`), and a unit test keeps the three constants equal across both drivers.

Writes are serialised: one in flight, the next after its `onCharacteristicWrite`. The vendor
unblocks the queue after 4 s without a callback; here the connection is restarted instead, because
a write callback carries no identity of its own — a late one for the timed-out write would
otherwise complete whichever write went out next and release later commands early.

## 6. Storage

The native mirror uses `Natives.ensureSensorShellWithCapacity` (21 days),
`setSensorManagedFamily(SIBIONICS)` and `addGlucoseStreamBatchWithRawTemp`. On phones, the driver
also waits for Room to confirm the history batch and the live reading. The anchor, last live
reading and resume cursor are checkpointed after those writes, before live publication through
`processExternalCurrentReading`. If a write fails, reconnect requests data from the last stored
cursor. V3 records share `SibionicsGs1ProStoragePolicy`: the Auto lane anchors to firmware
`display_glucose` every 5th record and delta-carries `current` between anchors, while the Raw lane
keeps decrypted `current` unmodified so the standard Auto / Raw / Auto+Raw / Raw+Auto display modes
work without a local algorithm, journal, or reset. The UI reports the model as "Sibionics GS3" so
the GS3 badge applies.

## 7. Setup

"Sibionics GS3 (China)" is offered in the Sibionics setup. No label or QR format is known for it,
so it is added only by picking the sensor from the FF30 Bluetooth list; the QR scanner, gallery and
manual code entry are hidden for this type, and its record is bound to that BLE address. Scan
matching is exact (address, recorded BLE name, or an advertisement carrying the known identity).

Changing an existing sensor between GS3 CN and another Sibionics type in setup takes effect once
the running driver is recreated (app restart, or remove and re-add), as with the other types.

## 8. Hardware confirmation status

First hardware trace (2026-12-18, `SIBI:AAA263101PZ6`, BLE `D4:02:4F:D2:2C:2E`) settled items
1, 2 and the auth half of 5:

1. **Identity byte order — confirmed.** `0x2A25` returned ASCII `2E:2C:D2:4F:02:D4` (already
   reversed relative to the BLE address). Using it verbatim for both the `REGISTERED_V3` IV and
   the Auth V3 payload was accepted on the first attempt.
2. **Auth outcome — confirmed.** `V3_REGISTERED` succeeded on the first attempt and the sensor
   replied with an encrypted 5-byte ACK `Ack(cmd=0xE2, result=1, arg=0)`. Wire ACKs echo the
   request `cmd` byte (`0xE2`) rather than `requestCmd + 1`, with `result == 1` meaning success
   (`V3_PLAIN` and `V2_RC4` drew generic error `Ack(cmd=0, result=0, arg=0)`).
3. **Record layout — confirmed `libcxm_protocol.so` format (warm-up `idx=9..13` and 8-hour
   post-warm-up `idx=232..709`, `SIBI:AAA263101PZ6`).**
   Live pushes arrive every 60.0 s as `cmd=0x32` (`count=1`, `trailer=0`) and history backfill
   arrives as `cmd=0x39` (`count=8`, trailing partial page `count=3`), matching the exact 16-byte
   `SibionicsV3Protocol` layout (`temp` +0, `dump` +2, AES-layered `current` +4, plain LE
   `display_glucose` +6 valid every 5th index and `0xFF01` sentinel in between, AES-layered
   `algorithm_glucose` +8 repeating last `display_glucose`, `flags A` +10 with confirmed V3 trend
   `0..4` and warm-up `5`, `flags B` +11 with `dstate=2` in warm-up and `dstate=1` active,
   `ce_voltage` +12, `re_voltage` +14 `0x2B61`). `current` diverges from `display_glucose` by up to
   −0.9 mmol/L (`idx=600`: `current=4.5` vs `display=5.4`), confirming the need for
   `SibionicsGs1ProStoragePolicy`'s 5-min display-anchored Auto + unmodified Raw lanes.
4. **GetData V3 ACK — confirmed.** Asking ahead of the latest index (`idx = last + 1`) returns
   `Ack(cmd=0x39, result=0, arg=5)` (same `error 5` "startIndex ahead" polarity as GS1 Pro).
5. **MTU — auth write, 1-record live pushes, and 8-record history pages confirmed.** The link stayed
   on `mtu=23`; 38-byte `auth-v3`, 24-byte `cmd=0x32` live pushes, and 136-byte `cmd=0x39` 8-record
   history pages all reassembled cleanly across 20-byte notifications.
6. **Native mirror ID length — fixed.** 12-char GS3 serials (`SIBI:AAA263101PZ6`, 17 chars) exceed
   C++ `sensornamelen` (16), so native mirroring now uses `SibionicsConstants.nativeMirrorId` (16
   chars) and `SibionicsConstants.matchesId` recognizes that exact truncated alias.
