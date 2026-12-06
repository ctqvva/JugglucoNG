# JugglucoNG — repository instructions

Shared engineering rules for contributors and coding agents. Read relevant documentation on demand; do not load the entire documentation tree.

## Project and priorities

Native Android/Wear OS CGM app: Material 3 Expressive Compose UI, Kotlin/Java runtime and a legacy C++ core. [README.md](README.md) defines supported devices and integrations. [PRODUCT.md](PRODUCT.md), when present, defines product intent.

Glucose safety, data integrity, reliability and accessibility take precedence over appearance and convenience. The software is experimental; do not imply clinical validation. Gradually replace legacy and proprietary dependencies with maintainable open implementations; selectively adopt upstream fixes where code still overlaps.

## CGM and data safety

- Never fabricate readings or present stale, invalid, missing, warm-up or estimated data as valid live measurements. Preserve sensor identity, source, timestamp, validity and calibration across storage, sharing and displays. Distinguish history from live data. Never suppress legitimate readings or infer expiry without explicit maintainer approval.
- Preserve glucose units, trend, freshness, calibration, thresholds and alert semantics across Kotlin, JNI/C++ and integrations. Check mg/dL and mmol/L where relevant. Never substitute stock values for calibrated data silently or treat missing data as zero.
- Protocol, decode and algorithm changes require reproducible evidence: captures, reference outputs, fixtures, boundary cases and regression tests appropriate to the claim. Synthetic parity is not hardware validation. Report unverified real-device behavior. Distinguish shipped binaries, research binaries and approximate models; document exact reference artifact identity and provenance in the relevant sensor notes. Never silently substitute them.
- Full maintainer review is required for the areas in [architecture direction §8.3](docs/architecture/direction.md#83-always-full-maintainer-review-regardless-of-recipe): signal processing, timestamps/grids, calibration math, alert thresholds/delivery/snooze/quiet windows, Room schemas/migrations, native storage semantics, any potential reading loss or suppression, and phone↔watch sensor ownership/handoff. Signal processing, timestamps/grids and withholding readings require explicit maintainer approval.
- Keep live readings independent of optional backfill, upload, diagnostics and recovery. Avoid unnecessary sensor traffic; consider reconnects, overlapping sensors, restarts, clock changes, duplicate delivery and live/history interleaving as relevant.
- Preserve data and compatibility; do not silently weaken TLS/authentication. Do not commit credentials, private signing material, vendor APKs/binaries, identifiable health data, sensitive captures or private research dumps. Sanitize evidence before sharing.

## Scope and architecture

- Technical debt does not expand task scope. Make the smallest coherent fix; report unrelated issues separately. No unsolicited migrations, broad refactors, dependencies, visual redesigns or new proprietary runtime dependencies.
- Before adding a scheduler, state machine, persistence layer, bridge or abstraction, check current and pending ownership. Prefer a single owner and consolidation over parallel implementations.
- Keep sensor policy driver-local; avoid growing `SensorBluetooth.java` or other shared god-files. Keep JNI contracts narrow. `src/main` must not directly reference mobile/Wear-only classes or load them through `Class.forName`; use registered interfaces. Keep BLE callbacks and the main thread responsive, bound retries/queues, preserve cancellation and prevent obsolete sessions from updating current state.
- Read [architecture direction](docs/architecture/direction.md) (especially §§1, 3, 8) for structural work. Do not revive parked tracks or start another structural track without maintainer approval. Keep `direction.md` and `direction.ru.md` synchronized when changing decisions; the English version is authoritative.

## UI and design (phone and Wear OS)

For UI design and material layout changes, follow this precedence:

1. [PRODUCT.md](PRODUCT.md) — product truth, safety, units and accessibility.
2. [DESIGN.md](DESIGN.md) — visual direction, surface tiers and product constraints.
3. [Android M3 Expressive profile](.agents/skills/android-m3e-design/SKILL.md) — composition and semantic hierarchy; load relevant references even if the runtime does not discover skills automatically.
4. [Compose UI style guide](docs/ui-style-guide.md) — components, tokens, copy and motion.
5. [UI guardrails](scripts/ui-guardrails.py) — mechanical checks.

If the first three sources are not yet present in the checkout, use the existing style guide and report the missing guidance; do not recreate it or search indefinitely. Reuse shared components and profile-conforming patterns, not legacy inconsistencies. Do not redesign unaffected UI. Share clinical semantics across phone and Wear, not layouts.

New user-facing strings require default resources and translations in every shipped locale (`locales_config.xml`, `LocalizationGuardrailTests`). Preserve placeholders/plurals and semantic meaning; do not use translated display text as logic state. See [localization debt](docs/localization-debt.md). Report missing translations.

For material visual changes, inspect rendered normal/changed states, light/dark and relevant narrow/large-font/RTL cases as practical. Attach screenshots when available; disclose if rendering was not performed. Passing guardrails is not visual verification.

## Repository map

- `Common/` is the single Gradle module; `mobile` and `wear` are product flavors. Build types: `debug`, `release`, `releasedub`, `releasedub2`. `Common/build.gradle`, `settings.gradle`, `gradle/` and CI define current configuration. Check actual `sourceSets` before editing historical directories: presence on disk does not imply active compilation. Do not resurrect old sensor/Google flavors.
- `Common/src/main/java/tk/glucodata/` — shared code; `drivers/<sensor>/` — managed drivers and integrations; `drivers/Managed*.kt` — shared runtime, identity and status policies. For JNI trace the actual Java/Kotlin bridge (often `Natives.java`), registration and `Common/src/main/cpp/` implementations/CMake, rather than assuming ownership.
- `Common/src/mobile/java/tk/glucodata/ui/` — phone Compose UI; `Common/src/wear/` — watch UI. Shared/native changes affect both; Wear has a separate CMake configuration.
- `Common/src/test/`, `Common/src/testMobile/`, `Common/src/testWear/` — shared and flavor-specific JVM tests. `Common/src/test/java/tk/glucodata/arch/ArchitectureGateTests.kt` enforces structural boundaries. `Common/schemas/` is the committed Room schema contract.
- `.github/workflows/` — CI/distribution; `scripts/` — build and checks; `tools/` — test harnesses and probes. `*/jniLibs/` is ignored. Production builds use `scripts/build-dist.sh` and [distribution instructions](docs/distribution.md), not raw CI artifacts.

Read when relevant:

| Area | References |
| --- | --- |
| Architecture/storage | [Direction](docs/architecture/direction.md), [storage ownership](docs/architecture/storage-ownership.md) |
| Drivers | Matching sensor notes in `docs/`, including managed Libre and CareSens calibration notes; existing fixtures and harnesses |
| Clone | [Clone](docs/clone.md), [backfill](docs/clone-backfill-design.md), [ICE/STUN/TURN](docs/ice-stun-turn.md) |
| Alerts/integrations | [Notification modernization](docs/architecture/notification-modernization.md), integration notes in `docs/`, [outbound API](docs/outbound-api.md) |
| Build/release | [Distribution](docs/distribution.md), active workflows and scripts |

Code establishes current behavior, not correctness. Prefer reproducible reference/hardware evidence for protocol and algorithm truth; use history and notes for rationale. Record durable discoveries and limitations in relevant docs.

## Verification and CI

Use focused checks during iteration and scale final verification to risk. [CI](.github/workflows/ci.yml) runs both JVM suites (including the architecture gate), UI guardrails, distribution/native checks, and phone/Wear debug and release builds for merge-ready code PRs, main pushes, and manual runs. Draft Kotlin, Java, and XML-resource changes can defer assembly. Documentation-only PRs run the guardrails and distribution/native checks. Native, build, and unclassified changes still run full CI during drafts.

Batch implementation, local verification, and available review fixes before pushing. Use draft PRs during active development, then mark them ready to trigger merge-ready CI. The `CI gate` check verifies the job results required by the tier and stays red after a draft-only run until a merge-ready run passes. Diagnose failed runs before retrying them.

| Change | Local verification |
| --- | --- |
| Documentation only | Diff and changed links; no application rebuild by default. |
| UI/resources or bounded flavor-local fix | Relevant regression tests, guardrails for UI, affected compilation as needed. |
| Shared runtime, drivers, alerts, storage or glucose logic | Focused regression tests plus both full JVM suites where feasible; compile both flavors for shared/native changes. |
| Native/JNI, source-set moves, reflection, keep rules or release-sensitive changes | Relevant harnesses and affected debug/release builds, both flavors when shared; release builds exercise R8. |

For structural tracks, also honor the stricter checks in architecture direction §8.2. Use explicit flavor tasks (`testDebugUnitTest` is ambiguous):

```sh
./gradlew :Common:testMobileDebugUnitTest :Common:testWearDebugUnitTest
./gradlew :Common:assembleMobileDebug :Common:assembleWearDebug -PjugglucoAbi=arm64-v8a
./gradlew :Common:assembleMobileRelease :Common:assembleWearRelease -PjugglucoAbi=arm64-v8a
python3 scripts/ui-guardrails.py
python3 -m unittest discover -s scripts/tests -v
python3 -m unittest discover -s scripts/dist/tests -v
```

Use `--tests '<package>.*'` on a flavor-specific task for focused runs; see `tools/run-unit-tests.sh`. Consult CI for relevant `tools/test-*.py` harnesses and `scripts/update-build-inputs.sh --ci` (build-input audit). Serialize Gradle runs in a shared checkout. Report blocked or disproportionately expensive local checks and the CI validation still needed; do not repeat builds without new evidence.

- Never weaken tests, architecture boundaries, baselines, workflows or failure severity to pass CI. Change stale tests only with evidence. New hard gates need maintainer agreement; ratchets may shrink only. Intentional Room schema changes require generated schemas and migration verification.
- CI arm64-only compilation is not all-ABI, signed-release or device validation. Clean checkout APKs may lack runtime inputs. Do not distribute CI compile artifacts.
- Report actual checks, results, limitations and failures; distinguish local runs from CI/prior reports. Green CI and a mergeable GitHub state are not proof of hardware correctness or maintainer approval.

## Working tree, PRs and handoff

- Inspect the assigned branch/worktree, dirty files and existing ownership before editing. Preserve concurrent/user changes. Do not reset, clean, force-push, remove worktrees or discard work without authorization.
- Default to checkpointing coherent changes in a local commit on the assigned branch before pauses, risky transitions or handoff, unless user/runtime rules prohibit it. Stage only your changes. No AI `Co-Authored-By` trailers. If not committing, preserve the diff and report where it lives. Use durable worktrees, never temporary/build directories; verify branch/commit/status before reporting work preserved.
- Push, create/update PRs, trigger paid reviews, merge, sign and publish only within authorization. For review, consult `.greptile/rules.md` / `cubic.yaml` as relevant. Tie findings and checks to the current head SHA; deduplicate by underlying defect. Verify findings against code/evidence, explain rejected findings, use bounded waits and stop repetitive review loops without new actionable evidence.
- Run `git diff --check` and inspect the final diff. Report scope, behavior change, exact checks, remaining risks and commit/branch as applicable. Keep unrelated work separate.
- Never leave the only copy of uncommitted work on a detached HEAD or report an empty branch as containing completed work.

## Delegation and local context

- Use subagents selectively when available and materially beneficial (bounded investigation, mechanical work, context isolation or independent review). Prefer direct work for small/tightly coupled tasks; avoid redundant or costly multi-agent pipelines without authorization. Keep briefs scoped and verify key conclusions yourself.
- Assign non-overlapping write ownership, serialize shared builds and keep integration and safety decisions with the primary agent. Respect user budgets and runtime permissions. If repeated tool calls produce no new evidence, change strategy or report the blocker.

Optional owner-specific configuration and research may live under ignored `.local/` or in locally excluded `SUBAGENTS.md`, `AGENTS/docs/` and `AGENTS/archive/`. Load only relevant material; do not require it or stage it accidentally. Keep personal model routing, transcript recovery and machine-specific tools outside tracked project rules.
