# Composition Archetypes, State-Aware Hierarchy, and Actions

Prescriptive composition rules for whole screens, state-driven emphasis, action scopes, containment, and modality.

## 1. Canonical Whole-Screen Archetypes

Choose one primary archetype before laying out a screen. Do not blend conflicting archetypes (e.g., immediate-persistence settings with a transactional bottom Save bar).

| Archetype | Reading Order (Top → Bottom) | Containment (`DEFAULT`) | Action Ownership & Placement | Responsive Fallback (`MUST` / `DEFAULT`) |
|---|---|---|---|---|
| **1. Settings** *(Tier 3, immediate persistence)* | Pinned top bar → optional feature Master Switch → grouped rows & inline control cards → Advanced/Destructive group at bottom | Segmented tonal rows (`2dp` seam); flat control cards for sliders/choice groups; `20–24dp` between sections | **0** screen-level `Filled` CTAs; every switch/slider/picker applies immediately. Destructive row separated at bottom | Trailing value/control wraps below label before label shrinks to a sliver; wide screens cap readable column width |
| **2. Transactional Editor** *(Tier 2–3, explicit commit)* | Pinned top bar (Close/Back) → validation/context banner (only if error) → grouped form fields → primary commit CTA | Uncontained fields or clean section groups; never nested cards | **1** screen-level `Filled` commit CTA (`Save`, `Connect`) pinned at bottom above nav/IME inset (or top-end action only in dense full-screen modal editors). `MUST`: Confirm discard if dirty | Form scrolls smoothly above pinned CTA & IME; paired Cancel/Save stack full-width if labels wrap |
| **3. Status / Recovery** *(Tier 2 + collapsed Tier 3)* | Pinned top bar → Entity/status header (state in words + glyph + age) → ≤3 essential daily facts → state-aware action area → collapsed Technical Diagnostics → separated Destructive control | Standalone tonal status surface + recessed/quiet fact block; diagnostics collapsed by default | **State-aware:** `0` `Filled` CTAs when healthy, automatic, or waiting without user intervention; promote **1** recovery action (`Reconnect`, `Download`, `Resume`) to `Filled` **only** when an actionable user step can fix/unblock the state | Adaptive button row stacks full-width when labels exceed 1 line; diagnostics rows wrap values under keys at `1.3×+` font scale |
| **4. Picker** *(Tier 3, 5+ or long/bilingual options)* | Pinned top bar (+ search field when >12 items or user-known names) → separated Default/System option → uniform option list → optional bottom `Apply` (multi-select or high-consequence change) | Uncontained edge-to-edge list or single segmented group sharing one leading edge; **no** card per option | Single-select `DEFAULT`: immediate pop for low-consequence picks (`0` bottom CTA); confirm or use `Apply` when selection is high-consequence/disruptive. Multi-select: **1** bottom `Filled` `Apply` | Single leading edge maintained; bilingual primary/secondary lines wrap naturally without fixed row height |
| **5. Wizard** *(Tier 1–2, guided sequence)* | Pinned top bar + attached linear progress bar → compactable Step Hero/instruction → single focused input/choice → sticky bottom CTA bar | Clean open canvas or single focused choice group; one decision per step | **1** bottom full-width `Filled` CTA (`Continue`, `Pair`); optional secondary (`Skip`, `Back`) as `Text`/`Outlined` | Hero folds into compact horizontal header when keyboard is open or height is constrained; content scrolls above sticky CTA |
| **6. Contextual Sheet** *(Tier 2–3, transient sub-task)* | Drag handle → sheet title (+ optional trailing Close) → concise single-step content → optional single bottom CTA | Modal bottom sheet; uncontained content or simple rows (`MAY` use subtle `1dp` dividers; no inner cards) | Max **1** `Filled` CTA only when committing a sub-task; quick pickers apply on tap | Respects top max-height + IME + bottom nav inset; if task grows to 3+ fields or sub-steps, promote to a **Pushed Screen** |
| **7. Management List** *(Tier 2, user-managed entities)* | Pinned top bar → optional compact filter/status strip → vertical stack of uniform entity cards (initial load may surface persistent attention states first, but `MUST` preserve spatial stability—never continuously re-sort on transient live status changes) → FAB or top-bar create CTA | One tonal card per entity (`8–12dp` between cards); identical slot anatomy across states (keep `Edit`/`Delete` in the same footer slot on healthy and broken cards) | **Screen:** 1 FAB (default when creation is frequent; otherwise top-bar/empty-state CTA). **Entity:** quiet local actions (`Outlined`/`Tonal`/icon) inside each card | Multi-column grid or list-detail pane on expanded/tablet width; card footer buttons stack full-width when cramped |

## 2. Surface Tier Budgets

- **Tier 1 (Signature):** Hero focal metric, primary visualization, hardware onboarding hero. `MAY` use 1 state-driven expressive shape, display scale contrast, and spatial spring transitions.
- **Tier 2 (Operational):** Live status, alerts, journal, management lists. `DEFAULT`: tonal hierarchy, tabular figures, restrained M3E press feedback. Zero decorative novelty.
- **Tier 3 (Utility & Technical):** Settings, credentials, pickers, import/export, diagnostics. `DEFAULT`: strictly quiet, uniform grouped lists, progressive disclosure. `MUST NOT`: expressive shapes, display sizes, or decorative emphasis.
- **Tie-breaker (`DEFAULT`):** If unsure between Tier 2 and Tier 3, treat as **Tier 3**.

## 3. State-Aware Hierarchy & Action Scopes

