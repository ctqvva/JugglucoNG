# CareSens Air oracle and acceptance suite

The oracle calls the reference library through the app's `air.hpp` interface
and compares it with the Kotlin engine. See the
[calculation specification](../../docs/caresens-air-open-calibration.md) and
[acceptance report](../../docs/caresens-air-handoff/acceptance-audit.md).

## Setup and reproduction

Use an arm64 host, Python 3.9 or later with NumPy, a C/C++ compiler, `kotlinc`,
JDK 17 on `PATH`, and the repository's Android SDK and Gradle dependencies
already cached for the offline JVM test run. Run from the repository root at a
committed revision. Supply the arm64 Android `libCALCULATION.so` locally. The
runner verifies SHA-256
`0bc4e28b98b8ba4e9ea47db0f4cf413febf596eb94bfe87162432031cd02d4cf`
before calling it. The first execution builds the host shim and the engine CLI
in temporary storage. `KOTLINC` and `JAVA` can override the CLI executables.

```sh
export CARESENS_REFERENCE_LIB=/absolute/path/arm64-v8a/libCALCULATION.so
export JAVA_HOME=/absolute/path/to/jdk-17
export ANDROID_HOME=/absolute/path/to/android-sdk
export PATH="$JAVA_HOME/bin:$PATH"
python3 -c 'import numpy; print(numpy.__version__)'
python3 tools/caresens-oracle/acceptance_baseline.py \
  --output /absolute/path/to/new-results-directory --jobs 3
```

The runner writes exact commands, source hashes, exit statuses, log hashes,
and per-cohort JSON. Use a new output directory for each run. The corpus and
verdict are fixed by `cases()` and `combined_acceptance.py`, including both
publication directions and all three sources of type 4. The
[acceptance report](../../docs/caresens-air-handoff/acceptance-audit.md) lists
counts, tolerances, and the limits of a passing run.

To regenerate a fixture using the pinned binary, supply its name explicitly.
The generator records the reference hash and the digest of packed inputs.
The Kotlin fixture tests independently regenerate and hash those inputs.

```sh
python3 tools/caresens-oracle/make_fixtures.py --fixture err2-delay-either-rate
python3 tools/caresens-oracle/research/err16_loss_trends_probe.py --write-fixture
```

## Dependency map

The roots are the 30 commands from `acceptance_baseline.py` and its CLI
preflight. The map includes imports inside functions, generated or compiled
inputs, and the Android and host tests invoked as subprocesses.

| Root under `research/` | Local dependencies |
|---|---|
| `combined_acceptance.py` | `sc`, `differential`, `publication_audit.SUITES`, `stress` |
| `autonomous_fill_replay.py` | `sc`, `differential` |
| `err2_probe.py` | `sc`, `differential`, `stress`, and `combined_acceptance.mixed_cases` for the branch probes |
| `err1_noise_probe.py` | `sc`, `stress`, `sweep_cases`, `err16_state_probe.Replay` |
| `err16_history_probe.py` | `sc`, `stress`, `sweep_cases`, `err16lib`, `err16_state_probe`, `err16_statistics` |
| `err16_loss_trends_probe.py` | `sc`, `combined_acceptance`, `err16_state_probe`, `err4_relative_loss_probe` |
| `err16_rules.py` | `sc`, `sweep_cases`, `err16lib`, `err16_state_probe` |

- `err4_relative_loss_probe` uses `sweep_cases`, `err16_state_probe`, `sc`,
  `differential` and `publication_audit`. `err16_statistics` uses `Replay`
  and `sc`. `err16_state_probe` uses `err16lib` and `sc`. `stress` uses `sc`.
- `sweep_cases` uses `differential` and `sc`. The case selection and first-match
  helpers came from the archived prototype runner. They use the same seed and
  takeover draw order as the accepted suite.
- `sc` loads `caresens_oracle`, `scenarios` and `make_fixtures`.
  `differential` uses those same modules. `publication_audit` and
  `test_differential` also use this oracle and differential layer.
- `caresens_oracle.py` reads the app's `Common/src/main/cpp/air/air.hpp`,
  compiles `oracle_host.c` and loads the pinned reference. `differential.py`
  compiles `engine-cli/EngineCli.kt` with the production Kotlin calibration sources.
- `tools/test-air-driver.py` uses the legacy Java and native driver sources
  preserved from `e87b3e36a` in `legacy/`, alongside the current shared factory,
  history and checkpoint JNI from `air/java.cpp` and `air.hpp`. The Gradle
  commands use the Android project, calibration tests, and
  `Common/src/test/resources/caresens`. The archived driver and the optional
  reference library are host tooling outside the APK sources.
- `state_map.py`, `layout.py` and `state-offsets.txt` are retained for ABI
  documentation and regeneration. The frozen runs need no exploratory
  snapshots, pickles, CSVs or prototype Kotlin executables.

The permanent archive is
[`research/caresens-air-34a35f29f`](https://github.com/ctqvva/JugglucoNG/tree/34a35f29fe611ad95df63e95e45eefacbcc71ba9).
