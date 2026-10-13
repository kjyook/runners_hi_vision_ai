"""Standard-library-only v3 arm, split and pre-evaluation selection contracts."""

from __future__ import annotations

import hashlib
import json
import math
import os
from datetime import datetime, timezone
from pathlib import Path

AXES = ["person_visible", "head_down", "phone_interaction", "reading_or_writing"]
ARMS = ["control", "diverse"]
MODEL_IDS = {"control": "v3-control-eff1", "diverse": "v3-diverse-eff1"}
EVALUATION_SPLITS = {"evaluation", "external-human", "external-synthetic", "diagnostic-validation"}


def now():
    return datetime.now(timezone.utc).isoformat()


def record(path):
    path = Path(path).resolve()
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return {"path": str(path), "bytes": path.stat().st_size, "sha256": digest.hexdigest()}


def verify_record(item):
    if record(item["path"]) != item:
        raise ValueError(f"Artifact changed: {item['path']}")


def save_json(path, value, exclusive=False):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("x" if exclusive else "w") as stream:
        stream.write(json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False) + "\n")
        stream.flush()
        os.fsync(stream.fileno())


def _by_id(samples, split):
    selected = [sample for sample in samples if sample["split"] == split]
    result = {sample["sampleId"]: sample for sample in selected}
    if len(result) != len(selected):
        raise ValueError("Duplicate sample ID")
    return result


def validate_arm_manifests(manifests, v2_manifest):
    """Labels from v2 train may be reused; all v2 validation is diagnostic only."""
    if set(manifests) != set(ARMS):
        raise ValueError("Both control and diverse manifests are required")
    v2_train = _by_id(v2_manifest["samples"], "train")
    v2_validation = _by_id(v2_manifest["samples"], "validation")
    if len(v2_train) != 112 or len(v2_validation) != 48:
        raise ValueError("Expected canonical v2 train112/validation48")
    partitions = {}
    for arm, manifest in manifests.items():
        samples = manifest["samples"]
        if manifest.get("schemaVersion") != 1 or any(s["split"] not in {"train", "validation"} for s in samples):
            raise ValueError("Arm manifests accept train/validation only")
        train, validation = _by_id(samples, "train"), _by_id(samples, "validation")
        if len(train) != 136 or len(validation) != 24 or len(samples) != 160:
            raise ValueError("Each arm requires train136 and new validation24")
        if (set(train) | set(validation)) & set(v2_validation):
            raise ValueError("Prior validation must remain diagnostic")
        if not set(v2_train) <= set(train):
            raise ValueError("Each arm must contain the same v2 train112")
        for sample_id, original in v2_train.items():
            candidate = train[sample_id]
            if candidate["labels"] != original["labels"] or candidate["groupId"] != original["groupId"]:
                raise ValueError("v2 base training labels/groups changed")
            if original.get("sha256") and candidate.get("sha256") != original["sha256"]:
                raise ValueError("v2 base training pixels changed")
        partitions[arm] = {"train": train, "validation": validation, "additional": set(train) - set(v2_train)}
    control, diverse = partitions["control"], partitions["diverse"]
    if control["additional"] & diverse["additional"] or len(control["additional"]) != 24 or len(diverse["additional"]) != 24:
        raise ValueError("Additional arm training samples must be disjoint24 each")
    if set(control["validation"]) != set(diverse["validation"]):
        raise ValueError("Both arms must share the same new validation24")
    for sample_id, left in control["validation"].items():
        right = diverse["validation"][sample_id]
        for key in ["labels", "groupId", "sha256"]:
            if left.get(key) != right.get(key):
                raise ValueError("Common validation identity/labels changed across arms")
    return {"baseTrainCount": 112, "additionalPerArm": 24, "trainPerArm": 136,
            "sharedValidationCount": 24, "excludedPriorValidationCount": 48,
            "sharedValidationIds": sorted(control["validation"]),
            "additionalTrainIds": {arm: sorted(partitions[arm]["additional"]) for arm in ARMS}}


