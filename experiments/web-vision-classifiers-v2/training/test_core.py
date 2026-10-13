"""Contract and leakage-boundary tests using artificial fixtures only."""

import hashlib
import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.dont_write_bytecode = True
import numpy as np
import torch
from PIL import Image
from torch import nn

from core import (
    AXES, ROOT, ImageClassifier, bilinear_letterbox_rgb, choose_thresholds,
    export_onnx, file_record, group_metrics, image_tensor, metrics,
    normalized_chw, read_manifest, rgb_views, save_json, set_seed,
    validation_gate,
)
from evaluate import assert_holdout_disjoint
from train import extract_features, masked_loss, select_candidates, train_head

OUTPUT = ROOT / ".local/vision-classifiers-v2/training/tests"


def sample(sample_id, split="validation", label="yes", group="group"):
    return {"sampleId": sample_id, "split": split, "groupId": group, "labelSource": "unit fixture",
            "labels": dict.fromkeys(AXES, label)}


class ContractTests(unittest.TestCase):
    def test_lower_crop_uses_floor_original_height(self):
        for height in [1, 2, 3, 9, 10, 13, 215, 480]:
            rgb = np.arange(height * 7 * 3, dtype=np.uint32).astype(np.uint8).reshape(height, 7, 3)
            full, lower = rgb_views(rgb, 2)
            expected_row = int(height * 35 // 100)
            np.testing.assert_array_equal(full, rgb)
            np.testing.assert_array_equal(lower, rgb[expected_row:])
            self.assertGreater(len(lower), 0)

    def test_invalid_view_count(self):
        with self.assertRaises(ValueError):
            rgb_views(np.zeros((1, 1, 3), np.uint8), 3)

    def test_one_pixel_normalization_and_padding(self):
        black = np.zeros((1, 1, 3), np.uint8)
        output = normalized_chw(bilinear_letterbox_rgb(black))
        self.assertEqual(output.shape, (3, 224, 224))
        expected = np.asarray([-0.485 / 0.229, -0.456 / 0.224, -0.406 / 0.225], np.float32)
        np.testing.assert_array_equal(output[:, 100, 100], expected)
        narrow = bilinear_letterbox_rgb(np.zeros((5, 1, 3), np.uint8))
        np.testing.assert_array_equal(narrow[0, 0], [114, 114, 114])
        np.testing.assert_array_equal(narrow[100, 111], [0, 0, 0])

    def test_view_feature_order_and_single_output(self):
        class MeanEncoder(nn.Module):
            def forward(self, images):
                return images.mean((2, 3))
        head = nn.Linear(6, 4, bias=False)
        with torch.no_grad():
            head.weight.zero_()
            head.weight[0, 0], head.weight[1, 3], head.weight[2, 2], head.weight[3, 5] = 1, 1, 1, 1
        model = ImageClassifier(MeanEncoder(), head, torch.zeros(6), torch.ones(6), 2)
        output = model(torch.stack([torch.ones(3, 4, 4), torch.ones(3, 4, 4) * 7]))
        np.testing.assert_array_equal(output.detach().numpy(), [[1, 7, 1, 7]])

    def test_heldout_manifest_rejected_before_image_access(self):
        with tempfile.TemporaryDirectory(dir=OUTPUT) as folder:
            path = Path(folder) / "manifest.json"
            save_json(path, {"schemaVersion": 1, "samples": [{**sample("heldout", "evaluation"), "path": "/missing/heldout.png"}]})
            with patch("core.file_record", side_effect=AssertionError("Image access happened")):
                with self.assertRaisesRegex(ValueError, "Forbidden split"):
                    read_manifest(path, {"train", "validation"})

    def test_group_crossing_rejected(self):
        with tempfile.TemporaryDirectory(dir=OUTPUT) as folder:
            folder = Path(folder)
            first, second = folder / "a.png", folder / "b.png"
            Image.fromarray(np.zeros((2, 2, 3), np.uint8)).save(first)
            Image.fromarray(np.ones((2, 2, 3), np.uint8)).save(second)
            path = folder / "manifest.json"
            save_json(path, {"schemaVersion": 1, "samples": [{**sample("a", "train"), "path": str(first)}, {**sample("b", "validation"), "path": str(second)}]})
            with self.assertRaisesRegex(ValueError, "groupId crosses"):
                read_manifest(path, {"train", "validation"})

    def test_train_augmentation_guard(self):
        with self.assertRaisesRegex(ValueError, "Augmentation"):
            extract_features(nn.Identity(), [sample("v")], 1, (0, 1))

    def test_train_and_threshold_split_guards(self):
        with self.assertRaisesRegex(ValueError, "train samples"):
            train_head(torch.zeros(1, 4), [sample("bad")], torch.zeros(1, 4), [sample("v")], 1, 1, 1)
        with self.assertRaisesRegex(ValueError, "validation samples"):
            choose_thresholds(np.zeros((1, 4)), [sample("bad", "evaluation")])

    def test_threshold_equal_distance_tie_uses_lower_value(self):
        probabilities = np.array([0.49, 0.95, 0.05, 0.51])
        logits = np.repeat(np.log(probabilities / (1 - probabilities))[:, None], 4, axis=1)
        samples = [sample(str(i), label="yes" if i < 2 else "no") for i in range(4)]
        thresholds, _ = choose_thresholds(logits, samples)
        self.assertEqual(thresholds, dict.fromkeys(AXES, 0.475))

    def test_two_view_must_improve_to_be_eligible(self):
        candidates, entries = [], []
        for views, value, loss in [(1, 0.80, 0.2), (2, 0.82, 0.1)]:
            model_id = f"test-v2-{views}view"
            result = {axis: {"balancedAccuracy": value, "recall": value, "specificity": value} for axis in AXES}
            candidates.append({"modelId": model_id, "validationMetrics": result, "validationGate": validation_gate(result), "training": {"bestValidationLoss": loss}})
            entries.append({"modelId": model_id, "metadata": {"viewCount": views}, "onnx": {"bytes": 100 * views}})
        selection = select_candidates(candidates, entries)
        self.assertEqual(selection["selectedModelId"], "test-v2-1view")
        self.assertFalse(selection["eligibility"]["test-v2-2view"]["eligible"])

    def test_no_eligible_candidate_requires_more_training(self):
        result = {axis: {"balancedAccuracy": 0.7, "recall": 0.7, "specificity": 0.7} for axis in AXES}
        candidate = {"modelId": "test-v2-1view", "validationMetrics": result, "validationGate": validation_gate(result), "training": {"bestValidationLoss": 0.01}}
        selection = select_candidates([candidate], [{"modelId": candidate["modelId"], "metadata": {"viewCount": 1}, "onnx": {"bytes": 1}}])
        self.assertIsNone(selection["selectedModelId"])
        self.assertTrue(selection["additionalFineTuningNeeded"])

    def test_unknown_labels_do_not_contribute_loss_or_metrics(self):
        targets, mask = torch.ones(1, 4), torch.tensor([[1.0, 0, 0, 0]])
        logits = torch.tensor([[1.0, -100, 200, -200]], requires_grad=True)
        loss = masked_loss(logits, targets, mask)
        loss.backward()
        np.testing.assert_array_equal(logits.grad.numpy()[0, 1:], [0, 0, 0])
        samples = [{**sample("u"), "labels": {**dict.fromkeys(AXES, "unknown"), "person_visible": "yes"}}]
        result = metrics(logits.detach().numpy(), samples, dict.fromkeys(AXES, 0.5))
        self.assertEqual(result["person_visible"]["correct"], 1)
        self.assertEqual(result["phone_interaction"]["known"], 0)
        self.assertIsNone(result["phone_interaction"]["balancedAccuracy"])

    def test_gate_rejects_majority_only_phone(self):
        samples = [sample("yes", label="yes"), sample("no", label="no")]
        logits = np.array([[10, 10, -10, 10], [-10, -10, -10, -10]])
        result = metrics(logits, samples, dict.fromkeys(AXES, 0.5))
        gate = validation_gate(result)
        self.assertFalse(gate["passed"])
        self.assertFalse(gate["checks"]["phone_interaction.recall>=0.75"])
        logits[0, 2] = 10
        self.assertTrue(validation_gate(metrics(logits, samples, dict.fromkeys(AXES, 0.5)))["passed"])

    def test_groupwise_unknown_denominators(self):
        samples = [sample("a", label="yes", group="a"), sample("b", label="unknown", group="b")]
        result = group_metrics(np.ones((2, 4)), samples, dict.fromkeys(AXES, 0.5))
        self.assertEqual(result["a"]["head_down"]["known"], 1)
        self.assertEqual(result["b"]["head_down"]["known"], 0)

    def test_holdout_disjoint_guard(self):
        selection = {"dataset": {"imageRecords": [{"sampleId": "fit", "sha256": "abc"}], "groupSplits": {"fitgroup": "train"}}}
        for heldout_sample, digest in [(sample("fit", "evaluation", group="new"), "other"), (sample("new", "evaluation", group="fitgroup"), "other"), (sample("new", "evaluation", group="new"), "abc")]:
            with self.assertRaisesRegex(ValueError, "overlaps"):
                assert_holdout_disjoint([heldout_sample], {"imageRecords": [{"sha256": digest}]}, selection)

    def test_shared_batch_onnx_contract(self):
        class MeanEncoder(nn.Module):
            def forward(self, images):
                return images.mean((2, 3))
        set_seed(6)
        model = ImageClassifier(MeanEncoder(), nn.Linear(6, 4), torch.zeros(6), torch.ones(6), 2)
        with tempfile.TemporaryDirectory(dir=OUTPUT) as folder:
            result = export_onnx(model, Path(folder) / "fixture.onnx", torch.rand(2, 3, 224, 224))
            self.assertEqual(result["inputShape"], [2, 3, 224, 224])
            self.assertEqual(result["outputShape"], [1, 4])


def write_preprocess_fixtures():
    fixtures = []
    for width, height in [(1, 1), (1, 5), (3, 2), (13, 9), (321, 215), (640, 480)]:
        index = np.arange(width * height * 4, dtype=np.uint32)
        rgba = ((index * 17 + 23) % 256).astype(np.uint8).reshape(height, width, 4)
        rgba[:, :, 3] = 255
        path = OUTPUT / f"{width}x{height}.rgba"
        path.write_bytes(rgba.tobytes())
        normalized = np.stack([normalized_chw(bilinear_letterbox_rgb(view)) for view in rgb_views(rgba[:, :, :3], 2)])
        fixtures.append({"width": width, "height": height, "rgba": file_record(path),
                         "cropTop": int(np.floor(height * 0.35)), "inputShape": [2, 3, 224, 224],
                         "inputSha256": hashlib.sha256(normalized.tobytes()).hexdigest(),
                         "fullViewSha256": hashlib.sha256(normalized[0].tobytes()).hexdigest(),
                         "cropViewSha256": hashlib.sha256(normalized[1].tobytes()).hexdigest()})
    save_json(OUTPUT / "preprocess-fixtures.json", {"schemaVersion": 1, "fixtures": fixtures,
                                                  "note": "Artificial decoded RGBA fixtures; browser image decoding parity requires real PNG tests"})


if __name__ == "__main__":
    OUTPUT.mkdir(parents=True, exist_ok=True)
    write_preprocess_fixtures()
    unittest.main(verbosity=2)
