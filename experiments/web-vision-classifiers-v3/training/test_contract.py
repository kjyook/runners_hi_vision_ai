"""Fast stdlib tests; deliberately do not import NumPy, Torch or ONNX Runtime."""

import copy
import math
import sys
import unittest

sys.dont_write_bytecode = True
from contract import AXES, assert_eval_disjoint, select_primary, validate_arm_image_evidence, validate_arm_manifests, validate_evaluation_roles


def sample(name, split, group=None):
    return {"sampleId": name, "split": split, "groupId": group or name, "sha256": "hash-" + name,
            "path": "/unit-fixture/" + name + ".png", "labels": dict.fromkeys(AXES, "yes")}


def data():
    base = [sample(f"base-{i}", "train", f"base-family-{i // 16}") for i in range(112)]
    prior = [sample(f"prior-val-{i}", "validation", f"prior-family-{i // 16}") for i in range(48)]
    validation = [sample(f"new-val-{i}", "validation", f"new-val-family-{i // 8}") for i in range(24)]
    manifests = {arm: {"schemaVersion": 1, "samples": copy.deepcopy(base) + [sample(f"{arm}-{i}", "train", f"{arm}-family-{i // 8}") for i in range(24)] + copy.deepcopy(validation)} for arm in ["control", "diverse"]}
    return manifests, {"schemaVersion": 1, "samples": base + prior}


def candidate(arm, mean_ba=0.9, loss=0.1, passed=True):
    return {"arm": arm, "modelId": f"v3-{arm}-eff1", "validationGate": {"passed": passed, "threeBehaviorMeanBalancedAccuracy": mean_ba}, "training": {"bestValidationLoss": loss}}


