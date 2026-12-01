# iCan history recovery and BLE activity

The gap reported for the iCan i3 in issue #1062 is consistent with a confirmed driver bug. The issue has no attached trace, so the exact sequence of events on that device is unknown. The reported low-battery warning and 1.10 V cell measurement establish depletion in one case. The tests and BLE captures in this investigation cannot assign that depletion to the app or rule out a cell or manufacturing defect. [Issue #1062](https://github.com/ctqvva/JugglucoNG/issues/1062)

## Release comparison

| Release | Relevant source behavior |
| --- | --- |
| `1.1.0-Alpha` · `1f76c6434` | Authenticated continuous streaming, HIGH priority during setup and history, and scalar history coverage. The older parser combined the Time Zone and DST bytes and treated zero as UTC. |
| `1.1.1-Alpha` · `a319d5697` | Same iCan history and priority code as 1.1.0. |
| `1.1.2-Alpha` · `b7793883e` | `4bdd48986` corrected clock parsing, cross-checked the reported start against the counter, re-armed history on live gaps, and made every sensor without a repair-generation marker request the whole session first. |
| `1.1.3-Alpha` · `402bc1b4b` | Same iCan history and priority code as 1.1.2. |
| `1.2.2-Alpha` · `8a8e1c36d` | #216 (`ffe870f41`) recorded a single interior gap and let its records pass the tail filter. #242 added wire diagnostics (`18dd7c34c`) and capability reads (`62e613c7c`) and corrected native poll geometry for newly created shells (`e84d24990`). The whole-session migration still took priority. |
| `1.3.3-Alpha` · `9b913e653` and main · `4ed982b8c` | #678 (`31841b572`) added the live-edge retry after refusals. #834 (`612fe5850`) separated decoded overlaps from unsupported SN payloads. #1018 (`aefc3e9f2`) and #1019 (`c59b897d2`, `8558d7d56`, `066501cbb`) made repair transactional, kept completed batches for local retry, and fixed frozen-edge and watchdog handling. The early returns in live-gap detection, broad migration eligibility, and transfer overlap conflict remained. |