def validate_arm_image_evidence(evidence, v2_evidence):
    v2_records = {row["sampleId"]: row for row in v2_evidence["imageRecords"]}
    old_validation_hashes = {row["sha256"] for row in v2_records.values() if row["split"] == "validation"}
    by_arm = {arm: {row["sampleId"]: row for row in item["imageRecords"]} for arm, item in evidence.items()}
    for arm, rows in by_arm.items():
        for sample_id, row in rows.items():
            if row["sha256"] in old_validation_hashes:
                raise ValueError("Prior validation pixels entered fitting data")
            if sample_id in v2_records and row["sha256"] != v2_records[sample_id]["sha256"]:
                raise ValueError("Canonical v2 training pixels changed")
    shared_ids = set(by_arm["control"]) & set(by_arm["diverse"])
    shared_hashes = {by_arm["control"][sample_id]["sha256"] for sample_id in shared_ids}
    shared_groups = {by_arm["control"][sample_id]["groupId"] for sample_id in shared_ids}
    for sample_id in shared_ids:
        if by_arm["control"][sample_id]["sha256"] != by_arm["diverse"][sample_id]["sha256"]:
            raise ValueError("Shared arm image bytes differ")
    additional_hashes, additional_groups = {}, {}
    for arm, rows in by_arm.items():
        additional = [row for sample_id, row in rows.items() if sample_id not in shared_ids]
        additional_hashes[arm] = {row["sha256"] for row in additional}
        additional_groups[arm] = {row["groupId"] for row in additional}
        if len(additional_hashes[arm]) != 24 or additional_hashes[arm] & shared_hashes or additional_groups[arm] & shared_groups:
            raise ValueError("Additional24 must contain new unique images and families")
    if additional_hashes["control"] & additional_hashes["diverse"] or additional_groups["control"] & additional_groups["diverse"]:
        raise ValueError("Additional arm images/families overlap")
    return {"sharedImageHashesMatch": True, "additionalArmImagesAndFamiliesDisjoint": True,
            "priorValidationImagesExcluded": True}


def validate_evaluation_roles(samples):
    tests = [sample for sample in samples if sample.get("evaluationRole") == "test"]
    diagnostics = [sample for sample in samples if sample.get("evaluationRole") == "diagnostic"]
    prior_validation = [sample for sample in diagnostics if sample.get("diagnosticKind") == "prior-validation"]
    if len(samples) != 156 or len(tests) != 48 or len(diagnostics) != 108 or len(prior_validation) != 48:
        raise ValueError("Expected new test48, prior diagnostic60, prior validation48")
    if any(sample["split"] != "evaluation" for sample in tests) or any(sample["split"] == "evaluation" for sample in diagnostics):
        raise ValueError("New test and diagnostic split roles disagree")
    counts = {category: sum(sample.get("viewCategory") == category for sample in tests) for category in ["front", "offset", "scale"]}
    if counts != {"front": 16, "offset": 16, "scale": 16}:
        raise ValueError("Test requires front16/offset16/scale16")
    if any(sample["split"] != "external-synthetic" for sample in prior_validation):
        raise ValueError("Prior validation must use external-synthetic diagnostic rows")
    return {"test": 48, "priorDiagnostic": 60, "priorValidation": 48, "testViewCategories": counts}


def select_primary(candidates):
    if {candidate["arm"] for candidate in candidates} != set(ARMS) or len(candidates) != 2:
        raise ValueError("Exactly one frozen candidate per arm is required")
    eligible = []
    for candidate in candidates:
        mean_ba = candidate["validationGate"]["threeBehaviorMeanBalancedAccuracy"]
        bce = candidate["training"]["bestValidationLoss"]
        if not math.isfinite(bce):
            raise ValueError("Validation loss must be finite")
        if candidate["validationGate"]["passed"]:
            if mean_ba is None or not math.isfinite(mean_ba):
                raise ValueError("Eligible validation BA must be finite")
            eligible.append(candidate)
    ranked = sorted(eligible, key=lambda candidate: (-candidate["validationGate"]["threeBehaviorMeanBalancedAccuracy"],
                                                     candidate["training"]["bestValidationLoss"], ARMS.index(candidate["arm"])))
    return {"selectedModelId": ranked[0]["modelId"] if ranked else None,
            "selectedArm": ranked[0]["arm"] if ranked else None,
            "selectionAvailable": bool(ranked), "eligibleModelIds": [candidate["modelId"] for candidate in ranked],
            "criterion": "validation gate, then highest three-behavior meanBA, lowest validation BCE, then control arm",
            "selectionSplit": "new validation24 only"}


def assert_eval_disjoint(samples, image_records, selection):
    fit = [row for arm in ARMS for row in selection["datasets"][arm]["imageRecords"]]
    fit_ids, fit_hashes, fit_groups = ({row[key] for row in fit} for key in ["sampleId", "sha256", "groupId"])
    for sample, row in zip(samples, image_records):
        if sample["split"] not in EVALUATION_SPLITS:
            raise ValueError("Unsupported evaluation split")
        if sample["sampleId"] in fit_ids or row["sha256"] in fit_hashes or sample["groupId"] in fit_groups:
            raise ValueError("Heldout data overlaps either training arm/common validation")


def source_records():
    local = Path(__file__).resolve().parent
    root = local.parents[2]
    own = [record(path) for path in sorted(local.iterdir()) if path.is_file() and path.suffix in {".py", ".md"}]
    reused = [record(root / "experiments/web-vision-classifiers-v2/training" / filename) for filename in ["core.py", "train.py"]]
    return {"v3": own, "readOnlyV2Dependencies": reused}
