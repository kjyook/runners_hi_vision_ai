"""Meaningful split, unknown-label, and cross-runtime preprocessing checks."""

import hashlib
import json
import tempfile
import unittest
from pathlib import Path

import numpy as np
import torch
from PIL import Image

from core import AXES, PREPROCESS, bilinear_letterbox_rgb, choose_thresholds, labels_tensor, metrics, normalized_chw, read_manifest, save_json
from train import masked_loss, train_head

WORK = Path(".local/vision-classifiers-v1/training/tests")
WORK.mkdir(parents=True, exist_ok=True)


def sample(sample_id, split, group, path, labels=None):
    return {"sampleId": sample_id, "split": split, "groupId": group, "path": str(path.resolve()), "labelSource": "test-only", "labels": labels or dict.fromkeys(AXES, "no")}


class ContractTests(unittest.TestCase):
    def manifest(self, directory):
        rows = []
        for index, split in enumerate(["train", "validation", "evaluation"]):
            path = directory / f"{index}.png"
            Image.new("RGB", (3, 2), (index * 70, 2, 3)).save(path)
            rows.append(sample(str(index), split, str(index), path))
        manifest = directory / "manifest.json"
        save_json(manifest, {"schemaVersion": 1, "datasetId": "test", "samples": rows})
        return manifest, rows

    def test_valid_group_disjoint_manifest(self):
        with tempfile.TemporaryDirectory(dir=WORK) as temporary:
            manifest, _ = self.manifest(Path(temporary))
            _, _, evidence = read_manifest(manifest)
            self.assertTrue(evidence["groupDisjoint"])
            self.assertEqual(evidence["counts"], {"train": 1, "validation": 1, "evaluation": 1})

    def test_group_leak_is_rejected(self):
        with tempfile.TemporaryDirectory(dir=WORK) as temporary:
            manifest, rows = self.manifest(Path(temporary))
            rows[1]["groupId"] = rows[0]["groupId"]
            save_json(manifest, {"schemaVersion": 1, "samples": rows})
            with self.assertRaisesRegex(ValueError, "groupId crosses"):
                read_manifest(manifest)

    def test_exact_photo_leak_is_rejected_even_with_distinct_group(self):
        with tempfile.TemporaryDirectory(dir=WORK) as temporary:
            manifest, rows = self.manifest(Path(temporary))
            rows[1]["path"] = rows[0]["path"]
            save_json(manifest, {"schemaVersion": 1, "samples": rows})
            with self.assertRaisesRegex(ValueError, "duplicate crosses"):
                read_manifest(manifest)

    def test_unknown_target_has_no_gradient(self):
        rows = [{"labels": {"person_visible": "yes", "head_down": "unknown", "phone_interaction": "no", "reading_or_writing": "unknown"}}]
        targets, mask = labels_tensor(rows)
        logits = torch.zeros(1, 4, requires_grad=True)
        masked_loss(logits, targets, mask).backward()
        self.assertEqual(float(logits.grad[0, 1]), 0)
        self.assertEqual(float(logits.grad[0, 3]), 0)
        self.assertLess(float(logits.grad[0, 0]), 0)
        self.assertGreater(float(logits.grad[0, 2]), 0)

    def test_external_labels_cannot_calibrate_thresholds(self):
        rows = [{"split": "external-human", "labels": dict.fromkeys(AXES, "yes")}]
        with self.assertRaisesRegex(ValueError, "validation samples only"):
            choose_thresholds(np.zeros((1, 4)), rows)

    def test_evaluation_labels_cannot_fit_head(self):
        rows = [{"split": "evaluation", "labels": dict.fromkeys(AXES, "yes")}]
        with self.assertRaisesRegex(ValueError, "train samples only"):
            train_head(torch.zeros(1, 4), rows, torch.zeros(1, 4), rows, "linear", 1, 1, 1)

    def test_ground_truth_unknown_is_not_counted_as_correct_no(self):
        rows = [{"labels": {"person_visible": "yes", "head_down": "unknown", "phone_interaction": "no", "reading_or_writing": "unknown"}}]
        result = metrics(np.zeros((1, 4)), rows, dict.fromkeys(AXES, 0.5))
        self.assertEqual(result["head_down"]["known"], 0)
        self.assertIsNone(result["head_down"]["accuracy"])
        self.assertEqual(result["reading_or_writing"]["groundTruthUnknown"], 1)

    def test_constant_rgb_resize_preserves_content_and_padding(self):
        source = np.full((2, 3, 3), [11, 51, 101], dtype=np.uint8)
        output = bilinear_letterbox_rgb(source)
        self.assertEqual(output.shape, (224, 224, 3))
        np.testing.assert_array_equal(output[0, 0], [114, 114, 114])
        np.testing.assert_array_equal(output[112, 112], [11, 51, 101])

    def test_normalization_float64_then_float32_is_channel_first(self):
        source = np.zeros((224, 224, 3), dtype=np.uint8)
        source[:, :, 0] = 255
        output = normalized_chw(source)
        self.assertEqual(output.dtype, np.float32)
        self.assertEqual(output.shape, (3, 224, 224))
        self.assertAlmostEqual(float(output[0, 0, 0]), (1 - 0.485) / 0.229, places=6)
        self.assertAlmostEqual(float(output[1, 0, 0]), -0.456 / 0.224, places=6)


def write_cross_language_fixtures():
    fixtures = []
    generator = np.random.default_rng(20261012)
    for width, height in [(3, 2), (4, 7), (13, 9), (321, 215), (640, 480), (1, 5)]:
        rgb = generator.integers(0, 256, size=(height, width, 3), dtype=np.uint8)
        alpha = np.full((height, width, 1), 255, dtype=np.uint8)
        rgba = np.concatenate([rgb, alpha], axis=2)
        name = f"{width}x{height}"
        source_path = WORK / f"{name}.rgba"
        source_path.write_bytes(rgba.tobytes())
        letterboxed = bilinear_letterbox_rgb(rgb)
        boxed_rgba = np.concatenate([letterboxed, np.full((224, 224, 1), 255, dtype=np.uint8)], axis=2)
        tensor = normalized_chw(letterboxed)
        fixtures.append({"name": name, "width": width, "height": height, "path": str(source_path.resolve()), "rgbaOutputSha256": hashlib.sha256(boxed_rgba.tobytes()).hexdigest(), "normalizedChwSha256": hashlib.sha256(tensor.tobytes()).hexdigest()})
    save_json(WORK / "preprocess-fixtures.json", {"preprocess": PREPROCESS, "fixtures": fixtures})


if __name__ == "__main__":
    write_cross_language_fixtures()
    unittest.main()

