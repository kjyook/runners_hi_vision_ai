"""Freeze inspected v6 data in separate train/validation and held-out stages.

The trainval stage never opens a new test PNG, test inspection, or new
evaluation manifest. Old evaluation metadata only supplies label-free excluded
identities. Each invocation requires the caller's hashes for final inspection,
resolution, and generation receipts. Existing files are never overwritten.
"""
from __future__ import annotations

import argparse
import collections
import copy
import datetime
import hashlib
import io
import json
from pathlib import Path

from PIL import Image


ROOT = Path(__file__).resolve().parents[2]
LOCAL = ROOT / ".local/vision-classifiers-v6/dataset"
PRIOR_TRAINVAL = ROOT / ".local/vision-classifiers-v5/dataset/trainval-manifest.json"
PRIOR_TRAINVAL_SHA = "1ad117f509db0a57e246ec17f8b4094a98efd306205472b9a320f1d7444386be"
PRIOR_TRAINVAL_SEAL = ROOT / ".local/vision-classifiers-v5/dataset/trainval-seal.json"
PRIOR_TRAINVAL_SEAL_SHA = "e7c2080c9028b4a23e1711b849fb2800d3f99d4984b028ae3fe5976a92afe28f"
PRIOR_EVALUATION = ROOT / ".local/vision-classifiers-v5/dataset/evaluation-and-diagnostics.json"
PRIOR_EVALUATION_SHA = "3b491ef4205736a100f93c0b52f9341ba331b0427a3dfdd3ce935b1a7a186a90"
AXES = ["person_visible", "head_down", "phone_interaction", "reading_or_writing"]
LABELS = {"yes", "no", "unknown"}
INDICES = list(range(1, 13))


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def file_ref(path):
    return {"path": str(Path(path).resolve()), "sha256": sha(path)}


def read_pinned(path, expected):
    require(sha(path) == expected, f"SHA mismatch: {path}")
    return json.loads(Path(path).read_text(encoding="utf-8"))


def json_bytes(value):
    return (json.dumps(value, ensure_ascii=False, indent=2) + "\n").encode("utf-8")


def valid_labels(labels):
    require(set(labels) == set(AXES), "Exactly the four approved axes are required")
    require(all(value in LABELS for value in labels.values()), "Invalid axis label")
    if labels["person_visible"] == "no":
        require(labels == dict(zip(AXES, ["no", "unknown", "no", "no"])),
                "Empty-seat labels must preserve the approved contract")
    return labels


