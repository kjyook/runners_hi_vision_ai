import unittest

import numpy as np

from auxiliary import FIELDS, choose_values, constrain_visibility, field_metrics, fit_gate, label_vectors, mirrored_value


class AuxiliaryTests(unittest.TestCase):
    def test_missing_annotations_are_excluded_not_unknown(self):
        labels = label_vectors([{"sampleId": "a", "review": {}},
                                {"sampleId": "b", "review": {"gaze": "unknown"}}])
        np.testing.assert_array_equal(labels["gaze"], [-1, 5])
        np.testing.assert_array_equal(labels["head.yaw"], [-1, -1])

    def test_occluded_eye_cannot_supply_a_known_gaze_training_label(self):
        with self.assertRaisesRegex(ValueError, "visible eyes"):
            label_vectors([{"sampleId": "bad", "review": {"visibility": {"eyes": "occluded"}, "gaze": "down"}}])

    def test_visibility_constraints_do_not_copy_head_into_gaze(self):
        values = {f: np.array(["unknown"]*3) for f in FIELDS}
        values.update({"visibility.face": np.array(["visible", "visible", "out_of_frame"]),
                       "visibility.eyes": np.array(["occluded", "visible", "visible"]),
                       "visibility.book": np.array(["visible", "out_of_frame", "unknown"]),
                       "head.yaw": np.array(["left", "right", "left"]),
                       "head.pitch": np.array(["down", "level", "up"]),
                       "gaze": np.array(["down", "left", "up"])})
        result = constrain_visibility(values)
        np.testing.assert_array_equal(result["gaze"], ["unknown", "left", "unknown"])
        np.testing.assert_array_equal(result["head.yaw"], ["left", "right", "unknown"])
        # A missing book does not rewrite the visible head/eye direction.
        self.assertEqual(result["head.pitch"][1], "level")
        self.assertEqual(values["gaze"][0], "down")

    def test_missing_truth_has_no_accuracy_credit(self):
        m = field_metrics([-1, 0, 3], [0, 0, 0], FIELDS["head.yaw"])
        self.assertEqual(m["n"], 2)
        self.assertEqual(m["returnedAccuracy"], .5)
        self.assertEqual(m["unknownRecall"], 0.)

    def test_head_policy_may_retain_observable_orientation_with_face_occlusion_but_never_fill_gaze(self):
        values = {f: np.array(["unknown"]*3) for f in FIELDS}
        values.update({"visibility.face": np.array(["occluded", "out_of_frame", "unknown"]),
                       "visibility.eyes": np.array(["occluded", "visible", "unknown"]),
                       "head.pitch": np.array(["down", "down", "down"]),
                       "gaze": np.array(["down", "front", "up"])})
        default = constrain_visibility(values)
        compared = constrain_visibility(values, "face-in-frame")
        self.assertEqual(default["head.pitch"][0], "unknown")
        np.testing.assert_array_equal(compared["head.pitch"], ["down", "unknown", "unknown"])
        np.testing.assert_array_equal(compared["gaze"], ["unknown"]*3)
        self.assertEqual(compared["head.yaw"][0], "unknown")

    def test_unseen_training_class_cannot_be_returned(self):
        p = np.array([[.01, .01, .97, .01]])
        np.testing.assert_array_equal(choose_values(p, .5, [0, 1]), [3])

    def test_sparse_direction_calibration_abstains(self):
        p = np.tile([.8, .05, .05, .1], (30, 1))
        gate = fit_gate(p, np.zeros(30, dtype=int), [str(i%3) for i in range(30)], FIELDS["head.yaw"], [0])
        self.assertEqual(gate["reason"], "insufficient_calibration_support")

    def test_visibility_without_unknown_truth_has_no_unknown_recall_claim(self):
        p = np.tile([.8, .05, .05, .1], (30, 1))
        gate = fit_gate(p, np.zeros(30, dtype=int), [str(i%3) for i in range(30)],
                        FIELDS["visibility.eyes"], [0], require_unknown_support=False)
        self.assertEqual(gate["reason"], "calibration_gate_selected")
        self.assertFalse(gate["support"]["unknownRecallValidated"])
        self.assertIsNone(gate["fitMetrics"]["unknownRecall"])

    def test_mirror_mapping_is_involutive_and_keeps_unknown(self):
        for field, classes in FIELDS.items():
            for value in classes:
                self.assertEqual(mirrored_value(field, mirrored_value(field, value)), value)
        self.assertEqual(mirrored_value("head.yaw", "left"), "right")
        self.assertEqual(mirrored_value("head.pitch", "down"), "down")


if __name__ == "__main__":
    unittest.main()
