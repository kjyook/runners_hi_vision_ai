"""Tiny synthetic tensor/model boundary tests; no dataset images or pretrained model."""

import contextlib
import copy
import io
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import numpy as np
import torch
from torch import nn

from cache import verify_cache_arrays, verify_imported_input
from contract import AXES, HEAD_CONFIGS, ORDER, references_manifest, validate_trainval
from fit import make_parser
from model import assert_immutable, immutable_snapshot, state_fingerprint
from objectives import coefficients, loss
from selection import choose_thresholds, eligibility, measure, rank, select
from shared import core
import trainers


def sample(name, split, label="yes"):
    return {"sampleId": name, "split": split, "path": f"/fixture/{name}.png", "bytes": 1,
            "sha256": name + "-image", "groupId": name + "-group", "sourceBoardSha256": name + "-board",
            "labels": dict.fromkeys(AXES, label), "labelSource": "fixture", "viewCategory": "front"}


def fixture():
    original = {"samples": [sample("old-y", "train"), sample("old-n", "train", "no"), sample("old-val", "validation")]}
    manifest = {"schemaVersion": 1, "axes": AXES,
                "samples": copy.deepcopy(original["samples"][:2]) + [sample("new-y", "train"), sample("new-n", "train", "no"),
                         sample("val-y", "validation"), sample("val-n", "validation", "no")]}
    return manifest, original


def metrics(ba=0.9):
    return {axis: {"balancedAccuracy": ba, "recall": ba, "specificity": ba,
                   "tp": 4, "fn": 1, "tn": 4, "fp": 1} for axis in AXES}


def candidate(slot, head=0.9, phone=0.9, read=0.9, passed=True, bce=0.1, view=0.9):
    pooled = metrics()
    for axis, value in zip(AXES[1:], [head, phone, read]):
        pooled[axis]["balancedAccuracy"] = value
    return {"slot": slot, "modelId": slot, "eligibility": {"passed": passed},
            "metrics": {"pooled": pooled, "views": {"front": metrics(view)}}, "validationLoss": {"balancedBCE": bce}}


class DataBoundaryTests(unittest.TestCase):
    def test_union_and_new_validation_are_accepted(self):
        manifest, original = fixture()
        self.assertEqual(validate_trainval(manifest, original, [], set(), False)["originalTrainPreserved"], 2)

    def test_test_role_or_evaluation_role_is_rejected_before_pixels(self):
        for field in ["split", "evaluationRole"]:
            manifest, original = fixture()
            manifest["samples"][0][field] = "test"
            with self.assertRaisesRegex(ValueError, "Only train/validation"):
                validate_trainval(manifest, original, [], set(), False)

    def test_old_validation_and_diagnostic_identity_each_rejected(self):
        for key in ["sampleId", "sha256", "groupId", "sourceBoardSha256"]:
            manifest, original = fixture()
            denied = sample("deny", "test")
            manifest["samples"][-1][key] = denied[key]
            with self.assertRaisesRegex(ValueError, "Excluded diagnostic"):
                validate_trainval(manifest, original, [denied], set(), False)
        manifest, original = fixture()
        manifest["samples"][-1] = copy.deepcopy(original["samples"][-1])
        with self.assertRaisesRegex(ValueError, "Excluded diagnostic"):
            validate_trainval(manifest, original, [], set(), False)

    def test_original_labels_missing_rows_and_forbidden_family_fail(self):
        for mutation in ["label", "missing", "forbidden"]:
            manifest, original = fixture()
            if mutation == "label":
                manifest["samples"][0]["labels"][AXES[0]] = "no"
            elif mutation == "missing":
                manifest["samples"].pop(0)
            else:
                manifest["samples"][-1]["groupId"] = "withheld"
            with self.assertRaises(ValueError):
                validate_trainval(manifest, original, [], {"withheld"}, False)

    def test_pixel_board_and_family_split_crossing_are_rejected(self):
        for key in ["sha256", "groupId", "sourceBoardSha256"]:
            manifest, original = fixture()
            manifest["samples"][-1][key] = manifest["samples"][0][key]
            with self.assertRaisesRegex(ValueError, key):
                validate_trainval(manifest, original, [], set(), False)

    def test_new_view_and_two_class_support_are_required(self):
        manifest, original = fixture()
        del manifest["samples"][-1]["viewCategory"]
        with self.assertRaisesRegex(ValueError, "viewCategory"):
            validate_trainval(manifest, original, [], set(), False)
        manifest, original = fixture()
        manifest["samples"][-1]["labels"][AXES[1]] = "unknown"
        with self.assertRaisesRegex(ValueError, "Two known classes"):
            validate_trainval(manifest, original, [], set(), False)

    def test_fit_cli_has_no_test_manifest_option(self):
        parser = make_parser()
        arguments = []
        for action in parser._actions:
            if action.required:
                arguments.extend([action.option_strings[0], "fixture"])
        stderr = io.StringIO()
        with contextlib.redirect_stderr(stderr), self.assertRaises(SystemExit):
            parser.parse_args(arguments + ["--test-manifest", "not-opened.json"])
        self.assertIn("unrecognized arguments", stderr.getvalue())

    def test_preflight_must_reference_the_exact_manifest(self):
        expected = {"path": "/fixture/manifest.json", "sha256": "a" * 64}
        self.assertTrue(references_manifest({"dataset": {"manifest": expected}}, expected))
        self.assertTrue(references_manifest({"manifestSha256": expected["sha256"]}, expected))
        self.assertFalse(references_manifest({"manifest": {**expected, "sha256": "b" * 64}}, expected))
        self.assertFalse(references_manifest({"manifest": {**expected, "path": "/different.json"}}, expected))


