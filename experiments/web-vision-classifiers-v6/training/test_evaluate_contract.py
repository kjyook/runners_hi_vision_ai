"""Evaluation-boundary tests using synthetic metadata/logits only, no heldout data."""

import copy
import hashlib
import json
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import evaluate as ev
import numpy as np
from shared import core


def manifest_fixture():
    samples, sources = [], []
    for cohort, spec in ev.COHORTS.items():
        role = "test" if cohort == "newTest" else "diagnostic"
        kind = {"exposedV5Test72": "prior-v5-test", "exposedV4Test48": "prior-v4-test"}.get(cohort)
        index = 0
        for view in ev.VIEWS:
            for family in range(spec["views"][view] // spec["cells"]):
                group = f"{cohort}-family-{index}"
                index += 1
                source = {"groupId": group, "sha256": group + "-board", "path": "/fixture/" + group + ".png",
                          "split": "test" if role == "test" else "evaluation", "viewCategory": view}
                sources.append(source)
                for tile in range(spec["cells"]):
                    sid = group + f"-tile-{tile}"
                    row = {"sampleId": sid, "sha256": sid + "-image", "path": "/fixture/" + sid + ".png",
                           "groupId": group, "sourceBoardSha256": source["sha256"], "viewCategory": view,
                           "evaluationRole": role, "split": ev.ROLE_SPLITS[role], "scenario": "scene-" + str(tile),
                           "labels": dict.fromkeys(ev.AXES, "yes" if tile % 2 else "no")}
                    if kind:
                        row["diagnosticKind"] = kind
                    samples.append(row)
    return {"schemaVersion": 1, "axes": ev.AXES, "samples": samples, "groupSources": sources}


def metric(tp=4, tn=4, fp=1, fn=1):
    recall, specificity = tp / (tp + fn), tn / (tn + fp)
    return {"tp": tp, "tn": tn, "fp": fp, "fn": fn, "known": tp + tn + fp + fn,
            "correct": tp + tn, "groundTruthUnknown": 2, "recall": recall, "specificity": specificity,
            "balancedAccuracy": (recall + specificity) / 2}


class EvaluationBoundaryTests(unittest.TestCase):
    def test_exact_three_predeclared_cohorts_accepted(self):
        result = ev.validate_evaluation(manifest_fixture(), [])
        self.assertEqual(result["counts"], {"newTest": 96, "exposedV5Test72": 72, "exposedV4Test48": 48})
        self.assertEqual(result["families"], {"newTest": 8, "exposedV5Test72": 6, "exposedV4Test48": 6})

    def test_source_split_provenance_is_distinct_from_current_evaluation_role(self):
        fixture = manifest_fixture()
        for source in fixture["groupSources"]:
            source["split"] = "test" if source["groupId"].startswith("newTest-") else "evaluation"
        result = ev.validate_evaluation(fixture, [])
        self.assertEqual(result["counts"], {"newTest": 96, "exposedV5Test72": 72, "exposedV4Test48": 48})
        for split in ["train", "validation", "external-human"]:
            fixture["groupSources"][0]["split"] = split
            with self.subTest(split=split), self.assertRaisesRegex(ValueError, "groupSources"):
                ev.validate_evaluation(fixture, [])

    def test_no_go_rejects_before_any_file_is_opened(self):
        with patch.object(ev, "pinned", side_effect=AssertionError("must not read any artifact")):
            with self.assertRaisesRegex(ValueError, "GO"):
                ev.read_authorized_inputs(SimpleNamespace(evaluation_go=False))

    def test_every_fit_identity_overlap_rejected(self):
        for key in ev.IDENTITIES:
            with self.subTest(key=key):
                fixture = manifest_fixture()
                with self.assertRaisesRegex(ValueError, "fitting-overlap"):
                    ev.validate_evaluation(fixture, [{key: fixture["samples"][0][key]}])

    def test_real_old_validation_and_fit_roles_rejected(self):
        for split in ["train", "validation", "external-human", "diagnostic-validation"]:
            fixture = manifest_fixture()
            fixture["samples"][0]["split"] = split
            with self.subTest(split=split), self.assertRaisesRegex(ValueError, "roles"):
                ev.validate_evaluation(fixture, [])

    def test_within_role_duplicates_are_not_extra_photos(self):
        for key in ["sampleId", "path", "sha256"]:
            fixture = manifest_fixture()
            fixture["samples"][1][key] = fixture["samples"][0][key]
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, "Duplicate"):
                ev.validate_evaluation(fixture, [])

    def test_board_cannot_cross_test_and_diagnostic_or_families(self):
        for index in [12, 96, 168]:
            fixture = manifest_fixture()
            fixture["samples"][index]["sourceBoardSha256"] = fixture["samples"][0]["sourceBoardSha256"]
            with self.subTest(index=index), self.assertRaises(ValueError):
                ev.validate_evaluation(fixture, [])

    def test_family_counts_and_group_source_contract(self):
        fixture = manifest_fixture()
        fixture["samples"].pop()
        with self.assertRaisesRegex(ValueError, "new96"):
            ev.validate_evaluation(fixture, [])
        fixture = manifest_fixture()
        fixture["groupSources"][0]["sha256"] = "wrong-board"
        with self.assertRaisesRegex(ValueError, "groupSources"):
            ev.validate_evaluation(fixture, [])

    def test_unknown_allowed_but_invalid_label_rejected(self):
        fixture = manifest_fixture()
        fixture["samples"][0]["labels"][ev.AXES[1]] = "unknown"
        ev.validate_evaluation(fixture, [])
        fixture["samples"][0]["labels"][ev.AXES[1]] = "maybe"
        with self.assertRaisesRegex(ValueError, "labels"):
            ev.validate_evaluation(fixture, [])

    def test_decoded_duplicates_and_fit_overlap_use_actual_pixels(self):
        from PIL import Image
        with tempfile.TemporaryDirectory() as folder:
            paths = [Path(folder) / name for name in ["a.png", "b.png"]]
            for path in paths:
                Image.new("RGB", (7, 9), (90, 50, 30)).save(path)
            samples = [{"sampleId": str(i), "path": str(path), "sha256": ev.record(path)["sha256"]} for i, path in enumerate(paths)]
            with self.assertRaisesRegex(ValueError, "Decoded RGB duplicates"):
                ev.decoded_inputs(core, samples, [])
            digest = hashlib.sha256(b"RGB:7x9:" + np.asarray(Image.open(paths[0]).convert("RGB"), dtype=np.uint8).tobytes()).hexdigest()
            with self.assertRaisesRegex(ValueError, "Decoded RGB duplicates"):
                ev.decoded_inputs(core, samples[:1], [{"shape": [9, 7, 3], "decodedRgbSha256": digest}])

    def test_shared_inputs_have_exact_sha_and_expected_shape(self):
        from PIL import Image
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "input.png"
            Image.new("RGB", (17, 11), (90, 150, 30)).save(path)
            samples = [{"sampleId": "fixture", "path": str(path), "sha256": ev.record(path)["sha256"]}]
            values, evidence = ev.decoded_inputs(core, samples, [])
            self.assertEqual(values.shape, (1, 1, 3, 224, 224))
            self.assertEqual(evidence[0]["inputSha256"], hashlib.sha256(values[0].tobytes()).hexdigest())
            self.assertEqual(values.dtype, np.float32)


