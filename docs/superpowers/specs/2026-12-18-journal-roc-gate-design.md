# ROC gate for journal-derived calibration points — design (short)

Date: 2026-12-18. Approved in conversation ("делаем") after the calibration
accuracy discussion (immediate application vs xDrip's 10–15 min delay).

## Intent and why

A finger stick logged in the journal becomes a calibration point by pairing the
meter value with the nearest stored sensor reading (`JournalCalibrationPolicy`,
±10 min window). On a rising or falling glucose that pair carries
`lag × rate-of-change` error (blood↔interstitial lag ≈ 10 min), and because the
live projection re-resolves immediately and fresh points dominate the fit
(`fresh` weights: ~8 h effective half-life, ×1.25 newest boost,
`CalibrationMath.kt:217-224,290`), one bad point steers the curve for hours.
xDrip avoids this by refusing to apply a calibration for 10–15 minutes; our
equivalent is to not let a point measured against a fast-moving sensor into the
fit in the first place.

## Goals

- A journal-derived point entered while the sensor's rate of change exceeds a
  threshold is inserted **disabled** — recorded, visible in the calibration
  list, but not steering the fit or the live value.
- Flat-glucose entries behave exactly as today.
- The user's own on/off choice for a derived point still survives a re-pair
  (existing merge rule, `JournalCalibrationPolicy.kt:133`).
- Pure policy change: no Room schema change, no UI change, no
  `CalibrationMath` change.

## Non-goals / anti-goals

- Manual calibrations (calibration sheet, `CalibrationBottomSheet`) are NOT
  gated — a hand entry is the user's deliberate call.
- No lag-aware pairing (pairing against `t + lag`), no application delay, no
  weighting changes in the fit. Those are separate decisions needing real-data
  validation.
- The gate must never delete the journal entry, the derived point, or a row
  the user enabled.

## Approaches considered

1. **ROC gate at insert (chosen).** Minimum code, lives in the pure policy
   already responsible for pairing, reversible per point by the user, and the
   exact analogue of xDrip's "don't calibrate on fast arrows" rule — except
   automatic, because the pairing is done by the policy, not the human.
2. Lag-aware pairing against a future reading — effectively xDrip's delay in
   pairing form; changes the model's inputs, needs oracle/A-B validation first.
3. Conditional (ROC-scaled) point weights inside `CalibrationMath` — model
   change, affects every surface including the watch, highest blast radius.

## Design (the how, as decided in conversation + my calls)

- Gate lives in `JournalCalibrationPolicy.plan` (pure, testable).
- Slope estimate: least squares over the stored readings within ±15 min of the
  entry timestamp, computed on the **same lane the point pairs against**
  (`autoValue`, falling back to `rawValue` — the pairing logic at
  `JournalCalibrationPolicy.kt:107-110`), converted to mg/dL via the existing
  `isMmol` factor when needed.
- Threshold: **1.0 mg/dL/min** (constant in the policy object, pinned by
  tests). Roughly "more than one arrow" of movement.
- Fewer than 2 readings inside the window ⇒ no trustworthy slope ⇒ the point
  is **allowed** (gate cannot fire on evidence it does not have).
- A gated insert lands with `isEnabled = false`. The existing
  `merged = row.copy(id = current.id, isEnabled = current.isEnabled)` keeps a
  re-pair from overriding the user's toggle, so a point the user enabled stays
  enabled; correspondingly the gate only ever acts at **first insert** and
  never retro-disables an existing enabled row.
- KDoc on the policy states the rule and the reason so the disabled point in
  the list is explainable from the code.

## What is left to the builder

- Exact helper shape (`slopeMgdlPerMinute`) and test list are in the plan
  (`docs/superpowers/plans/…`), not here.