class ObjectiveTests(unittest.TestCase):
    def setUp(self):
        self.targets = torch.tensor([[1., 1., 0., 0.], [0., 1., 1., 0.], [1., 0., 0., 1.], [1., 0., 0., 1.]])
        self.mask = torch.tensor([[1., 1., 1., 1.], [1., 1., 1., 1.], [1., 1., 1., 1.], [0., 1., 0., 1.]])
        self.logits = torch.linspace(-1, 1, 16).reshape(4, 4).requires_grad_()
        self.fixed = coefficients(self.targets, self.mask)

    def test_balanced_loss_equals_explicit_axis_class_means(self):
        values = nn.functional.binary_cross_entropy_with_logits(self.logits, self.targets, reduction="none")
        expected = []
        for axis in range(4):
            known = self.mask[:, axis].bool()
            truth = self.targets[:, axis].bool()
            expected.append(0.5 * values[known & truth, axis].mean() + 0.5 * values[known & ~truth, axis].mean())
        self.assertTrue(torch.allclose(loss(self.logits, self.targets, self.mask, "balanced", self.fixed), torch.stack(expected).mean()))

    def test_fixed_minibatch_coefficients_preserve_full_objective(self):
        whole = loss(self.logits, self.targets, self.mask, "balanced", self.fixed)
        first = loss(self.logits[:1], self.targets[:1], self.mask[:1], "balanced", self.fixed)
        rest = loss(self.logits[1:], self.targets[1:], self.mask[1:], "balanced", self.fixed)
        self.assertTrue(torch.allclose(whole, (first + 3 * rest) / 4))

    def test_unknown_values_have_zero_gradient_and_no_loss_effect(self):
        for kind in ["balanced", "legacy"]:
            logits = self.logits.detach().clone().requires_grad_()
            before = loss(logits, self.targets, self.mask, kind, self.fixed)
            altered = logits.detach().clone()
            altered[self.mask == 0] = 10000
            self.assertTrue(torch.equal(before, loss(altered, self.targets, self.mask, kind, self.fixed)))
            before.backward()
            self.assertTrue(torch.equal(logits.grad[self.mask == 0], torch.zeros_like(logits.grad[self.mask == 0])))

    def test_appended_all_unknown_rows_do_not_change_macro_loss(self):
        targets = torch.cat([self.targets, torch.zeros((2, 4))])
        mask = torch.cat([self.mask, torch.zeros((2, 4))])
        logits = torch.cat([self.logits, torch.ones((2, 4)) * 99])
        self.assertTrue(torch.allclose(loss(self.logits, self.targets, self.mask, "balanced", self.fixed),
                                      loss(logits, targets, mask, "balanced", coefficients(targets, mask))))

    def test_legacy_loss_and_missing_class_boundary(self):
        expected = (nn.functional.binary_cross_entropy_with_logits(self.logits, self.targets, reduction="none",
                    pos_weight=self.fixed["positiveWeights"]) * self.mask).sum() / self.mask.sum()
        self.assertTrue(torch.equal(expected, loss(self.logits, self.targets, self.mask, "legacy", self.fixed)))
        with self.assertRaisesRegex(ValueError, "Two known classes"):
            coefficients(torch.zeros((3, 4)), torch.ones((3, 4)))