Of the 34 commits in the comparison, `4bdd48986` is the only one touching the iCan driver directory. The old clock parsing originated in `c1191eb11`. HIGH originated in `1df7f202e` before the compared releases. The concurrent live delivery introduced in the same commit is important for glucose freshness. [Release comparison](https://github.com/ctqvva/JugglucoNG/compare/1.1.1-Alpha...1.1.2-Alpha) · [Clock, gap and migration commit](https://github.com/ctqvva/JugglucoNG/commit/4bdd48986) · [HIGH priority commit](https://github.com/ctqvva/JugglucoNG/commit/1df7f202e)

The following paths were traced through the release source and exercised by the regression tests where applicable.

- The old driver published the new coverage tail before checking for a live gap. Its gap function returned during a transfer, cooldown, or unsupported-payload suppression before saving what was missing. #216 fixed one case where a stored tail concealed a gap. It retained a single merged range that required every sequence in one batch to clear, including valid readings between separate gaps. [PR #216](https://github.com/ctqvva/JugglucoNG/pull/216)
- The timezone generation defaulted to zero, including on fresh sensors. The request selector then forced the first offset and the receive selector discarded records covered by the tail. This combination could both repeat a large pull and prevent the repair batch from containing the older rows it needed. #1018 documents this receive-side limitation and supplies the transaction and native rebuild used by the fix. [PR #1018](https://github.com/ctqvva/JugglucoNG/pull/1018)
- The live-edge fallback in #678 could recover the latest record. The original missing range remained where it was. Explicit failures were retried with another command prefix and then from the tail, with the latch reset on reconnect. A field trace reported 59 attempts from offset 3 with no records. Other evidence breaks the proposed provisioning and range rules. In #744, an i3 with `F6=0xFFFF` served 3,171 records from offset 3 in roughly three seconds. #242 reports different outcomes from two units with the same firmware. The meaning of `0x0A` is sensor refusal of that request. Its cause may differ by device. [PR #678](https://github.com/ctqvva/JugglucoNG/pull/678) · [Issue #744](https://github.com/ctqvva/JugglucoNG/issues/744) · [PR #242](https://github.com/ctqvva/JugglucoNG/pull/242)
- The November 25 connection traces show authenticated connections at counter and persisted edge 4437 with history skipped. One connection lasted about five minutes, and other attempts disconnected with GATT 133. The logs do not establish whether the Room minute existed. #1019 preserved the original timestamp when recovering a confirmed missing frozen edge, separated live watchdog freshness from distinct history progress, and retained completed batches after local failures. [PR #1019](https://github.com/ctqvva/JugglucoNG/pull/1019)
- #834 corrected the false unsupported classification for a batch of already-covered records. The remaining callback-wide suppression could still follow an actually unparseable batch. The current policy uses a cooldown for that result. [PR #834](https://github.com/ctqvva/JugglucoNG/pull/834)

## Capture replay and link behavior

ATT transactions and HCI completion events were replayed from the existing iOS PacketLogger capture and the official Android CE 01.17.00.19 activation and early-wear capture. The counts below are restricted to connections with a decoded iCan auth challenge. RACP counts include the vendor range commands. The iOS replay includes the old-offset case where the request starts at 30 and returned history reaches 42.

| Observation | Official iOS, one iCGM-t3 | Official Android CE, one iCGM-t3 |
| --- | ---: | ---: |
| Capture span | 7 h 29 min | 3 h 13 min |
| Auth challenge observed | 64 | 115 |
| Observed auth accept | 62 | 113 |
| Paired disconnects | 64 | 114 |
| Median connected time | 27.0 s | 16.9 s |
| Median from last live frame to disconnect, when both were observed | 28.7 s (13 links) | 53.0 s (20 links) |
| Glucose / original range requests | 56 / 46 | 14 / 122 |
| Observed RACP success / no data | 97 / 0 | 137 / 5 |
| F6 requests | 0 | 113 |

The Android trace includes activation and warm-up, and the apps used different mixes of glucose and original history. Both captures show a repeated connect and authenticate pattern. Some links carried history with no captured live frame, and some remained connected for minutes. The Android trace supports a transient connection lifecycle on that app and device. Broader firmware coverage and long-run behavior remain open. The reverse-engineered SDK's `j2` class constructs glucose and original requests from separate offsets, skips a glucose pull when the requested start is beyond the sensor's reported end, and exposes an active disconnect operation. SDK provisioning policy can also gate a history request before it reaches the sensor. [Wire protocol notes](ican-cgm-protocol.md) · [iOS capture analysis](https://github.com/ctqvva/JugglucoNG/issues/676)

The HCI connection events expose these negotiated parameters.

| Capture | At connection | Observed updates | PHY |
| --- | --- | --- | --- |
| iOS | 30 ms interval, latency 0, 720 ms supervision | 120 ms interval, latency 4, 2 s supervision on 52 links | LE 2M in both directions on 64 links |
| Android CE | 48.75 ms interval, latency 0, 5 s supervision | 7.5 ms/0/5 s on 115 links, then 48.75 ms/0/5 s and 107.5 ms/4/2 s on 113 links | No PHY update in the identified connections |

A 7.5 ms interval has about 133 scheduled connection opportunities per second, compared with about 9.3 at 107.5 ms before applying peripheral latency. These are nominal opportunities from the vendor capture. Packet attendance, retransmissions, connection duty cycle on NG, radio current and battery life require measurement. Android's priority call reports that the stack accepted a request. Separate connection-update and PHY callbacks report observable negotiated changes. [Android BluetoothGatt API](https://developer.android.com/reference/android/bluetooth/BluetoothGatt#requestConnectionPriority(int))

## Driver behavior after the changes

- The driver captures each cadence-aligned hole before advancing live coverage, including during a transfer and while a retry is deferred. After reconnect, restart, or a handoff, it can also reconstruct interior holes from two surrounding readings in Mobile Room or Wear native history. A confirmed missing frozen edge keeps its original timestamp. Room tombstones stay excluded. Coverage reads run on the driver worker, and the manager applies results only to the same GATT and sensor. An empty Wear JNI result is valid empty coverage. Leading history without a local anchor remains an initial catch-up case.
- Ordinary catch-up starts at the earliest known missing sequence, or the next slot after stored coverage. The request reuses the setup status or a live observation. The driver accepts live glucose during the transfer and safely admits older expected records. Mobile inserts vacant minutes in a transaction, keeps existing and user-deleted minutes, and counts the rows committed. Wear uses native storage and keeps a refused batch available for local retry. A native mirror import cannot rebase or clear the ordinary history stream.
- Transport interruption, refusal, unsupported data, no records, duplicate-only results, partial recovery, and a pending local write are distinct. A 10-minute progress cooldown requires stored rows. Duplicates and deleted slots use the 30-minute no-progress cooldown, and a failed local write stays queued for local retry. Reconnect leaves the callback's deadline in place. Legacy RACP probing is bounded and keeps the original offset. A missing terminal indication retires history for that GATT after inactivity or the transfer ceiling. Because a late indication cannot identify which request it completed, history may remain deferred for days on a healthy continuous link. A natural or user-initiated reconnect reopens history. Live glucose reception continues, and the separate glucose watchdog can still reconnect a silent link.
- Timezone repair needs local evidence of legacy skew and runs behind ordinary catch-up. Only a dedicated repair can re-read overlaps and replace intervals. The transaction preserves readings outside the returned runs and keeps the durable native rebuild. The dedicated attempt has a separate 24-hour cooldown that survives process restart. A clock shift that produces rows indistinguishable from valid minute buckets can evade detection. Old suspect rows outside the intervals returned by the sensor are retained.
- HIGH is requested during setup and active history. The driver requests BALANCED for idle streaming, after terminal history outcomes, and after a 30-second setup HIGH limit if setup has stalled. It records accepted priority requests separately from observed parameter updates and PHY changes. A false return or exception from BALANCED gets one delayed retry per transition. The connected streaming architecture and existing GATT timeout backoff remain in use. The authenticated reconnect plan can still retry after two seconds, and a stalled advancing-live counter can trigger the existing 210-second watchdog.
- DIS data are reused when cached. The current setup still reads feature and session run time in pre-auth diagnostics when exposed and uses F6 in provisioning and repair. RACP no longer adds a redundant status read. The driver sends neither connection-parameter nor battery polls for the new diagnostics. Battery Service and sensor-card telemetry are tracked by #1059. Phone/Wear ownership continues through the existing Bluetooth ownership path. Tests cover each local store; whether both devices contend on a given phone/watch pair requires an observed handoff. [PR #1059](https://github.com/ctqvva/JugglucoNG/pull/1059)

### Legacy command evidence

Commit `87574e093` documented modern `0x0A` replies on t3 `V01.00.06.00_B0005` and t6 `V01.05.00.00` and introduced a same-offset legacy probe. The available field logs contained 32 such probes across six traces with no confirmed successful legacy completion following a modern refusal. They establish the generic refusal and compatibility behavior in the source, with the need for legacy commands on those units still open. The driver allows one same-offset legacy probe after generic refusal, with a six-hour probe cooldown that survives reconnects of the same sensor callback. A successful or no-data reply to the probe selects legacy for later requests. Explicit modern-command rejection also selects legacy. [Originating compatibility commit](https://github.com/ctqvva/JugglucoNG/commit/87574e093)

## Automated verification

The full Debug unit suites ran on JDK 21. Mobile reported 6,514 tests including one skipped, and Wear reported 4,637 including nine skipped. Both reported zero failures. Mobile and Wear Debug APK assembly also succeeded. The suites include the captured iOS and field CBC/timestamp vectors, the unchanged interval-replacement regressions, and the new manager and Room tests for recovery, local retries, and priority transitions.

## Hardware validation

1. On a running i3, capture one uninterrupted window and two controlled BLE outages. Include one outage while a backlog is still being transferred. Repeat after process restart and through one Phone to Wear handoff. Check the first RACP offset, returned sequences, stored chart minutes, preservation of a deleted minute, and whether requests stop after storage acknowledges the missing readings. Compare with an i6 and a one-minute profile when available.
2. On the same firmware, phone and link conditions, compare the history commit alone with the BALANCED commit for equal healthy streaming and outage windows. Record negotiated interval, latency, supervision timeout and PHY, connection seconds, frequency of authentication and watchdogs, command count and RACP time, delivered cadence and latency. Use an HCI capture to verify updates and actual packet timing that Android callbacks do not report.
3. For battery attribution, collect #1059 telemetry when available and measure current or cell voltage under a defined load with matched lots, including an official-app control. Compare charge used in setup, steady streaming, history and repeated reconnects. A physical wear-duration comparison across more than one sensor is needed to evaluate the reported depletion.
