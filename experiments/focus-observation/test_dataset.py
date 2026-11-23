"""Boundary tests for provenance and development-only split isolation."""

import json
from pathlib import Path
import tempfile
import unittest

from PIL import Image

from dataset import (
    AuditError, audit_board_crop, audit_image, audit_partitions, connected_components,
    development_partitions, file_sha, load_sources, manifest_sample, rgb_sha,
    write_immutable_json_bundle,
)


def row(sample_id, **extra):
    return {"sampleId": sample_id, "sha256": "sha-" + sample_id,
            "decodedRgbSha256": "rgb-" + sample_id, **extra}


class DatasetBoundaryTests(unittest.TestCase):
    def test_transitive_board_group_original_and_decoded_identity(self):
        rows = [row("a", groupId="family-1", boardSha256="board-1"),
                row("b", groupId="family-1", boardSha256="board-2"),
                row("c", sourceBoardSha256="board-2"),
                row("d", parentSampleId="c"),
                row("e", decodedRgbSha256="rgb-d"), row("f")]
        self.assertEqual([[r["sampleId"] for r in g] for g in connected_components(rows)],
                         [["a", "b", "c", "d", "e"], ["f"]])
        assignments = development_partitions(rows)
        audit_partitions(rows, assignments)
        self.assertEqual(len({assignments[r["sampleId"]][0] for r in rows[:5]}), 1)

    def test_partition_order_invariant_and_no_final_test_reuse(self):
        rows = [row(f"image-{n:03}", groupId=f"group-{n//4}", split="test") for n in range(120)]
        a = development_partitions(rows, "fixed")
        self.assertEqual(a, development_partitions(list(reversed(rows)), "fixed"))
        self.assertEqual(set(v[0] for v in a.values()), {"train", "model-selection", "calibration"})
        audit_partitions(rows, a)
        bad = dict(a)
        bad[rows[0]["sampleId"]] = ("sealed-test", "x")
        with self.assertRaisesRegex(AuditError, "final test"):
            audit_partitions(rows, bad)

    def test_partition_audit_detects_shared_board_leak(self):
        rows = [row("a", boardSha256="shared"), row("b", sourceBoardSha256="shared")]
        with self.assertRaisesRegex(AuditError, "Split leakage"):
            audit_partitions(rows, {"a": ("train", "a"), "b": ("calibration", "b")})

    def test_source_image_file_hash_links_and_survives_inventory_export(self):
        source = row("a")
        derivative = row("b", path="/tmp/focus-derivative.png", sourceImageSha256=source["sha256"])
        self.assertEqual(connected_components([source, derivative]), [[source, derivative]])
        exported = manifest_sample(derivative, ("train", "component"), None)
        self.assertEqual(exported["sourceImageSha256"], source["sha256"])
        self.assertEqual(list(exported)[:8], [
            "sampleId", "path", "sha256", "decodedRgbSha256", "split", "componentId", "groupId", "boardSha256",
        ])
        self.assertEqual(list(exported)[-1], "sourceImageSha256")
        self.assertEqual(connected_components([source, exported]), [[source, exported]])

    def test_existing_labels_cannot_become_focus_ground_truth(self):
        source = row("a", path="/tmp/focus-test.png", split="test",
                     labels={"reading_or_writing": "yes"}, humanReviewed=True)
        transformed = manifest_sample(source, ("train", "component"), None)
        self.assertEqual(transformed["existingLabels"], source["labels"])
        self.assertIsNone(transformed["focusLabels"]["study_visual_support"])
        self.assertFalse(transformed["eligibleForFocusTraining"])
        self.assertFalse(transformed["humanReviewed"])
        self.assertTrue(transformed["exposure"]["legacyHumanReviewed"])
        self.assertEqual(transformed["exposure"]["v15Split"], "test")
        self.assertFalse(transformed["exposure"]["eligibleForIndependentFinalTest"])

    def test_file_and_pixel_tampering_are_detected(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "sample.png"
            image = Image.new("RGB", (8, 8), (20, 30, 40))
            image.save(path)
            source = row("a", path=str(path), sha256=file_sha(path), decodedRgbSha256=rgb_sha(image))
            self.assertEqual(audit_image(source)["size"], [8, 8])
            with self.assertRaisesRegex(AuditError, "File SHA mismatch"):
                audit_image({**source, "sha256": "bad"})
            with self.assertRaisesRegex(AuditError, "Decoded RGB SHA mismatch"):
                audit_image({**source, "decodedRgbSha256": "bad"})

    def test_duplicate_ids_across_manifests_fail(self):
        with tempfile.TemporaryDirectory() as directory:
            paths = [Path(directory) / name for name in ("a.json", "b.json")]
            for path in paths:
                path.write_text(json.dumps({"samples": [row("same")]}))
            with self.assertRaisesRegex(AuditError, "duplicate sample ID"):
                load_sources(paths)

    def test_source_board_crop_must_match_sample_pixels(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "board.png"
            board = Image.new("RGB", (16, 16), (10, 20, 30))
            board.save(path)
            source = row("a", boardSha256=file_sha(path), extractionBox=[0, 0, 8, 8],
                         decodedRgbSha256=rgb_sha(board.crop((0, 0, 8, 8))))
            index = {source["boardSha256"]: [str(path)]}
            self.assertEqual(audit_board_crop(source, index), str(path))
            with self.assertRaisesRegex(AuditError, "Board crop differs"):
                audit_board_crop({**source, "decodedRgbSha256": "bad"}, index)

    def test_existing_partition_is_not_silently_overwritten(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory)
            documents = {"manifest.json": {"seed": "fixed", "split": "train"}}
            write_immutable_json_bundle(output, documents)
            original = (output / "manifest.json").read_bytes()
            write_immutable_json_bundle(output, documents)
            with self.assertRaisesRegex(AuditError, "new output/version"):
                write_immutable_json_bundle(output, {"manifest.json": {"seed": "changed"}})
            self.assertEqual((output / "manifest.json").read_bytes(), original)


if __name__ == "__main__":
    unittest.main()
