---
name: android-m3e-design
description: >-
  Opinionated, deliberately restrictive Material 3 Expressive design profile for
  native Android and Wear OS applications. Use before designing, building,
  modifying, or critiquing any Android or Wear OS screen, dialog, sheet,
  control cluster, or layout composition.
---

# Native Android Material 3 Expressive Profile

A strict, prescriptive profile of Material 3 Expressive for native Android (phone, tablet, Wear OS). Where Material 3 allows several valid choices, this profile specifies **one preferred default**, **allowed alternatives**, and **exception conditions**.

Keep this skill platform-level. Layer product truth (`PRODUCT.md`), product aesthetic direction (`DESIGN.md`), and the repository's Compose implementation guide on top without duplicating them here.

## Normative Levels

- **`MUST` / `MUST NOT`** — Correctness, accessibility, safety, or structural integrity. Violating it is a defect.
- **`DEFAULT`** — Prescribed design choice. Follow it unless a stated **Exception** holds.
- **`MAY`** — Permitted intentional variation within bounds.

## Precedence & Cross-Screen Consistency

When sources disagree, follow this order from highest to lowest:

1. **Product truth & safety** (`PRODUCT.md`)
2. **Product aesthetic direction** (`DESIGN.md`)
3. **This platform profile** (`android-m3e-design`)
4. **Implementation guide** (e.g., `docs/ui-style-guide.md`)
5. **Mechanical guardrails** (e.g., lint / `ui-guardrails.py`)

- **Consistency (`MUST`):** New and modified screens **MUST** use identical composition patterns, control semantics, header rhythm, and destructive treatments as other profile-conforming screens performing the same job.
- **Non-precedent (`MUST NOT`):** Existing legacy screens in the codebase are **not** authoritative design references on their own. When a neighboring screen conflicts with Layers 1–3, follow Layers 1–3 rather than cloning legacy inconsistency.

## Mandatory 4-Step Pre-Code Sequence

Complete steps 1–3 **before writing layout code**:

1. **Pick the Screen Archetype & Surface Tier** ([references/composition-and-actions.md](references/composition-and-actions.md)):
   - **Archetypes:** Settings | Transactional Editor | Status / Recovery | Picker | Wizard | Contextual Sheet | Management List.
   - **Tiers:** Tier 1 (Signature) | Tier 2 (Operational) | Tier 3 (Utility & Technical — default when uncertain).
2. **Map State & Action Scopes** before picking components:
   - Determine whether the **current state** warrants a primary CTA (`0` filled CTAs is normal on healthy or immediate-persistence screens).
   - Separate **Screen-level**, **Section-level**, and **Entity-level** actions; local actions **MUST NOT** compete with the screen's dominant action.
   - Classify each control's semantic role: Hero data | Status/facts | Setting/destination | Primary action | Secondary/alternative | Advanced/rare | Destructive.
3. **Apply the Opinionated Defaults below** (depart only when a stated exception holds).
4. **Verify** ([references/typography-density-alignment.md](references/typography-density-alignment.md)):
   - Run the 8-point structural check, light & dark themes, large font scale (`1.3×+`), narrow width, and RTL wrapping/stacking.

## Opinionated Profile Summary

