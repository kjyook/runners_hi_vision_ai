"""Leakage, reporting selection and frozen-state boundaries; no dataset/model run."""

import copy
import unittest

import torch
from torch import nn

from contract import AXES, validate_trainval, select_primary
from model import assert_immutable, immutable_snapshot
from shared import training


def sample(name, split):
    return {"sampleId": name, "split": split, "path": f"/fixture/{name}.png", "sha256": name + "-pixel",
            "groupId": name + "-family", "sourceBoardSha256": name + "-board", "labels": dict.fromkeys(AXES, "yes"),
            "labelSource": "fixture"}


def fixture():
    rows = [sample("train1", "train"), sample("train2", "train"), sample("val1", "validation")]
    manifest = {"schemaVersion": 1, "axes": AXES, "samples": copy.deepcopy(rows)}
    originals = [{"samples": [copy.deepcopy(rows[0]), copy.deepcopy(rows[2])]}, {"samples": [copy.deepcopy(rows[1]), copy.deepcopy(rows[2])]}]
    return manifest, originals


def candidate(arm, ba=0.9, loss=0.2, passed=True, support=True):
    return {"arm": arm, "modelId": arm, "validationGate": {"threeBehaviorMeanBalancedAccuracy": ba, "passed": passed},
            "training": {"bestValidationLoss": loss}, "allValidationAxesHaveBothClasses": support}


class ContractTests(unittest.TestCase):
    def test_unchanged_union_is_accepted(self):
        manifest, originals = fixture()
        self.assertTrue(validate_trainval(manifest, originals, False)["sourceArmUnionPreserved"])

    def test_evaluation_role_and_split_are_rejected_before_pixel_access(self):
        for value in ["split", "evaluationRole"]:
            manifest, originals = fixture()
            manifest["samples"][0][value] = "test"
            with self.assertRaisesRegex(ValueError, "Only train/validation"):
                validate_trainval(manifest, originals, False)

    def test_group_pixel_and_board_crossing_are_independently_rejected(self):
        for key in ["groupId", "sha256", "sourceBoardSha256"]:
            manifest, originals = fixture()
            manifest["samples"][-1][key] = manifest["samples"][0][key]
            with self.assertRaisesRegex(ValueError, key):
                validate_trainval(manifest, originals, False)

    def test_duplicate_and_missing_union_sample_are_rejected(self):
        manifest, originals = fixture()
        manifest["samples"].append(copy.deepcopy(manifest["samples"][0]))
        with self.assertRaisesRegex(ValueError, "Duplicate"):
            validate_trainval(manifest, originals, False)
        manifest, originals = fixture()
        manifest["samples"].pop(0)
        with self.assertRaisesRegex(ValueError, "exactly the original arm union"):
            validate_trainval(manifest, originals, False)

    def test_original_label_mutation_is_rejected(self):
        manifest, originals = fixture()
        manifest["samples"][0]["labels"][AXES[0]] = "no"
        with self.assertRaisesRegex(ValueError, "identity changed"):
            validate_trainval(manifest, originals, False)

    def test_gate_precedes_score(self):
        result = select_primary([candidate("frozen", 0.9), candidate("tail", 1.0, passed=False)])
        self.assertEqual(result["selectedArm"], "frozen")

    def test_ba_then_bce_then_a_tie_break(self):
        self.assertEqual(select_primary([candidate("frozen", 0.85, 0.01), candidate("tail", 0.9, 0.2)])["selectedArm"], "tail")
        self.assertEqual(select_primary([candidate("frozen", loss=0.2), candidate("tail", loss=0.1)])["selectedArm"], "tail")
        self.assertEqual(select_primary([candidate("frozen"), candidate("tail")])["selectedArm"], "frozen")

    def test_failed_gate_produces_report_only_without_recommendation(self):
        result = select_primary([candidate("frozen", 0.7, passed=False), candidate("tail", 0.6, passed=False)])
        self.assertIsNone(result["selectedModelId"])
        self.assertTrue(result["reportOnly"])
        self.assertEqual(result["reportModelId"], "frozen")

    def test_missing_class_is_ineligible_and_nonfinite_loss_rejected(self):
        result = select_primary([candidate("frozen", support=False), candidate("tail", passed=False)])
        self.assertIsNone(result["selectedModelId"])
        with self.assertRaisesRegex(ValueError, "Nonfinite"):
            select_primary([candidate("frozen", loss=float("nan")), candidate("tail")])

    def test_unknown_values_have_zero_gradient_and_do_not_change_known_loss(self):
        known = torch.tensor([[0.2, -0.5, 0.4, -0.2]], requires_grad=True)
        targets = torch.tensor([[1., 0., 1., 0.]])
        baseline = training.masked_loss(known, targets, torch.ones_like(targets))
        unknown = torch.full((1, 4), 10000., requires_grad=True)
        combined = training.masked_loss(torch.cat([known, unknown]), torch.cat([targets, targets]),
                                        torch.cat([torch.ones_like(targets), torch.zeros_like(targets)]))
        self.assertTrue(torch.equal(baseline, combined))
        combined.backward()
        self.assertTrue(torch.equal(unknown.grad, torch.zeros_like(unknown)))

    def test_frozen_weight_bn_buffer_and_mode_corruption_fail(self):
        for corruption in ["weight", "buffer", "mode"]:
            model = nn.Sequential(nn.Linear(4, 4), nn.BatchNorm1d(4)).eval()
            model.requires_grad_(False)
            state = immutable_snapshot(model)
            with torch.no_grad():
                if corruption == "weight":
                    model[0].weight[0, 0] += 1
                elif corruption == "buffer":
                    model[1].running_mean[0] += 1
                else:
                    model.train()
            with self.assertRaisesRegex(ValueError, "changed|training mode"):
                assert_immutable(model, state)


if __name__ == "__main__":
    unittest.main(verbosity=2)
