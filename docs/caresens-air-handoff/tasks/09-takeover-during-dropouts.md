# Task 09: minute currents after a takeover during dropouts

## Cause and fix

Seed 7, run 99 first differed at input and sequence 1425. The fresh run,
the original takeover after input 1120 and a direct takeover after input
1424 all gave the same discrepancy. Their agreement locates the cause
in processing the record, independently of the state import.

At sequence 1425, zero-based sample 24, four of the preceding six samples
had been limited, so the limiter used the cleaned window. The sample lay
on the strict `1.5 * scale` cutoff to floating-point precision. The open
engine evaluated the distance as `0.007792892299732124` nA and the cutoff
as `0.0077928922997262395` nA, a difference of about seven ULPs of the
window current. It clipped the sample, then changed the flags and two
later samples. The vendor kept the original sample. The resulting
differences propagated through the three-record smoother.

The limiter allows eight ULPs at the magnitude of the current only when
testing this nonzero-MAD cutoff against cleaned history. The standard raw
window, zero-MAD path, known threshold and comparison exclusions retain
their existing behavior.

## Regression fixture

`dropout-takeover` reproduces generation seed 121379890 and the full
1,500 inputs of sweep run 99. Vendor snapshots are stored after the
original takeover point (1120) and during an active dropout (1275, with
about 0.15 nA five-minute current and data type 4). The Kotlin importer
test continues both snapshots to the end and compares factory glucose
at input 1425 to the fixture's float resolution. That check catches the
original error even though the general fixture tolerance accepts it.

From the repository root, using the pinned reference and environment
described in [Task 00](00-shared-infrastructure.md):

```sh
python3 tools/caresens-oracle/make_fixtures.py --fixture dropout-takeover
python3 tools/caresens-oracle/differential.py --fixture dropout-takeover
python3 tools/caresens-oracle/differential.py --seed 7 --runs 150 --import-state
python3 tools/caresens-oracle/differential.py --seed 8 --runs 150 --import-state
```

Both takeover sweeps pass, covering 300 runs and 329,550 inputs. At both
fixture takeover points, input 1425's factory glucose matches the stored
`95.79197693` mg/dL. The previous engine produced `95.79355621` mg/dL at
the fixture's float resolution.
