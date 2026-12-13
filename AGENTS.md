# JugglucoNG — repository instructions

Shared rules for all coding agents. Apply the relevant sections; load linked guidance only when needed. This is the authoritative project instruction file.

## Priorities and execution

Android/Wear OS CGM app: Kotlin/Java, Compose Material 3 Expressive, legacy C++ core. [README.md](README.md) lists supported devices; [PRODUCT.md](PRODUCT.md) defines product intent. Glucose safety, data integrity, reliability and accessibility come first. The software is experimental, not clinically validated. Gradually replace legacy/proprietary dependencies with maintainable open implementations; selectively adopt applicable upstream fixes.

- Make the smallest coherent change that solves the task. Technical debt and speculative risks do not expand scope. Report unrelated findings separately. No unsolicited migrations, refactors, dependencies or redesigns. No new proprietary runtime dependencies.
- Start from supplied evidence and source locations. Independently validate decisive claims and challenge proposed fixes, without repeating the investigation. Use targeted searches/ranges; expand only for material uncertainty. Avoid repeated reads, large log dumps, unrelated scans and whole documentation trees. Stop at sufficient evidence; report uncertainty.
- Use subagents only with explicit maintainer authorization. Keep delegated scope and write ownership separate; verify decisive findings yourself. Respect budgets; stop repetitive tool calls or review loops without new evidence.
- Keep reports concise: findings, changes, exact verification, limitations and branch/commit; do not restate the investigation or diff.

## CGM and data safety — mandatory

