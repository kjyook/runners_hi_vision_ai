"""Predeclared v4 data, configuration and validation-only selection rules."""

from __future__ import annotations

import hashlib
import json
import math
import os
from datetime import datetime, timezone
from pathlib import Path

AXES = ["person_visible", "head_down", "phone_interaction", "reading_or_writing"]
ARMS = ["frozen", "tail"]
MODEL_IDS = {"frozen": "v4-union-frozen-eff1", "tail": "v4-union-tail-eff1"}
SEED = 20261012
CONFIG = {
    "device": "cpu", "cpuThreads": 4, "precision": "fp32", "seed": SEED,
    "augmentationVariants": [0, 1, 2, 3],
    "frozen": {"maxEpochs": 300, "patience": 40, "learningRate": 0.003,
               "weightDecay": 0.01, "gradientClip": 5, "batch": "all 640 train variants"},
    "tail": {"maxEpochs": 30, "patience": 6, "batchSize": 16, "tailLearningRate": 0.00003,
             "headLearningRate": 0.0003, "weightDecay": 0.01, "gradientClip": 1,
             "hardWallBudgetSeconds": 600, "epochZeroEligible": True,
             "trainableParameterCount": 1286068,
             "normalization": "A train-only feature_mean/feature_scale fixed throughout",
             "batchNorm": "all affine parameters and running buffers frozen; eval mode"},
    "validationLoss": "unweighted masked BCE sum over all known axis values / known axis count",
    "checkpointMinimumDelta": 1e-6,
}
PARITY = {"frozenBeforeEvaluation": True, "precision": "fp32", "atol": 0.001, "rtol": 0.001,
          "requireIdenticalDecisions": True, "requireExactInputSha256": True,
          "requireFiniteLogits": True, "requireNonconstantAcrossDifferentImages": True}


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
    actual = record(item["path"])
    if any(actual[key] != item[key] for key in item):
        raise ValueError(f"Artifact changed: {item['path']}")


def save_json(path, value, exclusive=True):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("x" if exclusive else "w") as stream:
        stream.write(json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False) + "\n")
        stream.flush()
        os.fsync(stream.fileno())


def source_records():
    local = Path(__file__).resolve().parent
    root = local.parents[2]
    return {"v4": [record(path) for path in sorted(local.iterdir()) if path.suffix in {".py", ".md"}],
            "readOnlyV2Dependencies": [record(root / "experiments/web-vision-classifiers-v2/training" / name)
                                       for name in ["core.py", "train.py"]]}


def validate_trainval(manifest, originals, require_counts=True):
    """Reject test roles and ID/pixel/family/board leakage before opening pixels."""
    if manifest.get("schemaVersion") != 1 or manifest.get("axes") != AXES:
        raise ValueError("Expected schemaVersion 1 and canonical axes")
    samples = manifest["samples"]
    seen, splits, counts, groups = set(), {}, {}, {}
    for sample in samples:
        split = sample["split"]
        if split not in {"train", "validation"} or sample.get("evaluationRole") is not None:
            raise ValueError("Only train/validation may enter fitting")
        if sample["sampleId"] in seen:
            raise ValueError("Duplicate sample ID")
        seen.add(sample["sampleId"])
        for key in ["groupId", "sha256", "sourceBoardSha256"]:
            value = sample.get(key)
            if not value or splits.setdefault((key, value), split) != split:
                raise ValueError(f"Missing or crossing {key}")
        if any(sample["labels"].get(axis) not in {"yes", "no", "unknown"} for axis in AXES):
            raise ValueError("Invalid labels")
        counts[split] = counts.get(split, 0) + 1
        groups.setdefault(split, set()).add(sample["groupId"])
    if require_counts and (counts != {"train": 160, "validation": 24}
                           or {key: len(value) for key, value in groups.items()} != {"train": 13, "validation": 3}):
        raise ValueError("Expected train160/13 families and validation24/3 families")
    canonical = {}
    identity = ["sampleId", "split", "path", "sha256", "groupId", "sourceBoardSha256", "labels", "labelSource"]
    for original in originals:
        for sample in original["samples"]:
            previous = canonical.setdefault(sample["sampleId"], sample)
            if any(previous.get(key) != sample.get(key) for key in identity):
                raise ValueError("Source arm shared identity differs")
    if set(canonical) != seen:
        raise ValueError("Training must be exactly the original arm union")
    for sample in samples:
        if any(sample.get(key) != canonical[sample["sampleId"]].get(key) for key in identity):
            raise ValueError("Original label/image/family identity changed")
    return {"counts": counts, "families": {key: len(value) for key, value in groups.items()},
            "idImageFamilyBoardDisjoint": True, "sourceArmUnionPreserved": True}


def select_primary(candidates):
    if len(candidates) != 2 or {item["arm"] for item in candidates} != set(ARMS):
        raise ValueError("Expected exactly A and B")
    for item in candidates:
        if not math.isfinite(item["training"]["bestValidationLoss"]):
            raise ValueError("Nonfinite validation loss")
        value = item["validationGate"]["threeBehaviorMeanBalancedAccuracy"]
        if value is not None and not math.isfinite(value):
            raise ValueError("Nonfinite validation metric")
    def rank(item):
        value = item["validationGate"]["threeBehaviorMeanBalancedAccuracy"]
        return (-(value if value is not None else -1), item["training"]["bestValidationLoss"], ARMS.index(item["arm"]))
    ranked = sorted(candidates, key=rank)
    eligible = [item for item in ranked if item["validationGate"]["passed"] and item["allValidationAxesHaveBothClasses"]]
    chosen = eligible[0] if eligible else None
    report = chosen or ranked[0]
    return {"selectedModelId": chosen["modelId"] if chosen else None, "selectedArm": chosen["arm"] if chosen else None,
            "selectionAvailable": bool(chosen), "eligibleModelIds": [item["modelId"] for item in eligible],
            "reportModelId": report["modelId"], "reportOnly": chosen is None,
            "criterion": "validation gate, highest three-behavior meanBA, lowest validation BCE, then A",
            "selectionSplit": "reused v3 validation24 only"}
