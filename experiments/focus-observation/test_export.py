"""Small export contract fixtures; never load the real legacy model or fit B.

Real ONNX/native image parity is an explicit, separate parent-run CLI command.
These tests intentionally do not call torch.onnx.export or create a real session.
"""
import copy
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import numpy as np
import torch
from torch import nn

import export as exporter
from features import sha, state_hash
from train import Head


class TinyPrior(nn.Module):
    """Fixture has a running buffer so an accidental train() is observable."""

    def __init__(self):
        super().__init__()
        self.normalizer = nn.BatchNorm2d(3)

    def feature_outputs(self, images, details):
        full = self.normalizer(images).mean((2, 3))
        roi = self.normalizer(details).mean((2, 3))
        return torch.cat((full, roi), 1).repeat(1, 1280), images.new_zeros((images.shape[0], 66))


def fixture_checkpoint(inputs=7680):
    return {"classes": ["no", "yes", "unknown"], "inputs": inputs, "hidden": 0,
            "state_dict": Head(inputs).state_dict()}


def write_json(path, document):
    path.write_text(json.dumps(document))


def parity_document(image):
    return {"schemaVersion": 1, "purpose": "onnx-parity-only", "sourceKind": "synthetic",
            "samples": [{"sampleId": "fixture-1", "path": str(image), "sha256": sha(image)}]}


