# Worked Composition Schematics (Subtle M3 Failures vs. Conforming)

Each example contrasts a **subtle failure that technically complies with Material 3 components/tokens** against the **conforming resolution** produced by this profile.

---

## 1. State-Aware Credential Utility (Archetype: Status / Recovery, Tier 3)

**Scenario:** Manage sensor/cloud credentials that normally provision automatically. Operations: *Download credentials*, *Import from file*, *Custom source* (advanced), *Remove credentials* (destructive).

### Subtle M3-Compliant Failure (Credentials ALREADY Present)
```text
+-----------------------------------+
| <- Credentials                    |
+-----------------------------------+
| [ Card: Credentials active      ] |  <- Valid M3 card & padding
| [   Last synced: 2h ago         ] |
|                                   |
| [======== Download creds =======] |  <- BUG: Filled CTA when already healthy!
| [------- Import from file ------] |  <- Valid Tonal button, but competes
| [--------- Custom source -------] |  <- BUG: Advanced option at button peer level
| [------ Remove credentials -----] |  <- BUG: Destructive flush with constructive
+-----------------------------------+
```
*Why it fails despite valid M3 components:* Manufactures false urgency in a healthy state, gives an advanced override the same visual slot as acquisition, and places destructive removal adjacent to routine actions.

### Conforming: Healthy / Automatic State (0 Filled CTAs)
```text
+-----------------------------------+
| <- Credentials                    |
+-----------------------------------+
| +-- Status Card ----------------+ |
| | (✓) Active · Automatic        | |  <- Calm state + freshness
| |     Updated 2h ago            | |
| | [ Refresh ]  [ Import file ]  | |  <- Quiet Outlined/Tonal secondary pair
| +-------------------------------+ |     (stacks full-width if labels wrap)
|                                   |  <- 24dp section gap
| Advanced                          |  <- 8dp to group
| +-- Segmented Row --------------+ |
| | (⚙) Custom source           > | |  <- Quiet navigation/disclosure row
| +-------------------------------+ |
|                                   |  <- 24dp section gap
| +-- Destructive Row ------------+ |
| | (🗑) Remove credentials        | |  <- Muted error tint; opens confirm dialog
| +-------------------------------+ |
+-----------------------------------+
```

### Conforming: Missing / Expired State (1 Promoted Recovery CTA)
```text
+-----------------------------------+
| <- Credentials                    |
+-----------------------------------+
| +-- Status Card (warning tint) -+ |
| | (!) Credentials missing       | |  <- Problem + consequence in 1–2 lines
| |     Readings paused until set | |
| |                               | |
| | [==== Download credentials ===] |  <- PROMOTED: 1 Filled recovery CTA
| | [----- Import from file ------] |  <- Secondary Outlined/Tonal alternative
| +-------------------------------+ |
|                                   |  <- 24dp section gap
| Advanced                          |
| +-- Segmented Row --------------+ |
| | (⚙) Custom source           > | |
| +-------------------------------+ |
+-----------------------------------+
```
*(Note: "Remove credentials" is omitted when no credentials exist.)*

---

## 2. Management List & Action Scope (Phone vs. Wear OS)

**Scenario:** Two configured wireless links (one connected, one paused) with 7 technical diagnostic fields each.

### Subtle M3-Compliant Failure (Scope & Density Collapse)
```text
+-----------------------------------+
| <- Connections                    |
+-----------------------------------+
| +-- Link A (Connected) ---------+ |
| | ● Connected   IP: 192.168...  | |  <- BUG: Color-only dot + 7 raw fields
| | Port: 8795  Proto: v3  Rx: 42 | |     dumped upfront
| | [========= Sync Now =========] |  <- BUG: Entity Filled CTA competes with
| | [Pause] [Edit] [QR] [Delete]  | |     other cards & screen FAB; 4 cramped
| +-------------------------------+ |     buttons wrap labels on narrow screens
| +-- Link B (Paused) ------------+ |
| | [========== Resume ==========] |  <- BUG: 2nd Filled CTA on same viewport
| +-------------------------------+ |
|                             (+)   |  <- Screen FAB fights 2 Filled card CTAs
+-----------------------------------+
```

### Conforming: Phone (Archetype: Management List + Progressive Diagnostics)
```text
+-----------------------------------+
| <- Connections                    |
+-----------------------------------+
| +-- Link A ---------------------+ |
| | Phone Mirror         [ Pause ]| |  <- Header: name + text state + quiet toggle
| | (✓) Connected · 1m ago        | |
| | +- Facts (≤3) --------------+ | |  <- Only daily facts visible
| | | Route   Direct LAN        | | |
| | | Host    192.168.1.14      | | |
| | |        v Details          | | |  <- Remaining 5 tech fields expand inline
| | +---------------------------+ | |
| | [ QR ]   [ Edit ]  [ Delete ] | |  <- Adaptive row; Delete last, error-outlined
| +-------------------------------+ |
|           (8-12dp gap)            |
| +-- Link B (low surface tone) --+ |
| | Tablet Follower     [ Resume ]| |  <- Tonal/distinct when FAB is present
| | (⏸) Paused · 3h ago           | |     (Filled only if no screen CTA competes)
| | [ QR ]   [ Edit ]  [ Delete ] | |
| +-------------------------------+ |
|                             (+)   |  <- Single screen-level creation FAB
+-----------------------------------+
```