- Never fabricate readings or present stale, invalid, missing, warm-up or estimated data as valid live measurements. Preserve sensor identity, source, timestamp, validity and calibration across storage, displays and sharing. Distinguish history from live data. Never suppress legitimate readings or infer expiry without explicit maintainer approval.
- Preserve glucose units, trend, freshness, calibration, thresholds and alert semantics across Kotlin, JNI/C++ and integrations. Check mg/dL and mmol/L where relevant. Never silently substitute stock for calibrated values or treat missing data as zero.
- Protocol, decoding and algorithm changes require reproducible evidence, suitable fixtures, boundary cases and regression tests. Distinguish shipped, research and approximate reference implementations; record exact reference artifact identity and provenance in relevant sensor notes. Never silently substitute references. Synthetic parity is not hardware validation; disclose unverified device behavior.
- Full maintainer review is mandatory for [architecture direction §8.3](docs/architecture/direction.md#83-always-full-maintainer-review-regardless-of-recipe): signal processing, timestamps/grids, calibration math, alert thresholds/delivery/snooze/quiet windows, Room schemas/migrations, native storage semantics, possible reading loss/suppression and phone↔watch sensor ownership/handoff. Signal processing, timestamps/grids and withholding readings require explicit maintainer approval.
- Changes to insulin dosing, dose calculator, IOB/eIOB/COB or prediction math also require full maintainer review and explicit approval for behavioral changes. Preserve units, treatment semantics and safety limits; verify boundary cases against appropriate reference evidence.
- Keep live delivery independent of optional backfill, upload, diagnostics and recovery. Avoid unnecessary sensor traffic. Consider relevant reconnect, restart, overlapping-sensor, clock-change, duplicate and live/history interleaving cases.
- Preserve data and compatibility; do not silently weaken TLS/authentication. Never commit credentials, private signing material, vendor APKs/binaries, identifiable health data, sensitive captures or private research dumps. Sanitize shared evidence.

## Architecture and repository map

- Check existing and pending ownership before adding schedulers, state machines, persistence, bridges or abstractions. Prefer one owner. Keep sensor policy driver-local; avoid growing shared god-files such as `SensorBluetooth.java`.
- Keep JNI contracts narrow; trace the actual bridge when relevant. `src/main` must not reference flavor-only classes directly or via `Class.forName`; use registered interfaces.
- Keep BLE callbacks and the main thread responsive. Bound retries/queues, preserve cancellation and reject obsolete-session updates.
- For structural work, read [architecture direction](docs/architecture/direction.md) §§1, 3, 8. No new or revived structural tracks without approval. Synchronize `direction.md` and `direction.ru.md` when decisions change (English authoritative).

`Common/` is the single Gradle module; flavors are `mobile` and `wear`, build types `debug`, `release`, `releasedub`, `releasedub2`. Check actual Gradle source sets: presence on disk does not imply active compilation. Do not resurrect historical sensor/Google flavors.

| Area | Location |
| --- | --- |
| Shared runtime | `Common/src/main/java/tk/glucodata/`; `drivers/<sensor>/`, `drivers/Managed*.kt` |
| Native/JNI | `Natives.java`, registration, `Common/src/main/cpp/`, flavor CMake |
| UI | `Common/src/mobile/java/tk/glucodata/ui/`, `Common/src/wear/` |
| Tests/schema | `Common/src/test/`, `testMobile/`, `testWear/`; `ArchitectureGateTests.kt`; `Common/schemas/` |
| Build/checks | `.github/workflows/`, `scripts/`, `tools/`; `*/jniLibs/` ignored |

Read only relevant references: [storage ownership](docs/architecture/storage-ownership.md); matching driver notes/fixtures in `docs/`; [Clone](docs/clone.md), [backfill](docs/clone-backfill-design.md), [ICE/STUN/TURN](docs/ice-stun-turn.md); [notification modernization](docs/architecture/notification-modernization.md), integration notes and [outbound API](docs/outbound-api.md); [distribution](docs/distribution.md). Code establishes behavior, not correctness. Prefer reproducible reference/hardware evidence for protocol truth; record durable discoveries and limitations.

## UI and localization — when changing UI

Follow precedence: [PRODUCT.md](PRODUCT.md) → [DESIGN.md](DESIGN.md) → [Android M3E skill](.agents/skills/android-m3e-design/SKILL.md) (load relevant references even if not auto-discovered) → [Compose style guide](docs/ui-style-guide.md) → [UI guardrails](scripts/ui-guardrails.py). On older checkouts missing guidance, use the available style guide and report missing files; do not search indefinitely. Reuse shared components, not legacy inconsistencies. Do not redesign unaffected surfaces. Share clinical semantics across phone/Wear, not layouts.

- New user-facing strings need default resources and all shipped locales (`locales_config.xml`, `LocalizationGuardrailTests`; [localization debt](docs/localization-debt.md)). Preserve placeholders/plurals and meaning; never use localized display text as logic state. Report missing translations.
- For material visual changes inspect rendered changed/normal states, light/dark and relevant narrow/large-font/RTL cases as practical; attach available screenshots or disclose missing visual verification. Guardrails are not rendering tests.

## Verification — risk-based, CI-aware

Use focused local tests first, including relevant failure cases. Add regression coverage appropriate to the change. Do not run broad suites or assemble all APK variants by habit. Run additional local checks when they resolve a material risk or CI cannot supply equivalent coverage; do not repeat successful checks without relevant changes. Do not count deferred checks as passed.

- Docs: inspect diff and changed links; no routine build.
- Bounded UI/flavor-local fixes: relevant tests, UI guardrails and affected compilation as needed.
- Shared runtime/drivers/glucose/alerts/storage: targeted regression tests in both affected flavors. For bounded changes, routine full JVM suites and assembly may be delegated to CI; broaden local verification when interactions, risk or evidence warrant it. Include `ArchitectureGateTests` when changing imports or architectural boundaries.
- Native/JNI, source-set, reflection, keep-rule or release-sensitive changes: relevant harnesses and affected debug/release compilation (both flavors for shared changes); release builds exercise R8. Do not defer checks that CI does not cover. Structural tracks must satisfy [direction §8.2](docs/architecture/direction.md).
- Preserve all required CI gates and maintainer-review requirements. Never weaken tests, baselines, architecture boundaries, workflows or severity to pass CI; change stale tests only with evidence. New hard gates need agreement; ratchets may only shrink. Intentional Room schema changes require generated schemas and migration verification.

Use only commands relevant to the task (not a mandatory checklist). Use explicit flavor tasks, not ambiguous `testDebugUnitTest`.

```sh
./gradlew :Common:testMobileDebugUnitTest --tests '<package>.*' :Common:testWearDebugUnitTest --tests '<package>.*'
./gradlew :Common:assembleMobileDebug :Common:assembleWearDebug -PjugglucoAbi=arm64-v8a
./gradlew :Common:assembleMobileRelease :Common:assembleWearRelease -PjugglucoAbi=arm64-v8a
python3 scripts/ui-guardrails.py
python3 -m unittest discover -s scripts/tests -v
python3 -m unittest discover -s scripts/dist/tests -v
```

Omit test filters for full JVM suites; substitute `tk.glucodata.arch.ArchitectureGateTests` for architecture checks. See `tools/run-unit-tests.sh`, CI, relevant `tools/test-*.py`, and `scripts/update-build-inputs.sh --ci`. Serialize shared-checkout Gradle runs.

[CI](.github/workflows/ci.yml) defines required checks and tiers: merge-ready code PRs, main and manual runs get both JVM suites, architecture/UI gates, distribution/native checks and both flavors' debug/release assembly. Draft Kotlin/Java/XML can defer assembly; docs-only get guardrail/distribution/native checks; native/build/unclassified drafts get full CI. Batch changes/checks/review fixes before pushing. Use drafts until ready. `CI gate` intentionally stays red after draft-only runs until merge-ready verification passes; this alone is not a failure to investigate. Diagnose failures before retrying.

Distinguish local, CI and prior results; disclose failures, deferred checks and device limitations. Green CI is not hardware validation or approval. CI arm64 builds are not all-ABI/signed-release validation; clean checkout APKs may lack runtime inputs. Production: `scripts/build-dist.sh`, [distribution instructions](docs/distribution.md); never distribute raw CI artifacts.

## Working tree and delivery

- Inspect assigned branch/worktree, dirty files and existing ownership. Preserve concurrent/user changes. No unauthorized reset, clean, force-push, worktree removal or discarded work.
- Checkpoint coherent work locally before pauses, risky transitions or handoff unless prohibited; stage only your changes, no AI `Co-Authored-By` trailers. Use durable worktrees, not temporary/build directories. If not committing, preserve the diff and report its location. Verify branch/commit/status before reporting work preserved; never leave the sole copy of work uncommitted on a detached HEAD.
- Push, create/update PRs, trigger paid reviews, merge, sign and publish only within authorization. For reviews use applicable `.greptile/rules.md` / `cubic.yaml`, tie findings/checks to head SHA, verify and deduplicate by underlying defect. Explain rejected findings and avoid repetitive review rounds. Use bounded waits.
- Inspect final diff and run `git diff --check`. Keep unrelated changes separate. Report material risks and deferred work.

Optional owner-specific configuration/research may be in ignored `.local/` or locally excluded `SUBAGENTS.md`, `AGENTS/docs/`, `AGENTS/archive/`; load only relevant material, never require or accidentally stage it. Keep personal model routing, transcript recovery and machine-specific tools outside tracked rules.
