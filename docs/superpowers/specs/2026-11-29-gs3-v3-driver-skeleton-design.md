# Sibionics GS3 (EU/V3) driver skeleton — design

Date: 2026-11-29
Status: design for approval; no product code is written until this is approved.

## Intent

JugglucoNG currently has a mature GS1/V120 managed driver that computes glucose on the
phone, but the international/EU GS3 is only a dormant `Variant.GS3` registration: no
GS3 wire protocol, no setup entry, no migration. SibionicsKit independently implements
the EU GS3 V3 protocol and has verified it against a real sensor and the vendor app's
own export. This project starts a clean Kotlin driver skeleton for that EU GS3 V3
sensor, using SibionicsKit's verified protocol facts as the specification.

The first PR is deliberately a protocol/session skeleton with green unit tests. It does
not connect to Bluetooth and does not change any existing driver. A later project wires
it into BLE, persistence and setup.

## Goals

- A pure-Kotlin, Android-free implementation of the EU GS3 V3 wire protocol: framing,
  cipher, commands, ACK/reply parsing, record decode, account-id encoding, firmware
  gating and an Android-free session state machine.
- Unit tests pinned to the protocol facts that SibionicsKit verified against a real
  activation capture and the vendor export.
- A structure that a later PR can attach a BLE manager and registry to without
  rewriting the protocol layer.

## Non-goals (this PR)

- No `BleManager`, GATT, Android `Context`, notifications, timers or Room.
- No registry/identity/setup/publishing/native-mirror integration; `Variant.GS3` stays
  hidden from setup and excluded from legacy migration.
- No live-sensor validation and no claim that the driver works end to end.
- No reuse, copy or cherry-pick of the unmerged GS3 CN branch (`SibionicsGs3*`); that
  driver targets a different regional variant and has no hardware confirmation.
- No changes to the existing GS1/V120 `Sibionics*` files or their tests.

## Anti-goals (explicitly rejected designs)

- A cipher downgrade chain (`PLAIN` / `AES_OFB_ZERO` / `RC4`) like the GS3 CN branch.
  Firmware that does not advertise `_V3.` is refused, not probed.
- Unconditional `0x35` bind-in on every connection. The GS3 sensor is single-use;
  `0x35` is activation and is sent only after a clock query proves `activation_time == 0`.
- Treating each one-minute record as a reading. Four of every five records carry
  `0xFF01` (`glucoseNoResult`); only `index % 5 == 0` is forwarded.
- Copying real MACs, serials or account ids from capture fixtures into the repository.

## Constraints

- Single Gradle module `Common`; tests in `Common/src/test/java/tk/glucodata/drivers/sibionics/gs3/`.
  No new Gradle dependency: AES via `javax.crypto`, hashing via `java.security`.
- The tests must run under `:Common:testMobileDebugUnitTest` and must not touch Room
  schemas. CI hard gate `ArchitectureGateTests` applies; no new file calls `Natives`,
  `Applic`, `SharedPreferences` or `Class.forName`, so no allow-list changes.
- Work in a dedicated worktree; PR from a feature branch to `main`. No secrets,
  credentials, real sensor identifiers or private captures in the commit.
- All protocol facts are cited to SibionicsKit source/docs in the design and in code
  comments. No code is copied from SibionicsKit (MIT) into this GPL-3.0-or-later repo;
  facts are reimplemented and attributed.

## Protocol decisions (all from SibionicsKit's verified branch)

### Composition of a frame

The plaintext frame is built first: `[len][cmd][payload…][cksum]`, where `len = size - 1`
and `cksum = (-sum(all plaintext bytes)) & 0xFF`. The checksum is computed over
plaintext and is then encrypted with the rest of the frame. AES‑128‑OFB is applied to
the **whole buffer including the length byte and checksum**, with a fresh per-frame IV.
Incoming notifications are decrypted with the same operation (OFB is its own inverse)
and trimmed to `bytes[0] + 1`; trailing block padding is tolerated. There is no visible
length prefix on air and no MAC authentication. Max frame 256 bytes, so a record page
carries at most 15 records. (`Crypto/SibionicsCipher.swift:73-88`,
`Protocol/SibionicsFrame.swift:36-46,75-100`.)

### Cipher and identity

