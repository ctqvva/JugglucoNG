# Sibionics GS3 V3 driver skeleton Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build an Android-free Kotlin protocol/session skeleton for the European Sibionics GS3 V3 sensor, pinned by unit tests to SibionicsKit's capture-verified facts.

**Architecture:** Small single-purpose classes under `tk.glucodata.drivers.sibionics.gs3` (constants, version gate, account id, OFB cipher, frame codec, command builders, reply parser, record decoder, pure session FSM). The FSM emits sealed `Action`s and takes MAC / registration key / account id / revision as constructor inputs, so no Android or BLE dependency leaks into the protocol layer. A later PR adds the BLE manager, registry and setup wiring.

**Tech Stack:** Kotlin, JUnit 4, `javax.crypto` AES/ECB, `java.security` SHA-256, single Gradle module `Common`.

**Spec:** `docs/superpowers/specs/2026-11-29-gs3-v3-driver-skeleton-design.md`

## Global Constraints

- Package `tk.glucodata.drivers.sibionics.gs3`; every file prefixed `SibionicsGs3V3`.
- Production sources: `Common/src/main/java/tk/glucodata/drivers/sibionics/gs3/`.
- Tests: `Common/src/test/java/tk/glucodata/drivers/sibionics/gs3/`, JUnit 4 (`org.junit.Test`, `org.junit.Assert.*`).
- No new Gradle dependency; AES via `javax.crypto`, hashing via `java.security`.
- Test command (flavour-qualified; `testDebugUnitTest` is ambiguous):
  `./gradlew :Common:testMobileDebugUnitTest --tests "tk.glucodata.drivers.sibionics.gs3.*" --rerun-tasks --max-workers=1`
- Do not modify any existing `Sibionics*` production file, any existing test outside the new package, any Room schema, or any allow-list under `Common/src/test/resources/arch/`.
- No real MAC, serial, account id or capture bytes in fixtures: use `AA:BB:CC:DD:EE:FF` and a synthetic decimal account id, deriving expected bytes from those inputs.
- No product code is copied from SibionicsKit (MIT); facts are reimplemented and attributed in comments by file:line.
- Commit after each task; do not push until the whole plan is green.

## Review Focus

- **V2 firmware string**: a revision without `_V3.` must be refused with no auth or `0x35` written — Task 1 test `v2RevisionIsRefused` and Task 5 test `v2RevisionNeverSends` pin it.
- **Clock unanswered or already activated**: no `0x35` may be emitted unless the clock answered with `activation_time == 0` — Task 5 tests `missingClockAttachesReadOnly` and `alreadyActivatedSkipsActivation`.
- **Activation ack with wrong echoed timestamp**: must be `Failed`, never "activated" — Task 5 test `activationAckWithWrongTimestampFails`.
- **History `last` field**: every history request must carry `00 00`; `0xFFFF` is not interchangeable — Task 3 test `historyRequestsToEnd`.
- **No-result and off-grid records**: `0xFF01` and indices not divisible by 5 must never be forwarded — Task 4 test `onlyEveryFifthValuedRecordIsForwarded`.

---

### Task 1: Constants, firmware gate and account id

**Files:**
- Create `Common/src/main/java/tk/glucodata/drivers/sibionics/gs3/SibionicsGs3V3Constants.kt`
- Create `Common/src/main/java/tk/glucodata/drivers/sibionics/gs3/SibionicsGs3V3Version.kt`
- Create `Common/src/main/java/tk/glucodata/drivers/sibionics/gs3/SibionicsGs3V3AccountId.kt`
- Test `Common/src/test/java/tk/glucodata/drivers/sibionics/gs3/SibionicsGs3V3IdentityTests.kt`

