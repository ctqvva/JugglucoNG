#!/usr/bin/env python3
"""Compare C5 wire replay through the legacy native and managed Kotlin collectors.

The native harness uses the actual legacy packet processing and history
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
        ans.append((time, raw))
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
        for i, (received, frame) in enumerate(frames):
            if i == restart:
                lib.air_test_restart(handle)
            if i == take:
                assert lib.air_test_state(handle, state.ctypes.data), 'production migration guard rejected legacy state'
                history_through = max(stored, default=0)
            count = ct.c_int()
            result = lib.air_test_frame(handle, frame, len(frame), received,
                                        expected[i:i + 1].ctypes.data, ct.byref(count))
            eligible = result == 1 or result > 3
            publication.append((count.value > 0, eligible))
            fills += count.value > 1
            if eligible:
                out = expected[i]
                for sequence in [*out['smooth_seq'], out['seq_number_final']]:
                    if sequence:
                        stored[int(sequence)] = lib.air_test_history(handle, int(sequence))
        return expected, np.array(publication), state, history_through, stored, fills
    finally:
        lib.air_test_close(handle)


def managed(jar, device, frames, restart, state, history_through):
    checkpoint = b'' if state is None else state.tobytes()
    payload = struct.pack('<iiiq', len(frames), restart, history_through, int(device['sensor_start_time'][0]))
    payload += device.tobytes() + struct.pack('<i', len(checkpoint)) + checkpoint
    payload += b''.join(struct.pack('<q', received) + frame for received, frame in frames)
    java_home = os.environ.get('JAVA_HOME')
    java = os.environ.get('JAVA') or (str(Path(java_home) / 'bin/java') if java_home else 'java')
    proc = subprocess.run([java, '-cp', jar, 'ManagedAirCliKt'], input=payload, capture_output=True)
    if proc.returncode:
        raise RuntimeError(proc.stderr.decode())
    result = np.frombuffer(proc.stdout, RESULT)
    assert len(result) == len(frames)
    return result


def compare(name, have, want, flags, first_sequence):
    processed, usable = flags.T
    np.testing.assert_array_equal(have['cursor'], np.arange(first_sequence, first_sequence + len(want)))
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
            ('life-normal', corpus['life-normal'], 1100, 865, ()),
            ('clock-fill-boundaries', corpus['clock-fill-boundaries'], 95, 82, ()),
            ('err2-high3-plateau', corpus['err2-high3-plateau'], 745, 720, ()),
            ('transmitter-error', dict(seed=250, readings=1200), 720, 600, (115, 500, 540)),
        )
        for name, spec, restart, take, skip in cases:
            frame = records(spec, skip)
            device = co.default_device()
            for key in ('slope100', 'vref', 'eapp'):
                device[key][0] = spec.get(key, scenarios.DEFAULTS[key])
            device['sensor_start_time'][0] = frame[0][0] - 300
            want, flags, state, edge, stored, fills = legacy(lib, algorithm, device, frame, restart, take)
            have = managed(jar, device, frame, restart, None, 0)
            compare(name, have, want, flags, 1)
            raw = int(state['seq_prev'][0])
            assert raw == take
            migrated = managed(jar, device, frame[take:], max(1, restart - take), state, edge)
            compare(name + ' migration', migrated, want[take:], flags[take:], take + 1)
            # Reconstruct the writes the legacy routine made (0.1 mg/dL, updates overwrite old rows).
            reconstructed = {}
            for row in have[have['usable'] != 0]:
                for sequence, value in zip(row['history_ids'], row['history']):
                    if sequence and value > 0:
                        reconstructed[int(sequence)] = int(np.floor(value * 10 + .5))
                reconstructed[int(row['sequence'])] = int(np.floor(row['glucose'] * 10 + .5))
            assert reconstructed == {k: v for k, v in stored.items() if v}, name + ' history rewrites'
            print(f'{name}: {len(frame)} C5 inputs, {int(flags[:, 1].sum())} publishable, {fills} fills; '
                  f'{len(migrated)} migrated inputs with persisted restart match', flush=True)


if __name__ == '__main__':
    main()