### Conforming: Wear OS (Same Principle, Round-Native Layout)
```text
        .--- 12:04 ---.
      /                 \
     |   Phone Mirror    |   <- 1 entity focus
     |  (⏸) Paused · 3h  |   <- Explicit state + tabular age
     |                   |
     |  (=== Resume ===) |   <- 1 edge-hugging primary CTA
      \_________________/       (Diagnostics & Delete stay on phone)
```

---

## 3. Settings Alignment & Persistence Model (Archetype: Settings, Tier 3)

**Scenario:** Feature screen with a master toggle, smoothing window slider, two sub-screen links, and an explanatory note.

### Subtle M3-Compliant Failure (Mixed Persistence + Zigzag Edge)
```text
+-----------------------------------+
| <- Smoothing                      |
+-----------------------------------+
| +-- Card -----------------------+ |
| | Smoothing averages noisy...   | |  <- BUG: 1-line caption boxed in a Card
| +-------------------------------+ |
| +-- Grouped Stack --------------+ |
| | (⏱) Enable smoothing      [o] | |  <- Text starts at x=68dp
| |-------------------------------| |  <- BUG: Divider inside tonal group
| | Window: 15 min     ---o------ | |  <- BUG: Text starts at x=16dp (zigzag!)
| |                               | |     & value embedded in label string
| | (📊) Preview source         > | |  <- Text jumps back to x=68dp
| +-------------------------------+ |
| [============= Save ============] |  <- BUG: Fake Save on instant-apply screen
+-----------------------------------+
```

### Conforming: Immediate-Persistence Settings (Clean Leading Edge, 0 Filled CTAs)
```text
+-----------------------------------+
| <- Smoothing                      |
+-----------------------------------+
| +-- Master Switch Card ---------+ |
| | Enable smoothing          [o] | |  <- Whole feature switch at top
| +-------------------------------+ |
|                                   |  <- 16dp gap
| +-- Flat Control Card ----------+ |  <- Single tonal surface (no inner card)
| | Smoothing window       15 min | |  <- Detached start label + tabular end value
| | ---------(o)----------------- | |     (value stacks under label at 1.3× font)
| | Averages short spikes without | |  <- Unboxed caption inside/under control
| | delaying alerts.              | |
| +-------------------------------+ |
|                                   |  <- 24dp section gap
| Sources                           |  <- 8dp below heading
| +-- Segmented Stack (2dp seam) -+ |
| | (📊) Preview source         > | |  <- Consistent leading-edge equation
| |==2dp seam=====================| |     (no hairline divider)
| | (🔧) Sensor overrides       > | |
| +-------------------------------+ |  <- 0 Save buttons (applies immediately)
+-----------------------------------+
```

---

## 4. Long Bilingual Picker (Archetype: Picker, Tier 3)

**Scenario:** App language selector (System default + 16 languages with native & localized labels).

### Subtle M3-Compliant Failure (Dialog Cramp / Card Wall)
```text
+-----------------------------------+
|  +- AlertDialog ---------------+  |  <- BUG: 16+ bilingual options crammed
|  | Language                    |  |     into a scrolling modal dialog
|  | (o) System default          |  |     (or rendered as 16 separate Cards)
|  | ( ) Deutsch (German)        |  |
|  | ( ) Español (Span...        |  |  <- Truncates at 1.3× font scale
|  |           [Cancel]  [OK]    |  |  <- Extra tap for single-select
|  +-----------------------------+  |
+-----------------------------------+
```

### Conforming: Pushed Picker Screen (Uniform Leading Edge, Immediate Pop)
```text
+-----------------------------------+
| <- Language                   (🔍)|  <- Pinned top bar + search (>12 items)
+-----------------------------------+
| +-- Default --------------------+ |
| | System default            (✓) | |  <- Tonal highlight + checkmark
| | English (United States)       | |
| +-------------------------------+ |
|                                   |  <- 24dp section gap
| All languages                     |  <- 8dp below heading
| +-- Uniform List (no card/row) -+ |
| | Deutsch                       | |  <- Native name (titleMedium)
| | German                        | |  <- Localized name (bodyMedium, variant)
| |                               | |
| | Español                       | |  <- Single clean left edge, no flags,
| | Spanish                       | |     tap selects & returns immediately
| +-------------------------------+ |
+-----------------------------------+
```
