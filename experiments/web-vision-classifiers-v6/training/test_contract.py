"""Tiny synthetic tensor/model boundary tests; no dataset images or pretrained model."""

import contextlib
import copy
import io
import hashlib
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import numpy as np
import torch
from torch import nn

import cache
from cache import decoded_rgb_evidence, verify_cache_arrays, verify_imported_input
from contract import AXES, CONFIG, HEAD_CONFIGS, ORDER, references_manifest, validate_trainval, validate_protocol_numbers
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
    correct = round(ba * 100)
    return {axis: {"balancedAccuracy": ba, "recall": ba, "specificity": ba,
                   "tp": correct, "fn": 100 - correct, "tn": correct, "fp": 100 - correct} for axis in AXES}


def confusion(tp, tn, fp, fn):
    recall, specificity = tp / (tp + fn), tn / (tn + fp)
    return {"tp": tp, "tn": tn, "fp": fp, "fn": fn, "recall": recall, "specificity": specificity,
            "balancedAccuracy": (recall + specificity) / 2}


def candidate(slot, head=0.9, phone=0.9, read=0.9, passed=True, bce=0.1, view=0.9):
    pooled = metrics()
    for axis, value in zip(AXES[1:], [head, phone, read]):
        pooled[axis] = metrics(value)[axis]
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
            with self.assertRaisesRegex(ValueError, "Only train and new validation"):
                validate_trainval(manifest, original, [], set(), False)

    def test_old_validation_and_diagnostic_identity_each_rejected(self):
        for key in ["sampleId", "sha256", "groupId", "sourceBoardSha256"]:
            manifest, original = fixture()
            denied = sample("deny", "test")
            manifest["samples"][-1][key] = denied[key]
            with self.assertRaisesRegex(ValueError, "excluded identity"):
                validate_trainval(manifest, original, [denied], set(), False)
        manifest, original = fixture()
        manifest["samples"][-1] = copy.deepcopy(original["samples"][-1])
        with self.assertRaisesRegex(ValueError, "excluded identity"):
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
        with self.assertRaisesRegex(ValueError, "New view"):
            validate_trainval(manifest, original, [], set(), False)
        manifest, original = fixture()
        manifest["samples"][-1]["labels"][AXES[1]] = "unknown"
        with self.assertRaisesRegex(ValueError, "both known classes"):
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
    def test_exact_threshold_ba_tie_chooses_point_five_in_both_row_orders(self):
        rows = [sample(str(i), "validation", "yes" if i < 12 else "no") for i in range(48)]
        scores = np.array([.9] * 11 + [.45] + [.9] * 3 + [.45] * 3 + [.05] * 30)
        logits = np.repeat(np.log(scores / (1 - scores))[:, None], 4, axis=1)
        for reverse in [False, True]:
            values, samples = (logits[::-1], rows[::-1]) if reverse else (logits, rows)
            thresholds, details = choose_thresholds(values, samples)
            with self.subTest(reverse=reverse):
                self.assertEqual(thresholds[AXES[2]], .5)
                grid = {row["threshold"]: row for row in details[AXES[2]]["grid"]}
                self.assertGreater(grid[.4]["balancedAccuracy"], grid[.5]["balancedAccuracy"])
                self.assertEqual(grid[.4]["tp"], 12)
                self.assertEqual(grid[.5]["tp"], 11)
                json.dumps(details, allow_nan=False)

    def test_exact_eleven_twelfths_tie_preserves_eligibility_both_directions(self):
        calibration = {axis: {"twoClasses": True, "eligibleGridFound": True} for axis in AXES}
        left, right = metrics(1), metrics(1)
        left[AXES[2]], right[AXES[2]] = confusion(12, 30, 6, 0), confusion(11, 33, 3, 1)
        self.assertGreater(left[AXES[2]]["balancedAccuracy"], right[AXES[2]]["balancedAccuracy"])
        for current, reference in [(left, right), (right, left)]:
            result = eligibility({"pooled": current, "views": {}}, reference, calibration)
            self.assertTrue(result["passed"])
            self.assertTrue(result["checks"][AXES[2] + ".BA>=R0"])

    def test_every_rank_ba_tie_defers_to_bce_in_both_candidate_orders(self):
        left, right = candidate("H0", 1, 1, 1, bce=.2), candidate("H1", 1, 1, 1, bce=.1)
        left["metrics"]["pooled"][AXES[2]] = confusion(12, 30, 6, 0)
        right["metrics"]["pooled"][AXES[2]] = confusion(11, 33, 3, 1)
        for row in [left, right]:
            row["metrics"]["views"] = {"front": copy.deepcopy(row["metrics"]["pooled"])}
        self.assertEqual(rank(left)[:6], rank(right)[:6])
        for candidates in [[left, right], [right, left]]:
            result = select(candidates)
            self.assertEqual(result["selectedSlot"], "H1")
            json.dumps(result, allow_nan=False)
        # Swap only BCE: exact score ties must now pick H0, even with reversed input.
        left["validationLoss"]["balancedBCE"], right["validationLoss"]["balancedBCE"] = .05, .2
        self.assertEqual(select([right, left])["selectedSlot"], "H0")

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

    def test_each_axis_regression_fails_and_view_is_not_hard_gate(self):
        calibration = {axis: {"twoClasses": True, "eligibleGridFound": True} for axis in AXES}
        values = {"pooled": metrics(0.9), "views": {"offset": metrics(0.1)}}
        self.assertTrue(eligibility(values, metrics(0.9), calibration)["passed"])
        for axis in AXES:
            changed = copy.deepcopy(values)
            changed["pooled"][axis] = metrics(.89)[axis]
            with self.subTest(axis=axis):
                self.assertFalse(eligibility(changed, metrics(0.9), calibration)["passed"])

    def test_phone_read_pair_then_min_three_then_view_bce_and_fixed_order(self):
        self.assertEqual(select([candidate("R0"), candidate("R1", 1, 1, 1, passed=False)])["selectedSlot"], "R0")
        # Head score does not replace the phone/reading pair priority.
        self.assertEqual(select([candidate("R0", 1, .8, .8), candidate("R1", .8, .9, .9)])["selectedSlot"], "R1")
        self.assertEqual(select([candidate("R0", .9, 1, .8), candidate("R1", .9, .9, .9)])["selectedSlot"], "R1")
        # All-three minimum precedes supported-view minimum.
        self.assertEqual(select([candidate("R0", .8, .9, .9, view=1), candidate("R1", .9, .9, .9, view=.8)])["selectedSlot"], "R1")
        self.assertEqual(select([candidate("R0", view=.7), candidate("R1", view=.8)])["selectedSlot"], "R1")
        self.assertEqual(select([candidate("R0", bce=.2), candidate("R1", bce=.1)])["selectedSlot"], "R1")
        self.assertEqual(select([candidate("R1"), candidate("R0")])["selectedSlot"], "R0")
        value = candidate("R0")
        value["metrics"]["views"]["scale"] = metrics(.2)
        value["metrics"]["views"]["scale"][AXES[2]].update(tp=1, fn=1)
        self.assertEqual(float(rank(value)[4]), .9)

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
    def test_old_cache_import_never_reads_validation_arrays(self):
        prefix, features, ids, rows, original = self.cache_fixture()
        arrays = {"train_prefix": prefix, "train_features": features, "train_sample_ids": ids}
        accesses = []
        class Archive:
            def __enter__(self):
                return self
            def __exit__(self, *args):
                pass
            def __getitem__(self, key):
                accesses.append(key)
                return arrays[key]
        evidence = {"cache": {"path": "cache"}, "encoderUnchanged": True, "cacheRoundTripExact": True,
                    "inputRows": rows + [{"split": "validation", "sampleId": "must-not-import"}],
                    "pinnedEncoderStateFingerprint": "encoder"}
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "evidence.json"
            path.write_text(json.dumps(evidence))
            with patch.object(cache, "OLD_CACHE_EVIDENCE", path), \
                 patch.object(cache, "pinned", side_effect=[{"path": "cache"}, {"path": str(path)}]), \
                 patch.object(cache.np, "load", return_value=Archive()):
                imported, result = cache.old_train_cache({"samples": original})
        self.assertEqual(set(accesses), set(arrays))
        self.assertEqual(len(imported), 8)
        self.assertEqual(result["importedValidationRows"], 0)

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

    def test_cache_reuse_rejected_encoder_does_not_leave_imported_rows(self):
        manifest, original = fixture()
        class Backbone(nn.Module):
            def __init__(self):
                super().__init__()
                self.scalar = nn.Parameter(torch.tensor(1.))
            def forward(self, images):
                return torch.ones((len(images), 1280))
        backbone = Backbone()
        imported = {("old-y", 0): (None, None, None)}
        with tempfile.TemporaryDirectory() as folder, \
             patch.object(cache, "old_train_cache", return_value=(imported, {"pinnedEncoderStateFingerprint": "wrong"})), \
             patch.object(cache.core, "image_tensor", return_value=torch.zeros((1, 3, 2, 2))), \
             patch.object(cache, "prefix_features", return_value=torch.ones((1, 192, 7, 7))), \
             patch.object(cache, "tail_features", return_value=torch.ones((1, 1280))):
            *_, result = cache.build_cache(backbone, manifest["samples"], original, Path(folder))
        self.assertEqual(result["reusedTrainingRows"], 0)
        self.assertEqual(result["newlyExtractedRows"], 18)
        self.assertTrue(result["oldCacheReuse"]["cacheReuseRejected"])

    def test_excluded_decoded_rgb_rejected_without_opening_exclusion_images(self):
        from PIL import Image
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "fixture.png"
            Image.new("RGB", (7, 5), (15, 32, 80)).save(path)
            digest = hashlib.sha256(b"RGB:7x5:" + np.array(Image.open(path)).tobytes()).hexdigest()
            rows = [{"sampleId": "train", "split": "train", "path": str(path)}]
            with self.assertRaisesRegex(ValueError, "excluded old"):
                decoded_rgb_evidence(rows, [{"decodedRgbSha256": digest}])
            result = decoded_rgb_evidence(rows, [{"decodedRgbSha256": "f" * 64}])
            self.assertEqual(result["excludedImagesOpened"], 0)

    def test_reencoded_rgb_and_exif_metadata_cannot_bypass_builder_exclusion(self):
        from PIL import Image
        with tempfile.TemporaryDirectory() as folder:
            source_path, reencoded_path = [Path(folder) / name for name in ["source.png", "changed.png"]]
            pixels = np.arange(7 * 5 * 3, dtype=np.uint8).reshape(5, 7, 3)
            image = Image.fromarray(pixels)
            image.save(source_path, compress_level=0)
            exif = Image.Exif()
            exif[274] = 6
            image.save(reencoded_path, compress_level=9, exif=exif)
            self.assertNotEqual(source_path.read_bytes(), reencoded_path.read_bytes())
            # Exact builder contract: identity ignores EXIF; model input honors it.
            expected = hashlib.sha256(b"RGB:7x5:" + pixels.tobytes()).hexdigest()
            with Image.open(reencoded_path) as decoded:
                actual, shape = cache.decoded_rgb_identity(decoded)
            self.assertEqual(actual, expected)
            self.assertEqual(shape, [5, 7, 3])
            self.assertFalse(torch.equal(core.image_tensor(source_path, 1), core.image_tensor(reencoded_path, 1)))
            with self.assertRaisesRegex(ValueError, "excluded old"):
                decoded_rgb_evidence([{"sampleId": "fixture", "split": "train", "path": str(reencoded_path)}],
                                     [{"sampleId": "excluded", "decodedRgbSha256": expected}])


