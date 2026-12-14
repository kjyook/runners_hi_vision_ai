import copy
import unittest

import numpy as np

from consensus import acceptance_mask
from train import choose_threshold, metrics, predictions


def observation(**changes):
    a = dict(person_visible='yes', head_down='yes', phone_interaction='no',
             reading_or_writing='yes', desk_resting='no')
    a.update(changes)
    return {'aPredictions': a}


class ConsensusTests(unittest.TestCase):
    def test_disagreement_only_defers_without_rewriting_a_or_b(self):
        rows = [observation(), observation(desk_resting='yes'),
                observation(phone_interaction='yes'), observation(person_visible='no'),
                observation(reading_or_writing='unknown'), observation()]
        p = np.array([[.01, .98, .01]]*5 + [[.01, .01, .98]])
        before_rows, before_p = copy.deepcopy(rows), p.copy()
        mask = acceptance_mask(p, rows)
        self.assertEqual(predictions(p, .5, mask).tolist(), [1, 2, 2, 2, 2, 2])
        self.assertEqual(rows, before_rows)
        np.testing.assert_array_equal(p, before_p)
        # Neither absent nor not-reading is converted into a negative study label.
        no = np.array([[.98, .01, .01]]*2)
        self.assertEqual(predictions(no, .5, acceptance_mask(no, [observation(desk_resting='yes'),
                         observation(reading_or_writing='no')])).tolist(), [0, 2])

    def test_deferral_does_not_remove_bad_probability_from_calibration_metrics(self):
        p = np.array([[.01, .98, .01], [.98, .01, .01], [.01, .98, .01]])
        truth = np.array([0, 0, 2])
        original = metrics(p, truth)
        deferred = metrics(p, truth, accept_mask=np.array([False, True, False]))
        self.assertEqual(deferred['selectedKnown'], 1)
        self.assertEqual(deferred['selectiveAccuracy'], 1.)
        self.assertEqual(deferred['knownBinaryRows'], 2)
        for key in ('knownBinaryBrier', 'knownBinaryEce10', 'multiclassBrier', 'knownProbabilityBrier'):
            self.assertEqual(deferred[key], original[key])

    def test_calibration_gate_respects_disagreement_and_infeasibility(self):
        p = np.array([[.01, .98, .01], [.98, .01, .01], [.01, .98, .01]])
        truth = np.array([1, 0, 2])
        threshold, gate = choose_threshold(p, truth, np.array([True, True, False]))
        self.assertTrue(gate['targetFeasibleOnCalibration'])
        self.assertEqual(predictions(p, threshold, np.array([True, True, False])).tolist(), [1, 0, 2])
        threshold, gate = choose_threshold(p, truth, np.zeros(3, dtype=bool))
        self.assertFalse(gate['targetFeasibleOnCalibration'])
        self.assertEqual(threshold, 1.01)

    def test_invalid_inputs_cannot_silently_bypass_deferral(self):
        p = np.array([[.01, .98, .01]])
        with self.assertRaises(ValueError):
            acceptance_mask(p, [observation(phone_interaction='maybe')])
        with self.assertRaises(ValueError):
            acceptance_mask(p*2, [observation()])
        for bad in ([1], [True, False], [[True]]):
            with self.assertRaises(ValueError):
                predictions(p, .5, bad)


if __name__ == '__main__':
    unittest.main()