**Interfaces:**
- Consumes: nothing.
- Produces: `SibionicsGs3V3Constants.{TRANSPORT_KEY, GLUCOSE_MASK_KEY, GLUCOSE_MASK, REGISTRATION_KEY_EU, MGDL_PER_MMOLL, WARMUP_MS, WEAR_MS, CMD_AUTH, CMD_ACTIVATE, CMD_INFO, CMD_HISTORY, CMD_DATA_LIVE, CMD_DATA_HISTORY, CMD_DATA_CACHED}`; `SibionicsGs3V3Version.generation(softwareRevision: String?): Generation` with `enum class Generation { V2, V3 }`; `SibionicsGs3V3AccountId.encode(raw: String): ByteArray` and `generate(): String`.

- [ ] **Step 1: Write failing tests** in `SibionicsGs3V3IdentityTests.kt` with JUnit 4:
  - `transportKeyIsCaptureVerified`: `Hex` of `TRANSPORT_KEY` equals `01380b9a005b025dcd9ec3990937aae8`.
  - `glucoseMaskMatchesVendorKey`: `GLUCOSE_MASK` equals `0x2CFC`.
  - `v2RevisionIsRefused`: `generation("1.1.6I_V2.4.0") == V2` and `generation(null) == V2`; `generation("1.1.6I_V3.4.0") == V3`.
  - `decimalAccountIdIsBigEndianPlusZeros`: `encode("12345")` equals `00 00 00 00 00 00 30 39 00 00 00 00`.
  - `nonDecimalAccountIdIsSha256Prefix`: `encode("abc").size == 12` and equals `SHA-256("abc").take(12)`; assert it is not the decimal form.
  - `generatedIdIsDecimalUInt64`: `generate()` matches `Regex("\\d+")` and parses as `ULong` without exception.
- [ ] **Step 2: Run the tests**
  Run: `./gradlew :Common:testMobileDebugUnitTest --tests "tk.glucodata.drivers.sibionics.gs3.SibionicsGs3V3IdentityTests" --rerun-tasks --max-workers=1`
  Expected: FAIL (symbols unresolved).
- [ ] **Step 3: Implement the three files**
  Values: `REGISTRATION_KEY_EU = "THE544U0TYITE461".toByteArray(US_ASCII)`; `GLUCOSE_MASK_KEY = 11 B8 AB 00 01 4B 2A 5F CB 91 F3 AA 99 27 BF E0`; `MGDL_PER_MMOLL = 18.01559`; `WARMUP_MS = 60*60*1000L`; `WEAR_MS = 14*24*60*60*1000L`; opcodes `CMD_AUTH=0xE2, CMD_ACTIVATE=0x35, CMD_INFO=0xF0, CMD_HISTORY=0x39, CMD_DATA_LIVE=0x32, CMD_DATA_HISTORY=0x39, CMD_DATA_CACHED=0x36`. `generation` is case-insensitive `contains("_V3.")`. `encode` parses decimal as `UInt64` to 8 big-endian bytes + 4 zeros, else `MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(UTF_8)).copyOfRange(0,12)`. Use a local hex helper (no new dependency). Cite SibionicsKit `Crypto/SibionicsCipher.swift:13-16`, `Protocol/SibionicsRecord.swift:22-40`, `Protocol/SibionicsProtocolVersion.swift:31-48`, `Protocol/SibionicsAccountID.swift:88-104` in comments.
- [ ] **Step 4: Run the tests**
  Run: same as Step 2. Expected: PASS.
- [ ] **Step 5: Commit**
  `git add Common/src/main/java/tk/glucodata/drivers/sibionics/gs3/ Common/src/test/java/tk/glucodata/drivers/sibionics/gs3/` and `git commit -m "feat(sibionics): add GS3 V3 constants, version gate and account id"`.

### Task 2: OFB cipher and frame codec

**Files:**
- Create `Common/src/main/java/tk/glucodata/drivers/sibionics/gs3/SibionicsGs3V3Cipher.kt`
- Create `Common/src/main/java/tk/glucodata/drivers/sibionics/gs3/SibionicsGs3V3Frame.kt`
- Test `Common/src/test/java/tk/glucodata/drivers/sibionics/gs3/SibionicsGs3V3CodecTests.kt`

