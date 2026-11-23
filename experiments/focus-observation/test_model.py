"""Contract tests for isolation, unknown labels, and grouped development fitting."""
import copy
from contextlib import redirect_stderr
import io
import json
from pathlib import Path
import tempfile
import unittest

import numpy as np
import torch

from features import collect_samples, parity_indices, sha, verify_unchanged
from train import (CLASSES, Head, build_parser, fit_head, group_folds, load_data, metrics,
                   save_model, select_development_variant, training_class_weights, validate_partitions)


def selection_fixture(coverage=1., nll=.2):
    """Synthetic metric fixture, independent of any photographed student."""
    truth = np.repeat(np.arange(3), 60)
    probs = np.full((180, 3), .01)
    probs[np.arange(180), truth] = .98
    rejected_per_known_class = round(60*(1-coverage))
    for target in (0, 1):
        for index in range(target*60, target*60+rejected_per_known_class):
            probs[index] = [.0001, .0001, .9901]
            probs[index, target] = .0098
    m = metrics(probs, truth, .5)
    return {"calibrationMode": "factorized", "selectionNll": nll,
            "splitMetrics": {"model-selection": {"raw": copy.deepcopy(m), "calibrated": m}}}


class ModelContractTests(unittest.TestCase):
    def test_class_weighting_cli_default_and_explicit_none(self):
        parser = build_parser()
        required = ["--labels", "reviewed.json", "--out", "run"]
        self.assertEqual(parser.parse_args(required).class_weighting, "balanced")
        self.assertEqual(parser.parse_args(required+["--class-weighting", "none"]).class_weighting, "none")
        with redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            parser.parse_args(required+["--class-weighting", "invented"])

    def test_class_weighting_uses_training_counts_or_none(self):
        labels = torch.tensor([0, 1, 1, 2, 2])
        self.assertTrue(torch.allclose(training_class_weights(labels), torch.tensor([5/3, 5/6, 5/6])))
        self.assertIsNone(training_class_weights(labels, "none"))
        with self.assertRaisesRegex(ValueError, "Unsupported class weighting"):
            training_class_weights(labels, "invented")
        with self.assertRaisesRegex(ValueError, "requires observed"):
            training_class_weights(torch.tensor([0, 1]), "none")

    def test_weighting_provenance_is_retained_in_history_and_checkpoint(self):
        x = torch.tensor([[0., 0.], [1., 1.], [2., 2.]])
        y = torch.tensor([0, 1, 2])
        for mode in ("balanced", "none"):
            # Epoch zero verifies configuration/serialization without a weight update.
            head, info = fit_head(x, y, x, y, 0, 0, 7, class_weighting=mode)
            self.assertEqual(info["classWeighting"], mode)
            self.assertEqual(info["trainingClassCounts"], [1, 1, 1])
            self.assertEqual(info["classWeights"], [1., 1., 1.] if mode == "balanced" else None)
            info["seed"] = 7
            with tempfile.TemporaryDirectory() as folder:
                path = Path(folder)/"candidate.pt"
                save_model(path, head, info, [{"sampleId": "fixture"}])
                saved = torch.load(path, map_location="cpu", weights_only=True)
                self.assertEqual(saved["classWeighting"], mode)
                self.assertEqual(saved["classWeights"], info["classWeights"])

    def test_selector_rejects_low_nll_ineligible_and_prefers_coverage(self):
        variants = {"low-loss": selection_fixture(.7, .01),
                    "higher-coverage": selection_fixture(1., .3),
                    "lower-coverage": selection_fixture(.9, .1)}
        selected = select_development_variant(variants, {"low-loss": .01, "higher-coverage": .3, "lower-coverage": .1})
        self.assertEqual(selected["selectedVariant"], "higher-coverage")
        self.assertEqual(selected["bestDiagnosticVariant"], "low-loss")
        low = selected["selectionAssessment"]["candidates"]["low-loss"]
        self.assertIn("knownCoverage", low["failedCriteria"])
        self.assertEqual(low["checks"]["knownCoverage"]["denominator"], 120)

    def test_selector_breaks_eligible_coverage_tie_by_selected_calibration_nll(self):
        variants = {"a": selection_fixture(1., .2), "b": selection_fixture(1., .1)}
        selected = select_development_variant(variants, {"a": .05, "b": .4})
        self.assertEqual(selected["selectedVariant"], "b")
        self.assertEqual(selected["bestDiagnosticVariant"], "a")

    def test_selector_preserves_diagnostic_when_brier_regresses(self):
        variant = selection_fixture()
        variant["splitMetrics"]["model-selection"]["calibrated"]["knownBinaryBrier"] += 1e-5
        selected = select_development_variant({"b": variant}, {"b": .01})
        self.assertIsNone(selected["selectedVariant"])
        self.assertEqual(selected["bestDiagnosticVariant"], "b")
        assessment = selected["selectionAssessment"]["candidates"]["b"]
        self.assertEqual(assessment["failedCriteria"], ["knownBrierNonRegression"])

    def test_perfect_known_accuracy_cannot_hide_unknown_false_positives(self):
        truth = np.repeat(np.arange(3), 60)
        probs = np.full((180, 3), .01)
        probs[np.arange(180), truth] = .98
        probs[120:124] = [.01, .98, .01]
        m = metrics(probs, truth, .5)
        self.assertEqual(m["selectiveAccuracy"], 1.)
        variant = {"calibrationMode": "identity", "selectionNll": .1,
                   "splitMetrics": {"model-selection": {"raw": m, "calibrated": m}}}
        selected = select_development_variant({"b": variant}, {"b": .1})
        self.assertIsNone(selected["selectedVariant"])
        failed = selected["selectionAssessment"]["candidates"]["b"]["failedCriteria"]
        self.assertIn("positivePrecision", failed)
        self.assertIn("unknownRecall", failed)

    def test_selector_does_not_invent_scores_for_empty_or_undefined_populations(self):
        m = metrics(np.array([[0., 0., 1.]]), [1], .5)
        variant = {"calibrationMode": "identity", "selectionNll": .1,
                   "splitMetrics": {"model-selection": {"raw": m, "calibrated": m}}}
        selected = select_development_variant({"b": variant}, {"b": .1})
        self.assertIsNone(selected["selectedVariant"])
        assessment = selected["selectionAssessment"]["candidates"]["b"]
        self.assertIsNone(assessment["checks"]["knownSelectiveAccuracy"]["value"])
        self.assertEqual(assessment["sampleCounts"]["knownBinaryUndefinedRows"], 1)
        self.assertIn("knownBrierNonRegression", assessment["failedCriteria"])
        self.assertFalse(assessment["sampleSizeSufficientForFinalAssessment"])
        json.dumps(selected, allow_nan=False)

    def test_unknown_is_not_negative_or_accepted_focus(self):
        p = np.array([[.02, .01, .97], [.03, .95, .02], [.95, .02, .03]])
        result = metrics(p, [2, 1, 0], .5)
        self.assertEqual(result["known"], 2)
        self.assertEqual(result["selectedKnown"], 2)
        self.assertEqual(result["unknownRecall"], 1.)
        self.assertEqual(result["positivePrecision"], 1.)

    def test_confident_positive_on_unknown_counts_as_wrong(self):
        p = np.array([[.01, .98, .01], [.01, .98, .01]])
        result = metrics(p, [2, 1], .5)
        self.assertEqual(result["positivePrecision"], .5)
        self.assertEqual(result["unknownRecall"], 0.)

    def test_no_accepted_samples_has_no_perfect_accuracy(self):
        result = metrics(np.array([[.1, .1, .8]]), [1], .9)
        self.assertIsNone(result["selectiveAccuracy"])
        self.assertIsNone(result["positivePrecision"])
        self.assertEqual(result["coverageOnKnown"], 0.)

    def test_zero_known_mass_is_not_a_negative_study_probability(self):
        result = metrics(np.array([[0., 0., 1.], [.1, .9, 0.]]), [1, 1], .5)
        self.assertEqual(result["knownBinaryRows"], 1)
        self.assertEqual(result["knownBinaryUndefinedRows"], 1)
        self.assertAlmostEqual(result["knownBinaryBrier"], .01)

    def test_training_normalization_has_no_validation_input(self):
        head = Head(2)
        x = torch.tensor([[1., 3.], [3., 5.]])
        head.normalize_from(x)
        before = head.mean.clone()
        head(torch.tensor([[1000., -500.]]))
        self.assertTrue(torch.equal(before, head.mean))
        self.assertTrue(torch.equal(before, torch.tensor([2., 4.])))

    def test_split_rejects_component_and_board_leakage(self):
        rows = [{"componentId": "a", "split": "train", "boardSha256": "board"},
                {"componentId": "b", "split": "model-selection", "boardSha256": "board"},
                {"componentId": "c", "split": "calibration"}]
        with self.assertRaisesRegex(ValueError, "lineage leakage"):
            validate_partitions(rows)
        rows[1]["boardSha256"] = "other"
        rows[1]["componentId"] = "a"
        with self.assertRaisesRegex(ValueError, "component leakage"):
            validate_partitions(rows)

    def test_oof_never_splits_group(self):
        rows = [{"componentId": f"g{i//2}"} for i in range(12)]
        folds = group_folds(rows, list(range(12)), 3)
        self.assertEqual(sorted(i for fold in folds for i in fold), list(range(12)))
        seen = {}
        for fold, indices in enumerate(folds):
            for i in indices:
                group = rows[i]["componentId"]
                self.assertEqual(seen.setdefault(group, fold), fold)

    def test_parity_sampling_covers_scenarios(self):
        rows = [{"sampleId": f"s{i}", "scenario": f"c{i%5}"} for i in range(60)]
        chosen = parity_indices(rows, 48)
        self.assertEqual(len(chosen), 48)
        self.assertEqual({rows[i]["scenario"] for i in chosen}, {f"c{i}" for i in range(5)})

    def test_changed_frozen_dependency_is_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            p = Path(folder)/"old-model"
            p.write_bytes(b"original")
            snapshot = {str(p): sha(p)}
            p.write_bytes(b"changed")
            with self.assertRaisesRegex(RuntimeError, "Frozen dependency changed"):
                verify_unchanged(snapshot)

    def test_unreviewed_label_and_modified_cache_are_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            np.save(root/"features.npy", np.zeros((3, 2), dtype=np.float32))
            np.save(root/"a-logits.npy", np.zeros((3, 68), dtype=np.float32))
            rows = [{"sampleId": f"s{i}", "sha256": f"sha{i}", "index": i,
                     "componentId": f"c{i}", "split": split} for i, split in enumerate(("train", "model-selection", "calibration"))]
            (root/"index.json").write_text(json.dumps({"rows": rows, "featureDimension": 2,
                                                    "featuresSha256": sha(root/"features.npy"),
                                                    "aLogitsSha256": sha(root/"a-logits.npy")}))
            (root/"inventory.json").write_text(json.dumps({"samples": rows}))
            labels = [{"sampleId": f"s{i}", "study_visual_support": label, "reason": "fixture only"} for i, label in enumerate(CLASSES)]
            labels[0]["study_visual_support"] = None
            (root/"labels.json").write_text(json.dumps({"samples": labels}))
            with self.assertRaisesRegex(ValueError, "reviewed label"):
                load_data(root/"labels.json", root/"inventory.json", root)
            np.save(root/"features.npy", np.ones((3, 2), dtype=np.float32))
            with self.assertRaisesRegex(ValueError, "checksum mismatch"):
                load_data(root/"labels.json", root/"inventory.json", root)


if __name__ == "__main__":
    unittest.main()
