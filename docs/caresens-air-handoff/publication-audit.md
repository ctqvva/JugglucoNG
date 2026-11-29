# CareSens Air publication eligibility audit

The [Task 04 condition-1 replay](tasks/04-error-4-conditions.md) closed
all **5,275** error-4 publication gaps, and [Task 02](tasks/02-error-1.md)
(`CareSensAirError1.kt`) closes all remaining **1,341** error-1 (`0x01`)
publication gaps across the six affected runs (58 TD episodes).
The 1,050-run sweep now has **0** discrepancies in either direction.
The [combined acceptance audit](acceptance-audit.md) also covers stress
and autonomous clock-fill holdouts. The completed
[Task 04 investigation](tasks/04-error-4-conditions.md) closed the eight
additional error-4 cases at inputs 42–49 of clock-fill holdout 20808/24.
The vendor still supplies app readings.

## Baseline before Task 04

The same 1,050 synthetic runs had **6,616** vendor-withheld records that
passed the open engine's publication gate across 12 runs. The record
keys, glucose values, masks and data types agreed before and after the
Task 09 fix. The tables below retain that baseline and provide the six
condition-1 reproduction targets.

## Error masks and triggering conditions

| Exact vendor mask | Records | Affected runs | Observed onset | Protection needed |
|---|---:|---:|---|---|
| `0x01` | 1,341 | 6 | `err1_result_TD = 1` in all 58 episodes | Task 02's emitted noise bit and latch |
| `0x04` | 5,275 | 6 | `err4_condi[1] = 1` in all six episodes | Task 04's relative-current-loss protection and latch |
| Multiple bits | 0 | 0 | — | — |
| **Total** | **6,616** | **12** | | |

The full compared sweep had 38,887 outputs with overlapping vendor bits.
The table counts exact masks once per output. None of these outputs passed
the open engine's publication gate.

| Exact mask | Bits | Vendor outputs | Engine-eligible |
|---|---|---:|---:|
| `0x05` | 1, 4 | 1,878 | 0 |
| `0x11` | 1, 16 | 118 | 0 |
| `0x14` | 4, 16 | 7,215 | 0 |
| `0x15` | 1, 4, 16 | 331 | 0 |
| `0x24` | 4, 32 | 25,578 | 0 |
| `0x30` | 16, 32 | 3,269 | 0 |
| `0x34` | 4, 16, 32 | 498 | 0 |
| **Total** | | **38,887** | **0** |

For bit 1, `err1_result` and `err1_random_noise_temp_break` are both clear
at every observed onset. The triggering evidence is the vendor's temporary
break (`err1_result_TD`) and emitted bit 1. The separate Task 02 trend
failure in seed 202, run 16 at input 484 remains outside this cohort.

For bit 4, every affected run starts at sequence 1500. The onset record
has only condition 1 set. Of the 5,275 eligible records, 13 still have
condition 1 set and 5,262 have no current error-4 condition set. The latter
carry the latch. Seed 101, run 278 accounts for 4,296 records in a single
episode through the end of the run. This cohort needs protection for
relative signal loss and its persistence independently of Task 02.

## Glucose ranges

Bins use the open engine's unrounded glucose in mg/dL. Vendor glucose
falls into the same bins for all 6,616 records.

| Exact mask | 35–<54 | 54–<70 | 70–<180 | 180–<250 | 250–<505 | Min–max |
|---|---:|---:|---:|---:|---:|---:|
| `0x01` | 2 | 0 | 492 | 476 | 371 | 35.02–407.87 |
| `0x04` | 8 | 21 | 2,090 | 2,396 | 760 | 42.23–402.69 |
| **Total** | **10** | **21** | **2,582** | **2,872** | **1,131** | **35.02–407.87** |

## Affected runs

Run indices are zero-based. Takeover positions count input records. The
eligible sequence span lists the first and last affected record and may
contain gaps. For bit 4 the onset column gives the vendor sequence number
and five-minute current in nA. For bit 1 it gives the number of temporary
break episodes contributing eligible records.

| Seed / run | After input | Mask | Records | Eligible seq span | Glucose min–max (mg/dL) | Onset |
|---|---:|---|---:|---|---|---|
| 101 / 193 | Fresh | `0x01` | 280 | 2070–4484 | 92.98–270.48 | 19 TD episodes |
| 7 / 131 | 1495 | `0x01` | 424 | 1864–4482 | 35.02–372.58 | 19 TD episodes |
| 8 / 126 | 3859 | `0x01` | 77 | 3862–4010 | 149.46–407.87 | 3 TD episodes |
| 8 / 127 | 3361 | `0x01` | 405 | 3980–4724 | 105.89–257.05 | 5 TD episodes |
| 8 / 134 | 647 | `0x01` | 133 | 1250–2433 | 100.71–338.80 | 9 TD episodes |
| 9 / 41 | 1740 | `0x01` | 22 | 4249–4579 | 136.14–148.10 | 3 TD episodes |
| 101 / 16 | Fresh | `0x04` | 70 | 1691–1760 | 47.35–187.59 | 1689, 0.124 nA |
| 101 / 278 | Fresh | `0x04` | 4,296 | 1524–5819 | 64.84–314.56 | 1524, 10.951 nA |
| 202 / 73 | Fresh | `0x04` | 9 | 1531–1539 | 93.54–210.61 | 1531, 12.209 nA |
| 202 / 122 | Fresh | `0x04` | 734 | 1566–2299 | 58.25–402.69 | 1566, 8.457 nA |
| 202 / 202 | Fresh | `0x04` | 131 | 1524–1654 | 42.23–402.11 | 1524, 8.934 nA |
| 8 / 95 | 70 | `0x04` | 35 | 2128–2162 | 49.59–206.18 | 2128, 4.216 nA |

The first contributing episode in seed 8, run 126 starts at input 3851,
before takeover, and contributes eight eligible records. The audit finds
each bit's onset in the complete vendor replay before selecting the
takeover suffix.

## Reproduce

Run from the repository root with the pinned vendor library and JDK set
up as in [Task 00](tasks/00-shared-infrastructure.md).

```sh
python3 tools/caresens-oracle/publication_audit.py /tmp/caresens-publication.csv
```

Run at `3be827dfc` to reproduce the baseline or at the current engine
revision to reproduce the remaining discrepancies. The CSV has one row per
discrepancy with both error masks, glucose values,
data types, current flags and onset measurements. The audit uses the
standard differential's publication gate and first-fill cutoff. The
gate uses engine glucose strictly between 35 and 505 mg/dL, engine error
zero and an engine result other than contact rejection. It measures
eligibility at this gate. App delivery has additional checks.