- Cipher AES‑128‑OFB, key `01380B9A005B025DCD9EC3990937AAE8`.
- IV = 6-byte MAC **verbatim** + 10 zero bytes, restarted for every frame. The MAC is
  the sensor's own `0x2A25` serial-number characteristic, read over GATT after connect
  in the BLE layer; in this pure-Kotlin skeleton it is a constructor input to the
  cipher/session, so there is no MAC-reading state in the FSM. The "reversed MAC" note
  in the README's short protocol summary is stale; the capture-verified rule is
  verbatim. (`Crypto/SibionicsCipher.swift:27-48`;
  `Pairing/SibionicsPairingService.swift:155-167`.)

### Commands

| Name | Bytes |
| --- | --- |
| Auth | `25 E2 00 ‖ mac(6) ‖ registrationKey(16) ‖ accountId(12) ‖ cksum` (38 B) |
| Activate | `12 35 ‖ u32le(unixSeconds) ‖ accountId(12) ‖ cksum` (19 B) |
| Info | `03 F0 ‖ sub ‖ (0x0D - sub)` (4 B) |
| History | `06 39 ‖ u16le(first) ‖ u16le(0) ‖ cksum` (7 B) |

`last = 0` is mandatory: a bounded `last` is refused on V3; `0xFFFF` is not
interchangeable. ACKs are `[04][cmd][status][detail][cksum]`; a zero-count `0x39` reply
(`04 39 00 05 BE`) is the empty-history terminator, not a truncated packet. Status
interpretation is command-specific (auth/activate use `0x01`; history uses `0x00`), so
the parser keeps raw fields and leaves meaning to the session policy.

The 16-byte `registrationKey` in Auth is **not** the AES transport key. It is a per-app
ASCII constant: `THE544U0TYITE461` for EU/GNL (verified on the wire), with
`LQSS54U0RURUA99J` and `GKSHGDU0TYA456G4` known but unverified for other regions.
(`Protocol/SibionicsProtocolVersion.swift:55-92`.)

The 12-byte account id is the only per-installation value: a decimal string is parsed
as `UInt64` and encoded as 8 big-endian bytes plus 4 zero bytes; any other string is
`SHA256(utf8).take(12)`. Locally generated ids are random full-range decimal `UInt64`.
At runtime the id comes from storage/host input; in this skeleton it is a constructor
input. (`Protocol/SibionicsAccountID.swift:4-15,47-75,88-104`.)

### Replies needed by the FSM

- Clock `F0 03` reply payload: `startover u16 | activation u32 | current u32 | last u32 |
  lastIndex u16`, all little-endian (16 bytes; a leading `0x03` sub-opcode may be
  present and is stripped); `activation_time == 0` means factory-new. The clock
  query doubles as the auth probe; a missing reply is not an error but leads to the
  read-only path. (`BLE/SibionicsSession.swift:334-387`.)
- Activation ack: `status u8 | 0x00 | timestamp u32le` (captured
  `09 35 01 00 fb 05 f9 6a 3c 22`). Confirmation requires status `0x01` **and** an
  echoed timestamp equal to the one sent. (`BLE/SibionicsSession.swift:305-330`.)
- History page payload: `[count u8][start u16le][16-byte record × count][tail u16le]`.
  `count == 0` terminates the batch regardless of trailing bytes; the `0x05` detail in
  `04 39 00 05 BE` is the ACK's second field, not a record count. A non-zero history
  status is a refusal and also ends the batch. Pagination uses the **global** index:
  next `first = start + count`; the `tail` field is parsed but not interpreted.
  (`Protocol/SibionicsRecord.swift:120-203`; `Protocol/SibionicsReply.swift:27-46`.)

### Records

16-byte little-endian record: `0` temperature, `2` dump, `4` current, `6` display glucose
(mmol/L × 10; `>= 0xFF00` sentinel, `0xFF01` no result), `8` algorithm glucose XOR-masked
with the low 16 bits of `AES-ECB(key=11B8AB00014B2A5FCB91F3AA9927BFE0, 0^16)` = `0x2CFC`,
`10` bits 0–2 trend / bit 3 `present_cstate` / bits 4–7 `algorithm_cstate`, `11` bits 0–1
`tstate` / bits 2–4 `dstate`, `12` CE, `14` RE. Only the display value is forwarded; the
algorithm value is diagnostics only.

