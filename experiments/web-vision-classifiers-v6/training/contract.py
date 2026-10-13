"""Pinned v6 protocol and strict train/validation-only input boundary."""

import hashlib
import json
import os
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
LOCAL = ROOT / ".local/vision-classifiers-v6"
PROTOCOL_SHA = "2752c4b8c6cb9a55f94c4d271404293378aa4b19fe34ef94a408abc141e14b8e"
NUMERICAL_SHA = "698080303ac160a6f466be60bd023d89d635b27180adde49598a767b83cb9965"
PARITY_SHA = "6fcba5f96f456a18ef28ac3ab491e88cc20db95cc087ee58af0604a91a2e4a9f"
DEFINITIONS_SHA = "16f0644b05dbe9320e46806840568175aa8b498f0dbcda6a34c7933bf835686b"
AXES = ["person_visible", "head_down", "phone_interaction", "reading_or_writing"]
VIEWS = ["front", "offset", "scale"]
SEED = 20261014
SEEDS = [SEED]
V5 = ROOT / ".local/vision-classifiers-v5"
OLD_MANIFEST = V5 / "dataset/trainval-manifest.json"
OLD_MANIFEST_SHA = "1ad117f509db0a57e246ec17f8b4094a98efd306205472b9a320f1d7444386be"
OLD_SELECTION = V5 / "training/run1/final-selection.json"
OLD_SELECTION_SHA = "f66604d4a23c74135561a2d87a893c91d8edfb7f0f502a59a3058a45e4665a64"
OLD_CACHE = V5 / "training/run1/prefix-and-features.npz"
OLD_CACHE_SHA = "3816e25a53985b32a32e51c0ad8ae257d90fbe2c5d80847c862474bb87dcc089"
OLD_CACHE_EVIDENCE = V5 / "training/run1/cache-evidence.json"
OLD_CACHE_EVIDENCE_SHA = "6ccf439c32a55972a8d1c209561f9553da1320a9978c70ffd9251e80d3a8a863"
ORDER = ["R0", "R1", "R2", "R3", "H0", "H1", "T0"]
HEAD_CONFIGS = [{"slot": slot, "learningRate": lr, "seed": SEED, "loss": "balanced", "augmentations": [0, 1, 2, 3]}
                for slot, lr in [("H0", .001), ("H1", .0003)]]
TAIL_CONFIGS = [{"slot": "T0", "tailLearningRate": 3e-6, "headLearningRate": 3e-5}]
CONFIG = {"device": "cpu", "cpuThreads": 4, "precision": "fp32", "headConfigs": HEAD_CONFIGS,
          "head": {"maxEpochs": 600, "patience": 60, "weightDecay": .01, "gradientClip": 5,
                   "loopBudgetSeconds": 300, "batch": "all 1408 union training variants", "epochZeroEligible": True},
          "tailConfigs": TAIL_CONFIGS,
          "tail": {"maxEpochs": 60, "patience": 8, "weightDecay": .01, "batchSize": 16, "gradientClip": 1,
                   "loopBudgetSeconds": 1800, "trainableParameterCount": 1286068, "epochZeroEligible": True},
          "checkpointMinimumDelta": 1e-5, "candidateOrder": ORDER,
          "normalization": "unchanged v5 H2 train256 x four variants mean/scale; no new statistics",
          "validationLoss": "four-axis mean of half positive-known BCE mean plus half negative-known BCE mean",
          "thresholdGrid": {"min": .1, "max": .9, "step": .025},
          "budgetScope": "updates, epoch validation and early stopping decision; restoration/checks/export measured separately"}
PARITY = {"frozenBeforeEvaluation": True, "precision": "fp32", "atol": .001, "rtol": .001,
          "requireIdenticalDecisions": True, "requireExactInputSha256": True,
          "requireFiniteLogits": True, "requireNonconstantAcrossDifferentImages": True}
FIT_FILES = ["README.md", "artifacts.py", "cache.py", "contract.py", "fit.py", "model.py", "objectives.py",
             "selection.py", "shared.py", "test_contract.py", "trainers.py"]


def now():
    return datetime.now(timezone.utc).isoformat()


def record(path):
    path = Path(path).resolve()
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return {"path": str(path), "bytes": path.stat().st_size, "sha256": digest.hexdigest()}


def verify_record(expected):
    actual = record(expected["path"])
    if any(actual[key] != expected[key] for key in ["path", "bytes", "sha256"] if key in expected):
        raise ValueError(f"Artifact changed: {expected['path']}")
    return actual


def pinned(path, sha):
    item = record(path)
    if item["sha256"] != sha:
        raise ValueError(f"Pinned artifact differs: {path}")
    return item


def save_json(path, value):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("x") as stream:
        stream.write(json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False) + "\n")
        stream.flush()
        os.fsync(stream.fileno())


def source_records():
    folder = Path(__file__).resolve().parent
    return {"v6": [record(folder / name) for name in FIT_FILES],
            "readOnlyDependencies": [record(ROOT / "experiments/web-vision-classifiers-v2/training/core.py")]}


def model_id(slot):
    return f"v6-{slot.lower()}-eff1"