**Interfaces:**
- Consumes: `SibionicsGs3V3Constants.TRANSPORT_KEY`.
- Produces: `class SibionicsGs3V3Cipher(mac: ByteArray) { val iv: ByteArray; fun apply(input: ByteArray): ByteArray }` (requires `mac.size == 6`); `object SibionicsGs3V3Frame { fun checksum(bytes: ByteArray, count: Int): Byte; fun build(cmd: Int, payload: ByteArray = ByteArray(0)): ByteArray; fun parse(plain: ByteArray): Parsed?; data class Parsed(val cmd: Int, val payload: ByteArray) }`.

- [ ] **Step 1: Write failing tests** in `SibionicsGs3V3CodecTests.kt`:
  - `ivIsMacPlusTenZeros`: for `AA BB CC DD EE FF`, `iv` is those 6 bytes + 10 zeros.
  - `ofbIsSelfInverse`: `cipher.apply(cipher.apply(frame)) == frame` for a 38-byte frame.
  - `identicalPlaintextGivesIdenticalCiphertext`: applying twice yields the same bytes (per-frame IV restart).
  - `checksumMatchesVendorRule`: `checksum(byteArrayOf(3,0xF0,7), 3) == 0x06` (sum `0xFA`, two's complement `0x06`).
  - `frameRoundTrip`: `parse(build(0xF0, byteArrayOf(7,6)))!!` has `cmd == 0xF0` and `payload == [7,6]`, and `sum(frame) mod 256 == 0`.
  - `corruptFrameIsRejected`: flipping one payload byte of a built frame makes `parse` return null.
  - `paddedTrailingBytesAreIgnored`: appending two zero bytes to a built frame still parses to the same payload.
- [ ] **Step 2: Run the tests**
  Run: `./gradlew :Common:testMobileDebugUnitTest --tests "tk.glucodata.drivers.sibionics.gs3.SibionicsGs3V3CodecTests" --rerun-tasks --max-workers=1`
  Expected: FAIL (symbols unresolved).
- [ ] **Step 3: Implement cipher and frame**
  Cipher: `Cipher.getInstance("AES/ECB/NoPadding")` in encrypt mode; keystream block `O₀ = iv`, `Oᵢ = AES_ENC(Oᵢ₋₁)`; XOR each byte, reset block at every 16-byte boundary; `apply` works in place on a copy. Frame: `len = 2 + payload.size`, require `len <= 0xFF`, `out[0]=len`, `out[1]=cmd`, payload copied from index 2, `out[len] = checksum(out, len)`; `parse` requires size ≥ 3, `len + 1 == size`, total byte sum mod 256 == 0, and trims any trailing bytes after `len + 1`. Cite `Crypto/AESOFB.swift:44-90`, `Crypto/SibionicsCipher.swift:73-88`, `Protocol/SibionicsFrame.swift:36-46,75-100`.
- [ ] **Step 4: Run the tests**
  Run: same as Step 2. Expected: PASS.
- [ ] **Step 5: Commit**
  `git commit -m "feat(sibionics): add GS3 V3 OFB cipher and frame codec"`.

### Task 3: Command builders and reply parsers

**Files:**
- Create `Common/src/main/java/tk/glucodata/drivers/sibionics/gs3/SibionicsGs3V3Commands.kt`
- Create `Common/src/main/java/tk/glucodata/drivers/sibionics/gs3/SibionicsGs3V3Reply.kt`
- Test `Common/src/test/java/tk/glucodata/drivers/sibionics/gs3/SibionicsGs3V3CommandsTests.kt`

**Interfaces:**
- Consumes: `SibionicsGs3V3Frame.build`, `SibionicsGs3V3Constants.{CMD_AUTH, CMD_ACTIVATE, CMD_INFO, CMD_HISTORY}`.
- Produces: `object SibionicsGs3V3Commands { fun auth(mac: ByteArray, registrationKey: ByteArray, accountId: ByteArray): ByteArray; fun activate(unixSeconds: Long, accountId: ByteArray): ByteArray; fun info(sub: Int): ByteArray; fun history(firstIndex: Int): ByteArray }`; `object SibionicsGs3V3Reply { data class Ack(val cmd: Int, val status: Int, val detail: Int); fun ack(plain: ByteArray): Ack?; data class Clock(val activationSeconds: Long, val currentSeconds: Long, val lastSeconds: Long, val lastIndex: Int, val startover: Int); fun clock(plain: ByteArray): Clock?; data class ActivationAck(val status: Int, val timestamp: Long); fun activationAck(plain: ByteArray): ActivationAck? }`.

- [ ] **Step 1: Write failing tests** in `SibionicsGs3V3CommandsTests.kt`:
  - `authFrameIsThirtyEightBytes`: `auth(mac, REGISTRATION_KEY_EU, encode("12345")).size == 38` and bytes `0..2` are `25 E2 00`, bytes `3..8` are the MAC.
  - `activationFrameIsNineteenBytes`: `activate(0x6AF905FBL, encode("12345"))` starts `12 35 FB 05 F9 6A` and is 19 bytes.
  - `infoChecksumIsComplement`: `info(0x03)` equals `byteArrayOf(3, 0xF0, 3, 0x0A)` (4 bytes; `0x0A = 0x0D - 3` is the frame checksum, and the byte sum is `0x100`).
  - `historyRequestsToEnd`: `history(1)` equals `06 39 01 00 00 00 C0`; assert bytes 3 and 4 are both zero and no `FF` appears.
  - `ackParsesFiveByteForm`: `ack(byteArrayOf(4,0xE2,1,0,0x19))` equals `Ack(0xE2,1,0)`.
  - `clockParsesLittleEndianFields`: a frame with cmd `0xF0` and a 16-byte payload with `activationSeconds` at offset 2, `currentSeconds` at offset 6 and `lastIndex` at offset 14 yields those values; a second frame whose payload starts with `0x03` parses identically after the sub-opcode is stripped.
  - `activationAckParsesEchoedTimestamp`: `activationAck(byteArrayOf(9,0x35,1,0,0xFB,0x05,0xF9,0x6A,0x3C,0x22))` has `status == 1` and `timestamp == 0x6AF905FB`; a 9-byte frame is rejected.
  - `shortReplyIsNotAnAck`: `ack(byteArrayOf(4,0x39,0,5))` is null.
- [ ] **Step 2: Run the tests**
  Run: `./gradlew :Common:testMobileDebugUnitTest --tests "tk.glucodata.drivers.sibionics.gs3.SibionicsGs3V3CommandsTests" --rerun-tasks --max-workers=1`
  Expected: FAIL (symbols unresolved).
- [ ] **Step 3: Implement builders and parsers**
  Builders delegate to `SibionicsGs3V3Frame.build`; auth payload is `0x00 + mac(6) + registrationKey(16) + accountId(12)`; activate payload is `u32le(unixSeconds) + accountId(12)`; info payload is `sub, (0x0D - sub)`; history payload is `u16le(first), 0, 0`. Parsers read raw little-endian fields from `Frame.parse(plain)?.payload` and return null on wrong shape: `ack` requires payload size 2; `clock` drops a leading `0x03` sub-opcode if present, then requires at least 16 bytes with layout `startover u16 | activation u32 | current u32 | last u32 | lastIndex u16`; `activationAck` requires at least 6 bytes with layout `status u8 | 0x00 | timestamp u32le` (extra trailing bytes allowed). Cite `Protocol/SibionicsCommand.swift:42-98`, `Protocol/SibionicsReply.swift:27-46`, `BLE/SibionicsSession.swift:287-302,334-387`.
- [ ] **Step 4: Run the tests**
  Run: same as Step 2. Expected: PASS.
- [ ] **Step 5: Commit**
  `git commit -m "feat(sibionics): add GS3 V3 command builders and reply parsers"`.

### Task 4: Record decode, page parse and forwarding predicate

**Files:**
- Create `Common/src/main/java/tk/glucodata/drivers/sibionics/gs3/SibionicsGs3V3Record.kt`
- Test `Common/src/test/java/tk/glucodata/drivers/sibionics/gs3/SibionicsGs3V3RecordTests.kt`

**Interfaces:**
- Consumes: `SibionicsGs3V3Constants.{GLUCOSE_MASK, GLUCOSE_MASK_KEY, MGDL_PER_MMOLL, WARMUP_MS, WEAR_MS}`; `SibionicsGs3V3Frame.parse`.
- Produces: `data class SibionicsGs3V3Record(val index: Int, val temperatureRaw: Int, val dumpRaw: Int, val currentRaw: Int, val displayGlucoseRaw: Int, val algorithmGlucoseRaw: Int, val trend: Int, val presentCState: Boolean, val algorithmCState: Int, val tstate: Int, val dstate: Int, val ceRaw: Int, val reRaw: Int) { val hasGlucose: Boolean; val mmol: Double?; val mgdl: Double? }` with companion `fun decode(bytes: ByteArray, index: Int): SibionicsGs3V3Record?`; `object SibionicsGs3V3Page { data class Page(val cmd: Int, val startIndex: Int, val records: List<SibionicsGs3V3Record>, val tail: Int?); fun parse(plain: ByteArray): Page? }`; `object SibionicsGs3V3Forwarding { fun shouldForward(record: SibionicsGs3V3Record, activatedAtMs: Long, nowMs: Long): Boolean }`.

- [ ] **Step 1: Write failing tests** in `SibionicsGs3V3RecordTests.kt`:
  - `recordFieldOffsets`: a synthetic 16-byte record with `display=123` at offset 6, masked algorithm at 8, `byte10 = 0b0000_1010` (trend 2, present_cstate set, algorithm_cstate 0), `byte11 = 0b0000_0110` (tstate 2, dstate 1), `CE=0x0203`, `RE=0x0405` decodes to `currentRaw` from 4, `displayGlucoseRaw == 123`, `trend == 2`, `presentCState == true`, `algorithmCState == 0`, `tstate == 2`, `dstate == 1`, `ceRaw == 0x0302`, `reRaw == 0x0504`.
  - `noResultSentinelIsNotGlucose`: `displayGlucoseRaw = 0xFF01` gives `hasGlucose == false` and `mmol == null`.
  - `algorithmGlucoseIsUnmaskedForDiagnostics`: raw `0x1234 ^ GLUCOSE_MASK` decodes back to `0x1234` (documented as diagnostics-only).
  - `pageParsesGlobalIndices`: a `0x39` page with `count=2`, `start=100` yields indices `100,101`, `tail` read from the trailer.
  - `zeroCountPageIsTerminator`: `count == 0` yields an empty `Page` regardless of trailing bytes.
  - `onlyEveryFifthValuedRecordIsForwarded`: with `activatedAtMs = nowMs - 120*60_000`, `index=60, display=100` forwards; `index=61`, `index=60` with `0xFF01`, `index=60` with `presentCState=true`, and `index=60` at `nowMs - 10*60_000` do not.
  - `pastWearIsNotForwarded`: with `activatedAtMs = 0` and `nowMs = WEAR_MS + 60_000`, index `14*24*60 + 1` with a valued reading does not forward.
- [ ] **Step 2: Run the tests**
  Run: `./gradlew :Common:testMobileDebugUnitTest --tests "tk.glucodata.drivers.sibionics.gs3.SibionicsGs3V3RecordTests" --rerun-tasks --max-workers=1`
  Expected: FAIL (symbols unresolved).
- [ ] **Step 3: Implement record, page and forwarding**
  `decode` reads 16 little-endian u16 fields at the offsets in the spec: `0` temp, `2` dump, `4` current, `6` display, `8` algorithm, `10/11` bitfields, `12` CE, `14` RE; `hasGlucose = displayGlucoseRaw < 0xFF00`, `mmol = displayGlucoseRaw / 10.0`, `mgdl = mmol * MGDL_PER_MMOLL`. `Page.parse` uses `Frame.parse`, requires cmd `0x32/0x36/0x39`, payload `[count][start u16][16·count][tail u16]`, maps record `i` to `startIndex + i`, and returns an empty page when `count == 0`. `shouldForward` requires `hasGlucose`, `!presentCState`, `index % 5 == 0`, `activatedAtMs + WARMUP_MS <= nowMs < activatedAtMs + WEAR_MS`. Cite `Protocol/SibionicsRecord.swift:3-40,56-111,120-203`, `Sensor/SibionicsSensorMonitor.swift:289-325`, `Services/CGMManager+Ingest.swift:5-7,86-92`.
- [ ] **Step 4: Run the tests**
  Run: same as Step 2. Expected: PASS.
- [ ] **Step 5: Commit**
  `git commit -m "feat(sibionics): add GS3 V3 record, page and forwarding rules"`.

### Task 5: Pure session FSM with activation gate

**Files:**
- Create `Common/src/main/java/tk/glucodata/drivers/sibionics/gs3/SibionicsGs3V3Session.kt`
- Test `Common/src/test/java/tk/glucodata/drivers/sibionics/gs3/SibionicsGs3V3SessionTests.kt`

**Interfaces:**
- Consumes: all four earlier tasks. Cipher is constructed from `mac`; commands produce plaintext frames; `Frame.build`/`parse` and cipher produce/consume wire bytes; `Reply.clock/ack/activationAck` interpret replies; `Page.parse` produces pages; `Version.generation` gates the revision.
- Produces: `class SibionicsGs3V3Session(private val mac: ByteArray, private val registrationKey: ByteArray, private val accountId: ByteArray, private val softwareRevision: String, private val nowMs: () -> Long)` with `sealed class Action { data class Send(val label: String, val wire: ByteArray): Action(); data class Note(val text: String): Action(); data class Page(val page: SibionicsGs3V3Page.Page): Action(); data class Failed(val reason: String): Action() }`, `enum class State { NEW, AUTH, INFO, CLOCK, READY, ACTIVATE, STREAMING, FAILED }`, `val state: State`, `fun start(): List<Action>`, `fun onNotification(raw: ByteArray): List<Action>`, `fun onStepTimeout(): List<Action>`; companion `fun activationDecision(clockAnswered: Boolean, activationSeconds: Long, knownActivatedAt: Long?): Decision` with `enum class Decision { ALREADY_ACTIVATED, ATTACH_READ_ONLY, ACTIVATE }`.

- [ ] **Step 1: Write failing tests** in `SibionicsGs3V3SessionTests.kt`:
  - `v2RevisionNeverSends`: `start()` with revision `1.1.6I_V2.4.0` returns only `Failed` and `state == FAILED`.
  - `startSendsEncryptedAuth`: with `_V3.` revision, `start()` returns one `Send` whose label is `auth` and whose wire decrypts under a test cipher to a `25 E2 00` frame.
  - `missingClockAttachesReadOnly`: after auth ack and a step timeout at the clock state, no action is a `Send` with an activation frame, and state is `STREAMING`.
  - `alreadyActivatedSkipsActivation`: clock reply with `activationSeconds != 0` leads to `STREAMING` with no `0x35` write.
  - `factoryFreshActivatesAndConfirms`: clock reply with `activationSeconds == 0` produces a `0x35` send; feeding an activation ack with the exact timestamp sent moves to `STREAMING`.
  - `activationAckWithWrongTimestampFails`: same but echoed timestamp off by one returns `Failed`.
  - `historyRequestAlwaysUsesZeroLast`: in `STREAMING`, the first send is a history frame whose bytes 3 and 4 are zero.
  - `stepTimeoutFailsConnection`: `onStepTimeout()` in `AUTH` returns `Failed`.
  - `activationDecisionIsSingleFunction`: assert the three branches of `activationDecision` directly, including `clockAnswered=false` with `activationSeconds=0`.
- [ ] **Step 2: Run the tests**
  Run: `./gradlew :Common:testMobileDebugUnitTest --tests "tk.glucodata.drivers.sibionics.gs3.SibionicsGs3V3SessionTests" --rerun-tasks --max-workers=1`
  Expected: FAIL (symbols unresolved).
- [ ] **Step 3: Implement the FSM**
  `start()` gates on `Version.generation(softwareRevision) == V3`, then emits encrypted auth (`Send` wire = cipher.apply(Commands.auth(...))). `onNotification(raw)` decrypts, parses frame, and by state: `AUTH` expects ack cmd `0xE2`; `INFO` handles `0xF0/0xF1` replies; `CLOCK` parses `Reply.clock` and calls `activationDecision`; `ACTIVATE` parses `Reply.activationAck` and requires status `1` plus timestamp equal to the one sent; `STREAMING` turns pages into `Action.Page` and acks into `Note`. All sends use `cipher.apply(frame)`. `onStepTimeout()` returns `Failed` in every state except `CLOCK`, where it calls the read-only path; `STREAMING` timeouts are also `Failed` (no retries in this PR). Cite `Pairing/SibionicsPairingService.swift:108-130,227-273`, `BLE/SibionicsSession.swift:305-330,334-387`, `Protocol/SibionicsCommand.swift:84-98`.
- [ ] **Step 4: Run the full package tests**
  Run: `./gradlew :Common:testMobileDebugUnitTest --tests "tk.glucodata.drivers.sibionics.gs3.*" --rerun-tasks --max-workers=1`
  Expected: PASS, all five test classes green.
- [ ] **Step 5: Commit**
  `git commit -m "feat(sibionics): add pure GS3 V3 session FSM with clock-gated activation"`.

### Task 6: PR preparation

**Files:** none new; verify only.

**Interfaces:** consumes all prior tasks.

- [ ] **Step 1: Run the architecture gate and the full mobile unit suite**
  Run: `./gradlew :Common:testMobileDebugUnitTest --rerun-tasks --max-workers=1`
  Expected: PASS, including `tk.glucodata.arch.ArchitectureGateTests`.
- [ ] **Step 2: Verify no forbidden data or files**
  Run: `git status --short`, `git diff --stat main...HEAD`, and `git grep -n -E "68:7D|68-7D|1D720BEE|<real ids>" -- Common/src/main/java/tk/glucodata/drivers/sibionics/gs3 Common/src/test/java/tk/glucodata/drivers/sibionics/gs3` (expect no matches).
  Expected: only the 9 new files under `gs3/`, the spec and this plan; no schemas, allow-lists, existing driver files, or real identifiers.
- [ ] **Step 3: Push and open the PR**
  Run: `git push -u origin HEAD` then `gh pr create --repo ctqvva/JugglucoNG --base main --title "feat(sibionics): GS3 EU/V3 protocol skeleton" --body-file <temp file>`.
  PR body states: protocol-skeleton only, no BLE and no live-sensor claim; facts attributed to SibionicsKit; GS3 CN branch untouched; test command and result.
- [ ] **Step 4: Bot review cycle**
  Follow `AGENTS.md` exactly: capture head SHA, tag both bots in one comment, wait with bounded intervals, deduplicate findings by head SHA + path/line + meaning, verify each against code before changing anything, and stop at a fresh clean review on the current SHA.

## Self-review notes

- Spec coverage: constants/version/account id → Task 1; composition/cipher/frame → Task 2; commands/replies → Task 3; record/page/forwarding → Task 4; FSM/activation/timeout → Task 5; attribution and no-real-data → every task's Global Constraints and Task 6 Step 2.
- Types used across tasks match: `ByteArray` frame payloads, `Long` seconds/ms, `Int` indices/opcodes, `SibionicsGs3V3Page.Page` passed from Task 4 to Task 5.
- Each Review Focus line has a named test in the task that owns the code.
