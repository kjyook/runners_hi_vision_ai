"""Predeclared v5 configuration, train/validation boundary and evidence helpers."""

from __future__ import annotations

import hashlib
import json
import os
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
AXES = ["person_visible", "head_down", "phone_interaction", "reading_or_writing"]
VIEWS = ["front", "offset", "scale"]
SEEDS = [20261012, 20261013]
PROTOCOL_SHA = "ea9d696244a000bda75edb305052a8efa53224017626470e40043b1e50944018"
PARITY_SHA = "b6ba8265661ebf01511039fc886e964ed4c3ae00cd8951ff02b9ca4580c2e8d5"
V4 = ROOT / ".local/vision-classifiers-v4"
OLD_MANIFEST = V4 / "dataset/trainval-manifest.json"
OLD_MANIFEST_SHA = "b11266b8d05c6a54bef8c2fabf811da9352ea3f06d2f3839531ec6c0e9302e98"
OLD_SELECTION = V4 / "training/run1/final-selection.json"
OLD_SELECTION_SHA = "533a6992cfe0ee4d7ede5dbe69ada8826d9c68589554036ea527fd6ef08e7e82"
OLD_CACHE = V4 / "training/run1/prefix-and-features.npz"
OLD_CACHE_SHA = "2e30903b2e4d4f59f7321cd183fb5e8f0307679a91cf4db84044f1863a142791"
OLD_CACHE_EVIDENCE = V4 / "training/run1/cache-evidence.json"
OLD_CACHE_EVIDENCE_SHA = "66cad58c2ecbbd63d8f113b9d8686fb5a1e2bcbfe6ff01d34c4ee4d2165e193b"
HEAD_RECIPES = [
    {"recipe": "H0", "loss": "legacy", "learningRate": 0.003, "augmentations": [0, 1, 2, 3]},
    {"recipe": "H1", "loss": "balanced", "learningRate": 0.003, "augmentations": [0, 1, 2, 3]},
    {"recipe": "H2", "loss": "balanced", "learningRate": 0.001, "augmentations": [0, 1, 2, 3]},
    {"recipe": "H3", "loss": "balanced", "learningRate": 0.001, "augmentations": [0, 1]},
]
HEAD_CONFIGS = [{**recipe, "seed": seed, "slot": f"{recipe['recipe']}-seed{seed}"}
                for recipe in HEAD_RECIPES for seed in SEEDS]
TAIL_CONFIGS = [{"slot": "T0", "tailLearningRate": 3e-6, "headLearningRate": 3e-5},
                {"slot": "T1", "tailLearningRate": 1e-5, "headLearningRate": 1e-4}]
