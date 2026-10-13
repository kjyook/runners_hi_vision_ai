"""Pure contract tests; no model inference or actual test pixels are opened."""

import copy
import unittest

from contract import AXES
from evaluate import paired_changes, validate_evaluation


def sample(name, role):
    return {"sampleId": name, "sha256": name + "-pixel", "groupId": name + "-family", "sourceBoardSha256": name + "-board",
            "evaluationRole": role, "split": "evaluation" if role == "test" else "external-synthetic", "viewCategory": "front"}


def prediction(name, model, truth="yes", decision="yes"):
    return {"sampleId": name, "modelId": model, "inputSha256": name + "-input", "groupId": name + "-family",
            "groundTruth": dict.fromkeys(AXES, truth), "predictions": dict.fromkeys(AXES, decision), "evaluationRole": "test"}


class EvaluationTests(unittest.TestCase):
    def test_fit_id_pixel_family_and_board_overlap_are_rejected(self):
        fit = sample("fit", "test")
        for key in ["sampleId", "sha256", "groupId", "sourceBoardSha256"]:
            test = sample("new", "test")
            test[key] = fit[key]
            with self.assertRaisesRegex(ValueError, key):
                validate_evaluation([test], [fit], False)

    def test_diagnostic_pixels_cannot_be_presented_as_new_test(self):
        old, new = sample("old", "diagnostic"), sample("new", "test")
        new["sha256"] = old["sha256"]
        with self.assertRaisesRegex(ValueError, "overlaps old diagnostic"):
            validate_evaluation([old, new], [], False)

    def test_fitting_split_and_missing_role_are_rejected(self):
        item = sample("new", "test")
        item["split"] = "train"
        with self.assertRaises(ValueError):
            validate_evaluation([item], [], False)
        item = sample("new", "test")
        del item["evaluationRole"]
        with self.assertRaisesRegex(ValueError, "Explicit evaluation role"):
            validate_evaluation([item], [], False)

    def test_paired_errors_and_unknown_denominators(self):
        left = [prediction("a", "D", decision="no"), prediction("b", "D", truth="unknown", decision="yes")]
        right = [prediction("a", "A"), prediction("b", "A", truth="unknown", decision="no")]
        result = paired_changes(left, right)
        for axis in AXES:
            self.assertEqual(result["counts"][axis]["wrong_to_correct"], 1)
            self.assertEqual(result["counts"][axis]["unknown"], 1)
            self.assertEqual(result["counts"][axis]["correct_to_wrong"], 0)

    def test_pairing_refuses_changed_tensor_truth_or_ids(self):
        first = prediction("a", "D")
        for field in ["inputSha256", "groundTruth", "sampleId"]:
            second = copy.deepcopy(first)
            second[field] = "bad" if field != "groundTruth" else dict.fromkeys(AXES, "no")
            with self.assertRaises(ValueError):
                paired_changes([first], [second])


if __name__ == "__main__":
    unittest.main(verbosity=2)
