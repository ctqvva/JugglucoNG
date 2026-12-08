# Ottai and Syai firmware field test

This implements an experimental alternative to the official-app capture proposed in
[PR #727](https://github.com/ctqvva/JugglucoNG/pull/727). No official app is required on
the test phone. A signed-in account on the matching backend is required. Fresh sensors do
not need saved credentials: their OTA authentication uses the server before any `bindV3`.
Started sensor tests use saved credentials.
CN phone, Ottai Global and Syai accounts can run the experiment. Checks and reports use
that account's backend and issuing identity; firmware is never fetched from another region
as a fallback. Choose
**Fresh sensor** for the preactivation experiment or **Started sensor** for a running-sensor
OTA experiment. Both require the sensor to be disconnected from managed monitoring first.

## Regions and verification

### Normal Connect and fallbacks

Normal **Connect** uses the same V3 preparation owner as the field test when credentials are
missing. It reads the actual BLE revision, authenticates with the server and checks command
status before binding. Unactivated sensors continue with preparation of the installed firmware,
without an OTA offer/download. A cancelled request or expired account stops instead. Firmware
offers belong to the separate experimental action and always require install confirmation.
After successful preparation, BLE is closed before the managed connection is started, and its
authenticated command status determines activation versus streaming. For an existing unknown
factory profile, normal setup can fetch/verify credentials without inventing V1 factory packets;
this does not relax the pre-flash gate for an unsupported Fresh OTA target.

For a sensor already started in the official app (command status 3), Connect recovers missing
keys through the same authenticated V3 bind, then proves those keys with local BLE authentication
and rechecks active status. It does not write factory parameters, create a preparation checkpoint,
or activate the sensor again. The bind's echoed request time is discarded; the managed reader
recovers the original start from corroborated sensor data. Ended status and saved firmware
transfers cannot enter this credential-only recovery path. Read-only V3 cloud validation can
show a device version without returning keys or proving that the sensor is within BLE range.

Bind sends the actual BLE string, including any variant, rather than the shortened version from
cloud validation. It performs one bind. If the response is lost, empty, or rejected, a read-only
`getBindDevice` can recover credentials from a bind that already succeeded. Both sensor MAC and
firmware metadata must match; another account sensor's keys or a conflicting build are refused.
No invented version, legacy bind retry or automatic account unbind is used in this flow.

Already-saved keys keep normal Connect independent of device-list refresh requests. Saved-package
recovery can run without an account when local keys are present, and failed material refresh can
reuse matching cached parameters. Missing/wrong-version keys, invalid coefficients, absent V1.8
calibration, and cancellation cannot use that fallback. New experiments still need an account.

Preparation has a durable checkpoint before binding, cleared only after all parameter writes
finish or explicit discard. Saved keys alone do not bypass it after a close, crash or restart.
Connect resumes it without another firmware-host request; both normal and forced activation
are blocked until it finishes. A verified already-active sensor can return to streaming without
parameter/activation writes. The checkpoint retains the original BLE address and has the same
explicit discard path as transfer recovery, preserving credentials and other sensors.

Normal Connect shows progress and failures on the selected sensor card. A new Connect attempt
reuses a preparation checkpoint when one exists. If a firmware transfer is pending, Connect opens
the same recovery dialog as **Check firmware (experimental)** before looking up credentials.
The dialog pauses setup scanning and NFC wake listening until it closes. Choosing a mode or
retrying recovery starts the check. Connect waits for the firmware session to release Bluetooth.
**No firmware update offered** is reserved for a successful judge result with neither update
flag set. Installation, manual factory writes and discarding a saved recovery require confirmation
in the same dialog.

The supplied `juggluco-trace-20261102-144020.log` confirms Global activation through the manual
preparation path on unchanged `E1.2.6(V1.7.SH2616.1),STDRD`. Normal binding with cloud metadata
without the variant returned `OTA_UPGRADE_REQUIRED` twice, while two authenticated firmware
checks offered no image. Preparation obtained keys and wrote coefficients; subsequent normal
activation changed command status 2 to 3 and accepted 2,592,000 seconds. Glucose publishing
followed warmup. The changed version field is established, but its causal role in the server's
decision is not isolated. This is physical preparation/activation evidence, not firmware-transfer
evidence.

The PR #931 field recordings show two failures on Ottai Global. Connect displays HTTP 500
`NET_SECURITY_SYSTEM_ERROR`. A later attempt reads `E1.2.3(V1.7.SH2542.1),STDRD` over BLE
and reaches HTTP 200 `Error` during secure cloud exchange. This exchange happens before
the server can process the request, so it gives no firmware verdict. The post-reinstall
sensor screen shows warmup on the same revision. A pre-#931 Global watch session is a
possible cause of the setup failure. New setup and firmware checks now ask those sessions
to sign in again within the app, preserving local credentials and history. The generic
exchange response alone cannot identify which session the phone used or why the exchange failed.

A second Global field trace on the initial #955 build records successful V3 validation followed
by two 30-second direct BLE attempts ending in Android status 147 before MTU or service
discovery. Android already classified the target as LE and saw it advertising about a
second before each failed attempt, at −63 and −61 dBm. After an adapter off/on cycle, the
next logged attempt connected in four seconds, read `E1.2.6(V1.7.SH2616.1),STDRD`, completed
cloud and local authentication, and prepared the installed firmware. Managed activation
confirmed status 3. The managed driver also recovered a subsequent status-8 drop.
There was no firmware offer or transfer in this run. The trace establishes the sequence
around the adapter restart without identifying the controller-level cause of the timeouts.
After an initial 147, setup now closes that GATT and tries once from a fresh connectable
advertisement of the exact address. An exhausted retry returns a connection failure on the card.

CN mobile secure transport from merged PR #755 is now on main and included in this branch.
Ordinary CN account/device lookup, validation and credential bootstrap use the encrypted
channel. Fresh OTA can run before binding. The supplied `juggluco-trace-20261029-020202.log`
shows why the migration was required: old device-list and V2-validation routes returned
`NET_SECURITY_PLAINTEXT_ROUTE_FORBIDDEN`. Signed-in CN lookup, authentication and credential
persistence are confirmed below; physical CN activation and firmware transfer remain unverified.

New experiments are available in debug and release builds, on the selected sensor card, for
signed-in CN phone, Ottai Global and Syai sessions with a BLE address. Fresh mode permits
missing keys and uses V3 server authentication; Started mode still requires saved keys.
An existing unfinished journal remains accessible without account
credentials, so its recovery record can always be discarded. Reopening preselects the saved
Fresh/Started mode. An unreadable journal or a different BLE address exposes only discard
and back navigation, without offering a new experiment. Recovery uses the validated saved package;
it never replaces it with a new cloud offer. Discard finishes even if BLE disconnects while
confirmation is queued. The wizard pauses its scanner and NFC capture while preparation or the firmware check owns BLE.
A failed API call or `AppDevice_Upgrade_Version` response is not itself a firmware offer:
that code can indicate an app/API compatibility mismatch. Installation requires a successfully
authenticated offer with an actual downloadable package.

The regional transport is verified separately through anonymous encrypted requests. Real
account firmware offers, downloads, activation and physical OTA still need phone testing.
The BLE sequence was recovered from CN evidence; its global/Syai compatibility is a field-test
assumption, not hardware proof. Use Fresh sensor or Started sensor as appropriate; installation
and parameter writes remain separate explicit actions.

Fresh sensor installation requires a target with a supported V1 factory-preparation profile.
An unsupported target such as V2 is rejected with `factory_parameter_profile` before the
journal is created and before any OTA write, including when retrying a saved recovery image.
This prevents a successful flash from leaving activation blocked by an impossible preparation
step. Started sensor mode does not perform factory preparation and keeps its cross-major
update experiment. An existing journal is retained when an unsupported recovery is rejected.

## Test on the phone

Ordinary activation can use **Connect** directly; the steps below describe the separate manual
firmware experiment and its additional confirmations.

1. Enable Android Bluetooth HCI snoop logging if available. This records **our own** traffic;
   it is diagnostic evidence, not an independent official-protocol reference.
2. Open Sensors → add Ottai. Sign in to the matching CN, Ottai Global or Syai account, enter/scan the sensor code, and
   select its actual Bluetooth advertisement. NFC wake may be needed. Use the firmware action
   before normal Connect for a fresh-sensor test, because binding can close the pre-bind OTA window.
3. **Do not press the normal Connect/activate button yet.** Choose **Check firmware
   (experimental)** below it, then **Fresh sensor**. This stops the setup scanner and opens a separate BLE client,
   outside the managed-sensor list. It reads software revision `2a28`. With saved keys it
   verifies the sensor signature and authenticates locally. Without keys it submits the
   sensor's signed challenge to `/cgmAuth/verify` and writes the authenticated server response,
   without calling `bindV3`. It then reads the command status.
   Only status 0–2 can continue.
4. The check uses the actual BLE revision in the CN `/ota/upgradeVersion/judge` request.
   If an update is offered it downloads the package and displays the source/target versions,
   file size and SHA-256. **The check does not start a firmware transfer.**
   The judge and advisory report use the current CN encrypted API prefix
   `/cgm/security/app/server`; the old plaintext route is rejected by the server even over
   HTTPS. [Protocol, provenance and transport verification](ottai-ota-network-security.md).
5. Choose one explicit experiment:
   - **Write factory parameters only** refreshes cloud materials for the read revision,
     writes supported factory parameters, and leaves the firmware as it was.
   - **Install firmware** transfers the offered image. If Android acknowledges the finish write
     or the sensor disconnects after Android accepts it, the app waits up to 60 seconds for a
     connectable advertisement from the same address. A failed reconnect can trigger one more scan
     within that window. The app reads the target revision from `2a28`, reauthenticates and
     confirms the sensor is still unactivated before reporting success. It then waits at
     **Firmware verified**. Choose **Write factory parameters only** and confirm to refresh
     materials and write parameters. This is the first binding operation for a fresh test.
     Newly fetched keys establish a local ECDH session before encrypted calibration writes.
     Reopening at the saved target also waits for this action;
     it does not write factory parameters or re-send a success report automatically.
6. On **Factory preparation complete**, close the firmware controls and use Connect to
   activate. The existing `maxActive` negotiation still runs there. No firmware-test path
   writes RTC, `maxActive`, retain duration or `ACTIVATE_CMD`.
7. Export the trace log, particularly `OttaiOTA`, `Ottai` and `AUTHWIRE` entries. Record the
   displayed revisions and result. The trace contains diagnostic codes. After activation, retain the normal
   activation/status/lifetime-readback logs and first readings for comparison.

Keep the phone near the sensor during installation. It keeps the screen
awake. It is a foreground field test, not a background updater. Android can still stop the
process, so an unfinished attempt is persisted before the first OTA write.

The test connection waits 1.25 seconds after the last MTU callback before service discovery,
matching the normal Ottai driver's handling of duplicate MTU callbacks. A missing MTU callback
falls back after 2.5 seconds; a refused MTU request uses a 300 ms fallback. `OttaiOTA` records
`mtu_requested`, `discovery_requested` and `discovery_callback`; discovery has a separate
20-second timeout. On the initial connection, a stall before discovery precedes authentication
and OTA.

If the check stops with `firmware_profile`, the trace records `software_revision` with the original
byte length and first 64 bytes in hex, including padding. This diagnoses unexpected revision formats;
empty, non-ASCII and control-containing values still stop the check. Software revisions are
vendor strings, not semantic versions: the exact field response
`E1.1.4(V1.7.S2530.1),STDRD` is retained for the account API, display and recovery journal, with only
surrounding padding removed. Unfamiliar printable vendor strings can reach the cloud check.
When understood, the embedded application profile (`V1.7` here) supplies numeric upgrade
ordering and factory-parameter gates; the leading `E1.1.4` does not supply those gates.
For an unfamiliar source or differently labelled builds within the same application profile,
update eligibility comes from the authenticated CN offer; no build-label ordering is guessed.

A bare package target such as `V1.8.0` can match a composite reboot revision containing the
same V profile. This confirms the offered application profile, not an exact build absent from
the package name. A package naming a full composite revision or explicit build must match that
identity; recovery of the old application also retains the full composite source identity.
Factory commands remain separate from the Started sensor OTA experiment.

With one sensor, an OTA followed by parameter writes can establish that combined setup path.
It cannot isolate the effect of firmware from factory provisioning on early readings.

## Test an already-started sensor

If the ordinary check says no update is offered, choose **Recheck with V3 cloud
authentication** in the firmware controls. This comparison is available in release builds too:
it sends a fresh sensor challenge to `/cgmAuth/verify` using the captured account, writes
the authenticated server response back over BLE, waits the normal V3 settling interval,
and requests an offer before replacing that server-authenticated BLE session. It then
restores local authentication and checks the sensor state before exposing installation.
It does not call bindV3, activate, or write factory parameters. A package still needs a
separate Install confirmation. Saved-package recovery is excluded from this new check.

The trace contains `cloud_auth_recheck=begin`, `writeback_complete`, `judge`, and
`local_auth_restored`, plus the usual offer flags. This tests whether fresh server-mediated
authentication changes eligibility; it does not assume the backend requires that proof or
that it will offer firmware. Challenges, signatures and server authentication values are
not logged. A failure or closing the firmware controls retires outstanding callbacks.

Field result from `juggluco-trace-20261028-224815.log.txt`: the started Global sensor
on `E1.2.6(V1.7.SH2616.1),STDRD` reached `writeback_complete` and `judge` three times.
All three authenticated offer responses were `required=false allowed=false image=false`.
Two rechecks also reached `local_auth_restored` and `NO_UPDATE`, retaining active status
3; those complete runs took 29 and 24 seconds. Other rechecks ended in `CLOSED` during
authentication/restoration, without a logged failure. Fresh V3 proof alone did not change
offer eligibility for this sensor/account. This does not establish an activation-state
restriction or parity with the official app's request/client identity. No installation was
offered in these attempts.

`juggluco-trace-20261109-215206.log` repeats this on a fresh Global sensor with the same
revision: both the plain and the V3-authenticated checks returned `required=false
allowed=false image=false`. Preparation and activation then succeeded on the installed
firmware. A later recheck on the activated sensor was refused with `AppDevice_AlreadyUsed`.
Every judge so far sent the full BLE revision (`…,STDRD`). The cloud stores the variant-less
spelling, and a bind in that spelling answered `OTA_UPGRADE_REQUIRED`. So an empty first answer
for a composite revision now gets one more read-only judge in the variant-less spelling
(`offer variantless …` in the trace). An offered package must still be an upgrade of the actual
BLE revision. Installing it stays a separate confirmation.

**Confirmed 2026-11-13** with read-only Global judge calls for sensor `E07291BAA4F5`:

| `deviceVersion` sent | Answer |
|---|---|
| `E1.2.3(V1.7.SH2542.1),STDRD` | no offer |
| `E1.2.3(V1.7.SH2542.1)` | `requiredUpgrade=true`, package `E1.2.7(V1.7.SH2640.3).gbl` |
| `V1.7.SH2542.1` | no offer |
| `E1.2.6(V1.7.SH2616.1)`, with or without `,STDRD` | no offer |

The same sensor then updated to `E1.2.7(V1.7.SH2640.3)` in the official Ottai Global app, and
streamed in JugglucoNG afterwards. The package is named in the variant-less spelling, while the
sensor reads back `…,STDRD`. Post-install verification therefore accepts a readback that differs
from a variant-less composite target only by its variant. A target that names a variant must
match it exactly. A MAC unknown to the cloud answers `AppDevice_NotExist`, so the judge is
per-sensor. Our install path has still not flashed a sensor.

The production GBL parser accepted the downloaded `E1.2.7_V1.7.SH2640.3.gbl` (173,332 bytes,
SHA-256 `7b24460e1f89e319ac2e57f1ff24bd23345168a0b5ae4f4cd40a802b14a16f2a`) offline and
rejected a copy with a corrupted CRC. Physical transfer and reboot verification remain untested
in JugglucoNG.

1. Export its credentials and any history you want to keep. Disconnect it from monitoring
   while retaining local credentials/history. Stop other apps from reconnecting to it. A
   managed record or callback in this test app still prevents the separate BLE session;
   choosing Started sensor does not take over a live monitoring connection.
2. In Ottai setup select the sensor, choose **Check firmware (experimental)**, then
   **Started sensor**. This mode requires an authenticated command status of **3** before
   the experiment. Fresh, ended and unknown entry states are refused.
3. The baseline displays command status, provisioned lifetime in seconds, latest decoded
   live-record number and RTC seconds. Missing/undecodable optional fields show `—`.
   These are observations, not prerequisites that the update must preserve.
4. Review the offered target/version/digest and choose **Install firmware**. The account backend
   must offer an actual newer package for this sensor; there is no guessed image, downgrade
   or bypass of a cloud refusal.
5. After reboot the target firmware must match `2a28` and the sensor must reauthenticate.
   Post-update command states **0–2 (unactivated/reset), 3 (active), and 4 (ended)** are all
   accepted test outcomes. The `OttaiOTA` trace records before/after observations.
   A reset, erased readings, changed lifetime or ended state does not fail the experiment.
6. Export the trace before reconnecting monitoring. This mode performs **no automatic
   reactivation, factory-parameter writes, cloud material rebind, local-history rewrite or
   monitoring restart**. Its purpose is to observe the update, including resets. If it reset
   to an unactivated state, fresh-sensor preparation and any subsequent activation are
   separate explicit actions. This test alone does not reconcile a reset sensor's old
   local/cloud history, timestamps or formula for continued monitoring.

The latest decoded record number is a limited continuity observation, not a full history
comparison or proof of a renewed usable lifetime. No requirement to preserve either is
imposed by the test. The existing fresh-sensor experiment still requires status 0–2 and keeps
its separate provisioning flow.

## Transfer and recovery

- The BLE revision is read up to its first NUL terminator. A Global field trace returned
  `E1.2.6(V1.7.SH2616.1),STDRD` followed by `00 47`; bytes after `00` are excluded from
  cloud offers, saved revision identity and reboot verification. The bounded raw hex
  remains in the trace for diagnosis. Empty or malformed revision prefixes still fail.
- CN 1.44's reported sequence is used: control `00`, exact file bytes on the data
  characteristic, then control `06`. Every write uses a response and waits for its callback.
  The finish byte is deliberately **not** guessed again as `03` on failure.
- Each write has a 60 ms delay, a conservative field-test setting rather than recovered
  official pacing. Chunks are at most 244 bytes and never exceed negotiated MTU minus 3;
  four-byte alignment is preserved except for the final chunk.
- Progress counts acknowledged bytes. A rejected write, false Android start result,
  timeout or unexpected disconnect stops the transaction; uncertain chunks are not retried.
- The exact validated package, original/target revisions, sensor ID, Bluetooth address and
  digest are stored atomically under the app's private `files/ottai-ota/` before transfer.
  No download URL or account credentials are placed in this journal.
- Use **Connect** or **Check firmware** to open recovery after an interruption. A bootloader-only GATT can offer
  an explicit restart of that saved package **only on the recorded address**. It never
  scans neighbouring devices or picks a different image. Address changes and a corrupt or
  missing recovery package require investigation, rather than speculative writes.
- An unfinished journal blocks normal connection and activation until recovery. It is cleared
  after successful Fresh preparation, verified Started completion,
  or an explicit **Discard firmware test** confirmation. Discard first cancels the firmware session’s
  BLE/worker callbacks, then deletes only that sensor's local package/journal. It is disabled
  during transfer or factory writes. It keeps credentials, readings and other sensors intact.
  It does not restore previous firmware/settings or repair a sensor stuck in the bootloader.
  Failure, missing calibration, changed authentication and unreadable journals still expose
  the discard path; clearing app data is not required. If the old application still boots, the
  separate parameter-only action can finish preparation without completing the update.
- When the old application still boots on the saved source revision, the validated journal
  package is reused without another firmware offer or download. In Fresh sensor mode the
  authenticated parameter-only action remains available, including after a firmware-download
  failure. It still needs the account API to refresh materials and successful factory-write ACKs;
  bootloader-only recovery cannot run that action.
- An OTA success report is attempted only after matching BLE version readback and a fresh
  authenticated status allowed by the selected mode. Report failure does not substitute for sensor evidence.
- This report mirrors the official flow and is advisory. No server acknowledgment gates OTA
  success, activation or journal cleanup. Successful shutdown releases BLE/the handler at once
  and lets queued/running reporting finish with normal HTTP timeouts; failure/cancellation still
  interrupts worker tasks. There is no persistent reporting outbox or report-only recovery journal.
  Whether the backend uses these reports for future update eligibility remains unverified.
- Recovery retains the original experiment mode and started-sensor baseline. Select the same
  mode when reopening it. If the new application already boots after an interrupted finish,
  the matching saved target can be verified without flashing again. Old preactivation
  recovery journals remain readable.

## Validation and remaining hardware questions

Package parsing uses the Silicon Labs GBL v3 layout: 8-byte tag headers, `FC0404FC` end tag,
bounded lengths and the end CRC32. An erased `FF` tail is allowed. SHA-256 identifies the
downloaded bytes; it does not authenticate the manufacturer. Bootloader signature enforcement,
package compatibility and actual Ottai acceptance still require hardware evidence.

Factory provisioning follows #727's reported version gates:

- V1.6+ coefficients: `09 | count | float32 LE values | CRC16-Modbus LE`.
- V1.8 calibration: `0B | AES(session, float64 LE k | float64 LE b)`.
- Missing/nonfinite values stop preparation; no calibration defaults are invented. The
  journal can then be explicitly discarded. In V1.8 both packets are constructed and
  validated before either factory write. No default calibration is invented.
- Refreshed preactivation materials are saved with `activeTimeMs = 0`: the bind response's
  echoed request timestamp is not an activation time. Warmup starts from the later actual
  activation, and corroborated live anchors can then establish the confirmed start.
- On Syai, both the preparation bind (`newBindType=2`) and final activation bind
  (`newBindType=1`) send `activeTime` in epoch milliseconds. If a cloud report uses an older
  preparation value in seconds as milliseconds, a December 2026 start appears in January 1970.
  JugglucoNG already converts older seconds values when loading sensor materials.

Only the recovered V1.3–V1.8 profiles and version-named HTTPS `.gbl` offers are accepted.
Download redirects must remain HTTPS; cloud authorization headers are not sent to download
hosts. File size is limited to 2 MiB. Unknown formats fail before transfer.

The local Blutter artifacts cited by #727 were unavailable here. The `06` finish byte,
60 ms pacing, same-address reboot, cloud contract and factory-parameter behavior are therefore
field-test assumptions, not independently confirmed wire facts. A transfer ACK is not a
successful update: target-version readback is required. Existing operation beyond day 15 is
already established; firmware-specific changes to that behavior would be a regression question.

Tests exercise the exact controller used by the session with fake transport completions:
identity/status gates, no implicit installation, acknowledged chunk progression, rejection,
cancellation, duplicate/late callbacks, bootloader recovery, version verification, fresh
materials and parameter gates. They do not establish compatibility with a physical sensor.

References for the generic container/transport, not Ottai-specific opcode semantics:

- [Silicon Labs GBL format definitions](https://github.com/SiliconLabs/gecko_sdk/blob/gsdk_4.4/platform/bootloader/parser/gbl/btl_gbl_format.h)
- [Silicon Labs OTA documentation](https://docs.silabs.com/mcu-bootloader/latest/using-gecko-bootloader-with-bluetooth-apps/03-bluetooth-ota-upgrade)

Firmware files, credentials and raw captures must stay outside the repository.

## Cloud scope

Ordinary CN login, account lookup, binding and activation use the encrypted migration reviewed
in [merged PR #755](https://github.com/ctqvva/JugglucoNG/pull/755), now on main and included
in the #739 test build. The supplied
`juggluco-trace-20261029-023831.log` confirms signed-in CN account/device lookup, V3 validation,
server authentication and `bindV3` credential persistence. Fresh sign-in and physical activation
remain unverified. OTA checks, the explicit V3 authentication
comparison, reports and preparation binds use their own captured client. Global/Syai keep
main's regional transport.

The next trace, `juggluco-trace-20261029-024406.log`, connects after NFC wake and completes
local BLE authentication twice on `E1.1.4(V1.7.S2530.1),STDRD`. Both initial firmware checks
return `required=false allowed=false image=false`. Both explicit V3 rechecks fail before
server-auth write-back with `ota_request_http=200`. That old diagnostic conflates a rejected
business result with an empty/non-JSON response; it does not establish the rejection reason
or activation-based eligibility. Diagnostics now retain bounded machine business codes and
distinguish missing JSON, without logging messages, response bodies or authentication material.

`juggluco-trace-20261029-032045.log` identifies the V3 rejection as
`ota_request_http=200_biz=AppDevice_AlreadyUsed`. The previous setup flow required credentials
for the OTA entry and could run V3 bootstrap plus `bindV3` on row selection. That ordering
made a genuinely pre-bind experiment impossible. Fresh OTA now accepts missing keys, performs
server authentication before the offer/transfer, and postpones binding to explicit preparation.
Selection and automatic material lookup cannot bind, including the temporary-bind fallback.
Existing bound sensors retain the local-key OTA path; this change does not reverse the server's
used classification or prove that unbinding resets it.

Preparation tolerates cloud version metadata that omits the sensor's variant or supplies its
application profile. A conflicting named build or variant is still rejected, and MAC/auth-key
checks remain mandatory. Failure always leaves the explicit discard path available.