class SelectionTests(unittest.TestCase):
    def test_behavior_threshold_constraint_precedes_higher_unconstrained_ba(self):
        rows = [sample(str(i), "validation", "yes" if i < 6 else "no") for i in range(18)]
        scores = np.array([0.9] * 4 + [0.35, 0.05] + [0.01] * 9 + [0.45] * 3)
        logits = np.repeat(np.log(scores / (1 - scores))[:, None], 4, axis=1)
        thresholds, details = choose_thresholds(logits, rows)
        self.assertEqual(thresholds[AXES[0]], 0.5)
        self.assertLessEqual(thresholds[AXES[1]], 0.35)
        values = measure(logits, rows, thresholds)["pooled"]
        self.assertGreaterEqual(values[AXES[1]]["recall"], 0.75)
        self.assertGreaterEqual(values[AXES[1]]["specificity"], 0.75)
        self.assertTrue(details[AXES[1]]["eligibleGridFound"])

    def test_threshold_tie_break_and_unavailable_grid(self):
        rows = [sample("yes", "validation"), sample("no", "validation", "no")]
        thresholds, _ = choose_thresholds(np.array([[4.] * 4, [-4.] * 4]), rows)
        self.assertTrue(all(value == 0.5 for value in thresholds.values()))
        _, details = choose_thresholds(np.zeros((2, 4)), rows)
        self.assertFalse(details[AXES[1]]["eligibleGridFound"])
        with self.assertRaisesRegex(ValueError, "new validation"):
            choose_thresholds(np.zeros((1, 4)), [sample("test", "test")])

    def test_person_read_regression_fails_but_view_is_not_hard_gate(self):
        calibration = {axis: {"twoClasses": True, "eligibleGridFound": True} for axis in AXES}
        values = {"pooled": metrics(0.9), "views": {"offset": metrics(0.1)}}
        self.assertTrue(eligibility(values, metrics(0.9), calibration)["passed"])
        values["pooled"][AXES[3]]["balancedAccuracy"] = 0.89
        self.assertFalse(eligibility(values, metrics(0.9), calibration)["passed"])

    def test_eligibility_then_head_phone_mean_and_minimum(self):
        self.assertEqual(select([candidate("R0"), candidate("R1", 1, 1, passed=False)])["selectedSlot"], "R0")
        self.assertEqual(select([candidate("R0", 0.9, 0.7, 1), candidate("R1", 0.8, 0.8, 0.8)])["selectedSlot"], "R1")
        self.assertEqual(select([candidate("R0", 0.9, 0.9, 1), candidate("R1", 0.91, 0.9, 0.8)])["selectedSlot"], "R1")

    def test_supported_view_then_pooled_bce_and_fixed_order(self):
        self.assertEqual(select([candidate("R0", view=0.7), candidate("R1", view=0.8)])["selectedSlot"], "R1")
        self.assertEqual(select([candidate("R0", read=0.8), candidate("R1", read=0.9)])["selectedSlot"], "R1")
        self.assertEqual(select([candidate("R0", bce=0.2), candidate("R1", bce=0.1)])["selectedSlot"], "R1")
        self.assertEqual(select([candidate("R1"), candidate("R0")])["selectedSlot"], "R0")
        value = candidate("R0")
        value["metrics"]["views"]["scale"] = metrics(0.2)
        value["metrics"]["views"]["scale"][AXES[2]].update(tp=1, fn=1)
        self.assertEqual(rank(value)[3], 0.9)

    def test_no_eligible_candidate_is_report_only_and_nonfinite_rejected(self):
        result = select([candidate("R0", passed=False), candidate("R1", passed=False)])
        self.assertIsNone(result["selectedModelId"])
        self.assertEqual(result["reportModelId"], "R0")
        self.assertTrue(result["reportOnly"])
        with self.assertRaisesRegex(ValueError, "Nonfinite"):
            select([candidate("R0", bce=float("nan"))])
        with self.assertRaisesRegex(ValueError, "candidate set"):
            select([candidate("R0")], ORDER)