ORDER = ["R0", "R1", *[row["slot"] for row in HEAD_CONFIGS], "T0", "T1"]
CONFIG = {
    "device": "cpu", "cpuThreads": 4, "precision": "fp32", "headConfigs": HEAD_CONFIGS,
    "head": {"maxEpochs": 300, "patience": 40, "weightDecay": 0.01, "gradientClip": 5,
             "batch": "all recipe training variants"},
    "tailConfigs": TAIL_CONFIGS,
    "tail": {"maxEpochs": 20, "patience": 4, "weightDecay": 0.01, "batchSize": 16,
             "gradientClip": 1, "hardWallBudgetSeconds": 300, "combinedHardWallBudgetSeconds": 600,
             "trainableParameterCount": 1286068, "epochZeroEligible": True},
    "normalization": "union train256 x four variants; std correction=0 and floor=0.05; fixed across all trained candidates",
    "validationLoss": "mean across four axes of 0.5 positive-known BCE mean + 0.5 negative-known BCE mean",
    "checkpointMinimumDelta": 1e-6, "candidateOrder": ORDER,
    "thresholdGrid": {"min": 0.1, "max": 0.9, "step": 0.025},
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
    return {"v5": [record(p) for p in sorted(folder.iterdir()) if p.suffix in {".py", ".md"}],
            "readOnlyDependencies": [record(ROOT / "experiments/web-vision-classifiers-v2/training/core.py")]}


def model_id(slot):
    return f"v5-{slot.lower()}-eff1"


def references_manifest(document, expected):
    """Accept nested artifact records or the standard flat manifest SHA/path pair."""
    if isinstance(document, dict):
        for sha_key, path_key in [("sha256", "path"), ("manifestSha256", "manifestPath")]:
            if document.get(sha_key) == expected["sha256"]:
                path = document.get(path_key)
                if path is None or (isinstance(path, str) and Path(path).resolve() == Path(expected["path"]).resolve()):
                    return True
        return any(references_manifest(value, expected) for value in document.values())
    if isinstance(document, list):
        return any(references_manifest(value, expected) for value in document)
    return False


def validate_trainval(manifest, original, exclusions, forbidden_groups, require_counts=True):
    """Check roles and identities before pixels/cache are opened; never accepts test JSON."""
    if manifest.get("schemaVersion") != 1 or manifest.get("axes") != AXES:
        raise ValueError("Expected schemaVersion=1 and canonical axes")
    samples = manifest["samples"]
    old_train = {row["sampleId"]: row for row in original["samples"] if row["split"] == "train"}
    denied = list(exclusions) + [row for row in original["samples"] if row["split"] != "train"]
    denied_values = {key: {row[key] for row in denied if row.get(key)}
                     for key in ["sampleId", "sha256", "groupId", "sourceBoardSha256"]}
    seen, crosses, counts, groups, old_found = set(), {}, {}, {}, set()
    identity = ["sampleId", "split", "path", "sha256", "groupId", "sourceBoardSha256", "labels", "labelSource"]
    for row in samples:
        split, sid = row["split"], row["sampleId"]
        if split not in {"train", "validation"} or row.get("evaluationRole") is not None:
            raise ValueError("Only train/validation may enter fitting")
        if sid in seen:
            raise ValueError("Duplicate sampleId")
        seen.add(sid)
        if row["groupId"] in forbidden_groups:
            raise ValueError("Forbidden test group in fitting")
        for key, values in denied_values.items():
            if row.get(key) in values:
                raise ValueError(f"Excluded diagnostic identity: {key}")
        for key in ["sha256", "groupId", "sourceBoardSha256"]:
            value = row.get(key)
            if not value or crosses.setdefault((key, value), split) != split:
                raise ValueError(f"Missing or crossing {key}")
        if any(row["labels"].get(axis) not in {"yes", "no", "unknown"} for axis in AXES):
            raise ValueError("Invalid labels")
        if sid in old_train:
            if any(row.get(key) != old_train[sid].get(key) for key in identity):
                raise ValueError("Original train image/label identity changed")
            old_found.add(sid)
        elif row.get("viewCategory") not in VIEWS:
            raise ValueError("New train/validation viewCategory is required")
        counts[split] = counts.get(split, 0) + 1
        groups.setdefault(split, set()).add(row["groupId"])
    if old_found != set(old_train):
        raise ValueError("Missing original training sample")
    family_counts = {key: len(value) for key, value in groups.items()}
    if require_counts and (counts != {"train": 256, "validation": 48}
                           or family_counts != {"train": 21, "validation": 4}
                           or len(old_found) != 160):
        raise ValueError("Expected original train160 + new96/8 families and new validation48/4 families")
    support = {}
    for split in ["train", "validation"]:
        selected = [row for row in samples if row["split"] == split]
        support[split] = {axis: {label: sum(row["labels"][axis] == label for row in selected)
                                 for label in ["yes", "no", "unknown"]} for axis in AXES}
        if any(not support[split][axis][label] for axis in AXES for label in ["yes", "no"]):
            raise ValueError(f"Two known classes required for each {split} axis")
    return {"counts": counts, "families": family_counts, "support": support,
            "originalTrainPreserved": len(old_found), "newTrainCount": counts["train"] - len(old_found),
            "excludedIdentityCount": len(denied), "forbiddenGroupIds": sorted(forbidden_groups),
            "testManifestRead": False}