### State-Aware Emphasis (`DEFAULT`)
A screen does **not** automatically get a `Filled` CTA. Visual prominence tracks **current state**, not static feature importance:
- **Healthy / automatic / non-actionable wait (e.g., warmup, auto-retry, remote outage):** `0` `Filled` CTAs. Routine refresh, re-download, or alternative import actions use `Outlined`, `FilledTonal`, or quiet action rows.
- **Actionable degradation (missing / expired / paused / failed with user recovery):** Promote the **single clearest recovery action** to `Filled` only when user intervention can actually resolve or unblock the state.
- **Transactional commit / active wizard step:** **1** `Filled` CTA represents the user's forward commitment.

### Action Scope Rules (`MUST` / `DEFAULT`)
1. **Screen-level actions** (Wizard `Continue`, Editor `Save`, Management List `FAB`): Own the single `Filled` prominence slot. Placed at bottom sticky bar (`minHeight = 56dp`, full-width on phone) or as the single screen FAB.
2. **Section-level actions** (`Import from file`, `Reset section`, `Test endpoint`): Belong inline at the end of their section as `FilledTonal`, `Outlined`, or `Text`. `MUST NOT` match or outrank an active screen-level `Filled` CTA.
3. **Entity-level actions** (card header `Pause`/`Resume`, card footer `QR | Edit | Delete`): Live strictly inside their entity card at compact height and `Outlined`/`Tonal`/icon weight. `MAY` use a local `Filled` button **only** when that specific entity requires recovery/resume *and* no screen-level `Filled` CTA is present.

### Semantic Control Roles (Pick Role Before Component)
- **Primary / Recovery CTA** *(only when state warrants)* → `Filled` button.
- **Secondary / Alternative action** → `FilledTonal` or `Outlined` button (`DEFAULT`: ≤2 visible beside a primary action; demote additional ones to overflow or disclosure).
- **Primary action + related variants** → `SplitButton` (dominant leading action + trailing chevron menu for variants of *that same action*; never unrelated actions).
- **Symmetrical peer pair** (2 equal actions on one object, e.g., `Send | Receive`) → Connected action pair (`ConnectedButtonShapes`).
- **Persistent mode / range selector** (`2–3` short options, up to `5` ultra-short tokens like `3h | 6h | 12h | 24h` fitting 1 line at `1.3×` across locales) → `ConnectedButtonGroup` (multi-select → `FilterChip` group). Never wrap a `ConnectedButtonGroup` into a 2×2 grid; if translated labels overflow, use a settings row + Radio `AlertDialog`.
- **Advanced / rare configuration** → Quiet settings row or collapsed disclosure section (`DEFAULT`: never a button competing with primary/secondary actions).
- **Destructive action** → Visually separated (section gap at bottom, or last in card footer as error-outlined). `MUST` confirm irreversible data loss with a dialog naming **what** is destroyed and a specific verb CTA (never generic "OK").

## 4. Containment & Modality Decision Trees

### Containment (`DEFAULT` / `MUST NOT`)
- Persistent preference or navigation destination with simple trailing slot → **Segmented tonal list row** (`2dp` internal seam).
- Setting whose control does not fit a trailing slot (slider, choice group, revealing switch) → **Control card** (single flat tonal surface, no inner card/header chrome).
- Concrete entity with live status + facts + local actions → **Standalone tonal status card**.
- Uniform long list (pickers, logs) or short explanatory prose → **Uncontained** layout.
- `MUST NOT`: Nest cards inside cards; wrap a 1-line explanation in a card; add a colored vertical accent bar down one side of a rounded card; present an imperative action with preference chrome (trailing toggle, value, or navigation chevron). Legitimate **quiet action rows** (e.g., `Clear stored keys`, `Export backup`—clear verb, no preference chrome) are allowed in utility/destructive sections.
- `DEFAULT`: Omit dividers inside `2dp`-seamed tonal groups (`MAY` use subtle `1dp` dividers inside uncontained lists or sheets).

### Sheet vs. Dialog vs. Pushed Screen (`DEFAULT` — conditioned on user intent & consequence)
- **Inline expansion:** First choice for optional details, diagnostics, or 1–2 conditional settings.
- **AlertDialog:** Blocking confirmation (especially destructive), 1 short text input, or `2–4` exclusive blocking choices. Never a long scrollable list.
- **Modal Bottom Sheet:** Single-step contextual task, quick action menu, or `5+` item picker when seeing the parent screen aids the choice and consequence is low/contained. `MUST NOT` host multi-step nested navigation or keyboard-heavy multi-field forms.
- **Pushed Screen:** Long/bilingual/searchable pickers (`5+` items), complex or keyboard-heavy forms (typically `3+` fields), multi-step flows, and views with sub-destinations.

## 5. Chrome & Inset Ownership

- `MUST`: Render edge-to-edge; never let status bars, navigation bars, display cutouts, or IME obscure content or interactive controls.
- `MUST`: Honor predictive system Back on every pushed screen and sheet.
- `DEFAULT` **Inset ownership (no double padding, no clipped scroll edges):**
  - **Top bar** owns top status-bar inset (fixed on Tier 2–3, subtle tonal shift when scrolled under; `MAY` collapse only on top-level editorial/browse feeds).
  - **Pinned bottom bar** (bottom nav bar, sticky CTA bar) owns bottom navigation-bar inset (and IME inset when sticky above keyboard).
  - **Scrollable container** owns bottom/IME inset via `contentPadding` (never outer container padding) **only** when nothing is pinned beneath it.
