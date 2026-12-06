# Rhythm, Optical Alignment, Typography, Motion, and Wear OS

Platform rules for spatial precision, scaling resilience, motion tokens, and Wear OS adaptation.

## 1. Spacing Rhythm & Touch-Target Rules

- **Base grid (`DEFAULT`):** `4dp` multiples (`4, 8, 12, 16, 20, 24, 32dp`).
- **Explicit non-4dp exceptions:**
  - `2dp` — **only** for the internal seam between adjacent items inside one M3 Expressive segmented group (list stack or connected button group).
  - `1dp` — **only** for hairline outlines, borders, or chart/drawing strokes.
  - Any other non-4dp spacing (`3, 5, 6, 10, 14, 18dp`) requires a documented optical-correction reason.
- **Two proximity mechanisms (do not conflate them):**
  1. *Open spacing rhythm (`DEFAULT`):* `tight pair (4dp, e.g. title → subtitle)` < `related siblings (8–12dp)` < `unrelated groups / sections (20–24dp)`.
  2. *Segmented tonal grouping (`DEFAULT`):* Sibling rows inside one group share outer/inner corner radii and a `2dp` seam (the container shape binds them, while internal padding stays `12–16dp`); separate distinct groups by `20–24dp`.
- **Heading attachment (`MUST`):** Space above a section heading (`20–24dp`) exceeds space below it (`8dp`) so the heading unambiguously belongs to the group beneath it.
- **Touch targets (`MUST` / `DEFAULT`):**
  - `MUST`: Every interactive control maintains an effective touch target `≥48×48dp` (visually compact chips/toggles must keep `≥48dp` touch bounds).
  - `DEFAULT`: Independent icon buttons and sibling standalone buttons keep `≥8dp` separation.
  - **Exception:** Full-width segmented rows (`2dp` vertical seam) and `ConnectedButtonGroup` segments (`2dp` horizontal seam) are exempt from the `8dp` gap because each segment's own `≥48dp` target size and distinct container shape prevent accidental taps.

## 2. Optical Alignment & Leading-Edge Discipline

- **One left edge per reading column (`MUST`):** Vertical text that scans as one list starts at one x-coordinate.
- **Shared leading-edge equation (`DEFAULT`):** Keep `container start inset + leading icon/tile width + icon-to-text gap` identical across every row in one group. Do not mix icon-led rows with iconless unindented rows in the same segmented stack—either align text to the shared inset, give every row a meaningful glyph, or split them into separate groups.
- **Inline expansion anchor (`MUST`):** When a row or card expands inline, its collapsed trigger stays at the exact same leading edge inside the expanded container. Do not simultaneously animate width, corner radius, and content height.
- **Icon-to-text vertical pairing (`DEFAULT`):** Center-align leading icons on 1–2 line rows; top-align to the first line's optical center on 3+ line wrapping rows so icons never float in empty space.
- **Tabular numerals (`MUST`):** Apply `tnum` to live metrics, deltas, timestamps, aligned tables, and slider readouts so changing digits never jitter.

## 3. Typography, Color & Scaling Resilience

- **Scale & weight before color (`DEFAULT`):** Establish primary vs. supporting hierarchy through Material type roles (`headline`/`title`/`body`/`label` + emphasized variants) before adding accent color.
- **Type restraint:**
  - `DEFAULT`: One sans family across Tier 2–3 Operational/Utility UI.
  - `MUST NOT`: Use `display*` styles or uppercase eyebrow kickers above headings on Tier 3 utility screens.
  - `MUST`: Use `sp` for text, keep a `11sp` legibility floor, and use `minHeight` (never fixed `height`) on buttons, inputs, and text rows.
- **Large-font & narrow-width fallbacks (`MUST`):**
  - Every `label + trailing control/value` row must wrap or move the trailing slot below when narrow width or `1.3×–2.0×` font scale would squeeze the label into a narrow column.
  - Side-by-side sibling buttons stack full-width whenever any label cannot fit on one line.
- **Color & dark theme:**
  - `MUST`: Use semantic theme color roles for UI chrome so light, dark, and high-contrast modes adapt cleanly; reserve fixed palettes strictly for domain-invariant semantics (e.g., clinical ranges).
  - `MUST NOT`: Convey status by color alone—pair color with words and/or a distinct glyph (never an unlabeled colored dot).
  - `DEFAULT`: Accent color marks only active selection, live status, and state-warranted primary CTAs. Separate dark-theme layers via tonal surface steps, not drop shadows or stark black/white inversions.

## 4. Motion Discipline

- **Material motion tokens (`DEFAULT`):** Use Material 3 Expressive motion scheme tokens instead of ad-hoc millisecond durations:
  - **Spatial springs** (`fastSpatial` / `defaultSpatial` / `slowSpatial`) for position, size, expansion, and shape morphing (controlled overshoot permitted on Tier 1–2).
  - **Effects springs** (`fastEffects` / `defaultEffects` / `slowEffects`) for color, alpha, and tonal shifts (critically damped, zero overshoot).
- **Correctness (`MUST`):**
  - Motion conveys state change or direct manipulation feedback—never decoration.
  - Zero continuous animation at rest (idle loops drain battery and distract).
  - Respect system Remove Animations / reduced motion with instant cuts or subtle effects fades.

## 5. Wear OS Adaptation (Shared Principles, Distinct Layouts)

Wear OS shares identical **priority hierarchy, state-aware emphasis, semantic color discipline, and restraint** with phone, while adapting geometry to the wrist:

- **Round-native layout (`DEFAULT`):** Use circular-aware vertical flows (`TransformingLazyColumn` / scaled list items) and edge-hugging bottom CTAs rather than rectangular card walls.
- **Single-focus rule (`DEFAULT`):** At most **1** primary focal datum or **1** primary action per watch screen. Keep multi-field forms, credential imports, and advanced configuration on the phone.
- **Tap-safe controls (`MUST`):** Full-width pill controls (`≥48–52dp` height) with 1–2 word labels; `MAY` use a compact 2-icon pair only for unambiguous binary actions. `MUST NOT` port horizontal multi-text button rows or nested scroll containers.
- **Always-on & low-light safety (`MUST`):** High contrast on dark surfaces, tabular numerals, zero idle motion.

## 6. Pre-Ship 8-Point Structural Check

Verify every touched screen before finishing:

1. **State-aware hierarchy:** Does the eye land on the right focal item, and is a `Filled` CTA present **only** if the current state warrants one?
2. **Action scope:** Do section-level and entity-level actions stay subordinate to any screen-level CTA?
3. **Proximity & rhythm:** Do section headings sit closer to their group (`8dp`) than the prior section (`20–24dp`), with no off-grid ad-hoc gaps?
4. **Role similarity:** Do identical-looking controls have identical semantic roles, and are destructive/advanced options visually distinct?
5. **Economy:** Can any card wrapper, divider, repeated metric, or competing option (`>4` choices at a decision point) be removed without losing clarity?
6. **Optical alignment:** Do sibling rows share one clean leading edge, and do trailing slots/buttons stack cleanly at `1.3×` font scale and narrow width?
7. **Affordance & accessibility:** `≥48dp` targets, visible press feedback, no color-only status, dark & light themes checked.
8. **Consistency & tier restraint:** Matches other profile-conforming screens and stays strictly inside its Surface Tier budget.