class LoopTests(unittest.TestCase):
    class Clock:
        def __init__(self):
            self.value = 0.
        def __call__(self):
            return self.value

    def run_case(self, losses, step_advance=0, validation_advance=0, budget=100, patience=3):
        model = nn.Linear(1, 1, bias=False)
        with torch.no_grad():
            model.weight.zero_()
        clock, call, snapshots = self.Clock(), [0], {}
        def validation():
            epoch = call[0]
            call[0] += 1
            clock.value += validation_advance
            snapshots[epoch] = state_fingerprint(model)
            return {"balancedBCE": losses[min(epoch, len(losses) - 1)], "unweightedMaskedBCE": .5}
        def step(epoch, deadline, partial):
            deadline.guard()
            with torch.no_grad():
                model.weight.add_(1)
            partial["completedBatches"] = 1
            clock.value += step_advance
            deadline.guard()
            return {"trainingLoss": .4}
        config = {"slot": "fixture", "maxEpochs": len(losses) - 1, "patience": patience,
                  "loopBudgetSeconds": budget, "printEvery": 0}
        with tempfile.TemporaryDirectory() as folder:
            result = trainers.run_loop(model, step, validation, lambda: None, config, Path(folder) / "history.jsonl", clock)
        return model, result, snapshots

    def test_epoch0_and_strict_min_delta_ties_keep_earlier_state(self):
        model, result, snapshots = self.run_case([1., .999995, .999995, 1.], patience=3)
        self.assertEqual(result["bestEpoch"], 0)
        self.assertEqual(result["epochsRun"], 3)
        self.assertEqual(result["stopReason"], "early_stop")
        self.assertEqual(state_fingerprint(model), snapshots[0])
        self.assertTrue(result["noWarmStartValidationImprovement"])
        model, result, snapshots = self.run_case([1., .8, .8, .8], patience=2)
        self.assertEqual(result["bestEpoch"], 1)
        self.assertEqual(state_fingerprint(model), snapshots[1])

    def test_partial_epoch_never_changes_best_or_patience(self):
        model, result, snapshots = self.run_case([1., .8, .6], step_advance=2, budget=3)
        self.assertEqual(result["stopReason"], "time_budget")
        self.assertEqual(result["bestEpoch"], 1)
        self.assertEqual(result["epochsRun"], 1)
        self.assertEqual(result["partialEpoch"]["epoch"], 2)
        self.assertEqual(result["patienceCounter"], 0)
        self.assertEqual(state_fingerprint(model), snapshots[1])
        self.assertEqual([row["epoch"] for row in result["history"]], [0, 1])
        self.assertEqual(result["deadlineOvershootSeconds"], 1)

    def test_complete_inflight_epoch_retained_and_epoch0_budget_counted(self):
        model, result, snapshots = self.run_case([1., .8, .6], step_advance=1, validation_advance=2, budget=4)
        self.assertEqual(result["stopReason"], "time_budget")
        self.assertIsNone(result["partialEpoch"])
        self.assertEqual(result["bestEpoch"], 1)
        self.assertEqual(result["loopElapsedSeconds"], 5)
        self.assertEqual(result["epochZeroSecondsIncludedInLoopBudget"], 2)
        self.assertTrue(result["history"][-1]["completedAfterDeadline"])
        self.assertEqual(state_fingerprint(model), snapshots[1])
        times = list(result["phaseTimes"].values())
        self.assertEqual([row["monotonicSeconds"] for row in times], sorted(row["monotonicSeconds"] for row in times))
        self.assertTrue(all(row["wallTime"] for row in times))

    def test_epoch_cap_is_separate_from_early_stop(self):
        _, result, _ = self.run_case([1., .8, .6], patience=9)
        self.assertEqual(result["stopReason"], "max_epochs")
        self.assertEqual(result["bestEpoch"], 2)
        self.assertFalse(result["budgetReached"])

    def test_heads_warmstart_same_weights_and_do_not_mutate_source(self):
        initial = nn.Linear(4, 4)
        before = state_fingerprint(initial)
        inputs = torch.linspace(-1, 1, 16).reshape(4, 4)
        rows = [sample(str(i), "train", "yes" if i % 2 else "no") for i in range(4)]
        val = [{**row, "split": "validation"} for row in rows]
        self.assertEqual(len(HEAD_CONFIGS), 2)
        with tempfile.TemporaryDirectory() as folder:
            for config in HEAD_CONFIGS:
                head, result = trainers.train_head(initial, inputs, rows, inputs, val, {**config, "maxEpochs": 0}, Path(folder) / (config["slot"] + ".jsonl"))
                self.assertEqual(result["initialStateFingerprint"], before)
                self.assertEqual(state_fingerprint(head), before)
                self.assertEqual(result["bestEpoch"], 0)
                self.assertTrue(result["optimizerStateReset"])
        self.assertEqual(state_fingerprint(initial), before)

    def test_training_class_coefficients_do_not_use_validation_distribution(self):
        head = nn.Linear(4, 4)
        features = torch.ones((4, 4))
        rows = [sample(str(i), "train", "yes" if i % 2 else "no") for i in range(4)]
        val = [sample("v" + str(i), "validation", "yes" if i < 3 else "no") for i in range(4)]
        with tempfile.TemporaryDirectory() as folder:
            _, result = trainers.train_head(head, features, rows, features, val,
                                            {**HEAD_CONFIGS[0], "maxEpochs": 0}, Path(folder) / "history.jsonl")
        self.assertEqual(result["trainOnlyLossCoefficients"]["positives"], [2.] * 4)
        self.assertEqual(result["trainOnlyLossCoefficients"]["negatives"], [2.] * 4)

    def test_tail_optimizer_has_separate_fixed_learning_rates(self):
        model = nn.Module()
        model.encoder, model.head = nn.Linear(2, 2), nn.Linear(2, 4)
        optimizer = trainers.tail_optimizer(model, {"tailLearningRate": 3e-6, "headLearningRate": 3e-5})
        self.assertEqual([group["lr"] for group in optimizer.param_groups], [3e-6, 3e-5])
        self.assertFalse(optimizer.state)


if __name__ == "__main__":
    unittest.main(verbosity=2)
