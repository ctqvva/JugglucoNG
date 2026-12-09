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
therefore needs the intermediate stages, or two honest streams `observation` and
`stock_display`.

## What the driver already computes (Sibionics)

`SibionicsExactV115GCore` keeps a `DebugState` with every stage:

```
corrected, kalman, compensated, base, adjusted, stageCount,
sensitivity, clipCompensation, esa, deconvolution, display
```

and `SibionicsAlgorithm` exposes:

- `latestSensorObservation()` → `SibionicsSensorObservation` (calibratedMmol, chemicalMmol,
  sensorStateCompensationMmol, qualityFlags, factorySensitivity) — this is the
  **observation** stream, before deconvolution.
- `latestChemicalSignal()` → the pre-compensation chemical signal.

So the stages exist; they are simply not persisted in `history_readings` or exported.

## What to add

### 1. Persist the observation in `history_readings`

Add one column to `HistoryReading` (Room entity, `HistoryReading.kt`):

```kotlin
val observationMgdl: Float = 0f,   // vendor observation (calibrated, pre-deconvolution)
```

Populate it in `SibionicsBleManager` (and the equivalent managers for other families) from
`latestSensorObservation()?.calibratedMmol` instead of `0f`. Keep `rawValue` as it is for
backward compatibility; `observationMgdl` is the new, meaningful field.

For families without a separate observation stage (Libre 2/3, AiDex, Syai, Dexcom), set
`observationMgDl = value` — those drivers already store the display stream, and marking it
explicitly as "observation = display" is itself useful data.

### 2. Export it

In `ExportPackageExporter.toJson` (around line 1050), add:

```kotlin
.put("observationMgDl", observationMgDl.toDouble())
```

and the corresponding field in the import path (`HistoryReading` import, around line 1170).

### 3. (Optional, higher value) Export the DebugState stages for Sibionics

Add a parallel array `debugStages` to the export, one entry per reading, with the fields of
`DebugState` (corrected, kalman, compensated, base, adjusted, deconvolution, display). This
is the only way to measure what each sub-stage does; the observation-vs-display pair alone
cannot separate Kalman from deconvolution.

### 4. Keep the existing `valueMgDl` / `rawValueMgDl`

Do not rename or remove them; downstream consumers (Juggluco itself, Nightscout, xDrip)
read `valueMgDl`. The new field is additive.

## What this unlocks for AAPS

- `observationMgDl` vs `valueMgDl` gives two honest streams. With them the vendor low-pass
  can be identified per family (coherence, lag, gain) instead of guessing from `raw`/`calibrated`.
- The noise form (MA, quadratic, AR(1)) becomes measurable per family, which is the blocker
  for the smoothing work in AAPS #5227.
- Dual-wear becomes unnecessary for families that export their stages.
- The `DebugState` export lets us attribute attenuation to a specific sub-stage.

## Backward compatibility

- New field defaults to `0f` / `NULL`, so old exports import unchanged.
- Schema version bump: 2 → 3, with a migration note.
- No change to existing consumers.

## Files to touch

- `Common/src/mobile/java/tk/glucodata/data/HistoryReading.kt` — add `observationMgDl`.
- `Common/src/mobile/java/tk/glucodata/data/ExportPackageExporter.kt` — serialize + deserialize.
- `Common/src/main/java/tk/glucodata/drivers/sibionics/SibionicsBleManager.kt` — populate from
  `latestSensorObservation()?.calibratedMmol`.
- Equivalent managers for AiDex, Libre, Syai, Dexcom, ican — set `observationMgDl = value`.
- (Optional) `SibionicsExactV115GCore` — expose `debug` in the export.

## Status

Draft for discussion. The AAPS side already reads `EXTRA_RAW` in `XdripSourcePlugin`; once the
export carries `observationMgDl`, a matching `EXTRA_OBSERVATION` (or reuse of `EXTRA_RAW` with
documented semantics) closes the loop.
