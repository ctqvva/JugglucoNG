import unittest

import numpy as np

import caresens_oracle as co
import differential as df
import publication_audit


class ComparisonTest(unittest.TestCase):
    def inputs(self, n):
        engine = np.zeros(n, df.RESULT)
        vendor = np.zeros(n, co.OUTPUT)
        debug = np.zeros(n, co.DEBUG)
        engine['glucose'] = vendor['result_glucose'] = 100
        engine['exact'] = 1
        return engine, vendor, debug

    def test_error4_exclusion_leaves_other_bits_scored(self):
        engine, vendor, debug = self.inputs(3)
        vendor['errcode'] = [8, 4, 1 | 2 | 4 | 16 | 32]
        result = df.compare_records(engine, vendor, debug, np.ones(3), np.array([False, True, True]), df.MODELLED)
        self.assertEqual(('modelled errors', 2), result.first)
        self.assertEqual([1, 1, 2, 1, 1, 1, 0, 0], result.mismatches.tolist())
        self.assertEqual([1, 1, 0, 0, 1, 1, 0, 0], result.scored_mismatches.tolist())
        result = df.compare_records(engine, vendor, debug, np.ones(3), np.array([False, True, True]), 8)
        self.assertEqual(('modelled errors', 0), result.first)

    def test_error4_exclusion_follows_only_unmodelled_latches_including_filled_slots(self):
        out = np.zeros((7, 4), co.OUTPUT)
        debug = np.zeros((7, 4), co.DEBUG)
        count = np.array([1, 2, 1, 1, 1, 1, 1])
        out['seq_number_final'][:, 0] = [10, 11, 13, 14, 15, 17, 18]
        out['seq_number_final'][1, 1] = 12
        out['errcode'][:, 0] = [4, 4, 4, 4, 4, 4, 0]
        out['errcode'][1, 1] = 4
        debug['err4_condi'][0, 0, 2] = 1
        debug['err4_condi'][1, 0, 1] = 1
        debug['err4_condi'][2, 0, 3] = 1
        out['data_type'][3, 0] = 2
        debug['err4_condi'][4, 0, 4] = 1
        np.testing.assert_array_equal(
            df.error4_exclusions(out, debug, count), [True, False, False, False, True, False, False],
        )

    def test_eligibility_tracks_both_directions_and_native_range(self):
        engine, vendor, _ = self.inputs(5)
        vendor['errcode'][0] = 2
        engine['error'][1] = 1
        vendor['result_glucose'][2] = 35
        engine['glucose'][3] = 505
        engine['type'][4] = 2
        vendor_ok, engine_ok = df.publication_eligibility(engine, vendor, np.ones(5))
        np.testing.assert_array_equal(engine_ok & ~vendor_ok, [True, False, True, False, False])
        np.testing.assert_array_equal(vendor_ok & ~engine_ok, [False, True, False, True, True])

    def test_withheld_uses_live_range_and_stops_at_first_fill(self):
        engine, vendor, debug = self.inputs(7)
        vendor['errcode'] = 16
        vendor['errcode'][3] = 0
        engine['exact'] = 0
        engine['glucose'][1:3] = [35, 505]
        engine['error'][4] = 1
        result = df.compare_records(engine, vendor, debug, np.array([1, 1, 1, 0, 1, 2, 1]), np.zeros(7, bool), 0)
        self.assertIsNone(result.first)
        self.assertEqual((2, 1), (result.withheld, result.withheld_error))
        self.assertEqual(1, result.withheld_error16)
        self.assertEqual((5, 2), (result.compared, result.after_fill))
        self.assertEqual(4, result.mismatches[df.BITS.index(16)])

    def test_finite_to_nan_is_a_numeric_mismatch(self):
        engine, vendor, debug = self.inputs(2)
        engine['glucose'] = np.nan
        vendor['result_glucose'][0] = np.nan
        result = df.compare_records(engine, vendor, debug, np.ones(2), np.zeros(2, bool), 0)
        self.assertEqual(('glucose', 1), result.first)

    def test_comparison_checks_measured_outputs_on_and_after_fills(self):
        engine, vendor, debug = self.inputs(6)
        counts = np.array([1, 2, 1, 3, 1, 1])
        vendor['errcode'][4] = 16
        engine['glucose'][5] = 101
        result = df.compare_records(engine, vendor, debug, counts, np.zeros(6, bool), df.MODELLED,
                                    continue_after_fill=True)
        self.assertEqual(('modelled errors', 4), result.first)
        self.assertEqual((6, 2, 3), (result.compared, result.after_fill, result.post_fill))
        self.assertEqual(1, result.withheld_error16)
        engine['exact'][2] = 0
        result = df.compare_records(engine, vendor, debug, counts, np.zeros(6, bool), df.MODELLED,
                                    continue_after_fill=True)
        self.assertEqual(('unresolved fill', 2), result.first)

    def test_audit_keeps_both_overlapping_onsets_and_uses_the_takeover_prefix(self):
        engine, vendor, debug = self.inputs(5)
        vendor['seq_number_final'] = [10, 11, 12, 13, 15]
        vendor['errcode'] = [1, 5, 5, 4, 5]
        debug['err4_condi'][1, 1] = 1
        debug['err4_condi'][4, 2] = 1
        rows = list(publication_audit.audit_rows(7, 0, 2, engine[2:], vendor, debug, np.ones(3, bool)))
        self.assertEqual([5, 4, 5], [row['vendor_mask'] for row in rows])
        self.assertEqual((1, 2, '1'), (rows[0]['err1_onset_input'], rows[0]['err4_onset_input'], rows[0]['err4_onset_conditions']))
        self.assertEqual((5, 5, '2'), (rows[2]['err1_onset_input'], rows[2]['err4_onset_input'], rows[2]['err4_onset_conditions']))


if __name__ == '__main__':
    unittest.main()
