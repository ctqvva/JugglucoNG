#!/usr/bin/env python3
"""Compare C5 wire replay through the legacy native and managed Kotlin collectors.

The native harness uses the archived legacy packet processing and current native history
routines with the pinned vendor algorithm and a host poll-store double.
The managed CLI runs the actual Kotlin protocol parser, journal, session
and calibration factory. Android GATT callbacks are tested separately.
"""
import ctypes as ct
import importlib.util
import os
from pathlib import Path
import struct
import subprocess
import tempfile

import numpy as np

import caresens_oracle as co
import differential as df
from make_fixtures import DEVELOPMENT, HOLDOUT
import scenarios

ROOT = Path(co.REPO)
ENGINE = Path(df.ENGINE).parent
RESULT = np.dtype([
    ('cursor', '>i4'), ('processed', 'u1'), ('usable', 'u1'), ('sequence', '>i4'),
    ('timestamp', '>i8'), ('type', '>i4'), ('error', '>i4'), ('glucose', '>f8'), ('trend', '>f8'),
    ('history_ids', '>i4', 6), ('history', '>f8', 6),
])
CALL = ct.CFUNCTYPE(ct.c_ubyte, *[ct.c_void_p] * 6)


def bind(directory, ref):
    spec = importlib.util.spec_from_file_location('native_air_tests', ROOT / 'tools/test-air-driver.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    lib = ct.CDLL(str(module.library(directory, shared=True)))
    pointer = ct.c_void_p
    for name, returns, args in (
        ('open', pointer, (pointer, CALL)), ('restart', None, (pointer,)),
        ('state', ct.c_bool, (pointer, pointer)), ('close', None, (pointer,)),
        ('frame', ct.c_int64, (pointer, pointer, ct.c_int, ct.c_int64, pointer, ct.POINTER(ct.c_int))),
        ('history', ct.c_int, (pointer, ct.c_int)),
        ('history_time', ct.c_uint32, (pointer, ct.c_int)),
        ('managed_history', None, (pointer, ct.c_int, ct.c_int64, ct.c_double, pointer, pointer)),
    ):
        fn = getattr(lib, 'air_test_' + name)
        fn.restype = returns
        fn.argtypes = args

    @CALL
    def algorithm(device, record, cal, state, out, debug):
        count = ct.c_ubyte()
        ref.lib.oracle_run(ref.handle, device, record, cal, state, out, debug, ct.byref(count), None, 1)
        return count.value

    return lib, algorithm


def records(spec, skip):
    seq, times, adc, temperature = scenarios.generate(**spec)
    ans = []
    for i, (sequence, time, samples, temp) in enumerate(zip(seq, times, adc, temperature)):
        # AirData: opcode, subopcode, error, rCount, aCount, misc, sequence, time, battery, temperature, ADC.
        raw = struct.pack('<BBBBIIIIHH30H', 0xC5, 1, int(i in skip), 1, 0, 0, sequence, time,
                          0, round(temp * 100), *samples)
        ans.append((time, raw, None))
    return ans


def legacy(lib, algorithm, device, frames, restart, take):
    handle = lib.air_test_open(device.ctypes.data, algorithm)
    expected = np.zeros(len(frames), co.OUTPUT)
    publication = []
    state = np.zeros(1, co.STATE)
    history_through = 0
    stored = {}
    fills = 0
    try:
        for i, (received, frame, announced) in enumerate(frames):
            if i == restart:
                lib.air_test_restart(handle)
            if i == take:
                assert lib.air_test_state(handle, state.ctypes.data), 'production migration guard rejected legacy state'
                history_through = max(stored, default=0)
            count = ct.c_int()
            if announced is not None:
                c4 = struct.pack('<BBH', 0xc4, 1, announced)
                assert lib.air_test_frame(handle, c4, len(c4), received, None, ct.byref(count)) == 3
            result = lib.air_test_frame(handle, frame, len(frame), received,
                                        expected[i:i + 1].ctypes.data, ct.byref(count))
            eligible = result == 1 or result > 3
            publication.append((count.value > 0, eligible, result > 3))
            fills += count.value > 1
            if eligible:
                out = expected[i]
                for sequence in [*out['smooth_seq'], out['seq_number_final']]:
                    if sequence:
                        stored[int(sequence)] = history_at(lib, handle, int(sequence))
        return expected, np.array(publication), state, history_through, stored, fills
    finally:
        lib.air_test_close(handle)


def managed(jar, device, frames, restart, state, history_through):
    checkpoint = b'' if state is None else state.tobytes()
    payload = struct.pack('<iiiq', len(frames), restart, history_through, int(device['sensor_start_time'][0]))
    payload += device.tobytes() + struct.pack('<i', len(checkpoint)) + checkpoint
    payload += b''.join(struct.pack('<qi', received, -1 if count is None else count) + frame
                        for received, frame, count in frames)
    java_home = os.environ.get('JAVA_HOME')
    java = os.environ.get('JAVA') or (str(Path(java_home) / 'bin/java') if java_home else 'java')
    proc = subprocess.run([java, '-cp', jar, 'ManagedAirCliKt'], input=payload, capture_output=True)
    if proc.returncode:
        raise RuntimeError(proc.stderr.decode())
    result = np.frombuffer(proc.stdout, RESULT)
    assert len(result) == len(frames)
    return result, proc.stderr.decode().strip().splitlines()


def compare(name, have, want, flags, frames):
    processed, usable, live = flags.T
    cursor = [struct.unpack_from('<I', frame, 12)[0] for _, frame, _ in frames]
    np.testing.assert_array_equal(have['cursor'], cursor)
    age = np.array([received for received, _, _ in frames]) - have['timestamp']
    np.testing.assert_array_equal(usable & (age >= 0) & (age < 330), live)
    np.testing.assert_array_equal(have['processed'], processed)
    np.testing.assert_array_equal(have['usable'], usable)
    for actual, expected in (
        ('sequence', 'seq_number_final'), ('timestamp', 'measurement_time_standard'),
        ('type', 'data_type'), ('error', 'errcode'),
    ):
        np.testing.assert_array_equal(have[actual][processed], want[expected][processed], err_msg=name + ' ' + actual)
    for actual, expected in (('glucose', 'result_glucose'), ('trend', 'trendrate'), ('history', 'smooth_result_glucose')):
        # Rejected outputs do not carry a comparable history array.
        band = processed & (want['data_type'] != 2)
        np.testing.assert_allclose(have[actual][band], want[expected][band], atol=1e-7, rtol=0, err_msg=name + ' ' + actual)
    # At the publication boundary, verify the precise history ids used for native writes.
    band = usable & (want['smooth_result_glucose'] > 0.0).any(axis=1)
    np.testing.assert_array_equal(have['history_ids'][band], want['smooth_seq'][band], err_msg=name + ' history ids')


def history_at(lib, handle, sequence):
    return (lib.air_test_history(handle, sequence), lib.air_test_history_time(handle, sequence))


def verify_managed_history(lib, algorithm, device, rows, stored):
    handle = lib.air_test_open(device.ctypes.data, algorithm)
    try:
        written = set()
        for row in rows[rows['usable'] != 0]:
            ids = np.array(row['history_ids'], dtype=np.int32)
            values = np.array(row['history'], dtype=np.float64)
            lib.air_test_managed_history(handle, int(row['sequence']), int(row['timestamp']),
                                         row['glucose'], ids.ctypes.data, values.ctypes.data)
            written.update(int(s) for s in ids if s > 0)
            written.add(int(row['sequence']))
        expected = {k: v for k, v in stored.items() if v[0]}
        assert {k: history_at(lib, handle, k) for k in written if history_at(lib, handle, k)[0]} == expected
    finally:
        lib.air_test_close(handle)


def delayed_batches(frames):
    width = 12
    result = []
    for start in range(0, len(frames), width):
        batch = frames[start:start + width]
        received = batch[-1][0] + 40
        for i, (_, frame, _) in enumerate(batch):
            # In the middle of each batch, exercise the native receipt/count sentinel fallback.
            if i in (1, 7):
                frame = frame[:16] + bytes(4) + frame[20:]
            result.append((received, frame, len(batch) if i == 0 else None))
    return result


def main():
    ref = co.Reference()
    if ref.sha256 not in co.KNOWN_REFERENCE:
        raise SystemExit(f'unexpected reference SHA-256 {ref.sha256}')
    sources = [ENGINE / f'CareSensAir{name}.kt'
               for name in ('Qr', 'Protocol', 'FactoryConfig', 'InfoAssembler', 'Journal', 'Engine', 'Session')]
    jar = df.engine_jar(Path(co.HERE) / 'engine-cli/ManagedAirCli.kt', sources)
    with tempfile.TemporaryDirectory(prefix='managed-air-native-') as path:
        lib, algorithm = bind(Path(path), ref)
        corpus = DEVELOPMENT | HOLDOUT
        cases = (
            ('life-normal', corpus['life-normal'], 4310, 865, ()),
            ('clock-fill-boundaries', corpus['clock-fill-boundaries'], 95, 82, ()),
            ('err2-high3-plateau', corpus['err2-high3-plateau'], 745, 720, ()),
            ('transmitter-error', dict(seed=250, readings=1200), 720, 600, (115, 500, 540)),
            ('ordered-gap', dict(seed=39, readings=240), 200, 100, ()),
            ('delayed-clock', dict(seed=251, readings=360), 240, 144, ()),
        )
        for name, spec, restart, take, skip in cases:
            frame = records(spec, skip)
            if name == 'ordered-gap':
                frame = [row for i, row in enumerate(frame) if i not in (22, 23, 82, 105, 106, 214)]
            if name == 'delayed-clock':
                frame = delayed_batches(frame)
            device = co.default_device()
            for key in ('slope100', 'vref', 'eapp'):
                device[key][0] = spec.get(key, scenarios.DEFAULTS[key])
            device['sensor_start_time'][0] = struct.unpack_from('<I', frame[0][1], 16)[0] - 300
            want, flags, state, edge, stored, fills = legacy(lib, algorithm, device, frame, restart, take)
            have, replay_times = managed(jar, device, frame, restart, None, 0)
            compare(name, have, want, flags, frame)
            raw = int(state['seq_prev'][0])
            assert raw == struct.unpack_from('<I', frame[take - 1][1], 12)[0]
            migrated, _ = managed(jar, device, frame[take:], max(1, restart - take), state, edge)
            compare(name + ' migration', migrated, want[take:], flags[take:], frame[take:])
            verify_managed_history(lib, algorithm, device, have, stored)
            print(f'{name}: {len(frame)} C5 inputs, {int(flags[:, 1].sum())} eligible, '
                  f'{int(flags[:, 2].sum())} fresh, {fills} fills; {len(migrated)} migrated inputs match', flush=True)
            if name == 'life-normal':
                print('Full-wear host restart: ' + replay_times[-1], flush=True)



        # Use the legacy C5 path with an empty vendor state, not an uninterrupted wear
        # or a seeded takeover. Match the same retained suffix in the managed journal.
        for spec_name, history_edge in (('holdout-late-takeover-lows', 0),
                                        ('late-start-relative-loss', 1550)):
            spec = corpus[spec_name]
            frame = records(spec, ())[:500]
            restart = 275
            device = co.default_device()
            for key in ('slope100', 'vref', 'eapp'):
                device[key][0] = spec.get(key, scenarios.DEFAULTS[key])
            device['sensor_start_time'][0] = scenarios.BASE_TIME
            want, flags, _, _, stored, _ = legacy(lib, algorithm, device, frame, restart, -1)
            have, _ = managed(jar, device, frame, restart, None, history_edge)
            compare(spec_name, have, want, flags, frame)
            verify_managed_history(lib, algorithm, device, have, stored)
            print(f'{spec_name}: {len(frame)} cold late-start inputs beginning at {spec["start"]}, '
                  f'{int(flags[:, 1].sum())} eligible; persisted restart matches', flush=True)


if __name__ == '__main__':
    main()
