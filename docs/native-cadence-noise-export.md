# Exporting the sensor pipeline stages for noise-shape research

## Why

AAPS research on the UKF smoother (#5227) needs the form of the noise that reaches the
smoother. Today JugglucoNG stores only two glucose fields per reading:

- `value` — the calibrated / auto glucose (mg/dL), which is the **display** stream.
- `rawValue` — the raw sensor value (mg/dL), which in practice equals `value` for most
  families (AiDex, Libre 2, Sibionics 100 %; Syai differs only by a slow gain).

The display stream is already vendor-filtered (Kalman, deconvolution, temperature
compensation). The raw stream is either identical to it or incoherent with it, so the
vendor low-pass cannot be identified from the current export. The noise-shape question
therefore needs an intermediate vendor stream that is distinct from the display value, and
it has to reach research tools without altering operational history.

## What the driver already computes (Sibionics)

`SibionicsExactV115GCore` keeps a `DebugState` with every stage:

```
flags, corrected, kalman, compensated, base, adjusted, stageCount,
sensitivity, clipCompensation, esa, deconvolution, display
```

and `SibionicsAlgorithm` exposes:

- `latestSensorObservation()` → `SibionicsSensorObservation` (calibratedMmol, chemicalMmol,
  sensorStateCompensationMmol, qualityFlags, factorySensitivity) — this is the
  **observation** stream, before deconvolution.
- `latestChemicalSignal()` → the pre-compensation chemical signal.

These stages already exist in the driver; the export simply does not carry all of them.
The `DebugState` sub-stages are not exported in this change.

## What shipped

Each exported reading may carry one optional `observation` object:

```json
"observation": {
  "mgdl": 112.5,
  "stage": "vendor-calibrated-observation",
  "provenance": "reconstructed",
  "algorithm": "stock-replay/eu"
}
```

- `mgdl` — the observation in mg/dL.
- `stage` — always `"vendor-calibrated-observation"`: the vendor's calibrated pre-filter
  stream, distinct from the reading's `valueMgDl`, which may come from a selected or
  adaptive algorithm.
- `provenance` — `"reconstructed"` (Sibionics stock replay) or `"retained"` (AiDex
  factory value read from the retained journal).
- `algorithm` — identifies the algorithm/variant that produced the observation.

The object is emitted **only when an observation exists for that reading**. Absence of the
object means the observation is unavailable; it is never substituted with the display
value or with zero. An observation whose value happens to equal `valueMgDl` is still
emitted.

This is export-only research data:

- The Room history schema and database version are unchanged; `HistoryReading` has no
  observation column and no migration was added.
- Existing export fields keep their meaning; no export `SCHEMA_VERSION` bump was needed.
- Import ignores the `observation` object. The field is not restored into operational
  history; a package with `observation` objects imports identically to one without them.
- The export never fails because observation data is unavailable: missing journals,
  missing configuration or provider errors omit the field for the affected
  readings only.

## Supported families

### Sibionics — `provenance: "reconstructed"`

The observation is a read-only replay of the **stock** vendor algorithm over the retained
source-sample journal, performed on a throwaway algorithm context (never a live driver
context). Each exported reading is joined to an observation by exact timestamp.

- The exported stream is the stock replay's `calibratedMmol` × `MGDL_PER_MMOLL` captured
  per sample. It is the vendor pre-filter observation, not the reading's `valueMgDl`,
  which may come from a selected/adaptive algorithm.
- `algorithm` is `"stock-replay/<variant id>"`: the value is the stock replay's
  output regardless of the sensor's selected algorithm. The replay uses the
  sensor's currently retained variant, short code and sensitivity
  configuration; the selected application algorithm is deliberately not part
  of the label because it does not produce this number.
- Replay requires a retained short code and either a supported sensitivity override
  or a sensitivity decoded from retained inputs. Export skips the sensor if only
  the driver's fallback configuration is available.
- The read-only decoder checks records before folding them by index. Conflicting
  records at one index, mixed variants, gaps, or timestamps that fail to increase
  strictly omit the series. Indices must start at 0 or 1. Identical repeats are safe.
  Compaction can erase earlier revisions, so this check only covers retained evidence.

### AiDex — `provenance: "retained"`

The observation is the vendor factory glucose value read directly from the retained
source journal; no algorithm is run. It is joined to a reading by minute
(`timestamp / 60_000`). Non-finite or non-positive factory values are skipped.
Revisions within a session follow driver origin precedence. A minute containing
records from multiple session starts is omitted. `algorithm` is `"stock-factory"`.

### AnyTime — unavailable in this change

AnyTime readings receive no `observation` object. No AnyTime provider was implemented;
this is a deliberate scope decision rather than a statement that the data never exists.

Feasibility evidence recorded for a possible follow-up:

- Deterministic reconstruction is provable **only for the CT4 MODEL family**: its
  pre-filter value `gluRaw` is computed in `AnytimeCalibrator.kt:164-166`, and a
  side-effect-free replay is possible using a throwaway `AnytimeCalibrator` (public
  constructor at `AnytimeCalibrator.kt:44`) — never the live pooled calibrator.
- CT2 (empirical) and CT3 (native port) expose no pre-filter stage in our code, so there
  is nothing retained to reconstruct.
- CT5's vendor-computed records bypass the retained raw-history window entirely.
- Live timestamps also carry per-push arrival jitter, making an exact join between a
  reading and an observation ambiguous.

## Retention limitations (all families)

- Source journals and configuration can be cleared or evicted; observations exist only
  for samples the driver actually retained.
- Both providers read complete records from the file extent at open without
  invoking repair or writing temporary files. A torn final record is ignored.
- The export caches the four most recently used serials, including misses.
  Revisiting an evicted sensor reloads its retained data.
- Sibionics reconstruction uses the currently retained variant, short code and
  sensitivity. The historical configuration may have differed.
- Retention applies per sensor: readings from a sensor whose retained data is incomplete
  or absent simply omit `observation`.

## Status

Superseded the original "persist a column and export it" draft. The shipped design is
export-only: optional per-reading `observation` joined at export time from retained
driver data, with Room history and import untouched. A future change could still export
Sibionics `DebugState` sub-stages or add a CT4-only AnyTime provider if AAPS research
needs them.