class ExportContractTests(unittest.TestCase):
    def test_image_wrapper_freezes_all_parameters_and_running_buffers(self):
        model = exporter.ImageClassifier(TinyPrior(), Head(7680))
        exporter.assert_frozen(model)
        before = state_hash(model)
        images, details = torch.ones(2, 3, 224, 224), torch.full((2, 3, 224, 224), 2.)
        exporter.validate_image_inputs(images, details)
        with torch.inference_mode():
            actual = model(images, details)
            expected = model.head(model.prior.feature_outputs(images, details)[0])
        self.assertEqual(tuple(actual.shape), (2, 3))
        torch.testing.assert_close(actual, expected)
        self.assertEqual(before, state_hash(model))
        model.train()
        with self.assertRaisesRegex(ValueError, "eval mode"):
            exporter.assert_frozen(model)
        model.eval()
        next(model.parameters()).requires_grad_(True)
        with self.assertRaisesRegex(ValueError, "frozen"):
            exporter.assert_frozen(model)

    def test_input_contract_rejects_mismatched_batches_types_shapes_and_nan(self):
        valid = torch.zeros(1, 3, 224, 224)
        invalid = [torch.zeros(1, 3, 112, 224), valid.double(), valid[0], torch.zeros(0, 3, 224, 224),
                   torch.full_like(valid, float("nan")), torch.zeros(2, 3, 224, 224)]
        for value in invalid:
            with self.subTest(shape=value.shape, dtype=value.dtype), self.assertRaises(ValueError):
                exporter.validate_image_inputs(valid, value)

    def test_checkpoint_contract_rejects_class_order_dimensions_and_corrupt_normalization(self):
        valid = fixture_checkpoint()
        model = exporter.head_from_checkpoint(valid, 7680)
        exporter.assert_frozen(model)
        self.assertEqual(model.mean.numel(), 7680)
        for field, value in [("classes", ["yes", "no", "unknown"]), ("inputs", 18), ("hidden", 12), ("inputs", True)]:
            bad = {**valid, field: value}
            with self.subTest(field=field), self.assertRaises(ValueError):
                exporter.head_from_checkpoint(bad, 7680)
        for value in [0., -1., float("nan")]:
            bad = copy.deepcopy(valid)
            bad["state_dict"]["scale"][0] = value
            with self.subTest(scale=value), self.assertRaises(ValueError):
                exporter.head_from_checkpoint(bad, 7680)
        fusion = exporter.head_from_checkpoint(fixture_checkpoint(18), 18)
        with self.assertRaisesRegex(ValueError, "7680"):
            exporter.ImageClassifier(TinyPrior(), fusion)

    def test_manifest_checks_checksums_and_rejects_labels_and_duplicates(self):
        with tempfile.TemporaryDirectory() as temporary:
            folder = Path(temporary)
            image, manifest = folder / "image.fixture", folder / "parity.json"
            image.write_bytes(b"fixture bytes; decoder is exercised only by real parity CLI")
            document = parity_document(image)
            write_json(manifest, document)
            samples = exporter.load_parity_manifest(manifest)
            self.assertEqual(samples[0]["sourceKind"], "synthetic")
            self.assertEqual(samples[0]["path"], str(image.resolve()))
            for label_field in ("study_visual_support", "labels", "predictions", "aPredictions", "split"):
                bad = copy.deepcopy(document)
                bad["samples"][0][label_field] = "yes"
                write_json(manifest, bad)
                with self.subTest(field=label_field), self.assertRaisesRegex(ValueError, "labels-free"):
                    exporter.load_parity_manifest(manifest)
            bad = copy.deepcopy(document)
            bad["samples"].append({**bad["samples"][0], "sampleId": "different-id"})
            write_json(manifest, bad)
            with self.assertRaisesRegex(ValueError, "Duplicate"):
                exporter.load_parity_manifest(manifest)
            write_json(manifest, document)
            image.write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "Checksum mismatch"):
                exporter.load_parity_manifest(manifest)

    def test_manifest_requires_explicit_parity_purpose_and_nonempty_rows(self):
        with tempfile.TemporaryDirectory() as temporary:
            manifest = Path(temporary) / "parity.json"
            for document in [{"schemaVersion": 1, "purpose": "evaluation", "samples": []},
                             {"schemaVersion": 1, "purpose": "onnx-parity-only", "samples": []},
                             {"schemaVersion": 1, "purpose": "onnx-parity-only", "samples": [], "labels": {}}]:
                write_json(manifest, document)
                with self.assertRaises(ValueError):
                    exporter.load_parity_manifest(manifest)

    def test_output_cannot_overwrite_legacy_or_follow_symlink_outside_exports(self):
        with tempfile.TemporaryDirectory() as temporary:
            folder = Path(temporary)
            exports, legacy = folder / "exports", folder / "legacy"
            exports.mkdir()
            legacy.mkdir()
            link = exports / "alias"
            link.symlink_to(legacy, target_is_directory=True)
            for path in (legacy / "a", exports, link / "new"):
                with self.assertRaises(ValueError):
                    exporter.output_path(path, exports)
            existing = exports / "existing"
            existing.mkdir()
            with self.assertRaises(FileExistsError):
                exporter.output_path(existing, exports)
            self.assertEqual(exporter.output_path(exports / "new", exports), (exports / "new").resolve())

    def test_previously_pinned_source_hash_cannot_be_silently_replaced(self):
        snapshot = {}
        path = str(Path(__file__).resolve())
        exporter.add_hashes(snapshot, {path: "a" * 64})
        with self.assertRaisesRegex(ValueError, "Conflicting"):
            exporter.add_hashes(snapshot, {path: "b" * 64})
        self.assertEqual(snapshot[path], "a" * 64)

    def test_runtime_calibration_preserves_identity_and_all_abstain_threshold(self):
        value = {"calibrationMode": "factorized", "threshold": 1.01,
                 "calibration": {"method": "factorized-temperature-v1", "classOrder": ["no", "yes", "unknown"],
                                 "known": {"temperature": 1.9}, "studyGivenKnown": {"temperature": 1.}}}
        result = exporter.runtime_correction(value)
        self.assertEqual(result["threshold"], 1.01)
        self.assertEqual(result["calibration"]["studyGivenKnown"]["temperature"], 1.)
        self.assertFalse(result["appliedInsideOnnx"])
        for temperature in [0., -1., float("inf"), True]:
            bad = copy.deepcopy(value)
            bad["calibration"]["known"]["temperature"] = temperature
            with self.assertRaises(ValueError):
                exporter.runtime_correction(bad)
        with self.assertRaises(ValueError):
            exporter.runtime_correction({**value, "threshold": 1.1})

    def test_onnx_session_checks_named_inputs_output_order_and_single_threads(self):
        def argument(name, shape, dtype="tensor(float)"):
            return SimpleNamespace(name=name, shape=shape, type=dtype)

        inputs = [argument(name, ["batch", 3, 224, 224]) for name in ("images", "details")]
        fake = SimpleNamespace(get_inputs=lambda: inputs,
                               get_outputs=lambda: [argument("logits", ["batch", 3])])
        with patch.object(exporter.ort, "InferenceSession", return_value=fake) as create:
            exporter.make_session("fixture.onnx", {"images": (3, 224, 224), "details": (3, 224, 224)}, 3)
            options = create.call_args.kwargs["sess_options"]
            self.assertEqual((options.intra_op_num_threads, options.inter_op_num_threads), (1, 1))
            self.assertEqual(create.call_args.kwargs["providers"], ["CPUExecutionProvider"])
            with self.assertRaisesRegex(ValueError, "logits contract"):
                exporter.make_session("fixture.onnx", {"images": (3, 224, 224), "details": (3, 224, 224)}, 68)
            with self.assertRaisesRegex(ValueError, "input names"):
                exporter.make_session("fixture.onnx", {"features": (18,)}, 3)

    def test_parity_reports_real_error_and_denominators_without_accuracy_claim(self):
        native = np.array([[0., 1., -2.]], dtype=np.float32)
        good = exporter.compare_logits(native, native + np.float32(.0005), 3)
        bad = exporter.compare_logits(native, native + np.float32(.1), 3)
        self.assertTrue(good["passed"])
        self.assertFalse(bad["passed"])
        self.assertGreater(good["maxAbsoluteError"], 0)
        self.assertEqual(bad["mismatchedElements"], 3)
        rows = [{"sampleId": "one", "comparisons": {"b": good}}, {"sampleId": "two", "comparisons": {"b": bad}}]
        report = exporter.summarize_parity(rows, 2, ["b"])
        self.assertFalse(report["passed"])
        self.assertEqual(report["methods"]["b"]["passedRows"], 1)
        self.assertEqual(report["methods"]["b"]["comparedElements"], 6)
        self.assertEqual(report["methods"]["b"]["mismatchedElements"], 3)
        self.assertNotIn("accuracy", report)
        with self.assertRaisesRegex(ValueError, "incomplete"):
            exporter.summarize_parity(rows[:1], 2, ["b"])
        with self.assertRaisesRegex(ValueError, "nonempty"):
            exporter.summarize_parity(rows, 2, [])
        for value in [np.zeros((3,)), np.array([[0., np.nan, 1.]])]:
            with self.assertRaises(ValueError):
                exporter.compare_logits(native, value, 3)

    def test_success_marker_requires_complete_parity_and_frozen_state(self):
        comparison = exporter.compare_logits(np.zeros((1, 3)), np.zeros((1, 3)), 3)
        parity = exporter.summarize_parity([{"sampleId": "fixture", "comparisons": {"b": comparison}}], 1, ["b"])
        valid = {"status": "parity-passed", "operationalReady": False,
                 "sourceHashesUnchanged": True, "modelStateUnchanged": True, "parity": parity}
        with tempfile.TemporaryDirectory() as temporary:
            folder = Path(temporary)
            for field, value in [("operationalReady", True), ("modelStateUnchanged", False),
                                 ("sourceHashesUnchanged", False), ("parity", {"passed": True, "rows": 1})]:
                with self.subTest(field=field), self.assertRaises(ValueError):
                    exporter.publish_manifest(folder, {**valid, field: value})
                self.assertFalse((folder / "manifest.json").exists())
            exporter.publish_manifest(folder, valid)
            self.assertEqual(json.loads((folder / "manifest.json").read_text()), valid)
            self.assertFalse((folder / ".manifest.pending.json").exists())
            with self.assertRaises(FileExistsError):
                exporter.publish_manifest(folder, valid)

    def test_cli_failure_writes_failure_only_and_never_loads_model_for_label_manifest(self):
        with tempfile.TemporaryDirectory() as temporary:
            folder = Path(temporary)
            training, out = folder / "training", folder / "export"
            training.mkdir()
            write_json(training / "result.json", {"selectedVariant": None, "variants": {}})
            write_json(training / "pre-fit.json", {})
            manifest = folder / "labels.json"
            write_json(manifest, {"samples": [], "labels": {"bad": "yes"}})
            args = SimpleNamespace(training=training, parity_manifest=manifest, out=out, include_fusion=False)
            with patch.object(exporter, "output_path", return_value=out), \
                 patch.object(exporter, "load_legacy") as load, \
                 patch.object(exporter.torch, "set_num_threads"), \
                 patch.object(exporter.torch, "set_num_interop_threads"), \
                 self.assertRaisesRegex(ValueError, "labels-free"):
                exporter.run(args)
            load.assert_not_called()
            self.assertFalse((out / "manifest.json").exists())
            failure = json.loads((out / "failure.json").read_text())
            self.assertEqual(failure["status"], "failed")
            self.assertEqual(failure["completedParityRows"], 0)
            self.assertFalse(failure["successManifestWritten"])


if __name__ == "__main__":
    torch.set_num_threads(1)
    unittest.main()