class ContractTests(unittest.TestCase):
    def test_equal_size_arms_and_shared_validation(self):
        manifests, v2 = data()
        result = validate_arm_manifests(manifests, v2)
        self.assertEqual(result["trainPerArm"], 136)
        self.assertEqual(result["sharedValidationCount"], 24)
        self.assertEqual(len(result["additionalTrainIds"]["control"]), 24)

    def test_prior_validation_is_rejected(self):
        manifests, v2 = data()
        manifests["control"]["samples"][112] = {**v2["samples"][112], "split": "train"}
        with self.assertRaisesRegex(ValueError, "Prior validation"):
            validate_arm_manifests(manifests, v2)

    def test_changed_base_labels_are_rejected(self):
        manifests, v2 = data()
        manifests["diverse"]["samples"][0]["labels"]["reading_or_writing"] = "no"
        with self.assertRaisesRegex(ValueError, "base training labels"):
            validate_arm_manifests(manifests, v2)

    def test_common_validation_labels_must_match(self):
        manifests, v2 = data()
        manifests["diverse"]["samples"][-1]["labels"]["head_down"] = "unknown"
        with self.assertRaisesRegex(ValueError, "Common validation"):
            validate_arm_manifests(manifests, v2)

    def test_test_split_is_not_a_training_input(self):
        manifests, v2 = data()
        manifests["diverse"]["samples"][-1]["split"] = "evaluation"
        with self.assertRaisesRegex(ValueError, "train/validation only"):
            validate_arm_manifests(manifests, v2)

    def test_additional_arm_ids_must_be_disjoint(self):
        manifests, v2 = data()
        manifests["diverse"]["samples"][112] = copy.deepcopy(manifests["control"]["samples"][112])
        with self.assertRaisesRegex(ValueError, "disjoint24"):
            validate_arm_manifests(manifests, v2)

    def test_pixel_alias_cannot_bypass_arm_separation(self):
        manifests, v2 = data()
        evidence = {arm: {"imageRecords": copy.deepcopy(value["samples"])} for arm, value in manifests.items()}
        evidence["diverse"]["imageRecords"][112]["sha256"] = evidence["control"]["imageRecords"][112]["sha256"]
        with self.assertRaisesRegex(ValueError, "images/families overlap"):
            validate_arm_image_evidence(evidence, {"imageRecords": v2["samples"]})

    def test_prior_validation_pixel_alias_is_rejected(self):
        manifests, v2 = data()
        evidence = {arm: {"imageRecords": copy.deepcopy(value["samples"])} for arm, value in manifests.items()}
        evidence["control"]["imageRecords"][112]["sha256"] = v2["samples"][112]["sha256"]
        with self.assertRaisesRegex(ValueError, "Prior validation pixels"):
            validate_arm_image_evidence(evidence, {"imageRecords": v2["samples"]})

    def test_new_arm_image_cannot_duplicate_base_training_image(self):
        manifests, v2 = data()
        evidence = {arm: {"imageRecords": copy.deepcopy(value["samples"])} for arm, value in manifests.items()}
        evidence["control"]["imageRecords"][112]["sha256"] = v2["samples"][0]["sha256"]
        with self.assertRaisesRegex(ValueError, "new unique images"):
            validate_arm_image_evidence(evidence, {"imageRecords": v2["samples"]})

    def test_higher_behavior_ba_precedes_lower_bce(self):
        result = select_primary([candidate("control", .85, .01), candidate("diverse", .90, .50)])
        self.assertEqual(result["selectedArm"], "diverse")

    def test_equal_ba_prefers_lower_validation_bce(self):
        result = select_primary([candidate("control", .90, .10), candidate("diverse", .90, .05)])
        self.assertEqual(result["selectedArm"], "diverse")

    def test_exact_tie_prefers_control(self):
        self.assertEqual(select_primary([candidate("diverse"), candidate("control")])["selectedArm"], "control")

    def test_failed_gate_cannot_win(self):
        result = select_primary([candidate("control", .99, .01, False), candidate("diverse", .85, .40, True)])
        self.assertEqual(result["selectedArm"], "diverse")
        none = select_primary([candidate("control", passed=False), candidate("diverse", passed=False)])
        self.assertIsNone(none["selectedModelId"])
        self.assertFalse(none["selectionAvailable"])

    def test_nonfinite_selection_metric_rejected(self):
        with self.assertRaisesRegex(ValueError, "finite"):
            select_primary([candidate("control", loss=math.nan), candidate("diverse")])

    def test_holdout_cannot_overlap_either_arm(self):
        manifests, _ = data()
        selection = {"datasets": {arm: {"imageRecords": value["samples"]} for arm, value in manifests.items()}}
        overlap = {**manifests["diverse"]["samples"][112], "split": "evaluation"}
        with self.assertRaisesRegex(ValueError, "overlaps"):
            assert_eval_disjoint([overlap], [overlap], selection)

    def test_prior_validation_is_allowed_only_as_diagnostic(self):
        manifests, v2 = data()
        selection = {"datasets": {arm: {"imageRecords": value["samples"]} for arm, value in manifests.items()}}
        prior = {**v2["samples"][112], "split": "external-synthetic", "evaluationRole": "diagnostic", "diagnosticKind": "prior-validation"}
        assert_eval_disjoint([prior], [prior], selection)

    def test_evaluation_roles_and_view_counts_are_explicit(self):
        samples = [{**sample(f"test-{i}", "evaluation"), "evaluationRole": "test", "viewCategory": ["front", "offset", "scale"][i // 16]} for i in range(48)]
        samples += [{**sample(f"diagnostic-{i}", "external-synthetic"), "evaluationRole": "diagnostic", "diagnosticKind": "prior-validation" if i < 48 else "v2-test"} for i in range(108)]
        self.assertEqual(validate_evaluation_roles(samples)["priorValidation"], 48)
        samples[0]["viewCategory"] = "offset"
        with self.assertRaisesRegex(ValueError, "front16/offset16/scale16"):
            validate_evaluation_roles(samples)

    def test_no_heavy_library_imported(self):
        self.assertNotIn("torch", sys.modules)
        self.assertNotIn("numpy", sys.modules)
        self.assertNotIn("onnxruntime", sys.modules)


if __name__ == "__main__":
    unittest.main(verbosity=2)