def references_manifest(document, expected):
    if isinstance(document, dict):
        for sha_key, path_key in [("sha256", "path"), ("manifestSha256", "manifestPath")]:
            if document.get(sha_key) == expected["sha256"]:
                path = document.get(path_key)
                if path is None or (isinstance(path, str) and Path(path).resolve() == Path(expected["path"]).resolve()):
                    return True
        return any(references_manifest(value, expected) for value in document.values())
    return isinstance(document, list) and any(references_manifest(value, expected) for value in document)


def validate_protocol_numbers(document):
    training, selection = document["training"], document["selection"]
    if training["seed"] != SEED or training["threads"] != 4 or training["unionAugmentedRows"] != 1408:
        raise ValueError("Numerical training protocol differs")
    for phase in ["head", "tail"]:
        for key in ["maxEpochs", "patience", "gradientClip"]:
            if training[phase][key] != CONFIG[phase][key]:
                raise ValueError("Epoch/patience/clip differs")
        if training[phase]["minDelta"] != CONFIG["checkpointMinimumDelta"]:
            raise ValueError("minDelta differs")
    if selection["candidateOrder"] != ORDER:
        raise ValueError("Candidate order differs")
    if (training["optimizer"] != "AdamW" or training["weightDecay"] != .01
            or training["head"]["candidates"] != [{"id": x["slot"], "learningRate": x["learningRate"]} for x in HEAD_CONFIGS]
            or training["head"]["loopBudgetSecondsEach"] != CONFIG["head"]["loopBudgetSeconds"]
            or training["tail"]["loopBudgetSeconds"] != CONFIG["tail"]["loopBudgetSeconds"]
            or training["tail"]["batchSize"] != CONFIG["tail"]["batchSize"]
            or any(training["tail"][key] != TAIL_CONFIGS[0][key] for key in ["tailLearningRate", "headLearningRate"])
            or not all(training[phase]["includeEpoch0"] for phase in ["head", "tail"])
            or not training["head"]["resetOptimizer"] or not training["head"]["fullBatch"]):
        raise ValueError("Optimizer, learning rate, budget or epoch0 contract differs")
    if document["data"]["unionTrain"] != 352 or document["data"]["newValidation"] != 48:
        raise ValueError("Fitting population differs")


def validate_trainval(manifest, original, exclusions, forbidden_groups, require_counts=True):
    if manifest.get("schemaVersion") != 1 or manifest.get("axes") != AXES:
        raise ValueError("Expected canonical schemaVersion and axes")
    old_train = {row["sampleId"]: row for row in original["samples"] if row["split"] == "train"}
    denied = exclusions + [row for row in original["samples"] if row["split"] != "train"]
    keys = ["sampleId", "path", "sha256", "groupId", "sourceBoardSha256"]
    denied_values = {key: {row[key] for row in denied if row.get(key)} for key in keys}
    seen, owners, old_found, groups, counts = set(), {}, set(), {}, {}
    identity = [*keys, "split", "labels", "labelSource"]
    for row in manifest["samples"]:
        split, sid = row["split"], row["sampleId"]
        if split not in {"train", "validation"} or row.get("evaluationRole") is not None:
            raise ValueError("Only train and new validation may enter fitting")
        if sid in seen or row["groupId"] in forbidden_groups:
            raise ValueError("Duplicate ID or forbidden test family")
        seen.add(sid)
        for key, values in denied_values.items():
            if not row.get(key) or row[key] in values:
                raise ValueError(f"Missing or excluded identity: {key}")
        for key in ["path", "sha256", "groupId", "sourceBoardSha256"]:
            if owners.setdefault((key, row[key]), split) != split:
                raise ValueError(f"Identity crosses train/validation: {key}")
        if any(row["labels"].get(axis) not in {"yes", "no", "unknown"} for axis in AXES):
            raise ValueError("Invalid label")
        if sid in old_train:
            if any(row.get(key) != old_train[sid].get(key) for key in identity):
                raise ValueError("Existing train identity/labels changed")
            old_found.add(sid)
        elif row.get("viewCategory") not in VIEWS:
            raise ValueError("New view required")
        counts[split] = counts.get(split, 0) + 1
        groups.setdefault(split, set()).add(row["groupId"])
    if old_found != set(old_train):
        raise ValueError("Missing original train sample")
    families = {key: len(value) for key, value in groups.items()}
    if require_counts and (counts != {"train": 352, "validation": 48} or families != {"train": 29, "validation": 4} or len(old_found) != 256):
        raise ValueError("Expected existing256+new96 train and new48 validation")
    support = {split: {axis: {truth: sum(row["labels"][axis] == truth for row in manifest["samples"] if row["split"] == split)
                               for truth in ["yes", "no", "unknown"]} for axis in AXES} for split in ["train", "validation"]}
    if any(not support[split][axis][truth] for split in support for axis in AXES for truth in ["yes", "no"]):
        raise ValueError("Every train/validation axis requires both known classes")
    return {"counts": counts, "families": families, "support": support, "originalTrainPreserved": len(old_found),
            "forbiddenGroupIds": sorted(forbidden_groups),
            "excludedIdentityCount": len({row["sampleId"] for row in denied}), "testManifestRead": False}