The `index` in record dating and in `index % 5 == 0` is the **global** sequence number
`start + i` from the page header, never a page-relative offset. "Implausible" means a
sensor-produced value below the plausibility floor (`1.0` mmol/L) as tracked by the
guard's `attentionStreak = 3` / `brokenStreak = 6`; values `>= 0xFF00` are no-result, not
implausible. (`Sensor/SibionicsPlausibilityGuard.swift:14-32,55-84`.)

### Time, activation and safety

- Firmware is V3 only when the software revision contains `_V3.`; otherwise refuse.
  The revision comes from Device Information `0x2A28` before auth in the BLE layer; in
  this skeleton the version gate is a pure function of a supplied revision string, not
  an FSM step. (`Protocol/SibionicsProtocolVersion.swift:31-48`.)
- Activation policy: authenticate first, then query clock `F0 03`. If the clock did not
  answer → attach read-only. If it reports `activation_time == 0` → send `0x35` and require
  an ack with status `0x01` and an echoed timestamp. Anything else is a refusal, never a
  retry. (`Pairing/SibionicsPairingService.swift:108-130,227-273`.)
- Record time = `activatedAt + index × 60 s`. Warmup is 60 minutes and wear is 14 days;
  both gate forwarding only, never sensor state. Forward only `index % 5 == 0`, dropping
  sentinel, `present_cstate`, warmup, past-wear and implausible records. mg/dL factor is
  `18.01559`.

## Parts of the how decided here

- New package `tk.glucodata.drivers.sibionics.gs3`; files prefixed `SibionicsGs3V3*`
  so they cannot collide with the GS3 CN `SibionicsGs3*` names if that branch ever lands.
- Protocol layer split into small single-purpose classes: constants/keys, OFB cipher,
  frame codec, command builders, reply/ACK parser, record decoder, account-id encoder,
  protocol-version gate and a pure session FSM.
- The session FSM emits a sealed `Action` list (`Send`, `Note`, `Page`, `Failed`) and holds
  no Android references; it is driven by `onNotification(raw)`, `onPage(raw)` and
  `onStepTimeout()`. The activation decision is one standalone testable function.
- Timeout policy for this skeleton: any step timeout (auth, info, clock, activate,
  history) produces `Failed` for that connection. There are no retries and no BLE timers
  in this PR; retry/backoff belongs to the later BLE layer. This is my call, not a
  decision from the conversation.
- Test fixtures are synthetic: a placeholder MAC such as `AA:BB:CC:DD:EE:FF` and a
  synthetic decimal account id. Expected bytes are generated from those values; no
  capture bytes containing real identifiers are committed.
- Attributes in code comments cite file and line in SibionicsKit (e.g.
  `SibionicsCipher.swift:13-16`), not a vague "from SibionicsKit".

## Left to the builder

- Exact class/function names, visibility and the internal shape of the FSM states.
- Which subset of the recorded protocol facts becomes a test vector first; all listed
  facts must be covered by the end of the PR.

## Evidence

- SibionicsKit `swift-engine` worktree: `Crypto/SibionicsCipher.swift:11-16,27-48,73-88`;
  `Protocol/SibionicsFrame.swift:19-24,36-46,75-100`; `Protocol/SibionicsCommand.swift:42-98`;
  `Protocol/SibionicsReply.swift:27-46`; `Protocol/SibionicsRecord.swift:3-40,56-111,120-203`;
  `Protocol/SibionicsProtocolVersion.swift:31-48,55-92`; `Protocol/SibionicsAccountID.swift:4-15,88-104`;
  `Pairing/SibionicsPairingService.swift:108-130,227-273`; `BLE/SibionicsSession.swift:305-330`;
  `Sensor/SibionicsSensorMonitor.swift:289-325`; `Sensor/SibionicsPlausibilityGuard.swift:14-32`;
  `Services/CGMManager+Ingest.swift:5-7,86-92`.
- SibionicsKit `main` docs: `README.md:57-92,395-431,437-465`; `OPEN-ITEMS.md:26-58,200-208`;
  `HANDOFF-2026-11-29.md:16-61`.
- JugglucoNG: `Common/src/main/java/tk/glucodata/drivers/sibionics/SibionicsConstants.kt:81-107`;
  `SibionicsLegacyMigration.kt:52-53`;
  `Common/src/mobile/java/tk/glucodata/ui/setup/SibionicsSetupWizard.kt:58-64`.
