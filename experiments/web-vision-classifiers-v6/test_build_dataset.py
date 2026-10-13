"""Contract tests use tiny artificial pixel fixtures, not behavior evidence."""
import argparse
import copy
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

from PIL import Image, ImageDraw

SPEC = importlib.util.spec_from_file_location("v6_dataset_builder", Path(__file__).with_name("build_dataset.py"))
b = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(b)


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(b.json_bytes(value))
    return path


def labels(index=0):
    return dict(zip(b.AXES, ["yes", "yes" if index % 2 else "no", "yes" if index % 3 == 0 else "no",
                             "yes" if index % 4 == 0 else "no"]))


class DatasetContractTests(unittest.TestCase):
    def test_definitions_preserve_scenarios_views_and_theme_distribution(self):
        spec = importlib.util.spec_from_file_location("v6_definitions", Path(__file__).with_name("prepare_definitions.py"))
        definitions = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(definitions)
        boards = definitions.create_plan()
        self.assertEqual(boards, definitions.create_plan())
        self.assertEqual(len(boards), 20)
        for split in definitions.LAYOUT:
            chosen = [board for board in boards if board["split"] == split]
            self.assertEqual({board["themeIndex"] for board in chosen}, {0, 1, 2, 3})
            self.assertEqual(len({board["appearanceIndex"] for board in chosen}), len(chosen))
            for scenario in ["phone_eye_level", "phone_low", "phone_on_desk_touch", "resting_forehead_hand_down", "resting_on_arms_down", "resting_cheek_hand_upright", "looking_away_phone_idle"]:
                states = [cell["backgroundPaperBookState"] for board in chosen for cell in board["cells"]
                          if cell["scenario"] == scenario]
                self.assertEqual(states.count("open"), len(chosen) // 2)
                self.assertEqual(states.count("closed"), len(chosen) // 2)
            sides = [board["cameraSide"] for board in chosen if board["viewCategory"] == "offset"]
            self.assertEqual(sides.count("left"), len(sides) // 2)
            self.assertEqual(sides.count("right"), len(sides) // 2)
            for board in chosen:
                if board["viewCategory"] == "offset":
                    self.assertIn(board["cameraSide"].upper() + " side", board["prompt"])
                    self.assertNotIn("left or right", board["prompt"])
                for cell in board["cells"]:
                    if cell["scenario"].startswith("resting_") or cell["scenario"] == "looking_away_phone_idle":
                        self.assertIn(cell["backgroundPaperBookState"].upper() + " paper textbook", cell["instruction"])
                self.assertNotIn("Rest scenes have CLOSED books", board["prompt"])
        same_side = copy.deepcopy(boards)
        for board in same_side:
            if board["viewCategory"] == "offset":
                board["cameraSide"] = "left"
        with self.assertRaises(AssertionError):
            definitions.validate_plan(same_side)
        constant_theme = copy.deepcopy(boards)
        for board in constant_theme:
            if board["split"] == "train":
                board["themeIndex"] = 1
        with self.assertRaises(AssertionError):
            definitions.validate_plan(constant_theme)
        missing_scenario = copy.deepcopy(boards)
        missing_scenario[0]["cells"][0]["scenario"] = missing_scenario[0]["cells"][1]["scenario"]
        with self.assertRaises(AssertionError):
            definitions.validate_plan(missing_scenario)

    def test_crop_uses_returned_size_and_row_major_boundaries(self):
        self.assertEqual(b.cell_box(101, 107, 1), [2, 2, 31, 24])
        self.assertEqual(b.cell_box(101, 107, 12), [69, 82, 99, 105])
        with self.assertRaisesRegex(ValueError, "too small"):
            b.cell_box(9, 12, 1)

    def test_empty_seat_and_unknown_axis_contract(self):
        empty = dict(zip(b.AXES, ["no", "unknown", "no", "no"]))
        self.assertEqual(b.valid_labels(empty), empty)
        with self.assertRaisesRegex(ValueError, "Empty-seat"):
            b.valid_labels({**empty, "head_down": "no"})
        with self.assertRaisesRegex(ValueError, "four approved"):
            b.valid_labels({**labels(), "attention": "yes"})

    def test_encoded_differences_do_not_hide_identical_rgb(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            image = Image.new("RGB", (19, 17), (1, 2, 3))
            rows = []
            for index, compress in enumerate([0, 9]):
                path = root / f"{index}.png"
                image.save(path, compress_level=compress)
                rows.append({"sampleId": str(index), "path": str(path), "sha256": b.sha(path),
                             "groupId": f"g{index}", "labels": labels(index)})
            self.assertNotEqual(rows[0]["sha256"], rows[1]["sha256"])
            with self.assertRaisesRegex(ValueError, "decoded RGB"):
                b.check_cohorts({"train": rows[:1], "validation": rows[1:]})

    def test_distinct_pixels_do_not_permit_family_leakage(self):
        rows = [{"sampleId": str(i), "path": f"/{i}", "sha256": f"file{i}", "groupId": "same-family",
                 "sourceBoardSha256": f"board{i}", "labels": labels(i)} for i in range(2)]
        with self.assertRaisesRegex(ValueError, "Cross-cohort groupId"):
            b.check_cohorts({"train": rows[:1], "validation": rows[1:]}, {"0": "pixels0", "1": "pixels1"})

    def test_output_preflight_never_replaces_existing_or_writes_partial_prefix(self):
        with tempfile.TemporaryDirectory() as temp:
            first, exists = Path(temp) / "first", Path(temp) / "exists"
            exists.write_bytes(b"original")
            with self.assertRaisesRegex(ValueError, "already exists"):
                b.publish_exclusive({first: b"new", exists: b"overwrite"})
            self.assertFalse(first.exists())
            self.assertEqual(exists.read_bytes(), b"original")

    def test_two_inspections_are_reconciled_axis_by_axis_and_hash_checked(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            definitions = [{"boardId": "train-one", "cells": [{"index": i, "expectedLabels": labels(i)} for i in b.INDICES]}]
            base = {"train-one": {"inspectedCells": b.INDICES, "modelOutputsUsed": False, "boardSha256": "boardhash",
                                   "labelOverrides": {}, "notes": ["pixel evidence"] * 12}}
            first = write_json(root / "first.json", base)
            second_value = copy.deepcopy(base)
            second_value["train-one"]["labelOverrides"]["1"] = {"head_down": "no"}
            second = write_json(root / "second.json", second_value)
            final_value = copy.deepcopy(base)
            final_value["train-one"]["labelOverrides"]["1"] = {"head_down": "unknown"}
            final = write_json(root / "final.json", final_value)
            resolution = write_json(root / "resolution.json", {
                "modelOutputsUsed": False, "humanReviewed": False,
                "sourceInspections": [b.file_ref(first), b.file_ref(second)],
                "disagreements": [{"boardId": "train-one", "cellIndex": 1, "axis": "head_down", "resolved": "unknown"}],
            })
            _, result, _ = b.checked_inspections(definitions, final, b.sha(final), resolution, b.sha(resolution))
            self.assertEqual(result["train-one"]["labels"][0]["head_down"], "unknown")
            final_value["train-one"]["labelOverrides"]["1"]["head_down"] = "yes"
            write_json(final, final_value)
            with self.assertRaisesRegex(ValueError, "Resolution does not match"):
                b.checked_inspections(definitions, final, b.sha(final), resolution, b.sha(resolution))
            with self.assertRaisesRegex(ValueError, "SHA mismatch"):
                b.checked_inspections(definitions, final, "wronghash", resolution, b.sha(resolution))

    def test_explicit_verifier_cells_require_blindness_and_stage_membership(self):
        definitions = [{"boardId": "validation-one", "cells": [{"index": i, "expectedLabels": labels(i)} for i in b.INDICES]}]
        value = {"blindness": {"modelOutputsViewed": False}, "boards": [
            {"boardId": "validation-one", "sha256": "boardhash", "cells": [
                {"cellIndex": i, "labels": labels(i), "pixelEvidence": "observed"} for i in b.INDICES]}]}
        self.assertEqual(len(b.normalize_inspection(value, definitions)["validation-one"]["labels"]), 12)
        value["boards"][0]["boardId"] = "test-wrong-stage"
        with self.assertRaisesRegex(ValueError, "extra/duplicate"):
            b.normalize_inspection(value, definitions)
        value["blindness"]["modelOutputsViewed"] = True
        with self.assertRaisesRegex(ValueError, "no model-output"):
            b.normalize_inspection(value, definitions)

    def test_trainval_before_test_exists_then_independent_evaluation(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            local, board_dir = root / "dataset", root / "dataset/boards"
            board_dir.mkdir(parents=True)
            protocol = root / "protocol.md"
            protocol.write_text("fixture protocol; not an experiment result\n")
            definitions = []
            for split, total in [("train", 8), ("validation", 4), ("test", 8)]:
                for number in range(total):
                    bid = f"{split}-{number}"
                    prompt = root / f"{bid}.txt"
                    prompt.write_text(f"fixture {bid}")
                    definitions.append({"boardId": bid, "groupId": f"v6-family-{bid}", "split": split,
                                        "viewCategory": ["front", "offset", "scale"][number % 3], "columns": 3, "rows": 4,
                                        "promptPath": str(prompt), "promptSha256": b.sha(prompt), "cells": [
                                            {"index": i, "expectedLabels": labels(i), "scenario": f"scenario{i}"} for i in b.INDICES]})
            definitions_path = write_json(root / "definitions.json", definitions)
            old_rows = []
            for i in range(452):
                path = root / "old" / f"{i}.png"
                path.parent.mkdir(exist_ok=True)
                Image.new("RGB", (19, 17), (i % 256, i // 256, 30)).save(path)
                if i < 256:
                    sid, split, group = f"old-train-{i}", "train", f"old-train-group{i % 21}"
                elif i < 304:
                    sid, split, group = f"v5-val-{i}", "validation", f"v5-val-group{i % 4}"
                elif i < 376:
                    sid, split, group = f"v5-test-{i}", "evaluation", f"v5-test-group{i % 6}"
                elif i < 424:
                    sid, split, group = f"v4-test-{i}", "external-synthetic", f"v4-test-group{i % 6}"
                elif i < 448:
                    sid, split, group = f"v4-val-{i}", "validation", f"v4-val-group{i % 3}"
                else:
                    sid, split, group = f"real-{i}", "external-human", f"old-real-group{i}"
                row = {"sampleId": sid, "split": split, "groupId": group, "path": str(path),
                       "sha256": b.sha(path), "labels": labels(i), "humanReviewed": i >= 448,
                       "sourceBoardSha256": f"board-{group}", "preservedExtraMetadata": [i, "original"]}
                if 304 <= i < 376:
                    row["evaluationRole"] = "test"
                elif 376 <= i < 424:
                    row.update(evaluationRole="diagnostic", diagnosticKind="prior-v4-test",
                               originalV4Split="evaluation", originalV4EvaluationRole="test")
                old_rows.append(row)
            prior_trainval = write_json(root / "old-trainval.json", {"samples": old_rows[:304], "groupSources": []})
            prior_eval = write_json(root / "old-evaluation.json", {"samples": old_rows[304:424], "groupSources": []})
            historical = write_json(root / "historical.json", {"samples": old_rows[376:]})
            prior_seal = write_json(root / "old-trainval-seal.json", {
                "manifestSha256": b.sha(prior_trainval), "sourceManifests": [b.file_ref(historical)], "exclusionIdentitySource": b.file_ref(historical), "excludedIdentities": [
                    {**{key: row[key] for key in ["sampleId", "sha256", "groupId", "sourceBoardSha256"]},
                     "reason": "prior-v4-test48" if i < 424 else "prior-validation24" if i < 448 else "prior-real4"}
                    for i, row in enumerate(old_rows[376:], 376)]})

            def prepare_stage(mode):
                stage_definitions = [d for d in definitions if (d["split"] == "test") == (mode == "evaluation")]
                inspections, receipts = {}, []
                for board in stage_definitions:
                    bid = board["boardId"]
                    image = Image.new("RGB", (101, 107))
                    draw = ImageDraw.Draw(image)
                    for cell in board["cells"]:
                        row, col = divmod(cell["index"] - 1, 3)
                        global_id = definitions.index(board) * 12 + cell["index"]
                        draw.rectangle([col * 101 // 3, row * 107 // 4, (col + 1) * 101 // 3 - 1,
                                        (row + 1) * 107 // 4 - 1], fill=(global_id, 70, 90))
                    path = board_dir / f"{bid}.png"
                    image.save(path)
                    receipts.append({"boardId": bid, "source": str(path), "sha256": b.sha(path)})
                    inspections[bid] = {"inspectedCells": b.INDICES, "modelOutputsUsed": False,
                                        "boardSha256": b.sha(path), "labelOverrides": {}, "notes": ["fixture observed pixels"] * 12}
                first = write_json(root / f"{mode}-first.json", inspections)
                second_value = copy.deepcopy(inspections)
                for value in second_value.values():
                    value["observer"] = "separate fixture observation"
                second = write_json(root / f"{mode}-second.json", second_value)
                final = write_json(root / f"{mode}-final.json", inspections)
                resolution = write_json(root / f"{mode}-resolution.json", {"modelOutputsUsed": False,
                    "humanReviewed": False, "sourceInspections": [b.file_ref(first), b.file_ref(second)], "disagreements": []})
                receipt_path = write_json(root / f"{mode}-receipts.json", receipts)
                return argparse.Namespace(mode=mode, protocol=protocol, protocol_sha256=b.sha(protocol),
                    definitions=definitions_path, definitions_sha256=b.sha(definitions_path), board_dir=board_dir,
                    inspection=final, inspection_sha256=b.sha(final), resolution=resolution,
                    resolution_sha256=b.sha(resolution), generation_receipt=[(receipt_path, b.sha(receipt_path))])

            with mock.patch.multiple(b, LOCAL=local, PRIOR_TRAINVAL=prior_trainval, PRIOR_TRAINVAL_SHA=b.sha(prior_trainval),
                                     PRIOR_EVALUATION=prior_eval, PRIOR_EVALUATION_SHA=b.sha(prior_eval),
                                     PRIOR_TRAINVAL_SEAL=prior_seal, PRIOR_TRAINVAL_SEAL_SHA=b.sha(prior_seal)):
                trainval_args = prepare_stage("trainval")
                self.assertFalse((board_dir / "test-0.png").exists())
                result = b.build(trainval_args)
                self.assertEqual(result["counts"], {"train": 352, "validation": 48})
                manifest = json.loads((local / "trainval-manifest.json").read_text())
                self.assertEqual(manifest["samples"][:256], old_rows[:256])
                self.assertNotIn("test", {row["split"] for row in manifest["samples"]})
                self.assertFalse((board_dir / "test-0.png").exists())
                seal = json.loads((local / "trainval-seal.json").read_text())
                self.assertEqual(len(seal["excludedIdentities"]), 196)
                self.assertTrue(all("labels" not in row for row in seal["excludedIdentities"]))
                self.assertTrue(all(len(row["decodedRgbSha256"]) == 64 for row in seal["excludedIdentities"]))
                self.assertEqual(seal["excludedDecodedRgbChecked"], 196)
                self.assertEqual(len(seal["forbiddenGroupIds"]), 8)
                manifest_sha = b.sha(local / "trainval-manifest.json")
                with self.assertRaisesRegex(ValueError, "already exists"):
                    b.build(trainval_args)
                self.assertEqual(b.sha(local / "trainval-manifest.json"), manifest_sha)
                result = b.build(prepare_stage("evaluation"))
                self.assertEqual(result["counts"], {"test": 96, "diagnostic": 120})
                evaluation = json.loads((local / "evaluation-and-diagnostics.json").read_text())
                self.assertEqual(len(evaluation["samples"]), 216)
                self.assertTrue(all(row["humanReviewed"] is False for row in evaluation["samples"]))
                self.assertEqual([row["labels"] for row in evaluation["samples"][96:]], [row["labels"] for row in old_rows[304:424]])
                final_seal = json.loads((local / "dataset-seal.json").read_text())
                self.assertEqual(final_seal["leakageAudit"]["uniquePhotos"], 616)
                self.assertEqual(b.sha(local / "trainval-manifest.json"), manifest_sha)


if __name__ == "__main__":
    unittest.main()