class CacheAndFreezeTests(unittest.TestCase):
    def cache_fixture(self):
        original = [sample("one", "train"), sample("two", "train", "no")]
        rows = [{"sampleId": row["sampleId"], "split": "train", "augmentation": augmentation,
                 "imageSha256": row["sha256"], "inputSha256": "a" * 64}
                for augmentation in range(4) for row in original]
        return np.zeros((8, 192, 7, 7), np.float32), np.zeros((8, 1280), np.float32), np.array([r["sampleId"] for r in rows]), rows, original

    def test_cache_order_dtype_finiteness_role_and_shape_are_checked(self):
        verify_cache_arrays(*self.cache_fixture())
        for corruption in ["order", "dtype", "finite", "role", "shape", "inputSha"]:
            prefix, features, ids, rows, original = self.cache_fixture()
            if corruption == "order":
                rows[0], rows[1] = rows[1], rows[0]
            elif corruption == "dtype":
                features = features.astype(np.float64)
            elif corruption == "finite":
                features[0, 0] = np.nan
            elif corruption == "role":
                rows[0]["split"] = "validation"
            elif corruption == "shape":
                prefix = prefix[:, :1]
            else:
                rows[0]["inputSha256"] = ""
            with self.assertRaises(ValueError):
                verify_cache_arrays(prefix, features, ids, rows, original)

    def test_actual_input_hash_and_image_hash_both_required_for_reuse(self):
        _, _, _, rows, original = self.cache_fixture()
        verify_imported_input(original[0], rows[0], "a" * 64)
        for key in ["input", "image", "role"]:
            current, previous, digest = copy.deepcopy(original[0]), copy.deepcopy(rows[0]), "a" * 64
            if key == "input":
                digest = "b" * 64
            elif key == "image":
                current["sha256"] = "different"
            else:
                current["split"] = "validation"
            with self.assertRaisesRegex(ValueError, "Imported cache"):
                verify_imported_input(current, previous, digest)

    def test_frozen_bn_buffer_weight_and_training_mode_fail(self):
        for kind in ["weight", "buffer", "mode"]:
            model = nn.Sequential(nn.Linear(4, 4), nn.BatchNorm1d(4)).eval().requires_grad_(False)
            snapshot = immutable_snapshot(model)
            with torch.no_grad():
                if kind == "weight":
                    model[0].weight[0, 0] += 1
                elif kind == "buffer":
                    model[1].running_mean[0] += 1
                else:
                    model.train()
            with self.assertRaisesRegex(ValueError, "changed|training mode"):
                assert_immutable(model, snapshot)

    def test_head_candidate_count_and_same_seed_initialization(self):
        self.assertEqual(len(HEAD_CONFIGS), 8)
        seeds = {}
        for config in HEAD_CONFIGS:
            fingerprint = state_fingerprint(core.make_head(8, config["seed"]))
            self.assertEqual(seeds.setdefault(config["seed"], fingerprint), fingerprint)
        self.assertEqual(len(set(seeds.values())), 2)

    def test_tail_budget_discards_partial_epoch_and_restores_completed_best(self):
        initial = nn.Linear(4, 4)
        prefix = torch.arange(128, dtype=torch.float32).reshape(32, 4) / 128
        rows = [sample(str(index), "train", "yes" if index % 2 else "no") for index in range(32)]
        validation = [sample(f"v{index}", "validation", "yes" if index % 2 else "no") for index in range(4)]
        val_prefix = prefix[:4]
        zero = initial(val_prefix).detach()
        observed = {"calls": 0, "validations": 0}

        def forward(model, values):
            observed["calls"] += 1
            observed["model"] = model
            if observed["calls"] == 6:  # epoch2 already changed weights in its first batch
                raise trainers.BudgetExpired("synthetic boundary")
            return model(values)

        def validation_loss(*args):
            observed["validations"] += 1
            if observed["validations"] == 2:
                observed["completedBest"] = state_fingerprint(observed["model"])
            value = 0.9 if observed["validations"] == 1 else 0.1
            return {"balancedBCE": value, "unweightedMaskedBCE": value}

        head = {"seed": 20261012, "loss": "balanced", "augmentations": [0]}
        tail = {"slot": "T0", "tailLearningRate": 3e-6, "headLearningRate": 3e-5}
        with tempfile.TemporaryDirectory() as directory, \
             patch.object(trainers, "configure_tail", lambda model: list(dict(model.named_parameters()))), \
             patch.object(trainers, "from_prefix", forward), \
             patch.object(trainers, "tail_optimizer", lambda model, config: torch.optim.SGD(model.parameters(), lr=0.01)), \
             patch.object(trainers, "validation_losses", validation_loss):
            restored, details = trainers.train_tail(initial, prefix, rows, val_prefix, validation, tail, head, zero,
                                                    Path(directory) / "history.jsonl", 300)
        self.assertEqual(details["stopReason"], "hard_wall_budget")
        self.assertEqual(details["bestEpoch"], 1)
        self.assertEqual(details["epochsRun"], 1)
        self.assertEqual(details["partialEpoch"]["epoch"], 2)
        self.assertEqual(state_fingerprint(restored), observed["completedBest"])
        self.assertEqual([row["epoch"] for row in details["history"]], [0, 1])


if __name__ == "__main__":
    unittest.main(verbosity=2)
