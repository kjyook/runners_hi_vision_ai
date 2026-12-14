"""Boundary tests for independent known/unknown and study-score correction."""
import unittest

import numpy as np

from calibration import apply_factorized, binary_temperature, fit_component, fit_factorized
from train import choose_threshold, predictions


class CalibrationTests(unittest.TestCase):
    def test_identity_roundtrip_including_all_unknown(self):
        p = np.array([[.1, .7, .2], [0., 0., 1.], [1., 0., 0.]])
        c = {"known": {"temperature": 1.}, "studyGivenKnown": {"temperature": 1.}}
        np.testing.assert_allclose(apply_factorized(p, c), p, atol=1e-15)

    def test_float32_softmax_rounding_is_not_an_invalid_probability(self):
        p = np.array([[.25, .75000006, 0.]], dtype=np.float32)
        c = fit_factorized(p, [1], ["g"])
        r = apply_factorized(p, c)
        self.assertTrue(np.isfinite(r).all())
        self.assertTrue((r >= 0).all())
        np.testing.assert_allclose(r.sum(1), [1.])

    def test_unknown_gate_correction_cannot_change_conditional_study_score(self):
        p = np.array([[.2, .6, .2], [.1, .1, .8]])
        c = {"known": {"temperature": 3.}, "studyGivenKnown": {"temperature": 1.}}
        r = apply_factorized(p, c)
        np.testing.assert_allclose(r[:, 1]/r[:, :2].sum(1), [.75, .5])
        self.assertFalse(np.allclose(r[:, 2], p[:, 2]))

    def test_study_correction_preserves_unknown_mass(self):
        p = np.array([[.2, .6, .2], [.1, .1, .8]])
        c = {"known": {"temperature": 1.}, "studyGivenKnown": {"temperature": .5}}
        np.testing.assert_allclose(apply_factorized(p, c)[:, 2], p[:, 2])

    def test_sparse_binary_class_or_groups_keep_identity(self):
        p = np.array([.2]*20+[.8]*20)
        y = np.array([0]*20+[1]*20)
        self.assertEqual(fit_component(p, y, ["one"]*40)["reason"], "insufficient_calibration_support")
        result = fit_component(p[:21], y[:21], [str(i%4) for i in range(21)])
        self.assertEqual(result["temperature"], 1.)

    def test_group_held_out_correction_improves_underconfident_fixture(self):
        y = np.tile([0, 1], 24)
        p = np.where(y == 1, .6, .4)
        groups = np.repeat(["a", "b", "c", "d"], 12)
        result = fit_component(p, y, groups)
        self.assertLess(result["temperature"], 1.)
        self.assertLess(result["oofBrier"], result["rawBrier"])
        for fold in result["folds"]:
            self.assertNotIn(fold["heldGroup"], fold["fitGroups"])

    def test_unknown_labels_never_become_negative_study_labels(self):
        p = np.tile([.1, .2, .7], (12, 1))
        result = fit_factorized(p, [2]*12, [str(i%4) for i in range(12)])
        self.assertEqual(result["studyGivenKnown"]["fitRows"], 0)
        self.assertEqual(result["studyGivenKnown"]["temperature"], 1.)

    def test_zero_known_mass_is_excluded_from_conditional_fit(self):
        result = fit_factorized([[0., 0., 1.]], [1], ["g"])
        self.assertEqual(result["studyGivenKnown"]["fitRows"], 0)
        self.assertEqual(result["undefinedConditionalRows"], 1)

    def test_invalid_inputs_rejected(self):
        with self.assertRaises(ValueError):
            binary_temperature([float("nan")], 1.)
        with self.assertRaises(ValueError):
            binary_temperature([.5], 0.)
        with self.assertRaises(ValueError):
            fit_factorized([[.2, .2, .2]], [1], ["a"])

    def test_impossible_gate_abstains_even_for_probability_one(self):
        p = np.array([[0., 1., 0.], [0., 1., 0.]])
        t, result = choose_threshold(p, np.array([1, 2]))
        self.assertFalse(result["targetFeasibleOnCalibration"])
        self.assertTrue((predictions(p, t) == 2).all())

    def test_gate_can_separate_high_confidence_float32_samples(self):
        p = np.array([[0., .9999, .0001], [0., .9995, .0005]], dtype=np.float32)
        t, result = choose_threshold(p, np.array([1, 2]))
        self.assertTrue(result["targetFeasibleOnCalibration"])
        self.assertGreater(t, .99)
        np.testing.assert_array_equal(predictions(p, t), [1, 2])


if __name__ == "__main__":
    unittest.main()
