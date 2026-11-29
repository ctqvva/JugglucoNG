"""Recover and independently verify CareSens Air clock-fill sample generation."""
import argparse
import os
from pathlib import Path
import struct
import subprocess

from sc import REF, co, np
from record_filling_probe import inputs
import differential as df


def geometry(gap):
    count = (gap - 180) // 300
    first = gap - count * 300
    ends = first + 300 * np.arange(count)
    sample = ends[:, None] - 290.0 + 10 * np.arange(30)
    if count > 1 or first < 300:
        origin = max(0, first - 290) if count > 1 else 0
        sample[0] = origin + (first - origin) * np.arange(1, 31) / 30
    span = float(gap - 200)
    u = sample + 50.0
    cubic = u * u * (3 * span - u) / (2 * span * span * span)
    return ends, sample, span, cubic, u - span * cubic


def coefficients(span):
    divisor = 440 * span + 69800
    left = span / divisor
    right = 69800 / span / divisor
    return np.array([left, -6.4 * left, 5.4 * left - right, right])


class Measurement:
    def __init__(self):
        self.device = co.default_device()
        records = inputs()
        _, _, _, self.state, _ = REF.run(self.device, records[:40])
        self.next = records[40:41].copy()
        self.time = int(records[39]['measurement_time_standard'])

    def run(self, gap, block_sums, temperatures=(34.0, 35.0)):
        # Distribute the fractional means without overflowing a uint16 sample.
        blocks = (block_sums[:, None] // 10 + (np.arange(10) < block_sums[:, None] % 10))
        return self.waveform(gap, blocks[:3].ravel(), np.tile(blocks[-1], 3), temperatures)

    def waveform(self, gap, previous, current, temperatures):
        state = self.state.copy()
        record = self.next.copy()
        state['adc_prev'][0] = previous
        state['temp_prev'][0] = temperatures[0]
        record['workout'][0] = current
        record['temperature'][0] = temperatures[1]
        record['measurement_time_standard'][0] = self.time + gap
        count, output, debug, after, _ = REF.run(self.device, record, state=state)
        if count[0] == 1:
            assert output[0, 0]['data_type'] == 2
        else:
            assert count[0] == (gap - 180) // 300 + 1
        return output[0, :count[0] - 1]['workout'], debug[0, :count[0] - 1]['temperature'], after[0]


def measure_slopes(measurement, gap):
    _, _, span, cubic, slope_term = geometry(gap)
    # Change one block mean at a time. Opposite perturbations around 30,000
    # avoid wraparound and bound the error from integer ADC quantization.
    pulse = 80000 * np.eye(4, dtype='i8')
    response = []
    for delta in pulse:
        hi = measurement.run(gap, 300000 + delta)[0].astype('i8')
        lo = measurement.run(gap, 300000 - delta)[0].astype('i8')
        response.append(((hi - lo) / 16000.0).ravel())
    fixed = np.array([0, 0, 1, 0])[:, None] + np.array([0, 0, -1, 1])[:, None] * cubic.ravel()
    term = slope_term.ravel()
    measured = (np.array(response) - fixed) @ term / (term @ term)
    np.testing.assert_allclose(measured, coefficients(span), atol=8e-7, rtol=0, err_msg=f'gap {gap}')
    return measured


def validate(measurement, engine):
    rng = np.random.default_rng(5208)
    samples = temperatures_checked = 0
    rejected = 0
    requests, expected = bytearray(), bytearray()
    case_count = 0
    answer = np.dtype([('temperature', '<f8'), ('adc', '<u2', 30)])
    for gap in range(480, 1380):
        ends, sample, span, cubic, slope_term = geometry(gap)
        for i in range(36):
            if i % 3 == 0:
                wave = rng.integers(0, 65536, (2, 30))
            elif i % 3 == 1:
                wave = np.repeat(rng.integers(1000, 50000, (2, 3)), 10, axis=1) + rng.integers(-500, 501, (2, 30))
            else:
                wave = rng.integers(1000, 50000, (2, 1)) + rng.integers(-70, 71, (2, 30))
            temperatures = rng.integers(-50000, 560001, 2) / 1e4 if i & 1 else rng.integers(1600, 5601, 2) / 100
            adc, observed_temps, after = measurement.waveform(gap, *wave, temperatures)
            if not adc.size:
                rejected += 1
                continue
            mean = wave.mean(axis=1, keepdims=True)
            deviation = wave.std(axis=1, ddof=1, keepdims=True)
            supports = np.where(abs(wave - mean) > 2 * deviation, mean, wave)
            a, b, anchor, end = supports.ravel()[:40].reshape(4, 10).mean(axis=1)
            change = end - anchor
            derivative = (span * ((a - anchor) - 6.4 * (b - anchor)) + 69800 / span * change) / (440 * span + 69800)
            predicted = np.trunc(anchor + change * cubic + derivative * slope_term + 0.5).astype('i8') & 65535
            np.testing.assert_array_equal(predicted, adc, err_msg=f'gap {gap}, input waveforms {wave}')
            temps = (temperatures[0] * (gap - ends) + temperatures[1] * ends) / gap
            predicted_temps = np.trunc(np.rint(temps * 1e12) / 1e10 + 0.5) / 100
            np.testing.assert_array_equal(predicted_temps, observed_temps, err_msg=f'gap {gap}, temperatures {temperatures}')
            # State keeps only three sample records, including the measured one.
            all_times = np.r_[np.floor(sample + 0.5), (gap - 290 + 10 * np.arange(30))[None, :]]
            expected_times = all_times[-3:].ravel() + measurement.time
            np.testing.assert_array_equal(after['time_10sec_arr'][-len(expected_times):], expected_times)
            if engine:
                requests += struct.pack('<Hdd', gap, *temperatures)
                requests += wave.astype('<u2').tobytes()
                rows = np.zeros(adc.shape[0], answer)
                rows['temperature'], rows['adc'] = observed_temps, adc
                expected += rows.tobytes()
                case_count += 1
            samples += adc.size
            temperatures_checked += len(observed_temps)
    print(f'Exact: {samples:,} synthesized ADCs and {temperatures_checked:,} temperatures across all 900 gaps; '
          f'{rejected} contact rejections')
    if engine:
        cli = Path(df.CLI).with_name('FillSamplesCli.kt')
        jar = df.engine_jar(cli)
        java_home = os.environ.get('JAVA_HOME')
        java = os.environ.get('JAVA') or (str(Path(java_home) / 'bin/java') if java_home else 'java')
        output = subprocess.run([java, '-cp', jar, 'FillSamplesCliKt'],
                                input=struct.pack('<I', case_count) + requests, capture_output=True, check=True)
        np.testing.assert_array_equal(np.frombuffer(output.stdout, answer), np.frombuffer(expected, answer))
        print(f'Kotlin production synthesizer matched all {case_count:,} independent waveform pairs.')


def half_step_rounding(measurement):
    for lower in (0, 3000, 32767, 65534):
        wave = np.tile(np.repeat([lower, lower + 1], 5), 3)
        for gap in range(480, 1380):
            adc, temps, _ = measurement.waveform(gap, wave, wave, (34.125, 34.125))
            assert adc.size and np.all(adc == lower + 1) and np.all(temps == 34.13)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--engine', action='store_true', help='also verify the production Kotlin synthesizer')
    args = parser.parse_args()
    if REF.sha256 not in co.KNOWN_REFERENCE:
        raise SystemExit(f'unexpected reference SHA-256: {REF.sha256}')
    print(f'Reference SHA-256: {REF.sha256}')
    measurement = Measurement()
    estimated = np.array([measure_slopes(measurement, gap) for gap in range(480, 1380)])
    span = np.arange(280, 1180, dtype=float)
    constants = np.linalg.lstsq(np.c_[np.ones(len(span)), 1 / span], 1 / estimated[:, 0], rcond=None)[0]
    print(f'Estimated divisor constants from controlled samples: {constants}')
    validate(measurement, args.engine)
    half_step_rounding(measurement)


if __name__ == '__main__':
    main()