| Axis | Normative Rule & Preferred Default | Allowed Alternative / Exception |
|---|---|---|
| **Expressiveness** | `DEFAULT`: Restrained, tonal, predictable (Tier 2–3). `MUST NOT`: Decorative flourishes on Tier 3. | `MAY`: State-driven shape morphing, stronger scale contrast, spatial springs on **Tier 1** only. |
| **State-aware CTA** | `DEFAULT`: **0 or 1** `Filled` screen CTA. Healthy, automatic, and non-actionable waiting states (e.g., warmup, auto-retry) have **0** `Filled` CTAs. | Promote a recovery action to `Filled` **only** when state is degraded/missing **and** user intervention can unblock it. |
| **Action scopes** | `MUST`: Screen > Section > Entity visual weight. Local actions use `Tonal`/`Outlined`/icon weight. | `MAY`: One blocked/paused entity card may use a local `Filled` recovery CTA when **no** screen-level `Filled` CTA exists. |
| **FAB** | `DEFAULT`: **0** FABs on Settings, Editors, Pickers, Status, Wizards. `MUST`: Max 1 FAB per screen. | `DEFAULT` on Management List / primary Journal when one frequent creation intent benefits from floating access above scrollable content (otherwise a top-bar or empty-state CTA suffices); `FABMenu` for 2–5 sibling create types. |
| **Button groups & splits** | `DEFAULT`: `ConnectedButtonGroup` = persistent mode/choice; `SplitButton` = 1 dominant action + chevron menu of variants; Connected pair = 2 truly equal peer actions. | Never use `SplitButton` for unrelated actions or equal-weight pairs for asymmetric roles. |
| **Persistence model** | `DEFAULT`: Settings = immediate persistence (no Save button); display any validated single-field input as a read-only row edited in an `AlertDialog`. Creation / multi-field / credential forms = transactional editor (explicit Save/Apply + dirty-discard guard). | `MUST NOT`: Mix instant toggles with an ambiguous global Save button, or embed unsubmitted inline text fields that silently discard on Back. |
| **Sheet vs. Screen** | `DEFAULT`: Sheet = single-step contextual task/picker needing parent visibility. Pushed screen = multi-step flow, complex/keyboard-heavy form (typically 3+ inputs), long/searchable list (typically >12 items). | Treat field/item counts as pragmatic defaults conditioned on user intent and consequence, not rigid cutoffs. `MUST NOT`: Nest multi-screen navigation stacks inside a modal sheet. |
| **Choice controls** | `DEFAULT`: 2 binary → Switch; 2–3 short inline (up to 5 ultra-short numbers/codes that fit 1 line at `1.3×` across locales) → `ConnectedButtonGroup`; 2–4 word options or blocking choices → Radio `AlertDialog`; **5+**, long/bilingual, or searchable → Pushed Picker. | `MUST NOT`: Wrap a `ConnectedButtonGroup` into a 2×2 grid; fall back to a row + Radio `AlertDialog` or vertical list when labels overflow. `MAY`: Tall sheet for 5+ items only when parent preview aids selection. |
| **Containment** | `DEFAULT`: Segmented tonal list (`2dp` seam) for settings; tonal card for entity status+actions; uncontained list for uniform pickers/prose. `MUST NOT`: Nested cards. | `DEFAULT`: No dividers inside `2dp`-seamed tonal groups; `MAY` use subtle `1dp` dividers inside uncontained lists or sheets. |
| **Insets & Chrome** | `MUST`: Edge-to-edge, never obscure controls under bars/cutouts/IME. `DEFAULT`: Fixed top bar on Tier 2–3; each pinned bar owns its edge inset. | `MAY`: Collapsing top bar on top-level browse/editorial feeds only. Scrollable container owns bottom inset only when nothing is pinned beneath it. |
| **Grid & Touch** | `DEFAULT`: `4dp` grid (`2dp` strictly for segmented seams; `1dp` hairlines); `≥8dp` between independent controls. `MUST`: `≥48×48dp` effective touch target. | Exception to `8dp` gap: `2dp`-seamed full-width segmented rows and connected button segments (protected by ≥48dp size & distinct bounds). |
| **Motion** | `DEFAULT`: Material motion scheme tokens (`spatial` springs for geometry/shape, `effects` springs for color/alpha). `MUST`: Respect reduced motion; zero idle animation. | Never hardcode arbitrary generic millisecond durations where Material motion tokens exist. |
| **Wear OS** | `DEFAULT`: Round-native vertical flow (`TransformingLazyColumn`), 1 primary focus/decision per screen, edge-hugging CTA. | `MAY`: Compact 2-icon pair for unambiguous binary actions. `MUST NOT`: Port dense phone forms or multi-button rows. |

## References (Load As Needed)

- **7 Screen Archetypes, State-Aware Hierarchy, Action Scopes & Containment Trees:** [references/composition-and-actions.md](references/composition-and-actions.md)
- **Spacing Rhythm, Optical Alignment, Typography, Motion Tokens, Wear OS & 8-Point Check:** [references/typography-density-alignment.md](references/typography-density-alignment.md)
- **Visual Schematics (Subtle M3-Compliant Failures vs. Conforming Compositions):** [references/decision-examples.md](references/decision-examples.md)
