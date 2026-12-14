"""Small fixtures only: no real ORT sessions, models, network, or training."""
from __future__ import annotations

import copy
import importlib.util
import json
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import numpy as np
from PIL import Image, ImageOps

SPEC = importlib.util.spec_from_file_location("focus_encoder_features", Path(__file__).with_name("encoder_features.py"))
ef = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ef)


class FakeSession:
    """Deliberately identifiable unit basis vectors, never model predictions."""
    def __init__(self, fail_at=None, callback=None):
        self.calls = 0
        self.fail_at = fail_at
        self.callback = callback

    def run(self, names, inputs):
        if names != ["image_embeds"] or set(inputs) != {"pixel_values"}:
            raise AssertionError("Unexpected fixture runtime contract")
        x = inputs["pixel_values"]
        if x.shape != (1, 3, 224, 224) or x.dtype != np.float32:
            raise AssertionError("Unexpected fixture input")
        self.calls += 1
        if self.callback:
            self.callback(self.calls)
        if self.calls == self.fail_at:
            raise RuntimeError("Injected fixture inference failure")
        value = np.zeros((1, 512), dtype=np.float32)
        value[0, self.calls - 1] = 1
        return [value]


class EncoderFeatureTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.output = self.root / "encoder-features"
        for name, value in (("OUTPUT_ROOT", self.output),):
            p = patch.object(ef, name, value)
            p.start()
            self.addCleanup(p.stop)
        # These are explicitly synthetic provenance fixtures, never substitutes
        # for a real inference/parity result. The preprocessing source stays real.
        for name, data in (("MODEL", b"fixture TinyCLIP"), ("A_MODEL", b"fixture A weights"), ("A_ONNX", b"fixture A graph")):
            path = self.root / name
            path.write_bytes(data)
            for key, value in ((name, path), (name + "_SHA", ef.sha(path))):
                p = patch.object(ef, key, value)
                p.start()
                self.addCleanup(p.stop)
        self.cache = self.make_legacy()

    def make_legacy(self):
        folder = self.root / "legacy"
        folder.mkdir()
        rows = []
        for i in range(3):
            path = self.root / f"image-{i}.png"
            rgb = np.zeros((7 + i, 11 + i, 3), dtype=np.uint8)
            rgb[..., 0] = np.arange(11 + i, dtype=np.uint8)[None] * 17
            rgb[..., 1] = np.arange(7 + i, dtype=np.uint8)[:, None] * 19
            rgb[..., 2] = 30 + i
            Image.fromarray(rgb).save(path)
            rows.append({"index": i, "sampleId": f"fixture-{i}", "path": str(path), "sha256": ef.sha(path),
                         "groupId": f"group-{i}", "boardSha256": "f" * 64, "previousSplit": "train",
                         "scenario": "fixture", "aPredictions": dict.fromkeys(ef.AXES, "unknown"),
                         "fullInputSha256": str(i) * 64, "roiInputSha256": str(i + 3) * 64})
        features = np.arange(3 * 7680, dtype=np.float32).reshape(3, 7680) / 1000
        logits = np.arange(3 * 68, dtype=np.float32).reshape(3, 68) / 100
        np.save(folder / "features.npy", features)
        np.save(folder / "a-logits.npy", logits)
        sources = {str(p): s for p, s in ((ef.A_MODEL, ef.A_MODEL_SHA), (ef.A_ONNX, ef.A_ONNX_SHA),
                                          (ef.ROI_SOURCE, ef.ROI_SHA), (ef.A_CORE, ef.A_CORE_SHA))}
        ef.write(folder / "before.json", {"sources": sources, "exposure": "synthetic fixture only"})
        ef.write(folder / "index.json", {"schemaVersion": 1, "rows": rows, "featureDimension": 7680,
                 "aLogitDimension": 68, "featuresSha256": ef.sha(folder / "features.npy"),
                 "aLogitsSha256": ef.sha(folder / "a-logits.npy")})
        return folder

    def extract(self, name="tiny", limit=None, session=None):
        session = session or FakeSession()
        with patch.object(ef, "create_session", return_value=(session, {"provider": "fixture", "notRealInference": True})):
            index = ef.extract_cache(self.cache, self.output / name, limit)
        return self.output / name, index, session

    def alter_index(self, folder, mutate):
        index = ef.read(folder / "index.json")
        mutate(index)
        (folder / "index.json").write_text(json.dumps(index))

    def assert_failure(self, name):
        folder = self.output / name
        self.assertFalse((folder / "index.json").exists())
        self.assertEqual(ef.read(folder / "failure.json")["status"], "failed")

    def test_pinned_function_reuse_full_parity_with_exif_and_odd_shapes(self):
        loaded_before = set(sys.modules)
        resize, reference = ef.load_preprocessing()
        self.assertFalse({"torch", "onnxruntime", "core", "train"} & (set(sys.modules) - loaded_before))
        for row in ef.read(self.cache / "index.json")["rows"]:
            views, pixels = ef.prepare_views(row["path"], resize)
            np.testing.assert_array_equal(views["full"], reference(Path(row["path"])))
            self.assertEqual(views["roi"].shape, (1, 3, 224, 224))
            self.assertEqual(pixels["roiPixelBox"][0], int(pixels["decodedRgbSize"][0] * .15))
        path = self.root / "rotated.jpg"
        exif = Image.Exif()
        exif[274] = 6
        Image.fromarray(np.arange(9 * 13 * 3, dtype=np.uint8).reshape(9, 13, 3)).save(path, exif=exif)
        views, pixels = ef.prepare_views(path, resize)
        self.assertEqual(pixels["decodedRgbSize"], [9, 13])
        self.assertEqual(pixels["roiPixelBox"], [1, 0, 7, 13])
        np.testing.assert_array_equal(views["full"], reference(path))
        with Image.open(path) as original:
            crop = ImageOps.exif_transpose(original).convert("RGB").crop((1, 0, 7, 13))
        cropped = self.root / "crop.png"
        crop.save(cropped)
        np.testing.assert_array_equal(views["roi"], reference(cropped))

    def test_clipping_padding_and_clip_channel_statistics(self):
        resize, _ = ef.load_preprocessing()
        path = self.root / "solid.png"
        Image.new("RGB", (100, 50), (255, 0, 128)).save(path)
        inputs, _ = ef.prepare_views(path, resize)
        # Independent corner/center oracles catch channel, padding and ImageNet
        # normalization mistakes without reproducing the resize algorithm.
        corner = (114 / 255 - np.array(ef.MEAN)) / np.array(ef.STD)
        center = (np.array([255, 0, 128]) / 255 - np.array(ef.MEAN)) / np.array(ef.STD)
        np.testing.assert_array_equal(inputs["full"][0, :, 0, 0], corner.astype(np.float32))
        np.testing.assert_array_equal(inputs["full"][0, :, 112, 112], center.astype(np.float32))

    def test_preprocessing_wrong_source_hash_is_rejected_before_exec(self):
        with patch.object(ef, "CORE_SHA", "0" * 64), patch.object(ef, "_function") as function:
            with self.assertRaisesRegex(ValueError, "checksum mismatch"):
                ef.load_preprocessing()
            function.assert_not_called()

    def test_session_requests_and_verifies_cpu_one_thread_without_real_ort(self):
        captured = []
        def fake_session(path, sess_options, providers):
            captured.append((path, sess_options, providers))
            return SimpleNamespace(
                get_inputs=lambda: [SimpleNamespace(name="pixel_values", type="tensor(float)", shape=["n", 3, 224, 224])],
                get_outputs=lambda: [SimpleNamespace(name="image_embeds", type="tensor(float)", shape=["n", 512])],
                get_session_options=lambda: sess_options,
                get_providers=lambda: providers)
        fake_ort = SimpleNamespace(SessionOptions=SimpleNamespace, InferenceSession=fake_session, __version__="fixture")
        with patch.dict(sys.modules, {"onnxruntime": fake_ort}):
            _, metadata = ef.create_session()
        self.assertEqual(captured[0][2], ["CPUExecutionProvider"])
        self.assertEqual(captured[0][1].intra_op_num_threads, 1)
        self.assertEqual(captured[0][1].inter_op_num_threads, 1)
        self.assertEqual(metadata["provider"], "CPUExecutionProvider")
        def unexpected_runtime(path, sess_options, providers):
            result = fake_session(path, sess_options, providers)
            result.get_providers = lambda: ["CUDAExecutionProvider", "CPUExecutionProvider"]
            return result
        fake_ort.InferenceSession = unexpected_runtime
        with patch.dict(sys.modules, {"onnxruntime": fake_ort}), self.assertRaisesRegex(ValueError, "contract mismatch"):
            ef.create_session()

    def test_invalid_limits_fail_without_runtime(self):
        for i, limit in enumerate((0, -1, 4, True)):
            with patch.object(ef, "create_session") as create:
                with self.assertRaisesRegex(ValueError, "limit"):
                    ef.extract_cache(self.cache, self.output / f"limit-{i}", limit)
                create.assert_not_called()
            self.assert_failure(f"limit-{i}")

    def test_extract_limit_preserves_a_and_separate_input_hashes(self):
        original = ef.read(self.cache / "index.json")
        originals = {p: ef.sha(p) for p in self.cache.iterdir()}
        folder, index, session = self.extract(limit=2)
        self.assertEqual(session.calls, 4)
        self.assertEqual(index["featureDimension"], 1024)
        for i, row in enumerate(index["rows"]):
            for key, value in original["rows"][i].items():
                self.assertEqual(row[key], value)
            self.assertNotEqual(row["fullInputSha256"], row["encoderViews"]["full"]["inputSha256"])
        np.testing.assert_array_equal(np.load(folder / "a-logits.npy"), np.load(self.cache / "a-logits.npy")[:2])
        features = np.load(folder / "features.npy")
        np.testing.assert_allclose(np.linalg.norm(features, axis=1), np.sqrt(2), rtol=1e-6)
        before = ef.read(folder / "before.json")
        for path in [self.cache / "index.json", self.cache / "features.npy", ef.MODEL, ef.CORE, ef.PREPARE, Path(original["rows"][0]["path"])]:
            self.assertEqual(before["sources"][str(path.resolve())], ef.sha(path))
        self.assertEqual(originals, {p: ef.sha(p) for p in self.cache.iterdir()})

    def test_injected_runtime_failure_never_publishes_index(self):
        with self.assertRaisesRegex(RuntimeError, "Injected"):
            self.extract("bad-runtime", session=FakeSession(fail_at=2))
        self.assert_failure("bad-runtime")

    def test_changed_pixels_during_run_prevent_completion(self):
        path = Path(ef.read(self.cache / "index.json")["rows"][0]["path"])
        def change(calls):
            if calls == 2:
                Image.new("RGB", (11, 7), "white").save(path)
        with self.assertRaisesRegex(ValueError, "checksum mismatch"):
            self.extract("changed-image", session=FakeSession(callback=change))
        self.assert_failure("changed-image")

    def test_model_pin_rejects_changed_onnx_before_session(self):
        ef.MODEL.write_bytes(b"changed model")
        with patch.object(ef, "create_session") as create:
            with self.assertRaisesRegex(ValueError, "checksum mismatch"):
                ef.extract_cache(self.cache, self.output / "changed-model")
            create.assert_not_called()
        self.assert_failure("changed-model")

    def test_l2_validation_rejects_zero_nan_wrong_dtype_and_global_renormalization(self):
        proper = np.zeros((2, 1024), dtype=np.float32)
        proper[:, 0] = proper[:, 512] = 1
        self.assertEqual(ef.validate_embeddings(proper, 1024), 0)
        cases = [np.zeros_like(proper), proper / np.sqrt(np.float32(2)), proper.astype(np.float64)]
        nonfinite = proper.copy()
        nonfinite[0, 1] = np.nan
        cases.append(nonfinite)
        for values in cases:
            with self.subTest(dtype=values.dtype), self.assertRaises(ValueError):
                ef.validate_embeddings(values, 1024)

    def test_source_cache_rejects_duplicate_ids_array_corruption_and_failed_marker(self):
        self.alter_index(self.cache, lambda d: d["rows"][1].update(sampleId=d["rows"][0]["sampleId"]))
        with self.assertRaisesRegex(ValueError, "IDs/order"):
            ef.load_cache(self.cache)
        self.alter_index(self.cache, lambda d: d["rows"][1].update(sampleId="fixture-1"))
        with (self.cache / "a-logits.npy").open("ab") as stream:
            stream.write(b"tampered")
        with self.assertRaisesRegex(ValueError, "checksum mismatch"):
            ef.load_cache(self.cache)
        ef.write(self.cache / "failure.json", {"status": "failed"})
        with self.assertRaisesRegex(ValueError, "failed source"):
            ef.load_cache(self.cache)

    def test_full_and_concat_derivations_have_no_inference_and_correct_slices(self):
        folder, _, _ = self.extract()
        source = np.load(folder / "features.npy")
        with patch.object(ef, "create_session", side_effect=AssertionError("Derivation must not infer")):
            full = ef.derive_cache(folder, self.output / "full", "full")
            concat = ef.derive_cache(folder, self.output / "concat", "legacy-concat", self.cache)
        np.testing.assert_array_equal(np.load(self.output / "full/features.npy"), source[:, :512])
        joined = np.load(self.output / "concat/features.npy")
        np.testing.assert_array_equal(joined[:, :7680], np.load(self.cache / "features.npy"))
        np.testing.assert_array_equal(joined[:, 7680:], source)
        self.assertEqual(full["featureDimension"], 512)
        self.assertEqual(concat["featureDimension"], 8704)
        self.assertEqual(set(full["rows"][0]["encoderViews"]), {"full"})
        self.assertEqual(concat["featurePipeline"]["modelSha256"], {"legacyV15": ef.A_MODEL_SHA, "tinyclip": ef.MODEL_SHA})
        for name in ("full", "concat"):
            self.assertEqual(ef.read(self.output / name / "summary.json")["inferenceCalls"], 0)

    def test_same_dimensions_wrong_encoder_and_view_order_are_rejected(self):
        folder, index, _ = self.extract()
        original = copy.deepcopy(index)
        for mutate in (lambda d: d["featurePipeline"].update(modelSha256="e" * 64),
                       lambda d: d["featurePipeline"]["preprocessing"]["views"].reverse()):
            mutated = copy.deepcopy(original)
            mutate(mutated)
            (folder / "index.json").write_text(json.dumps(mutated))
            with self.assertRaisesRegex(ValueError, "exact TinyCLIP"):
                ef.require_tiny(ef.load_cache(folder))

    def test_legacy_concat_rejects_row_reordering_and_logit_mismatch(self):
        folder, index, _ = self.extract()
        index["rows"][0], index["rows"][1] = index["rows"][1], index["rows"][0]
        for i, row in enumerate(index["rows"]):
            row["index"] = i
        (folder / "index.json").write_text(json.dumps(index))
        with self.assertRaisesRegex(ValueError, "identity/order"):
            ef.derive_cache(folder, self.output / "reordered", "legacy-concat", self.cache)
        self.assert_failure("reordered")
        index["rows"][0], index["rows"][1] = index["rows"][1], index["rows"][0]
        for i, row in enumerate(index["rows"]):
            row["index"] = i
        logits = np.load(folder / "a-logits.npy")
        logits[0, 0] += 1
        np.save(folder / "a-logits.npy", logits)
        index["aLogitsSha256"] = ef.sha(folder / "a-logits.npy")
        (folder / "index.json").write_text(json.dumps(index))
        with self.assertRaisesRegex(ValueError, "A logits mismatch"):
            ef.derive_cache(folder, self.output / "bad-logits", "legacy-concat", self.cache)
        self.assert_failure("bad-logits")

    def test_derivation_requires_exact_prefix_count_or_explicit_limit(self):
        folder, _, _ = self.extract(limit=2)
        with self.assertRaisesRegex(ValueError, "row counts"):
            ef.derive_cache(folder, self.output / "length", "legacy-concat", self.cache)
        result = ef.derive_cache(folder, self.output / "prefix", "legacy-concat", self.cache, limit=2)
        self.assertEqual(len(result["rows"]), 2)

    def test_pipeline_is_data_independent_but_views_and_model_identity_are_distinct(self):
        folder, index, _ = self.extract()
        identity = json.dumps(index["featurePipeline"], sort_keys=True)
        self.assertNotIn(str(self.root), identity)
        self.assertNotIn("fixture-0", identity)
        self.assertNotIn(ef.read(self.cache / "index.json")["rows"][0]["sha256"], identity)
        self.assertNotEqual(index["featurePipeline"], ef.tiny_pipeline(("full",)))
        self.assertEqual(ef.read(folder / "before.json")["featurePipeline"], index["featurePipeline"])

    def test_output_cannot_escape_overwrite_or_follow_external_symlink(self):
        self.output.mkdir()
        existing = self.output / "existing"
        existing.mkdir()
        marker = existing / "keep"
        marker.write_text("preserve")
        with self.assertRaises(FileExistsError):
            ef.extract_cache(self.cache, existing)
        self.assertEqual(marker.read_text(), "preserve")
        self.assertFalse((existing / "failure.json").exists())
        for path in (self.root / "outside", self.output):
            with self.assertRaisesRegex(ValueError, "new directory below"):
                ef.extract_cache(self.cache, path)
        (self.output / "escape").symlink_to(self.root, target_is_directory=True)
        with self.assertRaisesRegex(ValueError, "new directory below"):
            ef.extract_cache(self.cache, self.output / "escape" / "new")

    def test_foreign_legacy_provenance_rejected_even_with_correct_dimension(self):
        before = ef.read(self.cache / "before.json")
        before["sources"].pop(str(ef.A_MODEL))
        (self.cache / "before.json").write_text(json.dumps(before))
        with patch.object(ef, "create_session") as create:
            with self.assertRaisesRegex(ValueError, "provenance mismatch"):
                ef.extract_cache(self.cache, self.output / "foreign")
            create.assert_not_called()
        self.assert_failure("foreign")


if __name__ == "__main__":
    unittest.main()
