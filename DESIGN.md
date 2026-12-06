# Design Direction — JugglucoNG

> **Authority:** This document is **prescriptive**. It defines how JugglucoNG should be designed, not how legacy screens happen to look today. Existing screens in `Common/src/` are not authoritative design precedents; when an existing screen conflicts with this document or the platform profile (`.agents/skills/android-m3e-design/`), follow the specification. Maintain strict consistency across **new and profile-conforming screens** without cloning legacy inconsistencies.

For product truth and safety invariants, see [PRODUCT.md](PRODUCT.md).
For platform-level Material 3 Expressive rules, archetypes, and decision trees, see [.agents/skills/android-m3e-design/SKILL.md](.agents/skills/android-m3e-design/SKILL.md).
For Compose components, tokens, copy formatting, and motion APIs, see [docs/ui-style-guide.md](docs/ui-style-guide.md).

---

## 1. Aesthetic Position

**Precision with selective expressiveness.**

JugglucoNG is a continuous medical monitoring instrument built natively for Android and Wear OS. It should feel calm, trustworthy, and deliberately engineered—never coldly industrial on its signature surfaces, and never theatrical on its operational or configuration screens.

| Axis | JugglucoNG Position | What this rules out |
|---|---|---|
| Clinical ↔ Playful | **Clinical with warmth** | Gamified badges, cartoon metaphors, celebratory effects on routine telemetry |
| Restrained ↔ Decorative | **Restrained** | Decorative gradients, background blobs, idle motion, ornamental dividers |
| Compact ↔ Spacious | **Purposefully dense on telemetry; calm on setup** | Cramped settings walls or bloated whitespace hiding key readings |
| Native ↔ Bespoke | **Native Android / Wear OS citizen** | Ported iOS chrome, web-app layouts, custom navigation paradigms |
| Quiet ↔ Expressive | **Quiet by default; expressive at earned peaks** | Turning settings, credentials, or diagnostics into showcase surfaces |
| Technical ↔ Consumer | **Consumer clarity with honest technical depth** | Hiding needed diagnostics, or dumping raw protocol jargon onto primary flows |

Not every screen needs to be interesting. Every screen needs to feel intentional.

---

## 2. Surface Tier Assignment

JugglucoNG maps its screens onto the three platform surface tiers defined in `.agents/skills/android-m3e-design/`:

### Tier 1 — Signature (Expressive permitted, tightly scoped)
- Primary dashboard glucose hero (current reading, trend direction, freshness)
- Primary glucose timeline, AGP, and Time-in-Range visualizations
- Sensor hardware depictions and onboarding/wizard connection heroes

**Allowed here (`MAY`):** Distinctive shape morphing tied to real state (trend direction, pairing scene), stronger scale contrast for the headline reading, purposeful spatial springs on state transitions.

### Tier 2 — Operational (Restrained, high-clarity)
- Active sensor, meter, follower, and phone-to-phone mirror status views
- Alarms and alerts management
- Statistics summaries and reports
- Meal, insulin, and note journal entry

**Allowed here (`DEFAULT`):** Clear tonal grouping, state-aware status-plus-action cards, compact tabular figures, immediate state visibility. Zero decorative novelty.

### Tier 3 — Utility, Configuration & Diagnostics (Strictly quiet)
- Settings hierarchies, preference screens, and sub-screens
- Account, credential, key, and import/export management
- Language, unit, and source pickers
- Advanced network, Nightscout, broadcast, and BLE diagnostics

**Allowed here (`DEFAULT`):** Predictable grouped lists, state-aware semantic action hierarchy (often zero filled primary CTAs when healthy or immediate-persistence), calm surface tones, progressive disclosure for advanced fields. Expressive flourishes are prohibited (`MUST NOT`).

---

## 3. Domain & Clinical Visual Invariants (`MUST`)

1. **Glucose reads first.** Current value, trend arrow, reading age, and active alarm/staleness state outrank all secondary chrome. Nothing decorative competes with them.
2. **Fixed clinical semantics.** Glucose range colors and urgency tones (very low, low, in-range, high, stale/error) remain invariant across Dynamic Color / wallpaper themes. Theme accents govern UI chrome and interaction, never clinical meaning.
3. **Risk outranks benign context.** Hypoglycemia (`very low`, `low`), stale data, and lost connectivity visually outrank neutral metadata and optional settings.
4. **One canonical statement per metric.** Never repeat the same summary figure (GMI/A1c, TIR headline, current reading) across competing cards or headers on one viewport.
5. **Unit neutrality.** Every reading, delta, threshold, and axis honors the active unit (`mg/dL` or `mmol/L`) consistently with tabular numerals.
6. **Honest hardware depiction.** CGM sensors appear as recognizable, stylised hardware silhouettes in theme-coherent neutrals—never vendor marketing logos or generic placeholder icons.
7. **Low-light & overnight readability.** Dark theme is a first-class surface, used during overnight checks. Contrast must stay crisp without harsh glare or glowing halos.

---

## 4. Phone & Wear OS Alignment

Phone and Wear OS share **principles and clinical hierarchy**, not layouts:

- **Shared across both (`MUST`):** Reading → direction → age/staleness → alert state → clearest next action (only when state warrants one). Identical semantic meaning for urgency colors, units, and labels.
- **Phone (`mobile`):** Supports multi-step sensor wizards, interactive history charts, grouped configuration screens, and expandable technical diagnostics.
- **Wear OS (`wear`):** Strictly glance-and-act. Embrace the round viewport, keep one primary focus per view, prefer edge-hugging actions and vertical flows over multi-button clusters, and keep complex configuration or credential management on the phone.

---

## 5. Design exclusions

- **Fashionable AI-design slop:** Gratuitous asymmetry, eyebrow kickers above titles, oversized display type on settings screens, neon/mesh gradients, decorative glassmorphism, or visual novelty across sibling screens.
- **Manufactured urgency:** Promoting routine, fallback, or healthy-state controls to filled primary CTAs just so every screen has a bright button.
- **Equal-weight action walls:** Giving primary recovery, secondary alternatives, advanced options, and destructive actions the same filled accent style.
- **Role confusion:** Imperative actions disguised with preference chrome (toggle/value/chevron) instead of buttons or clear verb-led quiet action rows, or one-line captions wrapped inside standalone cards.
- **Legacy precedent cloning:** Copying an inconsistent older screen's layout, corner radius, or button styling just because it exists in the codebase.