def cell_box(width, height, index, columns=3, rows=4, margin=2):
    require(columns == 3 and rows == 4 and index in INDICES, "Expected a 3 by 4 board")
    row, column = divmod(index - 1, columns)
    box = [column * width // columns + margin, row * height // rows + margin,
           (column + 1) * width // columns - margin, (row + 1) * height // rows - margin]
    require(box[2] > box[0] and box[3] > box[1], "Board is too small for crop margins")
    return box


def rgb_digest(image):
    image = image.convert("RGB")
    shape = f"RGB:{image.width}x{image.height}:".encode("ascii")
    return hashlib.sha256(shape + image.tobytes()).hexdigest()


def validate_definitions(definitions):
    require(len(definitions) == 20, "Expected 20 predefined boards")
    require(collections.Counter(board["split"] for board in definitions)
            == {"train": 8, "validation": 4, "test": 8}, "Unexpected board split counts")
    for key in ["boardId", "groupId"]:
        require(len({board[key] for board in definitions}) == 20, f"Duplicate definition {key}")
    for board in definitions:
        require(board["columns"] == 3 and board["rows"] == 4, "Expected a 3 by 4 grid")
        require([cell["index"] for cell in board["cells"]] == INDICES, "Wrong cell order")
        require(board["viewCategory"] in {"front", "offset", "scale"}, "Unknown view category")
        for cell in board["cells"]:
            valid_labels(cell["expectedLabels"])


def normalize_inspection(value, definitions):
    """Read both the parent board-map and verifier explicit-cell source formats."""
    expected = {board["boardId"]: board for board in definitions}
    normalized = {}
    if "boards" in value:
        require(value.get("blindness", {}).get("modelOutputsViewed") is False,
                "Independent inspection must declare no model-output access")
        for board in value["boards"]:
            bid = board["boardId"]
            require(bid in expected and bid not in normalized, "Inspection has an extra/duplicate board")
            cells = board["cells"]
            require([cell["cellIndex"] for cell in cells] == INDICES, "Incomplete source inspection")
            normalized[bid] = {
                "sha256": board["sha256"],
                "labels": [valid_labels(dict(cell["labels"])) for cell in cells],
            }
    else:
        require(set(value) == set(expected), "Inspection contains wrong stage boards")
        for bid, board in expected.items():
            audit = value[bid]
            require(audit["modelOutputsUsed"] is False, "Inspection used model outputs")
            require(audit["inspectedCells"] == INDICES, "Incomplete source inspection")
            overrides = audit["labelOverrides"]
            require(set(overrides) <= {str(i) for i in INDICES}, "Invalid override cell")
            labels = []
            for cell in board["cells"]:
                override = overrides.get(str(cell["index"]), {})
                require(set(override) <= set(AXES), "Unknown override axis")
                labels.append(valid_labels({**cell["expectedLabels"], **override}))
            normalized[bid] = {"sha256": audit["boardSha256"], "labels": labels}
    require(set(normalized) == set(expected), "Incomplete inspection board set")
    return normalized


def checked_inspections(definitions, inspection_path, inspection_sha, resolution_path, resolution_sha):
    final = read_pinned(inspection_path, inspection_sha)
    resolution = read_pinned(resolution_path, resolution_sha)
    require(resolution.get("modelOutputsUsed") is False, "Resolution used model predictions")
    require(resolution.get("humanReviewed") is False, "Agent labels must not claim human review")
    refs = resolution["sourceInspections"]
    require(len(refs) == 2 and len({str(Path(ref["path"]).resolve()) for ref in refs}) == 2,
            "Two separately recorded source inspections are required")
    require(len({ref["sha256"] for ref in refs}) == 2, "Source inspections must not be byte-identical copies")
    first, second = [normalize_inspection(read_pinned(ref["path"], ref["sha256"]), definitions) for ref in refs]
    final_labels = normalize_inspection(final, definitions)
    disagreements = []
    for board in definitions:
        bid = board["boardId"]
        require(first[bid]["sha256"] == second[bid]["sha256"] == final_labels[bid]["sha256"],
                f"Inspection board hash disagreement: {bid}")
        audit = final[bid]
        require(len(audit["notes"]) == 12 and all(isinstance(note, str) and note for note in audit["notes"]),
                "Final inspection requires pixel notes for every cell")
        for i in range(12):
            for axis in AXES:
                a, b = first[bid]["labels"][i][axis], second[bid]["labels"][i][axis]
                expected = a if a == b else "unknown"
                require(final_labels[bid]["labels"][i][axis] == expected,
                        f"Resolution does not match independent observations: {bid}/{i + 1}/{axis}")
                if a != b:
                    disagreements.append((bid, i + 1, axis))
    reported = [(d["boardId"], d["cellIndex"], d["axis"]) for d in resolution["disagreements"]]
    require(len(reported) == len(set(reported)) and set(reported) == set(disagreements),
            "Resolution disagreement list is incomplete or duplicated")
    require(all(d.get("resolved") == "unknown" for d in resolution["disagreements"]),
            "Every disagreement must resolve to unknown")
    return final, final_labels, {"inspection": file_ref(inspection_path), "resolution": file_ref(resolution_path),
                                "sourceInspections": refs, "disagreementAxes": len(disagreements)}


def checked_receipts(receipt_args, definitions):
    expected = {board["boardId"] for board in definitions}
    receipts, refs = {}, []
    for path, expected_sha in receipt_args:
        value = read_pinned(path, expected_sha)
        require(isinstance(value, list), "Generation receipts must be a list")
        refs.append(file_ref(path))
        for row in value:
            bid = row["boardId"]
            require(bid in expected and bid not in receipts, "Receipt contains extra/duplicate stage board")
            require(sha(row["source"]) == row["sha256"], f"Generated source changed: {bid}")
            receipts[bid] = row
    require(set(receipts) == expected, "Missing generation receipts")
    return receipts, refs


def extract_rows(definitions, final, labels, receipts, created, board_dir):
    samples, groups, pending, rgb = [], [], {}, {}
    for board in definitions:
        bid = board["boardId"]
        path = board_dir / f"{bid}.png"
        board_sha = sha(path)
        require(board_sha == labels[bid]["sha256"] == receipts[bid]["sha256"],
                f"Board/source/inspection hash mismatch: {bid}")
        require(sha(board["promptPath"]) == board["promptSha256"], f"Prompt changed: {bid}")
        with Image.open(path) as source:
            image = source.convert("RGB")
        width, height = image.size
        groups.append({**board, "path": str(path), "sha256": board_sha, "nativeSize": [width, height]})
        for cell in board["cells"]:
            index = cell["index"]
            box = cell_box(width, height, index, board["columns"], board["rows"])
            sample_id = f"v6-{bid}-{index:02d}"
            output = LOCAL / "samples" / f"{sample_id}.png"
            cropped = image.crop(box)
            buffer = io.BytesIO()
            cropped.save(buffer, format="PNG")
            data = buffer.getvalue()
            # Lossless encoding is checked before publication; the box is retained.
            with Image.open(io.BytesIO(data)) as saved:
                require(saved.convert("RGB").tobytes() == cropped.tobytes(), "PNG crop changed decoded pixels")
            pending[output] = data
            rgb[sample_id] = rgb_digest(cropped)
            row = {
                "sampleId": sample_id, "split": "evaluation" if board["split"] == "test" else board["split"],
                "groupId": board["groupId"], "viewCategory": board["viewCategory"],
                "path": str(output), "sha256": hashlib.sha256(data).hexdigest(), "bytes": len(data),
                "labels": labels[bid]["labels"][index - 1], "labelSource": "synthetic-two-agent-pixel-inspection",
                "humanReviewed": False, "sourceBoardSha256": board_sha, "extractionBox": box,
                "nativeSize": list(cropped.size), "scenario": cell["scenario"],
                "inspectionNotes": final[bid]["notes"][index - 1], "labelFrozenAt": created,
            }
            if board["split"] == "test":
                row["evaluationRole"] = "test"
            samples.append(row)
    return samples, groups, pending, rgb


def check_cohorts(cohorts, pending_rgb=None):
    """Reject byte/RGB copies globally and family leakage across split boundaries."""
    rgb = dict(pending_rgb or {})
    all_rows = [row for rows in cohorts.values() for row in rows]
    for key in ["sampleId", "path", "sha256"]:
        require(len({row[key] for row in all_rows}) == len(all_rows), f"Duplicate {key}")
    for row in all_rows:
        valid_labels(row["labels"])
        if row["sampleId"] not in rgb:
            require(sha(row["path"]) == row["sha256"], f"Source sample changed: {row['sampleId']}")
            with Image.open(row["path"]) as image:
                rgb[row["sampleId"]] = rgb_digest(image)
    require(len(set(rgb.values())) == len(all_rows), "Duplicate decoded RGB pixels")
    names = list(cohorts)
    for i, name in enumerate(names):
        for other in names[i + 1:]:
            for key in ["groupId", "sourceBoardSha256"]:
                left = {row[key] for row in cohorts[name] if row.get(key)}
                right = {row[key] for row in cohorts[other] if row.get(key)}
                require(not left.intersection(right), f"Cross-cohort {key}: {name}/{other}")
    return {"crossCohortIntersections": 0, "uniquePhotos": len(all_rows),
            "checkedKeys": ["sampleId", "path", "sha256", "decodedRGB", "groupId", "sourceBoardSha256"]}


def counts(rows):
    return {axis: dict(collections.Counter(row["labels"][axis] for row in rows)) for axis in AXES}


def coverage(rows):
    result = {}
    for view in ["front", "offset", "scale"]:
        selected = [row for row in rows if row.get("viewCategory") == view]
        result[view] = {"photos": len(selected), "axisLabels": counts(selected)}
    return result


def preserve_training(prior):
    require(len(prior["samples"]) == 304, "Expected prior train256 plus validation48")
    selected = [copy.deepcopy(row) for row in prior["samples"] if row["split"] == "train"]
    require(len(selected) == 256 and len({row["groupId"] for row in selected}) == 21,
            "Prior training cohort is not 256 photos in 21 families")
    return selected


def preserve_diagnostics(prior):
    selected = prior["samples"]
    require(len(selected) == 120 and len({row["groupId"] for row in selected}) == 12,
            "Expected exposed v5 synthetic test72 and v4 synthetic test48")
    rows = []
    for source in selected:
        require(source["humanReviewed"] is False, "Diagnostics must be synthetic photos")
        row = copy.deepcopy(source)
        if source["sampleId"].startswith("v5-test-"):
            require(source["split"] == "evaluation" and source["evaluationRole"] == "test",
                    "Previous v5 test role changed")
            row.update(originalV5Split=source["split"], originalV5EvaluationRole=source["evaluationRole"],
                       split="external-synthetic", evaluationRole="diagnostic", diagnosticKind="prior-v5-test")
        else:
            require(source["sampleId"].startswith("v4-test-")
                    and source["split"] == "external-synthetic"
                    and source["evaluationRole"] == "diagnostic"
                    and source["diagnosticKind"] == "prior-v4-test", "Previous v4 diagnostic role changed")
        require(all(row[key] == source[key] for key in ["sampleId", "path", "sha256", "labels"]),
                "Prior diagnostic identity or labels changed")
        rows.append(row)
    require(collections.Counter(row["diagnosticKind"] for row in rows)
            == {"prior-v5-test": 72, "prior-v4-test": 48}, "Wrong historical diagnostic counts")
    return rows


def excluded_identities(prior_trainval, prior_evaluation, prior_seal):
    """Carry forward old exclusions and add only identity metadata for v5 holdouts."""
    require(prior_seal["manifestSha256"] == PRIOR_TRAINVAL_SHA, "Prior trainval seal mismatch")
    inherited = prior_seal["excludedIdentities"]
    require(len(inherited) == 76 and all("labels" not in row for row in inherited),
            "Expected 76 prior label-free exclusions")
    prior_validation = [row for row in prior_trainval["samples"] if row["split"] == "validation"]
    prior_test = [row for row in prior_evaluation["samples"] if row.get("evaluationRole") == "test"]
    require((len(prior_validation), len(prior_test)) == (48, 72),
            "Old exclusion cohorts changed")
    result = copy.deepcopy(inherited)
    for name, rows in [("prior-v5-validation48", prior_validation), ("prior-v5-test72", prior_test)]:
        for row in rows:
            result.append({**{key: row.get(key) for key in ["sampleId", "sha256", "groupId", "sourceBoardSha256"]},
                           "reason": name})
    require(len({row["sampleId"] for row in result}) == 196, "Duplicate historical exclusions")
    by_id = {row["sampleId"]: row for row in result}
    for row in prior_evaluation["samples"]:
        require(row["sampleId"] in by_id and all(row.get(key) == by_id[row["sampleId"]].get(key)
                for key in ["sha256", "groupId", "sourceBoardSha256"]),
                "Historical diagnostic exclusion identity changed")
    # Builder checks historical pixels only for equality; fit receives hashes, never paths or labels.
    sources = [prior_trainval, prior_evaluation]
    for ref in [*prior_seal["sourceManifests"], prior_seal["exclusionIdentitySource"]]:
        sources.append(read_pinned(ref["path"], ref["sha256"]))
    source_rows = {row["sampleId"]: row for source in sources for row in source["samples"]}
    for row in result:
        source = source_rows.get(row["sampleId"])
        require(source is not None and source["sha256"] == row["sha256"], "Missing historical RGB identity source")
        require(sha(source["path"]) == row["sha256"], "Historical exclusion image changed")
        with Image.open(source["path"]) as image:
            row["decodedRgbSha256"] = rgb_digest(image)
    return result


def publish_exclusive(files):
    """Validate every destination before writing and never replace any existing file."""
    require(not any(path.exists() for path in files), "Output already exists; immutable build cannot be repeated")
    for path, data in files.items():
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.open("xb") as stream:
            stream.write(data)


def build(args):
    require(sha(args.protocol) == args.protocol_sha256, "Adopted protocol changed")
    definitions_path = args.definitions
    definitions = read_pinned(definitions_path, args.definitions_sha256)
    validate_definitions(definitions)
    wanted = {"train", "validation"} if args.mode == "trainval" else {"test"}
    selected_definitions = [board for board in definitions if board["split"] in wanted]
    final, inspected, inspection_refs = checked_inspections(
        selected_definitions, args.inspection, args.inspection_sha256, args.resolution, args.resolution_sha256)
    receipts, receipt_refs = checked_receipts(args.generation_receipt, selected_definitions)
    created = datetime.datetime.now(datetime.timezone.utc).isoformat()
    new_rows, groups, pending, rgb = extract_rows(selected_definitions, final, inspected, receipts, created, args.board_dir)
    provenance = {
        "createdAt": created, "protocolPath": str(args.protocol.resolve()), "protocolSha256": args.protocol_sha256,
        "definitions": file_ref(definitions_path), "selectedBoardIds": [board["boardId"] for board in selected_definitions],
        "builder": file_ref(Path(__file__)), "generationReceipts": receipt_refs, **inspection_refs,
        "modelOutputsUsedForLabels": False,
    }
    limitations = [
        "New photos are fictional-adult synthetic board crops; a generation family has correlated samples.",
        "Labels are model-output-blind two-agent pixel observations, not human-reviewed labels.",
        "Generation intent was known to inspectors; any axis disagreement remains unknown.",
        "View categories are requested generation groupings, not calibrated camera angles or verified session independence.",
    ]
    manifest = {"schemaVersion": 1, "createdAt": created, "axes": AXES, "referenceLimitations": limitations}
    if args.mode == "trainval":
        # Old evaluation is read only to emit exclusions, never as fit rows or labels.
        # No new test PNG, inspection, or test manifest is read by this branch.
        prior = read_pinned(PRIOR_TRAINVAL, PRIOR_TRAINVAL_SHA)
        prior_seal = read_pinned(PRIOR_TRAINVAL_SEAL, PRIOR_TRAINVAL_SEAL_SHA)
        prior_evaluation = read_pinned(PRIOR_EVALUATION, PRIOR_EVALUATION_SHA)
        excluded = excluded_identities(prior, prior_evaluation, prior_seal)
        old_train = preserve_training(prior)
        train = old_train + [row for row in new_rows if row["split"] == "train"]
        validation = [row for row in new_rows if row["split"] == "validation"]
        require(len(train) == 352 and len(validation) == 48, "Wrong v6 fit cohort counts")
        for key in ["sampleId", "sha256", "groupId", "sourceBoardSha256"]:
            require(not {row[key] for row in excluded if row.get(key)}.intersection(
                row[key] for row in train + validation if row.get(key)), f"Fit overlaps excluded {key}")
        leakage = check_cohorts({"train": train, "validation": validation}, rgb)
        fit_rgb = dict(rgb)
        for row in train + validation:
            if row["sampleId"] not in fit_rgb:
                with Image.open(row["path"]) as image:
                    fit_rgb[row["sampleId"]] = rgb_digest(image)
        require(not set(fit_rgb.values()).intersection(row["decodedRgbSha256"] for row in excluded),
                "Fit decoded RGB overlaps historical excluded pixels")
        groups = [copy.deepcopy(group) for group in prior["groupSources"] if group.get("split") == "train"] + groups
        manifest.update(datasetId="study-room-behavior-v6-trainval", groupSources=groups, samples=train + validation)
        manifest["referenceLimitations"].append("Only prior train256 are reused verbatim; all old validation and test photos remain excluded.")
        manifest_path = LOCAL / "trainval-manifest.json"
        seal_path = LOCAL / "trainval-seal.json"
        seal = {**provenance, "sourceManifests": [file_ref(PRIOR_TRAINVAL)],
                "priorExclusionSeal": file_ref(PRIOR_TRAINVAL_SEAL),
                "exclusionIdentitySource": file_ref(PRIOR_EVALUATION), "excludedIdentities": excluded,
                "forbiddenGroupIds": [board["groupId"] for board in definitions if board["split"] == "test"],
                "counts": {"train": 352, "validation": 48}, "oldTrainPhotos": 256,
                "newTrainPhotos": 96, "newValidationPhotos": 48,
                "oldTrainRowsPreserved": train[:256] == [row for row in prior["samples"] if row["split"] == "train"],
                "labelsPreserved": True, "oldValidationExcluded": True, "noNewEvaluationAccess": True,
                "previousEvaluationAccess": "identity metadata and decoded-RGB hashes only; labels and excluded paths not included in fit artifacts",
                "exclusionRgbIdentitySources": [*prior_seal["sourceManifests"], prior_seal["exclusionIdentitySource"]],
                "excludedDecodedRgbChecked": 196,
                "trainValidationIntersections": 0, "leakageAudit": leakage,
                "labelCounts": {"train": counts(train), "validation": counts(validation)},
                "newCoverage": {split: coverage([row for row in new_rows if row["split"] == split]) for split in wanted}}
    else:
        trainval_path, trainval_seal_path = LOCAL / "trainval-manifest.json", LOCAL / "trainval-seal.json"
        trainval_seal = json.loads(trainval_seal_path.read_text(encoding="utf-8"))
        require(trainval_seal["protocolSha256"] == args.protocol_sha256, "Trainval has a different protocol")
        require(Path(trainval_seal["manifestPath"]) == trainval_path, "Trainval seal points elsewhere")
        trainval = read_pinned(trainval_path, trainval_seal["manifestSha256"])
        prior = read_pinned(PRIOR_EVALUATION, PRIOR_EVALUATION_SHA)
        diagnostics = preserve_diagnostics(prior)
        require(len(new_rows) == 96, "Expected 96 untouched new test photos")
        cohorts = {split: [row for row in trainval["samples"] if row["split"] == split] for split in ["train", "validation"]}
        require(len(cohorts["train"]) == 352 and len(cohorts["validation"]) == 48, "Unexpected sealed fit counts")
        diagnostic_cohorts = {kind: [row for row in diagnostics if row["diagnosticKind"] == kind]
                              for kind in ["prior-v5-test", "prior-v4-test"]}
        leakage = check_cohorts({**cohorts, "test": new_rows, **diagnostic_cohorts}, rgb)
        manifest.update(datasetId="study-room-behavior-v6-evaluation-and-diagnostics",
                        groupSources=groups + copy.deepcopy(prior["groupSources"]), samples=new_rows + diagnostics)
        manifest["referenceLimitations"].append("Prior v5 synthetic72 and v4 synthetic48 are separately exposed diagnostics only; previous real photos are excluded.")
        manifest_path, seal_path = LOCAL / "evaluation-and-diagnostics.json", LOCAL / "dataset-seal.json"
        seal = {**provenance, "sourceManifests": [file_ref(trainval_path), file_ref(PRIOR_EVALUATION)],
                "trainvalSeal": file_ref(trainval_seal_path), "counts": {"test": 96, "diagnostic": 120},
                "diagnosticCohortCounts": {kind: len(rows) for kind, rows in diagnostic_cohorts.items()},
                "newPhotos": 96, "newFamilies": 8, "diagnosticPhotos": 120, "realPhotos": 0,
                "uniqueUnionPhotos": 616, "leakageAudit": leakage, "priorDiagnosticLabelsPreserved": True,
                "crossCohortIntersections": 0, "coverage": coverage(new_rows),
                "labelCounts": {"test": counts(new_rows),
                                **{kind: counts(rows) for kind, rows in diagnostic_cohorts.items()}}}
    manifest_data = json_bytes(manifest)
    seal.update(manifestPath=str(manifest_path), manifestSha256=hashlib.sha256(manifest_data).hexdigest())
    pending[manifest_path] = manifest_data
    pending[seal_path] = json_bytes(seal)
    publish_exclusive(pending)
    return {"mode": args.mode, "manifest": file_ref(manifest_path), "seal": file_ref(seal_path), "counts": seal["counts"]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=["trainval", "evaluation"], required=True)
    parser.add_argument("--protocol", type=Path, required=True)
    parser.add_argument("--protocol-sha256", required=True)
    parser.add_argument("--definitions", type=Path, required=True)
    parser.add_argument("--definitions-sha256", required=True)
    parser.add_argument("--board-dir", type=Path, default=LOCAL / "boards")
    parser.add_argument("--inspection", type=Path, required=True)
    parser.add_argument("--inspection-sha256", required=True)
    parser.add_argument("--resolution", type=Path, required=True)
    parser.add_argument("--resolution-sha256", required=True)
    parser.add_argument("--generation-receipt", nargs=2, action="append", required=True, metavar=("PATH", "SHA256"))
    print(json.dumps(build(parser.parse_args()), ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
