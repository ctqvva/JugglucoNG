#!/usr/bin/env python3
"""Run the fixed PR #1041 offline acceptance corpus; never generate new cohorts.

Use the pinned local vendor library, NumPy, Kotlin/JDK and Android/Gradle
setup from docs/caresens-air-handoff/tasks/00-shared-infrastructure.md.
Outputs are append-only per run directory: exact commands, logs, summaries,
revision, source fingerprints, reference hash and exit statuses.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time

REPO = Path(__file__).resolve().parents[2]
ORACLE = 'tools/caresens-oracle'
RESEARCH = f'{ORACLE}/research'
REFERENCE = '0bc4e28b98b8ba4e9ea47db0f4cf413febf596eb94bfe87162432031cd02d4cf'
BASELINE = 'caresens-air-format11-v1'


def cases(output):
    py = sys.executable
    rows = []

    def audit(name, *args):
        rows.append((name, [py, f'{RESEARCH}/combined_acceptance.py', *args,
                            '--json', str(output / f'{name}.json')]))

    for seed in (101, 202, 303, 7, 8, 9):
        audit(f'standard-{seed}', str(seed))
    for suite in ('fixtures', 'stress'):
        audit(suite, suite)
    audit('clock-101', '101', '--clock-fill', '--runs', '100')
    for seed in (10808, 20808, 340281):
        audit(f'clock-{seed}', str(seed), '--clock-fill', '--runs', '60')
        rows.append((f'fill-state-{seed}', [py, f'{RESEARCH}/autonomous_fill_replay.py',
                                         '--seed', str(seed), '--runs', '60']))
    audit('clock-20808-run24', '20808', '--clock-fill', '--run', '24')
    rows += [
        ('fill-state-established', [py, f'{RESEARCH}/autonomous_fill_replay.py']),
        ('error2-established', [py, f'{RESEARCH}/err2_probe.py', '--all']),
        ('error2-delay-branches', [py, f'{RESEARCH}/err2_probe.py', '--delay-branches']),
        ('error1-established', [py, f'{RESEARCH}/err1_noise_probe.py', '--all']),
        ('error16-early-boundary', [py, f'{RESEARCH}/err16_history_probe.py', '--early-stress-boundary']),
        ('error16-loss-trends', [py, f'{RESEARCH}/err16_loss_trends_probe.py']),
        ('error16-established-rules', [py, f'{RESEARCH}/err16_rules.py', '--fixtures']),
    ]
    for seed in (610701, 610702, 610711):
        audit(f'mixed-{seed}', str(seed), '--mixed', '--runs', '60')
    rows += [
        ('oracle-unit', [py, '-m', 'unittest', 'discover', '-s', ORACLE]),
        ('native-library', [py, 'tools/test-air-driver.py', 'library']),
        ('native-gatt', [py, 'tools/test-air-driver.py', 'gatt']),
        ('mobile-wear-unit', ['./gradlew', '--offline', ':Common:testMobileDebugUnitTest',
                              ':Common:testWearDebugUnitTest']),
    ]
    return rows


def fingerprint():
    # Exact code + regression inputs in the frozen corpus, independent of later
    # prose or evidence-only commits. Git supplies paths so ignored build outputs
    # and the local proprietary binary are never part of this fingerprint.
    paths = subprocess.check_output([
        'git', 'ls-files', 'Common/src/main/java/tk/glucodata/drivers/caresens/calibration',
        'Common/src/test/java/tk/glucodata/drivers/caresens/calibration',
        'Common/src/test/resources/caresens', 'tools/caresens-oracle',
        'tools/test-air-driver.py', 'Common/src/main/cpp/air',
    ], cwd=REPO, text=True).splitlines()
    return {p: hashlib.sha256((REPO / p).read_bytes()).hexdigest() for p in paths}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--output', type=Path, required=True, help='new directory for immutable run evidence')
    p.add_argument('--jobs', type=int, choices=(1, 2, 3), default=3)
    args = p.parse_args()
    reference = Path(os.environ.get('CARESENS_REFERENCE_LIB', ''))
    if not reference.is_file() or hashlib.sha256(reference.read_bytes()).hexdigest() != REFERENCE:
        p.error('CARESENS_REFERENCE_LIB must point at the pinned arm64 reference library')
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    revision = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=REPO, text=True).strip()
    if subprocess.check_output(['git', 'status', '--porcelain', '--untracked-files=no'], cwd=REPO):
        p.error('commit tracked changes before running the baseline')
    started = datetime.now(timezone.utc).isoformat()
    sources = fingerprint()
    # Compile the common CLI once before concurrent jobs share its immutable jar.
    preflight = [sys.executable, '-c',
                 f'import sys; sys.path.insert(0, {str(REPO / ORACLE)!r}); '
                 'import differential as df; print(df.engine_jar())']
    with (output / 'preflight.log').open('wb') as log:
        subprocess.run(preflight, cwd=REPO, stdout=log, stderr=subprocess.STDOUT, check=True)

    def run(row):
        name, command = row
        before = time.monotonic()
        with (output / f'{name}.log').open('wb') as log:
            result = subprocess.run(command, cwd=REPO, stdout=log, stderr=subprocess.STDOUT)
        elapsed = round(time.monotonic() - before, 3)
        print(f'{name}: exit={result.returncode}, {elapsed:.1f}s', flush=True)
        return dict(name=name, command=command, exit_code=result.returncode, seconds=elapsed,
                    log=f'{name}.log', log_sha256=hashlib.sha256((output / f'{name}.log').read_bytes()).hexdigest())

    rows = cases(output)
    results = []
    with ThreadPoolExecutor(max_workers=args.jobs) as pool:
        futures = {pool.submit(run, row): row[0] for row in rows}
        for future in as_completed(futures):
            results.append(future.result())
            (output / 'progress.json').write_text(json.dumps(results, indent=2) + '\n')
    unchanged = fingerprint() == sources
    results.sort(key=lambda row: next(i for i, case in enumerate(rows) if case[0] == row['name']))
    passed = unchanged and all(row['exit_code'] == 0 for row in results)
    manifest = dict(baseline=BASELINE, tested_revision=revision, reference_sha256=REFERENCE,
                    started_utc=started, finished_utc=datetime.now(timezone.utc).isoformat(),
                    python=sys.version, jobs=args.jobs, source_sha256=sources,
                    sources_unchanged=unchanged, passed=passed, checks=results)
    (output / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
    print(f'{BASELINE}: {len(results)} checks, passed={passed}, sources_unchanged={unchanged}', flush=True)
    return int(not passed)


if __name__ == '__main__':
    raise SystemExit(main())
