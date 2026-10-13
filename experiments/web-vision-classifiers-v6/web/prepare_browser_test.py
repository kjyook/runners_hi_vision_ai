"""Fixture-only staging contracts; never run a model or read real test labels."""
from copy import deepcopy
import importlib.util
import json
from pathlib import Path
import shutil
import tempfile
import unittest

MODULE_PATH = Path(__file__).resolve().parents[1] / "prepare_browser.py"
spec = importlib.util.spec_from_file_location("v6_prepare_browser", MODULE_PATH)
prep = importlib.util.module_from_spec(spec)
spec.loader.exec_module(prep)


class PrepareTests(unittest.TestCase):
    def setUp(self):
        fixture_parent = prep.LOCAL / "web/preparation-fixtures"
        fixture_parent.mkdir(parents=True, exist_ok=True)
        self.temporary = tempfile.TemporaryDirectory(prefix="binding-", dir=fixture_parent)
        self.addCleanup(self.temporary.cleanup)
        self.local = Path(self.temporary.name).resolve()
        (self.local / "planning").mkdir()
        for name in ["adopted-protocol.md", "parity-criteria.json"]:
            shutil.copyfile(prep.LOCAL / "planning" / name, self.local / "planning" / name)
        self.protocol = prep.record(self.local / "planning/adopted-protocol.md")
        self.parity_ref = prep.record(self.local / "planning/parity-criteria.json")
        self.parity = json.loads(Path(self.parity_ref["path"]).read_text())
        self.trainval = self.save("trainval.json", {"fixture": "training identities only"})
        self.trainval_seal = self.save("trainval-seal.json", {"fixture": "training seal"})
        model_path = self.local / "fixture.onnx"
        model_path.write_bytes(b"fixture bytes, not an ONNX graph")
        self.model = {
            "modelId": "v6-H1-seed20261012", "inputKind": "image", "inputShape": [1, 3, 224, 224],
            "outputShape": [1, 4], "axes": prep.AXES, "inputName": "images", "outputName": "logits",
            "preprocess": {"views": [{"kind": "full"}]}, "abstention": None,
            "metadata": {"selectionSplit": "new v6 validation48 only", "slot": "H1-seed20261012"},
            "calibration": {"split": "validation", "selectionCohort": "new v6 validation48 only"},
            "thresholds": {axis: 0.5 for axis in prep.AXES}, "parity": self.parity,
            "onnx": prep.record(model_path),
        }
        self.selection = {
            "status": "FROZEN_BEFORE_HELDOUT_INFERENCE", "frozenAt": "2026-10-12T00:00:00+00:00",
            "heldoutInferencePerformed": False, "heldoutManifestRead": False,
            "protocol": self.protocol, "parityCriteria": self.parity_ref,
            "selectionSplit": "new v6 validation48 only", "selectedModelId": self.model["modelId"],
            "reportModelId": self.model["modelId"], "selectionAvailable": True, "reportOnly": False,
            "manifest": self.trainval, "trainvalSeal": self.trainval_seal,
        }
        self.rows = []
        for index in range(216):
            new = index < 96
            sample_id = f"v6-test-fixture-{index:03d}" if new else f"v5-test-fixture-{index:03d}" if index < 168 else f"v4-test-fixture-{index:03d}"
            image_path = self.local / f"{sample_id}.png"
            image_path.write_bytes(f"fixture image bytes {index}".encode())
            self.rows.append({
                "sampleId": sample_id, **prep.record(image_path), "humanReviewed": False,
                "split": "evaluation" if new else "external-synthetic",
                "evaluationRole": "test" if new else "diagnostic", "diagnosticKind": None if new else "prior-v5-test" if index < 168 else "prior-v4-test",
                "labels": {axis: "unknown" for axis in prep.AXES},
            })
        self.dataset_seal = {
            "protocolSha256": prep.PROTOCOL_SHA, "protocolPath": self.protocol["path"],
            "counts": {"test": 96, "diagnostic": 120}, "diagnosticCohortCounts": {"prior-v5-test": 72, "prior-v4-test": 48}, "realPhotos": 0,
            "modelOutputsUsedForLabels": False, "crossCohortIntersections": 0,
            # The real dataset builder emits path/SHA only, while fitting adds bytes.
            "sourceManifests": [{key: self.trainval[key] for key in ["path", "sha256"]}],
            "trainvalSeal": {key: self.trainval_seal[key] for key in ["path", "sha256"]},
        }
        self.reseal_selection()
        self.reseal_dataset()

    def save(self, name, value):
        path = self.local / name
        path.write_bytes(prep.json_bytes(value))
        return prep.record(path)

    def reseal_selection(self):
        self.selection["allModels"] = [deepcopy(self.model)]
        self.selection["reportModel"] = [deepcopy(self.model)]
        self.selection["modelManifest"] = self.save("export.json", {"models": [self.model]})
        selected = self.save("selection.json", self.selection)
        self.selection_seal_ref = self.save("selection-seal.json", {
            "sealedAt": "2026-10-12T00:00:01+00:00", "selection": selected,
            "heldoutManifestRead": False, "heldoutInferencePerformed": False,
        })

    def reseal_dataset(self):
        self.dataset_ref = self.save("evaluation.json", {
            "datasetId": "study-room-behavior-v6-evaluation-and-diagnostics", "axes": prep.AXES, "samples": self.rows,
        })
        self.dataset_seal.update(manifestPath=self.dataset_ref["path"], manifestSha256=self.dataset_ref["sha256"])
        self.dataset_seal_ref = self.save("dataset-seal.json", self.dataset_seal)

    def prepare(self, output="staging", selection_sha=None):
        return prep.prepare(self.selection_seal_ref["path"], selection_sha or self.selection_seal_ref["sha256"],
                            self.dataset_seal_ref["path"], self.dataset_seal_ref["sha256"],
                            self.dataset_ref["path"], self.dataset_ref["sha256"], self.local / output, self.local)

    def test_exact_weights_labels_thresholds_preserved_and_exclusive(self):
        result = self.prepare()
        self.assertEqual(result["status"], "prepared_without_inference")
        self.assertEqual(result["model"]["sha256"], self.model["onnx"]["sha256"])
        self.assertEqual(result["dataset"]["sha256"], self.dataset_ref["sha256"])
        model_manifest = json.loads((self.local / "staging/model-manifest.json").read_text())
        staged_model = model_manifest["models"][0]
        staged_model["onnx"]["path"] = self.model["onnx"]["path"]
        self.assertEqual(staged_model, self.model)
        plan = json.loads(Path(result["plan"]["path"]).read_text())
        self.assertEqual((plan["newTestPhotos"], plan["diagnosticPhotos"], plan["rowsPerProvider"]), (96, 120, 648))
        self.assertEqual([row["provider"] for row in plan["batches"]], ["wasm", "webgpu"])
        self.assertEqual([row["required"] for row in plan["batches"]], [True, True])
        with self.assertRaisesRegex(ValueError, "already exists"):
            self.prepare()

    def test_wrong_pin_or_post_seal_tamper_rejected_before_write(self):
        with self.assertRaisesRegex(ValueError, "SHA mismatch"):
            self.prepare(selection_sha="0" * 64)
        Path(self.model["onnx"]["path"]).write_bytes(b"changed graph")
        with self.assertRaisesRegex(ValueError, "SHA mismatch"):
            self.prepare()
        self.assertFalse((self.local / "staging").exists())

    def test_heldout_selection_and_other_fitting_data_rejected(self):
        self.selection["heldoutInferencePerformed"] = True
        self.reseal_selection()
        with self.assertRaisesRegex(ValueError, "before heldout access"):
            self.prepare()
        self.selection["heldoutInferencePerformed"] = False
        self.reseal_selection()
        self.dataset_seal["sourceManifests"] = []
        self.reseal_dataset()
        with self.assertRaisesRegex(ValueError, "unrelated to fitted data"):
            self.prepare()

    def test_reference_size_is_optional_but_wrong_sha_path_or_size_is_rejected(self):
        original = deepcopy(self.dataset_seal["trainvalSeal"])
        for changes in [{"sha256": "0" * 64}, {"path": str(self.local / "other.json")}, {"bytes": 1}]:
            self.dataset_seal["trainvalSeal"] = {**original, **changes}
            self.reseal_dataset()
            with self.assertRaisesRegex(ValueError, "unrelated to fitted data"):
                self.prepare()
        self.dataset_seal["trainvalSeal"] = original
        self.reseal_dataset()
        self.assertEqual(self.prepare()["status"], "prepared_without_inference")

    def test_real_cohort_duplicate_identity_and_image_tamper_rejected(self):
        self.rows[-1]["split"] = "external-human"
        self.reseal_dataset()
        with self.assertRaisesRegex(ValueError, "roles changed"):
            self.prepare()
        self.rows[-1]["split"] = "external-synthetic"
        self.rows[-1]["sampleId"] = self.rows[-2]["sampleId"]
        self.reseal_dataset()
        with self.assertRaisesRegex(ValueError, "Duplicate evaluation sampleId"):
            self.prepare()
        self.rows[-1]["sampleId"] = "v4-test-fixture-215"
        self.reseal_dataset()
        Path(self.rows[-1]["path"]).write_bytes(b"changed image")
        with self.assertRaisesRegex(ValueError, "SHA mismatch"):
            self.prepare()

    def test_diagnostic_family_count_change_is_rejected(self):
        self.rows[96]["diagnosticKind"] = "prior-v4-test"
        self.rows[96]["sampleId"] = "v4-test-fixture-096"
        self.reseal_dataset()
        with self.assertRaisesRegex(ValueError, "Diagnostic cohort counts"):
            self.prepare()

    def test_r2_original_provenance_is_preserved(self):
        self.model["metadata"]["slot"] = "R2"
        self.model["calibration"]["selectionCohort"] = "new v5 validation48 only; original v5 thresholds preserved"
        self.reseal_selection()
        self.assertEqual(self.prepare()["status"], "prepared_without_inference")

    def test_r0_original_provenance_and_report_only_are_preserved(self):
        self.model["metadata"]["slot"] = "R0"
        self.model["calibration"]["selectionCohort"] = "new v5 validation48 only; original v5 thresholds preserved"
        self.selection.update(selectedModelId=None, selectionAvailable=False, reportOnly=True)
        self.reseal_selection()
        result = self.prepare()
        plan = json.loads(Path(result["plan"]["path"]).read_text())
        self.assertTrue(plan["reportOnly"])
        self.assertFalse(plan["selectionAvailable"])
        staged = json.loads((self.local / "staging/model-manifest.json").read_text())
        self.assertEqual(staged["models"][0]["calibration"], self.model["calibration"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