class MetricsAndReuseTests(unittest.TestCase):
    def test_checkpoint_torch_version_metadata_loads_with_scoped_safe_type(self):
        import torch
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "checkpoint.pt"
            torch.save({"state_dict": {"weight": torch.tensor([1., 2.])},
                        "environment": {"torch": torch.torch_version.TorchVersion(torch.__version__)}}, path)
            safe_before = list(torch.serialization.get_safe_globals())
            loaded = ev.load_checkpoint(ev.record(path))
            self.assertTrue(torch.equal(loaded["state_dict"]["weight"], torch.tensor([1., 2.])))
            self.assertEqual(loaded["environment"]["torch"], str(torch.__version__))
            self.assertEqual(torch.serialization.get_safe_globals(), safe_before)

    def test_changed_checkpoint_rejected_before_deserialization(self):
        import torch
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "checkpoint.pt"
            path.write_bytes(b"original")
            item = ev.record(path)
            path.write_bytes(b"changed")
            with patch.object(torch, "load", side_effect=AssertionError("must not deserialize")):
                with self.assertRaisesRegex(ValueError, "Artifact changed"):
                    ev.load_checkpoint(item)

    def test_unknown_and_all_no_denominators_and_cohorts_stay_separate(self):
        samples = manifest_fixture()["samples"]
        samples[0]["labels"][ev.AXES[1]] = "unknown"
        scores = np.full((216, 4), -2, dtype=np.float32)
        result = ev.summaries(core, scores, samples, dict.fromkeys(ev.AXES, .5))
        test, old = result["newTest"], result["exposedV4Test48"]
        self.assertEqual(test["sampleCount"], 96)
        self.assertEqual(result["exposedV5Test72"]["sampleCount"], 72)
        self.assertEqual(len(test["byScenario"]), 12)
        self.assertEqual(old["sampleCount"], 48)
        self.assertEqual(test["metrics"][ev.AXES[1]]["known"], 95)
        self.assertEqual(test["metrics"][ev.AXES[1]]["groundTruthUnknown"], 1)
        self.assertEqual(test["allNoBaseline"][ev.AXES[2]]["recall"], 0)
        self.assertEqual(test["allNoBaseline"][ev.AXES[2]]["specificity"], 1)
        self.assertEqual(test["allNoBaseline"][ev.AXES[2]]["balancedAccuracy"], .5)

    def test_phone_read_improvement_requires_each_axis_nonregression(self):
        baseline = {axis: metric() for axis in ev.AXES}
        improved = copy.deepcopy(baseline)
        improved[ev.AXES[3]] = metric(tp=5, fn=0)
        self.assertTrue(ev.balanced_comparison(improved, baseline)["balancedImprovement"])
        for axis in ev.AXES:
            changed = copy.deepcopy(improved)
            changed[axis] = metric(tp=3, fn=2)
            with self.subTest(axis=axis):
                self.assertFalse(ev.balanced_comparison(changed, baseline)["balancedImprovement"])

    def test_equal_ba_is_not_strict_improvement_and_tradeoff_reported(self):
        baseline = {axis: metric() for axis in ev.AXES}
        self.assertFalse(ev.balanced_comparison(baseline, baseline)["balancedImprovement"])
        candidate = copy.deepcopy(baseline)
        candidate[ev.AXES[1]] = metric(tp=5, fn=0, tn=3, fp=2)
        compared = ev.balanced_comparison(candidate, baseline)
        self.assertFalse(compared["balancedImprovement"])
        self.assertEqual(compared["recallSpecificityTradeoffAxes"], [ev.AXES[1]])

    def test_integer_confusion_tie_is_not_improvement_in_either_direction(self):
        baseline = {axis: metric() for axis in ev.AXES}
        candidate = copy.deepcopy(baseline)
        phone = ev.AXES[2]
        baseline[phone] = metric(tp=22, tn=72, fp=0, fn=2)
        candidate[phone] = metric(tp=23, tn=69, fp=3, fn=1)
        # Both exact BA values are 23/24, despite this positive floating difference.
        self.assertGreater(candidate[phone]["balancedAccuracy"] - baseline[phone]["balancedAccuracy"], 0)
        for current, reference in [(candidate, baseline), (baseline, candidate)]:
            with self.subTest(reversed=current is baseline):
                result = ev.balanced_comparison(current, reference)
                self.assertFalse(result["balancedImprovement"])
                self.assertFalse(result["checks"]["phoneReadingMeanBAStrictlyHigher"])
                self.assertEqual(result["phoneReadingMeanBADelta"], 0.)
                self.assertEqual(result["axes"][phone]["balancedAccuracyDelta"], 0.)
                self.assertTrue(all(result["checks"][axis + "BANondecreasing"] for axis in ev.AXES))
                self.assertEqual(result["balancedAccuracyRegressionAxes"], [])
                self.assertEqual(result["recallSpecificityTradeoffAxes"], [phone])
                json.dumps(result, allow_nan=False)  # Report contains ordinary numbers, not Fraction objects.

    def test_exact_positive_gain_and_reverse_regression_remain_distinct(self):
        baseline = {axis: metric() for axis in ev.AXES}
        candidate = copy.deepcopy(baseline)
        phone = ev.AXES[2]
        baseline[phone] = metric(tp=22, tn=72, fp=0, fn=2)
        candidate[phone] = metric(tp=23, tn=70, fp=2, fn=1)
        forward, reverse = ev.balanced_comparison(candidate, baseline), ev.balanced_comparison(baseline, candidate)
        self.assertTrue(forward["balancedImprovement"])
        self.assertFalse(reverse["balancedImprovement"])
        self.assertEqual(forward["phoneReadingMeanBADelta"], 1 / 288)
        self.assertEqual(reverse["phoneReadingMeanBADelta"], -1 / 288)
        self.assertTrue(forward["checks"][phone + "BANondecreasing"])
        self.assertFalse(reverse["checks"][phone + "BANondecreasing"])

    def test_missing_class_unassessable_and_different_support_rejected(self):
        baseline = {axis: metric() for axis in ev.AXES}
        candidate = copy.deepcopy(baseline)
        candidate[ev.AXES[1]]["balancedAccuracy"] = None
        self.assertIsNone(ev.balanced_comparison(candidate, baseline)["balancedImprovement"])
        candidate[ev.AXES[1]]["known"] += 1
        with self.assertRaisesRegex(ValueError, "support"):
            ev.balanced_comparison(candidate, baseline)

    def test_pairing_requires_same_photos_inputs_and_ground_truth(self):
        samples = manifest_fixture()["samples"][:2]
        left = core.prediction_rows(np.array([[-2]*4, [2]*4]), samples, "R0", dict.fromkeys(ev.AXES, .5))
        for row, sample in zip(left, samples):
            row.update({"inputSha256": sample["sampleId"], "evaluationRole": "test", "viewCategory": "front"})
        right = copy.deepcopy(left)
        right[0]["predictions"][ev.AXES[0]] = "yes"
        right[1]["predictions"][ev.AXES[1]] = "no"
        result = ev.paired_changes(left, right)
        self.assertEqual(result["countsByCohort"]["newTest"][ev.AXES[0]]["correct_to_wrong"], 1)
        self.assertEqual(len(result["changedKnownRows"]), 2)
        for key, value in [("inputSha256", "other"), ("groundTruth", dict.fromkeys(ev.AXES, "unknown"))]:
            changed = copy.deepcopy(right)
            changed[0][key] = value
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, "Paired input"):
                ev.paired_changes(left, changed)
        with self.assertRaisesRegex(ValueError, "duplicate"):
            ev.paired_changes(left + left[:1], right)

    def test_numerically_close_logits_with_different_decisions_fail(self):
        native = np.array([[-.00001]*4, [1]*4], dtype=np.float32)
        onnx = native.copy()
        onnx[0, 0] = .00001
        result = ev.native_onnx_parity(core, native, onnx, dict.fromkeys(ev.AXES, .5), {"atol": .001, "rtol": .001})
        self.assertFalse(result["parityPassed"])
        self.assertEqual(result["axisDecisionMismatches"], 1)

    def test_constant_or_nonfinite_outputs_fail(self):
        for values in [np.ones((2, 4)), np.array([[float("nan")]*4, [2]*4])]:
            result = ev.native_onnx_parity(core, values, values, dict.fromkeys(ev.AXES, .5), {"atol": .001, "rtol": .001})
            self.assertFalse(result["parityPassed"])

    def test_identical_weights_require_identical_onnx_for_shared_computation(self):
        saved = {"modelId": "R0", "native": np.array([[.4]*4, [.6]*4])}
        cache = {("state-A", "onnx-A"): saved}
        self.assertIs(ev.reused_computation(cache, "state-A", {"sha256": "onnx-A"}), saved)
        self.assertIsNone(ev.reused_computation(cache, "state-B", {"sha256": "onnx-A"}))
        self.assertIsNone(ev.reused_computation(cache, "state-A", {"sha256": "onnx-B"}))
        # Shared raw logits still yield separate decisions at already frozen thresholds.
        samples = manifest_fixture()["samples"][:2]
        a = core.prediction_rows(saved["native"], samples, "R0", dict.fromkeys(ev.AXES, .5))
        b = core.prediction_rows(saved["native"], samples, "R1", dict.fromkeys(ev.AXES, .9))
        self.assertNotEqual(a[0]["predictions"], b[0]["predictions"])

    def test_head_only_gain_does_not_satisfy_phone_read_improvement(self):
        baseline = {axis: metric() for axis in ev.AXES}
        changed = copy.deepcopy(baseline)
        changed[ev.AXES[1]] = metric(tp=5, fn=0)
        result = ev.balanced_comparison(changed, baseline)
        self.assertFalse(result["balancedImprovement"])
        self.assertEqual(result["phoneReadingMeanBADelta"], 0)

    def test_diagnostic_kind_missing_or_crossed_is_rejected(self):
        fixture = manifest_fixture()
        del fixture["samples"][96]["diagnosticKind"]
        with self.assertRaisesRegex(ValueError, "diagnosticKind"):
            ev.validate_evaluation(fixture, [])
        fixture = manifest_fixture()
        fixture["samples"][168]["sourceBoardSha256"] = fixture["samples"][96]["sourceBoardSha256"]
        with self.assertRaisesRegex(ValueError, "cohorts"):
            ev.validate_evaluation(fixture, [])

    def test_common_threshold_control_reuses_raw_without_mutating_it(self):
        samples = manifest_fixture()["samples"]
        native = np.linspace(-2, 2, len(samples) * 4).reshape(len(samples), 4).astype(np.float32)
        before = native.copy()
        thresholds = dict(zip(ev.AXES, [.5, .5, .775, .85]))
        with patch.object(core, "encoder", side_effect=AssertionError("no inference")), \
             patch.object(core, "session", side_effect=AssertionError("no inference")):
            control = ev.common_threshold_control(core, native, native.copy(), samples, thresholds, {"atol": .001, "rtol": .001})
        self.assertEqual(control["actualPytorchForwardCount"], 0)
        self.assertEqual(control["actualOnnxForwardCount"], 0)
        self.assertTrue(np.array_equal(native, before))
        self.assertTrue(control["parityPassed"])
        self.assertEqual(control["thresholds"], thresholds)
        self.assertEqual(set(control["metrics"]), set(ev.COHORTS))

    def test_parity_relative_error_uses_native_as_reference(self):
        native = np.array([[1.] * 4, [2.] * 4])
        other = native.copy()
        other[0, 0] = 1.0020015
        self.assertTrue(np.allclose(native, other, atol=.001, rtol=.001))
        self.assertFalse(ev.native_onnx_parity(core, native, other, dict.fromkeys(ev.AXES, .5),
                                             {"atol": .001, "rtol": .001})["parityPassed"])

    def test_raw_array_artifacts_cannot_overwrite_prior_evidence(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "reference.npz"
            first = ev.save_npz(path, logits=np.zeros((2, 4)))
            with self.assertRaises(FileExistsError):
                ev.save_npz(path, logits=np.ones((2, 4)))
            self.assertEqual(ev.record(path), first)


if __name__ == "__main__":
    unittest.main(verbosity=2)
